package com.ollie.tvstream

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Unified multi-platform catalog provider used by the single search box.
 * One query fans out to Netflix / JioHotstar / Prime Video catalogs and every
 * result resolves to a direct HLS stream through the public NewTV JSON backend.
 *
 * Pseudo-URLs keep the rest of the app untouched:
 *   nm://<ott>/<id>       -> catalog detail (post.php, episode list)
 *   nmplay://<ott>/<id>   -> playable stream (player.php -> video_link)
 */
object NetMirror {

    private const val REFERER = "https://net89.cc/"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) Gecko/20100101 Firefox/136.0 /OS.GatuNewTV v1.0"
    private const val API_TTL_MS = 30L * 60L * 1000L
    private const val MAX_PAGES_PER_SEASON = 12
    private const val MAX_EPISODES = 400
    private const val MAX_SEARCH_PER_SOURCE = 40

    val SOURCES: List<Pair<String, String>> = listOf(
        "nf" to "Netflix",
        "hs" to "JioHotstar",
        "pv" to "Prime Video"
    )

    // Base64 host rotation (same list the official TV app cycles through).
    private val HOSTS = listOf(
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LmFwcA==",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LmFydA==",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LmNj",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LmNsaWNr",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0Lmluaw==",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LmxpdmU=",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LnBybw==",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNob3A=",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNpdGU=",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNwYWNl",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LnN0b3Jl",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0LnZpcA==",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0Lndpa2k=",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0Lnh5eg==",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5hcnQ=",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5jYw==",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5pbmZv",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5paz==",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5saXZl",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5wcm8=",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5zdG9yZQ==",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0cy50b3A=",
        "aHR0cHM6Ly9tb2JpZGV0ZWN0cy54eXo="
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile private var apiBase: String? = null
    @Volatile private var apiBaseAt: Long = 0L

    fun isNmUrl(url: String): Boolean = url.startsWith("nm://")

    fun isNmPlayUrl(url: String): Boolean = url.startsWith("nmplay://")

    private fun splitScheme(url: String, scheme: String): Pair<String, String>? {
        if (!url.startsWith(scheme)) return null
        val rest = url.removePrefix(scheme)
        val slash = rest.indexOf('/')
        if (slash <= 0 || slash >= rest.length - 1) return null
        return rest.substring(0, slash) to rest.substring(slash + 1)
    }

    /** Search all three catalogs concurrently. Order: Netflix, JioHotstar, Prime Video. */
    suspend fun search(query: String): List<MediaEntry> = withContext(Dispatchers.IO) {
        coroutineScope {
            SOURCES.map { (ott, label) ->
                async {
                    try {
                        searchSource(ott, label, query)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
    }

    private fun searchSource(ott: String, label: String, query: String): List<MediaEntry> {
        val base = apiBase()
        val body = httpGet("$base/newtv/search.php?s=${enc(query)}", ott)
        val root = JSONObject(body)
        val arr = root.optJSONArray("searchResult") ?: return emptyList()
        val template = root.optString("imgcdn").ifBlank { root.optString("detailsimgcdn") }
        val out = ArrayList<MediaEntry>(arr.length())
        val limit = minOf(arr.length(), MAX_SEARCH_PER_SOURCE)
        for (i in 0 until limit) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val title = o.optString("t").trim()
            if (id.isBlank() || title.isBlank()) continue
            out.add(
                MediaEntry(
                    title = title,
                    url = "nm://$ott/$id",
                    poster = posterUrl(template, id),
                    source = label
                )
            )
        }
        return out
    }

    suspend fun detail(url: String): DetailInfo = withContext(Dispatchers.IO) {
        val (ott, id) = splitScheme(url, "nm://") ?: throw IOException("Invalid NetMirror title URL")
        val base = apiBase()
        val post = JSONObject(httpGet("$base/newtv/post.php?id=${enc(id)}", ott))
        val title = post.optString("title").trim()
            .ifBlank { post.optString("title_name").trim() }
            .ifBlank { id }
        val mainId = post.optString("main_id").trim().ifBlank { id }
        val poster = posterUrl(post.optString("main_poster"), mainId)
        val synopsis = post.optString("desc").trim()
        val year = post.optString("year").trim()
        val episodes = buildEpisodes(base, ott, post)
        val servers: List<ServerLink> = if (episodes.isNotEmpty()) {
            episodes
        } else {
            listOf(
                ServerLink(
                    name = buildString {
                        append("Play")
                        if (year.isNotBlank()) append(" · ").append(year)
                        append(" · ").append(title)
                    },
                    url = "nmplay://$ott/$mainId"
                )
            )
        }
        DetailInfo(
            title = title,
            poster = poster,
            synopsis = synopsis,
            year = year,
            servers = servers
        )
    }

    private fun buildEpisodes(base: String, ott: String, post: JSONObject): List<ServerLink> {
        val out = LinkedHashMap<String, ServerLink>()
        val seasons = post.optJSONArray("season")
        if (seasons != null && seasons.length() > 0) {
            val seasonCount = minOf(seasons.length(), 30)
            for (i in 0 until seasonCount) {
                if (out.size >= MAX_EPISODES) break
                val season = seasons.optJSONObject(i) ?: continue
                val seasonId = season.optString("id").trim()
                if (seasonId.isBlank()) continue
                val seasonNo = i + 1
                var page = 1
                while (page <= MAX_PAGES_PER_SEASON && out.size < MAX_EPISODES) {
                    val root = try {
                        JSONObject(httpGet("$base/newtv/episodes.php?id=${enc(seasonId)}&page=$page", ott))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        break
                    }
                    val arr = root.optJSONArray("episodes") ?: break
                    if (arr.length() == 0) break
                    collectEpisodes(arr, ott, seasonNo, out)
                    if (root.optInt("nextPageShow", 0) != 1) break
                    page++
                }
            }
        }
        // Fallback: the post payload itself carries the currently featured season's episodes.
        if (out.isEmpty()) {
            val inline = post.optJSONArray("episodes")
            if (inline != null) collectEpisodes(inline, ott, 1, out)
        }
        return out.values.toList()
    }

    private fun collectEpisodes(
        arr: JSONArray,
        ott: String,
        defaultSeason: Int,
        out: LinkedHashMap<String, ServerLink>
    ) {
        for (j in 0 until arr.length()) {
            if (out.size >= MAX_EPISODES) return
            val e = arr.optJSONObject(j) ?: continue
            val id = e.optString("id").trim()
            if (id.isBlank()) continue
            val playUrl = "nmplay://$ott/$id"
            if (out.containsKey(playUrl)) continue
            var epNo = e.optString("ep").trim()
            var season = defaultSeason
            val info = e.optJSONArray("info")
            if (info != null) {
                for (k in 0 until info.length()) {
                    val tag = info.optString(k).trim()
                    if (tag.startsWith("S") && tag.drop(1).toIntOrNull() != null) {
                        season = tag.drop(1).toInt()
                    }
                    if (tag.startsWith("E") && tag.drop(1).toIntOrNull() != null && epNo.isBlank()) {
                        epNo = tag.drop(1)
                    }
                }
            }
            val epTitle = e.optString("t").trim()
            val label = buildString {
                append("S").append(season).append(" · E").append(epNo.ifBlank { (j + 1).toString() })
                if (epTitle.isNotBlank()) append(" · ").append(epTitle)
            }
            out[playUrl] = ServerLink(label, playUrl)
        }
    }

    /** Resolves nmplay:// to a direct playable link (HLS or MP4). */
    suspend fun player(url: String): ResolveResult = withContext(Dispatchers.IO) {
        val (ott, id) = splitScheme(url, "nmplay://")
            ?: return@withContext ResolveResult(emptyList(), emptyList(), failedHosts = listOf("netmirror"))
        val base = apiBase()
        val root = JSONObject(httpGet("$base/newtv/player.php?id=${enc(id)}", ott))
        val link = root.optString("video_link").trim()
        if (link.isBlank()) {
            return@withContext ResolveResult(emptyList(), emptyList(), failedHosts = listOf("netmirror"))
        }
        val ref = root.optString("referer").trim().ifBlank { REFERER }
        val isHls = link.contains(".m3u8", ignoreCase = true)
        val candidate = StreamCandidate(
            url = link,
            host = hostOf(link),
            referer = ref,
            mimeType = if (isHls) "application/x-mpegURL" else "video/mp4",
            isHls = isHls,
            isVerifiedVideo = true,
            seekable = true,
            statusCode = 200
        )
        ResolveResult(
            streams = listOf(link),
            frames = listOf(ref),
            ranked = listOf(candidate),
            referers = listOf(ref)
        )
    }

    private fun apiBase(): String {
        val cached = apiBase
        if (!cached.isNullOrBlank() && System.currentTimeMillis() - apiBaseAt < API_TTL_MS) return cached
        synchronized(this) {
            val again = apiBase
            if (!again.isNullOrBlank() && System.currentTimeMillis() - apiBaseAt < API_TTL_MS) return again
            var lastError: Exception? = null
            for (encoded in HOSTS) {
                val base = decode(encoded).trimEnd('/')
                try {
                    val body = httpGet("$base/checknewtv.php", null)
                    val token = JSONObject(body).optString("token_hash").trim()
                    if (token.isBlank()) continue
                    val resolved = decode(token).trimEnd('/')
                    if (!resolved.startsWith("http")) continue
                    apiBase = resolved
                    apiBaseAt = System.currentTimeMillis()
                    return resolved
                } catch (e: Exception) {
                    lastError = e
                }
            }
            throw lastError ?: IOException("NetMirror API host resolution failed")
        }
    }

    private fun httpGet(url: String, ott: String?): String {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Cache-Control", "no-cache, no-store, must-revalidate")
            .header("Pragma", "no-cache")
            .header("Expires", "0")
            .header("X-Requested-With", "NetmirrorNewTV v1.0")
            .header("Referer", REFERER)
            .header("Origin", REFERER.trimEnd('/'))
        if (!ott.isNullOrBlank()) builder.header("Ott", ott)
        client.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for $url")
            return resp.body?.string().orEmpty()
        }
    }

    private fun posterUrl(template: String?, id: String): String? {
        val t = template?.trim().orEmpty()
        if (t.isBlank() || id.isBlank()) return null
        return if (t.contains("------------------")) {
            t.replace("------------------", id)
        } else {
            "${t.trimEnd('/')}/$id.jpg"
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun decode(value: String): String =
        String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
}
