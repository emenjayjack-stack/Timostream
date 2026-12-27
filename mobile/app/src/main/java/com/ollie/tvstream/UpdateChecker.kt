package com.ollie.tvstream

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class AppUpdateInfo(
    val versionCode: Long,
    val tagName: String,
    val title: String,
    val notes: String,
    val apkUrl: String,
    val apkSizeBytes: Long
)

object UpdateChecker {
    private const val RELEASES_URL =
        "https://api.github.com/repos/emenjayjack-stack/Timostream/releases?per_page=10"
    private const val TAG_PREFIX = "mobile-v"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val dlClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val VERSION_CODE_RX = Regex("""mobile-v(\d+)""", RegexOption.IGNORE_CASE)

    fun currentVersionCode(context: Context): Long {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    fun currentVersionName(context: Context): String = runCatching {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        info.versionName.orEmpty().ifBlank { "1.0" }
    }.getOrDefault("1.0")

    suspend fun checkLatest(context: Context): Result<AppUpdateInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val currentCode = currentVersionCode(context)
            val req = Request.Builder()
                .url(RELEASES_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "TimoStreamMobile/${currentVersionName(context)}")
                .build()
            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 404) return@runCatching null
                    throw RuntimeException("HTTP ${resp.code}")
                }
                resp.body?.string().orEmpty()
            }
            val arr = JSONArray(body)
            var best: AppUpdateInfo? = null
            for (i in 0 until arr.length()) {
                val rel = arr.optJSONObject(i) ?: continue
                if (rel.optBoolean("draft", false)) continue
                val tag = rel.optString("tag_name").trim()
                if (!tag.startsWith(TAG_PREFIX, ignoreCase = true)) continue
                val code = VERSION_CODE_RX.find(tag)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: continue
                if (code <= currentCode) continue
                val apkAsset = findApkAsset(rel.optJSONArray("assets")) ?: continue
                val candidate = AppUpdateInfo(
                    versionCode = code,
                    tagName = tag,
                    title = rel.optString("name").ifBlank { tag },
                    notes = rel.optString("body").trim().take(500),
                    apkUrl = apkAsset.first,
                    apkSizeBytes = apkAsset.second
                )
                if (best == null || candidate.versionCode > best.versionCode) {
                    best = candidate
                }
            }
            best
        }
    }

    private fun findApkAsset(assets: JSONArray?): Pair<String, Long>? {
        if (assets == null) return null
        var fallback: Pair<String, Long>? = null
        for (i in 0 until assets.length()) {
            val a: JSONObject = assets.optJSONObject(i) ?: continue
            val name = a.optString("name").lowercase()
            val url = a.optString("browser_download_url")
            val size = a.optLong("size", 0L)
            if (url.isBlank() || !name.endsWith(".apk")) continue
            if (name.contains("mobile")) return url to size
            if (fallback == null) fallback = url to size
        }
        return fallback
    }

    suspend fun downloadApk(
        context: Context,
        info: AppUpdateInfo,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "updates")
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, "TimoStream-Mobile.apk")
            val tmpFile = File(dir, "TimoStream-Mobile.apk.part")
            if (tmpFile.exists()) tmpFile.delete()

            val req = Request.Builder()
                .url(info.apkUrl)
                .header("User-Agent", "TimoStreamMobile/${currentVersionName(context)}")
                .build()
            dlClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw RuntimeException("Download HTTP ${resp.code}")
                val body = resp.body ?: throw RuntimeException("Empty download body")
                val total = if (body.contentLength() > 0L) body.contentLength() else info.apkSizeBytes
                var done = 0L
                val buf = ByteArray(16 * 1024)
                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            done += n
                            if (total > 0L) {
                                onProgress((done.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }
            if (tmpFile.length() < 100_000L) {
                tmpFile.delete()
                throw RuntimeException("Downloaded APK appears incomplete")
            }
            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            onProgress(1f)
            outFile
        }
    }

    /** Returns true if installer intent launched, false if user was routed to "Install unknown apps" permission screen. */
    fun launchInstaller(context: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }
}
