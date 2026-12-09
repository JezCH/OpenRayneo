// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.log10

/** Read-only presentation values, not voice activity detection or AI progress. */
internal object EdithOpticalGeometry {
    data class Signal(val left: Float = 0f, val right: Float = 0f)
    data class Vertex(val x: Float, val y: Float, val z: Float)
    data class Face(val vertices: List<Vertex>, val depth: Float, val layer: Int, val side: Int)

    const val MAX_SAMPLE_AGE_MS = 350L
    fun signal(active: Boolean, failed: Boolean, channels: Int, left: Double, right: Double,
               lastAudio: Long, now: Long): Signal {
        if (!active || failed || lastAudio <= 0L || now < lastAudio ||
            now - lastAudio > MAX_SAMPLE_AGE_MS || channels !in 1..2) return Signal()
        fun level(v: Double): Float = if (!v.isFinite() || v <= 0.0) 0f else
            ((20 * log10(v.coerceAtMost(1.0)) + 54.0) / 42.0).toFloat().coerceIn(0f, 1f)
        val a = level(left)
        return Signal(a, if (channels == 1) a else level(right))
    }

    // Three pairs of independent open facets share a cut-angle and a hollow center.
    // Coordinates are model-space; projection returns camera-space depth for painter ordering.
    private data class Template(val points: List<Vertex>, val layer: Int, val side: Int)
    private fun v(x: Float, y: Float, z: Float = 0f) = Vertex(x, y, z)
    private val ribbon = listOf(v(.08f,-.72f),v(.49f,-.72f),v(1.04f,-.17f),v(1.04f,.14f),
        v(.91f,.27f),v(.91f,-.12f),v(.44f,-.59f),v(.21f,-.59f))
    private val inner = listOf(v(.03f,-.45f),v(.61f,-.45f),v(.83f,-.23f),v(.19f,.41f),
        v(.07f,.29f),v(.60f,-.24f),v(.54f,-.30f),v(.18f,-.30f))
    private val anchor = listOf(v(0f,-.35f),v(.35f,0f),v(.05f,.30f),v(.05f,.12f),
        v(.17f,0f),v(0f,-.17f))
    private val templates = (0..2).flatMap { layer ->
        listOf(-1,1).map { side ->
            val points = when(layer) { 0 -> ribbon; 1 -> inner; else -> anchor }
            Template(points.map { v(it.x*side, it.y*side, (layer-1)*.34f) }, layer, side)
        }
    }
    fun project(compact: Boolean, request: Float, signal: Signal): List<Face> {
        val q = if(request.isFinite()) request.coerceIn(0f,1f) else 0f
        val yaw = -.20f
        val pitch = .12f
        val cy = cos(yaw); val sy = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
        return templates.filter { !compact || it.layer >= 1 }.map { t ->
            val raw = if (t.side < 0) signal.left else signal.right
            val a = if(raw.isFinite()) raw.coerceIn(0f,1f) else 0f
            val weight = (2-t.layer)/2f
            val hinge = t.side * weight * (.18f + .17f*q + .26f*a)
            val ch = cos(hinge); val sh = sin(hinge)
            val pts = t.points.map { p ->
                val x0 = p.x*(1f-.11f*q*weight) + t.side*.18f*a*weight
                val y0 = p.y*(1f-.07f*q*weight)
                val z0 = p.z + t.side*.08f*weight + .13f*a*weight
                val x1 = x0*ch + z0*sh
                val z1 = -x0*sh + z0*ch
                val x2 = x1*cy + z1*sy
                val z2 = -x1*sy + z1*cy
                val y2 = y0*cp - z2*sp
                val z3 = y0*sp + z2*cp
                val perspective = 4f/(4f-z3)
                v(x2*perspective, y2*perspective, z3)
            }
            Face(pts, pts.map { it.z }.average().toFloat(), t.layer, t.side)
        }.sortedBy { it.depth }
    }
}
