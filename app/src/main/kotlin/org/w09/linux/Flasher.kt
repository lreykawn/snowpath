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
    private val onEvent: (Event) -> Unit,
) {

    @Volatile
    private var cancelled = false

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

        // 1. 卸挂载：鸿蒙可能把 p1 当「私有存储」挂着，不卸就 mkfs 不了
        if (!umountAll()) return

        // 2. 分区表：MBR 单分区，与现役卡逐字节同构（起始 2048、type 0x83）
        onEvent(Event.Step("写分区表"))
        if (!writeMbr()) return

        // 3. 文件系统
        onEvent(Event.Step("创建 ext4 文件系统"))
        val mk = Shell.run(
            "mkfs.ext4 -F -L $LABEL -m 1 ${Shell.q(part)} 2>&1",
            timeoutSec = 300L,
        )
        if (!mk.ok) {
            val t = mk.text.trim()
            fail(
                if (t.contains("apparently in use"))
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

    // ── 工具与分区 ───────────────────────────────────────────────

    /**
     * 把这张卡上所有挂载点摘掉，并**确认真的摘干净了**再往下走。
     *
     * 只 umount 设备节点是不够的，两个真实的坑：
     *   1. 鸿蒙会把外置卡挂成「私有存储」（/storage/XXXX-XXXX），source 是同一个分区；
     *   2. 上一轮如果崩在解包中途，/data/local/tmp/dby-mnt 会一直挂着。
     * 只要还剩一个挂载点，mke2fs 就报
     *   `/dev/block/mmcblk1p1 is apparently in use by the system`
     * 而那句错误完全看不出是「没卸干净」，只会让人以为是卡有问题。
     *
     * 判据也不能用 umount 的退出码 —— 忙的时候它会返回 0 但什么也没做。
     * 唯一可信的是再看一眼 /proc/mounts。
     */
    private fun umountAll(): Boolean {
        onEvent(Event.Step("卸载 SD 卡上已有挂载"))
        val devs = linkedSetOf(part).also { s -> card.parts.forEach { s.add(it.node) } }

        for (d in devs) {
            val mps = Shell.run(
                "awk -v d=${Shell.q(d)} '${'$'}1==d {print ${'$'}2}' /proc/mounts 2>/dev/null",
                20L,
            ).text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

            for (m in mps) {
                val r = Shell.run(
                    "umount ${Shell.q(m)} 2>&1 || umount -l ${Shell.q(m)} 2>&1",
                    30L,
                )
                onEvent(Event.Log(if (r.ok) "已卸载 $m" else "卸载 $m：${r.text.trim().take(120)}"))
            }
            // 按设备再兜一次；-l 是懒卸载，专治鸿蒙那边的 FUSE 残留
            Shell.run("umount ${Shell.q(d)} 2>&1", 30L)
            Shell.run("umount -l ${Shell.q(d)} 2>&1", 30L)
        }

        val stuck = devs.filter { d ->
            val n = Shell.run(
                "awk -v d=${Shell.q(d)} '${'$'}1==d' /proc/mounts 2>/dev/null | wc -l",
                20L,
            ).text.trim().toIntOrNull() ?: 0
            n > 0
        }
        if (stuck.isNotEmpty()) {
            fail("${stuck.first().substringAfterLast('/')} 还挂着卸不掉。把 SD 卡拔出来再插回去，然后重试。")
            return false
        }
        return true
    }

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
