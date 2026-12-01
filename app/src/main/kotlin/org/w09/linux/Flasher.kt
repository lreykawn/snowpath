package org.w09.linux

import android.content.Context
import android.os.StatFs
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 从 rootfs.tar.zst 铺一张卡。
 *
 * 与旧的 dd 整镜像方式相比，这条路多了三步（写分区表、mkfs、mount），换来三件事：
 *
 *   1. **capability 不会丢**。自带静态 GNU tar 1.35（payload/bin/tar），`--xattrs` 能把
 *      security.capability 原样铺回（kwin_wayland / ping / start_kdeinit / powerdevil /
 *      ksgrd_network_helper / gst-ptp-helper 六个）。用鸿蒙的 toybox tar 会**静默**丢掉
 *      它们 —— 桌面还能起，但一堆功能慢慢不对，且没有任何报错。
 *   2. **分区一次按卡容量建到位**，不需要首启 growroot 再扩容。
 *   3. **改内容不用重做镜像**：换一个配置文件重打 tar.zst 是 3 分钟的事，
 *      而 img 要重新 mke2fs 二十万个文件再压一遍。
 *
 * 代价是客户端要懂分区和挂载 —— 但写完总要 mount 进去写账号、做校验，本来省不掉。
 */
class Flasher(
    private val ctx: Context,
    private val card: Cards.Card,
    private val image: Images.Image,
    private val account: Account.Fields,
    /** 已缓存的清单。只用来把「这个包应该是什么样」和「手上这份是什么样」摆在一起。 */
    private val catalog: Catalog.Snapshot? = null,
    private val onEvent: (Event) -> Unit,
) {

    @Volatile
    private var cancelled = false

    /**
     * 预检失败时，如果坏掉的这份包在清单里有同名条目，就把它挂在这儿。
     *
     * 界面拿到它可以直接给一个「用 App 重下」的按钮 —— 让用户自己去浏览器里再下一次
     * 1.6 GB，再踩一次同样的坑，是这条链上唯一没必要让人重复的劳动。
     */
    @Volatile
    var redownload: Catalog.Artifact? = null
        private set

    /** 预检通过时这个文件的样子。解包前再 stat 一次，变了就是被自己的写入过程动过。 */
    private var seenSize = 0L
    private var seenMtime = 0L

    fun cancel() {
        cancelled = true
    }

    companion object {
        private const val TOOLS = "/data/local/tmp/dby-tools"
        private const val MNT = "/data/local/tmp/dby-mnt"
        private const val RECEIPT = "/data/local/tmp/dby-flash.json"

        /** 分区起始 LBA。2048 × 512 = 1 MiB，和现役卡、U-Boot、mk-cardimg 全对齐。 */
        private const val START_LBA = 2048L
        private const val LABEL = "LINUX70ROOT"
    }

    private val dev: String get() = card.node
    private val part: String get() = card.node + "p1"

    fun run() {
        if (image.kind != Images.Kind.ZST) {
            fail("这个镜像不是 tar.zst（${image.name}）。写入只接受我们的 rootfs 包。")
            return
        }
        if (image.estimatedBytes > card.sizeBytes) {
            fail("镜像解压后约 ${Fmt.bytes(image.estimatedBytes)}，超过 SD 卡容量 ${Fmt.bytes(card.sizeBytes)}")
            return
        }

        if (!stageTools()) return

        // 0. 动卡之前只读预检。历史上的 verify 在 flash.sh 里，也就是**先 mkfs 再验**：
        //    包坏了照样把卡抹干净，用户拿到的是「卡空了 + 一串看不懂的退出码」。
        //    这一步放在最前面，包有问题时卡还是原样。
        if (!preflight()) return

        // 1. 卸挂载：鸿蒙可能把 p1 当「私有存储」挂着，不卸就 mkfs 不了
        if (!umountAll()) return

        // 2. 分区表：MBR 单分区，与现役卡逐字节同构（起始 2048、type 0x83）
        onEvent(Event.Step("写分区表"))
        if (!writeMbr()) return

        // 3. 文件系统
        // writeMbr 的 blockdev --rereadpt 会发 uevent，vold 可能把 p1 又挂上；
        // mkfs 前必须再卸一次，否则 mke2fs 报 `is mounted`。
        if (!umountAll()) return
        onEvent(Event.Step("创建 ext4 文件系统"))
        var mk = Shell.run(
            "mkfs.ext4 -F -L $LABEL -m 1 ${Shell.q(part)} 2>&1",
            timeoutSec = 300L,
        )
        var attempt = 1
        while (!mk.ok && attempt < 3 && busyLooksMounted(mk.text)) {
            onEvent(Event.Log("格式化时分区仍被系统占着，重新卸载后再试（第 $attempt 次）"))
            if (!umountAll()) return
            Thread.sleep(400)
            attempt++
            mk = Shell.run(
                "mkfs.ext4 -F -L $LABEL -m 1 ${Shell.q(part)} 2>&1",
                timeoutSec = 300L,
            )
        }
        if (!mk.ok) {
            val t = mk.text.trim()
            fail(
                if (busyLooksMounted(t))
                    "分区还被系统占着，格式化不了。拔一下 SD 卡再插回来，然后重试。"
                else "mkfs.ext4 失败：${t.take(400)}"
            )
            return
        }
        mk.text.lineSequence().filter { it.isNotBlank() }.toList().takeLast(3)
            .forEach { onEvent(Event.Log(it)) }
        if (cancelled) {
            fail("已取消（分区已重建，SD 卡上没有可用系统）")
            return
        }

        // 4. 挂载
        onEvent(Event.Step("挂载新分区"))
        val mt = Shell.run(
            "mkdir -p $MNT && mount -t ext4 -o rw ${Shell.q(part)} $MNT 2>&1",
            timeoutSec = 60L,
        )
        if (!mt.ok) {
            fail("挂载失败：${mt.text.trim().take(400)}")
            return
        }

        // 5. 解包
        val okUnpack = unpack()

        // 6. 账号（写 misc 分区的 BCB 区，首启由 dby-firstboot 读走）
        if (okUnpack && !cancelled) {
            onEvent(Event.Step("写入账号配置"))
            val acc = Account.write(ctx.cacheDir, account)
            onEvent(Event.Log(if (acc.ok) acc.message else "账号没写进 misc：${acc.message}"))
        }

        // 7. 卸载 + 落盘
        onEvent(Event.Step("落盘并卸载"))
        Shell.run("sync 2>&1", 120L)
        val um = Shell.run("umount $MNT 2>&1", 120L)
        if (!um.ok) onEvent(Event.Log("卸载警告：${um.text.trim().take(200)}"))

        if (cancelled) {
            fail("已取消（SD 卡上内容不完整，重新写一遍即可）")
            return
        }
        if (!okUnpack) {
            fail("解包失败，SD 卡上系统不完整。请重新写一遍。")
            return
        }
        onEvent(Event.Done(true, "已写入 ${image.name}"))
    }

    // ── 预检 ─────────────────────────────────────────────────────

    /**
     * 动卡之前把包验完。两条判据，缺一条都会让人以为「包坏了」：
     *
     * 1. **包不能躺在目标卡上**。`Images.scan()` 把 `/storage/<卡的卷标>/Download`
     *    也列进来（有人习惯把包先拷进卡里），而写卡第一步是重写 MBR + `mkfs.ext4`，
     *    包会跟着一起被抹掉。之后 `zstd -t` 读到的是 ext4 元数据，报「压缩流损坏」，
     *    现象是包看着坏了，实际是它被自己的写入过程格式化掉了。
     *
     *    判据用挂载点的设备号（`/proc/self/mountinfo` 第 3 字段）与目标卡比对，
     *    不看路径字符串：卡上的 vfat 会同时以 `/mnt/media_rw/XXXX-XXXX` 和
     *    `/storage/XXXX-XXXX` 两个名字出现，还可能是软链。
     * 2. **整条流能解完**。`zstd -t` 会走完帧尾的 XXH64，等价于「这个包是完整的」。
     * 3. **和清单里登记的那份是同一份**。前两条只说「本地这一份自洽」，说不了
     *    「它是我们发的那份」。外部拷入的副本长度对、魔数对、中段坏掉是最常见的
     *    一种损坏（多线程下载器拼错段、扩容卡回绕），只有 sha256 能定性。
     */
    private fun preflight(): Boolean {
        onEvent(Event.Step("校验系统包"))
        val src = Shell.run("readlink -f ${Shell.q(image.path)} 2>/dev/null", 15L).text.trim()
        if (src.isEmpty()) {
            fail("找不到系统包：${image.path}")
            return false
        }

        if (onTargetCard(src)) {
            fail(
                "系统包就在这张 SD 卡上（$src）。\n" +
                    "写卡会先重写分区表再格式化整张卡，包会被一起抹掉，所以不能从卡上读它自己。\n" +
                    "把包放到平板内置存储再试：App 内下载会存到 /data/local/tmp/w09，" +
                    "手动拷的话放 /sdcard/Download。"
            )
            return false
        }

        val known = knownArtifact(src)
        val size = Shell.run("stat -c %s ${Shell.q(src)} 2>/dev/null", 15L)
            .text.trim().toLongOrNull() ?: 0L

        // 长度先比：清单有登记值而长度不对，说明文件没下完，不必等 zstd 读到中段才知道
        if (known != null && known.size > 0 && size > 0 && size != known.size) {
            redownload = known
            fail(
                buildString {
                    append("这份系统包不完整，SD 卡没有被改动。\n")
                    append("本地 $size 字节，清单登记的 ${known.name} 是 ${known.size} 字节。\n")
                    append("下载没有走完，或者被截断过。用 App 重新下载可以续传，")
                    append("下完会核对 sha256，对不上直接删掉重下。")
                }
            )
            return false
        }

        val out = Shell.run("$TOOLS/bin/zstd -tq -- ${Shell.q(src)} 2>&1; echo RC=\$?", 1800L)
        val text = out.text.trim()
        val rc = Regex("""RC=(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        if (rc != 0) {
            val why = text.lineSequence()
                .filter { it.isNotBlank() && !it.startsWith("RC=") }
                .joinToString(" ").trim().take(300)
            val size = Shell.run("stat -c %s ${Shell.q(src)} 2>/dev/null", 15L).text.trim()
            val head = Shell.run("od -An -tx1 -N16 -- ${Shell.q(src)} 2>/dev/null", 15L).text.trim()
            val sum = sha256(src)
            when {
                // 与发布值一致却读不过：问题在读，不在包
                known != null && sum != null && sum == known.sha256 -> fail(
                    buildString {
                        append("这个包解不开（zstd 退出码 $rc），SD 卡没有被改动。\n")
                        append("但它的 sha256 与清单登记的 ${known.name} 完全一致（${sum.take(16)}…），\n")
                        append("文件本身是好的，是这块存储把它读坏了：扩容卡、坏块、")
                        append("或者包在外置卡上读了中途被拔过，都长这样。\n")
                        append("把包放到平板内置存储（/sdcard/Download）再写一次。\n")
                        if (why.isNotEmpty()) append("zstd：$why")
                    }
                )
                // 同名、长度对、头对、中段不对：下载或拷贝时写坏
                known != null && sum != null -> {
                    redownload = known
                    fail(
                        buildString {
                            append("这份系统包是坏的，SD 卡没有被改动。\n")
                            append("长度和文件头都对（$size 字节，开头 ${head.ifEmpty { "?" }}），")
                            append("中段内容与官方发布的不一致：\n")
                            append("  官方 sha256  ${known.sha256}\n")
                            append("  本地 sha256  $sum\n")
                            append("这是下载或拷贝过程中写坏的形态，不是卡的问题，也不是包本身有问题。\n")
                            append("点下面的「重新下载」，由 App 下到内置存储并逐字节核对；")
                            append("浏览器或第三方下载器的多线程分段只要错位一段就会得到这种文件。\n")
                            if (why.isNotEmpty()) append("zstd：$why")
                        }
                    )
                }
                else -> {
                    if (known != null) redownload = known
                    fail(
                        buildString {
                            append("这个包解不开（zstd 退出码 $rc），SD 卡没有被改动。\n")
                            append("文件 $size 字节，开头 16 字节：${head.ifEmpty { "?" }}\n")
                            if (sum != null) append("sha256 $sum\n")
                            if (known != null) append("清单登记的 ${known.name} 的 sha256 是 ${known.sha256}\n")
                            if (why.isNotEmpty()) append("zstd：$why\n")
                            append(
                                if (image.verified)
                                    "这份包在 App 的下载目录里，正常不会坏成这样，删掉它重新下载一次。"
                                else
                                    "这份包不在 App 的下载目录（${Config.WORK}），是外部拷入的，" +
                                        "不经过下载时的 sha256 核对。改在 App 内下载更稳。"
                            )
                        }
                    )
                }
            }
            return false
        }

        seenSize = size
        seenMtime = Shell.run("stat -c %Y ${Shell.q(src)} 2>/dev/null", 15L)
            .text.trim().toLongOrNull() ?: 0L
        onEvent(Event.Log("包完整：${Fmt.bytes(image.sizeBytes)}，zstd 校验通过"))
        return true
    }

    /** 清单里与这个文件名对应的条目（要求登记了 sha256，否则没有可比的东西）。 */
    private fun knownArtifact(src: String): Catalog.Artifact? {
        val name = src.substringAfterLast('/')
        return catalog?.rootfs?.firstOrNull { it.sha256.isNotBlank() && it.name == name }
    }

    private fun sha256(path: String): String? {
        val r = Shell.run("sha256sum ${Shell.q(path)} 2>/dev/null", 900L)
        val v = r.text.trim().substringBefore(' ').trim()
        return if (v.length == 64) v.lowercase() else null
    }

    /**
     * 这个文件是不是躺在要格式化的那张卡上。
     *
     * 主判据是设备号。`mountinfo` 查不到时（卡刚插上还没被 vold 挂，或用户刚卸过）
     * 用 `df` 的挂载源兜底 —— 它给的是分区节点名，含 `mmcblk1` 就是这张卡。
     */
    private fun onTargetCard(src: String): Boolean {
        val nos = devNos()
        if (nos.isNotEmpty()) {
            val d = mountDevNo(src)
            if (d != null && d in nos) return true
        }
        val dfsrc = Shell.run(
            "df -P ${Shell.q(src)} 2>/dev/null | tail -n 1 | awk '{print \$1}'",
            15L,
        ).text.trim()
        val base = dev.substringAfterLast('/')
        return base.isNotEmpty() && dfsrc.contains(base)
    }


    /** 路径所在挂载点的设备号 `major:minor`。取最长前缀匹配，忽略找不到的情况。 */
    private fun mountDevNo(path: String): String? {
        val mi = Shell.run("cat /proc/self/mountinfo 2>/dev/null", 20L).text
        var best: String? = null
        var bestLen = -1
        for (line in mi.lineSequence()) {
            val f = line.split(' ')
            if (f.size < 5) continue
            val mp = f[4].replace("\\040", " ")
            val hit = path == mp || path.startsWith(if (mp.endsWith("/")) mp else "$mp/")
            if (hit && mp.length > bestLen) {
                bestLen = mp.length
                best = f[2]
            }
        }
        return best
    }

    // ── 工具与分区 ───────────────────────────────────────────────

    /**
     * 把这张卡上所有挂载点摘掉，并**确认真的摘干净了**再往下走。
     *
     * 判据必须是**设备号（major:minor）**，不能是路径字符串。原因有两个：
     *   1. Android 的 `/dev/block/mmcblk1p1` 是符号链接，vold 挂载时 source 记的是
     *      realpath（`/dev/block/platform/.../mmcblk1p1`）。拿短路径去 `/proc/mounts`
     *      做 `$1==d` 永远比不中 —— 自以为卸干净了，`mke2fs` 按设备号一查却报
     *      `/dev/block/mmcblk1p1 is mounted; will not make a filesystem here!`，
     *      同时 `blockdev --rereadpt` 报 `Device or resource busy`。
     *   2. 鸿蒙的 vold 会在 uevent 之后自动重挂，卸一轮不等于稳定干净。
     *
     * 所以：按 `/sys/class/block/<name>/dev` 取设备号，扫 `/proc/self/mountinfo`
     * 第 3 字段（就是 major:minor）匹配，卸完复核，最多三轮。整盘和每个分区都算。
     *
     * 判据仍不看 umount 的退出码 —— 忙的时候它会返回 0 但什么也没做。
     */
    private fun umountAll(): Boolean {
        onEvent(Event.Step("卸载 SD 卡上已有挂载"))
        val nos = devNos()
        if (nos.isEmpty()) return true

        repeat(3) { round ->
            val pts = mountedPoints(nos)
            if (pts.isEmpty() && round > 0) return true
            for (m in pts) {
                Shell.run("umount ${Shell.q(m)} 2>&1 || umount -l ${Shell.q(m)} 2>&1", 30L)
                onEvent(Event.Log("已卸载 $m"))
            }
            // 设备节点再兜一次；-l 是懒卸载，专治鸿蒙那边的 FUSE 残留
            Shell.run("umount ${Shell.q(part)} 2>&1; umount -l ${Shell.q(part)} 2>&1", 30L)
            Thread.sleep(if (round == 0) 250L else 400L)
        }

        val left = mountedPoints(nos)
        if (left.isNotEmpty()) {
            fail("${left.first()} 还挂着卸不掉。把 SD 卡拔出来再插回去，然后重试。")
            return false
        }
        return true
    }

    /** 整盘与每个分区的设备号 "major:minor"，取自 sysfs，按设备节点而非路径。 */
    private fun devNos(): List<String> {
        val bases = linkedSetOf<String>()
        bases.add(part.substringAfterLast('/'))
        bases.add(dev.substringAfterLast('/'))
        card.parts.forEach { bases.add(it.node.substringAfterLast('/')) }
        return bases.mapNotNull { b ->
            Shell.run("cat /sys/class/block/$b/dev 2>/dev/null", 10L)
                .text.trim().takeIf { it.matches(Regex("""\d+:\d+""")) }
        }
    }

    /** 按设备号扫 /proc/self/mountinfo，返回仍挂着的挂载点。 */
    private fun mountedPoints(nos: List<String>): List<String> {
        val cond = nos.joinToString(" || ") { "\$3==\"$it\"" }
        val out = Shell.run(
            "awk '$cond {print \$5}' /proc/self/mountinfo 2>/dev/null",
            20L,
        ).text
        return out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    }

    /** mke2fs 的「分区还挂着」文案：1.45.x 是 `is mounted`，新版是 `apparently in use`。 */
    private fun busyLooksMounted(s: String): Boolean =
        s.contains("is mounted") || s.contains("apparently in use") ||
            s.contains("Device or resource busy")

    /**
     * 把 assets/payload 下的静态 tar/zstd 与 flash.sh 摊到 /data/local/tmp/dby-tools。
     *
     * 为什么落到 /data/local/tmp 而不是 filesDir：App 私有目录是 app_data_file，
     * magisk 的 root 子进程读它会 EACCES（报「open failed」，看起来像文件不存在）。
     * /data/local/tmp 是 shell_data_file，root 读写无障碍。
     *
     * App 对那个目录没有写权限，所以数据走 su 的 stdin 灌进去。
     */
    private fun stageTools(): Boolean {
        onEvent(Event.Step("准备解包工具"))
        val mk = Shell.run("rm -rf $TOOLS && mkdir -p $TOOLS/bin 2>&1", 30L)
        if (!mk.ok) {
            fail("建不了 $TOOLS：${mk.text.trim().take(200)}")
            return false
        }
        val files = listOf(
            "bin/tar" to 755,
            "bin/zstd" to 755,
            "flash.sh" to 755,
            "unpack.sh" to 755,
        )
        for ((rel, mode) in files) {
            val p = try {
                ProcessBuilder(
                    "su", "-c",
                    "cat > $TOOLS/$rel; chmod $mode $TOOLS/$rel",
                ).redirectErrorStream(true).start()
            } catch (e: Exception) {
                fail("起不了 su：${e.message}")
                return false
            }
            try {
                ctx.assets.open("payload/$rel").use { input ->
                    p.outputStream.use { input.copyTo(it) }
                }
            } catch (e: Exception) {
                p.destroyForcibly()
                fail("读不到内置 payload/$rel：${e.message}")
                return false
            }
            if (!p.waitFor(60L, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly()
                fail("写不进 $TOOLS/$rel")
                return false
            }
        }
        // 自证：真能 exec 才算数（静态 aarch64，缺 loader 会在这里暴露）
        val v = Shell.run("$TOOLS/bin/zstd --version 2>&1 | head -1; $TOOLS/bin/tar --version 2>&1 | head -1", 30L)
        v.text.lineSequence().filter { it.isNotBlank() }.forEach { onEvent(Event.Log(it)) }
        if (!v.text.contains("GNU tar")) {
            fail("内置 tar 跑不起来：${v.text.trim().take(300)}")
            return false
        }
        return true
    }

    /**
     * MBR 单分区，与现役卡同构：LBA 2048 起、type 0x83。
     *
     * 不用 sgdisk 建 GPT 是有意的 —— 现役卡就是 MBR，U-Boot 的 `ext4load mmc 0:1`
     * 已经在这块板上实机跑通；换成 GPT 等于让用户当第一个测试者。
     */
    private fun writeMbr(): Boolean {
        val totalSectors = card.sizeBytes / 512
        if (totalSectors <= START_LBA + 2048) {
            fail("SD 卡容量异常（${card.sizeBytes} B），不敢写")
            return false
        }
        val sizeLba = (totalSectors - START_LBA).coerceAtMost(0xFFFFFFFFL)
        val mbr = ByteArray(512)
        val e = 446 // 第一个分区表项
        mbr[e] = 0x00                                   // 非活动分区
        mbr[e + 1] = 0xFE.toByte()                      // CHS 起始（LBA 模式忽略，取习惯值）
        mbr[e + 2] = 0xFF.toByte()
        mbr[e + 3] = 0xFF.toByte()
        mbr[e + 4] = 0x83.toByte()                      // Linux
        mbr[e + 5] = 0xFE.toByte()                      // CHS 结束
        mbr[e + 6] = 0xFF.toByte()
        mbr[e + 7] = 0xFF.toByte()
        putLe32(mbr, e + 8, START_LBA)
        putLe32(mbr, e + 12, sizeLba)
        mbr[510] = 0x55
        mbr[511] = 0xAA.toByte()

        if (!ddStdin(mbr, dev, 512, 0)) {
            fail("写 MBR 失败（设备写保护？）")
            return false
        }
        // LBA1 上可能躺着上一版的 GPT 头（现役卡就有）。不清掉，某些工具会去解析
        // 那份残缺表并把卡判成 GPT —— 保持 MBR 与 GPT 双干净。
        ddStdin(ByteArray(512), dev, 512, 1)

        val rp = Shell.run("blockdev --rereadpt ${Shell.q(dev)} 2>&1", 30L)
        if (!rp.ok) onEvent(Event.Log("重读分区表：${rp.text.trim().take(120)}（继续）"))

        // 等分区节点出现。mmcblk 的 partx 是异步的，立刻 mkfs 会 ENOENT。
        // 注意不能写 repeat(20){ ... return@repeat } —— 那只是 continue，会白等 5 秒。
        var appeared = false
        for (i in 0 until 20) {
            if (Shell.run("[ -b ${Shell.q(part)} ] && echo Y", 10L).text.contains("Y")) {
                appeared = true
                break
            }
            Thread.sleep(250)
        }
        if (!appeared) {
            fail("分区节点 $part 没出现。拔插一次 SD 卡再试。")
            return false
        }
        return true
    }

    private fun ddStdin(data: ByteArray, of: String, bs: Int, seek: Int): Boolean {
        val p = try {
            ProcessBuilder(
                "su", "-c",
                "dd of=${Shell.q(of)} bs=$bs seek=$seek conv=fsync,notrunc 2>&1",
            ).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return false
        }
        return try {
            p.outputStream.use { it.write(data) }
            p.waitFor(30L, TimeUnit.SECONDS) && p.exitValue() == 0
        } catch (e: Exception) {
            p.destroyForcibly()
            false
        }
    }

    private fun putLe32(b: ByteArray, at: Int, v: Long) {
        b[at] = (v and 0xFF).toByte()
        b[at + 1] = ((v shr 8) and 0xFF).toByte()
        b[at + 2] = ((v shr 16) and 0xFF).toByte()
        b[at + 3] = ((v shr 24) and 0xFF).toByte()
    }

    // ── 解包 ────────────────────────────────────────────────────

    private fun unpack(): Boolean {
        onEvent(Event.Step("解包系统"))

        // 预检到这里隔了一次分区重建。包若在目标卡上，此刻已经被格式化掉了：
        // 长度或 mtime 一变就是这件事，直接说出来，不要让用户去读 zstd 的退出码。
        val nowSize = Shell.run("stat -c %s ${Shell.q(image.path)} 2>/dev/null", 15L)
            .text.trim().toLongOrNull() ?: 0L
        val nowMtime = Shell.run("stat -c %Y ${Shell.q(image.path)} 2>/dev/null", 15L)
            .text.trim().toLongOrNull() ?: 0L
        if (seenSize > 0 && (nowSize != seenSize || nowMtime != seenMtime)) {
            fail(
                "系统包在写卡过程中被改动：校验时 $seenSize 字节，现在 $nowSize 字节。\n" +
                    "这只会在包位于目标 SD 卡上时发生 —— 分区表被重写，包跟着没了。\n" +
                    "把包放到平板内置存储（/sdcard/Download 或 App 内下载），再写一次。"
            )
            return false
        }

        val cmd = "sh $TOOLS/flash.sh $TOOLS ${Shell.q(image.path)} $MNT"
        val p = try {
            ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        } catch (e: Exception) {
            fail("起不了解包进程：${e.message}")
            return false
        }

        // 进度靠量目标分区已用空间，不靠脚本吐百分比。
        // zstd --progress 是 \r 原地刷新，按行读会一直堵在 BufferedReader 里等 \n，
        // 进度条就再也不动 —— 之前那条「界面卡住但盘还在写」就是这么来的。
        // statfs 是常数开销，读到的就是真实落盘量。
        val stop = AtomicBoolean(false)
        val ticker = Thread {
            val started = System.currentTimeMillis()
            var lastPct = -1
            while (!stop.get()) {
                try {
                    val st = StatFs(MNT)
                    val used = st.blockSizeLong * (st.blockCountLong - st.availableBlocksLong)
                    val pct = (used * 100 / image.estimatedBytes).toInt().coerceIn(0, 99)
                    if (pct != lastPct) {
                        lastPct = pct
                        val ms = (System.currentTimeMillis() - started).coerceAtLeast(1)
                        onEvent(Event.Progress(pct, used, used * 1000 / ms, 0L))
                    }
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(400L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }.apply { isDaemon = true; start() }

        val errs = StringBuilder()
        val reader = Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { raw ->
                    val line = raw.trim()
                    when {
                        line.startsWith("STAGE ") -> {
                            val s = line.removePrefix("STAGE ").trim()
                            if (s == "done") onEvent(Event.Step("解包完成")) else
                                onEvent(Event.Step(if (s == "verify") "校验压缩流" else "解包系统"))
                        }
                        line.startsWith("NOT_EMPTY ") ->
                            synchronized(errs) { errs.append("目标分区非空（${line.removePrefix("NOT_EMPTY ")}），拒绝覆盖\n") }
                        line.startsWith("VERIFY_FAIL") ->
                            synchronized(errs) { errs.append("压缩流损坏（zstd 退出码 ${line.removePrefix("VERIFY_FAIL").trim()}）\n") }
                        line.startsWith("VERIFY_WHY") -> {
                            val t = line.removePrefix("VERIFY_WHY").trim()
                            if (t.isNotEmpty()) synchronized(errs) { errs.append("zstd：$t\n") }
                        }
                        line.startsWith("VERIFY_SIZE") ->
                            synchronized(errs) { errs.append("文件 ${line.removePrefix("VERIFY_SIZE").trim()} 字节") }
                        line.startsWith("VERIFY_HEAD") -> {
                            val t = line.removePrefix("VERIFY_HEAD").trim()
                            synchronized(errs) { errs.append(if (t.isEmpty()) "\n" else "，开头 16 字节：$t\n") }
                        }
                        line.startsWith("RESULT ") -> {
                            onEvent(Event.Log(line))
                            synchronized(errs) { errs.append(line + "\n") }
                        }
                        line == "DONE" -> onEvent(Event.Log(line))
                        line.isNotBlank() -> onEvent(Event.Log(line))
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val finished = p.waitFor(30L, TimeUnit.MINUTES)
        stop.set(true)
        if (!finished) {
            p.destroyForcibly()
            fail("解包超过 30 分钟没有结束，已中止")
            return false
        }
        reader.join(1500)
        val code = p.exitValue()
        if (code != 0) {
            val detail = synchronized(errs) { errs.toString() }.trim()
            fail(if (detail.isNotEmpty()) detail else "解包脚本退出码 $code")
            return false
        }
        onEvent(Event.Progress(100, image.estimatedBytes, 0L, 0L))
        return true
    }

    private fun fail(msg: String) {
        onEvent(Event.Done(false, msg))
    }
}
