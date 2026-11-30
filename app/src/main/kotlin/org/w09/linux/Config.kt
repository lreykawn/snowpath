package org.w09.linux

import android.content.Context

/**
 * 运行期常量与「可改的」下载源。
 *
 * 下载源之所以做成可改：这一版发出去之后，rootfs 放在哪个域名下是运营问题，
 * 不该逼用户重装 App 才能换源。内置值来自 `res/values/config.xml`，
 * 用户在界面上改过的存 SharedPreferences，优先级更高。
 */
object Config {

    /**
     * 工作目录。**必须是 /data/local/tmp**：App 私有目录是 app_data_file，
     * magisk 的 root 子进程读它会 EACCES（报 "open failed"，看着像文件不存在）。
     * 这里是 shell_data_file，root 读写无障碍。
     */
    const val WORK = "/data/local/tmp/w09"
    const val MNT = "/data/local/tmp/dby-mnt"

    private const val PREFS = "w09.installer"
    private const val KEY_MANIFEST = "manifest_url"
    private const val KEY_MIRROR = "mirror_prefix"

    /** 内置默认值。留空 = 这一版没有配官方源，界面只给「直链下载」。 */
    fun defaultManifest(ctx: Context): String =
        ctx.getString(R.string.manifest_url).trim()

    /**
     * 下载加速前缀。
     *
     * 国内直连 GitHub Release 实测 450 KB/s，1.46 GB 要 54 分钟；同一条链接
     * 套一个加速前缀是 6.6 MB/s，4 分钟。所以默认带前缀。留空 = 直连。
     */
    fun mirror(ctx: Context): String {
        val custom = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MIRROR, null)
        if (custom != null) return custom.trim()
        return ctx.getString(R.string.mirror_url).trim()
    }

    fun setMirror(ctx: Context, prefix: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MIRROR, prefix.trim()).apply()
    }

    /**
     * 一条真实地址 → 下载时按顺序试的候选。
     *
     * 加速前缀的用法就是直接拼（`https://ghfast.top/https://github.com/...`）。
     * 直连地址永远放最后：加速站挂了还能下，只是慢。
     */
    fun downloadUrls(ctx: Context, url: String): List<String> {
        if (url.isBlank()) return emptyList()
        val m = mirror(ctx)
        if (m.isEmpty()) return listOf(url)
        val base = if (m.endsWith("/")) m else "$m/"
        if (url.startsWith(base)) return listOf(url)
        return listOf(base + url, url)
    }

    fun manifest(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val custom = p.getString(KEY_MANIFEST, null)?.trim().orEmpty()
        return custom.ifEmpty { defaultManifest(ctx) }
    }

    fun setManifest(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MANIFEST, url.trim()).apply()
    }

    fun hasCustomManifest(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MANIFEST, null)?.isNotBlank() == true
}
