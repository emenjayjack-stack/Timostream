package com.ollie.tvstream

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Fetches the configured site, parses listings/details, and resolves playable
 * media URLs in parallel waves with strict container/magic-byte verification
 * so HTML landing pages are crawled instead of handed to ExoPlayer.
 */
class Scraper(val cfg: SiteConfig, cacheDir: File? = null) {

    /** Shared bounded pool & dispatcher across all Scraper instances (prevents 5× thread/buffer bloat). */
    val streamClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(sharedPool)
        .dispatcher(sharedDispatcher)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * Dedicated HTTP/1.1 streaming client for ExoPlayer.
     * Avoids OkHttp3 HTTP/2 FramingSource 16MB+ user-space okio.Buffer bloat that causes OOM
     * crashes on high-bitrate 4K/1080p MKV playback; relies on direct TCP kernel backpressure.
     */
    val playerStreamClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(sharedPlayerPool)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    /** Fast client for HTML listings/details with shared small disk cache. */
    private val htmlClient: OkHttpClient = streamClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .apply {
            if (cacheDir != null) {
                cache(Cache(File(cacheDir, "http_cache"), 20L * 1024 * 1024))
            }
        }
        .build()

    /** Tight-timeout client for mirror crawl hops so dead/blocked hosts fail fast (~3.5s). */
    private val crawlClient: OkHttpClient = streamClient.newBuilder()
        .connectTimeout(3500, TimeUnit.MILLISECONDS)
        .readTimeout(6000, TimeUnit.MILLISECONDS)
        .build()

    /** Lightweight HTTP/1.1 probe client for TTFB + magic-bytes + file size checks. */
    private val probeClient: OkHttpClient = streamClient.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(7, TimeUnit.SECONDS)
        .build()

    /** Dedicated HTTP/2-capable image client so poster grids load rapidly without queuing behind scrapes. */
    val imageClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(sharedImagePool)
        .dispatcher(sharedImageDispatcher)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private fun readTextBounded(resp: okhttp3.Response, url: String, maxBytes: Int = 2 * 1024 * 1024): String {
        val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
        if (ct.startsWith("video/") || ct.startsWith("audio/") || ct.startsWith("image/") ||
            ct.contains("octet-stream") || ct.contains("x-zip") || ct.contains("application/zip") ||
            ct.contains("x-rar") || ct.contains("7z") || ct.contains("matroska")
        ) {
            throw java.io.IOException("Non-HTML binary response ($ct) for $url")
        }
        val body = resp.body ?: return ""
        val declaredLen = body.contentLength()
        if (declaredLen > maxBytes.toLong()) {
            throw java.io.IOException("Response too large ($declaredLen bytes) for HTML fetch: $url")
        }
        val src = body.byteStream()
        val buf = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (total < maxBytes) {
            val n = src.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toString("UTF-8")
    }

    private fun isCloudflareHost(url: String): Boolean {
        if (!cfg.cloudflare) return false
        val h = hostOf(url)
        val base = hostOf(cfg.baseUrl)
        return h == base || h.endsWith(".$base")
    }

    /**
     * Plain OkHttp requests to a Cloudflare-challenged site get 403 "Just a moment...".
     * CfBridge renders the page in a headless WebView (which solves the challenge once
     * and keeps its clearance cookies) and returns the post-challenge DOM.
     */
    private fun fetchCloudflare(url: String, referer: String): String {
        val res = CfBridge.fetch(url, cfg.userAgent)
            ?: throw java.io.IOException("Cloudflare solver unavailable for $url")
        val title = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
            .find(res.html)?.groupValues?.get(1).orEmpty()
        if (res.html.isBlank() || CfBridge.isChallengeTitle(title)) {
            throw java.io.IOException("Cloudflare challenge unresolved for $url")
        }
        return res.html
    }

    fun fetch(
        url: String,
        referer: String = cfg.referer,
        forCrawl: Boolean = false,
        origin: String? = null
    ): String {
        if (forCrawl != true && origin == null && isCloudflareHost(url)) {
            return fetchCloudflare(url, referer)
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", cfg.userAgent)
            .header("Referer", referer)
            .apply { if (!origin.isNullOrBlank()) header("Origin", origin) }
            .header("Accept", if (origin != null) "application/json,text/html,*/*" else "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        val client = if (forCrawl) crawlClient else htmlClient
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("HTTP ${resp.code} for $url")
            return readTextBounded(resp, url)
        }
    }

    /** Sends an application/x-www-form-urlencoded POST (used by DLE sites like VegaMovies search). */
    fun fetchPostForm(
        url: String,
        form: Map<String, String>,
        referer: String = cfg.referer
    ): String {
        val bodyBuilder = okhttp3.FormBody.Builder()
        for ((k, v) in form) bodyBuilder.add(k, v)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", cfg.userAgent)
            .header("Referer", referer)
            .header("Origin", cfg.baseUrl.trimEnd('/'))
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .post(bodyBuilder.build())
            .build()
        htmlClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("HTTP ${resp.code} for POST $url")
            return readTextBounded(resp, url)
        }
    }

    /** Per-host cookie jar for link protectors (MobileJSR etc.) whose CSRF token is bound to a session cookie. */
    private val cookieJar = ConcurrentHashMap<String, MutableMap<String, String>>()

    fun putJarCookie(url: String, name: String, value: String) {
        if (name.isBlank()) return
        val host = hostOf(url)
        cookieJar.getOrPut(host) { ConcurrentHashMap() }[name] = value
    }

    /**
     * GET (form == null) or form-POST against the same host while keeping Set-Cookie
     * values, so a two-step unlock (GET token -> POST token) sees the same session.
     */
    fun fetchWithJar(
        url: String,
        referer: String = cfg.referer,
        form: Map<String, String>? = null
    ): String {
        val host = hostOf(url)
        val jar = cookieJar.getOrPut(host) { ConcurrentHashMap() }
        val cookieHeader = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", cfg.userAgent)
            .header("Referer", referer)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
        if (cookieHeader.isNotEmpty()) builder.header("Cookie", cookieHeader)
        if (form == null) {
            builder.get()
        } else {
            val fb = okhttp3.FormBody.Builder()
            for ((k, v) in form) fb.add(k, v)
            builder.post(fb.build())
        }
        crawlClient.newCall(builder.build()).execute().use { resp ->
            for (sc in resp.headers("Set-Cookie")) {
                val first = sc.substringBefore(';')
                val eq = first.indexOf('=')
                if (eq > 0) jar[first.substring(0, eq).trim()] = first.substring(eq + 1).trim()
            }
            if (!resp.isSuccessful) throw java.io.IOException("HTTP ${resp.code} for $url")
            return readTextBounded(resp, url)
        }
    }

    fun parseList(html: String, base: String): List<MediaEntry> {
        if (cfg.pageFormat.equals("sveltekit", ignoreCase = true) ||
            cfg.searchType.equals("sveltekit", ignoreCase = true)
        ) {
            val skItems = parseSvelteKitList(html, base)
            if (skItems.isNotEmpty()) return skItems
        }
        val doc = Jsoup.parse(html, base)
        val out = ArrayList<MediaEntry>()
        val seen = HashSet<String>()
        for (el in doc.select(cfg.listItem)) {
            val linkEl = if (cfg.listLink.equals("self", ignoreCase = true)) {
                el
            } else {
                el.selectFirst(cfg.listLink) ?: el
            }
            val href = absolute(base, linkEl, cfg.listLinkAttr)
            if (href.isBlank() || !seen.add(href)) continue
            val title = (el.selectFirst(cfg.listTitle)?.text() ?: el.text()).trim()
            val img = el.selectFirst(cfg.listPoster)
            val poster = if (img != null) {
                pickHighestResImage(base, img, cfg.listPosterAttr)
            } else null
            out.add(MediaEntry(title.ifBlank { "Untitled" }, href, poster))
        }
        return out
    }

    /** Parses Typesense-style JSON search results (HDHub4u search.pingora.fyi & MoviesDrive search.php). */
    fun parseTypesenseSearch(jsonText: String, base: String): List<MediaEntry> {
        val root = org.json.JSONObject(jsonText)
        val hits = root.optJSONArray("hits") ?: return emptyList()
        val out = ArrayList<MediaEntry>(hits.length())
        val seen = HashSet<String>()
        for (i in 0 until hits.length()) {
            val doc = hits.optJSONObject(i)?.optJSONObject("document") ?: continue
            val title = doc.optString("post_title").trim()
            val rawLink = doc.optString("permalink").trim()
            if (rawLink.isBlank()) continue
            val href = when {
                rawLink.startsWith("http") -> rawLink
                rawLink.startsWith("//") -> "https:$rawLink"
                else -> resolve(base, rawLink)
            }
            if (!seen.add(href)) continue
            val rawPoster = doc.optString("post_thumbnail").trim()
            val poster = if (rawPoster.isBlank()) null else upgradePosterRes(
                when {
                    rawPoster.startsWith("http") -> rawPoster
                    rawPoster.startsWith("//") -> "https:$rawPoster"
                    else -> resolve(base, rawPoster)
                }
            ).ifBlank { null }
            out.add(MediaEntry(title.ifBlank { "Untitled" }, href, poster))
        }
        return out
    }

    /** Parses SvelteKit streamed item arrays (e.g. KatMovieHD __sveltekit_*.resolve({id:1,data:{...items:[...]}})). */
    private fun parseSvelteKitList(html: String, base: String): List<MediaEntry> {
        val scriptBlock = Regex("""resolve\(\{id:\d+,data:(\{[\s\S]*?\})\s*,error:void 0\}\)""")
            .findAll(html)
            .map { it.groupValues[1] }
            .firstOrNull { it.contains("items:[") && it.contains("post_title:") }
            ?: return emptyList()
        val objRx = Regex("""\{([^{}]*post_title:\"(?:\\.|[^"\\])*\"[^{}]*)\}""")
        val titleRx = Regex("""post_title:\"((?:\\.|[^"\\])*)\"""")
        val slugRx = Regex("""slug:\"((?:\\.|[^"\\])*)\"""")
        val thumbRx = Regex("""thumbnail_image:\"((?:\\.|[^"\\])*)\"""")
        val catsRx = Regex("""categories:\[([^\]]*)\]""")
        val out = ArrayList<MediaEntry>()
        val seen = HashSet<String>()
        val origin = try {
            val u = URI(base)
            "${u.scheme}://${u.authority}"
        } catch (_: Exception) {
            cfg.baseUrl.trimEnd('/')
        }
        for (m in objRx.findAll(scriptBlock)) {
            val obj = m.groupValues[1]
            val cats = catsRx.find(obj)?.groupValues?.get(1).orEmpty().lowercase(Locale.US)
            if (cats.contains("\"ads\"")) continue
            val rawSlug = slugRx.find(obj)?.groupValues?.get(1)?.let { decodeJsString(it) }?.trim().orEmpty()
            if (rawSlug.isBlank() || rawSlug == "pikahd" || rawSlug == "moviesbaba") continue
            val rawTitle = titleRx.find(obj)?.groupValues?.get(1)?.let { decodeJsString(it) }?.trim().orEmpty()
            val title = Parser.unescapeEntities(rawTitle, false).replace(Regex("""\s+"""), " ").trim()
            if (title.isBlank()) continue
            val href = if (rawSlug.startsWith("http")) rawSlug else "$origin/${rawSlug.trimStart('/')}"
            if (!seen.add(href)) continue
            val rawThumb = thumbRx.find(obj)?.groupValues?.get(1)?.let { decodeJsString(it) }?.trim().orEmpty()
            val poster = if (rawThumb.isBlank()) null else upgradePosterRes(
                when {
                    rawThumb.startsWith("http") -> rawThumb
                    rawThumb.startsWith("//") -> "https:$rawThumb"
                    else -> resolve(origin, rawThumb)
                }
            ).ifBlank { null }
            out.add(MediaEntry(title, href, poster))
        }
        return out
    }

    private fun decodeJsString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                                continue
                            }
                        }
                        sb.append(next)
                        i += 2
                    }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    '\'' -> { sb.append('\''); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    fun parseDetail(html: String, base: String): DetailInfo {
        val isSvelteKit = cfg.pageFormat.equals("sveltekit", ignoreCase = true)
        val doc = if (isSvelteKit) {
            val pcMatch = Regex("""post_content:\"((?:\\.|[^"\\])*)\"""").find(html)
            if (pcMatch != null) {
                Jsoup.parse(decodeJsString(pcMatch.groupValues[1]), base)
            } else {
                Jsoup.parse(html, base)
            }
        } else {
            Jsoup.parse(html, base)
        }
        val title = if (isSvelteKit) {
            val rawStrong = doc.select("strong").firstOrNull {
                it.text().contains("Download ", ignoreCase = true)
            }?.text().orEmpty()
            val cleaned = rawStrong
                .replace(Regex("""^\s*Download\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""[,|].*$"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
            cleaned.ifBlank { doc.selectFirst(cfg.detailTitle)?.text()?.trim().orEmpty() }
                .ifBlank { doc.selectFirst("h3")?.text()?.trim().orEmpty() }
        } else {
            doc.selectFirst(cfg.detailTitle)?.text()?.trim().orEmpty()
        }
        val img = doc.selectFirst(cfg.detailPoster) ?: if (isSvelteKit) doc.selectFirst("img[src*='tmdb'], img[src]") else null
        val poster = if (img != null) {
            upgradePosterRes(absolute(base, img, cfg.detailPosterAttr)).ifBlank { null }
        } else null

        val synopsisEl = doc.selectFirst(cfg.detailSynopsis)
        val synopsis = if (cfg.detailSynopsisAttr.isNotBlank()) {
            synopsisEl?.attr(cfg.detailSynopsisAttr)?.trim().orEmpty()
        } else {
            synopsisEl?.text()?.trim().orEmpty()
        }.ifBlank {
            if (isSvelteKit) {
                doc.select("h2:contains(Storyline) + p, p:contains(DESCRIPTION:)").firstOrNull()?.text()?.trim().orEmpty()
            } else ""
        }

        val servers = ArrayList<ServerLink>()
        val seenUrls = HashSet<String>()
        val seenDlItemHubCloud = HashSet<Element>()
        val pendingHubDrives = ArrayList<Pair<Element?, ServerLink>>()
        for (el in doc.select(cfg.detailServer)) {
            val href = absolute(base, el, cfg.detailServerLinkAttr)
            if (href.isBlank() || href == base || isRootOnlyUrl(href) || !seenUrls.add(href)) continue

            val label = extractServerLabel(el, cfg.detailServerLabel)
            val linkText = el.text().trim()
            if (cfg.detailServerExclude.any { linkText.lowercase(Locale.US).contains(it) }) continue
            val titleAttr = el.attr(cfg.detailServerNameAttr).trim()

            // Never let a generic title="Download" overwrite a rich quality/size label.
            var name = buildServerDisplayName(label, titleAttr, linkText, servers.size + 1)
            if (isSvelteKit && label.isNotBlank()) {
                val ep = Regex("""\bEpisode\s*\d+\b""", RegexOption.IGNORE_CASE).find(label)?.value
                if (ep != null && !name.contains(ep, ignoreCase = true)) {
                    name = "$ep — $name"
                }
            }
            val server = ServerLink(name, href)
            val dlItem = el.parents().firstOrNull { it.hasClass("download-item") }
            val isHubCloud = name.contains("hubcloud", ignoreCase = true) || href.contains("hubcloud", ignoreCase = true)
            val isHubDrive = name.contains("hubdrive", ignoreCase = true) || href.contains("hubdrive", ignoreCase = true)

            if (dlItem != null && isHubDrive) {
                // Hold HubDrive entries inside 4KHDHub .download-item blocks; drop them if HubCloud exists for the same file.
                pendingHubDrives.add(dlItem to server)
                continue
            }
            if (dlItem != null && isHubCloud) {
                seenDlItemHubCloud.add(dlItem)
            }
            Log.d(TAG, "parseDetail server: '$name' -> ${hostOf(href)}")
            servers.add(server)
        }
        // Only keep HubDrive fallbacks for releases that have no HubCloud link.
        for ((dlItem, server) in pendingHubDrives) {
            if (dlItem == null || dlItem !in seenDlItemHubCloud) {
                Log.d(TAG, "parseDetail server (fallback): '${server.name}' -> ${hostOf(server.url)}")
                servers.add(server)
            }
        }
        return DetailInfo(title, poster, synopsis, servers)
    }

    private fun isRootOnlyUrl(url: String): Boolean = try {
        val uri = URI(url)
        val path = uri.path.orEmpty()
        (path.isBlank() || path == "/") && uri.rawQuery.isNullOrBlank()
    } catch (_: Exception) {
        false
    }

    private fun extractServerLabel(el: Element, configuredTag: String): String {
        val hasMeta = { txt: String -> META_HINT_RX.containsMatchIn(txt) }
        var fallbackHeading = ""

        // 4KHDHub layout: pull title/size/zip info from enclosing .download-item container.
        val dlItem = el.parents().firstOrNull { it.hasClass("download-item") }
        if (dlItem != null) {
            val fileTitle = dlItem.selectFirst(".file-title")?.text()?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
            val headerEl = dlItem.selectFirst(".download-header")
            val headerTitle = headerEl?.text()?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
            val zipTag = if (fileTitle.endsWith(".zip", ignoreCase = true)) " [ZIP]" else ""
            if (headerTitle.isNotEmpty() && hasMeta(headerTitle)) {
                return headerTitle + zipTag
            }
            if (fileTitle.isNotEmpty()) {
                return fileTitle + zipTag
            }
        }

        // Walk up to 4 ancestors and scan preceding siblings for quality/size headings.
        var cur: Element? = el
        var depth = 0
        while (cur != null && depth <= 4) {
            var sib = cur.previousElementSibling()
            var steps = 0
            while (sib != null && steps < 4) {
                val tag = sib.tagName().lowercase(Locale.US)
                val text = sib.text().replace(Regex("""\s+"""), " ").trim()
                if (text.isNotEmpty() && text.length <= 220) {
                    // Stop if we crossed into a completely unrelated huge section.
                    val isHeading = tag in HEADING_TAGS ||
                        (configuredTag.isNotBlank() && tag.equals(configuredTag, ignoreCase = true))
                    if (hasMeta(text)) {
                        return text
                    }
                    if (isHeading && fallbackHeading.isEmpty() && text.length <= 140) {
                        fallbackHeading = text
                    }
                }
                sib = sib.previousElementSibling()
                steps++
            }
            cur = cur.parent()
            depth++
        }

        // Also check parent text if compact (e.g. "1080p [2.8 GB] [HubCloud]").
        val parentText = el.parent()?.text()?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
        if (parentText.length in 3..180 && hasMeta(parentText)) {
            return parentText
        }

        return fallbackHeading
    }

    private fun buildServerDisplayName(
        label: String,
        titleAttr: String,
        linkText: String,
        index: Int
    ): String {
        val clean = { s: String -> s.replace(Regex("""\s+"""), " ").trim() }
        val l = clean(label)
        val t = clean(titleAttr)
        val tx = clean(linkText)

        // If the link text itself already carries quality/size (e.g. "720p x264 [1GB]"), use it directly
        // so we never accidentally prepend the previous server's heading on HDHub4u/MoviesDrive.
        // If link text only carries size (e.g. VegaMovies "Click Here To Download [2.4GB]") and heading has resolution, combine them.
        if (tx.isNotEmpty() && META_HINT_RX.containsMatchIn(tx)) {
            if (!RES_HINT_RX.containsMatchIn(tx) && l.isNotEmpty() && RES_HINT_RX.containsMatchIn(l)) {
                val compactTx = tx.replace(CLICK_DOWNLOAD_PREFIX_RX, "").trim()
                return if (compactTx.isNotEmpty()) "$l — $compactTx" else l
            }
            return tx
        }
        // Prefer whichever carries quality/size info.
        val primary = when {
            l.isNotEmpty() && META_HINT_RX.containsMatchIn(l) -> l
            t.isNotEmpty() && META_HINT_RX.containsMatchIn(t) -> t
            l.isNotEmpty() -> l
            tx.isNotEmpty() && !isGenericButton(tx) -> tx
            t.isNotEmpty() && !isGenericButton(t) -> t
            tx.isNotEmpty() -> tx
            t.isNotEmpty() -> t
            else -> "Server $index"
        }

        // Append short button label (like "HubCloud" / "GDFlix") if useful and not already present.
        val extra = listOf(tx, t).firstOrNull {
            it.isNotEmpty() &&
                it.length <= 28 &&
                !isGenericButton(it) &&
                !primary.contains(it, ignoreCase = true)
        }
        return if (extra != null) "$primary — $extra" else primary
    }

    private fun isGenericButton(text: String): Boolean {
        val low = text.lowercase(Locale.US)
        return low in setOf("download", "download now", "download link", "click here", "watch", "watch online", "link", "server")
    }

    /**
     * Parallel BFS resolver: crawls mirror pages concurrently (up to 6 at a time),
     * verifies candidates with Range: bytes=0-511 magic-byte checks, and if any
     * candidate turns out to be an HTML landing page it crawls that page for the
     * real direct video URL instead of handing HTML to ExoPlayer.
     */
    suspend fun resolveStreams(
        pageUrl: String,
        onStatus: ((String) -> Unit)? = null,
        expectedSizeGb: Double? = null,
        expectedTitle: String? = null
    ): ResolveResult =
        coroutineScope {
            val visited = ConcurrentHashMap.newKeySet<String>()
            val rawStreams = ConcurrentHashMap<String, String>() // url -> referer
            val frames = ConcurrentHashMap.newKeySet<String>()
            val failedHosts = ConcurrentHashMap.newKeySet<String>()
            val sem = Semaphore(6)

            var frontier = listOf(pageUrl to pageUrl) // (url, referer)
            visited.add(pageUrl)

            var verifiedLive: List<StreamCandidate> = emptyList()

            // Stage 1: CloudStream-style parallel host extractors (Mdrive -> VCloud/HubCloud/GDFlix/Filepress/PixelDrain/Direct).
            try {
                onStatus?.invoke("Running mirror extractors…")
                var extFrontier = listOf(ExtractedLink(pageUrl, pageUrl, "root"))
                val extVisited = ConcurrentHashMap.newKeySet<String>()
                extVisited.add(pageUrl)
                for (wave in 0..3) {
                    if (extFrontier.isEmpty()) break
                    val (directHits, nextHops) = ExtractorRegistry.runWave(
                        links = extFrontier,
                        fetch = { u, r -> fetch(u, r, forCrawl = true) },
                        session = { u, r, form -> fetchWithJar(u, r, form) },
                        onError = { host, _ -> failedHosts.add(host) },
                        setCookie = { u, n, v -> putJarCookie(u, n, v) }
                    )
                    for (d in directHits) {
                        if (hostOf(d.url).contains('.') && !isJunkMediaUrl(d.url)) {
                            rawStreams.putIfAbsent(d.url, d.referer)
                        }
                    }
                    if (rawStreams.isNotEmpty()) {
                        // Season archives surface one verified file per episode plus mirrors; probe enough to cover all.
                        val toProbe = rawStreams.entries
                            .sortedByDescending { staticStreamScore(it.key) }
                            .take(30)
                        onStatus?.invoke("Verifying ${toProbe.size} mirror${if (toProbe.size == 1) "" else "s"}…")
                        val probed = toProbe.map { (candUrl, candRef) ->
                            async(Dispatchers.IO) { sem.withPermit { probeStream(candUrl, candRef) } }
                        }.awaitAll()
                        val extraHops = ArrayList<ExtractedLink>()
                        for (c in probed) {
                            if (frames.size < 8 && c.referer.startsWith("http")) frames.add(c.referer)
                            if (c.statusCode == 0 && c.host.isNotBlank()) failedHosts.add(c.host)
                            if (c.isHtml) {
                                rawStreams.remove(c.url)
                                if (c.statusCode in 200..299 && extVisited.add(c.url)) {
                                    extraHops.add(ExtractedLink(c.url, c.referer, "html-hop"))
                                    frontier = frontier + (c.url to c.referer)
                                }
                            } else if (c.statusCode in listOf(400, 403, 404, 410) || c.statusCode >= 500) {
                                rawStreams.remove(c.url)
                            }
                        }
                        verifiedLive = probed
                            .filter {
                                !it.isHtml &&
                                    it.isVerifiedVideo &&
                                    matchesExpectedSize(it, expectedSizeGb) &&
                                    matchesExpectedTitle(it, expectedTitle)
                            }
                            .sortedByDescending { sizeAwareScore(it, expectedSizeGb) }
                        if (verifiedLive.isNotEmpty()) {
                            Log.d(TAG, "extractor wave $wave found ${verifiedLive.size} verified stream(s); top=${verifiedLive.first().host} size=${formatBytes(verifiedLive.first().contentLengthBytes)} file='${verifiedLive.first().fileName.orEmpty()}'")
                            break
                        }
                        extFrontier = (nextHops + extraHops)
                            .filter { hostOf(it.url).contains('.') && extVisited.add(it.url) }
                            .sortedByDescending { linkPriority(it.url) }
                            .take(24)
                        continue
                    }
                    extFrontier = nextHops
                        .filter { hostOf(it.url).contains('.') && extVisited.add(it.url) }
                        .sortedByDescending { linkPriority(it.url) }
                        .take(24)
                }
            } catch (e: Exception) {
                Log.d(TAG, "extractor stage error: ${e.message}")
            }

            if (verifiedLive.isNotEmpty()) {
                return@coroutineScope ResolveResult(
                    streams = verifiedLive.map { it.url },
                    frames = frames.toList(),
                    ranked = verifiedLive,
                    referers = verifiedLive.map { it.referer },
                    failedHosts = failedHosts.toList().sorted()
                )
            }

            // Stage 2: Generic parallel BFS crawler fallback for unknown/rotated mirror hosts.
            for (depth in 0..(cfg.maxCrawlDepth + 1)) {
                if (frontier.isEmpty()) break
                onStatus?.invoke(
                    if (depth == 0) "Opening mirror page…"
                    else "Scanning ${frontier.size} mirror link${if (frontier.size == 1) "" else "s"}…"
                )

                val nextWave = ConcurrentHashMap<String, String>()

                frontier.map { (url, ref) ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            val h = hostOf(url)
                            if (ExtractorRegistry.isDeadHost(h)) return@withPermit
                            val html = try {
                                fetch(url, ref, forCrawl = true)
                            } catch (e: Exception) {
                                if (h.isNotBlank()) {
                                    failedHosts.add(h)
                                    val msg = e.message.orEmpty().lowercase(Locale.US)
                                    if (msg.contains("failed to connect") || msg.contains("timeout") || msg.contains("unable to resolve")) {
                                        ExtractorRegistry.markDeadHost(h)
                                    }
                                }
                                Log.d(TAG, "crawl fail depth=$depth $h: ${e.message}")
                                return@withPermit
                            }

                            if (frames.size < 8) frames.add(url)

                            // Extract candidate media URLs from HTML + unescaped JS strings.
                            val unescaped = html.replace("\\/", "/").replace("&amp;", "&")
                            for (rx in cfg.streamRegex) {
                                for (m in rx.findAll(unescaped)) {
                                    val media = normalizeCandidate(m.value) ?: continue
                                    if (!isJunkMediaUrl(media)) {
                                        rawStreams.putIfAbsent(media, url)
                                    }
                                }
                            }

                            // Also scan hrefs directly pointing to video files (.mkv/.mp4/.m3u8/.webm) — preserves spaces!
                            val doc = Jsoup.parse(html, url)
                            for (a in doc.select("a[href]")) {
                                val href = sanitizeMediaUrl(a.absUrl("href"))
                                if (href.startsWith("http") && isLikelyVideoExtension(href)) {
                                    rawStreams.putIfAbsent(href, url)
                                }
                            }
                            for (src in doc.select("video source[src], video[src]")) {
                                val s = absolute(url, src, "src")
                                if (s.startsWith("http") && !isJunkMediaUrl(s)) {
                                    rawStreams.putIfAbsent(s, url)
                                }
                            }

                            if (depth >= cfg.maxCrawlDepth) return@withPermit

                            val links = LinkedHashSet<String>()

                            // iframes
                            for (f in doc.select(cfg.iframeSelector)) {
                                val frameUrl = absolute(url, f, cfg.iframeAttr)
                                if (frameUrl.startsWith("http") && isAllowedFollow(frameUrl)) {
                                    links.add(frameUrl)
                                }
                            }

                            // meta refresh redirect
                            doc.selectFirst("meta[http-equiv=refresh]")?.attr("content")?.let { c ->
                                META_REFRESH_RX.find(c)?.groupValues?.get(1)?.trim()?.let { target ->
                                    val abs = resolve(url, target)
                                    if (abs.startsWith("http") && !isJunkMediaUrl(abs)) links.add(abs)
                                }
                            }

                            // JS redirects & button links (window.location / location.href / window.open / var url = ...)
                            for (m in JS_REDIRECT_RX.findAll(unescaped)) {
                                val target = resolve(url, m.groupValues[1].trim())
                                if (target.startsWith("http") && !isJunkMediaUrl(target) && !isIgnoredLink(target)) {
                                    if (isLikelyVideoExtension(target)) {
                                        rawStreams.putIfAbsent(target, url)
                                    } else if (isAllowedFollow(target)) {
                                        links.add(target)
                                    }
                                }
                            }
                            for (m in JS_VAR_URL_RX.findAll(unescaped)) {
                                val target = resolve(url, m.groupValues[1].trim())
                                if (target.startsWith("http") && !isJunkMediaUrl(target) && !isIgnoredLink(target)) {
                                    if (isLikelyVideoExtension(target)) {
                                        rawStreams.putIfAbsent(target, url)
                                    } else if (isAllowedFollow(target)) {
                                        links.add(target)
                                    }
                                }
                            }

                            // data-url / data-href / onclick links used by V-Cloud / HubCloud / Filepress buttons
                            for (el in doc.select("[data-url], [data-href], [onclick]")) {
                                val rawAttr = el.attr("data-url").ifBlank { el.attr("data-href") }
                                if (rawAttr.startsWith("http") && !isJunkMediaUrl(rawAttr) && !isIgnoredLink(rawAttr)) {
                                    if (isLikelyVideoExtension(rawAttr)) rawStreams.putIfAbsent(rawAttr, url)
                                    else if (isAllowedFollow(rawAttr)) links.add(rawAttr)
                                }
                                val oc = el.attr("onclick")
                                if (oc.isNotBlank()) {
                                    for (m in JS_HTTP_URL_RX.findAll(oc)) {
                                        val u = m.groupValues[1].trim()
                                        if (!isJunkMediaUrl(u) && !isIgnoredLink(u)) {
                                            if (isLikelyVideoExtension(u)) rawStreams.putIfAbsent(u, url)
                                            else if (isAllowedFollow(u)) links.add(u)
                                        }
                                    }
                                }
                            }

                            // anchors matching followHosts OR recognizable mirror/download button text
                            for (a in doc.select("a[href]")) {
                                val href = a.absUrl("href")
                                if (!href.startsWith("http") || isJunkMediaUrl(href) || isIgnoredLink(href)) continue
                                val btnText = a.text().trim()
                                if (isAllowedFollow(href) || isMirrorButtonText(btnText)) {
                                    links.add(href)
                                }
                            }

                            // Deduplicate and prioritize fastest direct/resumable mirror chains.
                            links
                                .sortedByDescending { linkPriority(it) }
                                .take(cfg.maxFollowPerPage)
                                .forEach { candidate ->
                                    if (visited.add(candidate)) {
                                        nextWave.putIfAbsent(candidate, url)
                                    }
                                }
                        }
                    }
                }.awaitAll()

                // Probe newly discovered candidates before deciding to exit early!
                if (rawStreams.isNotEmpty()) {
                    val toProbe = rawStreams.entries
                        .filter { hostOf(it.key).isNotBlank() }
                        .sortedByDescending { staticStreamScore(it.key) }
                        .take(10)

                    onStatus?.invoke("Verifying ${toProbe.size} mirror${if (toProbe.size == 1) "" else "s"}…")

                    val probed = toProbe.map { (candUrl, candRef) ->
                        async(Dispatchers.IO) {
                            sem.withPermit { probeStream(candUrl, candRef) }
                        }
                    }.awaitAll()

                    // Any candidate that returned HTML is actually a landing page — follow it next wave!
                    for (c in probed) {
                        if (c.statusCode == 0 && c.host.isNotBlank()) {
                            failedHosts.add(c.host)
                        }
                        if (c.isHtml) {
                            rawStreams.remove(c.url)
                            if (c.statusCode in 200..299 && visited.add(c.url)) {
                                nextWave.putIfAbsent(c.url, c.referer)
                            }
                            if (c.statusCode in 200..299) {
                                Log.d(TAG, "candidate is HTML -> re-crawling ${c.host}")
                            }
                        } else if (c.statusCode in listOf(400, 403, 404, 410) || c.statusCode >= 500) {
                            rawStreams.remove(c.url)
                            Log.d(TAG, "candidate dead (${c.statusCode}) ${c.host}")
                        }
                    }

                    verifiedLive = probed
                        .filter {
                            !it.isHtml &&
                                it.isVerifiedVideo &&
                                matchesExpectedSize(it, expectedSizeGb) &&
                                matchesExpectedTitle(it, expectedTitle)
                        }
                        .sortedByDescending { sizeAwareScore(it, expectedSizeGb) }

                    if (verifiedLive.isNotEmpty()) {
                        Log.d(TAG, "found ${verifiedLive.size} verified stream(s); top=${verifiedLive.first().host} mime=${verifiedLive.first().mimeType} size=${formatBytes(verifiedLive.first().contentLengthBytes)} file='${verifiedLive.first().fileName.orEmpty()}'")
                        break
                    }
                }

                frontier = nextWave.entries
                    .map { it.key to it.value }
                    .sortedByDescending { linkPriority(it.first) }
                    .take(cfg.maxFollowPerPage * 2)
            }

            if (verifiedLive.isEmpty()) {
                Log.w(TAG, "no verified video streams found; frames=${frames.size} failed=$failedHosts")
                return@coroutineScope ResolveResult(
                    streams = emptyList(),
                    frames = frames.toList(),
                    ranked = emptyList(),
                    referers = emptyList(),
                    failedHosts = failedHosts.toList().sorted()
                )
            }

            ResolveResult(
                streams = verifiedLive.map { it.url },
                frames = frames.toList(),
                ranked = verifiedLive,
                referers = verifiedLive.map { it.referer },
                failedHosts = failedHosts.toList().sorted()
            )
        }

    /**
     * Rejects mismatched unrelated files returned by polluted mirror pages:
     * when the server label states >= 1 GB, require probed Content-Range size
     * within [0.65x .. 1.45x] of that expected file size.
     */
    private fun matchesExpectedSize(c: StreamCandidate, expectedSizeGb: Double?): Boolean {
        if (expectedSizeGb == null || expectedSizeGb < 1.0) return true
        if (c.isHls || c.contentLengthBytes <= 0L) return true
        val actualGb = c.contentLengthBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val ok = actualGb in (expectedSizeGb * 0.90)..(expectedSizeGb * 1.10)
        if (!ok) {
            Log.d(TAG, "reject size mismatch ${c.host}: actual=${String.format(Locale.US, "%.2f", actualGb)}GB expected=${String.format(Locale.US, "%.2f", expectedSizeGb)}GB")
        }
        return ok
    }

    private val FILENAME_CD_RX = Regex("""filename\*?=(?:UTF-8''|")?([^";\r\n]+)""", RegexOption.IGNORE_CASE)
    private val TITLE_STOP_WORDS = setOf("the", "of", "for", "a", "an", "in", "on", "to", "and", "at", "by", "is", "it")
    private val TITLE_TECH_WORDS = setOf(
        "2160p", "4k", "uhd", "1080p", "720p", "480p", "360p", "mkv", "mp4", "avi", "webm", "m3u8",
        "web", "dl", "webdl", "webrip", "hdrip", "bluray", "bdrip", "brrip", "remux", "hdtv", "dvdrip",
        "hevc", "x265", "x264", "h264", "h265", "av1", "hdr", "hdr10", "dv", "dovi", "10bit", "8bit",
        "dual", "multi", "audio", "hindi", "hin", "english", "eng", "tamil", "telugu", "malayalam",
        "kannada", "punjabi", "bengali", "marathi", "esub", "esubs", "sub", "subs", "hq", "org",
        "ddp5", "dd5", "dd", "aac", "ac3", "eac3", "atmos", "imax", "extended", "unrated", "uncut",
        "proper", "repack", "hd", "fhd", "full", "movie", "download", "video", "file", "stream", "index"
    )
    private val INDIAN_ONLY_RX = Regex(
        """\b(bollywood|tollywood|kollywood|mollywood|south[-._ ]?indian|desi|bhojpuri|marathi|gujarati|bengali|punjabi)\b""",
        RegexOption.IGNORE_CASE
    )
    private val HINDI_TAG_RX = Regex("""\b(hindi|hin)\b""", RegexOption.IGNORE_CASE)
    private val ENGLISH_OR_DUAL_RX = Regex("""\b(english|eng|dual|multi)\b""", RegexOption.IGNORE_CASE)

    private fun extractFileName(contentDisposition: String?, finalUrl: String): String? {
        if (!contentDisposition.isNullOrBlank()) {
            val raw = FILENAME_CD_RX.find(contentDisposition)?.groupValues?.get(1)?.trim()?.trim('"')
            if (!raw.isNullOrBlank()) {
                val decoded = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                if (decoded.length >= 4) return decoded
            }
        }
        val path = finalUrl.substringBefore('?').substringBefore('#')
        val lastSeg = path.substringAfterLast('/')
        if (lastSeg.length >= 6 && (lastSeg.contains('.') || lastSeg.contains('-') || lastSeg.contains('_'))) {
            val decoded = runCatching { java.net.URLDecoder.decode(lastSeg, "UTF-8") }.getOrDefault(lastSeg)
            // Ignore bare hex/UUID blobs (no readable title words).
            if (Regex("""[A-Za-z]{3,}""").containsMatchIn(decoded.substringBeforeLast('.'))) {
                return decoded
            }
        }
        return null
    }

    private fun coreTitleTokens(raw: String): Set<String> =
        raw.lowercase(Locale.US)
            .replace(Regex("""\([^()]*\)|\[[^\[\]]*]"""), " ")
            .split(Regex("""[^a-z0-9]+"""))
            .filter {
                it.length >= 2 &&
                    it !in TITLE_STOP_WORDS &&
                    it !in TITLE_TECH_WORDS &&
                    !Regex("""^(19|20)\d{2}$""").matches(it) &&
                    !Regex("""^\d+(?:mb|gb|kbps|fps)$""").matches(it)
            }
            .toSet()

    /**
     * Verifies the stream's actual filename (from Content-Disposition or URL path)
     * matches the requested movie title and is not a Bollywood/Hindi-only mismatch.
     */
    private fun matchesExpectedTitle(c: StreamCandidate, expectedTitle: String?): Boolean {
        val target = expectedTitle?.trim().orEmpty()
        val file = c.fileName?.trim().orEmpty()
        if (target.isBlank() || file.isBlank()) return true

        val targetLow = target.lowercase(Locale.US)
        val fileLow = file.lowercase(Locale.US)
        val targetIsIndian = INDIAN_ONLY_RX.containsMatchIn(targetLow) || HINDI_TAG_RX.containsMatchIn(targetLow)

        // Block obvious Bollywood/regional or Hindi-only files when playing a non-Hindi/Hollywood title.
        if (!targetIsIndian) {
            if (INDIAN_ONLY_RX.containsMatchIn(fileLow)) {
                Log.d(TAG, "reject regional file mismatch ${c.host}: file='$file' expected='$target'")
                return false
            }
            if (HINDI_TAG_RX.containsMatchIn(fileLow) && !ENGLISH_OR_DUAL_RX.containsMatchIn(fileLow)) {
                Log.d(TAG, "reject Hindi-only mismatch ${c.host}: file='$file' expected='$target'")
                return false
            }
        }

        val tTokens = coreTitleTokens(target)
        val fTokens = coreTitleTokens(file)
        if (tTokens.isEmpty() || fTokens.size < 2) return true

        val overlap = tTokens.intersect(fTokens).size
        val ratio = overlap.toDouble() / tTokens.size.toDouble()
        val minRatio = if (tTokens.size == 1) 1.0 else 0.5
        val ok = overlap > 0 && ratio >= minRatio
        if (!ok) {
            Log.d(TAG, "reject title mismatch ${c.host}: file='$file' expected='$target' (overlap=$overlap/${tTokens.size})")
        }
        return ok
    }

    private fun sizeAwareScore(c: StreamCandidate, expectedSizeGb: Double?): Int {
        if (expectedSizeGb == null || expectedSizeGb <= 0.0 || c.contentLengthBytes <= 0L) return c.score
        val actualGb = c.contentLengthBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val relDiff = kotlin.math.abs(actualGb - expectedSizeGb) / expectedSizeGb
        val bonus = (220 - (relDiff * 400.0).toInt()).coerceIn(-200, 220)
        return c.score + bonus
    }

    private fun probeStream(rawUrl: String, referer: String): StreamCandidate {
        val url = sanitizeMediaUrl(rawUrl)
        val host = hostOf(url)
        val extHls = url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        val start = System.nanoTime()
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", cfg.userAgent)
                .apply {
                    if (referer.isNotBlank()) header("Referer", referer)
                }
                .header("Accept-Encoding", "identity")
                .header("Connection", "close")
                .apply {
                    if (!extHls) header("Range", "bytes=0-511")
                }
                .get()
                .build()
            probeClient.newCall(req).execute().use { resp ->
                val latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                val code = resp.code
                val contentRange = resp.header("Content-Range")
                val totalBytes = parseTotalBytes(contentRange)
                    ?: resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 512L }
                    ?: -1L
                val acceptRanges = resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                val seekable = code == 206 || acceptRanges
                val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                val fileName = extractFileName(resp.header("Content-Disposition"), resp.request.url.toString())

                // Read up to 512 bytes to inspect magic bytes (prevents HTML pages reaching ExoPlayer).
                val sample = ByteArray(512)
                var read = 0
                val stream = resp.body?.byteStream()
                if (stream != null) {
                    while (read < sample.size) {
                        val n = stream.read(sample, read, sample.size - read)
                        if (n <= 0) break
                        read += n
                    }
                }
                val headBytes = sample.copyOf(read)
                val headText = headBytes.toString(Charsets.UTF_8).trimStart()
                val headLow = headText.lowercase(Locale.US)

                val isHls = extHls ||
                    contentType.contains("mpegurl") ||
                    headText.startsWith("#EXTM3U")

                val looksLikeHtml = contentType.contains("text/html") ||
                    contentType.contains("application/json") ||
                    headLow.startsWith("<!doctype") ||
                    headLow.startsWith("<html") ||
                    headLow.startsWith("<head") ||
                    headLow.startsWith("<script") ||
                    headLow.startsWith("<body") ||
                    headLow.startsWith("<div") ||
                    (headLow.startsWith("<?xml") && !headLow.contains("<mpd")) ||
                    (headLow.startsWith("{") && !isHls)

                val detectedMime = detectMimeType(url, contentType, headBytes, isHls)
                val looksLikeZip = contentType.contains("x-zip") ||
                    contentType.contains("application/zip") ||
                    (headBytes.size >= 4 &&
                        headBytes[0] == 'P'.code.toByte() && headBytes[1] == 'K'.code.toByte() &&
                        headBytes[2] == 0x03.toByte() && headBytes[3] == 0x04.toByte())
                val hasVideoMagic = isHls || detectedMime != null || contentType.startsWith("video/")
                val isOkHttpStatus = code in 200..299
                // Allow octet-stream and even spoofed non-HTML headers ONLY when not an actual ZIP archive.
                val isVerifiedVideo = isOkHttpStatus &&
                    !looksLikeHtml &&
                    !looksLikeZip &&
                    (hasVideoMagic || contentType.contains("octet-stream"))

                var score = staticStreamScore(url)
                when {
                    looksLikeHtml -> score -= 800
                    code == 206 -> score += 220
                    isOkHttpStatus -> score += 170
                    code in listOf(403, 404, 410) || code >= 500 -> score -= 800
                }
                if (isHls && isVerifiedVideo) score += 140
                if (hasVideoMagic && !looksLikeHtml) score += 90
                if (seekable) score += 60
                score += (150 - (latencyMs / 25).toInt()).coerceIn(-100, 150)

                Log.d(
                    TAG,
                    "probe $host code=$code ct='$contentType' mime=$detectedMime html=$looksLikeHtml verified=$isVerifiedVideo size=${formatBytes(totalBytes)} ${latencyMs}ms file='${fileName.orEmpty()}'"
                )

                StreamCandidate(
                    url = url,
                    host = host,
                    referer = referer,
                    mimeType = detectedMime,
                    latencyMs = latencyMs,
                    contentLengthBytes = totalBytes,
                    isHls = isHls,
                    isHtml = looksLikeHtml,
                    isVerifiedVideo = isVerifiedVideo,
                    seekable = seekable,
                    statusCode = code,
                    score = score,
                    fileName = fileName
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "probe error $host: ${e.message}")
            StreamCandidate(
                url = url,
                host = host,
                referer = referer,
                latencyMs = -1L,
                contentLengthBytes = -1L,
                isHls = extHls,
                isHtml = false,
                isVerifiedVideo = false,
                seekable = false,
                statusCode = 0,
                score = staticStreamScore(url) - 400
            )
        }
    }

    private fun detectMimeType(
        url: String,
        contentType: String,
        bytes: ByteArray,
        isHls: Boolean
    ): String? {
        if (isHls) return "application/x-mpegURL"
        if (bytes.size >= 4) {
            // EBML header -> MKV / WebM
            if (bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
                bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
            ) {
                return if (contentType.contains("webm")) "video/webm" else "video/x-matroska"
            }
            // FLV
            if (bytes[0] == 'F'.code.toByte() && bytes[1] == 'L'.code.toByte() && bytes[2] == 'V'.code.toByte()) {
                return "video/x-flv"
            }
        }
        if (bytes.size >= 8) {
            // MP4 / MOV 'ftyp' box
            if (bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
            ) {
                return "video/mp4"
            }
            // AVI 'RIFF'
            if (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
            ) {
                return "video/avi"
            }
        }
        if (bytes.size >= 189 && bytes[0] == 0x47.toByte() && bytes[188] == 0x47.toByte()) {
            return "video/mp2t"
        }
        // Fallback to HTTP Content-Type / URL extension
        return when {
            contentType.contains("matroska") -> "video/x-matroska"
            contentType.contains("mp4") -> "video/mp4"
            contentType.contains("webm") -> "video/webm"
            contentType.contains("dash+xml") -> "application/dash+xml"
            else -> {
                val clean = url.substringBefore('?').lowercase(Locale.US)
                when {
                    clean.endsWith(".mkv") -> "video/x-matroska"
                    clean.endsWith(".mp4") || clean.endsWith(".m4v") -> "video/mp4"
                    clean.endsWith(".webm") -> "video/webm"
                    clean.endsWith(".mpd") -> "application/dash+xml"
                    else -> null
                }
            }
        }
    }

    private fun normalizeCandidate(raw: String): String? {
        val cleaned = sanitizeMediaUrl(
            raw.replace("\\/", "/")
                .replace("&amp;", "&")
                .trim()
                .trimEnd('"', '\'', ')', ']', '}', ',', ';')
        )
        val candidate = when {
            cleaned.startsWith("//") -> "https:$cleaned"
            cleaned.startsWith("http") -> cleaned
            else -> return null
        }
        // Reject malformed matches without a valid hostname (prevents blank-host 400 probes).
        return if (hostOf(candidate).contains('.')) candidate else null
    }

    private fun parseTotalBytes(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0 || slash == contentRange.lastIndex) return null
        val total = contentRange.substring(slash + 1).trim()
        return if (total == "*") null else total.toLongOrNull()
    }

    private fun isAllowedFollow(url: String): Boolean {
        val host = hostOf(url)
        return host.isNotEmpty() && cfg.followHosts.any { host.contains(it) }
    }

    private fun isLikelyVideoExtension(url: String): Boolean {
        val clean = url.substringBefore('?').lowercase(Locale.US)
        return clean.endsWith(".m3u8") ||
            clean.endsWith(".mp4") ||
            clean.endsWith(".mkv") ||
            clean.endsWith(".webm") ||
            clean.endsWith(".m4v") ||
            clean.endsWith(".mpd")
    }

    private fun isMirrorButtonText(text: String): Boolean {
        if (text.isBlank() || text.length > 60) return false
        return MIRROR_BUTTON_RX.containsMatchIn(text)
    }

    private fun isIgnoredLink(url: String): Boolean {
        val low = url.lowercase(Locale.US)
        return low.contains("/cdn-cgi/") ||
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
            low.contains("exoclick") ||
            low.contains("winexch") ||
            low.contains("/drive/admin") ||
            low.contains("wa.me/") ||
            low.contains("mailto:")
    }

    private fun linkPriority(url: String): Int {
        val low = url.lowercase(Locale.US)
        return when {
            isLikelyVideoExtension(low) -> 140
            low.contains("r2.dev") || low.contains("r2.cloudflarestorage.com") -> 125
            low.contains("fastcdn") || low.contains("fastserver") || low.contains("speed-dl") || low.contains("fast-dl.") -> 115
            low.contains("gamerxyt") -> 105
            low.contains("vcloud") || low.contains("v-cloud") -> 100
            low.contains("hubcloud") -> 98
            low.contains("hubcdn") -> 94
            low.contains("hubdrive") -> 86
            low.contains("vdrive") || low.contains("v-drive") -> 88
            low.contains("gdflix") -> 85
            low.contains("filepress") || low.contains("fpgo") -> 80
            low.contains("mdrive") -> 50
            else -> 25
        }
    }

    private fun staticStreamScore(url: String): Int {
        val low = url.lowercase(Locale.US)
        var score = 0
        if (low.contains(".m3u8")) score += 160
        else if (low.contains(".mp4")) score += 95
        else if (low.contains(".mkv")) score += 80
        if (low.contains("fastcdn-dl.pages.dev")) score += 45
        if (low.contains("fastserver.instadl.rest")) score += 50
        if (low.contains("r2.dev") || low.contains("r2.cloudflarestorage.com")) score += 55
        if (low.contains("speed-dl.mxgserver.workers.dev")) score += 40
        if (low.contains("trailer") || low.contains("sample")) score -= 300
        return score
    }

    private fun isJunkMediaUrl(url: String): Boolean {
        val low = url.lowercase(Locale.US).substringBefore('?')
        return low.endsWith(".jpg") ||
            low.endsWith(".jpeg") ||
            low.endsWith(".png") ||
            low.endsWith(".webp") ||
            low.endsWith(".gif") ||
            low.endsWith(".svg") ||
            low.endsWith(".css") ||
            low.endsWith(".js") ||
            low.endsWith(".ico") ||
            low.endsWith(".srt") ||
            low.endsWith(".vtt")
    }

    private fun pickHighestResImage(base: String, img: Element, primaryAttr: String): String? {
        // Prefer the widest candidate in srcset / data-srcset for razor-sharp TV posters.
        val srcset = img.attr("srcset").ifBlank { img.attr("data-srcset") }
        if (srcset.isNotBlank()) {
            val best = srcset.split(',')
                .mapNotNull { part ->
                    val tokens = part.trim().split(Regex("""\s+"""))
                    val rawUrl = tokens.firstOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val width = tokens.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0
                    val abs = if (rawUrl.startsWith("http")) rawUrl
                    else if (rawUrl.startsWith("//")) "https:$rawUrl"
                    else resolve(base, rawUrl)
                    abs to width
                }
                .maxByOrNull { it.second }
            if (best != null && best.first.startsWith("http")) return upgradePosterRes(best.first)
        }
        val fallback = absolute(base, img, "data-original")
            .ifBlank { absolute(base, img, "data-src") }
            .ifBlank { absolute(base, img, "data-lazy-src") }
            .ifBlank { absolute(base, img, primaryAttr) }
        return upgradePosterRes(fallback).ifBlank { null }
    }

    /** Upgrade small TMDB poster sizes (w185/w342/w400) to crisp w780 for 1080p/4K Android TVs. */
    private fun upgradePosterRes(url: String): String {
        if (url.isBlank()) return ""
        return url.replace(TMDB_SMALL_RX, "/t/p/w780/")
    }

    private fun absolute(base: String, element: Element, attr: String): String {
        val abs = element.absUrl(attr)
        if (abs.isNotBlank()) return abs
        val raw = element.attr(attr).trim()
        if (raw.isBlank()) return ""
        if (raw.startsWith("http")) return raw
        if (raw.startsWith("//")) return "https:$raw"
        return resolve(base, raw)
    }

    private fun resolve(base: String, link: String): String = try {
        URI(base).resolve(link).toString()
    } catch (_: Exception) {
        link
    }

    companion object {
        private const val TAG = "TVStreamer"
        private val sharedPool = ConnectionPool(10, 2, TimeUnit.MINUTES)
        private val sharedPlayerPool = ConnectionPool(4, 30, TimeUnit.SECONDS)
        private val sharedImagePool = ConnectionPool(12, 3, TimeUnit.MINUTES)
        private val sharedDispatcher = Dispatcher().apply {
            maxRequests = 28
            maxRequestsPerHost = 6
        }
        private val sharedImageDispatcher = Dispatcher().apply {
            maxRequests = 24
            maxRequestsPerHost = 12
        }
        private val HEADING_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
        private val META_HINT_RX = Regex(
            """(\b(2160p|4k|uhd|1080p|720p|480p|360p|hevc|x265|x264)\b|\d+(?:\.\d+)?\s*(gb|mb))""",
            RegexOption.IGNORE_CASE
        )
        private val RES_HINT_RX = Regex(
            """\b(2160p|4k|uhd|1080p|720p|480p|360p)\b""",
            RegexOption.IGNORE_CASE
        )
        private val CLICK_DOWNLOAD_PREFIX_RX = Regex(
            """^click\s+here\s+to\s+download\s*""",
            RegexOption.IGNORE_CASE
        )
        private val META_REFRESH_RX = Regex("""url\s*=\s*['"]?([^'">\s]+)""", RegexOption.IGNORE_CASE)
        private val JS_REDIRECT_RX = Regex(
            """(?:window\.location(?:\.href)?|location\.replace|window\.open)\s*[=(]\s*['"](https?://[^'"]+)['"]""",
            RegexOption.IGNORE_CASE
        )
        private val JS_VAR_URL_RX = Regex(
            """(?:var|let|const)\s+(?:url|link|dl|download|download_url|file_url|video_url|stream|src)\s*=\s*['"](https?://[^'"]+)['"]""",
            RegexOption.IGNORE_CASE
        )
        private val JS_HTTP_URL_RX = Regex("""['"](https?://[^'"]+)['"]""")
        private val MIRROR_BUTTON_RX = Regex(
            """\b(v-?cloud|v-?drive|hub\s*cloud|hub\s*drive|gd\s*flix|file\s*press|g-?drive|fast\s*server|instant\s*dl|resumable|direct\s*download|download\s*here|generate\s*direct|10\s*gbps|pixel\s*drain)\b""",
            RegexOption.IGNORE_CASE
        )
        private val TMDB_SMALL_RX = Regex("""/t/p/w(?:92|154|185|300|342|400|500)/""")

        fun unescape(value: String): String = Parser.unescapeEntities(value, false)
    }
}
