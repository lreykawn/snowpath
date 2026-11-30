package org.w09.linux

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * 判 `recovery` 分区里到底是不是我们的 U-Boot。
 *
 * 这个判据不是可有可无的装饰：**刷 recovery 是唯一能把「变砖」变成「回鸿蒙」的动作**，
 * 而它失败的样子非常安静 —— 刷完能开机、能进 Linux、一切正常，只是菜单里的
 * A/B 槽救砖入口不存在。等到真需要救的时候才发现没刷上，那就晚了。
 *
 * 难在哪：recovery 是 Android boot image（头 `ANDROID!`），我们的 U-Boot 被 gzip 压过
 * （`out/u-boot.bin.gz`）塞在 kernel 段里，**直接扫字符串什么也扫不到**。
 * 所以要先找到 gzip 流、解开，再在解压结果里找两个串：
 *
 *   `U-Boot 20xx.xx (日期)`  —— 证明这一段是 U-Boot，而不是原厂的 Linux 内核
 *   `/dby-w09-kubuntu.itb`   —— 证明这个 U-Boot 是**我们编的**（里面有 boot_main 等环境变量）
 *
 * 原厂 recovery 里这两串都没有，所以三种结果的判据是互斥的。
 */
object Recovery {

    /**
     * recovery 的候选节点，按顺序试。
     *
     * 这两条路不是「随便挑一个」：
     * - `/dev/block/by-name/…` 是鸿蒙（和 Android 12+）真正的 uevent 节点，实测
     *   `recovery -> /dev/block/sda19`，**只有这一条能用**；
     * - `/dev/disk/by-partlabel/…` 是标准 udev 的 partlabel 链接，本机根本没有这个目录
     *   （`ls: No such file or directory`）。
     *
     * 之前只写死后者，结果界面永远显示「U-Boot 读不到」—— 而且看着像没刷成功，
     * 实际上 recovery 早就刷好了（`dby-recovery.sh verify` 在 Linux 里头验过）。
     */
    private val NODES = listOf(
        "/dev/block/by-name/recovery",
        "/dev/disk/by-partlabel/recovery",
    )
    private const val SNIFF_BYTES = 4 * 1024 * 1024   // kernel 段在前几 MB 内，够用
    private const val MAX_INFLATE = 2 * 1024 * 1024

    /**
     * 刷之前留底的位置。放在 /data/local/tmp 而不是 App 私有目录：
     * 它是 root 的 dd 写的，App 目录（app_data_file）root 写不进去。
     * 100 MB 的 recovery，不算大，留着比删掉有用。
     */
    private const val PREV = "/data/local/tmp/w09/recovery-prev.img"

    enum class Kind { OURS, STOCK, UNKNOWN, NO_ROOT }

    data class Info(
        val kind: Kind,
        val version: String,
        val buildTime: String,
        val message: String,
    ) {
        val label: String
            get() = when (kind) {
                Kind.OURS -> version.ifEmpty { "U-Boot" }
                Kind.STOCK -> "原厂 recovery"
                Kind.UNKNOWN -> "判不出来"
                Kind.NO_ROOT -> "读不到"
            }
    }

    fun inspect(cacheDir: File): Info = try {
        doInspect(cacheDir)
    } catch (e: Exception) {
        Info(Kind.UNKNOWN, "", "", "读 recovery 时出错：${e.message}")
    }

    /**
     * 找 recovery 的真实块节点。返回 null 表示读不到（没 root / 不在这一代分区表上）。
     *
     * 逐个候选试到能 blockdev 为止。readlink 只用于把结果写成真实节点（报错信息里好认），
     * 不参与判定 —— 判据是「blockdev 能不能报出大小」。
     */
    private fun locate(): Pair<String, String>? {
        var probeOut = ""
        for (cand in NODES) {
            val real = Shell.run(
                "readlink -f ${Shell.q(cand)} 2>/dev/null || echo ${Shell.q(cand)}", 10,
            ).text.trim().ifEmpty { cand }
            val p = Shell.run("blockdev --getsize64 ${Shell.q(real)} 2>&1", 15)
            if (p.ok) return real to probeOut
            if (probeOut.isEmpty()) probeOut = p.text.trim()
        }
        return null
    }

    private fun doInspect(cacheDir: File): Info {
        val hit = locate()
        if (hit == null) {
            return Info(
                Kind.NO_ROOT, "", "",
                "读不到 recovery 分区（试过 ${NODES.joinToString("、")}）。",
            )
        }
        val node = hit.first

        val f = File(cacheDir, "recovery-head.bin")
        cleanTmp(f)
        val r = Shell.run(
            "dd if=${Shell.q(node)} of=${Shell.q(f.absolutePath)} bs=65536 count=${SNIFF_BYTES / 65536} conv=fsync 2>&1",
            timeoutSec = 40,
        )
        if (!r.ok || !f.exists()) {
            cleanTmp(f)
            return Info(Kind.UNKNOWN, "", "", "复制 recovery 头部失败：${r.text.trim()}")
        }
        val buf = try {
            f.readBytes()
        } catch (e: Exception) {
            cleanTmp(f)
            return Info(Kind.UNKNOWN, "", "", "读不出临时文件：${e.message}")
        }
        cleanTmp(f)

        val text = inflateKernel(buf) ?: return Info(
            Kind.STOCK, "", "",
            "recovery 里的 kernel 段不是 U-Boot（解不开或没有 U-Boot 标识），这是原厂 recovery。",
        )

        // 两个正则都必须显式排除 \u0000：二进制里的字符串表是 NUL 分隔的，
        // 而 `\s` **不包含** NUL —— 用 `[^\s(]*` 会一路跨过几个字符串抓到垃圾
        // （实测第一个 "U-Boot 20" 命中是 rodata 里的版本号常量，后面紧跟 \u0000）。
        val ver = Regex("U-Boot (\\d{4}\\.\\d{2}[0-9A-Za-z.\\-]*)").find(text)
            ?: return Info(
                Kind.STOCK, "", "",
                "kernel 段能解开，但不是 U-Boot。原厂 recovery。",
            )
        val whenStr = Regex("U-Boot \\d{4}\\.\\d{2}[0-9A-Za-z.\\-]* \\(([^)\\u0000\\n]{4,60})\\)")
            .find(text)?.groupValues?.get(1) ?: ""

        val ours = text.contains("/dby-w09-kubuntu.itb")
        return if (ours) {
            Info(
                Kind.OURS, ver.groupValues[1], whenStr,
                "recovery 里是我们的 U-Boot ${ver.groupValues[1]}（$whenStr），带 A/B 槽救砖入口。",
            )
        } else {
            Info(
                Kind.STOCK, ver.groupValues[1], whenStr,
                "recovery 里是 U-Boot ${ver.groupValues[1]}，但没有 dby-w09 的启动配置 —— " +
                    "不是这一套，刷一遍再验。",
            )
        }
    }

    /**
     * 在 boot image 里找出 gzip 流并解开，返回可搜索的文本。
     *
     * 不解析 `ANDROID!` 头是有意的：v0–v4 四种头布局不同，Huawei 还可能改字段；
     * 而 gzip 的魔数 `1f 8b 08` 只有一种含义。找到就从那里解，解不开就换下一个候选。
     */
    /**
     * 把 [src] 写进 recovery 分区，并当场验到底。
     *
     * 这是整条链上唯一「写坏了还能救回来」的一步 —— 只要 ABL 能起来，刷坏的 recovery
     * 不会变砖（它会自己回鸿蒙）。但也正因为「看起来都正常」，失败必须自己报：
     * 写完立刻回读比对 + 重新解 boot image 确认里面是我们的 U-Boot，两条都过才返回 true。
     *
     * 刷之前留底一份到 [PREV]（只在文件不存在时做）。没有这一层，把 U-Boot 换成一个
     * 起不来的版本就只能上 fastboot 手刷，等于丢掉救砖的入口本身。
     */
    fun flash(src: String, cacheDir: File, onEvent: (Event) -> Unit): Boolean {
        onEvent(Event.Step("定位 recovery 分区"))
        val hit = locate() ?: return fail(onEvent, "读不到 recovery 分区（${NODES.joinToString("、")}）。")
        val node = hit.first

        val q = Shell.q(src)
        val size = Shell.run("stat -c %s $q 2>&1", 20).text
            .trim().toLongOrNull() ?: return fail(onEvent, "读不出 ${src.substringAfterLast('/')} 的大小。")
        val partSize = Shell.run("blockdev --getsize64 ${Shell.q(node)} 2>&1", 15).text
            .trim().toLongOrNull() ?: return fail(onEvent, "读不出 $node 的容量。")
        if (size <= 0 || size > partSize) {
            return fail(
                onEvent,
                "镜像 ${Fmt.bytes(size)} 比分区的 ${Fmt.bytes(partSize)} 大（或读不到），写不进去。",
            )
        }

        onEvent(Event.Step("校验源文件"))
        val want = sha(src) ?: return fail(onEvent, "算不出 sha256（sha256sum 不可用）。")
        onEvent(Event.Log("源 ${Fmt.bytes(size)}  ·  sha256 ${want.take(16)}…"))

        if (!Shell.run("[ -f ${Shell.q(PREV)} ] && echo Y", 10).text.contains("Y")) {
            onEvent(Event.Step("留底当前 recovery"))
            Shell.run("mkdir -p ${Shell.q(PREV.substringBeforeLast('/'))} 2>&1", 15)
            val b = Shell.run(
                "dd if=${Shell.q(node)} of=${Shell.q(PREV)} bs=1M conv=fsync status=none 2>&1", 300,
            )
            if (!b.ok) return fail(onEvent, "留底失败，拒绝刷：${b.text.trim().take(200)}")
            onEvent(Event.Log("已留底 ${PREV.substringAfterLast('/')}（${Fmt.bytes(partSize)}）"))
        }

        onEvent(Event.Step("写入 recovery"))
        onEvent(Event.Progress(5, 0, 0, 0))
        val w = Shell.run(
            "dd if=$q of=${Shell.q(node)} bs=1M conv=fsync,notrunc status=none 2>&1", 600,
        )
        if (!w.ok) return fail(onEvent, "写入失败：${w.text.trim().take(300)}")
        Shell.run("sync 2>&1", 180)
        onEvent(Event.Progress(85, size, 0, 0))

        onEvent(Event.Step("回读比对"))
        val have = shaRange(node, size)
        if (have == null || !have.equals(want, ignoreCase = true)) {
            return fail(
                onEvent,
                "回读不一致（写进去 ${want.take(16)}…，读回来 ${have?.take(16) ?: "读不出"}…）。" +
                    "重刷一次；反复不一致说明这个文件或这张 eMMC 有问题，别再用它。",
            )
        }
        onEvent(Event.Log("回读一致"))

        onEvent(Event.Step("确认里面是 U-Boot"))
        val info = inspect(cacheDir)
        if (info.kind != Kind.OURS) {
            return fail(onEvent, "写进去了，但内容不对：${info.message}")
        }
        onEvent(Event.Progress(100, size, 0, 0))
        onEvent(
            Event.Done(
                true,
                "已刷入 U-Boot ${info.version}（${info.buildTime}）。\n" +
                    "关机再开机，第一眼会看到启动菜单。",
            )
        )
        return true
    }

    private fun fail(onEvent: (Event) -> Unit, msg: String): Boolean {
        onEvent(Event.Done(false, msg))
        return false
    }

    private fun sha(path: String): String? {
        val r = Shell.run("sha256sum ${Shell.q(path)} 2>&1", 300)
        val v = r.text.trim().substringBefore(' ').trim()
        return if (v.length == 64) v.lowercase() else null
    }

    /** 只算分区前 n 字节 —— 分区比镜像大，尾巴那截不属于这次写入，不能一起算。 */
    private fun shaRange(part: String, n: Long): String? {
        val mb = (n + 1048575) / 1048576
        val r = Shell.run(
            "dd if=${Shell.q(part)} bs=1M count=$mb status=none | head -c $n | sha256sum 2>&1", 600,
        )
        val v = r.text.trim().substringBefore(' ').trim()
        return if (v.length == 64) v.lowercase() else null
    }

    private fun inflateKernel(buf: ByteArray): String? {
        var tried = 0
        var i = 0
        while (i < buf.size - 3 && tried < 4) {
            if (buf[i] == 0x1f.toByte() && buf[i + 1] == 0x8b.toByte() && buf[i + 2] == 0x08.toByte()) {
                tried++
                val out = try {
                    GZIPInputStream(ByteArrayInputStream(buf, i, buf.size - i), 1 shl 16).use { gz ->
                        val bo = ByteArrayOutputStream()
                        val chunk = ByteArray(1 shl 16)
                        while (bo.size() < MAX_INFLATE) {
                            val n = gz.read(chunk)
                            if (n <= 0) break
                            bo.write(chunk, 0, n)
                            // 找到标识就可以停 —— 没必要把 1 MB 全解出来
                            if (bo.size() > 65536) {
                                val s = String(bo.toByteArray(), Charsets.ISO_8859_1)
                                if (s.contains("U-Boot 20")) return s
                            }
                        }
                        bo
                    }
                } catch (e: Exception) {
                    null
                }
                if (out != null) {
                    val s = String(out.toByteArray(), Charsets.ISO_8859_1)
                    if (s.contains("U-Boot 20")) return s
                }
                i += 3
                continue
            }
            i++
        }
        return null
    }

    private fun cleanTmp(f: File) {
        if (f.exists() && !f.delete()) {
            Shell.run("rm -f ${Shell.q(f.absolutePath)}", timeoutSec = 10)
        }
    }
}
