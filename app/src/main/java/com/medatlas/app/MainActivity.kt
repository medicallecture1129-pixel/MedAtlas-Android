package com.medatlas.app

import android.app.Activity
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.webkit.*
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.widget.Button
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var splash: LinearLayout
    private lateinit var offline: LinearLayout
    private lateinit var progress: ProgressBar
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val home = "https://medicalmcqmaster.vercel.app"
    private lateinit var rootLayout: FrameLayout
    private var banner: LinearLayout? = null
    private var lastUpdateCheck = 0L
    // Inline native player: thumbnail-এর জায়গাতেই চলে
    private var inlinePlayer: NativePlayerView? = null
    private var playerFullscreen = false
    private var playerOffscreen = false
    private var wasPlayingOffscreen = false
    private var lastRect = intArrayOf(0, 0, 0, 0) // left, top, width, height (px)
    private var mainFrameFailed = false
    private var offlineDownloadsOpened = false
    private lateinit var splashProgress: ProgressBar
    // Seamless opening: splash সরে শুধু website appReady() জানালে
    // (page + login যাচাই শেষ) — মাঝখানে দ্বিতীয় loading নয়।
    private var splashDone = false
    private val splashHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val splashFallback = Runnable { hideSplash() }
    // Smooth slider: WebView progress লাফিয়ে লাফিয়ে আসে, তাই displayed
    // মান প্রতি frame-এ target-এর দিকে ease করে — একটানা মসৃণ বাড়ে,
    // কখনো পেছনে যায় না, load আটকে থাকলেও ধীরে এগোয় (creep)।
    private var splashShown = 0f
    private var splashTarget = 0f
    private var splashFinishing = false
    private var splashOnComplete: (() -> Unit)? = null
    private var offlineOpening = false
    private val splashTicker = object : Runnable {
        override fun run() {
            if (splashDone && !splashFinishing) return
            if (!splashFinishing && splashTarget < 88f)
                splashTarget += (88f - splashTarget) * 0.0015f + 0.01f
            val diff = splashTarget - splashShown
            if (diff > 0f) {
                val step = diff * if (splashFinishing) 0.14f else 0.07f
                splashShown += maxOf(step, minOf(diff, 0.04f))
            }
            if (::splashProgress.isInitialized)
                splashProgress.progress = (splashShown * 10).toInt().coerceIn(0, 1000)
            if (splashFinishing && splashShown >= 99.5f) {
                splashShown = 100f
                if (::splashProgress.isInitialized) splashProgress.progress = 1000
                splashFinishing = false
                val cb = splashOnComplete; splashOnComplete = null
                cb?.invoke()
                return
            }
            splashHandler.postDelayed(this, 16)
        }
    }
    private fun startSplashTicker() {
        splashHandler.removeCallbacks(splashTicker)
        splashHandler.post(splashTicker)
    }
    private fun setSplashTarget(v: Float) {
        if (!splashFinishing) splashTarget = maxOf(splashTarget, minOf(v, 90f))
    }
    /** Slider মসৃণভাবে 100%-এ নিয়ে তারপর action — হঠাৎ লাফ নয়। */
    private fun finishSplash(action: () -> Unit) {
        if (splashFinishing) { splashOnComplete = action; return }
        splashFinishing = true
        splashTarget = 100f
        splashOnComplete = action
        startSplashTicker()
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this); rootLayout = root
        root.setBackgroundColor(Color.parseColor("#0B1220"))

        web = WebView(this)
        web.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root.addView(web)

        // আলাদা top progress bar নেই — splash-এর slider-ই progress
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.max = 100
        progress.visibility = View.GONE

        // Splash: শুধু logo মাঝখানে, অনেক নিচে MedAtlas নাম, তার
        // নিচে progress slider — slider full (100%) মানেই load শেষ।
        // আর কিছু নয় (Abd 2026-12-20)।
        splash = LinearLayout(this)
        splash.orientation = LinearLayout.VERTICAL
        splash.gravity = Gravity.CENTER_HORIZONTAL
        splash.setBackgroundColor(Color.parseColor("#020617"))
        splash.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val logo = ImageView(this)
        logo.setImageResource(R.drawable.splash_logo)
        val logoSize = dp(140)
        logo.layoutParams = LinearLayout.LayoutParams(logoSize, logoSize).apply {
            topMargin = dp(150) }
        logo.scaleType = ImageView.ScaleType.FIT_CENTER
        splash.addView(logo)
        val spacer = View(this)
        spacer.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        splash.addView(spacer)
        val title = TextView(this)
        title.text = "MedAtlas"
        title.textSize = 30f
        title.typeface = Typeface.DEFAULT_BOLD
        title.setTextColor(Color.WHITE)
        title.gravity = Gravity.CENTER
        splash.addView(title)
        splashProgress = ProgressBar(this, null,
            android.R.attr.progressBarStyleHorizontal)
        splashProgress.max = 1000
        splashProgress.progress = 0
        splashProgress.progressTintList =
            android.content.res.ColorStateList.valueOf(Color.parseColor("#22C55E"))
        splashProgress.progressBackgroundTintList =
            android.content.res.ColorStateList.valueOf(Color.parseColor("#1E293B"))
        splashProgress.layoutParams = LinearLayout.LayoutParams(dp(220), dp(6)).apply {
            topMargin = dp(18); bottomMargin = dp(64) }
        splash.addView(splashProgress)
        root.addView(splash)
        // Offline screen: net না থাকলে website আসবে না, কিন্তু downloaded
        // class এখান থেকে সরাসরি চলবে (gear পর্যন্ত যাওয়ার দরকার নেই)
        offline = LinearLayout(this); offline.orientation = LinearLayout.VERTICAL
        offline.gravity = Gravity.CENTER
        offline.setBackgroundColor(Color.parseColor("#020617"))
        offline.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        offline.visibility = View.GONE
        offline.setPadding(dp(32), dp(32), dp(32), dp(32))
        val offLogo = ImageView(this)
        offLogo.setImageResource(R.drawable.splash_logo)
        offLogo.layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
        offLogo.scaleType = ImageView.ScaleType.FIT_CENTER
        offline.addView(offLogo)
        val offTitle = TextView(this); offTitle.text = "No internet"
        offTitle.textSize = 26f; offTitle.setTextColor(Color.WHITE)
        offTitle.typeface = Typeface.DEFAULT_BOLD; offTitle.gravity = Gravity.CENTER
        offTitle.setPadding(0, dp(20), 0, 0)
        val offSub = TextView(this)
        offSub.text = ""
        offSub.textSize = 15f; offSub.setTextColor(Color.parseColor("#94A3B8"))
        offSub.gravity = Gravity.CENTER; offSub.setPadding(0, dp(10), 0, 0)
        val offDl = Button(this); offDl.text = "Downloads"
        offDl.textSize = 17f; offDl.typeface = Typeface.DEFAULT_BOLD
        offDl.setTextColor(Color.parseColor("#06130C")); offDl.isAllCaps = false
        val offDlBg = GradientDrawable(); offDlBg.cornerRadius = dp(999).toFloat()
        offDlBg.setColor(Color.parseColor("#22C55E")); offDl.background = offDlBg
        offDl.setPadding(dp(36), dp(14), dp(36), dp(14))
        offDl.setOnClickListener { openDownloads() }
        val odlLp = LinearLayout.LayoutParams(-2, -2); odlLp.topMargin = dp(28)
        offDl.layoutParams = odlLp
        val offRetry = Button(this); offRetry.text = "Retry"
        offRetry.isAllCaps = false; offRetry.setTextColor(Color.WHITE)
        val offRetryBg = GradientDrawable(); offRetryBg.cornerRadius = dp(999).toFloat()
        offRetryBg.setColor(Color.parseColor("#0F172A"))
        offRetryBg.setStroke(dp(1), Color.parseColor("#334155"))
        offRetry.background = offRetryBg
        offRetry.setPadding(dp(28), dp(12), dp(28), dp(12))
        offRetry.setOnClickListener { retryLoad() }
        val ortLp = LinearLayout.LayoutParams(-2, -2); ortLp.topMargin = dp(14)
        offRetry.layoutParams = ortLp
        offline.setOnClickListener { openDownloads() }
        offline.addView(offTitle); offline.addView(offSub)
        offline.addView(offDl); offline.addView(offRetry)
        root.addView(offline)
        setContentView(root)

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.allowFileAccess = true
        s.allowContentAccess = true
        s.loadWithOverviewMode = false
        s.textZoom = 100
        s.useWideViewPort = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.cacheMode = WebSettings.LOAD_NO_CACHE // always fresh bundle: HTTP cache served old site (OMR/mistake/results stale) despite SW block
        // App-only access marker: website এই চিহ্ন দেখলেই খোলে, browser-এ block
        s.userAgentString = s.userAgentString + " MedAtlasApp/5.2 5ab4150d1b02a13cede5eda3"
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        // App-এ service worker বন্ধ: PWA precache পুরনো bundle ধরে রাখত,
        // ফলে website update (OMR/mistake/bookmark sync fix) app-এ আসত না।
        // Android-এর Clear cache SW/IndexedDB মোছে না, তাই এখানেই আটকানো।
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                    val path = request.url.path ?: ""
                    if (path.endsWith("/sw.js") || path.endsWith("/registerSW.js")) {
                        return WebResourceResponse("application/javascript", "utf-8",
                            java.io.ByteArrayInputStream(ByteArray(0)))
                    }
                    return null
                }
            })
        } catch (_: Exception) {}

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val path = request.url.path ?: ""
                if (path.endsWith("/sw.js") || path.endsWith("/registerSW.js")) {
                    return WebResourceResponse("application/javascript", "utf-8",
                        java.io.ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                                val url = req.url.toString()
                val host = req.url.host ?: ""
                val vid = extractVideoId(url)
                if (vid != null && (host.contains("youtube") || host.contains("youtu.be"))) {
                    openNativePlayer(vid); return true
                }
                // Keep MedAtlas + auth + video embeds inside; open others externally
                val inside = host.endsWith("medicalmcqmaster.vercel.app") ||
                    host.endsWith("firebaseapp.com") || host.endsWith("google.com") ||
                    host.endsWith("youtube.com") || host.endsWith("youtube-nocookie.com") ||
                    host.endsWith("googlevideo.com") || host.endsWith("drive.google.com") ||
                    host.endsWith("docs.google.com")
                if (inside) return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))); true
                } catch (e: Exception) { false }
            }
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if (!url.startsWith("about:")) mainFrameFailed = false
                injectVideoHook(view)
            }
            override fun onPageFinished(view: WebView, url: String) {
                // Error page load শেষ হলেও custom offline screen-ই থাকবে —
                // WebView-এর নিজের error page (URL সহ) কখনো দেখা যাবে না
                if (mainFrameFailed || url.startsWith("about:")) {
                    showOffline(); return
                }
                // Page load শেষ, কিন্তু splash এখনো থাকবে — website
                // login যাচাই শেষ করে appReady() জানালে তবেই সরবে।
                // Signal না এলে (পুরনো bundle/JS error) 6s পর fallback।
                if (!splashDone) {
                    setSplashTarget(90f)
                    splashHandler.removeCallbacks(splashFallback)
                    splashHandler.postDelayed(splashFallback, 6000)
                }
                offline.visibility = View.GONE
                web.visibility = View.VISIBLE
                progress.visibility = View.GONE
                injectVideoHook(view)
                // আগে থেকে বসে থাকা service worker + তার precache মুছে একবার fresh reload
                view.evaluateJavascript("""
                    (function(){
                      if(!('serviceWorker' in navigator)) return;
                      navigator.serviceWorker.getRegistrations().then(function(rs){
                        if(rs.length && !sessionStorage.getItem('__swkilled')){
                          sessionStorage.setItem('__swkilled','1');
                          Promise.all(rs.map(function(r){return r.unregister();}))
                            .then(function(){ return caches.keys(); })
                            .then(function(ks){ return Promise.all(ks.map(function(k){return caches.delete(k);})); })
                            .then(function(){ location.reload(); });
                        }
                      }).catch(function(){});
                    })();
                """.trimIndent(), null)
            }
            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame) {
                    mainFrameFailed = true
                    try { view.stopLoading() } catch (_: Exception) {}
                    showOffline()
                }
            }
            override fun onReceivedHttpError(view: WebView, req: WebResourceRequest,
                                             resp: WebResourceResponse) {
                if (req.isForMainFrame && resp.statusCode >= 500) {
                    mainFrameFailed = true
                    try { view.stopLoading() } catch (_: Exception) {}
                    showOffline()
                }
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                // Splash slider: load যত এগোয় তত ভরে, 100% = load শেষ
                if (!splashDone) setSplashTarget(p * 0.9f)
            }
            override fun onShowFileChooser(
                view: WebView, cb: ValueCallback<Array<Uri>>,
                params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                return try {
                    startActivityForResult(params.createIntent(), 1001); true
                } catch (e: Exception) { fileCallback = null; false }
            }
            // Fullscreen video support
            private var customView: View? = null
            private var customCallback: CustomViewCallback? = null
            override fun onShowCustomView(view: View, cb: CustomViewCallback) {
                customView = view; customCallback = cb
                (window.decorView as FrameLayout).addView(view,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT))
                web.visibility = View.GONE
            }
            override fun onHideCustomView() {
                customView?.let { (window.decorView as FrameLayout).removeView(it) }
                customView = null; web.visibility = View.VISIBLE
                customCallback?.onCustomViewHidden()
            }
        }
        web.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val req = DownloadManager.Request(Uri.parse(url))
                req.setMimeType(mimeType)
                req.addRequestHeader("User-Agent", userAgent)
                CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
            }
        }
        web.addJavascriptInterface(object {
            @JavascriptInterface fun openVideo(id: String, title: String, playlist: String,
                left: Double, top: Double, width: Double, height: Double, innerWidth: Double) {
                runOnUiThread {
                    showInlinePlayer(id, title, playlist, left, top, width, height, innerWidth)
                }
            }
            // Scroll/resize-এ thumbnail-এর নতুন জায়গা — player সেখানে সরে যায়
            @JavascriptInterface fun onPlayerRect(left: Double, top: Double,
                width: Double, height: Double, innerWidth: Double) {
                runOnUiThread { moveInlinePlayer(left, top, width, height, innerWidth) }
            }
            // Class বদলে গেলে thumbnail আর নেই — player বন্ধ
            @JavascriptInterface fun onPlayerGone() {
                runOnUiThread { closeInlinePlayer() }
            }
            @JavascriptInterface fun isCompleted(id: String): Boolean =
                VideoStore.isCompleted(this@MainActivity, id)
            // Class page খুললেই stream URL background-এ বের করে রাখা —
            // play চাপ দিলে সাথে সাথে চলবে, loading-এ অপেক্ষা নয়।
            @JavascriptInterface fun preloadVideo(id: String) {
                StreamCache.preload(id)
            }
            @JavascriptInterface fun appReady() {
                runOnUiThread { hideSplash() }
            }
            @JavascriptInterface fun openDownloads() {
                runOnUiThread { this@MainActivity.openDownloads() }
            }
        }, "MedAtlasApp")
        web.addJavascriptInterface(object {
            @JavascriptInterface fun exitApp() { runOnUiThread { finish() } }
        }, "AndroidBridge")
        // Cold start always cache-busted; never restore stale page state.
        try { web.clearCache(true) } catch (_: Exception) {}
        startSplashTicker()
        if (!hasNetwork()) {
            // Net নেই: website load-এর চেষ্টাই নয় (error page-এ URL দেখাত)।
            // Message screen আসবে; ওখানে চাপ দিলে Downloads page খুলবে।
            mainFrameFailed = true
            showOffline()
        } else {
            web.loadUrl(home + "/?v=" + System.currentTimeMillis())
        }
        registerNetworkCallback()
        checkForUpdate()
    }


    private fun openDownloads() {
        closeInlinePlayer()
        startActivity(Intent(this, DownloadsActivity::class.java))
    }

    /** Splash সরানো: slider 100% হয়ে মসৃণ fade-এ তৈরি screen আসে। */
    private fun hideSplash() {
        if (splashDone) return
        splashDone = true
        splashHandler.removeCallbacks(splashFallback)
        finishSplash {
            splash.animate().alpha(0f).setDuration(280).withEndAction {
                splash.visibility = View.GONE
                splash.alpha = 1f
            }.start()
        }
    }

    /** Offline: load শেষে সরাসরি Downloads page (Abd 2026-12-21,
     *  আগের message screen বাদ)। Downloads থেকে back এলে তখনই শুধু
     *  minimal Retry/Downloads screen, যাতে back চাপলে loop না হয়। */
    private fun showOffline() {
        splashHandler.removeCallbacks(splashFallback)
        progress.visibility = View.GONE
        web.visibility = View.INVISIBLE
        if (!offlineDownloadsOpened) {
            if (offlineOpening) return
            offlineOpening = true
            offlineDownloadsOpened = true
            offline.visibility = View.GONE
            // Offline-এও আগে নীল splash: slider মসৃণভাবে full হয়ে
            // সরাসরি Downloads page খুলবে, মাঝখানে message নয়।
            splash.alpha = 1f
            splash.visibility = View.VISIBLE
            splash.bringToFront()
            finishSplash {
                splashDone = true
                splash.visibility = View.GONE
                offlineOpening = false
                openDownloads()
            }
        } else {
            splashDone = true
            splash.visibility = View.GONE
            offline.visibility = View.VISIBLE
            offline.bringToFront()
        }
    }

    private fun retryLoad() {
        if (!hasNetwork()) {
            Toast.makeText(this, "No internet", Toast.LENGTH_SHORT).show()
            showOffline(); return
        }
        mainFrameFailed = false
        offlineDownloadsOpened = false
        splashDone = false
        offlineOpening = false
        splashShown = 0f; splashTarget = 0f
        splashFinishing = false; splashOnComplete = null
        offline.visibility = View.GONE
        if (::splashProgress.isInitialized) splashProgress.progress = 0
        startSplashTicker()
        splash.alpha = 1f
        splash.visibility = View.VISIBLE
        splash.bringToFront()
        web.visibility = View.VISIBLE
        web.loadUrl(home + "/?v=" + System.currentTimeMillis())
    }

    /** Net ফিরে এলেই offline screen থেকে নিজে নিজে load হয়ে যাবে। */
    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.registerDefaultNetworkCallback(object :
                android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    runOnUiThread {
                        if (offline.visibility == View.VISIBLE) retryLoad()
                    }
                }
            })
        } catch (_: Exception) {}
    }

    private fun hasNetwork(): Boolean = try {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val net = cm.activeNetwork
        val caps = if (net != null) cm.getNetworkCapabilities(net) else null
        caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Exception) { true }

    private fun extractVideoId(url: String): String? {
        val patterns = listOf(
            Regex("youtube(?:-nocookie)?\\.com/embed/([A-Za-z0-9_-]{11})"),
            Regex("youtube\\.com/watch\\?[^#]*v=([A-Za-z0-9_-]{11})"),
            Regex("youtu\\.be/([A-Za-z0-9_-]{11})"),
            Regex("youtube\\.com/shorts/([A-Za-z0-9_-]{11})"))
        for (r in patterns) r.find(url)?.let { return it.groupValues[1] }
        return null
    }

    private fun rectPx(left: Double, top: Double, width: Double, height: Double,
                       innerWidth: Double): IntArray {
        val scale = if (innerWidth > 0) web.width / innerWidth else 1.0
        return intArrayOf((left * scale).toInt(), (top * scale).toInt(),
            (width * scale).toInt(), (height * scale).toInt())
    }

    private fun showInlinePlayer(id: String, title: String, playlist: String,
        left: Double, top: Double, width: Double, height: Double, innerWidth: Double) {
        StreamCache.preload(id)
        val pv = inlinePlayer ?: NativePlayerView(this).also { v ->
            v.onFullscreenToggle = { togglePlayerFullscreen() }
            v.onClose = { closeInlinePlayer() }
            inlinePlayer = v
        }
        if (pv.parent == null) rootLayout.addView(pv)
        playerFullscreen = false
        playerOffscreen = false
        pv.setFullscreen(false)
        lastRect = rectPx(left, top, width, height, innerWidth)
        applyInlineRect()
        pv.visibility = View.VISIBLE
        pv.bringToFront()
        // Testing phase: screenshot/screen-record block নেই (Abd পরে বললে যোগ হবে)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pv.start(id, title, playlist)
    }

    private fun applyInlineRect() {
        val pv = inlinePlayer ?: return
        val lp = FrameLayout.LayoutParams(lastRect[2], lastRect[3])
        lp.leftMargin = lastRect[0]; lp.topMargin = lastRect[1]
        pv.layoutParams = lp
    }

    private fun moveInlinePlayer(left: Double, top: Double, width: Double,
                                 height: Double, innerWidth: Double) {
        val pv = inlinePlayer ?: return
        if (playerFullscreen || isInPictureInPictureMode) return
        lastRect = rectPx(left, top, width, height, innerWidth)
        applyInlineRect()
        val offscreen = lastRect[1] + lastRect[3] < 0 || lastRect[1] > web.height
        if (offscreen && !playerOffscreen) {
            playerOffscreen = true
            wasPlayingOffscreen = pv.isPlayingNow()
            pv.pauseNow(); pv.visibility = View.INVISIBLE
        } else if (!offscreen && playerOffscreen) {
            playerOffscreen = false
            pv.visibility = View.VISIBLE
            if (wasPlayingOffscreen) pv.resumeNow()
        }
    }

    private fun togglePlayerFullscreen() {
        val pv = inlinePlayer ?: return
        if (!playerFullscreen) {
            // Fullscreen: পুরো screen, portrait/landscape দুটোতেই চলবে
            playerFullscreen = true
            pv.layoutParams = FrameLayout.LayoutParams(-1, -1)
            pv.visibility = View.VISIBLE
            pv.bringToFront()
            web.visibility = View.INVISIBLE
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
            pv.setFullscreen(true)
        } else {
            exitPlayerFullscreen()
        }
    }

    private fun exitPlayerFullscreen() {
        val pv = inlinePlayer ?: return
        playerFullscreen = false
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        web.visibility = View.VISIBLE
        pv.setFullscreen(false)
        applyInlineRect()
        // Page-এর rect আবার জানতে বলা (orientation বদলে থাকতে পারে)
        web.evaluateJavascript(
            "if(window.__medatlasSendRect)window.__medatlasSendRect();", null)
    }

    private fun closeInlinePlayer() {
        val pv = inlinePlayer ?: return
        if (playerFullscreen) exitPlayerFullscreen()
        pv.stopPlayback()
        rootLayout.removeView(pv)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        playerOffscreen = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web.evaluateJavascript(
            "if(window.__medatlasStopTracking)window.__medatlasStopTracking();", null)
    }

    private fun openNativePlayer(id: String, title: String = "", playlist: String = "[]") {
        StreamCache.preload(id)
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra("videoId", id).putExtra("title", title)
            .putExtra("playlist", playlist))
    }

    private fun injectVideoHook(view: WebView) {
        // Class page-এ YouTube iframe-এর বদলে নিজের thumbnail + play button।
        // YouTube-এর logo/title/"Watch on YouTube" কিছুই দেখা যাবে না;
        // thumbnail বা play button-এ চাপ দিলে native player খুলবে।
        val js = """
        (function(){
          if (window.__medatlasHook) { if (window.__medatlasScan) window.__medatlasScan(); return; }
          window.__medatlasHook = true;
          function replace(f, id){
            try { MedAtlasApp.preloadVideo(id); } catch(e) {}
            var title = f.title || '';
            var box = document.createElement('div');
            box.dataset.medatlasThumb = id;
            // শুধু উপরের corner গোল, নিচ square — title bar-এর সাথে flush
            box.style.cssText = 'position:relative;width:100%;aspect-ratio:16/9;background:#000;overflow:hidden;cursor:pointer;border-radius:16px 16px 0 0;';
            var img = document.createElement('img');
            img.alt = title;
            img.style.cssText = 'position:absolute;inset:0;width:100%;height:100%;object-fit:cover;display:block;';
            img.onerror = function(){ img.onerror = null; img.src = 'https://i.ytimg.com/vi/' + id + '/hqdefault.jpg'; };
            img.onload = function(){
              if (img.naturalWidth <= 120 && img.src.indexOf('maxresdefault') > -1)
                img.src = 'https://i.ytimg.com/vi/' + id + '/hqdefault.jpg';
            };
            img.src = 'https://i.ytimg.com/vi/' + id + '/maxresdefault.jpg';
            box.appendChild(img);
            var btn = document.createElement('div');
            btn.style.cssText = 'position:absolute;left:50%;top:50%;transform:translate(-50%,-50%);width:68px;height:68px;border-radius:50%;background:rgba(0,0,0,.55);display:flex;align-items:center;justify-content:center;pointer-events:none;';
            btn.innerHTML = '<svg width="40" height="40" viewBox="0 0 24 24" fill="#fff"><path d="M8 5v14l11-7z"/></svg>';
            box.appendChild(btn);
            try {
              if (MedAtlasApp.isCompleted(id)) {
                var done = document.createElement('div');
                done.textContent = '✓ সম্পন্ন';
                done.style.cssText = 'position:absolute;left:10px;top:10px;background:rgba(20,83,45,.92);color:#fff;font-size:12px;font-weight:700;padding:4px 10px;border-radius:999px;pointer-events:none;';
                box.appendChild(done);
              }
            } catch(e) {}
            box.onclick = function(e){
              e.preventDefault(); e.stopPropagation();
              try {
                var items = [];
                document.querySelectorAll('[data-medatlas-thumb]').forEach(function(el){
                  var img = el.querySelector('img');
                  items.push({id: el.dataset.medatlasThumb, title: img ? (img.alt || '') : ''});
                });
                window.__medatlasActiveBox = box;
                window.__medatlasStartTracking();
                var r = box.getBoundingClientRect();
                MedAtlasApp.openVideo(id, title, JSON.stringify(items),
                  r.left, r.top, r.width, r.height, window.innerWidth);
              } catch(err) {}
            };
            if (f.parentNode) f.parentNode.replaceChild(box, f);
          }
          function hook(){
            if (!document.body) return;
            document.querySelectorAll('iframe').forEach(function(f){
              var src = f.src || f.getAttribute('src') || '';
              var m = src.match(/youtube(?:-nocookie)?\.com\/embed\/([A-Za-z0-9_-]{11})/);
              if (!m) return;
              replace(f, m[1]);
            });
          }
          // Inline player thumbnail-এর উপর বসে; scroll হলে rect পাঠিয়ে সরানো হয়
          var tracking = false, trackTimer = null;
          function sendRect(){
            var box = window.__medatlasActiveBox;
            if (!box) return;
            if (!box.isConnected) {
              window.__medatlasStopTracking();
              try { MedAtlasApp.onPlayerGone(); } catch(e) {}
              return;
            }
            var r = box.getBoundingClientRect();
            // Page/tab/modal বদলে গেলে box DOM-এ থাকলেও hidden বা
            // অন্য element-এর নিচে ঢাকা পড়ে — তখন native overlay
            // সরিয়ে playback বন্ধ করতে হবে, নাহলে player ভেসে থাকে।
            var cs = window.getComputedStyle(box);
            if (r.width < 10 || r.height < 10 || cs.display === 'none' ||
                cs.visibility === 'hidden' || cs.opacity === '0') {
              window.__medatlasStopTracking();
              try { MedAtlasApp.onPlayerGone(); } catch(e) {}
              return;
            }
            var cx = r.left + r.width / 2, cy = r.top + r.height / 2;
            if (cx >= 0 && cx < window.innerWidth && cy >= 0 && cy < window.innerHeight) {
              var el = document.elementFromPoint(cx, cy);
              if (el && el !== box && !box.contains(el)) {
                window.__medatlasStopTracking();
                try { MedAtlasApp.onPlayerGone(); } catch(e) {}
                return;
              }
            }
            try {
              MedAtlasApp.onPlayerRect(r.left, r.top, r.width, r.height,
                window.innerWidth);
            } catch(e) {}
          }
          window.__medatlasSendRect = sendRect;
          var rafPending = false;
          function onScroll(){
            if (rafPending) return;
            rafPending = true;
            requestAnimationFrame(function(){ rafPending = false; sendRect(); });
          }
          window.__medatlasStartTracking = function(){
            if (tracking) { sendRect(); return; }
            tracking = true;
            window.addEventListener('scroll', onScroll, true);
            window.addEventListener('resize', onScroll);
            trackTimer = setInterval(sendRect, 150);
          };
          window.__medatlasStopTracking = function(){
            tracking = false;
            window.__medatlasActiveBox = null;
            window.removeEventListener('scroll', onScroll, true);
            window.removeEventListener('resize', onScroll);
            if (trackTimer) { clearInterval(trackTimer); trackTimer = null; }
          };
          document.addEventListener('click', function(e){
            var box = window.__medatlasActiveBox;
            if (!box || box.contains(e.target)) return;
            setTimeout(sendRect, 60);
            setTimeout(sendRect, 250);
          }, true);
          window.__medatlasScan = hook;
          hook(); setInterval(hook, 800);
          if (document.body) new MutationObserver(hook).observe(document.body, {childList:true, subtree:true});
          else document.addEventListener('DOMContentLoaded', function(){
            hook();
            new MutationObserver(hook).observe(document.body, {childList:true, subtree:true});
          });
        })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun checkForUpdate() {
        val now = System.currentTimeMillis()
        if (now - lastUpdateCheck < 60_000) return
        lastUpdateCheck = now
        Thread {
            try {
                val conn = URL(home).openConnection() as HttpURLConnection
                conn.requestMethod = "HEAD"; conn.connectTimeout = 8000; conn.readTimeout = 8000
                conn.instanceFollowRedirects = true
                val etag = conn.getHeaderField("ETag") ?: conn.getHeaderField("Last-Modified") ?: return@Thread
                conn.disconnect()
                val prefs = getSharedPreferences("medatlas", MODE_PRIVATE)
                val old = prefs.getString("site_version", null)
                prefs.edit().putString("site_version", etag).apply()
                if (old != null && old != etag) runOnUiThread { showUpdateBanner() }
            } catch (_: Exception) {}
        }.start()
    }

    private fun showUpdateBanner() {
        if (banner != null) return
        val bar = LinearLayout(this); bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        val barBg = GradientDrawable(); barBg.cornerRadius = dp(999).toFloat()
        barBg.setColor(Color.parseColor("#0F172A"))
        barBg.setStroke(dp(1), Color.parseColor("#1E293B")); bar.background = barBg
        bar.setPadding(dp(20), dp(10), dp(8), dp(10))
        bar.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
            leftMargin = dp(16); rightMargin = dp(16); topMargin = dp(12) }
        val text = TextView(this); text.text = "Update available"
        text.setTextColor(Color.WHITE); text.textSize = 16f
        text.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        val reload = Button(this); reload.text = "Reload"; reload.isAllCaps = false
        reload.setTextColor(Color.parseColor("#06130C")); reload.typeface = Typeface.DEFAULT_BOLD
        val reloadBg = GradientDrawable(); reloadBg.cornerRadius = dp(999).toFloat()
        reloadBg.setColor(Color.parseColor("#22C55E")); reload.background = reloadBg
        reload.setPadding(dp(20), dp(8), dp(20), dp(8))
        reload.setOnClickListener { hideBanner(); splashDone = false
            splashShown = 0f; splashTarget = 0f
            splashFinishing = false; splashOnComplete = null
            if (::splashProgress.isInitialized) splashProgress.progress = 0
            startSplashTicker()
            splash.alpha = 1f; splash.visibility = View.VISIBLE; splash.bringToFront()
            web.clearCache(true); web.loadUrl(home + "/?v=" + System.currentTimeMillis()) }
        val close = Button(this); close.text = "✕"; close.setTextColor(Color.WHITE)
        close.background = null
        close.setOnClickListener { hideBanner() }
        bar.addView(text); bar.addView(reload); bar.addView(close)
        banner = bar; rootLayout.addView(bar)
    }

    private fun hideBanner() { banner?.let { rootLayout.removeView(it) }; banner = null }

    override fun onResume() {
        super.onResume(); checkForUpdate()
        if (mainFrameFailed && offlineDownloadsOpened && hasNetwork()) retryLoad()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val pv = inlinePlayer
        if (pv != null && pv.parent != null && pv.isPlayingNow()) pv.enterPip()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean, newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        val pv = inlinePlayer ?: return
        if (isInPictureInPictureMode) {
            web.visibility = View.INVISIBLE
            splash.visibility = View.GONE
            pv.layoutParams = FrameLayout.LayoutParams(-1, -1)
            pv.visibility = View.VISIBLE
            pv.setPipMode(true)
        } else {
            pv.setPipMode(false)
            if (playerFullscreen) {
                pv.layoutParams = FrameLayout.LayoutParams(-1, -1)
            } else {
                web.visibility = View.VISIBLE
                applyInlineRect()
                web.evaluateJavascript(
                    "if(window.__medatlasSendRect)window.__medatlasSendRect();", null)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        inlinePlayer?.onHostStop(isInPictureInPictureMode)
    }

    override fun onDestroy() {
        inlinePlayer?.releasePlayer()
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001) {
            val result = if (resultCode == RESULT_OK && data != null)
                WebChromeClient.FileChooserParams.parseResult(resultCode, data) else null
            fileCallback?.onReceiveValue(result)
            fileCallback = null
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState); web.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            playerFullscreen -> exitPlayerFullscreen()
            inlinePlayer?.parent != null -> closeInlinePlayer()
            else -> {
                // Ask the page first: it steps back exactly one level inside
                // the app (class -> chapter -> subject -> home, tab -> home)
                // and answers 'exit' only on the home page, where Back closes
                // the app. WebView history alone cannot do this: the SPA
                // keeps a single sentinel entry, so goBack() ran out after
                // one step and the next press closed the app mid-navigation.
                web.evaluateJavascript(
                    "(function(){try{return window.__medatlasBack?window.__medatlasBack():'none';}catch(e){return 'none';}})()"
                ) { result ->
                    when {
                        result != null && result.contains("handled") -> { /* stepped back one level */ }
                        result != null && result.contains("exit") -> finish()
                        web.canGoBack() -> web.goBack()
                        else -> finish()
                    }
                }
            }
        }
    }
}
