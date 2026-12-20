package com.medatlas.app

import android.app.Activity
import android.content.Context
import android.app.Dialog
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.media.AudioManager
import android.util.Rational
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * YouTube-এর মতো দেখতে native player — এখন reusable view।
 * Class page-এ thumbnail-এর জায়গাতেই inline চলে (আলাদা screen নয়);
 * fullscreen button চাপলে host (MainActivity) পুরো screen করে দেয়,
 * তখন portrait/landscape দুটোতেই চলে।
 * Icon, popup (Quetta side panel), play/pause circle — সব আগের মতোই;
 * শুধু timeline-এর রঙ app-এর সবুজ (#22C55E)।
 * FLAG_SECURE host বসায় player চালু থাকা অবস্থায়।
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class NativePlayerView(private val activity: Activity) : FrameLayout(activity) {
    var onFullscreenToggle: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null
    var isFullscreen: Boolean = false
        private set
    private var isPip: Boolean = false
    private var player: ExoPlayer? = null
    private lateinit var videoBox: FrameLayout
    private lateinit var belowBox: LinearLayout
    private lateinit var controls: FrameLayout
    private lateinit var playBtn: ImageView
    private lateinit var playCircle: FrameLayout
    private lateinit var fsBtn: ImageButton
    private lateinit var timeText: TextView
    private lateinit var seek: SeekBar
    private lateinit var scrubBubble: TextView
    private lateinit var titleText: TextView
    private lateinit var belowTitle: TextView
    private lateinit var status: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var seekFeedback: TextView
    private var videoId: String = ""
    private var qualities: List<Quality> = emptyList()
    private var currentQuality: Quality? = null
    private var speed = 1f
    private var showRemaining = false
    private var seeking = false
    private var isLandscape = false
    private var retriedFresh = false
    private var playlist: List<Pair<String,String>> = emptyList()
    private var saveCounter = 0
    private lateinit var belowActions: LinearLayout
    private lateinit var bookmarkBox: LinearLayout
    private lateinit var completedText: TextView
    private lateinit var gestureLabel: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { if (player?.isPlaying == true) setControls(false) }
    private val tick = object : Runnable {
        override fun run() { updateProgress(); handler.postDelayed(this, 250) }
    }

    init {
        setBackgroundColor(Color.BLACK)
        // Inline-এ thumbnail-এর মতো গোল corner; fullscreen-এ host 0 করে দেয়
        clipToOutline = true
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height,
                    if (isFullscreen) 0f else dp(12).toFloat())
            }
        }


        // ---- Video area (portrait-এ উপরে 16:9, landscape-এ পুরো screen) ----
        videoBox = FrameLayout(context)
        videoBox.setBackgroundColor(Color.BLACK)
        videoBox.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP)
        addView(videoBox)

        val pv = PlayerView(context)
        pv.layoutParams = FrameLayout.LayoutParams(-1, -1)
        pv.useController = false
        pv.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        pv.setShutterBackgroundColor(Color.BLACK)
        videoBox.addView(pv)

        // Gesture layer: single tap = controls show/hide, double tap = ±10s
        val gesture = View(context); gesture.layoutParams = FrameLayout.LayoutParams(-1, -1)
        videoBox.addView(gesture)
        var lastTapTime = 0L
        var downX = 0f; var downY = 0f; var swiping = false
        var startBrightness = 0.5f; var startVolume = 0
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        gesture.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; swiping = false
                    val lp = activity.window.attributes
                    startBrightness = if (lp.screenBrightness < 0) 0.5f else lp.screenBrightness
                    startVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = downY - e.y
                    if (!swiping && kotlin.math.abs(dy) > dp(24) &&
                        kotlin.math.abs(dy) > kotlin.math.abs(e.x - downX)) swiping = true
                    if (swiping) {
                        val frac = dy / v.height.coerceAtLeast(1)
                        if (downX < v.width / 2) {
                            val b = (startBrightness + frac).coerceIn(0.01f, 1f)
                            val lp = activity.window.attributes; lp.screenBrightness = b
                            activity.window.attributes = lp
                            showGestureLabel("☀ ${(b * 100).toInt()}%")
                        } else {
                            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            val vol = (startVolume + frac * max).toInt().coerceIn(0, max)
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0)
                            showGestureLabel("🔊 ${(vol * 100 / max.coerceAtLeast(1))}%")
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (swiping) { hideGestureLabel() }
                    else {
                        val now = System.currentTimeMillis()
                        if (now - lastTapTime < 300) {
                            val pl = player
                            if (pl != null && pl.duration > 0) {
                                if (e.x > v.width / 2) {
                                    pl.seekTo(minOf(pl.duration, pl.currentPosition + 10_000))
                                    showSeekFeedback(true)
                                } else {
                                    pl.seekTo(maxOf(0, pl.currentPosition - 10_000))
                                    showSeekFeedback(false)
                                }
                                updateProgress()
                            }
                            lastTapTime = 0
                        } else {
                            lastTapTime = now
                            handler.postDelayed({
                                if (lastTapTime == now) setControls(controls.visibility != View.VISIBLE)
                            }, 300)
                        }
                    }
                }
            }
            true
        }

        // Double-tap feedback (YouTube style)
        seekFeedback = TextView(context)
        seekFeedback.setTextColor(Color.WHITE); seekFeedback.textSize = 15f
        seekFeedback.gravity = Gravity.CENTER
        seekFeedback.setBackgroundColor(Color.argb(90, 0, 0, 0))
        seekFeedback.visibility = View.GONE
        videoBox.addView(seekFeedback)
        gestureLabel = TextView(context)
        gestureLabel.setTextColor(Color.WHITE); gestureLabel.textSize = 16f
        gestureLabel.typeface = Typeface.DEFAULT_BOLD
        gestureLabel.setPadding(dp(16), dp(10), dp(16), dp(10))
        val glBg = GradientDrawable(); glBg.cornerRadius = dp(20).toFloat()
        glBg.setColor(Color.argb(170, 0, 0, 0)); gestureLabel.background = glBg
        gestureLabel.visibility = View.GONE
        gestureLabel.layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)
        videoBox.addView(gestureLabel)

        // ---- Controls overlay ----
        controls = FrameLayout(context); controls.layoutParams = FrameLayout.LayoutParams(-1, -1)
        videoBox.addView(controls)

        // Top gradient (YouTube style)
        val topGrad = View(context)
        topGrad.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.argb(170, 0, 0, 0), Color.TRANSPARENT))
        topGrad.layoutParams = FrameLayout.LayoutParams(-1, dp(72), Gravity.TOP)
        controls.addView(topGrad)
        // Bottom gradient
        val botGrad = View(context)
        botGrad.background = GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(Color.argb(190, 0, 0, 0), Color.TRANSPARENT))
        botGrad.layoutParams = FrameLayout.LayoutParams(-1, dp(88), Gravity.BOTTOM)
        controls.addView(botGrad)

        // Title top-left
        titleText = TextView(context); titleText.text = ""
        titleText.setTextColor(Color.WHITE); titleText.textSize = 15f
        titleText.maxLines = 1
        titleText.ellipsize = android.text.TextUtils.TruncateAt.END
        titleText.setPadding(dp(16), dp(14), dp(104), dp(8))
        titleText.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.START)
        controls.addView(titleText)

        // Gear top-right (YouTube icon)
        val gear = ImageButton(context)
        gear.setImageResource(R.drawable.ic_settings)
        gear.setBackgroundColor(Color.TRANSPARENT)
        gear.setPadding(dp(12), dp(10), dp(12), dp(10))
        gear.layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END)
        gear.setOnClickListener { showSettings() }
        controls.addView(gear)

        // Close (✕): inline player বন্ধ করে thumbnail-এ ফেরা
        val closeBtn = ImageButton(context)
        closeBtn.setImageResource(R.drawable.ic_close)
        closeBtn.setBackgroundColor(Color.TRANSPARENT)
        closeBtn.setPadding(dp(12), dp(10), dp(12), dp(10))
        closeBtn.layoutParams = FrameLayout.LayoutParams(dp(48), dp(48),
            Gravity.TOP or Gravity.END).apply { marginEnd = dp(44) }
        closeBtn.setOnClickListener { onClose?.invoke() }
        controls.addView(closeBtn)

        // Center play/pause: সাদা icon, translucent কালো circle (YouTube style, orange নয়)
        playCircle = FrameLayout(context)
        val circle = GradientDrawable(); circle.shape = GradientDrawable.OVAL
        circle.setColor(Color.argb(140, 0, 0, 0))
        playCircle.background = circle
        val sz = dp(64)
        playCircle.layoutParams = FrameLayout.LayoutParams(sz, sz, Gravity.CENTER)
        playBtn = ImageView(context)
        playBtn.setImageResource(R.drawable.ic_play)
        playBtn.layoutParams = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER)
        playCircle.addView(playBtn)
        playCircle.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (p.isPlaying) p.pause() else p.play()
            // YouTube-এর মতো ছোট scale feedback
            playCircle.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80)
                .withEndAction {
                    playCircle.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }.start()
            refreshPlayIcon(); scheduleHide()
        }
        controls.addView(playCircle)

        // Bottom: time (left) + fullscreen (right), তার নিচে timeline
        val bottom = LinearLayout(context); bottom.orientation = LinearLayout.VERTICAL
        bottom.setPadding(dp(12), 0, dp(4), dp(2))
        bottom.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        val row = LinearLayout(context); row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        timeText = TextView(context); timeText.text = "0:00 / 0:00"
        timeText.setTextColor(Color.WHITE); timeText.textSize = 13f
        timeText.setPadding(dp(4), dp(6), dp(8), dp(2))
        timeText.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        timeText.setOnClickListener { showRemaining = !showRemaining; updateProgress() }
        fsBtn = ImageButton(context)
        fsBtn.setImageResource(R.drawable.ic_fullscreen)
        fsBtn.setBackgroundColor(Color.TRANSPARENT)
        fsBtn.setPadding(dp(10), dp(6), dp(10), dp(2))
        fsBtn.layoutParams = LinearLayout.LayoutParams(dp(44), dp(40))
        fsBtn.setOnClickListener { toggleFullscreen() }
        row.addView(timeText); row.addView(fsBtn)
        bottom.addView(row)

        seek = SeekBar(context); seek.max = 1000
        seek.progressDrawable = context.getDrawable(R.drawable.seek_progress)
        seek.thumb = context.getDrawable(R.drawable.seek_thumb)
        seek.splitTrack = false
        seek.setPadding(dp(8), dp(6), dp(8), dp(10))
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, prog: Int, fromUser: Boolean) {
                if (fromUser) {
                    val p = player
                    if (p != null && p.duration > 0) {
                        val pos = p.duration * prog / 1000
                        updateTimeLabel(pos, p.duration)
                        scrubBubble.text = fmt(pos)
                        val x = sb.left + sb.paddingLeft +
                            (sb.width - sb.paddingLeft - sb.paddingRight) * prog / 1000f
                        scrubBubble.translationX =
                            (x - scrubBubble.width / 2f).coerceIn(0f, (videoBox.width - scrubBubble.width).toFloat())
                    }
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar) {
                seeking = true; handler.removeCallbacks(hideRunnable)
                scrubBubble.visibility = View.VISIBLE
            }
            override fun onStopTrackingTouch(sb: SeekBar) {
                seeking = false; scrubBubble.visibility = View.GONE
                val p = player; if (p != null && p.duration > 0) p.seekTo(p.duration * sb.progress / 1000)
                scheduleHide()
            }
        })
        bottom.addView(seek)
        controls.addView(bottom)

        // Scrub time bubble (timeline টানলে উপরে সময়)
        scrubBubble = TextView(context)
        scrubBubble.setTextColor(Color.WHITE); scrubBubble.textSize = 14f
        scrubBubble.typeface = Typeface.DEFAULT_BOLD
        val bubbleBg = GradientDrawable(); bubbleBg.cornerRadius = dp(6).toFloat()
        bubbleBg.setColor(Color.argb(200, 33, 33, 33))
        scrubBubble.background = bubbleBg
        scrubBubble.setPadding(dp(10), dp(5), dp(10), dp(5))
        scrubBubble.visibility = View.GONE
        scrubBubble.layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START)
            .apply { bottomMargin = dp(64) }
        controls.addView(scrubBubble)

        // Loading spinner: সাদা, YouTube style
        spinner = ProgressBar(context)
        spinner.indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        spinner.layoutParams = FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER)
        videoBox.addView(spinner)
        status = TextView(context); status.setTextColor(Color.WHITE); status.textSize = 15f
        status.gravity = Gravity.CENTER; status.text = "ভিডিও লোড হচ্ছে…"
        status.setPadding(dp(48), dp(96), dp(48), 0)
        status.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.CENTER)
        videoBox.addView(status)

        // ---- Portrait-এ video-র নিচে title (YouTube style) ----
        belowBox = LinearLayout(context); belowBox.orientation = LinearLayout.VERTICAL
        belowBox.visibility = View.GONE
        belowBox.setBackgroundColor(Color.BLACK)
        belowBox.setPadding(dp(16), dp(14), dp(16), dp(14))
        belowBox.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP)
        belowTitle = TextView(context); belowTitle.text = ""
        belowTitle.setTextColor(Color.WHITE); belowTitle.textSize = 17f
        belowTitle.typeface = Typeface.DEFAULT_BOLD
        belowTitle.maxLines = 2
        belowBox.addView(belowTitle)
        val belowSub = TextView(context); belowSub.text = "MedAtlas"
        belowSub.setTextColor(Color.parseColor("#AAAAAA")); belowSub.textSize = 13f
        belowSub.setPadding(0, dp(6), 0, 0)
        belowBox.addView(belowSub)
        completedText = TextView(context)
        completedText.setTextColor(Color.parseColor("#22C55E")); completedText.textSize = 14f
        completedText.typeface = Typeface.DEFAULT_BOLD
        completedText.setPadding(0, dp(8), 0, 0)
        completedText.visibility = View.GONE
        belowBox.addView(completedText)
        belowActions = LinearLayout(context); belowActions.orientation = LinearLayout.HORIZONTAL
        belowActions.setPadding(0, dp(14), 0, dp(4))
        fun actionBtn(iconRes: Int, label: String, onClick: () -> Unit): LinearLayout {
            val col = LinearLayout(context); col.orientation = LinearLayout.VERTICAL
            col.gravity = Gravity.CENTER
            col.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            col.isClickable = true
            val iv = ImageView(context); iv.setImageResource(iconRes)
            iv.layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            col.addView(iv)
            val tv = TextView(context); tv.text = label
            tv.setTextColor(Color.WHITE); tv.textSize = 12f; tv.gravity = Gravity.CENTER
            tv.setPadding(0, dp(4), 0, 0)
            col.addView(tv)
            col.setOnClickListener { onClick() }
            return col
        }
        belowActions.addView(actionBtn(R.drawable.ic_bookmark, "Bookmark") { addBookmarkDialog() })
        belowActions.addView(actionBtn(R.drawable.ic_pip, "PiP") { enterPip() })
        belowActions.addView(actionBtn(R.drawable.ic_next, "Next class") { playNext(manual = true) })
        belowBox.addView(belowActions)
        bookmarkBox = LinearLayout(context); bookmarkBox.orientation = LinearLayout.VERTICAL
        bookmarkBox.setPadding(0, dp(10), 0, 0)
        belowBox.addView(bookmarkBox)
        addView(belowBox)


        // Portrait / landscape অনুযায়ী video area-র আকার
        addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            val w = r - l; val h = b - t
            if (w > 0 && h > 0 && (w != orr - ol || h != ob - ot)) applyLayout(w, h)
        }

        val loadControl = DefaultLoadControl.Builder()
            // সামনে অনেকটা buffer + পেছনে ৬০s রাখা: seek/quality বদলে loading কম
            .setBufferDurationsMs(15_000, 120_000, 1_500, 3_000)
            .setBackBuffer(60_000, true)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        player = ExoPlayer.Builder(context).setLoadControl(loadControl).build().also { p ->
            p.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
            pv.player = p
            p.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    refreshPlayIcon(); scheduleHide()
                }
                override fun onPlaybackStateChanged(state: Int) {
                    spinner.visibility =
                        if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                    if (state == Player.STATE_READY) status.visibility = View.GONE
                    if (state == Player.STATE_ENDED) {
                        VideoStore.markCompleted(context, videoId)
                        refreshCompleted()
                        playNext(manual = false)
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    // Cached URL expire হলে একবার fresh URL এনে আবার চালাও
                    if (!retriedFresh) {
                        retriedFresh = true
                        StreamCache.invalidate(videoId)
                        spinner.visibility = View.VISIBLE
                        load(keepPosition = true)
                    } else {
                        spinner.visibility = View.GONE
                        status.visibility = View.VISIBLE
                        status.text = "ভিডিওটা চালানো গেল না।\nBack চাপলে আগের page-এ ফিরে যাবেন।"
                    }
                }
            })
        }
        handler.post(tick)
    }

    /** Inline/fullscreen যেখানেই হোক, এই video চালু করা। */
    fun start(id: String, title: String, playlistJson: String) {
        val same = id == videoId && player != null &&
            player!!.playbackState != Player.STATE_IDLE
        videoId = id
        playlist = try {
            val arr = org.json.JSONArray(playlistJson)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                o.getString("id") to o.optString("title")
            }
        } catch (_: Exception) { emptyList() }
        if (title.isNotBlank()) { titleText.text = title; belowTitle.text = title }
        if (same) { player?.play(); refreshPlayIcon(); scheduleHide(); return }
        currentQuality = null; qualities = emptyList(); retriedFresh = false
        spinner.visibility = View.VISIBLE
        status.visibility = View.VISIBLE
        status.text = "ভিডিও লোড হচ্ছে…"
        load(keepPosition = false)
    }

    fun setFullscreen(fs: Boolean) {
        isFullscreen = fs
        invalidateOutline()
        if (width > 0 && height > 0) applyLayout(width, height)
        fsBtn.setImageResource(
            if (fs && isLandscape) R.drawable.ic_fullscreen_exit
            else R.drawable.ic_fullscreen)
        scheduleHide()
    }

    fun setPipMode(pip: Boolean) {
        isPip = pip
        if (pip) {
            controls.visibility = View.GONE; belowBox.visibility = View.GONE
            val lp = videoBox.layoutParams as FrameLayout.LayoutParams
            lp.height = -1; videoBox.layoutParams = lp
        } else {
            controls.visibility = View.VISIBLE
            if (width > 0 && height > 0) applyLayout(width, height)
        }
    }

    fun isPlayingNow(): Boolean = player?.isPlaying == true
    fun pauseNow() { player?.pause() }
    fun resumeNow() { player?.play() }

    /** Player বন্ধ: playback থামে, কিন্তু view আবার ব্যবহার করা যায়। */
    fun stopPlayback() {
        val p = player
        if (p != null && p.duration > 0 && videoId.isNotBlank())
            VideoStore.savePosition(context, videoId, p.currentPosition, p.duration)
        p?.pause(); p?.stop(); p?.clearMediaItems()
        videoId = ""
    }

    fun releasePlayer() {
        stopPlayback()
        handler.removeCallbacksAndMessages(null)
        player?.release(); player = null
    }


    private fun applyLayout(w: Int, h: Int) {
        isLandscape = w > h
        if (isPip) return
        if (!isFullscreen) {
            // Inline: thumbnail-এর জায়গা পুরোটাই video, নিচের অংশ নেই
            val lp = videoBox.layoutParams as FrameLayout.LayoutParams
            if (lp.height != h) { lp.height = h; videoBox.layoutParams = lp }
            belowBox.visibility = View.GONE
            fsBtn.setImageResource(R.drawable.ic_fullscreen)
            return
        }
        // Fullscreen portrait: video উপরে 16:9 + নিচে title/actions;
        // landscape: পুরো screen video। দুটোতেই চলে, ফোন ঘোরালেই বদলায়।
        val videoH = if (isLandscape) h else w * 9 / 16
        val lp = videoBox.layoutParams as FrameLayout.LayoutParams
        if (lp.height != videoH) { lp.height = videoH; videoBox.layoutParams = lp }
        val blp = belowBox.layoutParams as FrameLayout.LayoutParams
        blp.topMargin = videoH; belowBox.layoutParams = blp
        belowBox.visibility = if (isLandscape) View.GONE else View.VISIBLE
        fsBtn.setImageResource(
            if (isLandscape) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        @Suppress("DEPRECATION")
        activity.window.decorView.systemUiVisibility = if (isLandscape)
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        else View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(context, s, Toast.LENGTH_SHORT).show()

    private fun setControls(show: Boolean) {
        if (show) {
            controls.visibility = View.VISIBLE
            controls.alpha = 0f
            controls.animate().alpha(1f).setDuration(180).start()
            scheduleHide()
        } else {
            handler.removeCallbacks(hideRunnable)
            controls.animate().alpha(0f).setDuration(220)
                .withEndAction { controls.visibility = View.GONE }.start()
        }
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideRunnable)
        if (player?.isPlaying == true && controls.visibility == View.VISIBLE)
            handler.postDelayed(hideRunnable, 3000)
    }

    private fun refreshPlayIcon() {
        playBtn.setImageResource(
            if (player?.isPlaying == true) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun showSeekFeedback(forward: Boolean) {
        val w = videoBox.width; val h = videoBox.height
        seekFeedback.text = if (forward) "»\n+১০ সেকেন্ড" else "«\n-১০ সেকেন্ড"
        val lp = FrameLayout.LayoutParams(w / 2, h, if (forward) Gravity.END else Gravity.START)
        seekFeedback.layoutParams = lp
        seekFeedback.visibility = View.VISIBLE
        seekFeedback.alpha = 1f
        seekFeedback.animate().alpha(0f).setDuration(500).setStartDelay(250)
            .withEndAction { seekFeedback.visibility = View.GONE }.start()
    }

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }

    private fun updateTimeLabel(pos: Long, dur: Long) {
        timeText.text =
            if (showRemaining) "${fmt(pos)} / -${fmt(dur - pos)}" else "${fmt(pos)} / ${fmt(dur)}"
    }

    private fun updateProgress() {
        val p = player ?: return
        if (p.duration > 0 && p.isPlaying && ++saveCounter >= 20) {
            saveCounter = 0
            VideoStore.savePosition(context, videoId, p.currentPosition, p.duration)
            refreshCompleted()
        }
        if (p.duration > 0) {
            if (!seeking) {
                seek.progress = (p.currentPosition * 1000 / p.duration).toInt()
                seek.secondaryProgress = (p.bufferedPosition * 1000 / p.duration).toInt()
                updateTimeLabel(p.currentPosition, p.duration)
            }
        }
    }

    private fun toggleFullscreen() { onFullscreenToggle?.invoke() }

    // ---------- YouTube-style bottom sheet popup ----------
    private fun sheet(build: (LinearLayout, Dialog) -> Unit) {
        handler.removeCallbacks(hideRunnable)
        val dialog = Dialog(context, R.style.BottomSheetDialog)
        val container = LinearLayout(context); container.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.setColor(Color.parseColor("#212121"))
        bg.cornerRadii = floatArrayOf(
            dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(),
            0f, 0f, 0f, 0f)
        container.background = bg
        container.setPadding(0, dp(10), 0, dp(18))
        // Drag handle
        val handle = View(context)
        val hb = GradientDrawable(); hb.cornerRadius = dp(2).toFloat()
        hb.setColor(Color.parseColor("#666666")); handle.background = hb
        handle.layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(10)
        }
        container.addView(handle)
        build(container, dialog)
        val scroll = ScrollView(context)
        scroll.addView(container)
        dialog.setContentView(scroll)
        dialog.setOnDismissListener { scheduleHide() }
        dialog.show()
        dialog.window?.let { win ->
            win.setLayout(-1, -2)
            win.setGravity(Gravity.BOTTOM)
            win.setBackgroundDrawableResource(android.R.color.transparent)
        }
    }

    private fun sheetTitle(parent: LinearLayout, text: String) {
        val t = TextView(context); t.text = text
        t.setTextColor(Color.WHITE); t.textSize = 16f
        t.typeface = Typeface.DEFAULT_BOLD
        t.setPadding(dp(20), dp(6), dp(20), dp(10))
        parent.addView(t)
    }

    /** Settings row: icon + label + value + chevron (YouTube style) */
    private fun sheetRow(
        parent: LinearLayout, iconRes: Int, label: String, value: String,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(context); row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(20), 0, dp(12), 0)
        row.layoutParams = LinearLayout.LayoutParams(-1, dp(56))
        row.isClickable = true
        val ta = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        row.background = ta.getDrawable(0); ta.recycle()
        val icon = ImageView(context); icon.setImageResource(iconRes)
        icon.layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        row.addView(icon)
        val lab = TextView(context); lab.text = label
        lab.setTextColor(Color.WHITE); lab.textSize = 15f
        lab.setPadding(dp(18), 0, dp(8), 0)
        lab.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        row.addView(lab)
        val valText = TextView(context); valText.text = value
        valText.setTextColor(Color.parseColor("#AAAAAA")); valText.textSize = 14f
        row.addView(valText)
        val chev = ImageView(context); chev.setImageResource(R.drawable.ic_chevron_right)
        chev.alpha = 0.7f
        chev.layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        row.addView(chev)
        row.setOnClickListener { onClick() }
        parent.addView(row)
    }

    /** Quality / speed row: check mark + label (YouTube style) */
    private fun sheetChoiceRow(
        parent: LinearLayout, label: String, selected: Boolean, onClick: () -> Unit
    ) {
        val row = LinearLayout(context); row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(20), 0, dp(20), 0)
        row.layoutParams = LinearLayout.LayoutParams(-1, dp(52))
        row.isClickable = true
        val ta = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        row.background = ta.getDrawable(0); ta.recycle()
        val check = ImageView(context); check.setImageResource(R.drawable.ic_check)
        check.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        check.layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        row.addView(check)
        val lab = TextView(context); lab.text = label
        lab.setTextColor(Color.WHITE); lab.textSize = 15f
        if (selected) lab.typeface = Typeface.DEFAULT_BOLD
        lab.setPadding(dp(18), 0, 0, 0)
        row.addView(lab)
        row.setOnClickListener { onClick() }
        parent.addView(row)
    }

    private fun speedLabel(s: Float): String =
        if (s == s.toInt().toFloat()) "${s.toInt()}.0x" else "${s}x"

    // ---------- Quetta-style right side panel ----------
    private val green = Color.parseColor("#22C55E")

    private fun sidePanel(
        title: String, onBack: (() -> Unit)? = null,
        build: (LinearLayout, Dialog) -> Unit
    ) {
        handler.removeCallbacks(hideRunnable)
        val dialog = Dialog(context, R.style.SidePanelDialog)
        val container = LinearLayout(context); container.orientation = LinearLayout.VERTICAL
        // Quetta-র মতো হালকা স্বচ্ছ গাঢ় panel, video পেছনে দেখা যায়
        container.setBackgroundColor(Color.argb(232, 18, 18, 18))
        container.setPadding(dp(8), dp(10), dp(8), dp(18))
        // Header: back arrow + title
        val header = LinearLayout(context); header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        val back = ImageButton(context)
        back.setImageResource(R.drawable.ic_arrow_back)
        back.setBackgroundColor(Color.TRANSPARENT)
        back.setPadding(dp(10), dp(10), dp(10), dp(10))
        back.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        back.setOnClickListener { dialog.dismiss(); onBack?.invoke() }
        header.addView(back)
        val t = TextView(context); t.text = title
        t.setTextColor(Color.WHITE); t.textSize = 17f
        t.gravity = Gravity.CENTER
        t.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        header.addView(t)
        val spacer = View(context)
        spacer.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        header.addView(spacer)
        container.addView(header)
        build(container, dialog)
        val scroll = ScrollView(context)
        scroll.addView(container)
        dialog.setContentView(scroll)
        dialog.setOnDismissListener { scheduleHide() }
        dialog.show()
        dialog.window?.let { win ->
            val w = context.resources.displayMetrics.widthPixels
            val panelW = if (isFullscreen && isLandscape)
                             (w * 0.40).toInt().coerceAtLeast(dp(320))
                         else (w * 0.86).toInt()
            win.setLayout(panelW, -1)
            win.setGravity(Gravity.END)
            win.setBackgroundDrawableResource(android.R.color.transparent)
        }
    }

    /** Quetta chip: গোল pill, selected হলে app-এর সবুজ (লাল নয়) */
    private fun chip(label: String, selected: Boolean, onClick: () -> Unit): TextView {
        val tv = TextView(context); tv.text = label
        tv.textSize = 13f; tv.gravity = Gravity.CENTER
        tv.setPadding(dp(14), dp(7), dp(14), dp(7))
        tv.isClickable = true
        styleChip(tv, selected)
        tv.setOnClickListener { onClick() }
        return tv
    }

    private fun styleChip(tv: TextView, selected: Boolean) {
        val bg = GradientDrawable(); bg.cornerRadius = dp(16).toFloat()
        if (selected) {
            bg.setColor(Color.argb(51, 34, 197, 94))
            bg.setStroke(dp(1), green)
            tv.setTextColor(green); tv.typeface = Typeface.DEFAULT_BOLD
        } else {
            bg.setColor(Color.argb(38, 255, 255, 255))
            tv.setTextColor(Color.WHITE); tv.typeface = Typeface.DEFAULT
        }
        tv.background = bg
    }

    private fun panelRow(
        parent: LinearLayout, iconRes: Int, label: String, value: String,
        onClick: () -> Unit
    ) = sheetRow(parent, iconRes, label, value, onClick)

    private fun showSettings() {
        sidePanel("MedAtlas Player") { container, dialog ->
            // Quality: icon + label + chips row (শুধু server-এ থাকা quality)
            val qRow = LinearLayout(context); qRow.orientation = LinearLayout.HORIZONTAL
            qRow.gravity = Gravity.CENTER_VERTICAL
            qRow.setPadding(dp(20), dp(10), dp(8), dp(10))
            val qIcon = ImageView(context); qIcon.setImageResource(R.drawable.ic_hd)
            qIcon.layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            qRow.addView(qIcon)
            val qLab = TextView(context); qLab.text = "Quality"
            qLab.setTextColor(Color.WHITE); qLab.textSize = 15f
            qLab.setPadding(dp(18), 0, dp(10), 0)
            qRow.addView(qLab)
            val chipScroll = HorizontalScrollView(context)
            chipScroll.isHorizontalScrollBarEnabled = false
            chipScroll.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            val chipBox = LinearLayout(context); chipBox.orientation = LinearLayout.HORIZONTAL
            if (qualities.isEmpty()) {
                val tv = TextView(context); tv.text = "…"
                tv.setTextColor(Color.parseColor("#AAAAAA")); tv.textSize = 14f
                chipBox.addView(tv)
            } else qualities.forEach { q ->
                val c = chip(q.label, q == currentQuality) {
                    dialog.dismiss(); play(q, keepPosition = true)
                }
                c.layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                    marginEnd = dp(8)
                }
                chipBox.addView(c)
            }
            chipScroll.addView(chipBox)
            qRow.addView(chipScroll)
            container.addView(qRow)

            panelRow(container, R.drawable.ic_speed, "Playback Speed",
                speedLabel(speed)) {
                dialog.dismiss(); showSpeed()
            }
        }
    }

    private fun showSpeed() {
        // Quetta-র মতো: Custom card-এ - slider +, নিচে preset chips
        sidePanel("Playback Speed", onBack = { showSettings() }) { container, dialog ->
            val card = LinearLayout(context); card.orientation = LinearLayout.VERTICAL
            val cardBg = GradientDrawable(); cardBg.cornerRadius = dp(14).toFloat()
            cardBg.setColor(Color.argb(38, 255, 255, 255))
            card.background = cardBg
            card.setPadding(dp(16), dp(14), dp(16), dp(12))
            card.layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(12), dp(12), dp(12), dp(16))
            }
            val topRow = LinearLayout(context); topRow.orientation = LinearLayout.HORIZONTAL
            val custom = TextView(context); custom.text = "Custom"
            custom.setTextColor(Color.WHITE); custom.textSize = 15f
            custom.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            topRow.addView(custom)
            val value = TextView(context)
            value.setTextColor(Color.WHITE); value.textSize = 15f
            value.typeface = Typeface.DEFAULT_BOLD
            value.text = "%.2fx".format(speed)
            topRow.addView(value)
            card.addView(topRow)

            // 0.25x .. 4.00x, ধাপ 0.05x
            val slider = SeekBar(context)
            slider.max = 75
            slider.progress = ((speed - 0.25f) / 0.05f).toInt().coerceIn(0, 75)
            slider.progressDrawable = context.getDrawable(R.drawable.seek_progress)
            slider.thumb = context.getDrawable(R.drawable.seek_thumb)
            slider.splitTrack = false
            slider.setPadding(dp(8), dp(12), dp(8), dp(8))
            slider.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)

            val presets = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f)
            val presetChips = mutableListOf<Pair<Float, TextView>>()

            fun applySpeed(v: Float) {
                speed = ((v * 20).toInt() / 20f).coerceIn(0.25f, 4f)
                value.text = "%.2fx".format(speed)
                player?.playbackParameters = PlaybackParameters(speed)
                slider.progress = ((speed - 0.25f) / 0.05f).toInt().coerceIn(0, 75)
                presetChips.forEach { (p, c) -> styleChip(c, p == speed) }
            }
            slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, prog: Int, fromUser: Boolean) {
                    if (fromUser) applySpeed(0.25f + prog * 0.05f)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })

            fun stepButton(iconRes: Int, delta: Float): ImageButton {
                val b = ImageButton(context)
                b.setImageResource(iconRes)
                b.setBackgroundColor(Color.TRANSPARENT)
                b.setPadding(dp(8), dp(8), dp(8), dp(8))
                b.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                b.setOnClickListener { applySpeed(speed + delta) }
                return b
            }
            val sliderRow = LinearLayout(context); sliderRow.orientation = LinearLayout.HORIZONTAL
            sliderRow.gravity = Gravity.CENTER_VERTICAL
            sliderRow.addView(stepButton(R.drawable.ic_remove, -0.05f))
            sliderRow.addView(slider)
            sliderRow.addView(stepButton(R.drawable.ic_add, 0.05f))
            card.addView(sliderRow)

            val labels = LinearLayout(context); labels.orientation = LinearLayout.HORIZONTAL
            labels.setPadding(dp(40), 0, dp(40), 0)
            val lo = TextView(context); lo.text = "0.25x"
            lo.setTextColor(Color.parseColor("#AAAAAA")); lo.textSize = 12f
            lo.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            labels.addView(lo)
            val hi = TextView(context); hi.text = "4.0x"
            hi.setTextColor(Color.parseColor("#AAAAAA")); hi.textSize = 12f
            hi.gravity = Gravity.END
            labels.addView(hi)
            card.addView(labels)
            container.addView(card)

            // Preset chips (0.5x – 4.0x), selected সবুজ
            var chipRow: LinearLayout? = null
            presets.forEachIndexed { i, preset ->
                if (i % 4 == 0) {
                    chipRow = LinearLayout(context)
                    chipRow!!.orientation = LinearLayout.HORIZONTAL
                    chipRow!!.setPadding(dp(12), 0, dp(12), dp(10))
                    container.addView(chipRow)
                }
                val c = chip("%.2fx".format(preset), preset == speed) {
                    applySpeed(preset)
                }
                c.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginEnd = if (i % 4 == 3) 0 else dp(8)
                }
                presetChips.add(preset to c)
                chipRow!!.addView(c)
            }
        }
    }

    // ---------- Stream loading (preload cache থাকলে সাথে সাথে) ----------
    private fun load(keepPosition: Boolean) {
        val forId = videoId
        val cached = StreamCache.get(videoId)
        if (cached != null) {
            onStreams(cached, keepPosition)
            return
        }
        spinner.visibility = View.VISIBLE
        Thread {
            try {
                val result = StreamCache.fetch(forId)
                activity.runOnUiThread {
                    if (videoId == forId) onStreams(result, keepPosition)
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    if (videoId != forId) return@runOnUiThread
                    spinner.visibility = View.GONE
                    status.visibility = View.VISIBLE
                    status.text = "নিজের player-এ ভিডিওটা চালানো গেল না।\n" +
                        "${e.message ?: e.javaClass.simpleName}\n\n" +
                        "✕ চাপলে player বন্ধ হবে।"
                }
            }
        }.start()
    }

    private fun onStreams(result: CachedStreams, keepPosition: Boolean) {
        qualities = result.qualities
        if (titleText.text.isNullOrBlank() && result.title.isNotBlank()) {
            titleText.text = result.title
            belowTitle.text = result.title
        }
        status.visibility = View.GONE
        val start = currentQuality?.let { cur ->
            qualities.firstOrNull { it.height == cur.height }
        } ?: qualities.firstOrNull { it.height == 720 }
            ?: qualities.filter { it.height <= 720 }.maxByOrNull { it.height }
            ?: qualities.last()
        play(start, keepPosition)
    }

    private fun play(q: Quality, keepPosition: Boolean) {
        val p = player ?: return
        currentQuality = q
        val pos = if (keepPosition) p.currentPosition
            else VideoStore.resumePosition(context, videoId)
        val wasPlaying = if (keepPosition) p.playWhenReady else true
        val factory = DefaultHttpDataSource.Factory()
            .setUserAgent(OkDownloader.UA).setAllowCrossProtocolRedirects(true)
        val vs = ProgressiveMediaSource.Factory(factory)
            .createMediaSource(MediaItem.fromUri(Uri.parse(q.videoUrl)))
        val src = if (q.audioUrl != null) MergingMediaSource(
            vs, ProgressiveMediaSource.Factory(factory)
                .createMediaSource(MediaItem.fromUri(Uri.parse(q.audioUrl))))
        else vs
        // start position সহ set: quality বদল/resume-এ আলাদা seek loading নেই
        if (pos > 0) p.setMediaSource(src, pos) else p.setMediaSource(src)
        p.prepare()
        p.playbackParameters = PlaybackParameters(speed)
        p.playWhenReady = wasPlaying
        refreshPlayIcon(); refreshCompleted(); refreshBookmarks()
        // পরের class-এর stream আগেই তৈরি রাখা (autoplay/next instant)
        nextItem()?.let { StreamCache.preload(it.first) }
        scheduleHide()
    }

    private fun showGestureLabel(text: String) {
        gestureLabel.text = text; gestureLabel.visibility = View.VISIBLE
    }
    private fun hideGestureLabel() {
        handler.postDelayed({ gestureLabel.visibility = View.GONE }, 600)
    }

    private fun refreshCompleted() {
        if (!::completedText.isInitialized) return
        val done = VideoStore.isCompleted(context, videoId)
        completedText.text = "✓ সম্পন্ন"
        completedText.visibility = if (done) View.VISIBLE else View.GONE
    }

    private fun refreshBookmarks() {
        if (!::bookmarkBox.isInitialized) return
        bookmarkBox.removeAllViews()
        val list = VideoStore.bookmarks(context, videoId)
        if (list.isEmpty()) return
        val head = TextView(context); head.text = "Bookmarks"
        head.setTextColor(Color.WHITE); head.textSize = 15f
        head.typeface = Typeface.DEFAULT_BOLD
        bookmarkBox.addView(head)
        list.forEach { bm ->
            val row = TextView(context)
            row.text = "🔖 ${fmt(bm.posMs)}" + if (bm.note.isNotBlank()) "  ${bm.note}" else ""
            row.setTextColor(Color.parseColor("#E5E7EB")); row.textSize = 14f
            row.setPadding(dp(4), dp(10), dp(4), dp(10))
            row.isClickable = true
            row.setOnClickListener { player?.seekTo(bm.posMs); player?.play() }
            row.setOnLongClickListener {
                VideoStore.removeBookmark(context, videoId, bm.posMs)
                refreshBookmarks(); toast("Bookmark মুছে গেছে"); true
            }
            bookmarkBox.addView(row)
        }
        val hint = TextView(context); hint.text = "Tap = ওই জায়গায় যাওয়া · Long press = মোছা"
        hint.setTextColor(Color.parseColor("#888888")); hint.textSize = 11f
        bookmarkBox.addView(hint)
    }

    private fun addBookmarkDialog() {
        val p = player ?: return
        val pos = p.currentPosition
        sheet { container, dialog ->
            sheetTitle(container, "Bookmark · ${fmt(pos)}")
            val input = EditText(context)
            input.hint = "Note লিখুন (না লিখলেও চলবে)"
            input.setTextColor(Color.WHITE)
            input.setHintTextColor(Color.parseColor("#888888"))
            input.setPadding(dp(20), dp(10), dp(20), dp(10))
            container.addView(input)
            val save = TextView(context); save.text = "Save"
            save.setTextColor(Color.parseColor("#22C55E")); save.textSize = 16f
            save.typeface = Typeface.DEFAULT_BOLD
            save.gravity = Gravity.END
            save.setPadding(dp(20), dp(14), dp(20), dp(6))
            save.isClickable = true
            save.setOnClickListener {
                VideoStore.addBookmark(context, videoId, pos, input.text.toString().trim())
                dialog.dismiss(); refreshBookmarks(); toast("Bookmark save হয়েছে")
            }
            container.addView(save)
        }
    }

    private fun nextItem(): Pair<String,String>? {
        val idx = playlist.indexOfFirst { it.first == videoId }
        return if (idx >= 0 && idx + 1 < playlist.size) playlist[idx + 1] else null
    }

    private fun playNext(manual: Boolean) {
        val next = nextItem()
        if (next == null) { if (manual) toast("এরপর আর class নেই এই page-এ"); return }
        val p = player
        if (p != null && p.duration > 0)
            VideoStore.savePosition(context, videoId, p.currentPosition, p.duration)
        videoId = next.first
        currentQuality = null; qualities = emptyList(); retriedFresh = false
        if (next.second.isNotBlank()) {
            titleText.text = next.second; belowTitle.text = next.second
        }
        spinner.visibility = View.VISIBLE
        toast("পরের class চলছে…")
        load(keepPosition = false)
    }

    fun enterPip() {
        if (android.os.Build.VERSION.SDK_INT < 26) { toast("PiP এই ফোনে নেই"); return }
        try {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9)).build()
            activity.enterPictureInPictureMode(params)
        } catch (_: Exception) { toast("PiP চালু করা গেল না") }
    }

    /** Host activity থামলে (PiP ছাড়া) pause + position save। */
    fun onHostStop(inPip: Boolean) {
        val p = player
        if (p != null && p.duration > 0 && videoId.isNotBlank())
            VideoStore.savePosition(context, videoId, p.currentPosition, p.duration)
        if (!inPip) p?.pause()
    }
}
