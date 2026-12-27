package com.ollie.tvstream

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Clean StreamPlay-style discovery catalog backed by Cinemeta (no API key required).
 * Uses `cm://<type>/<imdbId>` URLs so DetailScreen fetches exact metadata + year and
 * fans out to all configured streaming servers for live 4K / 1080p playback.
 */
object Cinemeta {
    const val SITE_ID = "cinemeta"
    const val DISPLAY_NAME = "Discover"
    private const val TAG = "TVStreamer"
    private const val BASE = "https://v3-cinemeta.strem.io"

    @Volatile
    private var cachedClient: OkHttpClient? = null

    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply {
            maxRequests = 24
            maxRequestsPerHost = 12
        })
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .callTimeout(9, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val client: OkHttpClient
        get() = cachedClient ?: baseClient

    fun initCache(cacheDir: File) {
        if (cachedClient != null) return
        cachedClient = baseClient.newBuilder()
            .cache(Cache(File(cacheDir, "cinemeta_http_cache"), 10L * 1024L * 1024L))
            .build()
    }

    private val CATALOG_SPECS = listOf(
        "Trending Movies" to "$BASE/catalog/movie/top.json",
        "Popular Series" to "$BASE/catalog/series/top.json",
        "Action" to "$BASE/catalog/movie/top/genre=Action.json",
        "Sci-Fi" to "$BASE/catalog/movie/top/genre=Sci-Fi.json",
        "Thriller" to "$BASE/catalog/movie/top/genre=Thriller.json",
        "Comedy" to "$BASE/catalog/movie/top/genre=Comedy.json",
        "Horror" to "$BASE/catalog/movie/top/genre=Horror.json",
        "Crime" to "$BASE/catalog/movie/top/genre=Crime.json"
    )

    // Filter out regional/Indic scripts & obvious regional tags so the Discover wall stays clean.
    private val NON_LATIN_INDIC_RX = Regex("""[\u0900-\u0D7F]""")
    private val REGIONAL_TAG_RX = Regex(
        """\b(bollywood|tollywood|kollywood|mollywood|hindi|tamil|telugu|malayalam|kannada|punjabi|bhojpuri|marathi|gujarati|bengali|desi|south\s*indian)\b""",
        RegexOption.IGNORE_CASE
    )
    private val YEAR_RX = Regex("""\b(19\d{2}|20\d{2})\b""")

    fun isCmUrl(url: String): Boolean = url.startsWith("cm://")

    private fun fetchJson(url: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            return JSONObject(body)
        }
    }

    private fun isCleanTitle(name: String, desc: String): Boolean {
        if (name.isBlank()) return false
        if (NON_LATIN_INDIC_RX.containsMatchIn(name)) return false
        if (REGIONAL_TAG_RX.containsMatchIn(name)) return false
        if (desc.isNotBlank() && REGIONAL_TAG_RX.containsMatchIn(desc)) return false
        return true
    }

    private fun parseMetas(root: JSONObject, defaultType: String = "movie", maxItems: Int = 60): List<MediaEntry> {
        val metas = root.optJSONArray("metas") ?: return emptyList()
        val out = ArrayList<MediaEntry>(minOf(metas.length(), maxItems))
        val seen = HashSet<String>()
        for (i in 0 until metas.length()) {
            if (out.size >= maxItems) break
            val o = metas.optJSONObject(i) ?: continue
            val id = o.optString("imdb_id").ifBlank { o.optString("id") }
            if (!id.startsWith("tt")) continue
            val type = o.optString("type").ifBlank { defaultType }
            val name = o.optString("name").trim()
            val desc = o.optString("description")
            if (!isCleanTitle(name, desc)) continue
            val url = "cm://$type/$id"
            if (!seen.add(url)) continue

            val poster = o.optString("poster").ifBlank {
                o.optString("background").ifBlank { null }
            }
            val rating = o.optString("imdbRating").takeIf { it.isNotBlank() && it != "0" && it != "null" }
            val year = YEAR_RX.find(o.optString("releaseInfo"))?.value
            val badge = when {
                rating != null && year != null -> "★ $rating · $year"
                rating != null -> "★ $rating"
                year != null -> year
                else -> DISPLAY_NAME
            }
            out.add(MediaEntry(title = name, url = url, poster = poster, source = badge))
        }
        return out
    }

    suspend fun loadRows(): List<Row> = loadRowsProgressive(null)

    suspend fun loadRowsProgressive(onRow: ((Int, Row) -> Unit)?): List<Row> = coroutineScope {
        val slots = arrayOfNulls<Row>(CATALOG_SPECS.size)
        val jobs = CATALOG_SPECS.mapIndexed { idx, (title, url) ->
            async(Dispatchers.IO) {
                val type = if (url.contains("/series/")) "series" else "movie"
                val row = try {
                    val root = fetchJson(url)
                    val items = parseMetas(root, type)
                    Log.d(TAG, "cinemeta [$title] -> ${items.size} items")
                    Row(title, items)
                } catch (e: Exception) {
                    Log.d(TAG, "cinemeta [$title] err: ${e.message}")
                    Row(title, emptyList(), e.message ?: "Load failed")
                }
                synchronized(slots) { slots[idx] = row }
                if (row.items.isNotEmpty() && onRow != null) {
                    onRow(idx, row)
                }
                row
            }
        }
        jobs.awaitAll()
    }

    suspend fun loadMoreMovies(page: Int): List<MediaEntry> = withContext(Dispatchers.IO) {
        if (page < 2) return@withContext emptyList()
        val skip = (page - 1) * 36
        val url = "$BASE/catalog/movie/top/skip=$skip.json"
        runCatching {
            val items = parseMetas(fetchJson(url), "movie", maxItems = 48)
            Log.d(TAG, "cinemeta loadMore($url) -> ${items.size} items")
            items
        }.onFailure { e ->
            Log.d(TAG, "cinemeta loadMore($url) err: ${e.message}")
        }.getOrDefault(emptyList())
    }

    suspend fun loadMoreSeries(page: Int): List<MediaEntry> = withContext(Dispatchers.IO) {
        if (page < 2) return@withContext emptyList()
        val skip = (page - 1) * 36
        val url = "$BASE/catalog/series/top/skip=$skip.json"
        runCatching {
            val items = parseMetas(fetchJson(url), "series", maxItems = 48)
            Log.d(TAG, "cinemeta loadMoreSeries($url) -> ${items.size} items")
            items
        }.onFailure { e ->
            Log.d(TAG, "cinemeta loadMoreSeries($url) err: ${e.message}")
        }.getOrDefault(emptyList())
    }

    suspend fun search(query: String): List<MediaEntry> = withContext(Dispatchers.IO) {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return@withContext emptyList()
        val types = listOf("movie", "series")
        val results = types.map { type ->
            async(Dispatchers.IO) {
                val url = "$BASE/catalog/$type/top/search=$q.json"
                runCatching { parseMetas(fetchJson(url), type).take(12) }.getOrDefault(emptyList())
            }
        }.awaitAll()
        // Interleave movies and series, then keep one poster per title+year.
        val out = ArrayList<MediaEntry>()
        val seen = HashSet<String>()
        val maxLen = results.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (list in results) {
                val item = list.getOrNull(i) ?: continue
                val year = YEAR_RX.find(item.source.orEmpty())?.value.orEmpty()
                val key = item.title.lowercase().trim() + "|" + year
                if (seen.add(key)) out.add(item)
            }
        }
        out
    }

    suspend fun detail(cmUrl: String): DetailInfo = withContext(Dispatchers.IO) {
        val parts = cmUrl.removePrefix("cm://").split('/')
        val type = parts.getOrNull(0).orEmpty().ifBlank { "movie" }
        val imdbId = parts.getOrNull(1).orEmpty()
        val root = fetchJson("$BASE/meta/$type/$imdbId.json")
        val m = root.optJSONObject("meta") ?: return@withContext DetailInfo(
            title = imdbId,
            poster = null,
            synopsis = "",
            servers = emptyList(),
            year = null
        )
        val title = m.optString("name").ifBlank { imdbId }
        val year = YEAR_RX.find(m.optString("releaseInfo"))?.value
        val poster = m.optString("poster").ifBlank {
            m.optString("background").ifBlank { null }
        }
        val desc = m.optString("description")
        val rating = m.optString("imdbRating").takeIf { it.isNotBlank() && it != "0" && it != "null" }
        val runtime = m.optString("runtime").takeIf { it.isNotBlank() && it != "null" }
        val genres = buildList {
            val gArr = m.optJSONArray("genres")
            if (gArr != null) {
                for (i in 0 until minOf(gArr.length(), 4)) {
                    val g = gArr.optString(i)
                    if (g.isNotBlank()) add(g)
                }
            }
        }
        val metaLine = buildList {
            rating?.let { add("IMDb ★ $it") }
            runtime?.let { add(it) }
            if (genres.isNotEmpty()) add(genres.joinToString(", "))
        }.joinToString("  ·  ")
        val synopsis = when {
            metaLine.isNotBlank() && desc.isNotBlank() -> "$metaLine\n$desc"
            desc.isNotBlank() -> desc
            else -> metaLine
        }
        // Servers are intentionally empty here; DetailScreen fans out to all configured servers automatically.
        DetailInfo(
            title = title,
            poster = poster,
            synopsis = synopsis,
            servers = emptyList(),
            year = year
        )
    }
}
