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
import android.graphics.Canvas
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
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
 * Approved HTML demo (video-player)-এর হুবহু মাপ/রঙ/animation।
 * Testing phase-এ screenshot/screen-record block নেই।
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
    private lateinit var timeText: TextView
    private lateinit var seek: SeekBar
    private lateinit var scrubBubble: TextView
    private lateinit var titleText: TextView
    private lateinit var status: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var seekFeedback: LinearLayout
    private lateinit var bezelArrows: TextView
    private lateinit var bezelText: TextView
    private lateinit var topGrad: View
    private lateinit var botGrad: View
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
    private var displayedBufferedMs = 0L
    private lateinit var gesturePill: LinearLayout
    private lateinit var gestureIcon: ImageView
    private lateinit var gestureFill: View
    private lateinit var gestureThumb: View
    private lateinit var gesturePct: TextView
    private var bezelAccum = 0
    private var bezelSide: Boolean? = null
    private val hudHideRunnable = Runnable {
        gesturePill.animate().alpha(0f).translationY(dp(6).toFloat())
            .scaleX(0.96f).scaleY(0.96f).setDuration(160)
            .withEndAction { gesturePill.visibility = View.GONE }.start()
    }
    private lateinit var bottomBar: LinearLayout
    private lateinit var gearBtn: ImageButton
    private var autoQuality = true
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { if (player?.isPlaying == true) setControls(false) }
    private val tick = object : Runnable {
        override fun run() { updateProgress(); handler.postDelayed(this, 100) }
    }

    init {
        setBackgroundColor(Color.BLACK)
        // Inline: শুধু উপরের দুই corner গোল (16dp), নিচের দুই corner
        // একদম square — নিচে title bar-এর সাথে flush, কোনো ফাঁকা
        // ত্রিভুজের মতো অংশ থাকবে না (Abd-এর আঁকা ছবি 2026-12-20)।
        // Uniform roundRect outline নিচেও গোল করে দিত, তাই clip
        // dispatchDraw-তে top-only path দিয়ে করা হয়।
        clipToOutline = false


        // ---- Video area (portrait-এ উপরে 16:9, landscape-এ পুরো screen) ----
        videoBox = FrameLayout(context)
        videoBox.setBackgroundColor(Color.BLACK)
        videoBox.clipToOutline = false
        videoBox.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP)
        addView(videoBox)

        // TextureView (layout-এ surface_type): SurfaceView rounded clip মানে না,
        // TextureView মানে — তাই corner-এ video বাইরে বেরিয়ে থাকে না
        val pv = android.view.LayoutInflater.from(context)
            .inflate(R.layout.player_view, this, false) as PlayerView
        pv.layoutParams = FrameLayout.LayoutParams(-1, -1)
        pv.useController = false
        pv.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        pv.setShutterBackgroundColor(Color.BLACK)
        videoBox.addView(pv)

        // Gesture layer: single tap = controls show/hide, double tap = ±10s
        val gesture = View(context); gesture.layoutParams = FrameLayout.LayoutParams(-1, -1)
        videoBox.addView(gesture)
        var lastTapTime = 0L; var lastTapRight = false
        var downX = 0f; var downY = 0f; var swiping = false
        var startBrightness = 0.5f; var startVolumeFrac = 0f
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        gesture.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; swiping = false
                    val lp = activity.window.attributes
                    startBrightness = if (lp.screenBrightness < 0) 0.5f else lp.screenBrightness
                    val maxV = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    startVolumeFrac =
                        audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() /
                            maxV.coerceAtLeast(1)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = downY - e.y
                    if (!swiping && kotlin.math.abs(dy) > dp(14) &&
                        kotlin.math.abs(dy) > kotlin.math.abs(e.x - downX) * 1.15f) swiping = true
                    if (swiping) {
                        // Demo: full 0-100% = clamp(playerHeight*1.35, 260, 430)
                        val travel = (height * 1.35f).coerceIn(dp(260).toFloat(), dp(430).toFloat())
                        val frac = dy / travel
                        if (downX < v.width / 2) {
                            val b = (startBrightness + frac).coerceIn(0.01f, 1f)
                            val lp = activity.window.attributes; lp.screenBrightness = b
                            activity.window.attributes = lp
                            showGesturePill(false, (b * 100).toInt())
                        } else {
                            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            val level = (startVolumeFrac + frac).coerceIn(0f, 1f)
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC,
                                (level * max).toInt().coerceIn(0, max), 0)
                            showGesturePill(true, (level * 100).toInt())
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (swiping) { hideGestureLabel() }
                    else {
                        val now = System.currentTimeMillis()
                        val right = e.x > v.width / 2
                        if (now - lastTapTime < 320 && right == lastTapRight) {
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
                            lastTapTime = now; lastTapRight = right
                            handler.postDelayed({
                                if (lastTapTime == now) setControls(controls.visibility != View.VISIBLE)
                            }, 270)
                        }
                    }
                }
            }
            true
        }

        // Double-tap bezel (demo): 84dp round badge, side থেকে 9%, মাঝখানে
        seekFeedback = LinearLayout(context); seekFeedback.orientation = LinearLayout.VERTICAL
        seekFeedback.gravity = Gravity.CENTER
        val bezelBg = GradientDrawable(); bezelBg.shape = GradientDrawable.OVAL
        bezelBg.setColor(Color.argb(163, 0, 0, 0)); seekFeedback.background = bezelBg
        seekFeedback.elevation = dp(4).toFloat()
        bezelArrows = TextView(context); bezelArrows.setTextColor(Color.WHITE)
        bezelArrows.textSize = 19f; bezelArrows.gravity = Gravity.CENTER
        bezelArrows.includeFontPadding = false
        bezelText = TextView(context); bezelText.setTextColor(Color.WHITE)
        bezelText.textSize = 12.5f; bezelText.gravity = Gravity.CENTER
        bezelText.includeFontPadding = false
        seekFeedback.addView(bezelArrows); seekFeedback.addView(bezelText)
        seekFeedback.visibility = View.GONE
        seekFeedback.layoutParams = FrameLayout.LayoutParams(dp(84), dp(84),
            Gravity.CENTER_VERTICAL or Gravity.START)
        addView(seekFeedback)

        // Sound/brightness HUD pill (demo): centre button-এর উপরে,
        // icon 23 + track 118x4 + thumb 13 + % (15.5sp, min 45dp)
        gesturePill = LinearLayout(context); gesturePill.orientation = LinearLayout.HORIZONTAL
        gesturePill.gravity = Gravity.CENTER_VERTICAL
        gesturePill.setPadding(dp(15), dp(9), dp(15), dp(9))
        val pillBg = GradientDrawable(); pillBg.cornerRadius = dp(24).toFloat()
        pillBg.setColor(Color.argb(224, 10, 14, 12))
        pillBg.setStroke(dp(1), Color.argb(38, 255, 255, 255))
        gesturePill.background = pillBg
        gesturePill.elevation = dp(6).toFloat()
        gestureIcon = ImageView(context)
        gestureIcon.layoutParams = LinearLayout.LayoutParams(dp(23), dp(23))
        gesturePill.addView(gestureIcon)
        val hudTrack = FrameLayout(context)
        val trackBg = GradientDrawable(); trackBg.cornerRadius = dp(2).toFloat()
        trackBg.setColor(Color.argb(82, 255, 255, 255)); hudTrack.background = trackBg
        hudTrack.layoutParams = LinearLayout.LayoutParams(dp(118), dp(4)).apply {
            marginStart = dp(11); marginEnd = dp(11) }
        gestureFill = View(context)
        val fillBg = GradientDrawable(); fillBg.cornerRadius = dp(2).toFloat()
        fillBg.setColor(Color.parseColor("#22C55E")); gestureFill.background = fillBg
        gestureFill.layoutParams = FrameLayout.LayoutParams(0, -1, Gravity.START)
        hudTrack.addView(gestureFill)
        gestureThumb = View(context)
        val thumbBg = GradientDrawable(); thumbBg.shape = GradientDrawable.OVAL
        thumbBg.setColor(Color.parseColor("#22C55E")); gestureThumb.background = thumbBg
        gestureThumb.layoutParams = FrameLayout.LayoutParams(dp(13), dp(13),
            Gravity.CENTER_VERTICAL or Gravity.START)
        hudTrack.addView(gestureThumb)
        gesturePill.addView(hudTrack)
        gesturePct = TextView(context); gesturePct.setTextColor(Color.WHITE)
        gesturePct.textSize = 15.5f
        gesturePct.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gesturePct.gravity = Gravity.END
        gesturePct.minWidth = dp(45)
        gesturePill.addView(gesturePct)
        gesturePill.visibility = View.GONE
        gesturePill.layoutParams = FrameLayout.LayoutParams(-2, -2,
            Gravity.CENTER_HORIZONTAL or Gravity.TOP)
        addView(gesturePill)

        // ---- Controls overlay ----
        // Root-এর child: inline-এ thumbnail-এর সমান, fullscreen portrait-এ
        // পুরো screen (title একদম উপরে, slider একদম নিচে, video মাঝখানে)।
        controls = FrameLayout(context)
        controls.clipToOutline = false
        controls.layoutParams = FrameLayout.LayoutParams(-1, -1, Gravity.TOP)
        addView(controls)

        // Gradients (demo exact 11-stop ease-out, sampled evenly):
        // top .88->0 height min(150,46%), bottom .90->0 min(160,48%)
        topGrad = View(context)
        topGrad.background = smoothGradient(true)
        topGrad.layoutParams = FrameLayout.LayoutParams(-1, dp(150), Gravity.TOP)
        controls.addView(topGrad)
        botGrad = View(context)
        botGrad.background = smoothGradient(false)
        botGrad.layoutParams = FrameLayout.LayoutParams(-1, dp(160), Gravity.BOTTOM)
        controls.addView(botGrad)

        // Title top-left (demo: 16.5sp medium, bar padding 12/16/8, title pad-top 7)
        titleText = TextView(context); titleText.text = ""
        titleText.setTextColor(Color.WHITE); titleText.textSize = 16.5f
        titleText.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        titleText.maxLines = 1
        titleText.ellipsize = android.text.TextUtils.TruncateAt.END
        titleText.setShadowLayer(3f, 0f, 1f, Color.argb(235, 0, 0, 0))
        titleText.setPadding(dp(16), dp(19), dp(58), 0)
        titleText.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.START)
        controls.addView(titleText)

        // Gear top-right (demo: 42dp button, 24dp icon, radial backing)
        val gear = ImageButton(context); gearBtn = gear
        gear.setImageResource(R.drawable.ic_settings)
        gear.background = radialIconBg()
        gear.setPadding(dp(9), dp(9), dp(9), dp(9))
        gear.layoutParams = FrameLayout.LayoutParams(dp(42), dp(42),
            Gravity.TOP or Gravity.END).apply { topMargin = dp(12); marginEnd = dp(8) }
        gear.setOnClickListener { showSettings() }
        controls.addView(gear)
        // Demo-তে বাড়তি ✕ button নেই — back চাপলেই player বন্ধ হয়।

        // Centre play/pause (demo: 68dp, icon 36, radial .85/.74/.64 + halo)
        val halo = FrameLayout(context)
        val haloBg = GradientDrawable(); haloBg.shape = GradientDrawable.OVAL
        haloBg.gradientType = GradientDrawable.RADIAL_GRADIENT
        haloBg.colors = intArrayOf(Color.argb(128,0,0,0), Color.argb(82,0,0,0),
            Color.TRANSPARENT)
        haloBg.gradientRadius = dp(64).toFloat()
        halo.background = haloBg
        halo.layoutParams = FrameLayout.LayoutParams(dp(128), dp(128), Gravity.CENTER)
        controls.addView(halo)
        playCircle = FrameLayout(context)
        val circle = GradientDrawable(); circle.shape = GradientDrawable.OVAL
        circle.gradientType = GradientDrawable.RADIAL_GRADIENT
        circle.colors = intArrayOf(Color.argb(217,0,0,0), Color.argb(189,0,0,0),
            Color.argb(163,0,0,0))
        circle.gradientRadius = dp(34).toFloat()
        circle.setStroke(dp(1), Color.argb(36, 255, 255, 255))
        playCircle.background = circle
        playCircle.elevation = dp(4).toFloat()
        playCircle.layoutParams = FrameLayout.LayoutParams(dp(68), dp(68), Gravity.CENTER)
        playBtn = ImageView(context)
        playBtn.setImageResource(R.drawable.ic_play)
        playBtn.scaleType = ImageView.ScaleType.FIT_CENTER
        playBtn.layoutParams = FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER)
        playCircle.addView(playBtn)
        playCircle.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (p.isPlaying) p.pause() else p.play()
            // Demo press feedback: scale .93, 120ms
            playCircle.animate().scaleX(0.93f).scaleY(0.93f).setDuration(60)
                .withEndAction {
                    playCircle.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }.start()
            refreshPlayIcon(); scheduleHide()
        }
        controls.addView(playCircle)

        // Bottom bar (demo: bottom 14, padding L10 R8; time left, fullscreen right)
        val bottom = LinearLayout(context); bottom.orientation = LinearLayout.HORIZONTAL
        bottomBar = bottom
        bottom.gravity = Gravity.CENTER_VERTICAL
        bottom.setPadding(dp(10), 0, dp(8), 0)
        bottom.layoutParams = FrameLayout.LayoutParams(-1, dp(42), Gravity.BOTTOM)
            .apply { bottomMargin = dp(14) }
        timeText = TextView(context); timeText.text = "0:00 / 0:00"
        timeText.setTextColor(Color.WHITE); timeText.textSize = 13.5f
        timeText.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        timeText.setShadowLayer(3f, 0f, 1f, Color.argb(235, 0, 0, 0))
        timeText.setPadding(dp(8), dp(6), dp(8), dp(6))
        timeText.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        timeText.setOnClickListener { showRemaining = !showRemaining; updateProgress() }
        fsBtn = ImageButton(context)
        fsBtn.setImageResource(R.drawable.ic_fullscreen)
        fsBtn.background = radialIconBg()
        fsBtn.setPadding(dp(8), dp(8), dp(8), dp(8))
        fsBtn.layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        fsBtn.setOnClickListener { toggleFullscreen() }
        bottom.addView(timeText); bottom.addView(fsBtn)
        controls.addView(bottom)

        // Seek slider (demo exact): height 26, track 3dp at bottom 9
        // (centre 10.5 from bottom), scrubbing track 5dp/thumb 18.
        // SeekBar content centre = 26-5=21 -> paddingTop 5 puts centre at 15.5 from top.
        seek = SeekBar(context); seek.max = 1000
        seek.progressDrawable = context.getDrawable(R.drawable.seek_progress)
        seek.thumb = context.getDrawable(R.drawable.seek_thumb)
        seek.thumbOffset = 0
        seek.splitTrack = false
        seek.setPadding(0, dp(5), 0, 0)
        seek.layoutParams = FrameLayout.LayoutParams(-1, dp(26), Gravity.BOTTOM)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, prog: Int, fromUser: Boolean) {
                if (fromUser) {
                    val p = player
                    if (p != null && p.duration > 0) {
                        val pos = p.duration * prog / 1000
                        updateTimeLabel(pos, p.duration)
                        scrubBubble.text = fmt(pos)
                        val x = sb.width * prog / 1000f
                        scrubBubble.translationX =
                            (x - scrubBubble.width / 2f).coerceIn(0f,
                                (controls.width - scrubBubble.width).toFloat())
                    }
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar) {
                seeking = true; handler.removeCallbacks(hideRunnable)
                sb.progressDrawable = context.getDrawable(R.drawable.seek_progress_scrub)
                sb.thumb = context.getDrawable(R.drawable.seek_thumb_scrub)
                scrubBubble.visibility = View.VISIBLE
            }
            override fun onStopTrackingTouch(sb: SeekBar) {
                seeking = false; scrubBubble.visibility = View.GONE
                sb.progressDrawable = context.getDrawable(R.drawable.seek_progress)
                sb.thumb = context.getDrawable(R.drawable.seek_thumb)
                val p = player; if (p != null && p.duration > 0) p.seekTo(p.duration * sb.progress / 1000)
                scheduleHide()
            }
        })
        controls.addView(seek)

        // Scrub preview (demo: bottom 34, 13sp medium, padding 3/9, radius 6)
        scrubBubble = TextView(context)
        scrubBubble.setTextColor(Color.WHITE); scrubBubble.textSize = 13f
        scrubBubble.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val bubbleBg = GradientDrawable(); bubbleBg.cornerRadius = dp(6).toFloat()
        bubbleBg.setColor(Color.argb(217, 0, 0, 0))
        scrubBubble.background = bubbleBg
        scrubBubble.setPadding(dp(9), dp(3), dp(9), dp(3))
        scrubBubble.visibility = View.GONE
        scrubBubble.layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START)
            .apply { bottomMargin = dp(34) }
        controls.addView(scrubBubble)

        // Loading spinner: সাদা, YouTube style
        spinner = ProgressBar(context)
        spinner.indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        val spinBg = GradientDrawable(); spinBg.shape = GradientDrawable.OVAL
        spinBg.setColor(Color.argb(128, 0, 0, 0)); spinner.background = spinBg
        spinner.setPadding(dp(4), dp(4), dp(4), dp(4))
        spinner.layoutParams = FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER)
        addView(spinner)
        status = TextView(context); status.setTextColor(Color.WHITE); status.textSize = 15f
        status.gravity = Gravity.CENTER; status.text = ""
        status.setPadding(dp(48), dp(96), dp(48), 0)
        status.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.CENTER)
        addView(status)



        // Portrait / landscape অনুযায়ী video area-র আকার
        addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            val w = r - l; val h = b - t
            if (w > 0 && h > 0 && (w != orr - ol || h != ob - ot)) applyLayout(w, h)
        }

        val loadControl = DefaultLoadControl.Builder()
            // min=max=১৫ মিনিট: play থাকুক বা pause, চলমান জায়গা থেকে
            // সামনের অংশ automatically load হতে থাকবে (pause দিলেও থামবে না)
            .setBufferDurationsMs(900_000, 900_000, 250, 600)
            .setTargetBufferBytes(512 * 1024 * 1024)
            .setBackBuffer(180_000, true)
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
                    if (state == Player.STATE_READY) {
                        status.visibility = View.GONE
                        // Fast-start 480p থেকে Auto-তে 720p-তে ওঠা (একবার)
                        val cur = currentQuality
                        if (autoQuality && cur != null && cur.height < 720) {
                            qualities.firstOrNull { it.height == 720 }?.let { best ->
                                handler.postDelayed({
                                    if (autoQuality && currentQuality == cur &&
                                        player?.playbackState == Player.STATE_READY)
                                        play(best, keepPosition = true)
                                }, 6000)
                            }
                        }
                    }
                    updateProgress()
                    if (state == Player.STATE_ENDED) {
                        VideoStore.markCompleted(context, videoId)
                        playNext()
                    }
                }
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo, reason: Int) { updateProgress() }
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
                        status.text = "Couldn't play"
                    }
                }
            })
        }
        handler.post(tick)
    }

    private val topClipPath = Path()

    override fun dispatchDraw(canvas: Canvas) {
        if (isFullscreen || isPip || width <= 0 || height <= 0) {
            super.dispatchDraw(canvas); return
        }
        val r = dp(16).toFloat()
        topClipPath.reset()
        topClipPath.addRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()),
            floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f), Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(topClipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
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
        status.visibility = View.GONE
        load(keepPosition = false)
    }

    fun setFullscreen(fs: Boolean) {
        isFullscreen = fs
        invalidate()
        invalidateOutline()
        if (::videoBox.isInitialized) videoBox.invalidateOutline()
        if (::controls.isInitialized) controls.invalidateOutline()
        if (width > 0 && height > 0) applyLayout(width, height)
        fsBtn.setImageResource(
            if (fs) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        applyControlGaps()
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
            applyControlGaps()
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

    /**
     * Demo exact gaps:
     * - Inline / landscape fullscreen: title bar top 0 (padding 12),
     *   bottom bar bottom 14, seek bottom 0 (track centre 10.5).
     * - Portrait fullscreen: title/gear screen top +10 gap,
     *   bottom bar bottom 30, seek bottom 16 (track centre 26.5,
     *   thumb never clipped). Video stays centred.
     * - Gradient heights: inline min(150,46%)/min(160,48%),
     *   portrait FS min(150,28%)/min(175,30%), landscape 150/160.
     */
    private fun applyControlGaps() {
        val portraitFs = isFullscreen && !isLandscape
        // উপরে title/gear আর নিচে slider — দুই ধার থেকে সমান gap
        val edgeGap = if (portraitFs) dp(16) else dp(12)
        val topOffset = edgeGap - dp(12)
        // Landscape fullscreen pillarbox: controls video-র ধার ঘেঁষে (demo --side)
        val side = if (isFullscreen && isLandscape && height > 0)
            maxOf(0, (width - height * 16 / 9) / 2) else 0
        titleText.setPadding(side + dp(16), topOffset + dp(19), side + dp(58), 0)
        (gearBtn.layoutParams as FrameLayout.LayoutParams).apply {
            topMargin = topOffset + dp(12); marginEnd = side + dp(8)
        }
        (bottomBar.layoutParams as FrameLayout.LayoutParams).apply {
            marginStart = side; marginEnd = side
        }
        (seek.layoutParams as FrameLayout.LayoutParams).apply {
            marginStart = side; marginEnd = side
        }
        gearBtn.layoutParams = gearBtn.layoutParams
        (bottomBar.layoutParams as FrameLayout.LayoutParams).bottomMargin =
            edgeGap + dp(14)
        bottomBar.layoutParams = bottomBar.layoutParams
        (seek.layoutParams as FrameLayout.LayoutParams).bottomMargin = edgeGap
        seek.layoutParams = seek.layoutParams
        (scrubBubble.layoutParams as FrameLayout.LayoutParams).bottomMargin =
            edgeGap + dp(34)
        scrubBubble.layoutParams = scrubBubble.layoutParams
        val h = height.coerceAtLeast(1)
        val topH = when {
            portraitFs -> minOf(dp(150), (h * 0.28f).toInt())
            isFullscreen -> minOf(dp(150), (h * 0.44f).toInt())
            else -> minOf(dp(150), (h * 0.46f).toInt())
        }
        val botH = when {
            portraitFs -> minOf(dp(175), (h * 0.30f).toInt())
            isFullscreen -> minOf(dp(160), (h * 0.46f).toInt())
            else -> minOf(dp(160), (h * 0.48f).toInt())
        }
        (topGrad.layoutParams as FrameLayout.LayoutParams).height = topH
        topGrad.layoutParams = topGrad.layoutParams
        (botGrad.layoutParams as FrameLayout.LayoutParams).height = botH
        botGrad.layoutParams = botGrad.layoutParams
        // HUD pill: top max(26, centre-112) — centre button-এর ঠিক উপরে
        (gesturePill.layoutParams as FrameLayout.LayoutParams).topMargin =
            maxOf(dp(26), h / 2 - dp(112))
        gesturePill.layoutParams = gesturePill.layoutParams
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Demo gradient stops (alpha %) sampled at even positions. */
    private fun smoothGradient(top: Boolean): GradientDrawable {
        val stops = if (top) listOf(
            0f to .88f, .12f to .81f, .25f to .70f, .38f to .56f, .50f to .42f,
            .62f to .29f, .73f to .18f, .83f to .10f, .91f to .045f, .97f to .012f, 1f to 0f)
        else listOf(
            0f to .90f, .12f to .83f, .25f to .72f, .38f to .58f, .50f to .44f,
            .62f to .31f, .73f to .19f, .83f to .105f, .91f to .05f, .97f to .014f, 1f to 0f)
        val colors = IntArray(21) { i ->
            val x = i / 20f
            var a = 0f
            for (j in 0 until stops.size - 1) {
                val (x0, a0) = stops[j]; val (x1, a1) = stops[j + 1]
                if (x in x0..x1) { a = a0 + (a1 - a0) * (x - x0) / (x1 - x0); break }
            }
            Color.argb((a * 255).toInt(), 0, 0, 0)
        }
        return GradientDrawable(
            if (top) GradientDrawable.Orientation.TOP_BOTTOM
            else GradientDrawable.Orientation.BOTTOM_TOP, colors)
    }

    /** Demo icon-btn radial backing: rgba(0,0,0,.44) centre -> transparent 74% */
    private fun radialIconBg(): GradientDrawable {
        val bg = GradientDrawable(); bg.shape = GradientDrawable.OVAL
        bg.gradientType = GradientDrawable.RADIAL_GRADIENT
        bg.colors = intArrayOf(Color.argb(112,0,0,0), Color.argb(77,0,0,0),
            Color.TRANSPARENT)
        bg.gradientRadius = dp(21).toFloat()
        return bg
    }
    private fun toast(s: String) = Toast.makeText(context, s, Toast.LENGTH_SHORT).show()

    private fun setControls(show: Boolean) {
        if (show) {
            controls.visibility = View.VISIBLE
            controls.alpha = 0f
            controls.animate().alpha(1f).setDuration(180).start()
            scheduleHide()
        } else {
            handler.removeCallbacks(hideRunnable)
            controls.animate().alpha(0f).setDuration(180)
                .withEndAction { controls.visibility = View.GONE }.start()
        }
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideRunnable)
        if (player?.isPlaying == true && controls.visibility == View.VISIBLE)
            handler.postDelayed(hideRunnable, 2800)
    }

    private fun refreshPlayIcon() {
        val playing = player?.isPlaying == true
        // Play/pause একই fixed box-এ — margin বদলায় না, icon পাশে সরে না
        playBtn.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun showSeekFeedback(forward: Boolean) {
        if (bezelSide != forward) bezelAccum = 0
        bezelAccum += if (forward) 10 else -10
        bezelSide = forward
        bezelArrows.text = if (forward) "»»" else "««"
        bezelText.text = "${kotlin.math.abs(bezelAccum)} seconds"
        val lp = seekFeedback.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.CENTER_VERTICAL or (if (forward) Gravity.END else Gravity.START)
        val side = (width * 0.09f).toInt()
        lp.marginStart = if (forward) 0 else side
        lp.marginEnd = if (forward) side else 0
        seekFeedback.layoutParams = lp
        seekFeedback.visibility = View.VISIBLE
        seekFeedback.bringToFront()
        handler.removeCallbacks(bezelHideRunnable)
        handler.postDelayed(bezelHideRunnable, 650)
    }

    private val bezelHideRunnable = Runnable {
        seekFeedback.visibility = View.GONE; bezelAccum = 0; bezelSide = null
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
            // Buffered (সামনে load হওয়া) অংশ গাঢ় bar-এ শুরু থেকেই
            // ধীরে ধীরে বাড়তে দেখা যাবে — হঠাৎ লাফ দিয়ে আসবে না।
            // আসল bufferedPosition মাঝে মাঝে বড় chunk-এ বাড়ে, তাই
            // display মানটা প্রতি tick-এ (100ms) ওর দিকে এগিয়ে যায়।
            val target = p.bufferedPosition.coerceAtLeast(p.currentPosition)
            displayedBufferedMs = when {
                displayedBufferedMs <= 0L -> target
                target >= displayedBufferedMs ->
                    displayedBufferedMs + maxOf(1L, (target - displayedBufferedMs) * 35 / 100)
                // Seek করে buffer-এর বাইরে গেলে সাথে সাথে ঠিক জায়গায়
                target < p.currentPosition -> target
                else -> displayedBufferedMs
            }.coerceAtLeast(p.currentPosition)
            seek.secondaryProgress =
                (displayedBufferedMs * 1000 / p.duration).toInt().coerceIn(0, 1000)
            if (!seeking) {
                seek.progress = (p.currentPosition * 1000 / p.duration).toInt()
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
        bg.setColor(Color.parseColor("#1F1F1F"))
        bg.cornerRadii = floatArrayOf(
            dp(18).toFloat(), dp(18).toFloat(), dp(18).toFloat(), dp(18).toFloat(),
            0f, 0f, 0f, 0f)
        container.background = bg
        container.setPadding(0, 0, 0, dp(10))
        // Drag handle
        // Demo handle strip: height 24, bar 40x4 rgba(255,255,255,.35)
        val handleStrip = FrameLayout(context)
        handleStrip.layoutParams = LinearLayout.LayoutParams(-1, dp(24))
        val handle = View(context)
        val hb = GradientDrawable(); hb.cornerRadius = dp(2).toFloat()
        hb.setColor(Color.argb(89, 255, 255, 255)); handle.background = hb
        handle.layoutParams = FrameLayout.LayoutParams(dp(40), dp(4), Gravity.CENTER)
        handleStrip.addView(handle)
        container.addView(handleStrip)
        // Dash bar ধরে নিচে টানলে popup চলে যাবে (অল্প টানলে ফিরে আসে)
        var dragStartY = 0f
        handleStrip.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dragStartY = e.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (e.rawY - dragStartY).coerceAtLeast(0f)
                    container.translationY = dy; true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val threshold = minOf(dp(140).toFloat(), container.height * 0.28f)
                    if (container.translationY > threshold) dialog.dismiss()
                    else container.animate().translationY(0f).setDuration(220)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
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
        // Window-এর size/gravity show-এর আগেই ঠিক করা: পরে বদলালে
        // popup লাফিয়ে উঠে আবার নিচে নেমে থামত (bounce)
        dialog.window?.let { win ->
            val screenW = resources.displayMetrics.widthPixels
            val w = minOf(screenW, dp(560))
            // Exact height আগে মেপে fixed: show-এর পরে height বদলে
            // popup লাফাত (bounce) — এখন একটানা smooth slide
            container.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val maxH = (resources.displayMetrics.heightPixels * 0.85f).toInt()
            win.setLayout(w, minOf(container.measuredHeight, maxH))
            win.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            win.setBackgroundDrawableResource(android.R.color.transparent)
            win.setWindowAnimations(R.style.BottomSheetAnim)
        }
        dialog.show()
    }

    private fun sheetTitle(parent: LinearLayout, text: String,
                           dialog: Dialog? = null, onBack: (() -> Unit)? = null) {
        val row = LinearLayout(context); row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(11), 0, dp(11), dp(2))
        if (onBack != null) {
            val back = ImageButton(context)
            back.setImageResource(R.drawable.ic_arrow_back)
            back.background = radialIconBg()
            back.setPadding(dp(9), dp(9), dp(9), dp(9))
            back.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(11) }
            back.setOnClickListener { onBack() }
            row.addView(back)
        }
        val t = TextView(context); t.text = text
        t.setTextColor(Color.WHITE); t.textSize = 17f
        t.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        // Demo grid: Settings x=20 (11+9), sub title x=62 (11+40+11)
        t.setPadding(if (onBack != null) 0 else dp(9), 0, 0, 0)
        t.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        row.addView(t)
        if (dialog != null) {
            val x = ImageButton(context)
            x.setImageResource(R.drawable.ic_close)
            x.background = radialIconBg()
            x.setPadding(dp(9), dp(9), dp(9), dp(9))
            x.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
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
        row.setPadding(dp(20), dp(10), dp(20), dp(10))
        row.minimumHeight = dp(50)
        row.layoutParams = LinearLayout.LayoutParams(-1, -2)
        row.isClickable = true
        val ta = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        row.background = ta.getDrawable(0); ta.recycle()
        val icon = ImageView(context); icon.setImageResource(iconRes)
        icon.layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        row.addView(icon)
        val lab = TextView(context); lab.text = label
        lab.setTextColor(Color.WHITE); lab.textSize = 16f
        lab.setPadding(dp(18), 0, dp(8), 0)
        lab.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        row.addView(lab)
        val valText = TextView(context); valText.text = value
        valText.setTextColor(Color.argb(184, 255, 255, 255)); valText.textSize = 14.5f
        row.addView(valText)
        val chev = ImageView(context); chev.setImageResource(R.drawable.ic_chevron_right)
        chev.alpha = 0.55f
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
        row.setPadding(dp(20), dp(10), dp(20), dp(10))
        row.minimumHeight = dp(50)
        row.layoutParams = LinearLayout.LayoutParams(-1, -2)
        row.isClickable = true
        val ta = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        row.background = ta.getDrawable(0); ta.recycle()
        val check = ImageView(context); check.setImageResource(R.drawable.ic_check)
        check.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        check.layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        row.addView(check)
        val lab = TextView(context); lab.text = label
        lab.setTextColor(Color.WHITE); lab.textSize = 16f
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
        tv.minimumHeight = dp(32)
        tv.setPadding(dp(1), dp(6), dp(1), dp(6))
        tv.isClickable = true
        styleChip(tv, selected)
        tv.setOnClickListener { onClick() }
        return tv
    }

    private fun styleChip(tv: TextView, selected: Boolean) {
        val bg = GradientDrawable(); bg.cornerRadius = dp(999).toFloat()
        if (selected) {
            bg.setColor(green); bg.setStroke(dp(1), green)
            tv.setTextColor(Color.parseColor("#06130C")); tv.typeface = Typeface.DEFAULT_BOLD
        } else {
            bg.setColor(Color.TRANSPARENT)
            bg.setStroke(dp(1), Color.argb(77, 255, 255, 255))
            tv.setTextColor(Color.WHITE); tv.typeface = Typeface.DEFAULT
        }
        tv.background = bg
    }

    /** Gear: YouTube-এর মতো popup — Quality ও Playback speed, দুটো row */
    private fun showSettings() {
        sheet { container, dialog ->
            sheetTitle(container, "Settings", dialog)
            sheetRow(container, R.drawable.ic_tune, "Quality",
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
                val tv = TextView(context); tv.text = "Loading…"
                tv.setTextColor(Color.parseColor("#AAAAAA")); tv.textSize = 14f
                tv.setPadding(dp(20), dp(6), dp(20), dp(12))
                container.addView(tv)
            } else qualities.forEach { q ->
                val label = if (q.height >= 720) "${q.label}  HD" else q.label
                sheetChoiceRow(container, label, q == currentQuality) {
                    dialog.dismiss()
                    toast("Download started")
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
                    tv.text = "No downloads"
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
                    val cancel = TextView(context); cancel.text = "Cancel"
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
                        toast("Deleted")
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
                val tv = TextView(context); tv.text = "Loading…"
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
            value.setTextColor(Color.WHITE); value.textSize = 32f
            value.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            value.gravity = Gravity.CENTER
            value.text = "%.2fx".format(speed)
            value.setPadding(0, dp(4), 0, 0)
            container.addView(value)

            // 0.25x .. 4.00x, ধাপ 0.05x
            val slider = SeekBar(context)
            slider.max = 75
            slider.progress = ((speed - 0.25f) / 0.05f).toInt().coerceIn(0, 75)
            slider.progressDrawable = context.getDrawable(R.drawable.seek_progress)
            slider.thumb = context.getDrawable(R.drawable.speed_thumb)
            slider.splitTrack = false
            slider.setPadding(0, dp(12), 0, dp(12))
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
                val stepBg = GradientDrawable(); stepBg.shape = GradientDrawable.OVAL
                stepBg.setColor(Color.TRANSPARENT)
                stepBg.setStroke(dp(1), Color.argb(89, 255, 255, 255))
                b.background = stepBg
                b.setPadding(dp(10), dp(10), dp(10), dp(10))
                b.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                b.setOnClickListener { applySpeed(speed + delta) }
                return b
            }
            val sliderRow = LinearLayout(context); sliderRow.orientation = LinearLayout.HORIZONTAL
            sliderRow.gravity = Gravity.CENTER_VERTICAL
            sliderRow.setPadding(dp(22), dp(14), dp(22), dp(4))
            sliderRow.addView(stepButton(R.drawable.ic_remove, -0.05f))
            (slider.layoutParams as LinearLayout.LayoutParams).apply {
                marginStart = dp(14); marginEnd = dp(14) }
            sliderRow.addView(slider)
            sliderRow.addView(stepButton(R.drawable.ic_add, 0.05f))
            container.addView(sliderRow)


            // Preset chips: উপরের লাইনে 0.25x–2x, নিচের লাইনে 2.25x–4x (ছোট বাটন)
            var chipRow: LinearLayout? = null
            presets.forEachIndexed { i, preset ->
                if (i % 8 == 0) {
                    chipRow = LinearLayout(context)
                    chipRow!!.orientation = LinearLayout.HORIZONTAL
                    chipRow!!.setPadding(dp(14), if (i == 0) dp(14) else dp(6), dp(14), if (i == 0) 0 else dp(4))
                    container.addView(chipRow)
                }
                val c = chip(if (preset == 1f) "Normal" else speedLabel(preset),
                    preset == speed) { applySpeed(preset) }
                c.textSize = 11f
                c.setPadding(dp(2), dp(6), dp(2), dp(6))
                c.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginEnd = if (i % 8 == 7) 0 else dp(5)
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
status.text = "Couldn't play"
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
        // Fast start: আগে 480p (তাড়াতাড়ি play), READY হলে নিজে 720p-তে ওঠে
        val start = currentQuality?.let { cur ->
            qualities.firstOrNull { it.height == cur.height }
        } ?: qualities.firstOrNull { it.height == 480 }
            ?: qualities.filter { it.height in 360..720 }.minByOrNull { it.height }
            ?: qualities.firstOrNull { it.height == 720 }
            ?: qualities.filter { it.height <= 720 }.maxByOrNull { it.height }
            ?: qualities.last()
        play(start, keepPosition)
    }

    private fun play(q: Quality, keepPosition: Boolean) {
        val p = player ?: return
        currentQuality = q
        displayedBufferedMs = 0L
        val pos = if (keepPosition) p.currentPosition
            else VideoStore.resumePosition(context, videoId)
        val wasPlaying = if (keepPosition) p.playWhenReady else true
        // Disk cache-সহ factory: load হওয়া অংশ থেকে যায়, পেছনে seek-এ
        // আবার network load হয় না
        val factory = VideoCache.factory(context)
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
        displayedBufferedMs = 0L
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
        val level = pct.coerceIn(0, 100)
        gestureIcon.setImageResource(when {
            !volume -> R.drawable.ic_brightness
            level <= 0 -> R.drawable.ic_volume_mute
            else -> R.drawable.ic_volume
        })
        val trackW = dp(118)
        (gestureFill.layoutParams as FrameLayout.LayoutParams).width = trackW * level / 100
        gestureFill.layoutParams = gestureFill.layoutParams
        (gestureThumb.layoutParams as FrameLayout.LayoutParams).marginStart =
            (trackW * level / 100 - dp(13) / 2).coerceIn(-dp(6), trackW - dp(7))
        gestureThumb.layoutParams = gestureThumb.layoutParams
        gesturePct.text = "$level%"
        handler.removeCallbacks(hudHideRunnable)
        if (gesturePill.visibility != View.VISIBLE) {
            gesturePill.visibility = View.VISIBLE
            gesturePill.alpha = 0f
            gesturePill.translationY = dp(6).toFloat()
            gesturePill.scaleX = 0.96f; gesturePill.scaleY = 0.96f
            gesturePill.animate().alpha(1f).translationY(0f)
                .scaleX(1f).scaleY(1f).setDuration(160).start()
        }
        gesturePill.bringToFront()
    }

    private fun hideGestureLabel() {
        // Demo: আঙুল ছাড়ার 850ms পর pill fade হয়ে যায়
        handler.removeCallbacks(hudHideRunnable)
        handler.postDelayed(hudHideRunnable, 850)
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
