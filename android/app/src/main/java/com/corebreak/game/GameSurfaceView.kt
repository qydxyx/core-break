package com.corebreak.game

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 120Hz native SurfaceView game engine for CORE / BREAK.
 *
 * Key engineering highlights:
 * - Zero-allocation primitive arrays for balls, trails, and particles (no GC stutter at 280 balls)
 * - Offscreen ARGB_8888 Bitmap brick matrix with O(1) PorterDuff.CLEAR erasure per broken brick
 * - Batched Canvas.drawLines() trail rendering
 * - Guided outer-ring bounce, bottle-mouth funneling, inner-blocker sideways deflection,
 *   and one-way core retention matching the tuned web physics
 * - Dynamic systemGestureExclusionRects along left/right edges so paddle swipes never trigger Back
 */
class GameSurfaceView(
    context: Context,
    private val haptics: HapticsEngine,
    private val sound: SoundEngine,
    private val onRequestRefreshRate: (Float) -> Unit
) : SurfaceView(context), SurfaceHolder.Callback {

    companion object {
        private const val VW = StageData.VW
        private const val VH = StageData.VH
        private const val RING_CX = StageData.RING_CX
        private const val RING_CY = StageData.RING_CY
        private const val RING_R = StageData.RING_R
        private const val POST_LEN = 22f
        private const val POST_RADIUS = 1.9f
        private const val PADDLE_Y = 824f
        private const val PADDLE_BASE_W = 86f
        private const val PADDLE_WIDE_W = 148f
        private const val PADDLE_H = 10f
        private const val BALL_RADIUS = 3.15f
        private const val MAX_BALLS = 280
        private const val MAX_PARTICLES = 120
        private const val MAX_POWERUPS = 6
        private const val WIDE_DURATION = 5.0f
        private const val SLOW_DURATION = 6.0f
        private const val SLOW_FACTOR = 0.58f
        private const val HALF_PI = (PI / 2.0).toFloat()
    }

    private enum class Mode { READY, PLAYING, RESPAWN, PAUSED, STAGES, CLEARED }

    private data class PowerUp(
        val type: String,
        var x: Float,
        var y: Float,
        val vy: Float,
        val size: Float = 20f
    )

    private data class Popup(
        val label: String,
        val sub: String,
        val color: Int,
        var y: Float,
        var life: Float,
        val maxLife: Float
    )

    // ---------- Zero-GC Ball Pool ----------
    private var ballCount = 0
    private val bx = FloatArray(MAX_BALLS)
    private val by = FloatArray(MAX_BALLS)
    private val bvx = FloatArray(MAX_BALLS)
    private val bvy = FloatArray(MAX_BALLS)
    private val bpx = FloatArray(MAX_BALLS) // trail prev x
    private val bpy = FloatArray(MAX_BALLS) // trail prev y
    private val bp2x = FloatArray(MAX_BALLS) // trail older x
    private val bp2y = FloatArray(MAX_BALLS) // trail older y
    private val bInside = BooleanArray(MAX_BALLS)
    private val trailLines1 = FloatArray(MAX_BALLS * 4)
    private val trailLines2 = FloatArray(MAX_BALLS * 4)

    // ---------- Zero-GC Particle Pool ----------
    private var particleCount = 0
    private val px = FloatArray(MAX_PARTICLES)
    private val py = FloatArray(MAX_PARTICLES)
    private val pvx = FloatArray(MAX_PARTICLES)
    private val pvy = FloatArray(MAX_PARTICLES)
    private val pLife = FloatArray(MAX_PARTICLES)
    private val pMaxLife = FloatArray(MAX_PARTICLES)
    private val pSize = FloatArray(MAX_PARTICLES)
    private val pColor = IntArray(MAX_PARTICLES)

    private val powerups = ArrayList<PowerUp>(MAX_POWERUPS)
    private val popups = ArrayList<Popup>(6)

    // ---------- Stage & Brick Grid ----------
    private var stageIndex = 3 // Default directly to STAGE 12 (3,379 bricks)
    private var stage = StageData.STAGES[stageIndex]
    private var gridCols = 0
    private var gridRows = 0
    private var gridLeft = 0f
    private var gridTop = 0f
    private var gridBottom = 0f
    private var grid = ByteArray(0)
    private var brickColors = IntArray(0)
    private var totalBricks = 0
    private var clearedBricks = 0
    private var brickBitmap: Bitmap? = null
    private var brickCanvas: Canvas? = null

    // Precomputed gate/blocker bounds
    private var gateY = 0f
    private var gateLeftX = 0f
    private var gateRightX = 0f
    private var gateGapDeg = 0f
    private var hasBlockers = false
    private var blockerTopY = 0f
    private var blockerBottomY = 0f

    // ---------- Paddle & Round State ----------
    @Volatile
    private var paddleTargetX = RING_CX
    private var paddleX = RING_CX
    private var paddleW = PADDLE_BASE_W
    private var paddleFlash = 0f
    private var aimAngle = -HALF_PI
    private var hasMoved = false

    @Volatile
    private var mode = Mode.READY
    private var modeBeforePause = Mode.READY
    private var attempt = 1
    private var respawnTimer = 0f
    private var wideTimer = 0f
    private var slowTimer = 0f
    private var breachedThisAttempt = false
    private var breachFlash = 0f
    private var bricksSinceBreach = 0
    private var guaranteedX3Dropped = false
    private var guaranteedHelperDropped = false
    private var stageElapsed = 0f
    private var globalTime = 0f
    private var measuredFps = 0f
    private var targetRefreshHz = 120f

    // ---------- Viewport Mapping ----------
    private var viewW = 1f
    private var viewH = 1f
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f

    // ---------- Interactive Logical Hitboxes ----------
    private val btnStagesRect = RectF(18f, 16f, 94f, 44f)
    private val btnRestartRect = RectF(102f, 16f, 134f, 44f)
    private val btnPauseRect = RectF(VW - 150f, 16f, VW - 118f, 44f)
    private val btnHapRect = RectF(VW - 110f, 16f, VW - 68f, 44f)
    private val btnSfxRect = RectF(VW - 60f, 16f, VW - 18f, 44f)
    private val titleHitRect = RectF(140f, 44f, 400f, 76f)
    private val stageRowRects = Array(StageData.STAGES.size) { RectF() }
    private val modalCloseRect = RectF()
    private val modalBtn1Rect = RectF()
    private val modalBtn2Rect = RectF()
    private val modalBtn3Rect = RectF()
    private val tmpRect = RectF()
    private val ringRect = RectF(RING_CX - RING_R, RING_CY - RING_R, RING_CX + RING_R, RING_CY + RING_R)

    // ---------- Paints & Shaders ----------
    private val monoTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    private val monoBold = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)

    private val bgPaint = Paint().apply { color = Color.parseColor("#040812"); style = Paint.Style.FILL }
    private val outerBgPaint = Paint().apply { color = Color.parseColor("#02050C"); style = Paint.Style.FILL }
    private val glowPaint = Paint().apply {
        style = Paint.Style.FILL
        shader = RadialGradient(
            RING_CX, RING_CY, RING_R * 1.18f,
            intArrayOf(
                Color.argb(14, 252, 214, 188),
                Color.argb(8, 26, 48, 84),
                Color.argb(0, 4, 8, 18)
            ),
            floatArrayOf(0f, 0.75f, 1f),
            Shader.TileMode.CLAMP
        )
    }
    private val brickClearPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        style = Paint.Style.FILL
    }
    private val brickDrawPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.7f
        color = Color.parseColor("#B9C7DB")
    }
    private val postPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.1f
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#D0DCEF")
    }
    private val gateBreathPaint = Paint().apply { style = Paint.Style.FILL }
    private val blockerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#182236")
    }
    private val blockerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f
        color = Color.parseColor("#8F9EB8")
    }
    private val trailBackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
        strokeCap = Paint.Cap.BUTT
    }
    private val trailFrontPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.55f
        strokeCap = Paint.Cap.BUTT
    }
    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val ballHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val particlePaint = Paint().apply { style = Paint.Style.FILL }
    private val paddleNormalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = LinearGradient(
            0f, PADDLE_Y - PADDLE_H / 2f, 0f, PADDLE_Y + PADDLE_H / 2f,
            Color.parseColor("#FFAA7C"), Color.parseColor("#F27848"),
            Shader.TileMode.CLAMP
        )
    }
    private val paddleWidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = LinearGradient(
            0f, PADDLE_Y - PADDLE_H / 2f, 0f, PADDLE_Y + PADDLE_H / 2f,
            Color.parseColor("#FFCF73"), Color.parseColor("#EBA034"),
            Shader.TileMode.CLAMP
        )
    }
    private val paddleGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val aimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
        color = Color.argb(95, 210, 224, 245)
        pathEffect = DashPathEffect(floatArrayOf(4f, 7f), 0f)
    }
    private val dividerPaint = Paint().apply {
        color = Color.argb(22, 185, 199, 219)
        strokeWidth = 1f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = monoTypeface
    }
    private val boldTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = monoBold
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    // ---------- Game Loop Thread ----------
    private val stateLock = Any()
    @Volatile
    private var running = false
    private var gameThread: Thread? = null

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        buildStage(3) // Start directly on STAGE 12 (3,379 bricks)
    }

    fun setTargetRefreshRate(hz: Float) {
        targetRefreshHz = hz.coerceAtLeast(60f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && holder.surface?.isValid == true) {
            try {
                holder.surface.setFrameRate(
                    targetRefreshHz,
                    android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                )
            } catch (_: Exception) {
            }
        }
    }

    fun onHostResume() {
        sound.start()
        if (holder.surface?.isValid == true) startLoop()
    }

    fun onHostPause() {
        stopLoop()
        synchronized(stateLock) {
            if (mode == Mode.PLAYING) {
                modeBeforePause = Mode.PLAYING
                mode = Mode.PAUSED
            }
        }
        sound.stop()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                holder.surface.setFrameRate(
                    targetRefreshHz,
                    android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                )
            } catch (_: Exception) {
            }
        }
        onRequestRefreshRate(targetRefreshHz)
        startLoop()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        viewW = width.toFloat().coerceAtLeast(1f)
        viewH = height.toFloat().coerceAtLeast(1f)
        val sx = viewW / VW
        val sy = viewH / VH
        scale = min(sx, sy)
        offsetX = (viewW - VW * scale) * 0.5f
        offsetY = (viewH - VH * scale) * 0.5f
        updateGestureExclusion(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopLoop()
    }

    /**
     * Exclude left and right edges around the paddle play lane from Android's edge Back gesture
     * (Android allows up to 200dp per edge — perfect for full-width paddle dragging).
     */
    private fun updateGestureExclusion(width: Int, height: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val maxExclPx = (200f * resources.displayMetrics.density).toInt()
        val bandTop = (offsetY + (PADDLE_Y - 120f) * scale).toInt().coerceAtLeast(0)
        val bandBot = min(height, bandTop + maxExclPx)
        val edgeW = (48f * resources.displayMetrics.density).toInt().coerceAtMost(width / 3)
        if (bandBot > bandTop && edgeW > 0) {
            systemGestureExclusionRects = listOf(
                Rect(0, bandTop, edgeW, bandBot),
                Rect(width - edgeW, bandTop, width, bandBot)
            )
        }
    }

    private fun startLoop() {
        if (running) return
        running = true
        gameThread = Thread({
            var lastNs = System.nanoTime()
            var fpsAccum = 0f
            var fpsFrames = 0
            while (running) {
                val nowNs = System.nanoTime()
                val rawDt = (nowNs - lastNs) * 1e-9f
                lastNs = nowNs
                val dt = rawDt.coerceIn(0.001f, 0.033f)

                fpsAccum += rawDt
                fpsFrames++
                if (fpsAccum >= 0.5f) {
                    measuredFps = fpsFrames / fpsAccum
                    fpsAccum = 0f
                    fpsFrames = 0
                }

                synchronized(stateLock) {
                    update(dt)
                }

                val canvas = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        holder.lockHardwareCanvas()
                    } else {
                        holder.lockCanvas()
                    }
                } catch (_: Exception) {
                    null
                }

                if (canvas != null) {
                    try {
                        synchronized(stateLock) {
                            render(canvas)
                        }
                    } finally {
                        try {
                            holder.unlockCanvasAndPost(canvas)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }, "CoreBreakRender").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun stopLoop() {
        running = false
        gameThread?.join(400)
        gameThread = null
    }

    // ---------- Stage Build & Offscreen Brick Bitmap ----------
    private fun buildStage(index: Int) {
        stageIndex = (index + StageData.STAGES.size) % StageData.STAGES.size
        stage = StageData.STAGES[stageIndex]

        val g = stage.gateHalfW
        gateY = RING_CY + sqrt(RING_R * RING_R - g * g)
        gateLeftX = RING_CX - g
        gateRightX = RING_CX + g
        gateGapDeg = Math.toDegrees(asin((g / RING_R).toDouble())).toFloat()

        hasBlockers = stage.blockers.isNotEmpty()
        if (hasBlockers) {
            blockerTopY = Float.MAX_VALUE
            blockerBottomY = -Float.MAX_VALUE
            for (bl in stage.blockers) {
                blockerTopY = min(blockerTopY, bl.y - bl.h * 0.5f)
                blockerBottomY = max(blockerBottomY, bl.y + bl.h * 0.5f)
            }
        } else {
            blockerTopY = gateY - 12f
            blockerBottomY = gateY - 12f
        }

        val maxR = floor(stage.circleR).toInt()
        val minY = -maxR
        val maxY = stage.cutY
        val minX = -maxR
        val maxX = maxR
        gridCols = maxX - minX + 1
        gridRows = maxY - minY + 1

        val p = stage.pitch
        val brickSize = p - stage.brickGap
        gridLeft = RING_CX - (gridCols * p) * 0.5f
        gridTop = RING_CY + (minY - 0.5f) * p
        gridBottom = gridTop + gridRows * p

        val totalCells = gridCols * gridRows
        grid = ByteArray(totalCells)
        brickColors = IntArray(totalCells)
        totalBricks = 0
        clearedBricks = 0

        val bmpW = ceil(gridCols * p).toInt().coerceAtLeast(1)
        val bmpH = ceil(gridRows * p).toInt().coerceAtLeast(1)
        brickBitmap?.recycle()
        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        val bc = Canvas(bmp)
        bc.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val rSq = stage.circleR * stage.circleR
        val halfGap = stage.brickGap * 0.5f
        val drawPaint = Paint().apply { style = Paint.Style.FILL }

        for (row in 0 until gridRows) {
            val ry = minY + row
            for (col in 0 until gridCols) {
                val rx = minX + col
                if (rx * rx + ry * ry <= rSq) {
                    val idx = row * gridCols + col
                    grid[idx] = 1
                    totalBricks++
                    val colInt = StageData.computeBrickColor(rx, ry, stage.circleR, stage.cutY, stage.palette)
                    brickColors[idx] = colInt
                    drawPaint.color = colInt
                    val left = col * p + halfGap
                    val top = row * p + halfGap
                    bc.drawRect(left, top, left + brickSize, top + brickSize, drawPaint)
                }
            }
        }
        brickBitmap = bmp
        brickCanvas = bc

        attempt = 1
        wideTimer = 0f
        slowTimer = 0f
        paddleX = RING_CX
        paddleTargetX = RING_CX
        paddleW = PADDLE_BASE_W
        paddleFlash = 0f
        powerups.clear()
        popups.clear()
        particleCount = 0
        breachedThisAttempt = false
        breachFlash = 0f
        bricksSinceBreach = 0
        guaranteedX3Dropped = false
        guaranteedHelperDropped = false
        stageElapsed = 0f
        spawnReadyBall()
    }

    private fun spawnBall(x: Float, y: Float, vx: Float, vy: Float, inside: Boolean): Boolean {
        if (ballCount >= MAX_BALLS) return false
        val i = ballCount++
        bx[i] = x; by[i] = y
        bvx[i] = vx; bvy[i] = vy
        bpx[i] = x; bpy[i] = y
        bp2x[i] = x; bp2y[i] = y
        bInside[i] = inside
        return true
    }

    private fun removeBall(i: Int) {
        val last = --ballCount
        if (i != last) {
            bx[i] = bx[last]; by[i] = by[last]
            bvx[i] = bvx[last]; bvy[i] = bvy[last]
            bpx[i] = bpx[last]; bpy[i] = bpy[last]
            bp2x[i] = bp2x[last]; bp2y[i] = bp2y[last]
            bInside[i] = bInside[last]
        }
    }

    private fun spawnReadyBall() {
        ballCount = 0
        spawnBall(paddleX, PADDLE_Y - PADDLE_H * 0.5f - BALL_RADIUS - 3f, 0f, 0f, false)
        mode = Mode.READY
        breachedThisAttempt = false
        aimAngle = -HALF_PI
    }

    private fun getTargetSpeed(insideCore: Boolean): Float {
        val slowMul = if (slowTimer > 0f) SLOW_FACTOR else 1f
        val coreBoost = if (insideCore) 1.08f else 1f
        return stage.baseSpeed * slowMul * coreBoost
    }

    private fun launchBall() {
        if (mode != Mode.READY) return
        val spd = getTargetSpeed(false)
        val steer = ((RING_CX - paddleX) * 0.0022f).coerceIn(-0.28f, 0.28f)
        val jitter = ((Math.random() - 0.5) * 0.045).toFloat()
        val ang = -HALF_PI + steer + jitter
        if (ballCount == 0) spawnReadyBall()
        bx[0] = paddleX
        by[0] = PADDLE_Y - PADDLE_H * 0.5f - BALL_RADIUS - 3f
        bvx[0] = cos(ang) * spd
        bvy[0] = sin(ang) * spd
        bpx[0] = bx[0]; bpy[0] = by[0]
        bp2x[0] = bx[0]; bp2y[0] = by[0]
        bInside[0] = false
        mode = Mode.PLAYING
        paddleFlash = 0.75f
        sound.paddle()
        haptics.paddle()
    }

    private fun spawnSparks(x: Float, y: Float, color: Int, count: Int) {
        repeat(count) {
            if (particleCount >= MAX_PARTICLES) return
            val ang = (Math.random() * 2.0 * PI).toFloat()
            val spd = 45f + (Math.random() * 145.0).toFloat()
            val idx = particleCount++
            px[idx] = x; py[idx] = y
            pvx[idx] = cos(ang) * spd
            pvy[idx] = sin(ang) * spd
            val life = 0.22f + (Math.random() * 0.18).toFloat()
            pLife[idx] = life
            pMaxLife[idx] = life
            pSize[idx] = 1.8f + (Math.random() * 1.6).toFloat()
            pColor[idx] = color
        }
    }

    private fun addPopup(label: String, sub: String, color: Int, y: Float) {
        popups.add(Popup(label, sub, color, y, 1.15f, 1.15f))
        if (popups.size > 4) popups.removeAt(0)
    }

    private fun maybeDropPowerup(x: Float, y: Float) {
        if (powerups.size >= MAX_POWERUPS) return
        val type: String? = when {
            !guaranteedX3Dropped && bricksSinceBreach >= 12 -> {
                guaranteedX3Dropped = true; "x3"
            }
            !guaranteedHelperDropped && bricksSinceBreach >= 28 -> {
                guaranteedHelperDropped = true; if (Math.random() < 0.55) "W" else "S"
            }
            else -> {
                val chance = when {
                    ballCount < 6 -> 0.028
                    ballCount < 40 -> 0.014
                    ballCount < 140 -> 0.008
                    else -> 0.004
                }
                if (Math.random() < chance) {
                    val roll = Math.random()
                    when {
                        ballCount < MAX_BALLS && roll < 0.42 -> "x3"
                        roll < 0.72 -> "W"
                        else -> "S"
                    }
                } else null
            }
        }
        if (type != null) {
            powerups.add(PowerUp(type, x.coerceIn(40f, VW - 40f), y, 134f + (Math.random() * 22.0).toFloat()))
        }
    }

    private fun activatePowerup(type: String) {
        sound.powerup(type)
        haptics.powerup()
        when (type) {
            "x3" -> {
                val prev = ballCount
                if (prev == 0) return
                // Prioritize splitting balls already inside the core
                val order = IntArray(prev)
                var pos = 0
                for (i in 0 until prev) if (bInside[i]) order[pos++] = i
                for (i in 0 until prev) if (!bInside[i]) order[pos++] = i
                val budget = MAX_BALLS - prev
                var added = 0
                for (k in 0 until prev) {
                    if (added >= budget) break
                    val src = order[k]
                    val sx = bx[src]; val sy = by[src]
                    val inside = bInside[src]
                    val baseAng = kotlin.math.atan2(bvy[src], bvx[src])
                    val spd = getTargetSpeed(inside)
                    for (off in floatArrayOf(-0.26f, 0.26f)) {
                        if (added >= budget) break
                        val a = baseAng + off + ((Math.random() - 0.5) * 0.06).toFloat()
                        if (spawnBall(sx, sy, cos(a) * spd, sin(a) * spd, inside)) {
                            added++
                        }
                    }
                }
                addPopup("x3", "$prev > $ballCount", Color.parseColor("#45D17D"), RING_CY + 10f)
            }
            "W" -> {
                wideTimer = min(10f, wideTimer + WIDE_DURATION)
                addPopup("WIDE", "5s", Color.parseColor("#F4B644"), RING_CY + 52f)
            }
            else -> {
                slowTimer = min(12f, slowTimer + SLOW_DURATION)
                addPopup("SLOW", "6s", Color.parseColor("#4EA8FF"), RING_CY + 52f)
            }
        }
    }

    private fun preventHorizontalTrap(i: Int) {
        val vx = bvx[i]; val vy = bvy[i]
        val spd = sqrt(vx * vx + vy * vy)
        if (spd < 1f) return
        val minVy = spd * 0.19f
        if (abs(vy) < minVy) {
            val signY = if (vy >= 0f) 1f else -1f
            val signX = if (vx >= 0f) 1f else -1f
            bvy[i] = signY * minVy
            bvx[i] = signX * sqrt(max(0f, spd * spd - bvy[i] * bvy[i]))
        }
    }

    private fun collideCapsuleSegment(i: Int, ax: Float, ay: Float, bx2: Float, by2: Float, radius: Float) {
        val abx = bx2 - ax
        val aby = by2 - ay
        val abLenSq = abx * abx + aby * aby
        val t = if (abLenSq > 0f) {
            (((bx[i] - ax) * abx + (by[i] - ay) * aby) / abLenSq).coerceIn(0f, 1f)
        } else 0f
        val cx = ax + abx * t
        val cy = ay + aby * t
        val dx = bx[i] - cx
        val dy = by[i] - cy
        val distSq = dx * dx + dy * dy
        val minDist = BALL_RADIUS + radius
        if (distSq >= minDist * minDist) return

        val dist = sqrt(distSq).coerceAtLeast(0.0001f)
        val nx = dx / dist
        val ny = dy / dist
        val overlap = minDist - dist
        bx[i] += nx * overlap
        by[i] += ny * overlap

        val vn = bvx[i] * nx + bvy[i] * ny
        if (vn < 0f) {
            // Smooth upward bottle-mouth funneling when grazing lower tip of gate post
            if (bvy[i] < 0f && t > 0.72f && abs(bx[i] - RING_CX) <= stage.gateHalfW + 3.5f) {
                val spd = sqrt(bvx[i] * bvx[i] + bvy[i] * bvy[i]).coerceAtLeast(stage.baseSpeed)
                val inward = if (bx[i] < RING_CX) 1f else -1f
                bvx[i] = inward * spd * 0.24f
                bvy[i] = -spd * 0.97f
                sound.wall(true)
                haptics.gatePost()
                return
            }
            bvx[i] -= 2f * vn * nx
            bvy[i] -= 2f * vn * ny
            preventHorizontalTrap(i)
            sound.wall(true)
            haptics.gatePost()
            if (ballCount < 40) spawnSparks(cx, cy, Color.parseColor("#D6E4F7"), 2)
        }
    }

    private fun collideBlocker(i: Int, bl: Blocker) {
        val halfW = bl.w * 0.5f
        val halfH = bl.h * 0.5f
        val closestX = bx[i].coerceIn(bl.x - halfW, bl.x + halfW)
        val closestY = by[i].coerceIn(bl.y - halfH, bl.y + halfH)
        val dx = bx[i] - closestX
        val dy = by[i] - closestY
        val distSq = dx * dx + dy * dy
        if (distSq >= BALL_RADIUS * BALL_RADIUS) return

        val hitUnderside = dy > 0f && abs(dy) >= abs(dx) && bvy[i] < 0f
        if (distSq > 0.00001f) {
            val dist = sqrt(distSq)
            val nx = dx / dist
            val ny = dy / dist
            bx[i] += nx * (BALL_RADIUS - dist)
            by[i] += ny * (BALL_RADIUS - dist)
            val vn = bvx[i] * nx + bvy[i] * ny
            if (vn < 0f) {
                bvx[i] -= 2f * vn * nx
                bvy[i] -= 2f * vn * ny
            }
        } else {
            val ox = halfW + BALL_RADIUS - abs(bx[i] - bl.x)
            val oy = halfH + BALL_RADIUS - abs(by[i] - bl.y)
            if (ox < oy) {
                bx[i] += if (bx[i] < bl.x) -ox else ox
                bvx[i] = -bvx[i]
            } else {
                by[i] += if (by[i] < bl.y) -oy else oy
                bvy[i] = -bvy[i]
            }
        }

        // Deflect upward entering balls sideways into the core instead of straight back down the neck
        if (hitUnderside) {
            val spd = sqrt(bvx[i] * bvx[i] + bvy[i] * bvy[i]).coerceAtLeast(stage.baseSpeed)
            val relX = (bx[i] - bl.x) / halfW
            val dir = if (abs(relX) > 0.04f) (if (relX > 0f) 1f else -1f) else (if (bvx[i] >= 0f) 1f else -1f)
            val sideFrac = (0.72f + abs(relX) * 0.25f).coerceIn(0.68f, 0.88f)
            bvx[i] = dir * spd * sideFrac
            bvy[i] = abs(spd * sqrt(max(0.12f, 1f - sideFrac * sideFrac)))
        }
        preventHorizontalTrap(i)
        sound.wall(false)
    }

    private fun collideBrickGrid(i: Int) {
        val p = stage.pitch
        val x = bx[i]; val y = by[i]
        val minCol = floor((x - BALL_RADIUS - gridLeft) / p).toInt()
        val maxCol = floor((x + BALL_RADIUS - gridLeft) / p).toInt()
        val minRow = floor((y - BALL_RADIUS - gridTop) / p).toInt()
        val maxRow = floor((y + BALL_RADIUS - gridTop) / p).toInt()
        if (maxCol < 0 || minCol >= gridCols || maxRow < 0 || minRow >= gridRows) return

        val c0 = max(0, minCol)
        val c1 = min(gridCols - 1, maxCol)
        val r0 = max(0, minRow)
        val r1 = min(gridRows - 1, maxRow)

        var bestIdx = -1
        var bestRow = 0
        var bestCol = 0
        var bestDistSq = BALL_RADIUS * BALL_RADIUS
        var bestCx = 0f
        var bestCy = 0f

        for (r in r0..r1) {
            val cellTop = gridTop + r * p
            val cellBottom = cellTop + p
            val rowOff = r * gridCols
            for (c in c0..c1) {
                val idx = rowOff + c
                if (grid[idx] == 0.toByte()) continue
                val cellLeft = gridLeft + c * p
                val cx = x.coerceIn(cellLeft, cellLeft + p)
                val cy = y.coerceIn(cellTop, cellBottom)
                val dx = x - cx
                val dy = y - cy
                val dSq = dx * dx + dy * dy
                if (dSq < bestDistSq) {
                    bestDistSq = dSq
                    bestIdx = idx
                    bestRow = r
                    bestCol = c
                    bestCx = cx
                    bestCy = cy
                }
            }
        }
        if (bestIdx == -1) return

        grid[bestIdx] = 0
        clearedBricks++
        bricksSinceBreach++
        brickCanvas?.drawRect(bestCol * p, bestRow * p, (bestCol + 1) * p, (bestRow + 1) * p, brickClearPaint)

        val brickX = gridLeft + (bestCol + 0.5f) * p
        val brickY = gridTop + (bestRow + 0.5f) * p

        val dx = x - bestCx
        val dy = y - bestCy
        if (bestDistSq > 0.0001f) {
            val dist = sqrt(bestDistSq)
            if (abs(dx) > abs(dy)) {
                bvx[i] = if (dx > 0f) abs(bvx[i]) else -abs(bvx[i])
                bx[i] += if (dx > 0f) (BALL_RADIUS - dist) else -(BALL_RADIUS - dist)
            } else {
                bvy[i] = if (dy > 0f) abs(bvy[i]) else -abs(bvy[i])
                by[i] += if (dy > 0f) (BALL_RADIUS - dist) else -(BALL_RADIUS - dist)
            }
        } else {
            if (abs(x - brickX) > abs(y - brickY)) bvx[i] = -bvx[i] else bvy[i] = -bvy[i]
        }

        if (ballCount < 70) {
            spawnSparks(brickX, brickY, brickColors[bestIdx], if (ballCount > 28) 1 else 2)
        }
        sound.brick(clearedBricks.toFloat() / totalBricks.coerceAtLeast(1), ballCount)
        haptics.brick(ballCount)
        maybeDropPowerup(brickX, brickY)

        if (clearedBricks >= totalBricks) {
            mode = Mode.CLEARED
            sound.clear()
            haptics.clear()
            repeat(55) {
                val ang = (Math.random() * 2.0 * PI).toFloat()
                val rad = (Math.random() * (RING_R - 20f)).toFloat()
                spawnSparks(RING_CX + cos(ang) * rad, RING_CY + sin(ang) * rad, Color.parseColor("#FCE2CA"), 1)
            }
        }
    }

    // ---------- Physics Update ----------
    private fun update(dt: Float) {
        globalTime += dt
        breachFlash = max(0f, breachFlash - dt * 1.9f)
        paddleFlash = max(0f, paddleFlash - dt * 3.5f)

        if (wideTimer > 0f) wideTimer = max(0f, wideTimer - dt)
        val targetW = if (wideTimer > 0f) PADDLE_WIDE_W else PADDLE_BASE_W
        paddleW += (targetW - paddleW) * min(1f, dt * 14f)

        val halfW = paddleW * 0.5f
        val clampedTarget = paddleTargetX.coerceIn(halfW + 10f, VW - halfW - 10f)
        paddleX += (clampedTarget - paddleX) * min(1f, dt * 28f)

        if (slowTimer > 0f) slowTimer = max(0f, slowTimer - dt)

        // Update particles
        var pi = particleCount - 1
        while (pi >= 0) {
            px[pi] += pvx[pi] * dt
            py[pi] += pvy[pi] * dt
            pvy[pi] += 120f * dt
            pLife[pi] -= dt
            if (pLife[pi] <= 0f) {
                val last = --particleCount
                if (pi != last) {
                    px[pi] = px[last]; py[pi] = py[last]
                    pvx[pi] = pvx[last]; pvy[pi] = pvy[last]
                    pLife[pi] = pLife[last]; pMaxLife[pi] = pMaxLife[last]
                    pSize[pi] = pSize[last]; pColor[pi] = pColor[last]
                }
            }
            pi--
        }

        // Update popups
        var popI = popups.size - 1
        while (popI >= 0) {
            val pp = popups[popI]
            pp.y -= 18f * dt
            pp.life -= dt
            if (pp.life <= 0f) popups.removeAt(popI)
            popI--
        }

        when (mode) {
            Mode.PAUSED, Mode.STAGES, Mode.CLEARED -> return
            Mode.READY -> {
                if (ballCount > 0) {
                    bx[0] = paddleX
                    by[0] = PADDLE_Y - PADDLE_H * 0.5f - BALL_RADIUS - 3f
                    bpx[0] = bx[0]; bpy[0] = by[0]
                    bp2x[0] = bx[0]; bp2y[0] = by[0]
                    aimAngle = -HALF_PI + ((RING_CX - paddleX) * 0.0022f).coerceIn(-0.28f, 0.28f)
                }
                return
            }
            Mode.RESPAWN -> {
                respawnTimer -= dt
                if (respawnTimer <= 0f) {
                    attempt++
                    spawnReadyBall()
                    launchBall()
                }
                return
            }
            Mode.PLAYING -> {}
        }

        stageElapsed += dt

        // Power-up falling & catch
        var pui = powerups.size - 1
        while (pui >= 0) {
            val pu = powerups[pui]
            pu.y += pu.vy * (if (slowTimer > 0f) 0.72f else 1f) * dt
            if (abs(pu.x - paddleX) <= paddleW * 0.5f + pu.size * 0.65f &&
                abs(pu.y - PADDLE_Y) <= PADDLE_H * 0.5f + pu.size * 0.7f
            ) {
                activatePowerup(pu.type)
                paddleFlash = 1f
                val c = when (pu.type) {
                    "x3" -> Color.parseColor("#45D17D")
                    "W" -> Color.parseColor("#F4B644")
                    else -> Color.parseColor("#4EA8FF")
                }
                spawnSparks(pu.x, pu.y, c, 8)
                powerups.removeAt(pui)
            } else if (pu.y > VH + 30f) {
                powerups.removeAt(pui)
            }
            pui--
        }

        // Normalize ball speeds
        val spdOut = getTargetSpeed(false)
        val spdIn = getTargetSpeed(true)
        for (i in 0 until ballCount) {
            val target = if (bInside[i]) spdIn else spdOut
            val spdSq = bvx[i] * bvx[i] + bvy[i] * bvy[i]
            if (spdSq < 0.01f) {
                bvx[i] = 0f; bvy[i] = -target
            } else {
                val inv = target / sqrt(spdSq)
                bvx[i] *= inv; bvy[i] *= inv
            }
        }

        val maxSpeed = max(spdOut, spdIn)
        val substeps = ceil((maxSpeed * dt) / 1.8f).toInt().coerceIn(2, 6)
        val sdt = dt / substeps

        val ringRSq = RING_R * RING_R
        val innerR = RING_R - BALL_RADIUS
        val innerRSq = innerR * innerR
        val outerR = RING_R + BALL_RADIUS
        val outerRSq = outerR * outerR
        val outerExitRSq = (RING_R + BALL_RADIUS * 2f) * (RING_R + BALL_RADIUS * 2f)
        val gHalfW = stage.gateHalfW
        val gExitHalfW = gHalfW * 0.52f
        val gateTop = gateY - 12f
        val gateBot = gateY + POST_LEN + 12f
        val funnelBot = gateY + POST_LEN + 54f
        val paddleTop = PADDLE_Y - PADDLE_H * 0.5f - BALL_RADIUS - 2f
        val paddleBot = PADDLE_Y + PADDLE_H * 0.5f + BALL_RADIUS + 6f
        val blCheckTop = blockerTopY - BALL_RADIUS - 6f
        val blCheckBot = blockerBottomY + BALL_RADIUS + 6f
        val gridCheckBot = gridBottom + BALL_RADIUS + 4f

        // Snapshot trails once per frame
        for (i in 0 until ballCount) {
            bp2x[i] = bpx[i]; bp2y[i] = bpy[i]
            bpx[i] = bx[i]; bpy[i] = by[i]
        }

        for (s in 0 until substeps) {
            var i = ballCount - 1
            while (i >= 0) {
                val pdx = bx[i] - RING_CX
                val pdy = by[i] - RING_CY
                val prevInside = (pdx * pdx + pdy * pdy) < ringRSq

                // Gentle bottle-mouth funnel guidance from outside
                if (!prevInside && bvy[i] < -80f && by[i] >= gateY - 4f && by[i] <= funnelBot) {
                    val offX = RING_CX - bx[i]
                    if (abs(offX) <= gHalfW + 15f) {
                        bvx[i] += offX * 5.2f * sdt
                        val sp = sqrt(bvx[i] * bvx[i] + bvy[i] * bvy[i]).coerceAtLeast(1f)
                        val inv = spdOut / sp
                        bvx[i] *= inv; bvy[i] *= inv
                    }
                }

                bx[i] += bvx[i] * sdt
                by[i] += bvy[i] * sdt

                // Viewport walls
                if (bx[i] - BALL_RADIUS < 2f) {
                    bx[i] = 2f + BALL_RADIUS
                    bvx[i] = abs(bvx[i])
                    if (!prevInside && by[i] < RING_CY + 90f) {
                        val sp = sqrt(bvx[i] * bvx[i] + bvy[i] * bvy[i]).coerceAtLeast(spdOut)
                        if (bvy[i] < sp * 0.48f) {
                            bvy[i] = sp * 0.52f
                            bvx[i] = sqrt(max(0f, sp * sp - bvy[i] * bvy[i]))
                        }
                    }
                    sound.wall(false)
                } else if (bx[i] + BALL_RADIUS > VW - 2f) {
                    bx[i] = VW - 2f - BALL_RADIUS
                    bvx[i] = -abs(bvx[i])
                    if (!prevInside && by[i] < RING_CY + 90f) {
                        val sp = sqrt(bvx[i] * bvx[i] + bvy[i] * bvy[i]).coerceAtLeast(spdOut)
                        if (bvy[i] < sp * 0.48f) {
                            bvy[i] = sp * 0.52f
                            bvx[i] = -sqrt(max(0f, sp * sp - bvy[i] * bvy[i]))
                        }
                    }
                    sound.wall(false)
                }
                if (by[i] - BALL_RADIUS < 2f) {
                    by[i] = 2f + BALL_RADIUS
                    bvy[i] = abs(bvy[i])
                    sound.wall(false)
                }

                // Bottom miss
                if (by[i] - BALL_RADIUS > VH + 24f) {
                    removeBall(i)
                    i--
                    continue
                }

                // Paddle bounce
                if (bvy[i] > 0f && by[i] >= paddleTop && by[i] <= paddleBot &&
                    abs(bx[i] - paddleX) <= paddleW * 0.5f + BALL_RADIUS
                ) {
                    val t = ((bx[i] - paddleX) / (paddleW * 0.5f)).coerceIn(-1f, 1f)
                    val ang = -HALF_PI + t * 1.04f
                    bvx[i] = cos(ang) * spdOut
                    bvy[i] = sin(ang) * spdOut
                    by[i] = PADDLE_Y - PADDLE_H * 0.5f - BALL_RADIUS
                    paddleFlash = max(paddleFlash, 0.78f)
                    sound.paddle()
                    haptics.paddle()
                }

                // Gate posts
                if (by[i] >= gateTop && by[i] <= gateBot) {
                    collideCapsuleSegment(i, gateLeftX, gateY, gateLeftX, gateY + POST_LEN, POST_RADIUS)
                    collideCapsuleSegment(i, gateRightX, gateY, gateRightX, gateY + POST_LEN, POST_RADIUS)
                }

                // Circular ring wall with guided outside bounce + one-way inside retention
                val dx = bx[i] - RING_CX
                val dy = by[i] - RING_CY
                val dSq = dx * dx + dy * dy
                if (prevInside) {
                    if (dSq > innerRSq) {
                        val sp = sqrt(bvx[i] * bvx[i] + bvy[i] * bvy[i]).coerceAtLeast(spdIn)
                        val canExit = dy > 0f && abs(dx) < gExitHalfW && bvy[i] > sp * 0.65f
                        if (!canExit) {
                            val dist = sqrt(dSq).coerceAtLeast(0.0001f)
                            val nx = dx / dist; val ny = dy / dist
                            bx[i] = RING_CX + nx * innerR
                            by[i] = RING_CY + ny * innerR
                            val vn = bvx[i] * nx + bvy[i] * ny
                            if (vn > 0f) {
                                bvx[i] -= 2f * vn * nx
                                bvy[i] -= 2f * vn * ny
                                preventHorizontalTrap(i)
                                sound.wall(false)
                            }
                        }
                    }
                } else {
                    if (dSq < outerRSq) {
                        val enteringMouth = dy > 0f && abs(dx) < gHalfW - BALL_RADIUS * 0.15f
                        if (!enteringMouth) {
                            val dist = sqrt(dSq).coerceAtLeast(0.0001f)
                            val nx = dx / dist; val ny = dy / dist
                            bx[i] = RING_CX + nx * outerR
                            by[i] = RING_CY + ny * outerR
                            val vn = bvx[i] * nx + bvy[i] * ny
                            if (vn < 0f) {
                                bvx[i] -= 2f * vn * nx
                                bvy[i] -= 2f * vn * ny
                                val sp = sqrt(bvx[i] * bvx[i] + bvy[i] * bvy[i]).coerceAtLeast(spdOut)
                                val minDownVy = sp * 0.58f
                                if (bvy[i] < minDownVy) {
                                    val signX = if (bvx[i] >= 0f) 1f else -1f
                                    bvy[i] = minDownVy
                                    bvx[i] = signX * sqrt(max(0f, sp * sp - bvy[i] * bvy[i]))
                                }
                                if (dy > 0f && abs(dx) < gHalfW + 34f) {
                                    bvx[i] *= 0.65f
                                    val nsp = sqrt(bvx[i] * bvx[i] + bvy[i] * bvy[i]).coerceAtLeast(spdOut)
                                    bvx[i] = (bvx[i] / nsp) * spdOut
                                    bvy[i] = abs((bvy[i] / nsp) * spdOut)
                                }
                                sound.wall(false)
                            }
                        }
                    }
                }

                // Inner blocker(s)
                if (hasBlockers && by[i] >= blCheckTop && by[i] <= blCheckBot) {
                    for (k in stage.blockers.indices) {
                        collideBlocker(i, stage.blockers[k])
                    }
                }

                // Brick grid
                if (by[i] <= gridCheckBot) {
                    collideBrickGrid(i)
                }

                // Inside/breach state
                val ndx = bx[i] - RING_CX
                val ndy = by[i] - RING_CY
                val ndSq = ndx * ndx + ndy * ndy
                if (!bInside[i] && ndSq < innerRSq) {
                    bInside[i] = true
                } else if (bInside[i] && ndSq > outerExitRSq) {
                    bInside[i] = false
                }
                if (bInside[i] && !breachedThisAttempt && (by[i] < blockerTopY - 2f || bricksSinceBreach > 0)) {
                    breachedThisAttempt = true
                    breachFlash = 1f
                    sound.breach()
                    haptics.breach()
                    addPopup("BREACH", "IN THE CORE", Color.parseColor("#CDE4FF"), gateY - 38f)
                    spawnSparks(RING_CX, gateY, Color.parseColor("#DFF0FF"), 12)
                }

                i--
            }
            if (mode == Mode.CLEARED) break
        }

        if (ballCount == 0 && mode == Mode.PLAYING) {
            powerups.clear()
            sound.miss()
            mode = Mode.RESPAWN
            respawnTimer = 0.28f
        }
    }

    // ---------- Rendering ----------
    private fun render(canvas: Canvas) {
        canvas.drawRect(0f, 0f, viewW, viewH, outerBgPaint)
        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(scale, scale)

        // Playfield background + cached radial glow
        canvas.drawRect(0f, 0f, VW, VH, bgPaint)
        canvas.drawRect(RING_CX - RING_R * 1.2f, RING_CY - RING_R * 1.2f, RING_CX + RING_R * 1.2f, RING_CY + RING_R * 1.2f, glowPaint)

        // Offscreen brick bitmap (single draw call!)
        brickBitmap?.let { canvas.drawBitmap(it, gridLeft, gridTop, brickDrawPaint) }

        // Breach ring flash
        if (breachFlash > 0.01f) {
            ringPaint.color = Color.argb((breachFlash * 120).toInt(), 210, 234, 255)
            ringPaint.strokeWidth = 4.5f + (1f - breachFlash) * 7f
            canvas.drawCircle(RING_CX, RING_CY, RING_R, ringPaint)
        }

        // Main circular ring with bottom gate notch
        ringPaint.color = if (breachFlash > 0.1f) Color.parseColor("#EEF6FF") else Color.parseColor("#B9C7DB")
        ringPaint.strokeWidth = 1.7f
        canvas.drawArc(ringRect, 90f + gateGapDeg, 360f - gateGapDeg * 2f, false, ringPaint)

        // Bottleneck gate posts
        postPaint.color = if (breachFlash > 0.1f) Color.WHITE else Color.parseColor("#D0DCEF")
        canvas.drawLine(gateLeftX, gateY, gateLeftX, gateY + POST_LEN, postPaint)
        canvas.drawLine(gateRightX, gateY, gateRightX, gateY + POST_LEN, postPaint)

        // Gate mouth breathing cue before breach
        if (!breachedThisAttempt && mode != Mode.CLEARED) {
            val alpha = ((0.2f + 0.14f * sin(globalTime * 4.2f)) * 255).toInt()
            gateBreathPaint.color = Color.argb(alpha, 205, 224, 255)
            canvas.drawRect(gateLeftX + 2f, gateY - 1f, gateRightX - 2f, gateY + 1.8f, gateBreathPaint)
        }

        // Inner blocker bar(s)
        for (bl in stage.blockers) {
            tmpRect.set(bl.x - bl.w * 0.5f, bl.y - bl.h * 0.5f, bl.x + bl.w * 0.5f, bl.y + bl.h * 0.5f)
            canvas.drawRoundRect(tmpRect, 2.5f, 2.5f, blockerFillPaint)
            canvas.drawRoundRect(tmpRect, 2.5f, 2.5f, blockerStrokePaint)
        }

        // Falling power-ups
        for (pu in powerups) {
            val half = pu.size * 0.5f
            val border = when (pu.type) {
                "x3" -> Color.parseColor("#45D17D")
                "W" -> Color.parseColor("#F4B644")
                else -> Color.parseColor("#4EA8FF")
            }
            val fill = when (pu.type) {
                "x3" -> Color.argb(240, 13, 42, 27)
                "W" -> Color.argb(240, 44, 31, 8)
                else -> Color.argb(240, 11, 32, 58)
            }
            val glow = Color.argb(56, Color.red(border), Color.green(border), Color.blue(border))
            fillPaint.color = glow
            canvas.drawRect(pu.x - half - 3f, pu.y - half - 3f, pu.x + half + 3f, pu.y + half + 3f, fillPaint)

            tmpRect.set(pu.x - half, pu.y - half, pu.x + half, pu.y + half)
            fillPaint.color = fill
            canvas.drawRoundRect(tmpRect, 4f, 4f, fillPaint)
            strokePaint.color = border
            strokePaint.strokeWidth = 1.6f
            canvas.drawRoundRect(tmpRect, 4f, 4f, strokePaint)

            boldTextPaint.color = Color.WHITE
            boldTextPaint.textSize = 10.5f
            boldTextPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(pu.type, pu.x, pu.y + 3.8f, boldTextPaint)
        }

        // Batched Ball Trails (1–2 native drawLines calls total!)
        if (ballCount > 0) {
            val slowTint = slowTimer > 0f
            if (ballCount > 70) {
                var off = 0
                for (i in 0 until ballCount) {
                    trailLines1[off++] = bpx[i]
                    trailLines1[off++] = bpy[i]
                    trailLines1[off++] = bx[i]
                    trailLines1[off++] = by[i]
                }
                trailFrontPaint.strokeWidth = 1.2f
                trailFrontPaint.color = if (slowTint) Color.argb(66, 148, 208, 255) else Color.argb(62, 255, 255, 255)
                canvas.drawLines(trailLines1, 0, off, trailFrontPaint)
            } else {
                var off1 = 0
                var off2 = 0
                for (i in 0 until ballCount) {
                    trailLines1[off1++] = bp2x[i]
                    trailLines1[off1++] = bp2y[i]
                    trailLines1[off1++] = bpx[i]
                    trailLines1[off1++] = bpy[i]
                    trailLines2[off2++] = bpx[i]
                    trailLines2[off2++] = bpy[i]
                    trailLines2[off2++] = bx[i]
                    trailLines2[off2++] = by[i]
                }
                trailBackPaint.color = if (slowTint) Color.argb(40, 148, 208, 255) else Color.argb(36, 255, 255, 255)
                trailFrontPaint.strokeWidth = 1.55f
                trailFrontPaint.color = if (slowTint) Color.argb(105, 148, 208, 255) else Color.argb(98, 255, 255, 255)
                canvas.drawLines(trailLines1, 0, off1, trailBackPaint)
                canvas.drawLines(trailLines2, 0, off2, trailFrontPaint)
            }

            // Balls
            ballPaint.color = if (slowTint) Color.parseColor("#D7EEFF") else Color.WHITE
            if (ballCount > 45) {
                val half = BALL_RADIUS * 0.94f
                for (i in 0 until ballCount) {
                    canvas.drawRect(bx[i] - half, by[i] - half, bx[i] + half, by[i] + half, ballPaint)
                }
            } else {
                ballHaloPaint.color = if (slowTint) Color.argb(62, 110, 192, 255) else Color.argb(52, 255, 255, 255)
                for (i in 0 until ballCount) {
                    canvas.drawCircle(bx[i], by[i], BALL_RADIUS * 1.75f, ballHaloPaint)
                }
                for (i in 0 until ballCount) {
                    canvas.drawCircle(bx[i], by[i], BALL_RADIUS, ballPaint)
                }
            }
        }

        // Ready aim vector
        if (mode == Mode.READY && ballCount > 0) {
            val len = 110f
            canvas.drawLine(
                bx[0], by[0] - 6f,
                bx[0] + cos(aimAngle) * len, by[0] + sin(aimAngle) * len,
                aimPaint
            )
            if (!hasMoved || attempt == 1) {
                val alpha = ((0.55f + 0.3f * sin(globalTime * 4f)) * 255).toInt()
                textPaint.color = Color.argb(alpha, 176, 194, 222)
                textPaint.textSize = 11f
                textPaint.textAlign = Paint.Align.CENTER
                canvas.drawText("TAP / SLIDE TO LAUNCH", RING_CX, PADDLE_Y + 38f, textPaint)
            }
        }

        // Particles
        for (i in 0 until particleCount) {
            val alpha = ((pLife[i] / pMaxLife[i]).coerceIn(0f, 1f) * 255).toInt()
            val c = pColor[i]
            particlePaint.color = Color.argb(alpha, Color.red(c), Color.green(c), Color.blue(c))
            val hs = pSize[i] * 0.5f
            canvas.drawRect(px[i] - hs, py[i] - hs, px[i] + hs, py[i] + hs, particlePaint)
        }

        // Paddle
        val paddleLeft = paddleX - paddleW * 0.5f
        val paddleTopY = PADDLE_Y - PADDLE_H * 0.5f
        if (paddleFlash > 0.08f || wideTimer > 0f) {
            val glowAlpha = if (wideTimer > 0f) (46 + (paddleFlash * 56).toInt()) else (paddleFlash * 76).toInt()
            paddleGlowPaint.color = if (wideTimer > 0f) {
                Color.argb(glowAlpha, 244, 182, 68)
            } else {
                Color.argb(glowAlpha, 247, 138, 92)
            }
            tmpRect.set(paddleLeft - 3f, paddleTopY - 3f, paddleLeft + paddleW + 3f, paddleTopY + PADDLE_H + 3f)
            canvas.drawRoundRect(tmpRect, (PADDLE_H + 6f) * 0.5f, (PADDLE_H + 6f) * 0.5f, paddleGlowPaint)
        }
        tmpRect.set(paddleLeft, paddleTopY, paddleLeft + paddleW, paddleTopY + PADDLE_H)
        canvas.drawRoundRect(
            tmpRect, PADDLE_H * 0.5f, PADDLE_H * 0.5f,
            if (wideTimer > 0f) paddleWidePaint else paddleNormalPaint
        )

        // Center Status Popups
        boldTextPaint.textAlign = Paint.Align.CENTER
        textPaint.textAlign = Paint.Align.CENTER
        for (pp in popups) {
            val a = ((pp.life / pp.maxLife) * 1.4f).coerceIn(0f, 1f) * 0.92f
            val alphaInt = (a * 255).toInt()
            boldTextPaint.textSize = 22f
            boldTextPaint.color = Color.argb((alphaInt * 0.78f).toInt(), 4, 8, 18)
            canvas.drawText(pp.label, RING_CX, pp.y + 2f, boldTextPaint)
            boldTextPaint.color = Color.argb(alphaInt, Color.red(pp.color), Color.green(pp.color), Color.blue(pp.color))
            canvas.drawText(pp.label, RING_CX, pp.y, boldTextPaint)
            if (pp.sub.isNotEmpty()) {
                boldTextPaint.textSize = 12f
                boldTextPaint.color = Color.argb((alphaInt * 0.78f).toInt(), 4, 8, 18)
                canvas.drawText(pp.sub, RING_CX, pp.y + 21f, boldTextPaint)
                boldTextPaint.color = Color.argb(alphaInt, 238, 244, 255)
                canvas.drawText(pp.sub, RING_CX, pp.y + 20f, boldTextPaint)
            }
        }

        // HUD & Top Utility Buttons
        drawHud(canvas)

        // Modal overlays
        when (mode) {
            Mode.STAGES -> drawStagesOverlay(canvas)
            Mode.PAUSED -> drawPauseOverlay(canvas)
            Mode.CLEARED -> drawClearOverlay(canvas)
            else -> {}
        }

        canvas.restore()
    }

    private fun drawButton(canvas: Canvas, rect: RectF, label: String, active: Boolean) {
        fillPaint.color = Color.argb(210, 6, 12, 24)
        canvas.drawRoundRect(rect, 6f, 6f, fillPaint)
        strokePaint.color = if (active) Color.argb(140, 247, 138, 92) else Color.argb(45, 185, 199, 219)
        strokePaint.strokeWidth = 1.1f
        canvas.drawRoundRect(rect, 6f, 6f, strokePaint)
        textPaint.color = if (active) Color.parseColor("#F78A5C") else Color.parseColor("#6C7F9D")
        textPaint.textSize = 10.5f
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, rect.centerX(), rect.centerY() + 3.6f, textPaint)
    }

    private fun drawHud(canvas: Canvas) {
        drawButton(canvas, btnStagesRect, "STAGES", false)
        drawButton(canvas, btnRestartRect, "↻", false)
        drawButton(canvas, btnPauseRect, if (mode == Mode.PAUSED) "▶" else "❚❚", mode == Mode.PAUSED)
        drawButton(canvas, btnHapRect, "HAP", haptics.enabled)
        drawButton(canvas, btnSfxRect, "SFX", sound.enabled)

        // Title
        boldTextPaint.textAlign = Paint.Align.CENTER
        boldTextPaint.textSize = 13f
        boldTextPaint.color = Color.parseColor("#8D9FBB")
        canvas.drawText("CORE / BREAK · ${stage.label}", RING_CX, 64f, boldTextPaint)

        // Subtle live FPS pill under title corner when running
        if (measuredFps > 0f) {
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 9.5f
            textPaint.color = Color.argb(115, 108, 127, 157)
            canvas.drawText("${measuredFps.toInt()} FPS", RING_CX, 81f, textPaint)
        }

        // Top Left: CLEARED
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 11f
        textPaint.color = Color.parseColor("#5F728F")
        canvas.drawText("CLEARED", 22f, 88f, textPaint)
        boldTextPaint.textAlign = Paint.Align.LEFT
        boldTextPaint.textSize = 13.5f
        boldTextPaint.color = Color.parseColor("#E8EFFC")
        canvas.drawText(
            String.format("%04d / %04d", clearedBricks, totalBricks),
            22f, 106f, boldTextPaint
        )

        // Top Right: BALLS
        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.textSize = 11f
        textPaint.color = Color.parseColor("#5F728F")
        canvas.drawText("BALLS", VW - 22f, 88f, textPaint)
        boldTextPaint.textAlign = Paint.Align.RIGHT
        boldTextPaint.textSize = 13.5f
        boldTextPaint.color = if (ballCount >= 30) Color.parseColor("#45D17D") else Color.parseColor("#E8EFFC")
        canvas.drawText(String.format("%03d", ballCount), VW - 22f, 106f, boldTextPaint)

        // Footer Divider
        canvas.drawLine(22f, 886f, VW - 22f, 886f, dividerPaint)

        // Bottom Left: ATTEMPT
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 12f
        textPaint.color = Color.parseColor("#6C7F9D")
        canvas.drawText(String.format("ATTEMPT %02d", attempt), 22f, 920f, textPaint)

        // Bottom Right: Power-up timers
        if (wideTimer <= 0f && slowTimer <= 0f) {
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.textSize = 12f
            textPaint.color = Color.parseColor("#5A6D8A")
            canvas.drawText("NO POWER-UP", VW - 22f, 920f, textPaint)
        } else {
            val barW = 132f
            var slot = 0
            if (wideTimer > 0f) {
                val by = 918f - slot * 24f
                val ratio = (wideTimer / WIDE_DURATION).coerceIn(0f, 1f)
                boldTextPaint.textAlign = Paint.Align.RIGHT
                boldTextPaint.textSize = 12f
                boldTextPaint.color = Color.parseColor("#F78A5C")
                canvas.drawText(String.format("WIDE %.1fs", wideTimer), VW - 22f, by - 4f, boldTextPaint)
                fillPaint.color = Color.argb(34, 185, 199, 219)
                canvas.drawRect(VW - 22f - barW, by + 3f, VW - 22f, by + 7f, fillPaint)
                fillPaint.color = Color.parseColor("#F78A5C")
                canvas.drawRect(VW - 22f - barW, by + 3f, VW - 22f - barW + max(2f, barW * ratio), by + 7f, fillPaint)
                slot++
            }
            if (slowTimer > 0f) {
                val by = 918f - slot * 24f
                val ratio = (slowTimer / SLOW_DURATION).coerceIn(0f, 1f)
                boldTextPaint.textAlign = Paint.Align.RIGHT
                boldTextPaint.textSize = 12f
                boldTextPaint.color = Color.parseColor("#4EA8FF")
                canvas.drawText(String.format("SLOW %.1fs", slowTimer), VW - 22f, by - 4f, boldTextPaint)
                fillPaint.color = Color.argb(34, 185, 199, 219)
                canvas.drawRect(VW - 22f - barW, by + 3f, VW - 22f, by + 7f, fillPaint)
                fillPaint.color = Color.parseColor("#4EA8FF")
                canvas.drawRect(VW - 22f - barW, by + 3f, VW - 22f - barW + max(2f, barW * ratio), by + 7f, fillPaint)
            }
        }
    }

    private fun drawOverlayBackdrop(canvas: Canvas) {
        fillPaint.color = Color.argb(190, 3, 7, 15)
        canvas.drawRect(0f, 0f, VW, VH, fillPaint)
    }

    private fun drawPanelCard(canvas: Canvas, top: Float, bottom: Float) {
        tmpRect.set(70f, top, VW - 70f, bottom)
        fillPaint.color = Color.argb(242, 7, 13, 25)
        canvas.drawRoundRect(tmpRect, 14f, 14f, fillPaint)
        strokePaint.color = Color.argb(54, 185, 199, 219)
        strokePaint.strokeWidth = 1.2f
        canvas.drawRoundRect(tmpRect, 14f, 14f, strokePaint)
    }

    private fun drawStagesOverlay(canvas: Canvas) {
        drawOverlayBackdrop(canvas)
        drawPanelCard(canvas, 210f, 700f)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 11f
        textPaint.color = Color.parseColor("#6C7F9D")
        canvas.drawText("CORE / BREAK", RING_CX, 246f, textPaint)

        boldTextPaint.textAlign = Paint.Align.CENTER
        boldTextPaint.textSize = 20f
        boldTextPaint.color = Color.parseColor("#EEF3FF")
        canvas.drawText("SELECT STAGE", RING_CX, 276f, boldTextPaint)

        var y = 304f
        StageData.STAGES.forEachIndexed { idx, st ->
            val r = stageRowRects[idx]
            r.set(96f, y, VW - 96f, y + 66f)
            val selected = idx == stageIndex
            fillPaint.color = if (selected) Color.argb(32, 247, 138, 92) else Color.argb(145, 14, 23, 42)
            canvas.drawRoundRect(r, 9f, 9f, fillPaint)
            strokePaint.color = if (selected) Color.argb(180, 247, 138, 92) else Color.argb(40, 185, 199, 219)
            strokePaint.strokeWidth = 1.2f
            canvas.drawRoundRect(r, 9f, 9f, strokePaint)

            boldTextPaint.textAlign = Paint.Align.LEFT
            boldTextPaint.textSize = 13f
            boldTextPaint.color = Color.parseColor("#EEF3FF")
            canvas.drawText(st.label, r.left + 16f, r.top + 27f, boldTextPaint)

            textPaint.textAlign = Paint.Align.LEFT
            textPaint.textSize = 11f
            textPaint.color = Color.parseColor("#7D91B0")
            canvas.drawText(st.desc, r.left + 16f, r.top + 48f, textPaint)

            fillPaint.color = st.palette.swatchOuter
            canvas.drawCircle(r.right - 26f, r.centerY(), 11f, fillPaint)
            fillPaint.color = st.palette.swatchInner
            canvas.drawCircle(r.right - 26f, r.centerY(), 6f, fillPaint)
            y += 78f
        }

        modalCloseRect.set(96f, 626f, VW - 96f, 670f)
        drawModalButton(canvas, modalCloseRect, "CLOSE", false)
    }

    private fun drawPauseOverlay(canvas: Canvas) {
        drawOverlayBackdrop(canvas)
        drawPanelCard(canvas, 330f, 595f)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 11f
        textPaint.color = Color.parseColor("#6C7F9D")
        canvas.drawText("CORE / BREAK · ${stage.label}", RING_CX, 368f, textPaint)

        boldTextPaint.textAlign = Paint.Align.CENTER
        boldTextPaint.textSize = 22f
        boldTextPaint.color = Color.parseColor("#EEF3FF")
        canvas.drawText("PAUSED", RING_CX, 404f, boldTextPaint)

        modalBtn1Rect.set(98f, 438f, VW - 98f, 480f)
        modalBtn2Rect.set(98f, 492f, VW - 98f, 532f)
        modalBtn3Rect.set(98f, 542f, VW - 98f, 578f)
        drawModalButton(canvas, modalBtn1Rect, "RESUME", true)
        drawModalButton(canvas, modalBtn2Rect, "RESTART", false)
        drawModalButton(canvas, modalBtn3Rect, "STAGES", false)
    }

    private fun drawClearOverlay(canvas: Canvas) {
        drawOverlayBackdrop(canvas)
        drawPanelCard(canvas, 315f, 610f)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 11f
        textPaint.color = Color.parseColor("#6C7F9D")
        canvas.drawText("CORE / BREAK · ${stage.label}", RING_CX, 355f, textPaint)

        boldTextPaint.textAlign = Paint.Align.CENTER
        boldTextPaint.textSize = 22f
        boldTextPaint.color = Color.parseColor("#F78A5C")
        canvas.drawText("CORE CLEARED", RING_CX, 392f, boldTextPaint)

        val sec = stageElapsed.toInt()
        val timeStr = String.format("%02d:%02d", sec / 60, sec % 60)
        val labels = arrayOf("BRICKS", "ATTEMPTS", "TIME")
        val vals = arrayOf("$totalBricks", String.format("%02d", attempt), timeStr)
        val boxW = 104f
        val gap = 12f
        var bxPos = RING_CX - (boxW * 3 + gap * 2) * 0.5f
        for (i in 0 until 3) {
            tmpRect.set(bxPos, 424f, bxPos + boxW, 486f)
            fillPaint.color = Color.argb(160, 12, 20, 36)
            canvas.drawRoundRect(tmpRect, 8f, 8f, fillPaint)
            strokePaint.color = Color.argb(34, 185, 199, 219)
            strokePaint.strokeWidth = 1f
            canvas.drawRoundRect(tmpRect, 8f, 8f, strokePaint)

            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 10f
            textPaint.color = Color.parseColor("#6C7F9D")
            canvas.drawText(labels[i], tmpRect.centerX(), tmpRect.top + 22f, textPaint)

            boldTextPaint.textAlign = Paint.Align.CENTER
            boldTextPaint.textSize = 15f
            boldTextPaint.color = Color.parseColor("#EEF3FF")
            canvas.drawText(vals[i], tmpRect.centerX(), tmpRect.top + 46f, boldTextPaint)
            bxPos += boxW + gap
        }

        modalBtn1Rect.set(96f, 520f, 264f, 566f)
        modalBtn2Rect.set(276f, 520f, VW - 96f, 566f)
        drawModalButton(canvas, modalBtn1Rect, "REPLAY", false)
        drawModalButton(canvas, modalBtn2Rect, "NEXT", true)
    }

    private fun drawModalButton(canvas: Canvas, rect: RectF, label: String, primary: Boolean) {
        fillPaint.color = if (primary) Color.parseColor("#F78A5C") else Color.argb(200, 16, 26, 46)
        canvas.drawRoundRect(rect, 9f, 9f, fillPaint)
        strokePaint.color = if (primary) Color.parseColor("#FFAB84") else Color.argb(58, 185, 199, 219)
        strokePaint.strokeWidth = 1.2f
        canvas.drawRoundRect(rect, 9f, 9f, strokePaint)
        boldTextPaint.textAlign = Paint.Align.CENTER
        boldTextPaint.textSize = 13f
        boldTextPaint.color = if (primary) Color.parseColor("#0B0D14") else Color.parseColor("#EEF3FF")
        canvas.drawText(label, rect.centerX(), rect.centerY() + 4.5f, boldTextPaint)
    }

    // ---------- Touch Handling ----------
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val lx = (event.x - offsetX) / scale
        val ly = (event.y - offsetY) / scale

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                synchronized(stateLock) {
                    if (handleButtonTap(lx, ly)) return true
                    when (mode) {
                        Mode.READY -> {
                            hasMoved = true
                            paddleTargetX = lx
                            launchBall()
                        }
                        Mode.PLAYING, Mode.RESPAWN -> {
                            hasMoved = true
                            paddleTargetX = lx
                        }
                        else -> {}
                    }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                synchronized(stateLock) {
                    if (mode == Mode.READY || mode == Mode.PLAYING || mode == Mode.RESPAWN) {
                        hasMoved = true
                        paddleTargetX = lx
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleButtonTap(lx: Float, ly: Float): Boolean {
        // Modals take priority
        when (mode) {
            Mode.STAGES -> {
                stageRowRects.forEachIndexed { idx, r ->
                    if (r.contains(lx, ly)) {
                        haptics.uiTap()
                        buildStage(idx)
                        return true
                    }
                }
                if (modalCloseRect.contains(lx, ly)) {
                    haptics.uiTap()
                    mode = if (ballCount > 0 && (bvx[0] != 0f || bvy[0] != 0f)) Mode.PLAYING else Mode.READY
                    return true
                }
                return true
            }
            Mode.PAUSED -> {
                if (modalBtn1Rect.contains(lx, ly)) {
                    haptics.uiTap()
                    mode = modeBeforePause
                    return true
                }
                if (modalBtn2Rect.contains(lx, ly)) {
                    haptics.uiTap()
                    buildStage(stageIndex)
                    return true
                }
                if (modalBtn3Rect.contains(lx, ly)) {
                    haptics.uiTap()
                    mode = Mode.STAGES
                    return true
                }
                return true
            }
            Mode.CLEARED -> {
                if (modalBtn1Rect.contains(lx, ly)) {
                    haptics.uiTap()
                    buildStage(stageIndex)
                    return true
                }
                if (modalBtn2Rect.contains(lx, ly)) {
                    haptics.uiTap()
                    buildStage(stageIndex + 1)
                    return true
                }
                return true
            }
            else -> {}
        }

        // Top utility bar
        if (btnStagesRect.contains(lx, ly) || titleHitRect.contains(lx, ly)) {
            haptics.uiTap()
            modeBeforePause = mode
            mode = Mode.STAGES
            return true
        }
        if (btnRestartRect.contains(lx, ly)) {
            haptics.uiTap()
            buildStage(stageIndex)
            return true
        }
        if (btnPauseRect.contains(lx, ly)) {
            haptics.uiTap()
            modeBeforePause = mode
            mode = Mode.PAUSED
            return true
        }
        if (btnHapRect.contains(lx, ly)) {
            haptics.enabled = !haptics.enabled
            if (haptics.enabled) haptics.uiTap()
            return true
        }
        if (btnSfxRect.contains(lx, ly)) {
            sound.enabled = !sound.enabled
            haptics.uiTap()
            return true
        }
        return false
    }
}
