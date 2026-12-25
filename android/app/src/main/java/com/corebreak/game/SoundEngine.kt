package com.corebreak.game

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.sin

/**
 * Zero-allocation, low-latency procedural AudioTrack synthesizer.
 * Mixes up to 16 concurrent pentatonic chimes in real time with no external audio assets.
 */
class SoundEngine {

    companion object {
        private const val SAMPLE_RATE = 44100
        private const val CHUNK_SAMPLES = 256
        private const val MAX_VOICES = 16
        private const val TWO_PI = (2.0 * PI).toFloat()
        private val PENTATONIC = floatArrayOf(
            261.63f, 293.66f, 329.63f, 392.0f, 440.0f,
            523.25f, 587.33f, 659.25f, 783.99f, 880.0f
        )
    }

    private class Voice {
        var active = false
        var phase = 0f
        var freq = 440f
        var endFreq = 440f
        var vol = 0.08f
        var samplePos = 0
        var totalSamples = 1
        var delaySamples = 0
        var triangle = true
    }

    private val voices = Array(MAX_VOICES) { Voice() }
    private val voiceLock = Any()
    private val mixBuffer = ShortArray(CHUNK_SAMPLES)

    @Volatile
    var enabled: Boolean = true

    @Volatile
    private var running = false
    private var audioThread: Thread? = null
    private var track: AudioTrack? = null

    private var lastBrickMs = 0L
    private var lastWallMs = 0L
    private var lastPaddleMs = 0L

    fun start() {
        if (running) return
        running = true
        audioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_SAMPLES * 4)

            val at = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (_: Exception) {
                running = false
                return@Thread
            }
            track = at
            try {
                at.play()
                val invSr = 1f / SAMPLE_RATE
                while (running) {
                    var anyActive = false
                    for (i in 0 until CHUNK_SAMPLES) {
                        var sum = 0f
                        synchronized(voiceLock) {
                            for (vIdx in 0 until MAX_VOICES) {
                                val v = voices[vIdx]
                                if (!v.active) continue
                                if (v.delaySamples > 0) {
                                    v.delaySamples--
                                    anyActive = true
                                    continue
                                }
                                anyActive = true
                                val p = v.samplePos.toFloat() / v.totalSamples
                                if (p >= 1f) {
                                    v.active = false
                                    continue
                                }
                                val env = if (p < 0.06f) {
                                    p / 0.06f
                                } else {
                                    val decay = 1f - (p - 0.06f) / 0.94f
                                    decay * decay
                                }
                                val curFreq = v.freq + (v.endFreq - v.freq) * p
                                v.phase += curFreq * invSr
                                if (v.phase >= 1f) v.phase -= 1f

                                val sample = if (v.triangle) {
                                    val t = v.phase
                                    if (t < 0.5f) (4f * t - 1f) else (3f - 4f * t)
                                } else {
                                    sin((v.phase * TWO_PI).toDouble()).toFloat()
                                }
                                sum += sample * env * v.vol
                                v.samplePos++
                            }
                        }
                        val clamped = sum.coerceIn(-0.92f, 0.92f)
                        mixBuffer[i] = (clamped * 32767f).toInt().toShort()
                    }
                    if (!running) break
                    if (enabled || anyActive) {
                        at.write(mixBuffer, 0, CHUNK_SAMPLES)
                    } else {
                        mixBuffer.fill(0)
                        at.write(mixBuffer, 0, CHUNK_SAMPLES)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    at.stop()
                    at.release()
                } catch (_: Exception) {
                }
                track = null
            }
        }, "CoreBreakAudio").apply { start() }
    }

    fun stop() {
        running = false
        audioThread?.join(250)
        audioThread = null
    }

    private fun trigger(
        freq: Float,
        endFreq: Float = freq,
        durationSec: Float = 0.07f,
        vol: Float = 0.09f,
        triangle: Boolean = true,
        delaySec: Float = 0f
    ) {
        if (!enabled || !running) return
        synchronized(voiceLock) {
            var slot = voices[0]
            var oldestPos = -1
            for (v in voices) {
                if (!v.active) {
                    slot = v
                    break
                }
                if (v.samplePos > oldestPos) {
                    oldestPos = v.samplePos
                    slot = v
                }
            }
            slot.active = true
            slot.phase = 0f
            slot.freq = freq
            slot.endFreq = endFreq
            slot.vol = vol
            slot.samplePos = 0
            slot.totalSamples = (durationSec * SAMPLE_RATE).toInt().coerceAtLeast(64)
            slot.delaySamples = (delaySec * SAMPLE_RATE).toInt().coerceAtLeast(0)
            slot.triangle = triangle
        }
    }

    fun brick(clearedRatio: Float, activeBalls: Int) {
        val now = SystemClock.uptimeMillis()
        val cooldown = when {
            activeBalls > 80 -> 52L
            activeBalls > 30 -> 36L
            activeBalls > 12 -> 24L
            else -> 18L
        }
        if (now - lastBrickMs < cooldown) return
        lastBrickMs = now
        val jitter = (Math.random() * 0.35).toFloat()
        val idx = ((clearedRatio * 0.7f + jitter) * PENTATONIC.size).toInt()
            .coerceIn(0, PENTATONIC.lastIndex)
        val vol = if (activeBalls > 80) 0.048f else 0.072f
        trigger(PENTATONIC[idx], durationSec = 0.065f, vol = vol, triangle = true)
    }

    fun wall(isGate: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (now - lastWallMs < 35L) return
        lastWallMs = now
        if (isGate) {
            trigger(980f, 700f, 0.055f, 0.08f, triangle = false)
        } else {
            trigger(190f, 112f, 0.042f, 0.05f, triangle = false)
        }
    }

    fun paddle() {
        val now = SystemClock.uptimeMillis()
        if (now - lastPaddleMs < 40L) return
        lastPaddleMs = now
        trigger(215f, 132f, 0.085f, 0.12f, triangle = true)
    }

    fun breach() {
        trigger(523.25f, durationSec = 0.28f, vol = 0.14f, triangle = false, delaySec = 0f)
        trigger(659.25f, durationSec = 0.32f, vol = 0.12f, triangle = false, delaySec = 0.055f)
        trigger(783.99f, durationSec = 0.38f, vol = 0.11f, triangle = true, delaySec = 0.11f)
    }

    fun powerup(type: String) {
        when (type) {
            "x3" -> {
                trigger(440f, 554.37f, 0.11f, 0.13f, triangle = true, delaySec = 0f)
                trigger(554.37f, 659.25f, 0.12f, 0.13f, triangle = true, delaySec = 0.055f)
                trigger(880f, durationSec = 0.22f, vol = 0.12f, triangle = false, delaySec = 0.11f)
            }
            "W" -> {
                trigger(330f, 523.25f, 0.22f, 0.13f, triangle = true, delaySec = 0f)
                trigger(493.88f, 659.25f, 0.22f, 0.10f, triangle = false, delaySec = 0.05f)
            }
            else -> {
                trigger(620f, 310f, 0.24f, 0.13f, triangle = false, delaySec = 0f)
                trigger(465f, 240f, 0.22f, 0.09f, triangle = true, delaySec = 0.05f)
            }
        }
    }

    fun miss() {
        trigger(165f, 92f, 0.18f, 0.10f, triangle = false)
    }

    fun clear() {
        val notes = floatArrayOf(523.25f, 659.25f, 783.99f, 1046.5f, 1318.5f)
        notes.forEachIndexed { idx, freq ->
            trigger(freq, durationSec = 0.42f, vol = 0.12f, triangle = true, delaySec = idx * 0.07f)
        }
    }
}
