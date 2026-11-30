package org.w09.linux

/**
 * 外置存储卡的枚举与安全判据。
 *
 * 这一层的全部意义是**别把东西写到内置存储上**。写卡是 dd 到块设备，写错不是「失败」，
 * 是把别人的手机刷成砖。所以判据宁严不宽：
 *
 * - 只认 `/sys/block/mmcblk*`（SD/eMMC 控制器），不认 `sd*` / `dm-*` / `loop*`；
 * - 必须能在 `/dev/block/` 下找到对应节点，且容量大于 0；
 * - 不能是 `/` 或 `/data` 所在的磁盘；
 * - 有分区被挂载的要先把挂载点摆出来给用户看（写之前会 umount）。
 *
 * 顺带一个反直觉的实测：这块板子的 SD 卡 `removable` 是 **0**，不是 1。
 * 鸿蒙的 mmc 控制器不把它报成可移除设备，所以拿 `removable` 当判据会漏掉真卡。
 */
object Cards {

    data class Part(val node: String, val sizeBytes: Long, val fs: String, val label: String) {
        val desc: String
            get() = buildString {
                append(node.substringAfterLast('/'))
                if (fs.isNotEmpty()) append("  ").append(fs)
                if (label.isNotEmpty()) append("  ").append(label)
            }
    }

    data class Card(
        val node: String,
        val sizeBytes: Long,
        val model: String,
        val type: String,
        val mounted: Boolean,
        val parts: List<Part>,
    ) {
        val id: String get() = node.substringAfterLast('/')

        /** 卡上是不是已经有我们这个系统。用来提示「这张卡里是现役 Linux」。 */
        val hasW09: Boolean get() = parts.any { it.label == "LINUX70ROOT" }
    }

    private const val SCRIPT = """
for d in /sys/block/mmcblk*; do
  n=${'$'}{d##*/}
  [ -b /dev/block/${'$'}n ] || continue
  sz=$(cat ${'$'}d/size 2>/dev/null)
  [ -n "${'$'}sz" ] || continue
  echo "D|${'$'}n|${'$'}sz|$(cat ${'$'}d/device/name 2>/dev/null)|$(cat ${'$'}d/device/type 2>/dev/null)"
  for q in /sys/block/${'$'}n/${'$'}n*; do
    [ -d "${'$'}q" ] || continue
    pn=${'$'}{q##*/}
    echo "P|${'$'}pn|$(cat ${'$'}q/size 2>/dev/null)|$(blkid -o value -s TYPE /dev/block/${'$'}pn 2>/dev/null)|$(blkid -o value -s LABEL /dev/block/${'$'}pn 2>/dev/null)"
  done
done
echo "M|$(awk '${'$'}2=="/"{print ${'$'}1}' /proc/mounts | head -1)"
for m in $(awk '${'$'}2 ~ /^\/(storage|mnt|data\/media)/{print ${'$'}1"@"${'$'}2}' /proc/mounts); do
  echo "X|${'$'}m"
done
"""

    fun scan(): List<Card> {
        val out = Shell.run(SCRIPT, timeoutSec = 25)
        if (!out.ok) return emptyList()

        // `/` 与 /data 所在磁盘的 basename，用来排除内置存储
        var rootDev = ""
        val busy = mutableMapOf<String, String>()   // 分区节点 -> 挂载点

        val devs = LinkedHashMap<String, Triple<Long, String, String>>()
        val parts = mutableMapOf<String, MutableList<Part>>()

        out.text.lineSequence().forEach { line ->
            val f = line.split('|')
            when (f.getOrNull(0)) {
                "D" -> {
                    val node = f[1]
                    val sectors = f.getOrNull(2)?.toLongOrNull() ?: 0L
                    val model = f.getOrNull(3).orEmpty().trim()
                    val type = f.getOrNull(4).orEmpty().trim()
                    devs[node] = Triple(sectors * 512, model, type)
                    parts[node] = mutableListOf()
                }
                "P" -> {
                    val pn = f[1]
                    val host = devs.keys.lastOrNull { pn.startsWith(it) } ?: return@forEach
                    parts[host]?.add(
                        Part(
                            node = "/dev/block/$pn",
                            sizeBytes = (f.getOrNull(2)?.toLongOrNull() ?: 0L) * 512,
                            fs = f.getOrNull(3).orEmpty().trim(),
                            label = f.getOrNull(4).orEmpty().trim(),
                        )
                    )
                }
                "M" -> rootDev = f.getOrNull(1).orEmpty().trim()
                "X" -> {
                    val s = f.getOrNull(1).orEmpty()
                    val at = s.indexOf('@')
                    // key 用 basename：挂载 source 是 realpath 时（/dev/block/mmcblk1p1 是
                    // 符号链接），全路径和分区节点对不上，界面会误报「未挂载」。
                    if (at > 0) busy[s.substring(1, at).substringAfterLast('/')] = s.substring(at + 1)
                }
            }
        }

        val rootBase = rootDev.substringAfterLast('/')
            .replace(Regex("p?[0-9]+\\z"), "")   // /dev/block/mmcblk1p1 -> mmcblk1

        return devs.mapNotNull { (node, meta) ->
            val (size, model, type) = meta
            val base = node.substringAfterLast('/')
            if (size <= 0) return@mapNotNull null
            // 内置存储：与 / 同盘。UFS 上根是 sda/dm，这里再挡一次是防「以后换了块板子」
            if (rootBase.isNotEmpty() && base == rootBase) return@mapNotNull null
            if (size < 1L shl 30) return@mapNotNull null          // < 1 GiB 的不是卡

            val ps = parts[node].orEmpty()
            Card(
                node = "/dev/block/$node",
                sizeBytes = size,
                model = model.ifEmpty { base },
                type = type.ifEmpty { "-" },
                mounted = ps.any { busy.containsKey(it.node.substringAfterLast('/')) },
                parts = ps,
            )
        }
    }
}
