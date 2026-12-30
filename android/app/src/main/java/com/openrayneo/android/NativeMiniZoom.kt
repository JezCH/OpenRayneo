// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.cos
import kotlin.math.sin

/** Display-only magnification for a verified, nearby maneuver. The default
 * scale and overview are unchanged when turn evidence is absent. */
internal object NativeMiniZoom {
    const val BASE = 0.8
    private const val MAX = 2.4
    private const val INSET = 12.0

    fun pixelsPerMeter(width: Int, height: Int, anchorX: Float, anchorY: Float,
                       rotation: Float, eastMeters: Double, northMeters: Double,
                       nextTurnMeters: Int?): Double {
        if (nextTurnMeters == null || nextTurnMeters !in 0..34 ||
            !eastMeters.isFinite() || !northMeters.isFinite() || !rotation.isFinite() ||
            !anchorX.isFinite() || !anchorY.isFinite() ||
            anchorX <= INSET || anchorX >= width - INSET ||
            anchorY <= INSET || anchorY >= height - INSET) return BASE
        // Smoothly increase detail over 35..12 m of actual route distance.
        // Do not zoom a distant turn merely because a looping path passes it.
        val requested = BASE + (MAX - BASE) * ((35.0 - nextTurnMeters) / 23.0).coerceIn(0.0, 1.0)
        val angle = Math.toRadians(rotation.toDouble())
        val dx = eastMeters * cos(angle) + northMeters * sin(angle)
        val dy = eastMeters * sin(angle) - northMeters * cos(angle)
        fun limit(delta: Double, anchor: Double, extent: Int): Double = when {
            delta > 0.0 -> (extent - INSET - anchor) / delta
            delta < 0.0 -> (anchor - INSET) / -delta
            else -> Double.POSITIVE_INFINITY
        }
        // Never move or clamp the actual turn. Bound any added zoom by its
        // projected position; if the baseline already clips it, keep baseline.
        return minOf(requested, limit(dx, anchorX.toDouble(), width),
            limit(dy, anchorY.toDouble(), height)).coerceAtLeast(BASE)
    }
}
