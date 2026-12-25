package com.corebreak.game

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

class MainActivity : Activity() {

    private lateinit var haptics: HapticsEngine
    private lateinit var sound: SoundEngine
    private lateinit var gameView: GameSurfaceView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep screen on during intense brick-breaking runs
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Extend into display cutout (notch/punch-hole) seamlessly
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        haptics = HapticsEngine(this)
        sound = SoundEngine()
        gameView = GameSurfaceView(
            context = this,
            haptics = haptics,
            sound = sound,
            onRequestRefreshRate = { hz -> requestHighestDisplayRefreshRate(hz) }
        )

        setContentView(gameView)
        applyImmersiveFullscreen()
        requestHighestDisplayRefreshRate(120f)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        requestHighestDisplayRefreshRate(120f)
        gameView.onHostResume()
    }

    override fun onPause() {
        gameView.onHostPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    private fun applyImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
        }
    }

    /**
     * Pick the highest refresh rate mode available at the display's native resolution
     * (e.g., 120Hz / 144Hz / 90Hz) and hint both WindowManager and Surface.
     */
    private fun requestHighestDisplayRefreshRate(fallbackHz: Float) {
        val currentDisplay: Display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return

        val curMode = currentDisplay.mode
        var bestMode: Display.Mode = curMode
        for (m in currentDisplay.supportedModes) {
            if (m.physicalWidth == curMode.physicalWidth &&
                m.physicalHeight == curMode.physicalHeight &&
                m.refreshRate > bestMode.refreshRate
            ) {
                bestMode = m
            }
        }

        val targetHz = if (bestMode.refreshRate >= 60f) bestMode.refreshRate else fallbackHz
        window.attributes = window.attributes.apply {
            preferredDisplayModeId = bestMode.modeId
            preferredRefreshRate = targetHz
        }
        gameView.setTargetRefreshRate(targetHz)
    }
}
