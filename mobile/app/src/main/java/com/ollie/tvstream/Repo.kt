package com.ollie.tvstream

import android.content.Context
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Single owner of multi-site config, scraper, Coil ImageLoader, and disk/memory caches.
 * Supports CloudStream-style instant switching between configured servers (e.g. Movies4u / 4KHDHub).
 */
object Repo {

    private const val RESOLVE_TTL_MS = 10L * 60L * 1000L // 10 minutes (signed URLs expire)
    private const val HOME_CACHE_TTL_MS = 20L * 60L * 1000L // 20 minutes stale-while-revalidate
    private const val PREF_ACTIVE_SITE = "active_site_id_v2"
    private const val PREF_REMOTE_CONFIG_URL = "remote_sites_json_url"
    const val DEFAULT_REMOTE_CONFIG_URL =
        "https://raw.githubusercontent.com/emenjayjack-stack/Timostream/main/sites.json"

    private val rowCache = ConcurrentHashMap<String, Row>()
    private val detailCache = ConcurrentHashMap<String, DetailInfo>()
    private val resolveCache = ConcurrentHashMap<String, Pair<Long, ResolveResult>>()
    private val scraperCache = ConcurrentHashMap<String, Scraper>()

    @Volatile
    private var discoverRowsCache: List<Row>? = null
    @Volatile
    var playbackActive: Boolean = false

    var sites: List<SiteConfig> = emptyList()
        private set
    var activeModeId: String = Cinemeta.SITE_ID
        private set
    lateinit var cfg: SiteConfig
        private set
    lateinit var scraper: Scraper
        private set
    private lateinit var appContext: Context

    fun init(context: Context) {
        if (::cfg.isInitialized) return
        appContext = context.applicationContext
        CfBridge.init(appContext)
        Cinemeta.initCache(appContext.cacheDir)
        sites = SiteConfig.loadAll(appContext)
        // Always launch on the clean Discover catalog while keeping all providers active silently.
        activeModeId = Cinemeta.SITE_ID
        cfg = sites.first()
        scraper = Scraper(cfg, appContext.cacheDir)
        scraperCache[cfg.id] = scraper

        val imageLoader = ImageLoader.Builder(appContext)
            .okHttpClient(scraper.imageClient)
            .fetcherDispatcher(Dispatchers.IO.limitedParallelism(8))
            .decoderDispatcher(Dispatchers.Default.limitedParallelism(4))
            .memoryCache {
                MemoryCache.Builder(appContext)
                    .maxSizePercent(0.15)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(appContext.cacheDir, "image_cache"))
                    .maxSizeBytes(120L * 1024L * 1024L)
                    .build()
            }
            .allowHardware(true)
            .allowRgb565(true)
            .crossfade(false)
            .build()
        Coil.setImageLoader(imageLoader)

        // Defer remote config sync and Cloudflare warmup so startup bandwidth goes 100% to catalog + posters.
        val remoteUrl = getRemoteConfigUrl()
        if (remoteUrl.isNotBlank()) {
            ioScope.launch {
                kotlinx.coroutines.delay(4_000L)
                runCatching { syncRemoteConfig(remoteUrl) }
            }
        }
        sites.firstOrNull { it.cloudflare }?.let { cfSite ->
            ioScope.launch {
                kotlinx.coroutines.delay(7_000L)
                runCatching {
                    scraperForSite(cfSite.id).fetch(cfSite.lists.firstOrNull()?.url ?: cfSite.baseUrl, cfSite.referer)
                }
            }
        }
    }

    fun getRemoteConfigUrl(): String =
        appContext.getSharedPreferences("tvstream_domains", Context.MODE_PRIVATE)
            .getString(PREF_REMOTE_CONFIG_URL, "").orEmpty()
            .ifBlank { DEFAULT_REMOTE_CONFIG_URL }

    fun saveRemoteConfigUrl(url: String) {
        appContext.getSharedPreferences("tvstream_domains", Context.MODE_PRIVATE)
            .edit().putString(PREF_REMOTE_CONFIG_URL, url.trim()).apply()
    }

    suspend fun syncRemoteConfig(remoteUrl: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanUrl = remoteUrl.trim()
        if (!cleanUrl.startsWith("http")) return@withContext false to "Enter a valid http(s) URL"
        try {
            val text = scraper.fetch(cleanUrl, cleanUrl)
            val parsed = SiteConfig.parseSitesJson(text)
            if (parsed.isEmpty()) return@withContext false to "Invalid JSON (missing 'sites' array)"
            File(appContext.filesDir, SiteConfig.OVERRIDE_FILE).writeText(text)
            saveRemoteConfigUrl(cleanUrl)
            reloadConfigs()
            true to "Synced ${parsed.size} server(s)!"
        } catch (e: Exception) {
            false to (e.message ?: "Sync failed")
        }
    }

    fun updateSiteDomain(siteId: String, newBaseUrl: String): Boolean {
        val trimmed = newBaseUrl.trim()
        if (trimmed.isBlank()) return false
        appContext.getSharedPreferences("tvstream_domains", Context.MODE_PRIVATE)
            .edit().putString("domain_$siteId", trimmed).apply()
        reloadConfigs()
        return true
    }

    fun resetConfigs() {
        File(appContext.filesDir, SiteConfig.OVERRIDE_FILE).delete()
        appContext.getSharedPreferences("tvstream_domains", Context.MODE_PRIVATE).edit().clear().apply()
        reloadConfigs()
    }

    private fun reloadConfigs() {
        val prevId = if (::cfg.isInitialized) cfg.id else null
        rowCache.clear()
        detailCache.clear()
        resolveCache.clear()
        scraperCache.clear()
        sites = SiteConfig.loadAll(appContext)
        cfg = sites.firstOrNull { it.id == prevId } ?: sites.first()
        scraper = Scraper(cfg, appContext.cacheDir)
        scraperCache[cfg.id] = scraper
    }

    fun scraperForSite(siteId: String?): Scraper {
        if (siteId.isNullOrBlank() || siteId == cfg.id) return scraper
        scraperCache[siteId]?.let { return it }
        val site = sites.firstOrNull { it.id == siteId } ?: return scraper
        return scraperCache.getOrPut(site.id) { Scraper(site, appContext.cacheDir) }
    }

    fun siteForId(siteId: String?): SiteConfig =
        sites.firstOrNull { it.id == siteId } ?: cfg

    fun siteIdForUrl(url: String): String? {
        val h = hostOf(url)
        if (h.isBlank()) return null
        return sites.firstOrNull {
            val sh = hostOf(it.baseUrl)
            sh.isNotBlank() && (h == sh || h.endsWith(".$sh") || sh.endsWith(".$h"))
        }?.id
    }

    fun switchSite(siteId: String): Boolean {
        if (siteId == Cinemeta.SITE_ID) {
            if (activeModeId == Cinemeta.SITE_ID) return false
            activeModeId = Cinemeta.SITE_ID
            appContext.getSharedPreferences("tvstream", Context.MODE_PRIVATE)
                .edit().putString(PREF_ACTIVE_SITE, Cinemeta.SITE_ID).apply()
            return true
        }
        val target = sites.firstOrNull { it.id == siteId } ?: return false
        if (activeModeId == target.id && cfg.id == target.id) return false
        activeModeId = target.id
        cfg = target
        scraper = scraperForSite(target.id)
        appContext.getSharedPreferences("tvstream", Context.MODE_PRIVATE)
            .edit().putString(PREF_ACTIVE_SITE, target.id).apply()
        return true
    }

    private fun rowKey(siteId: String, url: String) = "$siteId|$url"
    private fun homeCacheFile(siteId: String) = File(appContext.cacheDir, "home_cache_${siteId}_v2.json")

    fun isCacheStale(siteId: String = activeModeId, maxAgeMs: Long = HOME_CACHE_TTL_MS): Boolean {
        if (!::appContext.isInitialized) return true
        val file = homeCacheFile(siteId)
        if (!file.exists()) return true
        return (System.currentTimeMillis() - file.lastModified()) > maxAgeMs
    }

    private fun parseDiscoverJson(text: String): List<Row>? = try {
        val arr = JSONArray(text)
        val out = ArrayList<Row>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title")
            val itemsArr = o.optJSONArray("items") ?: JSONArray()
            val items = ArrayList<MediaEntry>(itemsArr.length())
            for (j in 0 until itemsArr.length()) {
                val io = itemsArr.optJSONObject(j) ?: continue
                items.add(
                    MediaEntry(
                        title = io.optString("title"),
                        url = io.optString("url"),
                        poster = io.optString("poster").ifBlank { null },
                        source = io.optString("source").ifBlank { null }
                    )
                )
            }
            if (items.isNotEmpty()) out.add(Row(title, items))
        }
        out.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    /** Instant disk-cached rows for the active site or Discover catalog (falls back to bundled snapshot). */
    fun loadCachedRows(siteId: String = activeModeId): List<Row>? {
        if (!::appContext.isInitialized) return null
        if (siteId == Cinemeta.SITE_ID) {
            discoverRowsCache?.let { return it }
            val file = homeCacheFile(Cinemeta.SITE_ID)
            if (file.exists()) {
                parseDiscoverJson(runCatching { file.readText() }.getOrDefault(""))?.let {
                    discoverRowsCache = it
                    return it
                }
            }
            // Cold first launch: show bundled snapshot in <20ms while fresh rows load silently.
            val bundled = runCatching {
                appContext.assets.open("discover_cache.json").bufferedReader().use { it.readText() }
            }.getOrNull()
            if (!bundled.isNullOrBlank()) {
                parseDiscoverJson(bundled)?.let { return it }
            }
            return null
        }
        val site = sites.firstOrNull { it.id == siteId } ?: cfg
        if (site.lists.isNotEmpty() && site.lists.all { rowCache.containsKey(rowKey(site.id, it.url)) }) {
            return site.lists.mapNotNull { rowCache[rowKey(site.id, it.url)] }
        }
        val file = homeCacheFile(site.id)
        if (!file.exists()) return null
        return try {
            val arr = JSONArray(file.readText())
            val out = ArrayList<Row>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val title = o.optString("title")
                val url = o.optString("url")
                val itemsArr = o.optJSONArray("items") ?: JSONArray()
                val items = ArrayList<MediaEntry>(itemsArr.length())
                for (j in 0 until itemsArr.length()) {
                    val io = itemsArr.optJSONObject(j) ?: continue
                    items.add(
                        MediaEntry(
                            title = io.optString("title"),
                            url = io.optString("url"),
                            poster = io.optString("poster").ifBlank { null }
                        )
                    )
                }
                val row = Row(title, items)
                if (url.isNotBlank() && items.isNotEmpty()) {
                    rowCache[rowKey(site.id, url)] = row
                }
                out.add(row)
            }
            out.takeIf { rows -> rows.any { it.items.isNotEmpty() } }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCachedRows(site: SiteConfig, rows: List<Row>) {
        if (!::appContext.isInitialized) return
        try {
            val arr = JSONArray()
            site.lists.forEachIndexed { idx, entry ->
                val row = rows.getOrNull(idx) ?: return@forEachIndexed
                if (row.items.isEmpty()) return@forEachIndexed
                val itemsArr = JSONArray()
                for (item in row.items) {
                    itemsArr.put(JSONObject().apply {
                        put("title", item.title)
                        put("url", item.url)
                        put("poster", item.poster.orEmpty())
                    })
                }
                arr.put(JSONObject().apply {
                    put("title", row.title)
                    put("url", entry.url)
                    put("items", itemsArr)
                })
            }
            if (arr.length() > 0) {
                homeCacheFile(site.id).writeText(arr.toString())
            }
        } catch (_: Exception) {
            // Non-fatal
        }
    }

    private fun saveDiscoverCache(rows: List<Row>) {
        if (!::appContext.isInitialized) return
        try {
            val arr = JSONArray()
            for (row in rows) {
                if (row.items.isEmpty()) continue
                val itemsArr = JSONArray()
                for (item in row.items.take(40)) {
                    itemsArr.put(JSONObject().apply {
                        put("title", item.title)
                        put("url", item.url)
                        put("poster", item.poster.orEmpty())
                        put("source", item.source.orEmpty())
                    })
                }
                arr.put(JSONObject().apply {
                    put("title", row.title)
                    put("items", itemsArr)
                })
            }
            if (arr.length() > 0) {
                homeCacheFile(Cinemeta.SITE_ID).writeText(arr.toString())
            }
        } catch (_: Exception) {
            // Non-fatal
        }
    }

    suspend fun loadRows(force: Boolean = false): List<Row> = loadRowsProgressive(force, null)

    suspend fun loadRowsProgressive(
        force: Boolean = false,
        onPartial: ((List<Row>) -> Unit)?
    ): List<Row> = coroutineScope {
        if (activeModeId == Cinemeta.SITE_ID) {
            if (!force) discoverRowsCache?.let { return@coroutineScope it }
            val progressive = java.util.Collections.synchronizedMap(java.util.TreeMap<Int, Row>())
            val fresh = Cinemeta.loadRowsProgressive { idx, row ->
                val snapshot = synchronized(progressive) {
                    progressive[idx] = row
                    progressive.values.toList()
                }
                onPartial?.invoke(snapshot)
            }
            if (fresh.any { it.items.isNotEmpty() }) {
                discoverRowsCache = fresh
                ioScope.launch { saveDiscoverCache(fresh) }
            }
            return@coroutineScope fresh
        }
        val site = cfg
        val activeScraper = scraper
        if (!force && site.lists.isNotEmpty() && site.lists.all { rowCache.containsKey(rowKey(site.id, it.url)) }) {
            return@coroutineScope site.lists.map { rowCache.getValue(rowKey(site.id, it.url)) }
        }
        val progressive = java.util.Collections.synchronizedMap(java.util.TreeMap<Int, Row>())
        val results = site.lists.mapIndexed { idx, entry ->
            async(Dispatchers.IO) {
                val rk = rowKey(site.id, entry.url)
                val cached = if (force) null else rowCache[rk]
                if (cached != null) {
                    val snapshot = synchronized(progressive) {
                        progressive[idx] = cached
                        progressive.values.toList()
                    }
                    onPartial?.invoke(snapshot)
                    return@async cached
                }
                val row = try {
                    val html = activeScraper.fetch(entry.url, entry.url)
                    Row(entry.title, activeScraper.parseList(html, entry.url))
                } catch (e: Exception) {
                    rowCache[rk] ?: Row(entry.title, emptyList(), e.message ?: "Load failed")
                }
                if (row.error == null && row.items.isNotEmpty()) {
                    rowCache[rk] = row
                    val snapshot = synchronized(progressive) {
                        progressive[idx] = row
                        progressive.values.toList()
                    }
                    onPartial?.invoke(snapshot)
                }
                row
            }
        }.awaitAll()
        if (results.any { it.items.isNotEmpty() }) {
            ioScope.launch { saveCachedRows(site, results) }
        }
        results
    }

    suspend fun loadLatestPage(
        page: Int,
        preferredBaseUrl: String? = null,
        isSeries: Boolean = false
    ): List<MediaEntry> = withContext(Dispatchers.IO) {
        if (page < 2) return@withContext emptyList()
        if (activeModeId == Cinemeta.SITE_ID) {
            return@withContext if (isSeries) Cinemeta.loadMoreSeries(page) else Cinemeta.loadMoreMovies(page)
        }
        val site = cfg
        val activeScraper = scraper
        val latestBase = preferredBaseUrl?.takeIf { it.isNotBlank() }
            ?: site.lists.firstOrNull {
                it.title.contains("latest", ignoreCase = true)
            }?.url ?: site.baseUrl
        val pageUrl = latestBase.trimEnd('/') + "/page/$page/"
        val items = runCatching {
            val html = activeScraper.fetch(pageUrl, latestBase)
            activeScraper.parseList(html, pageUrl)
        }.onFailure { e ->
            android.util.Log.d("TVStreamer", "loadLatestPage($pageUrl) failed: ${e.message}")
        }.getOrDefault(emptyList())
        android.util.Log.d("TVStreamer", "loadLatestPage($pageUrl) -> ${items.size} items")
        items
    }

    /**
     * Unified search: clean single-poster catalog results from Cinemeta (movies + series);
     * falls back to a deduplicated fan-out across configured sites + NetMirror if the
     * catalog is unreachable.
     */
    suspend fun search(query: String): Row = withContext(Dispatchers.IO) {
        val clean = runCatching {
            kotlinx.coroutines.withTimeoutOrNull(9_000L) { Cinemeta.search(query) }.orEmpty()
        }.getOrDefault(emptyList())
        if (clean.isNotEmpty()) {
            return@withContext Row(title = "Results: $query", items = clean)
        }
        coroutineScope {
            val activeSites = sites.ifEmpty { listOf(cfg) }
            val siteDeferreds = activeSites.map { site ->
                async {
                    kotlinx.coroutines.withTimeoutOrNull(9_000L) {
                        runCatching { searchSite(site, query) }.getOrNull()
                    } ?: Row("Results (${site.name}): $query", emptyList(), "Timeout")
                }
            }
            val nmDeferred = async {
                kotlinx.coroutines.withTimeoutOrNull(9_000L) {
                    try {
                        NetMirror.search(query)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }.orEmpty()
            }
            val siteRows = siteDeferreds.awaitAll()
            val nmItems = nmDeferred.await()
            val seen = HashSet<String>()
            val merged = ArrayList<MediaEntry>()
            for (item in nmItems) {
                if (seen.add(item.url)) merged.add(item)
            }
            // Interleave results across sites; keep one card per normalized title+year.
            val maxLen = siteRows.maxOfOrNull { it.items.size } ?: 0
            for (idx in 0 until maxLen) {
                for (r in siteRows) {
                    val item = r.items.getOrNull(idx) ?: continue
                    val year = YEAR_RX.find(item.title)?.value.orEmpty()
                    val key = cleanTitleForSearch(item.title).lowercase().trim() + "|" + year
                    if (key.isBlank() || seen.add(key)) merged.add(item)
                }
            }
            val firstError = siteRows.firstOrNull { it.error != null }?.error
            Row(
                title = "Results: $query",
                items = merged,
                error = if (merged.isEmpty()) firstError ?: "No results" else null
            )
        }
    }

    private suspend fun searchSite(site: SiteConfig, query: String): Row {
        if (site.searchUrlTemplate.isBlank()) {
            return Row("Search", emptyList(), "searchUrlTemplate missing")
        }
        val url = site.searchUrlTemplate.replace(
            "{query}",
            java.net.URLEncoder.encode(query, "UTF-8")
        )
        try {
            val activeScraper = scraperForSite(site.id)
            val isTypesense = site.searchType.equals("typesense", ignoreCase = true)
            val isDlePost = site.searchType.equals("dle_post", ignoreCase = true) ||
                site.searchUrlTemplate.contains("do=search", ignoreCase = true)
            val body = if (isDlePost) {
                activeScraper.fetchPostForm(
                    url = site.baseUrl.trimEnd('/') + "/",
                    form = mapOf("do" to "search", "subaction" to "search", "story" to query),
                    referer = site.referer
                )
            } else {
                activeScraper.fetch(
                    url = url,
                    referer = site.referer,
                    origin = if (isTypesense) site.baseUrl.trimEnd('/') else null
                )
            }
            val items = if (isTypesense) {
                activeScraper.parseTypesenseSearch(body, site.baseUrl)
            } else {
                activeScraper.parseList(body, url)
            }
            return Row(
                "Results (${site.name}): $query",
                items.map { if (it.source == null) it.copy(source = site.name) else it }
            )
        } catch (e: Exception) {
            return Row("Results: $query", emptyList(), e.message ?: "Search failed")
        }
    }

    suspend fun detail(
        url: String,
        force: Boolean = false,
        siteId: String? = null
    ): DetailInfo = withContext(Dispatchers.IO) {
        if (!force) detailCache[url]?.let { return@withContext it }
        if (Cinemeta.isCmUrl(url)) {
            val info = Cinemeta.detail(url)
            detailCache[url] = info
            return@withContext info
        }
        if (NetMirror.isNmUrl(url)) {
            val info = NetMirror.detail(url)
            detailCache[url] = info
            return@withContext info
        }
        val resolvedSiteId = siteId ?: siteIdForUrl(url) ?: cfg.id
        val targetSite = siteForId(resolvedSiteId)
        val activeScraper = scraperForSite(resolvedSiteId)
        val html = activeScraper.fetch(url, url)
        val rawInfo = activeScraper.parseDetail(html, url)
        val taggedServers = rawInfo.servers.map { srv ->
            if (srv.source.isNullOrBlank() || srv.siteId.isNullOrBlank()) {
                srv.copy(source = targetSite.name, siteId = targetSite.id)
            } else srv
        }
        val info = rawInfo.copy(servers = taggedServers)
        detailCache[url] = info
        info
    }

    suspend fun resolve(
        serverUrl: String,
        force: Boolean = false,
        siteId: String? = null,
        expectedSizeGb: Double? = null,
        expectedTitle: String? = null,
        onStatus: ((String) -> Unit)? = null
    ): ResolveResult = withContext(Dispatchers.IO) {
        if (NetMirror.isNmPlayUrl(serverUrl)) {
            val result = NetMirror.player(serverUrl)
            if (result.streams.isNotEmpty()) {
                resolveCache[serverUrl] = System.currentTimeMillis() to result
            }
            return@withContext result
        }
        val cacheKey = buildString {
            append(serverUrl)
            if (expectedSizeGb != null && expectedSizeGb > 0.0) {
                append("|sz="); append(String.format(java.util.Locale.US, "%.1f", expectedSizeGb))
            }
            if (!expectedTitle.isNullOrBlank()) {
                append("|t="); append(expectedTitle.lowercase().trim())
            }
        }
        if (!force) {
            val hit = resolveCache[cacheKey]
            if (hit != null && (System.currentTimeMillis() - hit.first) < RESOLVE_TTL_MS) {
                return@withContext hit.second
            }
        }
        val activeScraper = scraperForSite(siteId)
        val result = activeScraper.resolveStreams(serverUrl, onStatus, expectedSizeGb, expectedTitle)
        if (result.streams.isNotEmpty()) {
            resolveCache[cacheKey] = System.currentTimeMillis() to result
        }
        result
    }

    private val YEAR_RX = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val PAREN_RX = Regex("""\([^()]*\)""")
    private val BRACKET_RX = Regex("""\[[^\[\]]*]""")
    private val NOISE_TITLE_RX = Regex(
        """\b(?:2160p|4k|uhd|1080p|720p|480p|360p|web[- ]?dl|web[- ]?rip|web[- ]?series|tv[- ]?series|tv[- ]?show|series|complete|original|season\s*\d+|seasons?\s*\d+\s*[-–—to]+\s*\d+|ep(?:isode)?s?\s*\d+|all\s*episodes?|added|hdrip|hdts|hdtc|hdcam|camrip|dvdscr|predvd|cleaned|repack|proper|bluray|blu[- ]?ray|brrip|hdtv|hevc|x265|x264|h264|h265|av1|hdr10\+?|hdr|dv|dovi|10bit|dual\s*audio|multi\s*audio|hindi|english|tamil|telugu|malayalam|kannada|punjabi|bengali|marathi|urdu|hq[- ]?dubbed|dubbed|studio[- ]?dub|org|ddp?\s*5\.1|aac|atmos|hq|rip|full\s*movie|full\s*hd|download|movie|netflix|prime|amazon|hbo|hotstar|apple|disney|imax|extended|unrated|uncut|remux|esubs?|msub|subs?|extramovies|movies4u|4khdhub|hdhub4u|hdhub|moviesdrive|moviesdrives|vegamovies|katmoviehd|katmovie|netmirror)\b""",
        RegexOption.IGNORE_CASE
    )
    private val STOP_WORDS = setOf("the", "of", "for", "a", "an", "in", "on", "to", "and", "at", "by")
    private val TOKEN_SPLIT_RX = Regex("""[^a-z0-9]+""")

    private fun stripBracketsNested(raw: String): String {
        var cur = raw
        repeat(4) {
            val next = BRACKET_RX.replace(PAREN_RX.replace(cur, " "), " ")
            if (next == cur) return cur
            cur = next
        }
        return cur
    }

    private fun cleanTitleForSearch(raw: String): String {
        val noBrackets = stripBracketsNested(raw)
        val cleaned = NOISE_TITLE_RX.replace(noBrackets, " ")
            .replace(YEAR_RX, " ")
            .replace(Regex("""[-–—:|•.,_+&/\\]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return cleaned.ifBlank { noBrackets.trim() }.ifBlank { raw.trim() }
    }

    private fun normalizeTokens(raw: String): Set<String> =
        cleanTitleForSearch(raw)
            .lowercase()
            .split(TOKEN_SPLIT_RX)
            .filter { (it.length >= 2 || it.any(Char::isDigit)) && it !in STOP_WORDS }
            .toSet()

    private fun matchTitleScore(targetTitle: String, targetYear: String?, candidateTitle: String): Int {
        val tTokens = normalizeTokens(targetTitle)
        val cTokens = normalizeTokens(candidateTitle)
        if (tTokens.isEmpty() || cTokens.isEmpty()) return -1

        val tYear = targetYear?.takeIf { YEAR_RX.matches(it) } ?: YEAR_RX.find(targetTitle)?.value
        val cYear = YEAR_RX.find(candidateTitle)?.value
        val candidateIsSeason = Regex("""\b(season\s*\d+|s\d{1,2}(?:e\d{1,2})?|episodes?|series)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(candidateTitle)
        if (tYear != null && cYear != null && tYear != cYear && !candidateIsSeason) return -1

        val overlap = tTokens.intersect(cTokens).size
        if (overlap == 0) return -1
        val ratioTarget = overlap.toDouble() / tTokens.size.toDouble()
        val ratioCand = overlap.toDouble() / cTokens.size.toDouble()

        // Strict guard for short titles (prevents "Dark" matching "His Dark Materials").
        if (tTokens.size == 1) {
            if (cTokens.size != 1 || overlap != 1) return -1
        } else if (tTokens.size == 2) {
            if (ratioTarget < 1.0 || ratioCand < 0.65) return -1
        } else {
            if (ratioTarget < 0.75 || ratioCand < 0.6) return -1
        }

        val exactSet = (tTokens == cTokens)
        var score = (ratioTarget * 60).toInt() + (ratioCand * 30).toInt()
        if (exactSet) score += 25
        if (tYear != null && cYear == tYear) score += 20
        return score
    }

    /**
     * Searches all other configured sites in sites.json for the same title + year
     * and returns their single 4K/1080p ServerLinks tagged with source and siteId.
     */
    private val SEASON_WORD_RX = Regex("""\bseason\s*[-_]?(\d{1,2})\b""", RegexOption.IGNORE_CASE)
    private val SEASON_S_RX = Regex("""\bS(\d{1,2})(?:[\s._-]?E\d{1,3})?\b""", RegexOption.IGNORE_CASE)
    private val SEASON_ORDINAL_RX = Regex("""\b(\d{1,2})(?:st|nd|rd|th)\s+season\b""", RegexOption.IGNORE_CASE)

    /** Extracts a season number from a post/stream title ("Season 2", "S02", "2nd Season"), null when absent. */
    fun parseSeason(raw: String): Int? {
        if (raw.isBlank()) return null
        SEASON_WORD_RX.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        SEASON_ORDINAL_RX.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        SEASON_S_RX.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return null
    }

    suspend fun searchOtherSitesForServers(
        title: String,
        year: String?,
        primarySiteId: String,
        primaryUrl: String,
        onBatch: ((List<ServerLink>) -> Unit)? = null
    ): List<ServerLink> = withContext(Dispatchers.IO) {
        val query = cleanTitleForSearch(title)
        if (query.length < 2) return@withContext emptyList()
        val otherSites = sites.filter { it.id != primarySiteId }
        if (otherSites.isEmpty()) return@withContext emptyList()

        android.util.Log.d("TVStreamer", "cross-search '$query' (year=$year) across ${otherSites.map { it.name }}")
        coroutineScope {
            otherSites.map { site ->
                async {
                    val found = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                        runCatching {
                            val row = searchSite(site, query)
                            // Best matching post per season so every available season gets listed.
                            val bySeason = LinkedHashMap<Int?, Pair<MediaEntry, Int>>()
                            for (item in row.items) {
                                if (item.url == primaryUrl) continue
                                val sc = matchTitleScore(title, year, item.title)
                                if (sc < 60) continue
                                val season = parseSeason(item.title)
                                val prev = bySeason[season]
                                if (prev == null || sc > prev.second) bySeason[season] = item to sc
                            }
                            // Prefer season-specific posts when the site has them; seasonless
                            // posts (series hubs) are kept only when nothing season-tagged matched.
                            val seasonKeys = bySeason.keys.filterNotNull().sorted()
                            val picked: List<Pair<MediaEntry, Int?>> = if (seasonKeys.isNotEmpty()) {
                                seasonKeys.take(6).mapNotNull { s -> bySeason[s]?.first?.let { it to s } }
                            } else {
                                listOfNotNull(bySeason[null]?.first?.let { it to null })
                            }
                            if (picked.isEmpty()) return@runCatching emptyList<ServerLink>()

                            android.util.Log.d(
                                "TVStreamer",
                                "cross-match [${site.name}] seasons=${picked.map { it.second ?: 0 }} :: ${picked.map { it.first.title }}"
                            )
                            picked.map { (item, season) ->
                                async {
                                    runCatching {
                                        val info = detail(item.url, siteId = site.id)
                                        // Keep 1080p single playable links only (no 4K/2160p, no archives).
                                        val fhd = filter4kAnd1080p(info.servers)
                                        fhd.take(8).map { srv ->
                                            if (srv.season == null && season != null) srv.copy(season = season) else srv
                                        }
                                    }.getOrDefault(emptyList())
                                }
                            }.awaitAll().flatten()
                        }.onFailure { e ->
                            android.util.Log.d("TVStreamer", "cross-search [${site.name}] failed: ${e.message}")
                        }.getOrDefault(emptyList())
                    }.orEmpty()
                    if (found.isNotEmpty() && onBatch != null) {
                        onBatch(found)
                    }
                    found
                }
            }.awaitAll().flatten().distinctBy { it.url }
        }
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightPrefetch = ConcurrentHashMap.newKeySet<String>()

    fun prefetch(serverUrl: String) {
        val hit = resolveCache[serverUrl]
        if (hit != null && (System.currentTimeMillis() - hit.first) < RESOLVE_TTL_MS) return
        if (!inFlightPrefetch.add(serverUrl)) return
        ioScope.launch {
            try {
                runCatching { resolve(serverUrl) }
            } finally {
                inFlightPrefetch.remove(serverUrl)
            }
        }
    }

    private val ARCHIVE_RX = Regex("""(\[zip\]|\.zip\b|\bzip\b|\bpacks?\b|\bbatch\b|\.rar\b|\.tar\b|\.7z\b|\bmerged\b)""", RegexOption.IGNORE_CASE)

    fun isArchivePack(text: String): Boolean = ARCHIVE_RX.containsMatchIn(text)

    private val UHD_4K_RX = Regex("""\b(2160p?|4k|uhd)\b""", RegexOption.IGNORE_CASE)
    private val FHD_1080P_RX = Regex("""\b1080p\b""", RegexOption.IGNORE_CASE)

    /**
     * Fetches pre-resolved mirror links for a `cm://` title from the live Render backend in parallel
     * with direct phone scraping so slow/blocked Indian ISP search pages never starve the link list.
     * Read-only and non-fatal: returns empty list if offline.
     */
    suspend fun fetchWebDetailServers(cmUrl: String): List<ServerLink> = withContext(Dispatchers.IO) {
        if (!Cinemeta.isCmUrl(cmUrl)) return@withContext emptyList()
        runCatching {
            val encoded = java.net.URLEncoder.encode(cmUrl, "UTF-8")
            val req = okhttp3.Request.Builder()
                .url("https://timostream-web.onrender.com/api/detail?url=$encoded")
                .header("User-Agent", "TimoStreamMobile/1.5")
                .build()
            val body = scraper.streamClient.newBuilder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                .build()
                .newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching emptyList<ServerLink>()
                    resp.body?.string().orEmpty()
                }
            val arr = JSONObject(body).optJSONArray("servers") ?: return@runCatching emptyList()
            val out = ArrayList<ServerLink>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url").trim()
                val n = o.optString("name").trim()
                if (u.isBlank() || n.isBlank()) continue
                val src = o.optString("source").ifBlank { null }
                val sid = o.optString("siteId").ifBlank { null }
                val season = if (o.has("season") && !o.isNull("season")) o.optInt("season") else null
                out.add(ServerLink(name = n, url = u, source = src, siteId = sid, season = season))
            }
            out
        }.getOrDefault(emptyList())
    }

    /** Keeps single playable 1080p links only (excludes pure 4K/2160p/UHD rows, ZIP/packs, and lower resolutions). */
    fun filter4kAnd1080p(servers: List<ServerLink>): List<ServerLink> {
        val singleOnly = servers.filter { !isArchivePack(it.name) && !isArchivePack(it.url) }
        val fhdOnly = singleOnly.filter { srv ->
            val has1080 = FHD_1080P_RX.containsMatchIn(srv.name)
            val meta = parseServerMeta(srv.name)
            if (has1080) {
                // Keep real 1080p links even if a secondary label/URL slug mentions 2160p;
                // only drop obvious giant 4K remux files mislabeled with 1080p.
                val sz = meta.sizeGb
                return@filter (sz == null || sz <= 11.0)
            }
            if (UHD_4K_RX.containsMatchIn(srv.name)) return@filter false
            meta.quality == "1080p"
        }
        return fhdOnly.sortedByDescending { scoreFor4kThen1080p(it) }
    }

    /** Ranks verified live servers using quality/codec metadata plus live probe health & latency. */
    fun pickBestServer(
        servers: List<ServerLink>,
        liveMap: Map<String, StreamCandidate> = emptyMap()
    ): ServerLink? =
        servers.filter { !isArchivePack(it.name) && !isArchivePack(it.url) }
            .maxByOrNull { s ->
                var score = scoreFor4kThen1080p(s)
                val live = liveMap[s.url]
                if (live != null) {
                    if (live.isVerifiedVideo && !live.isHtml) score += 200
                    if (live.seekable) score += 40
                    if (live.latencyMs > 0L) {
                        score += (60 - (live.latencyMs / 50L).toInt()).coerceIn(-40, 60)
                    }
                }
                score
            }

    /** Resolves & HTTP-Range-probes a single mirror; validates size AND real filename against title. */
    suspend fun validateServerLive(
        server: ServerLink,
        expectedTitle: String? = null
    ): StreamCandidate? = withContext(Dispatchers.IO) {
        if (playbackActive) return@withContext null
        if (isArchivePack(server.name) || isArchivePack(server.url)) return@withContext null
        val expectedGb = parseServerMeta(server.name).sizeGb
        val res = kotlinx.coroutines.withTimeoutOrNull(22_000L) {
            runCatching {
                resolve(
                    serverUrl = server.url,
                    siteId = server.siteId,
                    expectedSizeGb = expectedGb,
                    expectedTitle = expectedTitle
                )
            }.getOrNull()
        } ?: return@withContext null
        res.ranked.firstOrNull { c ->
            if (!c.isVerifiedVideo || c.isHtml) return@firstOrNull false
            if (expectedGb != null && expectedGb >= 1.0 && !c.isHls && c.contentLengthBytes > 0L) {
                val actualGb = c.contentLengthBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
                actualGb in (expectedGb * 0.70)..(expectedGb * 1.35)
            } else true
        }
    }

    fun scoreFor4kThen1080p(s: ServerLink): Int {
        val meta = parseServerMeta(s.name)
        val low = s.name.lowercase()
        var score = 0
        if (isArchivePack(s.name) || isArchivePack(s.url)) score -= 800
        when (meta.quality) {
            "4K" -> score += 260
            "1080p" -> score += 160
            "720p" -> score += 90
            "480p" -> score += 30
            else -> score += 40
        }
        val size = meta.sizeGb
        if (size != null && size > 0.0) {
            score += when {
                size in 1.0..4.5 -> 45
                size in 4.5..8.0 -> 25
                size <= 1.0 -> 15
                else -> -25
            }
        }
        if (low.contains("hubcloud")) score += 25
        if (low.contains("pixeldrain")) score += 30
        if (s.url.contains("fast-dl", ignoreCase = true) || s.url.contains("fastdl", ignoreCase = true) || s.url.contains("nexdrive", ignoreCase = true)) score += 22
        if (low.contains("hubdrive")) score -= 25
        if (low.contains("av1")) score -= 350
        else if (low.contains("dovi") || low.contains("dolby vision")) score -= 140
        if (low.contains("x264") || low.contains("h264") || low.contains("avc")) score += 28
        if (low.contains("hevc") || low.contains("x265") || low.contains("h265")) score += 22
        return score
    }
}

/** Recently opened entries persisted as a JSON array. */
object Recents {
    private const val KEY = "recents_v1"
    private const val LIMIT = 16

    fun load(context: Context): List<MediaEntry> {
        val raw = context.getSharedPreferences("tvstream", Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<MediaEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    MediaEntry(
                        title = o.optString("title"),
                        url = o.optString("url"),
                        poster = o.optString("poster").ifBlank { null },
                        source = o.optString("source").ifBlank { null }
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(context: Context, entry: MediaEntry) {
        val list = load(context).filter { it.url != entry.url }.toMutableList()
        list.add(0, entry)
        while (list.size > LIMIT) list.removeAt(list.size - 1)
        val arr = JSONArray()
        for (e in list) {
            arr.put(JSONObject().apply {
                put("title", e.title)
                put("url", e.url)
                put("poster", e.poster.orEmpty())
                put("source", e.source.orEmpty())
            })
        }
        context.getSharedPreferences("tvstream", Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }
}

/** Persists resume position per movie/detail URL. */
object ProgressStore {
    private const val PREF = "tvstream_progress"

    fun loadAll(context: Context): Map<String, WatchProgress> {
        val all = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).all
        val out = HashMap<String, WatchProgress>()
        for ((k, v) in all) {
            val raw = v as? String ?: continue
            val parts = raw.split('|')
            if (parts.size < 2) continue
            val pos = parts[0].toLongOrNull() ?: continue
            val dur = parts[1].toLongOrNull() ?: continue
            val ts = parts.getOrNull(2)?.toLongOrNull() ?: 0L
            if (pos > 0L && dur > 0L) {
                out[k] = WatchProgress(k, pos, dur, ts)
            }
        }
        return out
    }

    fun get(context: Context, key: String): WatchProgress? {
        if (key.isBlank()) return null
        val raw = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(key, null) ?: return null
        val parts = raw.split('|')
        if (parts.size < 2) return null
        val pos = parts[0].toLongOrNull() ?: return null
        val dur = parts[1].toLongOrNull() ?: return null
        val ts = parts.getOrNull(2)?.toLongOrNull() ?: 0L
        return if (pos > 0L && dur > 0L) WatchProgress(key, pos, dur, ts) else null
    }

    fun save(context: Context, key: String, positionMs: Long, durationMs: Long) {
        if (key.isBlank() || durationMs <= 0L) return
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (positionMs >= (durationMs * 0.96).toLong()) {
            prefs.edit().remove(key).apply()
            return
        }
        if (positionMs < 15_000L) return
        prefs.edit()
            .putString(key, "$positionMs|$durationMs|${System.currentTimeMillis()}")
            .apply()
    }
}
