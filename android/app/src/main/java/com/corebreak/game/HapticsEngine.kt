package com.corebreak.game

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Precision linear-motor haptic feedback controller.
 * Uses VibrationEffect.Composition primitives on API 30+ for crisp, low-latency taps
 * with strict rate-limiting so 200+ ball chain reactions feel velvety instead of noisy.
 */
class HapticsEngine(context: Context) {

    private val vibrator: Vibrator? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    } catch (_: Exception) {
        null
    }

    private val hasVibrator: Boolean = vibrator?.hasVibrator() == true
    private val supportsComposition: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasVibrator &&
        try {
            vibrator?.areAllPrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_CLICK
            ) == true
        } catch (_: Exception) {
            false
        }

    @Volatile
    var enabled: Boolean = true

    private var lastBrickMs = 0L
    private var lastPaddleMs = 0L
    private var lastGateMs = 0L

    fun paddle() {
        if (!enabled || !hasVibrator) return
        val now = SystemClock.uptimeMillis()
        if (now - lastPaddleMs < 48L) return
        lastPaddleMs = now
        if (supportsComposition && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            playComposition(VibrationEffect.Composition.PRIMITIVE_TICK, 0.55f)
        } else {
            playOneShot(10L, 95)
        }
    }

    fun gatePost() {
        if (!enabled || !hasVibrator) return
        val now = SystemClock.uptimeMillis()
        if (now - lastGateMs < 55L) return
        lastGateMs = now
        if (supportsComposition && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            playComposition(VibrationEffect.Composition.PRIMITIVE_TICK, 0.4f)
        } else {
            playOneShot(8L, 70)
        }
    }

    fun brick(activeBalls: Int) {
        if (!enabled || !hasVibrator) return
        val now = SystemClock.uptimeMillis()
        val cooldown = when {
            activeBalls > 100 -> 65L
            activeBalls > 40 -> 50L
            activeBalls > 12 -> 38L
            else -> 28L
        }
        if (now - lastBrickMs < cooldown) return
        lastBrickMs = now

        val scale = when {
            activeBalls > 100 -> 0.18f
            activeBalls > 40 -> 0.24f
            else -> 0.30f
        }
        if (supportsComposition && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            playComposition(VibrationEffect.Composition.PRIMITIVE_TICK, scale)
        } else {
            playOneShot(6L, (scale * 160).toInt().coerceIn(24, 90))
        }
    }

    /** Signature celebratory thump when the ball finally breaches past the gate into the core. */
    fun breach() {
        if (!enabled || !hasVibrator) return
        try {
            if (supportsComposition && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val effect = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.72f, 0)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.9f, 52)
                    .compose()
                vibrator?.vibrate(effect)
            } else {
                val effect = VibrationEffect.createWaveform(
                    longArrayOf(0L, 18L, 38L, 28L),
                    intArrayOf(0, 180, 0, 235),
                    -1
                )
                vibrator?.vibrate(effect)
            }
        } catch (_: Exception) {
        }
    }

    fun powerup() {
        if (!enabled || !hasVibrator) return
        try {
            if (supportsComposition && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val effect = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.65f, 0)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.92f, 45)
                    .compose()
                vibrator?.vibrate(effect)
            } else {
                val effect = VibrationEffect.createWaveform(
                    longArrayOf(0L, 14L, 30L, 20L),
                    intArrayOf(0, 160, 0, 220),
                    -1
                )
                vibrator?.vibrate(effect)
            }
        } catch (_: Exception) {
        }
    }

    fun clear() {
        if (!enabled || !hasVibrator) return
        try {
            if (supportsComposition && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val effect = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.7f, 0)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.85f, 70)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1.0f, 140)
                    .compose()
                vibrator?.vibrate(effect)
            } else {
                val effect = VibrationEffect.createWaveform(
                    longArrayOf(0L, 22L, 48L, 26L, 48L, 38L),
                    intArrayOf(0, 160, 0, 200, 0, 255),
                    -1
                )
                vibrator?.vibrate(effect)
            }
        } catch (_: Exception) {
        }
    }

    fun uiTap() {
        if (!enabled || !hasVibrator) return
        if (supportsComposition && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            playComposition(VibrationEffect.Composition.PRIMITIVE_TICK, 0.5f)
        } else {
            playOneShot(8L, 80)
        }
    }

    private fun playComposition(primitive: Int, scale: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val effect = VibrationEffect.startComposition()
                .addPrimitive(primitive, scale.coerceIn(0.05f, 1f), 0)
                .compose()
            vibrator?.vibrate(effect)
        } catch (_: Exception) {
        }
    }

    private fun playOneShot(ms: Long, amplitude: Int) {
        try {
            val effect = VibrationEffect.createOneShot(ms, amplitude.coerceIn(1, 255))
            vibrator?.vibrate(effect)
        } catch (_: Exception) {
        }
    }
}
