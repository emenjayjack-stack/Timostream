package com.ollie.tvstream

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Headless WebView bridge for hosts behind a Cloudflare managed challenge.
 * Loads the target (or the site's origin when the target keeps challenging)
 * with the same desktop UA the OkHttp clients use, waits for the challenge to
 * clear, then returns the rendered HTML plus the CookieManager cookie string.
 */
object CfBridge {
    private const val TAG = "TVStreamer"
    private const val SOLVE_TIMEOUT_MS = 45_000L
    private const val ORIGIN_TIMEOUT_MS = 30_000L
    private const val SETTLE_TIMEOUT_MS = 3_000L
    private const val POLL_MS = 350L

    @Volatile private var appContext: Context? = null
    @Volatile private var activityRef: java.lang.ref.WeakReference<Activity>? = null
    private val main = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var lastUa: String = ""
    private val lock = Any()

    data class Result(val html: String, val cookies: String, val ok: Boolean)

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * The solver WebView must be attached to the activity's window: a detached
     * WebView throttles timers/rAF and Cloudflare Turnstile never completes.
     * It is placed behind the Compose content (index 0) so it stays invisible.
     */
    fun attach(activity: Activity) {
        activityRef = java.lang.ref.WeakReference(activity)
    }

    fun isChallengeTitle(title: String): Boolean {
        val low = title.lowercase()
        return low.contains("just a moment") ||
            low.contains("attention required") ||
            low.contains("checking your browser") ||
            low.contains("please stand by")
    }

    /** Blocking; call from an IO thread. Returns null when no WebView context is available. */
    fun fetch(url: String, ua: String): Result? {
        val ctx = appContext ?: return null
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        synchronized(lock) {
            val startedAt = System.currentTimeMillis()
            ensureOnMain(ctx, ua)
            // Phase 1: direct navigation. Works for most pages once clearance exists.
            var res = loadAndWait(url, System.currentTimeMillis() + SOLVE_TIMEOUT_MS)
            if (res == null || !res.ok) {
                // Phase 2: the target keeps serving the challenge even though the origin
                // solved fine. Load the origin, solve, then fetch the target in-page with
                // the browser's own session cookies.
                val origin = originOf(url)
                if (origin != url) {
                    val originRes = loadAndWait(origin, System.currentTimeMillis() + ORIGIN_TIMEOUT_MS)
                    if (originRes != null && originRes.ok) {
                        res = fetchInPage(url, System.currentTimeMillis() + SOLVE_TIMEOUT_MS)
                    }
                }
            }
            Log.d(TAG, "CfBridge ${hostOf(url)} ok=${res?.ok} html=${res?.html?.length ?: 0} cookies=${res?.cookies?.length ?: 0} in ${System.currentTimeMillis() - startedAt}ms")
            if (res == null || !res.ok) {
                runCatching {
                    java.io.File(ctx.cacheDir, "cf_debug.html").writeText(res?.html.orEmpty())
                    java.io.File(ctx.cacheDir, "cf_debug_cookies.txt").writeText(res?.cookies.orEmpty())
                    Log.d(TAG, "CfBridge debug html saved (${res?.html?.length ?: 0} chars)")
                }
            }
            return res
        }
    }

    private fun ensureOnMain(ctx: Context, ua: String) {
        val latch = CountDownLatch(1)
        main.post {
            try {
                ensureWebView(ctx, ua)
            } catch (e: Exception) {
                Log.d(TAG, "CfBridge init failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
    }

    /** Navigates the WebView to url and waits until the title is no longer a challenge. */
    private fun loadAndWait(url: String, deadlineIn: Long): Result? {
        val latch = CountDownLatch(1)
        val out = AtomicReference<Result?>(null)
        val deadline = AtomicReference(deadlineIn)
        main.post {
            try {
                val web = webView ?: run { latch.countDown(); return@post }
                var reloadedOnce = false
                val poll = object : Runnable {
                    override fun run() {
                        if (System.currentTimeMillis() >= deadline.get()) {
                            grabHtml(web, url, out, latch, ok = false)
                            return
                        }
                        web.evaluateJavascript(
                            "(function(){var h=document.documentElement?document.documentElement.outerHTML:'';" +
                                "var b=document.body?document.body.innerText:'';" +
                                "var verified=b.indexOf('Verification successful')>=0;" +
                                "return JSON.stringify([document.readyState,document.title,h.length,verified]);})()"
                        ) { raw ->
                            var title = ""
                            var len = 0
                            var verified = false
                            try {
                                val arr = JSONArray(JSONTokener(raw ?: "[]").nextValue() as String)
                                title = arr.optString(1)
                                len = arr.optInt(2)
                                verified = arr.optBoolean(3)
                            } catch (_: Exception) {
                            }
                            // Do not wait on readyState: ad/tracker resources can keep the
                            // load event pending forever while the DOM is already complete.
                            if (len > 500 && title.isNotBlank() && !isChallengeTitle(title)) {
                                grabHtml(web, url, out, latch, ok = true)
                            } else if (verified && !reloadedOnce) {
                                // Challenge cleared; the interstitial can sit on "Waiting for
                                // <host> to respond" forever inside a headless WebView. The
                                // clearance cookie is already set, so re-issue the navigation.
                                reloadedOnce = true
                                deadline.set(System.currentTimeMillis() + 8_000L)
                                web.stopLoading()
                                web.loadUrl(url)
                                main.postDelayed(this, 800)
                            } else {
                                main.postDelayed(this, POLL_MS)
                            }
                        }
                    }
                }
                // Blank out the previous document first so a fast poll can never
                // grab stale HTML from the last page before the new load starts.
                web.stopLoading()
                web.loadUrl("about:blank")
                main.postDelayed({
                    web.loadUrl(url)
                    main.postDelayed(poll, 500)
                }, 150)
            } catch (e: Exception) {
                Log.d(TAG, "CfBridge load failed: ${e.message}")
                latch.countDown()
            }
        }
        val waitUntil = maxOf(deadlineIn, System.currentTimeMillis()) + 8_000L
        latch.await(maxOf(0L, waitUntil - System.currentTimeMillis()) + SETTLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val res = out.get()
        if (res != null) Log.d(TAG, "CfBridge load $url ok=${res.ok} html=${res.html.length}")
        return res
    }

    /**
     * Runs fetch(target) inside the currently solved page so the request carries the
     * WebView's Cloudflare cookies and browser fingerprint, then polls for the body.
     */
    private fun fetchInPage(targetUrl: String, deadline: Long): Result? {
        val jsUrl = org.json.JSONObject.quote(targetUrl)
        val latch = CountDownLatch(1)
        val out = AtomicReference<Result?>(null)
        main.post {
            try {
                val web = webView ?: run { latch.countDown(); return@post }
                web.evaluateJavascript(
                    "(function(){window.__cfRes=null;window.__cfErr=null;" +
                        "fetch($jsUrl,{credentials:'include',headers:{'Accept':'text/html,application/xhtml+xml'}})" +
                        ".then(function(r){return r.text()}).then(function(t){window.__cfRes=t})" +
                        ".catch(function(e){window.__cfErr=String(e)});return 1;})()"
                ) { _ ->
                    val poll = object : Runnable {
                        override fun run() {
                            if (System.currentTimeMillis() >= deadline) {
                                latch.countDown()
                                return
                            }
                            web.evaluateJavascript(
                                "(function(){return JSON.stringify([window.__cfRes?window.__cfRes.length:0,window.__cfErr||'']);})()"
                            ) { raw ->
                                var len = 0
                                var err = ""
                                try {
                                    val arr = JSONArray(JSONTokener(raw ?: "[]").nextValue() as String)
                                    len = arr.optInt(0)
                                    err = arr.optString(1)
                                } catch (_: Exception) {
                                }
                                if (err.isNotEmpty()) {
                                    Log.d(TAG, "CfBridge in-page fetch error: $err")
                                    latch.countDown()
                                } else if (len > 0) {
                                    web.evaluateJavascript("window.__cfRes") { htmlRaw ->
                                        val html = runCatching {
                                            (JSONTokener(htmlRaw ?: "''").nextValue() as? String).orEmpty()
                                        }.getOrDefault("")
                                        val cookies = runCatching { CookieManager.getInstance().getCookie(targetUrl).orEmpty() }.getOrDefault("")
                                        out.set(Result(html, cookies, html.isNotBlank()))
                                        latch.countDown()
                                    }
                                } else {
                                    main.postDelayed(this, 250)
                                }
                            }
                        }
                    }
                    main.postDelayed(poll, 400)
                }
            } catch (e: Exception) {
                Log.d(TAG, "CfBridge in-page fetch failed: ${e.message}")
                latch.countDown()
            }
        }
        latch.await(maxOf(0L, deadline - System.currentTimeMillis()) + SETTLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return out.get()
    }

    private fun grabHtml(
        web: WebView,
        url: String,
        out: AtomicReference<Result?>,
        latch: CountDownLatch,
        ok: Boolean
    ) {
        web.evaluateJavascript("document.documentElement?document.documentElement.outerHTML:''") { htmlRaw ->
            val html = runCatching {
                (JSONTokener(htmlRaw ?: "''").nextValue() as? String).orEmpty()
            }.getOrDefault("")
            val cookies = runCatching { CookieManager.getInstance().getCookie(url).orEmpty() }.getOrDefault("")
            out.set(Result(html, cookies, ok))
            latch.countDown()
        }
    }

    private fun originOf(url: String): String {
        return runCatching {
            val u = java.net.URI(url)
            val scheme = u.scheme ?: "https"
            val host = u.host ?: return@runCatching url
            "$scheme://$host/"
        }.getOrDefault(url)
    }

    private fun ensureWebView(ctx: Context, ua: String): WebView {
        val activity = activityRef?.get()
        var web = webView
        if (web == null || lastUa != ua) {
            runCatching {
                (web?.parent as? ViewGroup)?.removeView(web)
                web?.destroy()
            }
            web = WebView(activity ?: ctx)
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString = ua
            }
            web.setBackgroundColor(0)
            web.webViewClient = WebViewClient()
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(web, true)
            webView = web
            lastUa = ua
        }
        // Attach the live WebView behind the activity content if it has a window.
        if (web != null && activity != null) {
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            if (root != null && web.parent == null) {
                runCatching {
                    root.addView(
                        web,
                        0,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
            }
        }
        val dm = ctx.resources.displayMetrics
        val w = if (dm.widthPixels > 0) dm.widthPixels else 1080
        val h = if (dm.heightPixels > 0) dm.heightPixels else 1920
        web?.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        web?.layout(0, 0, w, h)
        return web!!
    }
}
