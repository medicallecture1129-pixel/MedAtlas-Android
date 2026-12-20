package com.medatlas.app

import android.app.Activity
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
    private lateinit var progress: ProgressBar
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val home = "https://medicalmcqmaster.vercel.app"
    private lateinit var rootLayout: FrameLayout
    private var banner: LinearLayout? = null
    private var lastUpdateCheck = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this); rootLayout = root
        root.setBackgroundColor(Color.parseColor("#0B1220"))

        web = WebView(this)
        web.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root.addView(web)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.max = 100
        progress.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 6, Gravity.TOP)
        root.addView(progress)

        splash = LinearLayout(this)
        splash.orientation = LinearLayout.VERTICAL
        splash.gravity = Gravity.CENTER
        splash.setBackgroundColor(Color.parseColor("#020617"))
        splash.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val logo = ImageView(this)
        logo.setImageResource(R.drawable.splash_logo)
        val logoSize = (140 * resources.displayMetrics.density).toInt()
        logo.layoutParams = LinearLayout.LayoutParams(logoSize, logoSize)
        logo.scaleType = ImageView.ScaleType.FIT_CENTER
        splash.addView(logo)
        val title = TextView(this)
        title.text = "MedAtlas"
        title.textSize = 34f
        title.setTextColor(Color.WHITE)
        title.gravity = Gravity.CENTER
        val sub = TextView(this)
        sub.text = "লোড হচ্ছে…"
        sub.textSize = 15f
        sub.setTextColor(Color.parseColor("#94A3B8"))
        sub.gravity = Gravity.CENTER
        sub.setPadding(0, 24, 0, 0)
        splash.addView(title); splash.addView(sub)
        root.addView(splash)
        setContentView(root)

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.allowFileAccess = true
        s.allowContentAccess = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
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
            override fun onPageFinished(view: WebView, url: String) {
                splash.visibility = View.GONE
                progress.visibility = View.GONE
                injectVideoHook(view)
            }
            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame) {
                    splash.visibility = View.GONE
                    Toast.makeText(this@MainActivity, "Internet connection check করুন", Toast.LENGTH_LONG).show()
                }
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                progress.visibility = if (p in 1..99) View.VISIBLE else View.GONE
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
                Toast.makeText(this, "Download শুরু হয়েছে", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
            }
        }
        web.addJavascriptInterface(object {
            @JavascriptInterface fun openVideo(id: String) {
                runOnUiThread { openNativePlayer(id) }
            }
        }, "MedAtlasApp")
        if (savedInstanceState != null) web.restoreState(savedInstanceState) else web.loadUrl(home)
        checkForUpdate()
    }


    private fun extractVideoId(url: String): String? {
        val patterns = listOf(
            Regex("youtube(?:-nocookie)?\\.com/embed/([A-Za-z0-9_-]{11})"),
            Regex("youtube\\.com/watch\\?[^#]*v=([A-Za-z0-9_-]{11})"),
            Regex("youtu\\.be/([A-Za-z0-9_-]{11})"),
            Regex("youtube\\.com/shorts/([A-Za-z0-9_-]{11})"))
        for (r in patterns) r.find(url)?.let { return it.groupValues[1] }
        return null
    }

    private fun openNativePlayer(id: String) {
        startActivity(Intent(this, PlayerActivity::class.java).putExtra("videoId", id))
    }

    private fun injectVideoHook(view: WebView) {
        val js = """
        (function(){
          if (window.__medatlasHook) return; window.__medatlasHook = true;
          function hook(){
            document.querySelectorAll('iframe').forEach(function(f){
              var src = f.src || '';
              var m = src.match(/youtube(?:-nocookie)?\.com\/embed\/([A-Za-z0-9_-]{11})/);
              if(!m || f.dataset.medatlasHooked) return;
              f.dataset.medatlasHooked = '1';
              var parent = f.parentElement; if(!parent) return;
              if(getComputedStyle(parent).position === 'static') parent.style.position = 'relative';
              var ov = document.createElement('div');
              ov.style.cssText = 'position:absolute;inset:0;z-index:9999;cursor:pointer;background:transparent;';
              ov.title = 'MedAtlas player-এ চালান';
              ov.onclick = function(e){ e.preventDefault(); e.stopPropagation(); MedAtlasApp.openVideo(m[1]); };
              parent.appendChild(ov);
            });
          }
          hook(); setInterval(hook, 1200);
          new MutationObserver(hook).observe(document.body, {childList:true, subtree:true});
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
        bar.setBackgroundColor(Color.parseColor("#14532D"))
        bar.setPadding(32, 20, 16, 20)
        bar.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        val text = TextView(this); text.text = "✨ নতুন update এসেছে"
        text.setTextColor(Color.WHITE); text.textSize = 16f
        text.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        val reload = Button(this); reload.text = "Reload"
        reload.setOnClickListener { hideBanner(); web.reload() }
        val close = Button(this); close.text = "✕"
        close.setOnClickListener { hideBanner() }
        bar.addView(text); bar.addView(reload); bar.addView(close)
        banner = bar; rootLayout.addView(bar)
    }

    private fun hideBanner() { banner?.let { rootLayout.removeView(it) }; banner = null }

    override fun onResume() { super.onResume(); checkForUpdate() }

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
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
