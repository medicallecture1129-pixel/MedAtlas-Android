package com.medatlas.app

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.concurrent.TimeUnit

class OkDownloader : Downloader() {
    private val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    override fun execute(request: Request): Response {
        val b = okhttp3.Request.Builder().url(request.url())
        request.headers().forEach { (k, v) -> v.forEach { b.addHeader(k, it) } }
        if (b.build().header("User-Agent") == null) b.header("User-Agent", UA)
        val data = request.dataToSend()
        when (request.httpMethod()) {
            "POST" -> b.post((data ?: ByteArray(0)).toRequestBody("application/json".toMediaTypeOrNull()))
            "GET" -> {}
            else -> b.method(request.httpMethod(), data?.toRequestBody())
        }
        client.newCall(b.build()).execute().use { r ->
            val h = mutableMapOf<String, MutableList<String>>()
            r.headers.forEach { (k, v) -> h.getOrPut(k) { mutableListOf() }.add(v) }
            return Response(r.code, r.message, h, r.body?.string() ?: "", r.request.url.toString())
        }
    }
    companion object { const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36" }
}

data class Quality(val label: String, val height: Int, val videoUrl: String, val audioUrl: String?)

class PlayerActivity : Activity() {
    private var player: ExoPlayer? = null
    private lateinit var controls: FrameLayout
    private lateinit var playBtn: TextView
    private lateinit var timeText: TextView
    private lateinit var seek: SeekBar
    private lateinit var titleText: TextView
    private lateinit var status: TextView
    private lateinit var spinner: ProgressBar
    private var qualities: List<Quality> = emptyList()
    private var currentQuality: Quality? = null
    private var speed = 1f
    private var showRemaining = false
    private var seeking = false
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { if (player?.isPlaying == true) setControls(false) }
    private val tick = object : Runnable {
        override fun run() { updateProgress(); handler.postDelayed(this, 500) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val videoId = intent.getStringExtra("videoId") ?: run { finish(); return }
        val root = FrameLayout(this); root.setBackgroundColor(Color.BLACK)

        val pv = PlayerView(this)
        pv.layoutParams = FrameLayout.LayoutParams(-1, -1)
        pv.useController = false
        root.addView(pv)

        // Gesture layer (empty area taps / double taps)
        val gesture = View(this); gesture.layoutParams = FrameLayout.LayoutParams(-1, -1)
        root.addView(gesture)
        var lastTapTime = 0L; var lastTapX = 0f
        gesture.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                val now = System.currentTimeMillis()
                if (now - lastTapTime < 300) {
                    // double tap
                    val p = player
                    if (p != null && p.duration > 0) {
                        if (e.x > v.width / 2) { p.seekTo(minOf(p.duration, p.currentPosition + 10_000)); toast("+১০ সেকেন্ড") }
                        else { p.seekTo(maxOf(0, p.currentPosition - 10_000)); toast("-১০ সেকেন্ড") }
                        updateProgress()
                    }
                    lastTapTime = 0
                } else {
                    lastTapTime = now; lastTapX = e.x
                    handler.postDelayed({
                        if (lastTapTime == now) setControls(controls.visibility != View.VISIBLE)
                    }, 300)
                }
            }
            true
        }

        controls = FrameLayout(this); controls.layoutParams = FrameLayout.LayoutParams(-1, -1)
        controls.setBackgroundColor(Color.argb(70, 0, 0, 0))
        root.addView(controls)

        // Title top-left
        titleText = TextView(this); titleText.text = intent.getStringExtra("title") ?: ""
        titleText.setTextColor(Color.WHITE); titleText.textSize = 16f; titleText.maxLines = 2
        titleText.setPadding(dp(16), dp(12), dp(64), dp(8))
        titleText.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.START)
        controls.addView(titleText)

        // Gear top-right
        val gear = TextView(this); gear.text = "⚙"; gear.textSize = 26f; gear.setTextColor(Color.WHITE)
        gear.gravity = Gravity.CENTER; gear.setPadding(dp(14), dp(8), dp(14), dp(8))
        gear.layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END)
        gear.setOnClickListener { showSettings() }
        controls.addView(gear)

        // Center play/pause
        playBtn = TextView(this); playBtn.text = "▶"; playBtn.textSize = 34f
        playBtn.setTextColor(Color.WHITE); playBtn.gravity = Gravity.CENTER
        val circle = GradientDrawable(); circle.shape = GradientDrawable.OVAL
        circle.setColor(Color.argb(160, 0, 0, 0)); playBtn.background = circle
        val sz = dp(76)
        playBtn.layoutParams = FrameLayout.LayoutParams(sz, sz, Gravity.CENTER)
        playBtn.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (p.isPlaying) { p.pause() } else { p.play() }
            refreshPlayIcon(); scheduleHide()
        }
        controls.addView(playBtn)

        // Bottom: time (left above timeline) + fullscreen (right above timeline) + timeline
        val bottom = LinearLayout(this); bottom.orientation = LinearLayout.VERTICAL
        bottom.setPadding(dp(16), 0, dp(16), dp(10))
        bottom.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        val row = LinearLayout(this); row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        timeText = TextView(this); timeText.text = "0:00 / 0:00"; timeText.setTextColor(Color.WHITE); timeText.textSize = 14f
        timeText.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        timeText.setOnClickListener { showRemaining = !showRemaining; updateProgress() }
        val fsBtn = TextView(this); fsBtn.text = "⛶"; fsBtn.textSize = 24f; fsBtn.setTextColor(Color.WHITE)
        fsBtn.setPadding(dp(12), dp(4), dp(4), dp(4))
        fsBtn.setOnClickListener { toggleFullscreen() }
        row.addView(timeText); row.addView(fsBtn)
        bottom.addView(row)

        seek = SeekBar(this); seek.max = 1000
        seek.progressDrawable.setTint(Color.parseColor("#16A34A")) // played: dark/green
        seek.thumb.setTint(Color.WHITE)
        seek.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.argb(120, 255, 255, 255)) // rest: light
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, prog: Int, fromUser: Boolean) {
                if (fromUser) { val p = player; if (p != null && p.duration > 0) updateTimeLabel(p.duration * prog / 1000, p.duration) }
            }
            override fun onStartTrackingTouch(sb: SeekBar) { seeking = true; handler.removeCallbacks(hideRunnable) }
            override fun onStopTrackingTouch(sb: SeekBar) {
                seeking = false
                val p = player; if (p != null && p.duration > 0) p.seekTo(p.duration * sb.progress / 1000)
                scheduleHide()
            }
        })
        bottom.addView(seek)
        controls.addView(bottom)

        spinner = ProgressBar(this); spinner.layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)
        root.addView(spinner)
        status = TextView(this); status.setTextColor(Color.WHITE); status.textSize = 15f
        status.gravity = Gravity.CENTER; status.text = "ভিডিও লোড হচ্ছে…"
        status.setPadding(dp(48), dp(140), dp(48), 0)
        status.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.CENTER)
        root.addView(status)
        setContentView(root)

        player = ExoPlayer.Builder(this).build().also { p ->
            pv.player = p
            p.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) { refreshPlayIcon(); scheduleHide() }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_BUFFERING) spinner.visibility = View.VISIBLE
                    else if (state == Player.STATE_READY) spinner.visibility = View.GONE
                }
            })
        }
        handler.post(tick)
        load(videoId)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun setControls(show: Boolean) {
        controls.visibility = if (show) View.VISIBLE else View.GONE
        if (show) scheduleHide() else handler.removeCallbacks(hideRunnable)
    }
    private fun scheduleHide() {
        handler.removeCallbacks(hideRunnable)
        if (player?.isPlaying == true && controls.visibility == View.VISIBLE)
            handler.postDelayed(hideRunnable, 3000)
    }
    private fun refreshPlayIcon() { playBtn.text = if (player?.isPlaying == true) "⏸" else "▶" }

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }
    private fun updateTimeLabel(pos: Long, dur: Long) {
        timeText.text = if (showRemaining) "${fmt(pos)} / -${fmt(dur - pos)}" else "${fmt(pos)} / ${fmt(dur)}"
    }
    private fun updateProgress() {
        val p = player ?: return
        if (p.duration > 0) {
            if (!seeking) seek.progress = (p.currentPosition * 1000 / p.duration).toInt()
            if (!seeking) updateTimeLabel(p.currentPosition, p.duration)
        }
    }

    private var landscape = true
    private fun toggleFullscreen() {
        landscape = !landscape
        requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        // immersive
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun showSettings() {
        handler.removeCallbacks(hideRunnable)
        val items = arrayOf("Quality${currentQuality?.let { "  (${it.label})" } ?: ""}", "Playback speed  (${speed}x)")
        AlertDialog.Builder(this).setTitle("Settings").setItems(items) { _, i ->
            if (i == 0) showQuality() else showSpeed()
        }.setOnDismissListener { scheduleHide() }.show()
    }
    private fun showQuality() {
        if (qualities.isEmpty()) { toast("Quality এখনো আসেনি"); return }
        val labels = qualities.map { if (it == currentQuality) "● ${it.label}" else "   ${it.label}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Quality").setItems(labels) { _, i -> play(qualities[i], true) }.show()
    }
    private fun showSpeed() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 3.5f, 4f)
        val labels = speeds.map { if (it == speed) "● ${it}x" else "   ${it}x" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Playback speed").setItems(labels) { _, i ->
            speed = speeds[i]; player?.playbackParameters = PlaybackParameters(speed)
        }.show()
    }

    private fun load(videoId: String) {
        Thread {
            try {
                NewPipe.init(OkDownloader(), Localization.DEFAULT)
                val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
                val audio = info.audioStreams.maxByOrNull { it.averageBitrate }?.content
                val list = mutableListOf<Quality>()
                info.videoStreams.forEach { s -> if (s.height > 0) list.add(Quality("${s.height}p", s.height, s.content, null)) }
                if (audio != null) info.videoOnlyStreams.forEach { s -> if (s.height > 0) list.add(Quality("${s.height}p", s.height, s.content, audio)) }
                // Only qualities that actually exist on server, one per height (prefer video-only+audio for >360)
                qualities = list.groupBy { it.height }.map { (_, v) -> v.maxByOrNull { if (it.audioUrl != null) 1 else 0 }!! }
                    .sortedByDescending { it.height }
                if (qualities.isEmpty()) throw Exception("কোনো stream পাওয়া যায়নি")
                runOnUiThread {
                    if (titleText.text.isNullOrBlank()) titleText.text = info.name ?: ""
                    spinner.visibility = View.GONE; status.visibility = View.GONE
                    val start = qualities.firstOrNull { it.height == 720 }
                        ?: qualities.filter { it.height <= 720 }.maxByOrNull { it.height } ?: qualities.last()
                    play(start, false)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    spinner.visibility = View.GONE
                    status.text = "নিজের player-এ ভিডিওটা চালানো গেল না।\n${e.message ?: e.javaClass.simpleName}\n\nBack চাপলে website-এর player-এ ফিরে যাবেন।"
                }
            }
        }.start()
    }

    private fun play(q: Quality, keepPosition: Boolean) {
        val p = player ?: return
        currentQuality = q
        val pos = if (keepPosition) p.currentPosition else 0L
        val wasPlaying = if (keepPosition) p.isPlaying else true
        val factory = DefaultHttpDataSource.Factory().setUserAgent(OkDownloader.UA).setAllowCrossProtocolRedirects(true)
        val vs = ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(Uri.parse(q.videoUrl)))
        val src = if (q.audioUrl != null) MergingMediaSource(vs,
            ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(Uri.parse(q.audioUrl)))) else vs
        p.setMediaSource(src); p.prepare(); p.seekTo(pos)
        p.playbackParameters = PlaybackParameters(speed)
        p.playWhenReady = wasPlaying
        if (keepPosition) toast(q.label)
        scheduleHide()
    }

    override fun onStop() { super.onStop(); player?.pause() }
    override fun onDestroy() { handler.removeCallbacksAndMessages(null); player?.release(); player = null; super.onDestroy() }
}
