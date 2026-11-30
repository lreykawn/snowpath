package org.w09.linux

import java.io.File

/**
 * 把用户在 App 里填的账号交给「卡里那套 Linux」。
 *
 * 为什么走 misc 而不是直接写卡上的 ext4：鸿蒙的内核大概率没编 ext4，
 * `mount -t ext4` 在那边能不能成是未知数。而 misc 是**裸块设备**，
 * dd 就完事 —— 而且 App 本来就要往它的前 4 KB 写 BCB，同一条路。
 *
 * 分区 2 MB，前 4 KB 归 BCB（实际只用到 32 字节），后面全零。载荷从 4096 开始放，
 * 首启由 `dby-firstboot` 取走、应用、**立刻清零**。所以它只是「过渡信使」，
 * 不是存储 —— 断电重启取不到就再填一遍，不会有半截状态害人。
 *
 * 格式是纯文本，一眼能看懂、能手工造：
 *
 *     DBYACCT1 <len 8 位十六进制> <crc32 8 位十六进制>\n
 *     user=alice\n
 *     host=matepad\n
 *     password=xxxxx\n
 *
 * 带 CRC 是因为 dd 到块设备没有任何回执 —— 写完必须读回来自己验。
 */
object Account {

    /** 载荷区起点。BCB 占前 4 KB，这里是它之后的第一块空白。 */
    const val OFFSET = 4096L

    private const val MAGIC = "DBYACCT1"
    private const val MAX_PAYLOAD = 3500

    data class Fields(
        val user: String,
        val password: String,
        val host: String,
        val fullName: String = "",
        val locale: String = "zh_CN.UTF-8",
        val timezone: String = "Asia/Shanghai",
    )

    data class Result(val ok: Boolean, val message: String)

    /** 用户名：小写字母开头，允许数字/下划线/连字符，2–32。跟 useradd 的限制对齐。 */
    private val USER_RE = Regex("^[a-z_][a-z0-9_-]{1,31}$")

    /** 主机名：RFC 1123，且不能全是数字。 */
    private val HOST_RE = Regex("^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$")

    /** locale：语言_地区.编码 */
    private val LOCALE_RE = Regex("^[a-z]{2,3}_[A-Z]{2}\\.[A-Za-z0-9-]+$")

    /** 时区：Area/City，允许多级（America/Argentina/Buenos_Aires） */
    private val TZ_RE = Regex("^[A-Za-z][A-Za-z0-9_+-]*(/[A-Za-z0-9_+-]+)*$")

    /**
     * 空字符串 = 通过。
     *
     * 校验放在写卡之前而不是之后：卡写完才发现用户名不合法，只能重写一遍整张卡。
     * 密码只查长度和字符集 —— 复杂度要求属于「建议」，不该由安装器替用户决定，
     * 但密码要经过 `chpasswd` 的管道和 misc 的明文区，控制字符必须挡掉。
     */
    fun validate(f: Fields): String {
        // 空字段单独说，别拿规则话术顶上去 —— 「用户名只能用 2–32 个小写字母…」
        // 对着一个空框说，等于没说。
        if (f.user.isEmpty()) return "还没填用户名。"
        if (!USER_RE.matches(f.user)) {
            return "用户名只能用 2–32 个小写字母、数字、下划线或连字符，且以字母或下划线开头。"
        }
        if (f.host.isEmpty()) return "主机名不能为空。"
        if (!HOST_RE.matches(f.host)) {
            return "主机名只能用字母、数字和连字符，不能以连字符开头或结尾（最长 63）。"
        }
        if (f.password.length < 8) return "密码至少 8 位。"
        if (f.password.length > 128) return "密码最长 128 位。"
        // chpasswd 按行读、misc 载荷也按行解析：换行会把一条记录拆成两条
        if (f.password.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return "密码不能包含换行或控制字符。"
        }
        // 载荷按「第一个 = 」切分，所以值里带 = 是安全的；只有首尾空格会被 sh 的 read 吃掉
        if (f.password != f.password.trim()) {
            return "密码不能以空格开头或结尾。"
        }
        if (f.fullName.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return "全名不能包含换行。"
        }
        // locale / timezone 会被拼进 chroot 里的路径和 locale-gen 参数，只允许安全字符
        if (!LOCALE_RE.matches(f.locale)) return "语言设置不合法（形如 zh_CN.UTF-8）。"
        if (!TZ_RE.matches(f.timezone)) return "时区不合法（形如 Asia/Shanghai）。"
        return ""
    }

    fun encode(f: Fields): ByteArray {
        val body = buildString {
            append("user=").append(f.user).append('\n')
            append("host=").append(f.host).append('\n')
            append("password=").append(f.password).append('\n')
            if (f.fullName.isNotEmpty()) append("fullname=").append(f.fullName).append('\n')
            append("locale=").append(f.locale).append('\n')
            append("timezone=").append(f.timezone).append('\n')
        }.toByteArray(Charsets.UTF_8)
        val head = "$MAGIC ${"%08x".format(body.size)} ${"%08x".format(crc32(body))}\n"
            .toByteArray(Charsets.US_ASCII)
        return head + body
    }

    /**
     * 写进 misc 并读回校验。
     *
     * 临时文件先由 App 建（App 是属主，读写在自家 cacheDir 里），再让 root 的 dd 读它 ——
     * 方向跟重建 GPT 时正好相反。那边是 root 先建、App 后写，结果 App 被 EACCES 挡死；
     * 这里 App 自己建自己删，不存在那个坑。
     */
    fun write(cacheDir: File, f: Fields): Result {
        val err = validate(f)
        if (err.isNotEmpty()) return Result(false, err)

        val blob = encode(f)
        if (blob.size > MAX_PAYLOAD) return Result(false, "账号配置过长（${blob.size} 字节）。")

        val misc = Bcb.miscNode()
        val size = Shell.run("blockdev --getsize64 ${Shell.q(misc)} 2>&1", 15)
        if (!size.ok) return Result(false, "找不到 misc 分区（$misc）：${size.text.trim()}")
        val bytes = size.text.trim().toLongOrNull() ?: return Result(false, "读不出 misc 容量。")
        if (bytes < OFFSET + blob.size + 64) {
            return Result(false, "misc 只有 $bytes 字节，放不下账号配置（需要 ${OFFSET + blob.size}）。")
        }

        val tmp = File(cacheDir, "account.bin")
        try {
            tmp.writeBytes(blob)
        } catch (e: Exception) {
            return Result(false, "写临时文件失败：${e.message}")
        }

        val w = Shell.run(
            "dd if=${Shell.q(tmp.absolutePath)} of=${Shell.q(misc)} bs=1 seek=$OFFSET conv=notrunc,fsync 2>&1",
            timeoutSec = 30,
        )
        if (!w.ok) {
            cleanTmp(tmp)
            return Result(false, "写 misc 失败：${w.text.trim()}")
        }

        val back = readBack(cacheDir, misc, blob.size)
        cleanTmp(tmp)

        if (back == null) return Result(false, "写入后读不回 misc 的内容，账号配置没确认到位。")
        if (!back.contentEquals(blob)) {
            return Result(false, "读回内容与写入不一致。misc 可能写保护。")
        }
        return Result(true, "账号配置已写入（${f.user}@${f.host}，首启生效）")
    }

    /** 读回 self 自己的载荷（用于「卡状态」显示：有没有配过账号）。 */
    fun peek(cacheDir: File): Fields? {
        val misc = Bcb.miscNode()
        val head = readBack(cacheDir, misc, 0) ?: return null
        return parse(head)
    }

    private fun readBack(cacheDir: File, misc: String, expect: Int): ByteArray? {
        // 读够头部 + 载荷就行，不去碰 misc 的其它区域
        val n = (if (expect > 0) expect else MAX_PAYLOAD).coerceAtMost(MAX_PAYLOAD)
        val f = File(cacheDir, "account-read.bin")
        cleanTmp(f)
        val r = Shell.run(
            "dd if=${Shell.q(misc)} of=${Shell.q(f.absolutePath)} bs=1 " +
                "skip=$OFFSET count=$n conv=fsync 2>&1",
            timeoutSec = 20,
        )
        if (!r.ok || !f.exists()) return null
        val b = try {
            f.readBytes()
        } catch (e: Exception) {
            null
        }
        cleanTmp(f)
        return b
    }

    fun parse(blob: ByteArray): Fields? {
        // 不用 ByteArray.indexOf(Byte) —— 它是较新的 stdlib API，手写一行更稳
        var nl = -1
        for (i in blob.indices) {
            if (blob[i] == '\n'.code.toByte()) { nl = i; break }
        }
        if (nl <= 0) return null
        val head = String(blob, 0, nl, Charsets.US_ASCII).trim()
        val parts = head.split(' ')
        if (parts.size != 3 || parts[0] != MAGIC) return null
        val len = parts[1].toIntOrNull(16) ?: return null
        val crc = parts[2].toLongOrNull(16)?.toInt() ?: return null
        if (len <= 0 || nl + 1 + len > blob.size) return null
        val body = blob.copyOfRange(nl + 1, nl + 1 + len)
        if (crc32(body) != crc) return null

        var user = ""
        var host = ""
        var pass = ""
        var full = ""
        var loc = "zh_CN.UTF-8"
        var tz = "Asia/Shanghai"
        String(body, Charsets.UTF_8).lineSequence().forEach { line ->
            val i = line.indexOf('=')
            if (i <= 0) return@forEach
            when (line.substring(0, i)) {
                "user" -> user = line.substring(i + 1)
                "host" -> host = line.substring(i + 1)
                "password" -> pass = line.substring(i + 1)
                "fullname" -> full = line.substring(i + 1)
                "locale" -> loc = line.substring(i + 1)
                "timezone" -> tz = line.substring(i + 1)
            }
        }
        if (user.isEmpty() || host.isEmpty()) return null
        return Fields(user, pass, host, full, loc, tz)
    }

    private fun cleanTmp(f: File) {
        if (f.exists() && !f.delete()) {
            Shell.run("rm -f ${Shell.q(f.absolutePath)}", timeoutSec = 10)
        }
    }

    private fun crc32(b: ByteArray): Int {
        var crc = 0xFFFFFFFF.toInt()
        for (x in b) {
            crc = crc xor (x.toInt() and 0xFF)
            for (i in 0 until 8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1
            }
        }
        return crc.inv()
    }
}
