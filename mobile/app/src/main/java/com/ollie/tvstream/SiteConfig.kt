package com.ollie.tvstream

import android.content.Context
import org.json.JSONObject
import java.io.File

data class StreamList(val title: String, val url: String)

/**
 * Site shapes live in assets/sites.json, optionally overridden by a remote
 * sites.json saved at filesDir/sites_override.json or per-site domain overrides
 * in SharedPreferences so rotating domains never require rebuilding the APK.
 */
class SiteConfig(private val rawJson: JSONObject) {

    val baseUrl: String = rawJson.optString("baseUrl").trimEnd('/')
    val id: String = rawJson.optString("id").ifBlank { hostOf(baseUrl).ifBlank { "default" } }
    val name: String = rawJson.optString("name").ifBlank { hostOf(baseUrl).ifBlank { "Default" } }
    val userAgent: String = rawJson.optString(
        "userAgent",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    )
    val referer: String = rawJson.optString("referer", "$baseUrl/")

    val listItem: String = rawJson.optString("listItem", "article")
    val listTitle: String = rawJson.optString("listTitle", "h2")
    val listLink: String = rawJson.optString("listLink", "a")
    val listLinkAttr: String = rawJson.optString("listLinkAttr", "href")
    val listPoster: String = rawJson.optString("listPoster", "img")
    val listPosterAttr: String = rawJson.optString("listPosterAttr", "src")

    val searchUrlTemplate: String = rawJson.optString("searchUrlTemplate", "")
    val searchType: String = rawJson.optString("searchType", "html")
    val pageFormat: String = rawJson.optString("pageFormat", "html")

    val detailTitle: String = rawJson.optString("detailTitle", "h1")
    val detailPoster: String = rawJson.optString("detailPoster", "img")
    val detailPosterAttr: String = rawJson.optString("detailPosterAttr", "src")
    val detailSynopsis: String = rawJson.optString("detailSynopsis", "p")
    val detailSynopsisAttr: String = rawJson.optString("detailSynopsisAttr", "")
    val detailServer: String = rawJson.optString("detailServer", "a.server")
    val detailServerLinkAttr: String = rawJson.optString("detailServerLinkAttr", "href")
    val detailServerNameAttr: String = rawJson.optString("detailServerNameAttr", "title")
    val detailServerLabel: String = rawJson.optString("detailServerLabel", "")

    /** Lowercased substrings; matching server link text is skipped (e.g. "screenshoot" links on ExtraMovies). */
    val detailServerExclude: List<String> = run {
        val arr = rawJson.optJSONArray("detailServerExclude") ?: return@run emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val t = arr.optString(i).trim().lowercase()
            if (t.isNotBlank()) out.add(t)
        }
        out
    }

    /** True when the site's own pages sit behind a Cloudflare JS challenge (fetched via CfBridge WebView). */
    val cloudflare: Boolean = rawJson.optBoolean("cloudflare", false)

    val iframeSelector: String = rawJson.optString("iframeSelector", "iframe")
    val iframeAttr: String = rawJson.optString("iframeAttr", "src")

    val followHosts: List<String> = run {
        val arr = rawJson.optJSONArray("followHosts") ?: return@run emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val h = arr.optString(i).trim().lowercase()
            if (h.isNotBlank()) out.add(h)
        }
        out
    }

    val maxCrawlDepth: Int = rawJson.optInt("maxCrawlDepth", 5)
    val maxFollowPerPage: Int = rawJson.optInt("maxFollowPerPage", 12)

    val lists: List<StreamList> = run {
        val arr = rawJson.optJSONArray("lists") ?: return@run emptyList()
        val out = ArrayList<StreamList>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (url.isBlank()) continue
            out.add(StreamList(o.optString("title", "Row ${i + 1}"), url))
        }
        out
    }

    val streamRegex: List<Regex> = run {
        val arr = rawJson.optJSONArray("streamRegex")
        val out = ArrayList<Regex>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val p = arr.optString(i)
                if (p.isNotBlank()) out.add(Regex(p))
            }
        }
        if (out.isEmpty()) {
            out.add(Regex("""https?://[^"'\\\s<>]+\.m3u8[^"'\\\s<>]*"""))
            out.add(Regex("""https?://[^"'\\\s<>]+\.mp4[^"'\\\s<>]*"""))
        }
        out
    }

    /** Returns a copy of this config rewritten to a new rotating base domain (keeps external search APIs intact). */
    fun withBaseUrl(newBaseRaw: String): SiteConfig {
        val trimmed = newBaseRaw.trim().trimEnd('/')
        val normalized = if (trimmed.startsWith("http")) trimmed else "https://$trimmed"
        val oldBase = baseUrl.trimEnd('/')
        if (normalized == oldBase || oldBase.isBlank()) return this
        val copy = JSONObject(rawJson.toString())
        copy.put("baseUrl", normalized)
        copy.put("referer", "$normalized/")
        val oldSearch = copy.optString("searchUrlTemplate")
        if (oldSearch.startsWith(oldBase)) {
            copy.put("searchUrlTemplate", normalized + oldSearch.removePrefix(oldBase))
        }
        val oldLists = copy.optJSONArray("lists")
        if (oldLists != null) {
            for (i in 0 until oldLists.length()) {
                val o = oldLists.optJSONObject(i) ?: continue
                val u = o.optString("url")
                if (u.startsWith(oldBase)) {
                    o.put("url", normalized + u.removePrefix(oldBase))
                }
            }
        }
        return SiteConfig(copy)
    }

    companion object {
        const val OVERRIDE_FILE = "sites_override.json"

        fun load(context: Context): SiteConfig = loadAll(context).first()

        fun parseSitesJson(text: String): List<SiteConfig> {
            val root = JSONObject(text)
            val arr = root.optJSONArray("sites") ?: return emptyList()
            val out = ArrayList<SiteConfig>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { out.add(SiteConfig(it)) }
            }
            return out
        }

        fun loadAll(context: Context): List<SiteConfig> {
            val overrideFile = File(context.filesDir, OVERRIDE_FILE)
            val baseList = runCatching {
                if (overrideFile.exists()) {
                    parseSitesJson(overrideFile.readText()).takeIf { it.isNotEmpty() }
                } else null
            }.getOrNull() ?: runCatching {
                val text = context.assets.open("sites.json").bufferedReader().use { it.readText() }
                parseSitesJson(text).takeIf { it.isNotEmpty() }
            }.getOrNull() ?: listOf(loadLegacy(context))

            val prefs = context.getSharedPreferences("tvstream_domains", Context.MODE_PRIVATE)
            return baseList.map { site ->
                val customBase = prefs.getString("domain_${site.id}", null)
                if (!customBase.isNullOrBlank()) site.withBaseUrl(customBase) else site
            }
        }

        private fun loadLegacy(context: Context): SiteConfig {
            val text = context.assets.open("site.json").bufferedReader().use { it.readText() }
            return SiteConfig(JSONObject(text))
        }
    }
}
