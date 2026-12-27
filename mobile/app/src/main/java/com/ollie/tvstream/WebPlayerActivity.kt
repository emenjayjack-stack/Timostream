package com.ollie.tvstream

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.webkit.DownloadListener
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Last-resort fallback: loads the mirror page inside a WebView with basic ad/popup
 * blocking and hands the first real video URL (.m3u8/.mp4/.mkv/.webm or configured
 * streamRegex host) straight to PlayerActivity.
 */
class WebPlayerActivity : AppCompatActivity() {

    private var handoff = false
    private lateinit var cfg: SiteConfig
    private lateinit var web: WebView
    private var movieTitle: String = ""
    private var progressKey: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Repo.init(this)
        cfg = Repo.cfg
        setContentView(R.layout.activity_web)

        val url = intent.getStringExtra("url").orEmpty()
        if (url.isBlank()) {
            finish()
            return
        }
        val referer = intent.getStringExtra("referer").orEmpty()
        val userAgent = intent.getStringExtra("userAgent")?.takeIf { it.isNotBlank() } ?: cfg.userAgent
        movieTitle = intent.getStringExtra("title").orEmpty()
        progressKey = intent.getStringExtra("progressKey").orEmpty()

        web = findViewById(R.id.web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = userAgent
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        web.setBackgroundColor(Color.BLACK)

        // Catch direct browser-style download triggers (common on V-Cloud / HubCloud / Filepress).
        web.setDownloadListener(DownloadListener { dlUrl, _, contentDisposition, mimeType, _ ->
            Log.d(TAG, "WebView download: host=${hostOf(dlUrl)} mime=$mimeType cd=$contentDisposition")
            val isVideo = mimeType?.startsWith("video/") == true ||
                mimeType?.contains("octet-stream") == true ||
                looksLikeVideoUrl(dlUrl)
            if (!handoff && isVideo && dlUrl.startsWith("http")) {
                handoff = true
                runOnUiThread { startPlayer(dlUrl, web.url ?: url, mimeType) }
            }
        })

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val target = request?.url?.toString() ?: return false
                if (isAdUrl(target)) {
                    Log.d(TAG, "WebView blocked ad navigation: ${hostOf(target)}")
                    return true
                }
                if (!handoff && isDirectVideoExtension(target)) {
                    handoff = true
                    runOnUiThread { startPlayer(target, view?.url ?: url, null) }
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val mediaUrl = request?.url?.toString() ?: return null
                if (isAdUrl(mediaUrl)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                if (!handoff && isDirectVideoExtension(mediaUrl)) {
                    handoff = true
                    val ref = request.requestHeaders?.get("Referer") ?: url
                    Log.d(TAG, "WebView intercepted video: host=${hostOf(mediaUrl)}")
                    runOnUiThread { startPlayer(mediaUrl, ref, null) }
                }
                return null
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::web.isInitialized && web.canGoBack()) {
                    web.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        if (referer.isNotBlank()) {
            web.loadUrl(url, mapOf("Referer" to referer))
        } else {
            web.loadUrl(url)
        }
    }

    private fun isDirectVideoExtension(url: String): Boolean {
        val clean = url.lowercase(Locale.US).substringBefore('?')
        return clean.endsWith(".m3u8") ||
            clean.endsWith(".mp4") ||
            clean.endsWith(".mkv") ||
            clean.endsWith(".webm") ||
            clean.endsWith(".m4v") ||
            clean.endsWith(".mpd")
    }

    private fun looksLikeVideoUrl(url: String): Boolean {
        if (isDirectVideoExtension(url)) return true
        val low = url.lowercase(Locale.US)
        return low.contains("r2.dev") ||
            low.contains("r2.cloudflarestorage.com") ||
            low.contains("fastserver.instadl.rest") ||
            low.contains("fastcdn-dl.pages.dev") ||
            low.contains("speed-dl.mxgserver.workers.dev")
    }

    private fun isAdUrl(url: String): Boolean {
        val host = hostOf(url)
        return AD_HOSTS.any { host.contains(it) }
    }

    private fun startPlayer(mediaUrl: String, ref: String, mime: String?) {
        startActivity(
            Intent(this, PlayerActivity::class.java).apply {
                putStringArrayListExtra("streams", arrayListOf(mediaUrl))
                putStringArrayListExtra("streamReferers", arrayListOf(ref))
                if (!mime.isNullOrBlank() && !mime.contains("octet-stream")) {
                    putStringArrayListExtra("streamMimes", arrayListOf(mime))
                }
                putExtra("fallbackFrame", intent.getStringExtra("url"))
                putExtra("referer", ref)
                putExtra("userAgent", intent.getStringExtra("userAgent"))
                putExtra("title", movieTitle)
                putExtra("progressKey", progressKey)
            }
        )
        finish()
    }

    companion object {
        private const val TAG = "TVStreamer"
        private val AD_HOSTS = listOf(
            "doubleclick.", "googlesyndication.", "googleadservices.", "adservice.",
            "adsterra", "popads", "popcash", "propellerads", "monetag", "exoclick",
            "clickadu", "juicyads", "trafficjunky", "hilltopads", "highperformanceformat",
            "profitablegate", "topcreativeformat", "alwingulla", "onclkds", "pushwoosh"
        )
    }
}
