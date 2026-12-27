package com.ollie.tvstream

import androidx.compose.runtime.Immutable
import java.net.URI
import java.util.Locale

@Immutable
data class MediaEntry(
    val title: String,
    val url: String,
    val poster: String?,
    val source: String? = null
)

@Immutable
data class ServerLink(
    val name: String,
    val url: String,
    val source: String? = null,
    val siteId: String? = null,
    /** Season number when the source post title carries one (e.g. "Season 2", "S02"). */
    val season: Int? = null
)

@Immutable
data class ServerMeta(
    val quality: String? = null,
    val sizeGb: Double? = null,
    val sizeLabel: String? = null,
    val tags: List<String> = emptyList()
) {
    val isLarge: Boolean get() = (sizeGb ?: 0.0) >= 8.0
    val isMediumOrSmall: Boolean get() = sizeGb != null && sizeGb < 8.0
}

data class DetailInfo(
    val title: String,
    val poster: String?,
    val synopsis: String,
    val servers: List<ServerLink>,
    val year: String? = null
)

data class StreamCandidate(
    val url: String,
    val host: String,
    val referer: String = "",
    val mimeType: String? = null,
    val latencyMs: Long = -1L,
    val contentLengthBytes: Long = -1L,
    val isHls: Boolean = false,
    val isHtml: Boolean = false,
    val isVerifiedVideo: Boolean = false,
    val seekable: Boolean = false,
    val statusCode: Int = 0,
    val score: Int = 0,
    val fileName: String? = null
)

data class ResolveResult(
    val streams: List<String>,
    val frames: List<String>,
    val ranked: List<StreamCandidate> = emptyList(),
    val referers: List<String> = emptyList(),
    val failedHosts: List<String> = emptyList()
)

@Immutable
data class Row(val title: String, val items: List<MediaEntry>, val error: String? = null)

@Immutable
data class WatchProgress(
    val url: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long = System.currentTimeMillis()
) {
    val fraction: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
}

private val QUALITY_RX = Regex("""\b(2160p|4K|UHD|1080p|720p|480p|360p)\b""", RegexOption.IGNORE_CASE)
private val SIZE_RX = Regex("""(\d+(?:\.\d+)?)\s*(GB|MB)""", RegexOption.IGNORE_CASE)
private val TAG_RX = Regex("""\b(HEVC|x265|x264|HDR10\+?|HDR|10bit|Dolby|Atmos|WEB-DL|BluRay|HQ|Rip|Dual\s*Audio|Hindi|English|Tamil|Telugu)\b""", RegexOption.IGNORE_CASE)

fun parseServerMeta(raw: String): ServerMeta {
    val q = QUALITY_RX.find(raw)?.groupValues?.get(1)?.let {
        if (it.equals("4k", ignoreCase = true) || it.equals("uhd", ignoreCase = true) || it == "2160p") "4K"
        else it.lowercase(Locale.US)
    }
    val sizeMatch = SIZE_RX.find(raw)
    val sizeGb: Double?
    val sizeLabel: String?
    if (sizeMatch != null) {
        val value = sizeMatch.groupValues[1].toDoubleOrNull()
        val unit = sizeMatch.groupValues[2].uppercase(Locale.US)
        if (value != null) {
            sizeGb = if (unit == "MB") value / 1024.0 else value
            sizeLabel = if (unit == "GB") {
                if (value % 1.0 == 0.0) "${value.toInt()} GB" else String.format(Locale.US, "%.1f GB", value)
            } else {
                "${value.toInt()} MB"
            }
        } else {
            sizeGb = null
            sizeLabel = null
        }
    } else {
        sizeGb = null
        sizeLabel = null
    }
    val tags = TAG_RX.findAll(raw)
        .map { it.value.replace(Regex("""\s+"""), " ") }
        .distinctBy { it.lowercase(Locale.US) }
        .take(3)
        .toList()
    return ServerMeta(quality = q, sizeGb = sizeGb, sizeLabel = sizeLabel, tags = tags)
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return ""
    val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) {
        String.format(Locale.US, "%.2f GB", gb)
    } else {
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        String.format(Locale.US, "%.0f MB", mb)
    }
}

/** Encodes unescaped characters (spaces, brackets) in filenames without double-encoding %XX. */
fun sanitizeMediaUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    return trimmed
        .replace(" ", "%20")
        .replace("[", "%5B")
        .replace("]", "%5D")
        .replace("{", "%7B")
        .replace("}", "%7D")
}

fun hostOf(url: String): String {
    val safe = sanitizeMediaUrl(url)
    return try {
        URI(safe).host?.lowercase(Locale.US)?.removePrefix("www.").orEmpty()
    } catch (_: Exception) {
        try {
            java.net.URL(safe).host.lowercase(Locale.US).removePrefix("www.")
        } catch (_: Exception) {
            Regex("""^https?://([^/:?#]+)""", RegexOption.IGNORE_CASE)
                .find(safe)?.groupValues?.get(1)?.lowercase(Locale.US)?.removePrefix("www.").orEmpty()
        }
    }
}
