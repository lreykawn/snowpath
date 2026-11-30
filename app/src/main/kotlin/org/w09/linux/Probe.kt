package org.w09.linux

import android.os.Build
import java.util.concurrent.TimeUnit

/**
 * 装机前要确认的三件事，全部只读。
 *
 * 这个界面存在的意义不是「好看」，是**在动手写卡之前把不该写的场景挡住**：
 * 机型不对（写错机器）、卡不对（写到内置存储）、没有 root（写到一半失败）。
 * 三项里任何一项红，后面的按钮就不该亮。
 */
object Probe {

    data class Item(val title: String, val value: String, val state: State, val hint: String = "")

    /** 这台机器是不是我们认的那块板子。判据取设备树，取不到再退回 Build。 */
    fun device(): Item {
        val tree = readTrim("/proc/device-tree/model")
        val model = tree ?: listOfNotNull(
            Build.MODEL?.takeIf { it.isNotBlank() },
            Build.DEVICE?.takeIf { it.isNotBlank() },
        ).joinToString(" ").ifBlank { "未知" }

        val hit = model.contains("DBY", ignoreCase = true) || model.contains("W09", ignoreCase = true)
        return Item(
            title = "机型",
            value = model,
            state = if (hit) State.OK else State.BAD,
            hint = if (hit) "" else "不是 DBY-W09：脚本里的分区表与固件路径都按这块板写死，换机必错",
        )
    }

    fun system(): Item {
        val release = Build.VERSION.RELEASE ?: "?"
        val sdk = Build.VERSION.SDK_INT
        val hw = Build.HARDWARE ?: "-"
        return Item(
            title = "系统",
            value = "API $sdk · Android $release · $hw",
            state = State.OK,
            hint = "启动到 Linux 后内核是 7.2.10-dby-w09；现在还在鸿蒙侧",
        )
    }

    /**
     * 这台机器装的是哪块屏。
     *
     * 同型号平板换过屏，已知四种面板（110_20d / 110_a09 / 190_20d / 290_20d），
     * DDIC 的初始化序列互不兼容。**选型不需要用户参与**：Linux 内核开机后
     * 自己读面板的工程名（project id）再挑那张表。这里只把它显示出来 ——
     * 「屏是换过的」和「卡写坏了」在用户眼里都是黑屏，分不清就只能来回重写。
     *
     * 两个来源都只有 root 能读：`fb0/lcd_model` 是华为 lcd_kit 导出的 sysfs，
     * untrusted_app 直接读会被 SELinux 拒；`/proc/cmdline` 在这台机器上同样要 root。
     * 两个来源互相独立（一个是 DDIC 回读、一个是 ABL 传的启动参数），
     * 只有一个时照样显示，两个都没有才说读不到。
     */
    fun panel(): Item {
        val out = exec(
            listOf("su", "-c", "cat /proc/cmdline; echo; cat /sys/class/graphics/fb0/lcd_model"),
            timeoutSec = 4,
        ).orEmpty()

        // ABL 把实际那块屏的节点名写进启动参数：msm_drm.dsi_display0=lcd_kit_debussy_290_20d_10p9_qcom
        val fromCmd = Regex("""dsi_display0=lcd_kit_debussy_(\w+?)_10p9_qcom""")
            .find(out)?.groupValues?.get(1)
        // sysfs 那边形如「290_20d VIDEO 1600 x 2560」，第一段就是名字
        val fromSys = out.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.matches(Regex("""\d{3}_[0-9a-z]{2,3}(\s.*)?""")) }
            ?.substringBefore(' ')

        val name = fromSys ?: fromCmd
        return if (name == null) {
            Item(
                title = "屏幕",
                value = "读不到",
                state = State.WARN,
                hint = "读不到面板型号不影响写入：Linux 内核开机时会自己认。",
            )
        } else {
            Item(
                title = "屏幕",
                value = name,
                state = State.OK,
                hint = "这台是 $name 面板，Linux 内核开机读回工程名后自动选对应的初始化表。",
            )
        }
    }

    /**
     * root 的判据是「真跑一次 su」，不是看文件在不在 —— 而且这两个判据在这台机器上
     * 会给出**相反**的答案：
     *
     * - `/system/bin/su` 确实存在（root:shell 755），但 App 是 untrusted_app 域，
     *   SELinux 不让读，`File.exists()` 返回 false。按文件判会把「有 su」判成「没 su」。
     * - `su -c id` 在没授权时会**挂住等弹窗**，不能用 `waitFor()` 死等，
     *   否则整个探测线程卡在授权框上。
     *
     * 所以：进程起不来（IOException）＝ 真没有 su；起来了但超时或没拿到 uid=0 ＝ 有 su 未授权。
     */
    fun root(): Item {
        val out = exec(listOf("su", "-c", "id"), timeoutSec = 4)
        return when {
            out == null -> Item(
                title = "Root",
                value = "没有 su",
                state = State.BAD,
                hint = "写 SD 卡、dd、挂载都要 root；这台机器需要先解锁或刷入 su",
            )
            out.contains("uid=0") -> Item(
                title = "Root",
                value = "已授权",
                state = State.OK,
                hint = "这台机器放行 su 不需要弹窗；换 su 管理器后可能要重新授权",
            )
            else -> Item(
                title = "Root",
                value = "有 su，当前未授权",
                state = State.WARN,
                hint = "点「写入 SD 卡」时才会弹授权框；第一次要手动允许，之后勾上「记住选择」",
            )
        }
    }

    private fun readTrim(path: String): String? = try {
        val f = java.io.File(path)
        if (f.canRead()) f.readText().trim().trimEnd('\u0000').ifBlank { null } else null
    } catch (e: Exception) {
        null
    }

    /** null = 进程根本起不来；空串 = 起来了但没输出/超时。两者含义完全不同。 */
    private fun exec(cmd: List<String>, timeoutSec: Long = 5): String? {
        val p = try {
            ProcessBuilder(cmd).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return null
        }
        val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            p.destroyForcibly()
            return ""
        }
        return try {
            p.inputStream.bufferedReader().readText()
        } catch (e: Exception) {
            ""
        }
    }
}
