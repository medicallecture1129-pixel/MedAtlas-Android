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
import android.widget.FrameLayout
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
 * Icon, popup (YouTube-style bottom sheet, dim background), play/pause circle;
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
    private lateinit var controls: FrameLayout
    private lateinit var playBtn: ImageView
    private lateinit var playCircle: FrameLayout
    private lateinit var fsBtn: ImageButton
    private lateinit var closeBtn: ImageButton
    private lateinit var timeText: TextView
    private lateinit var seek: SeekBar
    private lateinit var scrubBubble: TextView
    private lateinit var titleText: TextView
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
    private lateinit var gestureLabel: TextView
    private lateinit var gesturePill: LinearLayout
    private lateinit var gestureIcon: TextView
    private lateinit var gestureBar: ProgressBar
    private lateinit var gesturePct: TextView
    private lateinit var bottomBar: LinearLayout
    private lateinit var gearBtn: ImageButton
    private var autoQuality = true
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
                            showGesturePill(false, (b * 100).toInt())
                        } else {
                            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            val vol = (startVolume + frac * max).toInt().coerceIn(0, max)
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0)
                            showGesturePill(true, vol * 100 / max.coerceAtLeast(1))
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
        gesturePill = LinearLayout(context); gesturePill.orientation = LinearLayout.HORIZONTAL
        gesturePill.gravity = Gravity.CENTER_VERTICAL
        gesturePill.setPadding(dp(14), dp(8), dp(14), dp(8))
        val pillBg = GradientDrawable(); pillBg.cornerRadius = dp(20).toFloat()
        pillBg.setColor(Color.argb(185, 0, 0, 0)); gesturePill.background = pillBg
        gestureIcon = TextView(context); gestureIcon.setTextColor(Color.WHITE)
        gestureIcon.textSize = 15f; gesturePill.addView(gestureIcon)
        gestureBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
        gestureBar.max = 100
        gestureBar.progressTintList = ColorStateList.valueOf(Color.parseColor("#22C55E"))
        gestureBar.progressBackgroundTintList = ColorStateList.valueOf(Color.argb(90,255,255,255))
        gestureBar.layoutParams = LinearLayout.LayoutParams(dp(110), dp(4)).apply {
            marginStart = dp(10); marginEnd = dp(10) }
        gesturePill.addView(gestureBar)
        gesturePct = TextView(context); gesturePct.setTextColor(Color.WHITE)
        gesturePct.textSize = 14f; gesturePct.typeface = Typeface.DEFAULT_BOLD
        gesturePill.addView(gesturePct)
        gesturePill.visibility = View.GONE
        gesturePill.layoutParams = FrameLayout.LayoutParams(-2, -2,
            Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(18) }
        // controls-এর উপরে বসে যাতে fullscreen portrait-এও দেখা যায়; পরে add হয়
        post { addView(gesturePill) }

        // ---- Controls overlay ----
        // Root-এর child: inline-এ thumbnail-এর সমান, fullscreen portrait-এ
        // পুরো screen (title একদম উপরে, slider একদম নিচে, video মাঝখানে)।
        controls = FrameLayout(context)
        controls.layoutParams = FrameLayout.LayoutParams(-1, -1, Gravity.TOP)
        addView(controls)

        // Top gradient (YouTube style)
        val topGrad = View(context)
        topGrad.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.argb(220,0,0,0), Color.argb(170,0,0,0), Color.argb(120,0,0,0),
                Color.argb(80,0,0,0), Color.argb(48,0,0,0), Color.argb(24,0,0,0),
                Color.argb(10,0,0,0), Color.TRANSPARENT))
        topGrad.layoutParams = FrameLayout.LayoutParams(-1, dp(120), Gravity.TOP)
        controls.addView(topGrad)
        // Bottom gradient
        val botGrad = View(context)
        botGrad.background = GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(Color.argb(230,0,0,0), Color.argb(180,0,0,0), Color.argb(130,0,0,0),
                Color.argb(86,0,0,0), Color.argb(52,0,0,0), Color.argb(26,0,0,0),
                Color.argb(10,0,0,0), Color.TRANSPARENT))
        botGrad.layoutParams = FrameLayout.LayoutParams(-1, dp(130), Gravity.BOTTOM)
        controls.addView(botGrad)

        // Title top-left
        titleText = TextView(context); titleText.text = ""
        titleText.setTextColor(Color.WHITE); titleText.textSize = 15f
        titleText.maxLines = 1
        titleText.ellipsize = android.text.TextUtils.TruncateAt.END
        titleText.setShadowLayer(6f, 0f, 1f, Color.BLACK)
        titleText.setPadding(dp(16), dp(14), dp(104), dp(8))
        titleText.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.START)
        controls.addView(titleText)

        // Gear top-right (YouTube icon)
        val gear = ImageButton(context); gearBtn = gear
        gear.setImageResource(R.drawable.ic_settings)
        gear.setBackgroundColor(Color.TRANSPARENT)
        gear.setPadding(dp(12), dp(10), dp(12), dp(10))
        gear.layoutParams = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END)
        gear.setOnClickListener { showSettings() }
        controls.addView(gear)

        // Close (✕): inline player বন্ধ করে thumbnail-এ ফেরা
        closeBtn = ImageButton(context)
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
        val bottom = LinearLayout(context); bottom.orientation = LinearLayout.VERTICAL; bottomBar = bottom
        bottom.setPadding(dp(12), 0, dp(4), dp(8))
        bottom.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        val row = LinearLayout(context); row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        timeText = TextView(context); timeText.text = "0:00 / 0:00"
        timeText.setTextColor(Color.WHITE); timeText.textSize = 13f
        timeText.setShadowLayer(6f, 0f, 1f, Color.BLACK)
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
        seek.setPadding(dp(8), dp(8), dp(8), dp(12))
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
                            (x - scrubBubble.width / 2f).coerceIn(0f, (controls.width - scrubBubble.width).toFloat())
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



        // Portrait / landscape অনুযায়ী video area-র আকার
        addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            val w = r - l; val h = b - t
            if (w > 0 && h > 0 && (w != orr - ol || h != ob - ot)) applyLayout(w, h)
        }

        val loadControl = DefaultLoadControl.Builder()
            // সামনে অনেকটা buffer + পেছনে ৬০s রাখা: seek/quality বদলে loading কম
            .setBufferDurationsMs(30_000, 600_000, 1_200, 2_500)
            .setTargetBufferBytes(256 * 1024 * 1024)
            .setBackBuffer(120_000, true)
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
                        playNext()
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
        if (title.isNotBlank()) titleText.text = title
        if (same) { player?.play(); refreshPlayIcon(); scheduleHide(); return }
        currentQuality = null; qualities = emptyList(); retriedFresh = false; autoQuality = true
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
            if (fs) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        applyControlGaps()
        closeBtn.visibility = if (fs) View.GONE else View.VISIBLE
        scheduleHide()
    }

    fun setPipMode(pip: Boolean) {
        isPip = pip
        if (pip) {
            controls.visibility = View.GONE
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
        val vlp = videoBox.layoutParams as FrameLayout.LayoutParams
        val clp = controls.layoutParams as FrameLayout.LayoutParams
        if (!isFullscreen) {
            // Inline: thumbnail-এর জায়গা পুরোটাই video + controls, নিচের অংশ নেই
            vlp.height = h; vlp.gravity = Gravity.TOP; vlp.topMargin = 0
            videoBox.layoutParams = vlp
            clp.height = h; clp.gravity = Gravity.TOP; clp.topMargin = 0
            controls.layoutParams = clp
            fsBtn.setImageResource(R.drawable.ic_fullscreen)
            return
        }
        fsBtn.setImageResource(R.drawable.ic_fullscreen_exit)
        if (isLandscape) {
            // Landscape fullscreen: ratio ঠিক রেখে পুরো screen জুড়ে video,
            // controls-ও পুরো screen (title/gear উপরে, time/slider নিচে)
            vlp.height = h; vlp.gravity = Gravity.TOP; vlp.topMargin = 0
            videoBox.layoutParams = vlp
            clp.height = h; clp.gravity = Gravity.TOP; clp.topMargin = 0
            controls.layoutParams = clp
        } else {
            // Portrait fullscreen (YouTube style): video screen-এর মাঝখানে,
            // title top-left, gear top-right, slider একদম নিচে,
            // slider-এর উপরে বামে time, ডানে fullscreen-exit।
            val videoH = w * 9 / 16
            vlp.height = videoH; vlp.gravity = Gravity.TOP
            vlp.topMargin = (h - videoH) / 2
            videoBox.layoutParams = vlp
            clp.height = h; clp.gravity = Gravity.TOP; clp.topMargin = 0
            controls.layoutParams = clp
            controls.bringToFront()
        }
        applyControlGaps()
        @Suppress("DEPRECATION")
        activity.window.decorView.systemUiVisibility = if (isLandscape)
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        else View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    private fun applyControlGaps() {
        // Demo অনুযায়ী: fullscreen-এ title/gear উপরে gap দিয়ে,
        // time/fullscreen/slider নিচে gap দিয়ে (thumb ঢাকা পড়ে না)।
        val topGap = if (isFullscreen) dp(22) else dp(2)
        val botGap = if (isFullscreen) dp(26) else dp(8)
        titleText.setPadding(dp(16), dp(14) + topGap, dp(104), dp(8))
        (gearBtn.layoutParams as FrameLayout.LayoutParams).topMargin = topGap
        gearBtn.layoutParams = gearBtn.layoutParams
        (closeBtn.layoutParams as FrameLayout.LayoutParams).topMargin = topGap
        closeBtn.layoutParams = closeBtn.layoutParams
        bottomBar.setPadding(dp(12), 0, dp(4), botGap)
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
        // Dash bar ধরে নিচে টানলে popup চলে যাবে (অল্প টানলে ফিরে আসে)
        var dragStartY = 0f
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dragStartY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (e.rawY - dragStartY).coerceAtLeast(0f)
                    container.translationY = dy; true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (container.translationY > dp(70)) dialog.dismiss()
                    else container.animate().translationY(0f).setDuration(180).start()
                    true
                }
                else -> false
            }
        }
        build(container, dialog)
        val scroll = ScrollView(context)
        scroll.addView(container)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setContentView(scroll)
        dialog.setOnDismissListener { scheduleHide() }
        dialog.show()
        dialog.window?.let { win ->
            win.setLayout(-1, -2)
            win.setGravity(Gravity.BOTTOM)
            win.setBackgroundDrawableResource(android.R.color.transparent)
        }
    }

    private fun sheetTitle(parent: LinearLayout, text: String,
                           dialog: Dialog? = null, onBack: (() -> Unit)? = null) {
        val row = LinearLayout(context); row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(8), dp(2), dp(8), dp(8))
        if (onBack != null) {
            val back = ImageButton(context)
            back.setImageResource(R.drawable.ic_arrow_back)
            back.setBackgroundColor(Color.TRANSPARENT)
            back.setPadding(dp(10), dp(8), dp(10), dp(8))
            back.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            back.setOnClickListener { onBack() }
            row.addView(back)
        }
        val t = TextView(context); t.text = text
        t.setTextColor(Color.WHITE); t.textSize = 16f
        t.typeface = Typeface.DEFAULT_BOLD
        // Settings title icon-এর লাইনে (20dp), sub-view title লেখার column-এ
        t.setPadding(if (onBack != null) dp(6) else dp(12), 0, 0, 0)
        t.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        row.addView(t)
        if (dialog != null) {
            val x = ImageButton(context)
            x.setImageResource(R.drawable.ic_close)
            x.setBackgroundColor(Color.TRANSPARENT)
            x.setPadding(dp(10), dp(8), dp(10), dp(8))
            x.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            x.setOnClickListener { dialog.dismiss() }
            row.addView(x)
        }
        parent.addView(row)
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

    // ---------- YouTube-style settings popup (dim background bottom sheet) ----------
    private val green = Color.parseColor("#22C55E")

    /** Preset chip: গোল pill, selected হলে app-এর সবুজ */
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
            bg.setColor(green)
            tv.setTextColor(Color.BLACK); tv.typeface = Typeface.DEFAULT_BOLD
        } else {
            bg.setColor(Color.TRANSPARENT)
            bg.setStroke(dp(1), Color.parseColor("#555555"))
            tv.setTextColor(Color.WHITE); tv.typeface = Typeface.DEFAULT
        }
        tv.background = bg
    }

    /** Gear: YouTube-এর মতো popup — Quality ও Playback speed, দুটো row */
    private fun showSettings() {
        sheet { container, dialog ->
            sheetTitle(container, "Settings", dialog)
            sheetRow(container, R.drawable.ic_hd, "Quality",
                if (autoQuality) "Auto · ${currentQuality?.label ?: "…"}"
                else currentQuality?.label ?: "…") {
                dialog.dismiss(); showQuality()
            }
            sheetRow(container, R.drawable.ic_speed, "Playback speed",
                speedLabel(speed)) {
                dialog.dismiss(); showSpeed()
            }
            val dl = DownloadManager.find(context, videoId)
            val act = DownloadManager.activeFor(videoId)
            sheetRow(container, R.drawable.ic_download, "Download",
                when {
                    act != null -> "${act.percent}%"
                    dl != null -> "✓ ${dl.height}p"
                    else -> ""
                }) {
                dialog.dismiss()
                if (dl != null || act != null) showDownloads() else showDownloadQuality()
            }
        }
    }

    /** Download-এর quality বাছাই (server-এ থাকা quality গুলোই) */
    private fun showDownloadQuality() {
        sheet { container, dialog ->
            sheetTitle(container, "Download quality", dialog) { dialog.dismiss(); showSettings() }
            if (qualities.isEmpty()) {
                val tv = TextView(context); tv.text = "ভিডিও লোড হচ্ছে…"
                tv.setTextColor(Color.parseColor("#AAAAAA")); tv.textSize = 14f
                tv.setPadding(dp(20), dp(6), dp(20), dp(12))
                container.addView(tv)
            } else qualities.forEach { q ->
                val label = if (q.height >= 720) "${q.label}  HD" else q.label
                sheetChoiceRow(container, label, q == currentQuality) {
                    dialog.dismiss()
                    toast("Download শুরু হয়েছে")
                    DownloadManager.start(context, videoId,
                        titleText.text?.toString() ?: "", q) { ok, msg ->
                        activity.runOnUiThread { toast(msg) }
                    }
                }
            }
        }
    }

    /** Downloaded list: progress, offline play, delete */
    private fun showDownloads() {
        sheet { container, dialog ->
            sheetTitle(container, "Downloads", dialog) { dialog.dismiss(); showSettings() }
            val body = LinearLayout(context); body.orientation = LinearLayout.VERTICAL
            container.addView(body)
            fun render() {
                body.removeAllViews()
                val actives = DownloadManager.activeList()
                val done = DownloadManager.list(context)
                if (actives.isEmpty() && done.isEmpty()) {
                    val tv = TextView(context)
                    tv.text = "কোনো download নেই।\nGear → Download থেকে নামালে offline দেখা যাবে।"
                    tv.setTextColor(Color.parseColor("#AAAAAA")); tv.textSize = 14f
                    tv.setPadding(dp(20), dp(6), dp(20), dp(14))
                    body.addView(tv)
                }
                actives.forEach { job ->
                    val row = LinearLayout(context); row.orientation = LinearLayout.VERTICAL
                    row.setPadding(dp(20), dp(8), dp(20), dp(8))
                    val t = TextView(context)
                    t.text = "${job.title.ifBlank { job.videoId }}  •  ${job.height}p  •  ${job.percent}%"
                    t.setTextColor(Color.WHITE); t.textSize = 14f
                    row.addView(t)
                    val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
                    bar.max = 100; bar.progress = job.percent
                    bar.progressTintList = ColorStateList.valueOf(green)
                    row.addView(bar)
                    val cancel = TextView(context); cancel.text = "বন্ধ করো"
                    cancel.setTextColor(green); cancel.textSize = 13f
                    cancel.setPadding(0, dp(6), 0, 0); cancel.isClickable = true
                    cancel.setOnClickListener { DownloadManager.cancel(job.videoId) }
                    row.addView(cancel)
                    body.addView(row)
                }
                done.forEach { d ->
                    val row = LinearLayout(context); row.orientation = LinearLayout.HORIZONTAL
                    row.gravity = Gravity.CENTER_VERTICAL
                    row.setPadding(dp(20), dp(10), dp(8), dp(10))
                    row.isClickable = true
                    val ta = context.obtainStyledAttributes(
                        intArrayOf(android.R.attr.selectableItemBackground))
                    row.background = ta.getDrawable(0); ta.recycle()
                    val texts = LinearLayout(context); texts.orientation = LinearLayout.VERTICAL
                    texts.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    val t = TextView(context)
                    t.text = d.title.ifBlank { d.videoId }
                    t.setTextColor(Color.WHITE); t.textSize = 14f
                    t.maxLines = 2
                    texts.addView(t)
                    val sub = TextView(context)
                    sub.text = "${d.height}p  •  ${"%.0f".format(d.sizeBytes / 1048576.0)} MB  •  offline"
                    sub.setTextColor(Color.parseColor("#AAAAAA")); sub.textSize = 12f
                    texts.addView(sub)
                    row.addView(texts)
                    val del = ImageButton(context)
                    del.setImageResource(R.drawable.ic_delete)
                    del.setBackgroundColor(Color.TRANSPARENT)
                    del.setPadding(dp(10), dp(10), dp(10), dp(10))
                    del.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                    del.setOnClickListener {
                        DownloadManager.delete(context, d.videoId)
                        toast("Download মুছে ফেলা হয়েছে")
                    }
                    row.addView(del)
                    row.setOnClickListener {
                        dialog.dismiss()
                        // offline play: এই video-ই চালু, load() local file ধরবে
                        videoId = d.videoId
                        if (d.title.isNotBlank()) titleText.text = d.title
                        currentQuality = null; qualities = emptyList(); retriedFresh = false
                        spinner.visibility = View.VISIBLE
                        load(keepPosition = false)
                    }
                    body.addView(row)
                }
            }
            render()
            val listener: () -> Unit = { render() }
            DownloadManager.addListener(listener)
            dialog.setOnDismissListener {
                DownloadManager.removeListener(listener); scheduleHide()
            }
        }
    }

    /** Quality: server-এ সত্যি থাকা সব quality-র list, check mark সহ */
    private fun showQuality() {
        sheet { container, dialog ->
            sheetTitle(container, "Quality", dialog) { dialog.dismiss(); showSettings() }
            if (qualities.isEmpty()) {
                val tv = TextView(context); tv.text = "ভিডিও লোড হচ্ছে…"
                tv.setTextColor(Color.parseColor("#AAAAAA")); tv.textSize = 14f
                tv.setPadding(dp(20), dp(6), dp(20), dp(12))
                container.addView(tv)
            } else {
                // Auto সবার উপরে; তারপর শুধু server-এ সত্যি থাকা quality গুলো
                sheetChoiceRow(container, "Auto", autoQuality) {
                    dialog.dismiss(); autoQuality = true
                    val best = qualities.firstOrNull { it.height == 720 }
                        ?: qualities.filter { it.height <= 720 }.maxByOrNull { it.height }
                        ?: qualities.last()
                    if (best != currentQuality) play(best, keepPosition = true)
                }
                qualities.forEach { q ->
                    val label = if (q.height >= 720) "${q.label}  HD" else q.label
                    sheetChoiceRow(container, label, !autoQuality && q == currentQuality) {
                        dialog.dismiss(); autoQuality = false; play(q, keepPosition = true)
                    }
                }
            }
        }
    }

    /** Playback speed: slider + −/+ button + preset chips (YouTube style) */
    private fun showSpeed() {
        sheet { container, dialog ->
            sheetTitle(container, "Playback speed", dialog) { dialog.dismiss(); showSettings() }
            val value = TextView(context)
            value.setTextColor(Color.WHITE); value.textSize = 34f
            value.typeface = Typeface.DEFAULT_BOLD
            value.gravity = Gravity.CENTER
            value.text = "%.2fx".format(speed)
            value.setPadding(0, dp(4), 0, dp(6))
            container.addView(value)

            // 0.25x .. 4.00x, ধাপ 0.05x
            val slider = SeekBar(context)
            slider.max = 75
            slider.progress = ((speed - 0.25f) / 0.05f).toInt().coerceIn(0, 75)
            slider.progressDrawable = context.getDrawable(R.drawable.seek_progress)
            slider.thumb = context.getDrawable(R.drawable.seek_thumb)
            slider.splitTrack = false
            slider.setPadding(dp(8), dp(12), dp(8), dp(8))
            slider.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)

            val presets = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f,
                2.25f, 2.5f, 2.75f, 3f, 3.25f, 3.5f, 3.75f, 4f)
            val presetChips = mutableListOf<Pair<Float, TextView>>()

            fun applySpeed(v: Float) {
                speed = ((v * 20).toInt() / 20f).coerceIn(0.25f, 4f)
                value.text = "%.2fx".format(speed)
                player?.playbackParameters = PlaybackParameters(speed)
                slider.progress = ((speed - 0.25f) / 0.05f).toInt().coerceIn(0, 75)
                presetChips.forEach { (pr, c) -> styleChip(c, pr == speed) }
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
                b.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                b.setOnClickListener { applySpeed(speed + delta) }
                return b
            }
            val sliderRow = LinearLayout(context); sliderRow.orientation = LinearLayout.HORIZONTAL
            sliderRow.gravity = Gravity.CENTER_VERTICAL
            sliderRow.setPadding(dp(12), 0, dp(12), 0)
            sliderRow.addView(stepButton(R.drawable.ic_remove, -0.05f))
            sliderRow.addView(slider)
            sliderRow.addView(stepButton(R.drawable.ic_add, 0.05f))
            container.addView(sliderRow)


            // Preset chips: উপরের লাইনে 0.25x–2x, নিচের লাইনে 2.25x–4x (ছোট বাটন)
            var chipRow: LinearLayout? = null
            presets.forEachIndexed { i, preset ->
                if (i % 8 == 0) {
                    chipRow = LinearLayout(context)
                    chipRow!!.orientation = LinearLayout.HORIZONTAL
                    chipRow!!.setPadding(dp(12), dp(2), dp(12), dp(8))
                    container.addView(chipRow)
                }
                val c = chip(if (preset == 1f) "Normal" else speedLabel(preset),
                    preset == speed) { applySpeed(preset) }
                c.textSize = 11f
                c.setPadding(dp(2), dp(6), dp(2), dp(6))
                c.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginEnd = if (i % 8 == 7) 0 else dp(4)
                }
                presetChips.add(preset to c)
                chipRow!!.addView(c)
            }
        }
    }

    // ---------- Stream loading (preload cache থাকলে সাথে সাথে) ----------
    private fun load(keepPosition: Boolean) {
        // Download করা থাকলে offline local file-ই চলবে (internet লাগবে না)
        DownloadManager.find(context, videoId)?.let { playLocal(it, keepPosition); return }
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
        refreshPlayIcon()
        // পরের class-এর stream আগেই তৈরি রাখা (autoplay/next instant)
        nextItem()?.let { StreamCache.preload(it.first) }
        scheduleHide()
    }

    /** Downloaded video offline play (private storage-এর file থেকে) */
    private fun playLocal(d: DownloadedVideo, keepPosition: Boolean) {
        val p = player ?: return
        qualities = listOf(Quality("${d.height}p", d.height, "", null))
        currentQuality = qualities.first()
        if (titleText.text.isNullOrBlank() && d.title.isNotBlank())
            titleText.text = d.title
        status.visibility = View.GONE
        spinner.visibility = View.GONE
        val pos = if (keepPosition) p.currentPosition
            else VideoStore.resumePosition(context, videoId)
        val factory = ProgressiveMediaSource.Factory(
            androidx.media3.datasource.DefaultDataSource.Factory(context))
        val vs = factory.createMediaSource(
            MediaItem.fromUri(Uri.fromFile(d.videoFile)))
        val src = if (d.hasAudio) MergingMediaSource(vs,
            factory.createMediaSource(MediaItem.fromUri(Uri.fromFile(d.audioFile))))
        else vs
        if (pos > 0) p.setMediaSource(src, pos) else p.setMediaSource(src)
        p.prepare()
        p.playbackParameters = PlaybackParameters(speed)
        p.playWhenReady = true
        refreshPlayIcon()
        scheduleHide()
    }

    private fun showGesturePill(volume: Boolean, pct: Int) {
        gestureIcon.text = if (volume) "🔊" else "☀"
        gestureBar.progress = pct.coerceIn(0, 100)
        gesturePct.text = "${pct.coerceIn(0, 100)}%"
        gesturePill.visibility = View.VISIBLE
        // pill মাঝের play/pause বাটনের উপরে থাকে
        val lp = gesturePill.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            lp.topMargin = if (isFullscreen && !isLandscape) dp(84)
                else (height / 2 - dp(84)).coerceAtLeast(dp(12))
            gesturePill.layoutParams = lp
        }
        gesturePill.bringToFront()
    }
    private fun hideGestureLabel() {
        handler.postDelayed({ gesturePill.visibility = View.GONE }, 600)
    }

    private fun nextItem(): Pair<String,String>? {
        val idx = playlist.indexOfFirst { it.first == videoId }
        return if (idx >= 0 && idx + 1 < playlist.size) playlist[idx + 1] else null
    }

    private fun playNext() {
        val next = nextItem() ?: return
        val p = player
        if (p != null && p.duration > 0)
            VideoStore.savePosition(context, videoId, p.currentPosition, p.duration)
        videoId = next.first
        currentQuality = null; qualities = emptyList(); retriedFresh = false
        if (next.second.isNotBlank()) {
            titleText.text = next.second
        }
        spinner.visibility = View.VISIBLE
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
