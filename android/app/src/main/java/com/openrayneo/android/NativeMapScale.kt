// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.*

/** Optional, approximate ground-distance scale for the existing raster projection.
 * No additional map source, guessed zoom, or route-length substitution. */
internal object NativeMapScale {
    data class Point(val x: Float, val y: Float)
    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun overlaps(other: Box) = left <= other.right && right >= other.left &&
            top <= other.bottom && bottom >= other.top
        fun expanded(pad: Float) = Box(left-pad, top-pad, right+pad, bottom+pad)
    }
    data class Bar(val x: Float, val y: Float, val pixels: Float, val meters: Int,
                   val label: String, val box: Box)

    // Match the renderer's equirectangular projection and screen rotation.
    // A horizontal screen ruler may point in any geographic direction.
    class Projection(private val anchorX: Float, private val anchorY: Float,
                     private val centerLat: Double, private val longitudeScale: Double,
                     private val pixelsPerDegree: Double, rotationDegrees: Float) {
        private val angle = Math.toRadians(rotationDegrees.toDouble())
        private val c = cos(angle)
        private val s = sin(angle)

        fun groundMeters(x: Float, y: Float, pixels: Float): Double? {
            if (!pixels.isFinite() || pixels <= 0f || !x.isFinite() || !y.isFinite() ||
                !pixelsPerDegree.isFinite() || pixelsPerDegree <= 0 ||
                !longitudeScale.isFinite() || longitudeScale <= 0 ||
                !centerLat.isFinite() || !c.isFinite() || !s.isFinite()) return null
            val dy = (y-anchorY).toDouble()
            val dx = (x-anchorX).toDouble()
            val lat1 = centerLat - (-s*dx+c*dy)/pixelsPerDegree
            val lat2 = lat1 + s*pixels/pixelsPerDegree
            val deltaLon = c*pixels/(pixelsPerDegree*longitudeScale)
            // A local walking-map ruler is not meaningful at polar or
            // continental extents. Fail closed instead of printing a number.
            if (lat1 !in -85.0..85.0 || lat2 !in -85.0..85.0 ||
                abs(lat2-lat1) > 1.0 || abs(deltaLon) > 1.0) return null
            val a = sin(Math.toRadians(lat2-lat1)/2).pow(2) +
                cos(Math.toRadians(lat1))*cos(Math.toRadians(lat2))*
                sin(Math.toRadians(deltaLon)/2).pow(2)
            return (12_742_000.0*asin(sqrt(a.coerceIn(0.0,1.0))))
                .takeIf { it.isFinite() && it > 0.0 }
        }
    }

    private val distances = intArrayOf(1,2,5,10,20,50,100,200,500,1000,2000,5000,10000,20000,50000)
    private fun label(meters: Int) = if (meters < 1000) "~${meters}m" else "~${meters/1000}km"

    // Exact segment/rectangle clipping; a distant diagonal's bounding box
    // alone is not sufficient evidence of a route collision.
    internal fun crosses(a: Point, b: Point, box: Box): Boolean {
        if (!a.x.isFinite() || !a.y.isFinite() || !b.x.isFinite() || !b.y.isFinite()) return true
        var lo = 0.0
        var hi = 1.0
        fun clip(start: Double, delta: Double, min: Double, max: Double): Boolean {
            if (delta == 0.0) return start in min..max
            val t0 = (min-start)/delta
            val t1 = (max-start)/delta
            lo = maxOf(lo,minOf(t0,t1))
            hi = minOf(hi,maxOf(t0,t1))
            return lo <= hi
        }
        return clip(a.x.toDouble(),b.x.toDouble()-a.x,box.left.toDouble(),box.right.toDouble()) &&
            clip(a.y.toDouble(),b.y.toDouble()-a.y,box.top.toDouble(),box.bottom.toDouble())
    }

    /** Prefer a readable, clear corner. Never hide a route/marker to show
     * the ruler, and never move a marker or the map to fit it. */
    fun place(width: Int, height: Int, textSize: Float, projection: Projection,
              route: List<Point>, reserved: List<Box>, measure: (String) -> Float): Bar? {
        if (width < 64 || height < 40 || textSize !in 6f..16f || route.size < 2) return null
        val maxPx = minOf(width*0.24f,96f)
        val right = width-8f-maxPx
        val bottom = height-6f
        val top = textSize+10f
        for ((x,y) in listOf(right to bottom,8f to bottom,8f to top,right to top)) {
            val maxMeters = projection.groundMeters(x,y,maxPx) ?: continue
            val meters = distances.lastOrNull { it <= maxMeters } ?: continue
            // Invert the actual screen-to-ground distance for this bar.
            var lo = 0f
            var hi = maxPx
            repeat(16) {
                val mid = (lo+hi)/2
                val actual = projection.groundMeters(x,y,mid) ?: return@repeat
                if (actual < meters) lo = mid else hi = mid
            }
            val pixels = (lo+hi)/2
            val actual = projection.groundMeters(x,y,pixels) ?: continue
            if (pixels < 12f || abs(actual-meters) > meters*0.01) continue
            val label = label(meters)
            val textWidth = measure(label)
            if (!textWidth.isFinite() || textWidth <= 0f) continue
            val extra = maxOf(0f,(textWidth-pixels)/2)
            val box = Box(x-extra-2f,y-textSize-7f,x+pixels+extra+2f,y+2f)
            if (box.left < 1f || box.top < 1f || box.right > width-1f || box.bottom > height-1f ||
                reserved.any { it.overlaps(box) }) continue
            val safe = box.expanded(4f)
            if ((1 until route.size).any { crosses(route[it-1],route[it],safe) }) continue
            return Bar(x,y,pixels,meters,label,box)
        }
        return null
    }
}
