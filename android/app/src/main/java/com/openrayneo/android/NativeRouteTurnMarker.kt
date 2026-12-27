// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.hypot

/** Display-only marker for an actual, verified upcoming maneuver point.
 * It is not a head-direction arrow, a new maneuver, or a GPS position. */
internal object NativeRouteTurnMarker {
    // Existing verified stock mapping: exclude straight, unknown and arrival.
    private val directionalManeuvers = setOf(3, 4, 5, 6, 7, 8, 9, 10, 17, 18, 19)

    fun acceptedIndex(candidate: Int?, lastPointIndex: Int, maneuver: Int,
                      distanceMeters: Int, fixAt: Long, guidanceAt: Long): Int? =
        candidate?.takeIf {
            it in 1 until lastPointIndex && maneuver in directionalManeuvers &&
                distanceMeters in 0..2_000_000 && fixAt >= 0 && fixAt == guidanceAt
        }

    data class Pixel(val x: Float, val y: Float)
    data class Occupied(val center: Pixel, val radius: Float)

    fun rotated(point: Pixel, anchor: Pixel, degrees: Float): Pixel {
        val angle = Math.toRadians(degrees.toDouble())
        val dx = point.x - anchor.x
        val dy = point.y - anchor.y
        return Pixel((anchor.x + dx * cos(angle) - dy * sin(angle)).toFloat(),
            (anchor.y + dx * sin(angle) + dy * cos(angle)).toFloat())
    }

    /** Suppress instead of clamping to a false location. Reserve actual HUD
     * marker/compass/attribution footprints, including the black halo. */
    fun visible(point: Pixel, outerRadius: Float, width: Int, height: Int,
                occupied: List<Occupied>, compass: Boolean, attributionWidth: Float): Boolean {
        val x = point.x
        val y = point.y
        if (!x.isFinite() || !y.isFinite() || !outerRadius.isFinite() || outerRadius <= 0f ||
            x - outerRadius < 0f || x + outerRadius > width ||
            y - outerRadius < 0f || y + outerRadius > height) return false
        if (occupied.any { hypot(x - it.center.x, y - it.center.y) <= outerRadius + it.radius + 1f }) return false
        if (compass && x + outerRadius >= width - 24f && y - outerRadius <= 30f) return false
        if (attributionWidth > 0f && x - outerRadius <= attributionWidth &&
            y + outerRadius >= height - 11f) return false
        return true
    }

    // A rendered map can be retired independently of measured guidance.
    fun writeEpochCurrent(submitted: Long, current: Long) = submitted == current
}
