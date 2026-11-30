package org.w09.linux

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * 把系统包下载到 [Config.WORK] 下。
 *
 * 为什么写盘要绕一道 `su cat >>`：4 GB 落在哪都不能落在 App 私有目录
 * （root 读它 EACCES），而 /sdcard 是 FUSE，写 4 GB 又慢又可能被 Scoped Storage
 * 挡。于是走「App 收字节 → su 的 stdin → cat 追加到 /data/local/tmp/w09」，
 * 一步到位、可续传、还能顺手算进度。
 *
 * 续传靠 Range：文件已有一半时从断点接着要，服务端若不认（回 200 而不是 206）
 * 就清空重来 —— 绝不把两段不同的内容拼在一起，那是最难查的一类损坏。
 */
class Downloader(
    /**
     * 候选地址，按顺序试第一个能用的。
     *
     * 为什么是列表而不是一个 URL：国内直连 GitHub Release 实测 **450 KB/s**
     * （1.46 GB 要 54 分钟），同一条链接套一层加速前缀是 **6.6 MB/s**（4 分钟）。
     * 差 14 倍，默认必须走加速；但加速站随时会挂，所以直连地址永远留在最后兜底。
     * 两个地址指向同一个文件，sha256 一致，换谁下都不影响后面校验。
     */
    private val urls: List<String>,
    private val dest: String,
    private val expectSha: String,
    private val expectSize: Long,
    private val onEvent: (Event) -> Unit,
) {

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    fun run() {
        onEvent(Event.Step("准备下载"))
        Shell.run("mkdir -p ${Shell.q(Config.WORK)} 2>&1", 20L)

        var have = sizeOf(dest)
        if (expectSize > 0 && have > expectSize) {
            onEvent(Event.Log("本地残片比目标还大，清掉重下"))
            Shell.run(": > ${Shell.q(dest)} 2>&1", 20L)
            have = 0
        }
        if (have > 0) onEvent(Event.Log("从 ${Fmt.bytes(have)} 处续传"))

        // 依次试候选：加速站优先，直连兜底。拿到 200/206 就定下来，不再换 ——
        // 中途换地址会把两段不同的 TCP 流拼进同一个文件。
        var conn: HttpURLConnection? = null
        var start = have
        val tried = mutableListOf<String>()
        for (u in urls) {
            val host = hostOf(u)
            val c = try {
                open(u, have)
            } catch (e: Exception) {
                tried += "$host：${e.message ?: e.javaClass.simpleName}"
                continue
            }
            val code = c.responseCode
            if (code in 200..206) {
                if (code == 200 && have > 0) {
                    // 服务端不认 Range：这一段是完整文件，必须从头覆盖，不能追加
                    onEvent(Event.Log("$host 不支持续传，从头下载"))
                    Shell.run(": > ${Shell.q(dest)} 2>&1", 20L)
                    start = 0
                }
                if (urls.size > 1) onEvent(Event.Log("走 $host"))
                conn = c
                break
            }
            c.disconnect()
            tried += "$host：HTTP $code"
        }
        val link = conn
        if (link == null) {
            onEvent(Event.Done(false, "连不上任何地址。\n" + tried.joinToString("\n")))
            return
        }

        val total = when {
            expectSize > 0 -> expectSize
            link.contentLengthLong > 0 -> start + link.contentLengthLong
            else -> 0L
        }

        val cat = try {
            ProcessBuilder("su", "-c", "cat >> ${Shell.q(dest)}")
                .redirectErrorStream(true).start()
        } catch (e: Exception) {
            link.disconnect()
            onEvent(Event.Done(false, "起不了 su：${e.message}"))
            return
        }
        // cat 的 stderr 也要有人读，否则缓冲写满它就不再读 stdin
        Thread {
            runCatching { cat.inputStream.bufferedReader().forEachLine { } }
        }.apply { isDaemon = true }.start()

        onEvent(Event.Step("下载系统包"))
        var written = start
        var lastTick = System.currentTimeMillis()
        var lastBytes = start
        var bps = 0L
        var failed: String? = null

        try {
            link.inputStream.use { input ->
                cat.outputStream.use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (cancelled) break
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= 400) {
                            val dt = (now - lastTick).coerceAtLeast(1)
                            bps = (written - lastBytes) * 1000 / dt
                            lastTick = now
                            lastBytes = written
                            val pct = if (total > 0) (written * 100 / total).toInt() else 0
                            val left = if (bps > 0 && total > written) (total - written) / bps else 0L
                            onEvent(Event.Progress(pct.coerceIn(0, 100), written, bps, left))
                        }
                    }
                }
            }
        } catch (e: Exception) {
            failed = e.message ?: e.javaClass.simpleName
        } finally {
            link.disconnect()
            runCatching { cat.waitFor(20L, TimeUnit.SECONDS) }
            if (cat.isAlive) cat.destroyForcibly()
        }

        if (cancelled) {
            onEvent(Event.Done(false, "已暂停下载（${Fmt.bytes(written)} 已保存，下次从断点继续）"))
            return
        }
        if (failed != null) {
            onEvent(Event.Done(false, "下载中断：$failed（${Fmt.bytes(written)} 已保存，可续传）"))
            return
        }

        val real = sizeOf(dest)
        if (total > 0 && real != total) {
            onEvent(Event.Done(false, "文件不完整：$real / $total 字节，重试可续传"))
            return
        }

        onEvent(Event.Step("校验 sha256"))
        if (expectSha.isNotBlank()) {
            val got = sha256(dest)
            if (got == null) {
                onEvent(Event.Done(false, "算不出校验值（sha256sum 不可用）"))
                return
            }
            if (!got.equals(expectSha, ignoreCase = true)) {
                onEvent(Event.Done(false, "校验不符：期望 ${expectSha.take(16)}…，实际 ${got.take(16)}…。文件已删除。"))
                Shell.run("rm -f ${Shell.q(dest)} 2>&1", 20L)
                return
            }
            onEvent(Event.Log("sha256 ${got.take(16)}… 一致"))
        } else {
            onEvent(Event.Log("清单里没有 sha256，跳过校验"))
        }

        onEvent(Event.Done(true, "下载完成 ${Fmt.bytes(real)}"))
    }

    // ── 细节 ───────────────────────────────────────────────────

    private fun sizeOf(path: String): Long {
        val r = Shell.run("stat -c %s ${Shell.q(path)} 2>/dev/null || echo 0", 15L)
        return r.text.trim().lineSequence().lastOrNull()?.toLongOrNull() ?: 0L
    }

    private fun sha256(path: String): String? {
        val r = Shell.run("sha256sum ${Shell.q(path)} 2>&1", 900L)
        val v = r.text.trim().substringBefore(' ').trim()
        return if (v.length == 64) v.lowercase() else null
    }

    private fun hostOf(u: String): String =
        runCatching { URL(u).host }.getOrDefault(u.take(40))

    /** 带 Range 的连接，自己跟跨主机重定向。 */
    private fun open(url: String, from: Long): HttpURLConnection {
        var cur = url
        repeat(6) {
            val c = (URL(cur).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 30000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "w09-linux-installer")
                // 关掉压缩：否则 Content-Length 是压缩后的，字节数就对不上了
                setRequestProperty("Accept-Encoding", "identity")
                if (from > 0) setRequestProperty("Range", "bytes=$from-")
            }
            when (val code = c.responseCode) {
                in 300..399 -> {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc == null) throw IllegalStateException("重定向没有 Location")
                    cur = if (loc.startsWith("http")) loc else URL(URL(cur), loc).toString()
                }
                else -> return c
            }
        }
        throw IllegalStateException("重定向太多次")
    }
}
