package org.w09.linux

import java.io.File

/**
 * 写 BCB（`misc` 分区开头的 32 字节 command 字段）。
 *
 * ABL 只认这个字段：
 * - 空 → 启动 `boot` 分区，也就是 HarmonyOS
 * - `boot-recovery` → 启动 `recovery` 分区，里面是我们的 U-Boot
 *
 * `boot` / `ramdisk` / `dtbo` 一个字节都不碰，所以这里写错最坏结果是「开进错的系统」，
 * 在鸿蒙侧把这个字段清零就能回来 —— 这是整条装机链上唯一「不碰引导镜像却决定引导」的动作，
 * 也是它安全的原因。
 */
object Bcb {

    private const val DEFAULT_MISC = "/dev/block/by-name/misc"
    private const val LINUX = "boot-recovery"

    data class Result(val ok: Boolean, val message: String)

    fun miscNode(): String =
        Shell.run("readlink -f $DEFAULT_MISC 2>/dev/null || echo $DEFAULT_MISC", 10)
            .text.trim().ifEmpty { DEFAULT_MISC }

    /** 现在停在哪边。返回 "linux" / "harmonyos" / "other:<内容>"。 */
    fun current(cacheDir: File): String {
        val misc = miscNode()
        val raw = readRaw(cacheDir, misc)
        return when {
            raw.isEmpty() -> "harmonyos"
            raw == LINUX -> "linux"
            else -> "other:$raw"
        }
    }

    /** 下次开机进 Linux（写 boot-recovery）。 */
    fun setLinux(cacheDir: File): Result = write(cacheDir, LINUX)

    /** 下次开机进 HarmonyOS（清空 command）。 */
    fun setHarmony(cacheDir: File): Result = write(cacheDir, "")

    private fun write(cacheDir: File, cmd: String): Result {
        val misc = miscNode()
        val probe = Shell.run("blockdev --getsize64 ${Shell.q(misc)} 2>&1", 15)
        if (!probe.ok) return Result(false, "找不到 misc 分区（$misc）：${probe.text.trim()}")

        // 先清零整个 4 KB：上一个标志可能是更长的命令，残留尾巴会让 ABL 读到怪东西
        val zero = Shell.run(
            "dd if=/dev/zero of=${Shell.q(misc)} bs=4096 count=1 conv=fsync 2>&1",
            timeoutSec = 30,
        )
        if (!zero.ok) return Result(false, "清 misc 失败：${zero.text.trim()}")

        if (cmd.isNotEmpty()) {
            val w = Shell.run(
                "printf ${Shell.q(cmd)} | dd of=${Shell.q(misc)} bs=1 seek=0 conv=notrunc,fsync 2>&1",
                timeoutSec = 30,
            )
            if (!w.ok) return Result(false, "写 misc 失败：${w.text.trim()}")
        }

        // 写完必须读回来。写保护的分区会「成功」但读回是空的
        val back = readRaw(cacheDir, misc)
        if (back != cmd) {
            return Result(false, "写后读回不符：$back，期望 $cmd。misc 可能写保护。")
        }
        return Result(
            true,
            if (cmd.isEmpty()) "BCB 已清空，下次开机进 HarmonyOS"
            else "已写入 boot-recovery，下次开机进 Linux",
        )
    }

    private fun readRaw(cacheDir: File, misc: String): String {
        val f = File(cacheDir, "bcb-read.bin")
        val r = Shell.run(
            "dd if=${Shell.q(misc)} of=${Shell.q(f.absolutePath)} bs=32 count=1 conv=fsync 2>&1",
            timeoutSec = 15,
        )
        if (!r.ok || !f.exists()) return ""
        val b = try {
            f.readBytes()
        } catch (e: Exception) {
            return ""
        }
        // dd 以 root 建的文件，App 删不掉，得借 su
        if (!f.delete()) Shell.run("rm -f ${Shell.q(f.absolutePath)}", timeoutSec = 10)
        return String(b, Charsets.US_ASCII).trim('\u0000', '\n', ' ')
    }
}
