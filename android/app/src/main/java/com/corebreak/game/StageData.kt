package com.corebreak.game

import android.graphics.Color
import kotlin.math.hypot

data class Blocker(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float
)

data class StagePalette(
    val edge: IntArray,
    val mid: IntArray,
    val core: IntArray,
    val swatchOuter: Int,
    val swatchInner: Int
)

data class StageConfig(
    val id: Int,
    val label: String,
    val desc: String,
    val gateHalfW: Float,
    val pitch: Float,
    val brickGap: Float,
    val circleR: Float,
    val cutY: Int,
    val baseSpeed: Float,
    val blockers: List<Blocker>,
    val palette: StagePalette
)

object StageData {
    const val VW = 540f
    const val VH = 960f
    const val RING_CX = 270f
    const val RING_CY = 348f
    const val RING_R = 228f

    val STAGES = listOf(
        StageConfig(
            id = 1,
            label = "STAGE 01",
            desc = "宽口热身 · 无内挡板",
            gateHalfW = 32f,
            pitch = 8.4f,
            brickGap = 1.5f,
            circleR = 22.4f,
            cutY = 13,
            baseSpeed = 435f,
            blockers = emptyList(),
            palette = StagePalette(
                edge = intArrayOf(78, 198, 190),
                mid = intArrayOf(148, 224, 214),
                core = intArrayOf(232, 248, 244),
                swatchOuter = Color.rgb(78, 198, 190),
                swatchInner = Color.rgb(232, 248, 244)
            )
        ),
        StageConfig(
            id = 4,
            label = "STAGE 04",
            desc = "双挡分流 · 中等窄口",
            gateHalfW = 23f,
            pitch = 7.4f,
            brickGap = 1.3f,
            circleR = 26.8f,
            cutY = 17,
            baseSpeed = 460f,
            blockers = listOf(
                Blocker(RING_CX - 66f, 506f, 62f, 6f),
                Blocker(RING_CX + 66f, 506f, 62f, 6f)
            ),
            palette = StagePalette(
                edge = intArrayOf(224, 146, 72),
                mid = intArrayOf(244, 192, 126),
                core = intArrayOf(255, 240, 206),
                swatchOuter = Color.rgb(224, 146, 72),
                swatchInner = Color.rgb(255, 240, 206)
            )
        ),
        StageConfig(
            id = 8,
            label = "STAGE 08",
            desc = "狭缝漏斗 · 宽内挡板",
            gateHalfW = 18f,
            pitch = 6.7f,
            brickGap = 1.2f,
            circleR = 30.6f,
            cutY = 20,
            baseSpeed = 480f,
            blockers = listOf(
                Blocker(RING_CX, 512f, 132f, 6f)
            ),
            palette = StagePalette(
                edge = intArrayOf(216, 108, 124),
                mid = intArrayOf(239, 158, 166),
                core = intArrayOf(254, 224, 224),
                swatchOuter = Color.rgb(216, 108, 124),
                swatchInner = Color.rgb(254, 224, 224)
            )
        ),
        StageConfig(
            id = 12,
            label = "STAGE 12",
            desc = "原作同款 · 3,379 砖块",
            gateHalfW = 15.5f,
            pitch = 6.1f,
            brickGap = 1.1f,
            circleR = 34.3f, // exact symmetric 3,379 bricks with cutY = 24
            cutY = 24,
            baseSpeed = 490f,
            blockers = listOf(
                Blocker(RING_CX, 516f, 108f, 6f)
            ),
            palette = StagePalette(
                edge = intArrayOf(218, 114, 102),
                mid = intArrayOf(239, 166, 146),
                core = intArrayOf(252, 226, 202),
                swatchOuter = Color.rgb(218, 114, 102),
                swatchInner = Color.rgb(252, 226, 202)
            )
        )
    )

    fun computeBrickColor(rx: Int, ry: Int, circleR: Float, cutY: Int, pal: StagePalette): Int {
        val nx = rx / circleR
        val ny = ry / circleR
        val radial = hypot(nx.toDouble(), (ny * 0.92f).toDouble()).toFloat().coerceAtMost(1f)
        val verticalLift = (ny + 1f) / ((cutY / circleR) + 1f)
        val w = ((1f - radial * 0.85f) * 0.62f + verticalLift * 0.42f).coerceIn(0f, 1f)
        return if (w < 0.55f) {
            mixColor(pal.edge, pal.mid, w / 0.55f)
        } else {
            mixColor(pal.mid, pal.core, (w - 0.55f) / 0.45f)
        }
    }

    private fun mixColor(a: IntArray, b: IntArray, t: Float): Int {
        val c = t.coerceIn(0f, 1f)
        val r = (a[0] + (b[0] - a[0]) * c).toInt().coerceIn(0, 255)
        val g = (a[1] + (b[1] - a[1]) * c).toInt().coerceIn(0, 255)
        val bl = (a[2] + (b[2] - a[2]) * c).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, bl)
    }
}
