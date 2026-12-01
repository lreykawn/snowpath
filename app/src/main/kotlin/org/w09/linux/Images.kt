package org.w09.linux

/**
 * 找可写入的镜像。
 *
 * 不做文件选择器（SAF），是因为 `su dd` 只认路径：content:// 拿到的 fd 没法交给 root 的
 * 另一个进程。与其在 App 里拼 fd 继承，不如约定「镜像放在这几个目录」，扫描列出来。
 * 扫描本身也走 root —— 顺带绕开 Scoped Storage 的一堆权限。
 *
 * 压缩格式不用第三方的 `xz` 二进制（鸿蒙没有）：App 侧用纯 Java 解压，直接把解压流喂给
 * dd。这样 `.img.xz` 与裸 `.img` 在写卡路径上是同一件事。
 */
object Images {

    data class Image(
        val path: String,
        val sizeBytes: Long,
        val mtime: Long,
    ) {
        val name: String get() = path.substringAfterLast('/')

        /**
         * 这份包是不是 App 自己下下来的。
         *
         * 只有 App 下载目录里的文件经过「下完对清单 sha256、对不上就删」这一步；
         * 其余位置（含 `/sdcard/Download`）的文件来源不可知，长度和魔数都可能对，
         * 中段却是坏的。写卡前的整包校验对两类文件都跑，但来源要让人看得见。
         */
        val verified: Boolean get() = path.startsWith("${Config.WORK}/")

        val kind: Kind
            get() = when {
                // tar.zst 是**唯一支持写卡**的格式：自带静态 GNU tar 1.35 + zstd 解包，
                // capability / ACL / 硬链接原样铺回。img 系列保留识别只为提示旧包该换掉。
                name.endsWith(".tar.zst", true) || name.endsWith(".zst", true) -> Kind.ZST
                name.endsWith(".img.xz", true) || name.endsWith(".xz", true) -> Kind.XZ
                name.endsWith(".img.gz", true) || name.endsWith(".gz", true) -> Kind.GZ
                name.endsWith(".img", true) -> Kind.RAW
                else -> Kind.OTHER
            }

        /**
         * 解压后的估算体积。`.img` 是精确值；压缩包只能猜 ——
         * 实测我们这套 rootfs：1.46 GiB 的 tar.zst 铺开是 4.8 GiB（3.29×），
         * xz -6 在 ext4 镜像上约 3.2×，gzip 约 2.6×。
         *
         * 宁可偏高：估小了只影响「提前警告」，真正越界时是写到一半 ENOSPC，
         * 那时卡上已经是半套系统，得从头再来。偏高最坏只是拦住一张其实够用的卡。
         */
        val estimatedBytes: Long
            get() = when (kind) {
                Kind.RAW -> sizeBytes
                Kind.ZST -> (sizeBytes * 3.4).toLong()
                Kind.XZ -> (sizeBytes * 3.2).toLong()
                Kind.GZ -> (sizeBytes * 2.8).toLong()
                Kind.OTHER -> sizeBytes
            }
    }

    enum class Kind { ZST, RAW, XZ, GZ, OTHER }

    /**
     * 只扫用户会放东西的目录，并且用 `readlink -f` 先解成真实路径。
     *
     * 两个坑都是实测出来的：
     * - `/sdcard` 和 `/storage/emulated/0` 与 `/storage/sdcard0` 是同一处的三个名字，
     *   不解析软链，同一个文件会被列三遍；
     * - `/data/local/tmp` 里有几十个 boot / dtbo / recovery 分区转储，全是 `.img`。
     *   把它们混进「可写镜像」列表，等于递给用户一把能刷砖的枪。
     *
     * 唯一的例外是 `/data/local/tmp/w09` —— 那是 App 自己下载系统包的固定位置，
     * 里面只会有我们自己下下来的 `.tar.zst`。不加这一条，下完 1.5 GB 关掉 App
     * 再打开就「找不到了」，而文件其实好好躺在那儿。
     */
    private const val SCRIPT = """
for d in /sdcard/Download /sdcard/Documents /sdcard/w09 /sdcard /storage/*/Download /data/local/tmp/w09; do
  [ -d "${'$'}d" ] || continue
  for f in "${'$'}d"/*.tar.zst "${'$'}d"/*.img.xz "${'$'}d"/*.img.gz "${'$'}d"/*.img; do
    [ -f "${'$'}f" ] || continue
    r=$(readlink -f "${'$'}f" 2>/dev/null) || continue
    stat -c "%n|%s|%Y" "${'$'}r" 2>/dev/null
  done
done
"""

    /**
     * 卡镜像的最小体积。`boot.img` 是 20 MB，`dtbo.img` 是 8 MB —— 它们也以 .img 结尾，
     * 但写进卡里只会得到一张没有文件系统的卡。真正的系统镜像不可能小于 512 MiB。
     */
    private const val MIN_BYTES = 512L * 1024 * 1024

    fun scan(): List<Image> {
        val out = Shell.run(SCRIPT, timeoutSec = 25)
        if (!out.ok) return emptyList()

        val seen = HashSet<String>()
        return out.text.lineSequence()
            .mapNotNull { line ->
                val f = line.split('|')
                if (f.size < 3) return@mapNotNull null
                val path = f[0].trim()
                val size = f[1].toLongOrNull() ?: return@mapNotNull null
                val mtime = f[2].toLongOrNull() ?: 0L
                if (size < MIN_BYTES) return@mapNotNull null
                if (!seen.add(path)) return@mapNotNull null
                Image(path, size, mtime)
            }
            .sortedByDescending { it.mtime }
            .toList()
    }
}
