package org.w09.linux

import java.util.Locale

object Fmt {

    fun bytes(v: Long): String {
        if (v < 1024) return "$v B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var x = v.toDouble()
        var i = -1
        while (x >= 1024 && i < units.size - 1) {
            x /= 1024
            i++
        }
        return if (x >= 100) String.format(Locale.US, "%.0f %s", x, units[i])
        else if (x >= 10) String.format(Locale.US, "%.1f %s", x, units[i])
        else String.format(Locale.US, "%.2f %s", x, units[i])
    }

    /** 容量用 GiB，跟卡的标称值对得上（512 GB 卡 = 476 GiB）。 */
    fun gib(v: Long): String = String.format(Locale.US, "%.1f GiB", v / 1073741824.0)

    fun speed(bps: Long): String = "${bytes(bps)}/s"

    fun duration(sec: Long): String = when {
        sec <= 0 -> "--"
        sec < 60 -> "${sec}s"
        sec < 3600 -> "${sec / 60}m ${sec % 60}s"
        else -> "${sec / 3600}h ${sec % 3600 / 60}m"
    }
}
