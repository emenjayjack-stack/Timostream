package com.ollie.tvstream

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.security.SecureRandom
import java.util.Locale

data class ExtractedLink(
    val url: String,
    val referer: String,
    val source: String
)

/**
 * Fetch helpers handed to extractors.
 * `get` is a plain HTML GET; `session` keeps a per-host cookie jar and sends a
 * form POST when `form` is non-null (link protectors bind CSRF to the session).
 */
class ExtractFetch(
    val get: (String, String) -> String,
    val session: (String, String, Map<String, String>?) -> String = { u, r, _ -> get(u, r) },
    val setCookie: (String, String, String) -> Unit = { _, _, _ -> }
)

/**
 * CloudStream-style modular extractor interface.
 * Each extractor knows which host(s) it handles and returns direct media candidates
 * or secondary mirror URLs to be handed off to the remaining extractors.
 */
interface HostExtractor {
    val name: String
    fun canHandle(url: String): Boolean
    suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> // (directCandidates, nextMirrorLinks)
}

object ExtractorRegistry {

    private const val TAG = "TVStreamer"
    private const val DEAD_HOST_TTL_MS = 10L * 60L * 1000L
    private val deadHosts = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun isDeadHost(host: String): Boolean {
        val ts = deadHosts[host] ?: return false
        if (System.currentTimeMillis() - ts > DEAD_HOST_TTL_MS) {
            deadHosts.remove(host)
            return false
        }
        return true
    }

    fun markDeadHost(host: String) {
        if (host.isNotBlank()) deadHosts[host] = System.currentTimeMillis()
    }

    private val extractors: List<HostExtractor> = listOf(
        KmhdExtractor,
        MobileJsrExtractor,
        PixelDrainExtractor,
        DirectVideoExtractor,
        FastDlExtractor,
        GreenMotorsExtractor,
        VCloudHubExtractor,
        GdflixFilepressExtractor,
        MdriveExtractor,
        ThenaukriAddaExtractor
    )

    fun match(url: String): HostExtractor? = extractors.firstOrNull { it.canHandle(url) }

    /**
     * Runs all matching host extractors across a page's mirror links in parallel,
     * skipping recently dead/timed-out hosts so working links finish in ~1s.
     */
    suspend fun runWave(
        links: List<ExtractedLink>,
        fetch: (String, String) -> String,
        session: (String, String, Map<String, String>?) -> String,
        onError: (String, String) -> Unit,
        setCookie: (String, String, String) -> Unit = { _, _, _ -> }
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> = coroutineScope {
        val bridge = ExtractFetch(fetch, session, setCookie)
        val results = links.map { item ->
            async(Dispatchers.IO) {
                val h = hostOf(item.url)
                if (isDeadHost(h)) {
                    Log.d(TAG, "skipping cached dead host: $h")
                    return@async emptyList<ExtractedLink>() to emptyList<ExtractedLink>()
                }
                val ext = match(item.url)
                if (ext == null) return@async emptyList<ExtractedLink>() to emptyList<ExtractedLink>()
                try {
                    Log.d(TAG, "extractor[${ext.name}] -> $h")
                    ext.extract(item.url, item.referer, bridge)
                } catch (e: Exception) {
                    if (h.isNotBlank()) {
                        val msg = e.message.orEmpty().lowercase(Locale.US)
                        if (msg.contains("failed to connect") || msg.contains("timeout") || msg.contains("unable to resolve")) {
                            markDeadHost(h)
                        }
                        onError(h, e.message ?: "error")
                    }
                    Log.d(TAG, "extractor[${ext.name}] fail $h: ${e.message}")
                    emptyList<ExtractedLink>() to emptyList<ExtractedLink>()
                }
            }
        }.awaitAll()

        val direct = ArrayList<ExtractedLink>()
        val next = ArrayList<ExtractedLink>()
        for ((d, n) in results) {
            direct.addAll(d)
            next.addAll(n)
        }
        direct to next
    }
}

/**
 * Unlocks links.kmhd.me/file/{id} pages (KatMovieHD download links).
 * Visiting /file/{id} redirects to /locked?redirect=<b64>; POSTing empty form data
 * to /locked?/unlock&redirect=<b64> sets unlocked=true on the session cookie, after
 * which re-fetching /file/{id} exposes upload_links (GDFlix / HubCloud / KatDrive).
 */
private object KmhdExtractor : HostExtractor {
    override val name = "KMHD"
    private val ACTION_REDIRECT_RX = Regex("""\?/unlock&(?:amp;)?redirect=([^"'&\s]+)""")
    private val UPLOAD_LINKS_RX = Regex("""upload_links:\{([^}]+)\}""")
    private val LINK_BASE_RX = Regex("""([a-z_]+):\{[^{}]*link:\"((?:\\.|[^"\\])*)\"""")
    private val PAIR_RX = Regex("""([a-z_]+):\"((?:\\.|[^"\\])*)\"""")

    override fun canHandle(url: String): Boolean {
        val h = hostOf(url)
        return h.contains("kmhd.me") && url.contains("/file/")
    }

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val origin = try {
            val u = URI(url)
            "${u.scheme}://${u.authority}"
        } catch (_: Exception) {
            "https://links.kmhd.me"
        }
        val firstHtml = fetch.session(url, referer, null)
        val unlockedHtml = if (UPLOAD_LINKS_RX.containsMatchIn(firstHtml)) {
            firstHtml
        } else {
            val rawRedirect = ACTION_REDIRECT_RX.find(firstHtml)?.groupValues?.get(1)
                ?: run {
                    val path = runCatching { URI(url).rawPath }.getOrNull().orEmpty().ifBlank { "/file/" }
                    Base64.encodeToString(path.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                }
            val lockedUrl = "$origin/locked?redirect=$rawRedirect"
            val unlockUrl = "$origin/locked?/unlock&redirect=$rawRedirect"
            runCatching { fetch.session(unlockUrl, lockedUrl, emptyMap()) }
            fetch.session(url, unlockUrl, null)
        }

        val uploadsBlock = UPLOAD_LINKS_RX.find(unlockedHtml)?.groupValues?.get(1)
            ?: return emptyList<ExtractedLink>() to emptyList()
        val bases = HashMap<String, String>()
        for (m in LINK_BASE_RX.findAll(unlockedHtml)) {
            bases[m.groupValues[1]] = m.groupValues[2].replace("\\/", "/")
        }
        val ids = HashMap<String, String>()
        for (m in PAIR_RX.findAll(uploadsBlock)) {
            val v = m.groupValues[2].trim()
            if (v.isNotBlank() && !v.equals("None", ignoreCase = true) && !v.equals("Error", ignoreCase = true)) {
                ids[m.groupValues[1]] = v
            }
        }

        val next = LinkedHashMap<String, ExtractedLink>()
        // Prioritize GDFlix first (resolves fast to direct R2 / speed-dl MKV), then HubCloud.
        val priority = listOf(
            "gdflix_res" to "https://gd.kmhd.me/file/",
            "hubdrive_res" to "https://hubcloud.ist/drive/"
        )
        for ((key, fallbackBase) in priority) {
            val id = ids[key] ?: continue
            val prefix = bases[key].orEmpty().ifBlank { fallbackBase }
            val target = if (id.startsWith("http")) id else prefix + id
            next.putIfAbsent(target, ExtractedLink(target, url, name))
        }
        Log.d("TVStreamer", "KMHD unlock -> mirrors=${next.size} (${next.keys.map { hostOf(it) }})")
        return emptyList<ExtractedLink>() to next.values.toList()
    }
}

/**
 * Unlocks MobileJSR-protected links (ExtraMovies download buttons).
 * GET /view/{id} renders a CSRF-bound form; POSTing the token back with the
 * same session cookie returns the real mirror list (HubCloud, HubDrive,
 * Filepress, Gofile, direct file hosts, ...).
 */
private object MobileJsrExtractor : HostExtractor {
    override val name = "MobileJSR"
    private val CSRF_RX = Regex("""name=["']_csrf["'][^>]*value=["']([^"']+)["']""")
    private val IGNORED_HOSTS = listOf("is.gd", "tinyurl.com", "bit.ly")
    // File lockers show up with .mkv in the path but serve HTML pages, not direct video.
    // Probing them wastes a 5s connect timeout on every validation wave.
    private val LOCKER_HOSTS = listOf(
        "1fichier.", "megaup.", "multiup.", "send.now", "updown.", "uploadhub.",
        "uploadflix.", "frdl.io", "vikingfile.", "streamtape.", "voe.sx", "gofile."
    )

    override fun canHandle(url: String): Boolean = hostOf(url).contains("mobilejsr")

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val pageHtml = fetch.session(url, referer, null)
        val csrf = CSRF_RX.find(pageHtml)?.groupValues?.get(1)
            ?: return classifyLinks(pageHtml, url)
        val unlockedHtml = fetch.session(url, url, mapOf("_csrf" to csrf))
        return classifyLinks(unlockedHtml, url)
    }

    private fun classifyLinks(html: String, pageUrl: String): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val doc = Jsoup.parse(html, pageUrl)
        val direct = LinkedHashMap<String, ExtractedLink>()
        val next = LinkedHashMap<String, ExtractedLink>()
        val selfHost = hostOf(pageUrl)
        for (a in doc.select("a[href]")) {
            val href = a.absUrl("href").trim()
            if (!href.startsWith("http") || isLikelyJunk(href)) continue
            val h = hostOf(href)
            if (h == selfHost || IGNORED_HOSTS.any { h == it || h.endsWith(".$it") }) continue
            if (LOCKER_HOSTS.any { h == it || h.startsWith(it) || h.contains(it.trimEnd('.')) }) continue
            if (DirectVideoExtractor.canHandle(href)) {
                val safe = sanitizeMediaUrl(href)
                direct.putIfAbsent(safe, ExtractedLink(safe, pageUrl, name))
            } else {
                next.putIfAbsent(href, ExtractedLink(href, pageUrl, name))
            }
        }
        Log.d("TVStreamer", "MobileJSR unlock -> direct=${direct.size} next=${next.size}")
        return direct.values.toList() to next.values.toList()
    }
}

/** PixelDrain direct API converter (/u/{id} -> /api/file/{id}?download). */
private object PixelDrainExtractor : HostExtractor {
    override val name = "PixelDrain"
    private val ID_RX = Regex("""pixeldrain\.([a-z]+)/(?:u|l|api/file)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
    private val DEAD_IDS = setOf("negn6f")

    override fun canHandle(url: String): Boolean = hostOf(url).contains("pixeldrain")

    fun toDirectApiUrl(url: String): String? {
        val m = ID_RX.find(url) ?: return null
        val tld = m.groupValues[1].lowercase(Locale.US).ifBlank { "dev" }
        val id = m.groupValues[2]
        if (id.lowercase(Locale.US) in DEAD_IDS) return null
        return "https://pixeldrain.$tld/api/file/$id?download"
    }

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val m = ID_RX.find(url) ?: return emptyList<ExtractedLink>() to emptyList()
        val tld = m.groupValues[1].lowercase(Locale.US).ifBlank { "dev" }
        val id = m.groupValues[2]
        if (id.lowercase(Locale.US) in DEAD_IDS) return emptyList<ExtractedLink>() to emptyList()
        val directUrl = if (url.contains("/l/", ignoreCase = true)) {
            val json = fetch.get("https://pixeldrain.$tld/api/list/$id", "https://pixeldrain.$tld/")
            val fileId = Regex(""""id"\s*:\s*"([A-Za-z0-9_-]+)"""").find(json)?.groupValues?.get(1) ?: return emptyList<ExtractedLink>() to emptyList()
            "https://pixeldrain.$tld/api/file/$fileId?download"
        } else {
            "https://pixeldrain.$tld/api/file/$id?download"
        }
        return listOf(ExtractedLink(directUrl, "https://pixeldrain.$tld/", name)) to emptyList()
    }
}

/** Direct file URLs (extensions + R2 / CDN buckets). */
private object DirectVideoExtractor : HostExtractor {
    override val name = "Direct"

    override fun canHandle(url: String): Boolean {
        val clean = url.substringBefore('?').lowercase(Locale.US)
        val h = hostOf(url)
        return clean.endsWith(".m3u8") ||
            clean.endsWith(".mp4") ||
            clean.endsWith(".mkv") ||
            clean.endsWith(".webm") ||
            clean.endsWith(".m4v") ||
            clean.endsWith(".mpd") ||
            h.contains("r2.cloudflarestorage.com") ||
            h.endsWith(".r2.dev")
    }

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> =
        listOf(ExtractedLink(url, referer, name)) to emptyList()
}

/** Unwraps VegaMovies fast-dl.one/dl/<code> pages via their JSON prepare endpoint to signed R2 video URLs. */
private object FastDlExtractor : HostExtractor {
    override val name = "FastDL"
    private val rng = SecureRandom()

    override fun canHandle(url: String): Boolean {
        val h = hostOf(url)
        return h.contains("fast-dl.") || h.contains("fastdl.")
    }

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val html = fetch.get(url, referer)
        val doc = Jsoup.parse(html, url)

        val gVideo = Regex("""https://video-downloads\.googleusercontent\.com/[^\s"'<>]+""")
            .find(html)?.value?.replace("&amp;", "&")?.trim()
        if (!gVideo.isNullOrBlank() && gVideo.startsWith("https://")) {
            return listOf(ExtractedLink(gVideo, url, name)) to emptyList()
        }

        val panelEndpoint = doc.selectFirst("#r2-panel[data-endpoint], [data-endpoint*='dl.php']")
            ?.attr("data-endpoint")
            ?.replace("&amp;", "&")
            ?.trim()
            .orEmpty()
        val btnEndpoint = doc.selectFirst("a#download-button[href], a.download[href*='dl.php']")
            ?.absUrl("href")
            ?.trim()
            .orEmpty()
        val rawEndpoint = panelEndpoint.ifBlank { btnEndpoint }
        val endpoint = if (rawEndpoint.startsWith("http")) rawEndpoint
        else if (rawEndpoint.isNotBlank()) resolveUrl(url, rawEndpoint)
        else ""
        if (!endpoint.startsWith("http")) return emptyList<ExtractedLink>() to emptyList()

        val sep = if (endpoint.contains('?')) "&" else "?"
        val apiUrl = "$endpoint${sep}prepare=1&hash=${randomHex(12)}&cfs=${randomHex(8)}"
        val jsonText = fetch.get(apiUrl, url)
        val root = JSONObject(jsonText)
        if (!root.optBoolean("ok", false)) return emptyList<ExtractedLink>() to emptyList()
        val target = sanitizeMediaUrl(root.optString("url").trim())
        if (!target.startsWith("http") || isLikelyJunk(target)) {
            return emptyList<ExtractedLink>() to emptyList()
        }
        Log.d("TVStreamer", "FastDL resolved -> ${hostOf(target)} (${root.optString("size")})")
        return if (DirectVideoExtractor.canHandle(target) || PixelDrainExtractor.canHandle(target)) {
            listOf(ExtractedLink(target, url, name)) to emptyList()
        } else {
            emptyList<ExtractedLink>() to listOf(ExtractedLink(target, url, name))
        }
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        val sb = StringBuilder(bytes * 2)
        for (b in buf) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }
}

/** Unwraps 4KHDHub's greenmotors redirect (base64 -> base64 -> ROT13 -> base64 -> JSON "o" -> base64) instantly. */
private object GreenMotorsExtractor : HostExtractor {
    override val name = "GreenMotors"
    private val TOKEN_RX = Regex("""s\(\s*['"]o['"]\s*,\s*['"]([^'"]+)['"]""")
    private val JSON_O_RX = Regex(""""o"\s*:\s*"([^"]+)"""")

    override fun canHandle(url: String): Boolean {
        val h = hostOf(url)
        return h.contains("greenmotors") || (url.contains("?id=") && h.contains("gadgets"))
    }

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val html = fetch.get(url, referer)
        val token = TOKEN_RX.find(html)?.groupValues?.get(1)
            ?: return emptyList<ExtractedLink>() to emptyList()
        val decoded = unwrapToken(token) ?: return emptyList<ExtractedLink>() to emptyList()
        Log.d("TVStreamer", "GreenMotors decoded -> ${hostOf(decoded)}")
        return if (DirectVideoExtractor.canHandle(decoded) || PixelDrainExtractor.canHandle(decoded)) {
            listOf(ExtractedLink(decoded, url, name)) to emptyList()
        } else {
            emptyList<ExtractedLink>() to listOf(ExtractedLink(decoded, url, name))
        }
    }

    private fun unwrapToken(token: String): String? = runCatching {
        val b1 = String(Base64.decode(token, Base64.DEFAULT), Charsets.UTF_8)
        val b2 = String(Base64.decode(b1, Base64.DEFAULT), Charsets.UTF_8)
        val rot = rot13(b2)
        val b3 = String(Base64.decode(rot, Base64.DEFAULT), Charsets.UTF_8)
        val oRaw = JSON_O_RX.find(b3)?.groupValues?.get(1) ?: return null
        val target = String(Base64.decode(oRaw, Base64.DEFAULT), Charsets.UTF_8).trim()
        target.takeIf { it.startsWith("http") }
    }.getOrNull()

    private fun rot13(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            sb.append(
                when (ch) {
                    in 'A'..'Z' -> (((ch - 'A' + 13) % 26) + 'A'.code).toChar()
                    in 'a'..'z' -> (((ch - 'a' + 13) % 26) + 'a'.code).toChar()
                    else -> ch
                }
            )
        }
        return sb.toString()
    }
}

/** Extracts all direct & secondary links from V-Cloud / HubCloud / GamerXYT / HubDrive pages. */
private object VCloudHubExtractor : HostExtractor {
    override val name = "VCloud/HubCloud"

    private val JS_URL_RX = Regex(
        """(?:var|let|const)\s+(?:url|link|dl|download|download_url|file_url|video_url|stream|src|reurl)\s*=\s*['"](https?://[^'"]+)['"]""",
        RegexOption.IGNORE_CASE
    )
    private val JS_LOC_RX = Regex(
        """(?:window\.location(?:\.href)?|location\.replace|window\.open)\s*[=(]\s*['"](https?://[^'"]+)['"]""",
        RegexOption.IGNORE_CASE
    )
    private val AT_OBF_RX = Regex("""atob\(\s*['"]([A-Za-z0-9+/=]{16,})['"]\s*\)""")
    private val PIXELDRAIN_ANY_RX = Regex("""https?://pixeldrain\.[a-z]+/(?:u|l|api/file)/[A-Za-z0-9_-]+""", RegexOption.IGNORE_CASE)
    private val JS_ASSIGN_URL_RX = Regex(
        """(?:var|let|const)\s+[A-Za-z_$][\w$]*\s*=\s*['"](https?://[^'"]+)['"]""",
        RegexOption.IGNORE_CASE
    )
    private val ACTION_RX = Regex("""(instant|fsl|10\s*gbps|cloud\s*dl|pixel\s*drain|direct|download|generate|server|resumable|r2|zipdisk|watch)""", RegexOption.IGNORE_CASE)

    override fun canHandle(url: String): Boolean {
        val h = hostOf(url)
        return h.contains("vcloud") ||
            h.contains("v-cloud") ||
            h.contains("hubcloud") ||
            h.contains("hubdrive") ||
            h.contains("hubcdn") ||
            h.contains("gamerxyt") ||
            h.contains("carnewz") ||
            h.contains("cryptoinsights") ||
            h.contains("vdrive") ||
            h.contains("v-drive")
    }

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val html = fetch.get(url, referer)
        val unescaped = html.replace("\\/", "/").replace("&amp;", "&")
        val doc = Jsoup.parse(html, url)

        val direct = LinkedHashMap<String, ExtractedLink>()
        val next = LinkedHashMap<String, ExtractedLink>()

        fun classify(target: String) {
            val clean = sanitizeMediaUrl(target.trim().trimEnd('"', '\'', ')', ']', '}', ',', ';'))
            if (!clean.startsWith("http") || hostOf(clean).isBlank()) return
            if (isLikelyJunk(clean)) return
            if (DirectVideoExtractor.canHandle(clean)) {
                direct.putIfAbsent(clean, ExtractedLink(clean, url, name))
            } else if (PixelDrainExtractor.canHandle(clean)) {
                PixelDrainExtractor.toDirectApiUrl(clean)?.let { apiUrl ->
                    direct.putIfAbsent(apiUrl, ExtractedLink(apiUrl, url, "PixelDrain"))
                    if (apiUrl.contains("pixeldrain.dev/")) {
                        direct.putIfAbsent(apiUrl.replace("pixeldrain.dev/", "pixeldrain.com/"), ExtractedLink(apiUrl.replace("pixeldrain.dev/", "pixeldrain.com/"), url, "PixelDrain"))
                    }
                }
            } else {
                next.putIfAbsent(clean, ExtractedLink(clean, url, name))
            }
        }

        // Direct JS variable assignments & location redirects (common on V-Cloud / HubCloud).
        for (m in JS_URL_RX.findAll(unescaped)) classify(m.groupValues[1])
        for (m in JS_LOC_RX.findAll(unescaped)) classify(m.groupValues[1])

        // GamerXYT / HubCloud generator pages assign the real mirror URL to arbitrary var names (e.g. var pxl = "...").
        for (m in JS_ASSIGN_URL_RX.findAll(unescaped)) {
            val candidate = m.groupValues[1]
            val h = hostOf(candidate)
            val known = h.contains("pixeldrain") || h.contains("hubcloud") || h.contains("hubcdn") ||
                h.contains("hubdrive") || h.contains("gamerxyt") || h.contains("vcloud") ||
                h.contains("v-cloud") || h.contains("gdflix") || h.contains("fast-dl") ||
                h.contains("fastserver") || h.contains("workers.dev") || h.contains("r2.dev") ||
                DirectVideoExtractor.canHandle(candidate)
            if (known) classify(candidate)
        }

        // PixelDrain URLs embedded anywhere in scripts/anchors (real id replaces the placeholder href via JS).
        for (m in PIXELDRAIN_ANY_RX.findAll(unescaped)) classify(m.value)

        // Base64-encoded redirect URLs via atob('...').
        for (m in AT_OBF_RX.findAll(html)) {
            runCatching {
                val decoded = String(Base64.decode(m.groupValues[1], Base64.DEFAULT), Charsets.UTF_8)
                if (decoded.startsWith("http")) classify(decoded)
            }
        }

        // Meta refresh redirects.
        doc.selectFirst("meta[http-equiv=refresh]")?.attr("content")?.let { c ->
            Regex("""url\s*=\s*['"]?([^'">\s]+)""", RegexOption.IGNORE_CASE).find(c)?.groupValues?.get(1)?.let { t ->
                classify(resolveUrl(url, t))
            }
        }

        // Every mirror/download anchor button (skips same-site nav/footer links so hubdrive doesn't loop).
        val curHost = hostOf(url)
        for (a in doc.select("a[href]")) {
            val href = a.absUrl("href")
            if (!href.startsWith("http")) continue
            val h = hostOf(href)
            if (curHost.contains("hubdrive") && h == curHost) continue
            val text = a.text().trim()
            val classes = a.className().lowercase(Locale.US)
            val looksUseful = ACTION_RX.containsMatchIn(text) ||
                classes.contains("btn") ||
                DirectVideoExtractor.canHandle(href) ||
                PixelDrainExtractor.canHandle(href) ||
                (ExtractorRegistry.match(href) != null && h != curHost)
            if (looksUseful) classify(href)
        }

        // Also check button[data-url] / data-href
        for (el in doc.select("[data-url], [data-href]")) {
            val raw = el.attr("data-url").ifBlank { el.attr("data-href") }
            if (raw.startsWith("http")) classify(raw)
        }

        Log.d("TVStreamer", "VCloud/HubCloud ${hostOf(url)} -> direct=${direct.size} next=${next.size}")
        return direct.values.toList() to next.values.toList()
    }
}

/** Handles GDFlix / Filepress / FileBee / FPGo mirror pages. */
private object GdflixFilepressExtractor : HostExtractor {
    override val name = "GDFlix/Filepress"

    override fun canHandle(url: String): Boolean {
        val h = hostOf(url)
        return h.contains("gdflix") ||
            (h.startsWith("gd.") && h.contains("kmhd")) ||
            h.contains("filepress") ||
            h.contains("filebee") ||
            h.contains("fpgo") ||
            h.contains("gdtot") ||
            h.contains("nexdrive") ||
            h.contains("linkszilla")
    }

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val html = fetch.get(url, referer)
        val doc = Jsoup.parse(html, url)
        val direct = LinkedHashMap<String, ExtractedLink>()
        val next = LinkedHashMap<String, ExtractedLink>()

        val curHost = hostOf(url)
        for (a in doc.select("a[href]")) {
            val href = a.absUrl("href")
            if (!href.startsWith("http") || isLikelyJunk(href)) continue
            val uri = runCatching { URI(href) }.getOrNull()
            if (uri != null && (uri.path.isNullOrBlank() || uri.path == "/") && uri.rawQuery.isNullOrBlank()) continue
            if (hostOf(href) == curHost && curHost.contains("hblinks")) continue
            val txt = a.text().lowercase(Locale.US)
            val h = hostOf(href)
            if (DirectVideoExtractor.canHandle(href)) {
                val safe = sanitizeMediaUrl(href)
                direct.putIfAbsent(safe, ExtractedLink(safe, url, name))
            } else if (PixelDrainExtractor.canHandle(href)) {
                PixelDrainExtractor.toDirectApiUrl(href)?.let { apiUrl ->
                    direct.putIfAbsent(apiUrl, ExtractedLink(apiUrl, url, "PixelDrain"))
                }
            } else if (
                txt.contains("instant") ||
                txt.contains("cloud") ||
                txt.contains("fast") ||
                txt.contains("pixel") ||
                txt.contains("direct") ||
                txt.contains("r2") ||
                h.contains("workers.dev") ||
                h.contains("pages.dev") ||
                h.contains("fast-dl.") ||
                h.contains("fastserver") ||
                h.contains("hubcloud") ||
                h.contains("vcloud") ||
                h.contains("gamerxyt")
            ) {
                next.putIfAbsent(href, ExtractedLink(href, url, name))
            }
        }
        Log.d("TVStreamer", "GDFlix/Filepress ${hostOf(url)} -> direct=${direct.size} next=${next.size}")
        return direct.values.toList() to next.values.toList()
    }
}

/** Parses every mirror button on mdrive landing pages (V-Cloud, V-Drive, Filepress, HubCloud, GDFlix). */
private object MdriveExtractor : HostExtractor {
    override val name = "Mdrive"

    override fun canHandle(url: String): Boolean {
        val h = hostOf(url)
        return h.contains("mdrive") ||
            h.contains("hblinks") ||
            h.contains("moviesdrives") ||
            h.startsWith("graph.")
    }

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val html = fetch.get(url, referer)
        val doc = Jsoup.parse(html, url)
        val next = LinkedHashMap<String, ExtractedLink>()

        val curHost = hostOf(url)
        for (a in doc.select("a[href]")) {
            val href = a.absUrl("href")
            if (!href.startsWith("http") || isLikelyJunk(href)) continue
            val lowHref = href.lowercase(Locale.US)
            if (lowHref.contains("?s=") || lowHref.contains("/category/") || lowHref.contains("/tag/") || lowHref.contains("/page/")) continue
            val uri = runCatching { URI(href) }.getOrNull()
            if (uri != null && (uri.path.isNullOrBlank() || uri.path == "/") && uri.rawQuery.isNullOrBlank()) continue
            if (hostOf(href) == curHost && curHost.contains("hblinks")) continue
            val txt = a.text().lowercase(Locale.US)
            val h = hostOf(href)
            // Require either a known mirror host extractor match OR an explicit mirror host keyword
            // (drops unrelated "download other movie" / promo anchors on mdrive pages).
            val looksMirror = ExtractorRegistry.match(href) != null ||
                h.contains("hubcloud") ||
                h.contains("hubdrive") ||
                h.contains("vcloud") ||
                h.contains("vdrive") ||
                h.contains("gdflix") ||
                h.contains("filepress") ||
                h.contains("pixeldrain") ||
                h.contains("gamerxyt") ||
                h.contains("fast-dl") ||
                h.contains("fastdl") ||
                (txt.contains("hubcloud") || txt.contains("v-cloud") || txt.contains("gdflix") || txt.contains("filepress") || txt.contains("pixeldrain"))
            if (looksMirror) {
                next.putIfAbsent(href, ExtractedLink(href, url, name))
            }
        }
        return emptyList<ExtractedLink>() to next.values.toList()
    }
}

private fun isLikelyJunk(url: String): Boolean {
    val low = url.lowercase(Locale.US)
    val clean = low.substringBefore('?')
    return low.contains("/cdn-cgi/") ||
        low.contains("/login") ||
        low.contains("/signup") ||
        low.contains("/register") ||
        low.contains("/privacy") ||
        low.contains("/terms") ||
        low.contains("/dmca") ||
        low.contains("/about") ||
        low.contains("/contact") ||
        low.contains("t.me/") ||
        low.contains("telegram.") ||
        low.contains("facebook.com") ||
        low.contains("twitter.com") ||
        low.contains("instagram.com") ||
        low.contains("youtube.com") ||
        low.contains("doubleclick.") ||
        low.contains("googlesyndication.") ||
        low.contains("adsterra") ||
        low.contains("popads") ||
        low.contains("propellerads") ||
        low.contains("monetag") ||
        low.contains("negn6f") ||
        low.contains("tinyurl.com/yjrvvdxu") ||
        low.contains("lh3.googleusercontent.com") ||
        low.contains("exoclick") ||
        low.contains("winexch") ||
        low.contains("/drive/admin") ||
        low.contains("/tg/go") ||
        low.contains("mailto:") ||
        clean.endsWith(".jpg") ||
        clean.endsWith(".jpeg") ||
        clean.endsWith(".png") ||
        clean.endsWith(".webp") ||
        clean.endsWith(".gif") ||
        clean.endsWith(".svg") ||
        clean.endsWith(".css") ||
        clean.endsWith(".js") ||
        clean.endsWith(".ico")
}

private fun resolveUrl(base: String, link: String): String = try {
    URI(base).resolve(link).toString()
} catch (_: Exception) {
    link
}

/**
 * Unwraps UHDMovies-style thenaukriadda.in `?sid=` links.
 * Chain: GET sid -> hidden lp-land form POSTs to root -> hidden lp-s1-form POSTs to an
 * article URL -> "Click here to continue" page with `lp_go` + an lp-* cookie -> JS
 * location.replace to driveseed.org /r?key= -> /file/{id} -> /wfile/{id} -> direct
 * worker CDN URLs.
 */
private object ThenaukriAddaExtractor : HostExtractor {
    override val name = "ThenaukriAdda"

    private val FORM_RX = Regex("""<form[^>]*id=["'](lp-[^"']*)["'][^>]*>[\s\S]*?</form>""", RegexOption.IGNORE_CASE)
    private val INPUT_RX = Regex("""<input[^>]*name=["']([^"']+)["'][^>]*value=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    private val GO_URL_RX = Regex("""["']([^"']*lp_go=lp-[^"']+)["']""", RegexOption.IGNORE_CASE)
    private val SC_RX = Regex("""sc\(\s*["'](lp-[A-Za-z0-9]+)["']\s*,\s*encodeURIComponent\(\s*["']([^"']+)["']\s*\)""", RegexOption.IGNORE_CASE)
    private val LOC_RX = Regex("""location(?:\.href)?\s*(?:=|\.replace\(|\.assign\()\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val WFILE_RX = Regex("""href=["'](/wfile/[^"']+)["']""", RegexOption.IGNORE_CASE)
    private val MEDIA_RX = Regex("""https?://[^"'\s<>]+\.(?:mkv|mp4|m3u8|webm|m4v)(?:\?[^"'\s<>]*)?""", RegexOption.IGNORE_CASE)

    override fun canHandle(url: String): Boolean {
        val h = hostOf(url)
        return h.contains("thenaukriadda") || h.contains("driveseed") || h.contains("driveleech") || h.contains("videoseed")
    }

    override suspend fun extract(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        val h = hostOf(url)
        if (h.contains("driveseed") || h.contains("driveleech") || h.contains("videoseed")) {
            return resolveDriveSeed(url, referer, fetch)
        }
        return resolveThenaukriAdda(url, referer, fetch)
    }

    private fun clean(html: String): String =
        html.replace("\\/", "/").replace("&amp;", "&").replace("\\u0026", "&")

    private fun resolveThenaukriAdda(
        url: String,
        referer: String,
        fetch: ExtractFetch
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        var html = fetch.session(url, referer, null)
        var hopReferer = url
        var hops = 0
        while (hops < 8) {
            if (GO_URL_RX.containsMatchIn(clean(html)) && html.contains("lp-btn-go")) break
            val formHtml = FORM_RX.find(html)?.value ?: break
            val action = Regex("""<form[^>]*action=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(formHtml)?.groupValues?.get(1).orEmpty()
                .ifBlank { "https://en.thenaukriadda.in/" }
            val fields = LinkedHashMap<String, String>()
            for (m in INPUT_RX.findAll(formHtml)) {
                fields[m.groupValues[1]] = org.jsoup.parser.Parser.unescapeEntities(m.groupValues[2], false)
            }
            if (fields.isEmpty()) break
            val nextUrl = resolveUrl(url, org.jsoup.parser.Parser.unescapeEntities(action, false))
            html = fetch.session(nextUrl, hopReferer, fields)
            hopReferer = nextUrl
            hops++
        }

        val plain = clean(html)
        val goRaw = GO_URL_RX.find(plain)?.groupValues?.get(1) ?: return emptyList<ExtractedLink>() to emptyList()
        val goUrl = if (goRaw.startsWith("http")) goRaw else resolveUrl("https://en.thenaukriadda.in/", goRaw)

        val sc = SC_RX.find(html)
        if (sc != null) {
            val cookieName = sc.groupValues[1]
            val cookieVal = sc.groupValues[2].replace("\\/", "/")
            fetch.setCookie(goUrl, cookieName, cookieVal)
        }
        val gateHtml = fetch.session(goUrl, hopReferer, null)
        var next = clean(gateHtml)
        val target = LOC_RX.find(next)?.groupValues?.get(1)
        if (!target.isNullOrBlank()) {
            val abs = resolveUrl(goUrl, target)
            val th = hostOf(abs)
            if (th.contains("driveseed") || th.contains("driveleech") || th.contains("videoseed")) {
                return resolveDriveSeed(abs, goUrl, fetch)
            }
            if (abs.startsWith("http")) {
                return emptyList<ExtractedLink>() to listOf(ExtractedLink(abs, goUrl, name))
            }
        }
        // Some links land on the final page without a scripted redirect.
        return resolveDriveSeed(goUrl, hopReferer, fetch, gateHtml)
    }

    private fun resolveDriveSeed(
        startUrl: String,
        referer: String,
        fetch: ExtractFetch,
        initialHtml: String? = null
    ): Pair<List<ExtractedLink>, List<ExtractedLink>> {
        var current = startUrl
        var ref = referer
        var html = initialHtml ?: fetch.get(current, ref)
        for (step in 0..6) {
            val plain = clean(html)
            val loc = LOC_RX.find(plain)?.groupValues?.get(1)
            if (!loc.isNullOrBlank() && (loc.startsWith("/") || loc.startsWith("http"))) {
                val nextUrl = resolveUrl(current, loc)
                if (nextUrl == current) break
                ref = current
                current = nextUrl
                html = fetch.get(current, ref)
                continue
            }
            val wfile = WFILE_RX.find(plain)?.groupValues?.get(1)
            if (wfile != null) {
                val wUrl = resolveUrl(current, wfile)
                val wHtml = fetch.get(wUrl, current)
                val links = mediaLinks(wHtml, wUrl)
                if (links.isNotEmpty()) {
                    Log.d("TVStreamer", "ThenaukriAdda -> ${links.size} direct link(s)")
                    return links to emptyList()
                }
                html = wHtml
                break
            }
            val links = mediaLinks(plain, current)
            if (links.isNotEmpty()) {
                Log.d("TVStreamer", "ThenaukriAdda -> ${links.size} direct link(s)")
                return links to emptyList()
            }
            break
        }
        return emptyList<ExtractedLink>() to emptyList()
    }

    private fun mediaLinks(html: String, baseUrl: String): List<ExtractedLink> {
        val out = LinkedHashMap<String, ExtractedLink>()
        val host = hostOf(baseUrl)
        for (m in MEDIA_RX.findAll(html)) {
            val link = m.value.replace("&amp;", "&").trim()
            val lh = hostOf(link)
            if (lh.isBlank() || lh == host) continue
            if (isLikelyJunk(link)) continue
            out.putIfAbsent(link, ExtractedLink(link, baseUrl, name))
        }
        if (out.isEmpty()) {
            val doc = Jsoup.parse(html, baseUrl)
            for (a in doc.select("a[href]")) {
                val href = a.absUrl("href").trim()
                if (!href.startsWith("http")) continue
                val lh = hostOf(href)
                if (lh == host || isLikelyJunk(href)) continue
                if (lh.contains("workers.dev") || DirectVideoExtractor.canHandle(href)) {
                    out.putIfAbsent(href, ExtractedLink(href, baseUrl, name))
                }
            }
        }
        return out.values.toList()
    }
}
