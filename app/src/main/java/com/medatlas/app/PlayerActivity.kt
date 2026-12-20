package com.medatlas.app

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * Fallback আলাদা-screen player — শুধু বাইরের YouTube link-এর জন্য।
 * Class page-এর video এখন MainActivity-তেই thumbnail-এর জায়গায়
 * inline চলে (NativePlayerView), এই activity লাগে না।
 */
class PlayerActivity : Activity() {
    private lateinit var playerView: NativePlayerView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        val videoId = intent.getStringExtra("videoId") ?: run { finish(); return }
        playerView = NativePlayerView(this)
        playerView.layoutParams = FrameLayout.LayoutParams(-1, -1)
        playerView.onFullscreenToggle = {
            requestedOrientation =
                if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        playerView.onClose = { finish() }
        setContentView(playerView)
        playerView.setFullscreen(true)
        playerView.start(videoId, intent.getStringExtra("title") ?: "",
            intent.getStringExtra("playlist") ?: "[]")
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (::playerView.isInitialized && playerView.isPlayingNow()) playerView.enterPip()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean, newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (::playerView.isInitialized) playerView.setPipMode(isInPictureInPictureMode)
    }

    override fun onStop() {
        super.onStop()
        if (::playerView.isInitialized) playerView.onHostStop(isInPictureInPictureMode)
    }

    override fun onDestroy() {
        if (::playerView.isInitialized) playerView.releasePlayer()
        super.onDestroy()
    }
}
