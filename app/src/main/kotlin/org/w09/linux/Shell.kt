package org.w09.linux

import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 所有需要 root 的动作都从这里过。
 *
 * 为什么要包一层，而不是各处直接 ProcessBuilder：
 * 1. **超时**。`su` 在没授权时会一直等弹窗，`waitFor()` 不设上限就等于把线程钉死。
 * 2. **输出必须能取回**。写卡失败时用户要看到 `dd` 说了什么，不能只剩一句「失败」。
 * 3. **stderr 必须并到 stdout**。分成两条管道而只读一条，另一条写满 64 KB 就死锁 ——
 *    而且是在大块数据流里才暴露，非常难查。
 */
object Shell {

    class Out(val code: Int, val text: String) {
        val ok: Boolean get() = code == 0
    }

    /** 进程根本没起来（没有 su 二进制）。和「起了但失败」必须分开。 */
    const val NO_SU = -1

    /** 起来了但超时。多半是在等授权弹窗。 */
    const val TIMEOUT = -2

    fun run(cmd: String, timeoutSec: Long = 20): Out = runArgv(arrayOf("su", "-c", cmd), timeoutSec)

    fun runArgv(argv: Array<String>, timeoutSec: Long = 20): Out {
        val p = try {
            ProcessBuilder(*argv).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return Out(NO_SU, e.message ?: "进程起不来")
        }
        val sb = StringBuilder()
        val reader = Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(sb) { sb.append(line).append('\n') }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }

        return try {
            reader.start()
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                reader.join(600)
                Out(TIMEOUT, synchronized(sb) { sb.toString() })
            } else {
                reader.join(1200)
                Out(p.exitValue(), synchronized(sb) { sb.toString() })
            }
        } catch (e: Exception) {
            p.destroyForcibly()
            Out(TIMEOUT, e.message ?: "等待中断")
        }
    }

    /** 起一个长跑进程，调用方自己接管 stdin/stdout。写卡用。 */
    fun start(cmd: String): Process? = try {
        ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start()
    } catch (e: Exception) {
        null
    }

    /** 把一个 stdout 当数据流读的进程（`cat` 镜像）。stderr 单独吃掉，防止塞满。 */
    fun startStream(cmd: String): Pair<Process, InputStream>? = try {
        val p = ProcessBuilder("su", "-c", cmd).start()
        // stderr 一定要有人读：否则 4 KB 之后 su 就阻塞在写 stderr 上，整条流停住
        Thread {
            try {
                p.errorStream.bufferedReader().forEachLine { }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
        p to p.inputStream
    } catch (e: Exception) {
        null
    }

    fun isRoot(): Boolean = run("id").text.contains("uid=0")

    /** shell 单引号转义。路径里有空格/引号是常规情况，不转义就是拼命令漏洞。 */
    fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
