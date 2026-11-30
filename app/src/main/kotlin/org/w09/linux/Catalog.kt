package org.w09.linux

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 线上有哪些系统包、哪个是当前引导。
 *
 * 清单格式（自己托管时就是一个静态 JSON）：
 *
 * ```json
 * {
 *   "rootfs": [
 *     {"version":"2026-11-27","name":"kubuntu-24.04-dby-w09-clean.tar.zst",
 *      "size":4238473216,"sha256":"d934d59f…","url":"https://…/xxx.tar.zst"}
 *   ],
 *   "uboot": [
 *     {"version":"2026.10","built":"2026-11-25","name":"recovery.img",
 *      "size":28311552,"sha256":"89a9c793…","url":"https://…/recovery.img"}
 *   ]
 * }
 * ```
 *
 * 也认 `gh:owner/repo` 这种写法 —— 直接读 GitHub 的 releases，资产名以
 * `.tar.zst` / `recovery.img` 结尾就算候选，sha256 取 API 的 `digest` 字段。
 * 这样把包挂在 GitHub Release 上就不必再维护一份 JSON。
 *
 * **sha256 是这条链上的信任锚**：下载完必须对得上，否则不写卡。没有 sha256 的
 * 条目一律标成"无法校验"，由用户自己决定要不要用。
 */
object Catalog {

    enum class Kind { UBOOT, ROOTFS }

    data class Artifact(
        val kind: Kind,
        val version: String,
        val built: String,
        val name: String,
        val size: Long,
        val sha256: String,
        val url: String,
    )

    data class Snapshot(
        val rootfs: List<Artifact>,
        val uboot: List<Artifact>,
        val source: String,
    )

    private const val PREFS = "w09.installer"
    private const val KEY_JSON = "catalog_json"

    // ── 取 ─────────────────────────────────────────────────────

    private class Raw(val body: String, val repo: String?)

    private fun fetchRaw(url: String): Raw {
        if (url.startsWith("gh:", true)) {
            val repo = url.substring(3).trim()
            require(repo.contains('/')) { "GitHub 仓库要写成 owner/repo" }
            return Raw(get("https://api.github.com/repos/$repo/releases?per_page=10"), repo)
        }
        return Raw(get(url), null)
    }

    fun fetch(url: String): Pair<Snapshot?, String> {
        if (url.isBlank()) return null to "还没有配置下载源。"
        return try {
            val raw = fetchRaw(url)
            val snap = if (raw.repo != null) parseGithub(raw.body, raw.repo) else parse(raw.body)
            snap to ""
        } catch (e: Exception) {
            null to (e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 取一次并落盘。存的是**我们自己格式的 JSON**（GitHub 的响应也先归一化再存），
     * 这样断网时 [cached] 拿到的东西和在线时形状一致。
     */
    fun fetchAndCache(ctx: Context, url: String): Pair<Snapshot?, String> {
        if (url.isBlank()) return null to "还没有配置下载源。"
        return try {
            val raw = fetchRaw(url)
            val snap = if (raw.repo != null) parseGithub(raw.body, raw.repo) else parse(raw.body)
            save(ctx, toJson(snap))
            snap to ""
        } catch (e: Exception) {
            null to (e.message ?: e.javaClass.simpleName)
        }
    }

    /** 上次成功取到的清单。断网时至少还能显示版本号、拿来核对本地文件的 sha256。 */
    fun cached(ctx: Context): Snapshot? {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_JSON, null) ?: return null
        return runCatching { parse(s) }.getOrNull()
    }

    private fun save(ctx: Context, json: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_JSON, json).apply()
    }

    private fun toJson(s: Snapshot): String {
        fun arr(list: List<Artifact>): JSONArray = JSONArray().also { a ->
            list.forEach { x ->
                a.put(JSONObject().apply {
                    put("version", x.version); put("built", x.built); put("name", x.name)
                    put("size", x.size); put("sha256", x.sha256); put("url", x.url)
                })
            }
        }
        return JSONObject().apply {
            put("rootfs", arr(s.rootfs))
            put("uboot", arr(s.uboot))
        }.toString()
    }

    // ── 解析 ───────────────────────────────────────────────────

    private fun parse(json: String): Snapshot {
        val o = JSONObject(json)
        return Snapshot(
            readArray(o.optJSONArray("rootfs"), Kind.ROOTFS),
            readArray(o.optJSONArray("uboot"), Kind.UBOOT),
            "",
        )
    }

    private fun readArray(a: JSONArray?, kind: Kind): List<Artifact> {
        if (a == null) return emptyList()
        val out = ArrayList<Artifact>(a.length())
        for (i in 0 until a.length()) {
            val x = a.optJSONObject(i) ?: continue
            val url = x.optString("url").trim()
            if (url.isEmpty()) continue
            out += Artifact(
                kind = kind,
                version = x.optString("version").trim(),
                built = x.optString("built").trim(),
                name = x.optString("name").trim().ifEmpty { url.substringAfterLast('/') },
                size = x.optLong("size", 0L),
                sha256 = x.optString("sha256").trim().lowercase(),
                url = url,
            )
        }
        return out
    }

    /**
     * GitHub releases → 我们的模型。
     *
     * 只用 `digest` 字段（`sha256:…`）。它由 GitHub 自己算，比 release 正文里
     * 手写的校验值可靠；没有 digest 的资产照收，但 sha256 留空，界面会标"无法校验"。
     */
    private fun parseGithub(json: String, repo: String): Snapshot {
        val arr = JSONArray(json)
        val rootfs = ArrayList<Artifact>()
        val uboot = ArrayList<Artifact>()
        for (i in 0 until arr.length()) {
            val rel = arr.optJSONObject(i) ?: continue
            val tag = rel.optString("tag_name").trim()
            val built = rel.optString("published_at").trim().take(10)
            val assets = rel.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                val name = a.optString("name").trim()
                val url = a.optString("browser_download_url").trim()
                if (url.isEmpty()) continue
                val digest = a.optString("digest").trim()
                val sha = if (digest.startsWith("sha256:", true)) digest.substring(7).lowercase() else ""
                val size = a.optLong("size", 0L)
                when {
                    name.endsWith(".tar.zst", true) ->
                        rootfs += Artifact(Kind.ROOTFS, tag, built, name, size, sha, url)
                    name.endsWith("recovery.img", true) || name.endsWith("u-boot.img", true) ->
                        uboot += Artifact(Kind.UBOOT, tag, built, name, size, sha, url)
                }
            }
        }
        if (rootfs.isEmpty() && uboot.isEmpty()) {
            throw IllegalStateException("$repo 的 release 里没有 .tar.zst 或 recovery.img")
        }
        return Snapshot(rootfs.sortedByDescending { it.version }, uboot.sortedByDescending { it.version }, repo)
    }

    // ── HTTP ───────────────────────────────────────────────────

    /**
     * 简单 GET。自己跟重定向：`HttpURLConnection` 的自动跟随只在同协议内可靠，
     * 而 GitHub 的资产会跳到另一台主机（objects.githubusercontent.com），
     * 跨主机的 302 它不会跟，会直接返回 302 空体。
     */
    fun get(url: String, timeoutMs: Int = 20000): String {
        var cur = url
        repeat(5) {
            val c = (URL(cur).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "w09-linux-installer")
                setRequestProperty("Accept", "application/json, */*")
            }
            try {
                when (val code = c.responseCode) {
                    in 300..399 -> {
                        val loc = c.getHeaderField("Location")
                            ?: throw IllegalStateException("重定向没有 Location")
                        cur = if (loc.startsWith("http")) loc else URL(URL(cur), loc).toString()
                    }
                    in 200..299 -> {
                        val bo = ByteArrayOutputStream()
                        c.inputStream.use { it.copyTo(bo) }
                        return String(bo.toByteArray(), Charsets.UTF_8)
                    }
                    else -> throw IllegalStateException("HTTP $code ${c.responseMessage.orEmpty()}".trim())
                }
            } finally {
                c.disconnect()
            }
        }
        throw IllegalStateException("重定向太多次")
    }
}
