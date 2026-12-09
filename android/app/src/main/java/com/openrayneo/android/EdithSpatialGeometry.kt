// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Authored, procedural optical artwork, not an AI model visualization.
 * World coordinates are projected with a fixed camera. A bounded set of
 * independently shaped circuit planes gives depth without a closed silhouette.
 */
internal object EdithSpatialGeometry {
    data class Point(val x: Float, val y: Float)
    data class Segment(val a: Point, val b: Point, val band: Int, val emphasis: Boolean)
    data class Node(val point: Point, val band: Int, val emphasis: Boolean)
    data class Field(val segments: List<Segment>, val nodes: List<Node>)
    private data class Vec(val x: Float, val y: Float, val z: Float)
    private val yaw = -.34f
    private val pitch = .24f

    private fun project(v: Vec): Point {
        val x = v.x * cos(yaw) + v.z * sin(yaw)
        val z = -v.x * sin(yaw) + v.z * cos(yaw)
        val y = v.y * cos(pitch) - z * sin(pitch)
        val depth = v.y * sin(pitch) + z * cos(pitch)
        val perspective = 4.2f / (4.2f - depth)
        return Point(x * perspective, y * perspective)
    }

    fun build(compact: Boolean = false): Field {
        val segments = mutableListOf<Segment>()
        val nodes = mutableListOf<Node>()
        fun line(a: Vec, b: Vec, band: Int, emphasis: Boolean = false) {
            segments += Segment(project(a), project(b), band, emphasis)
        }
        fun dot(v: Vec, band: Int, emphasis: Boolean = false) {
            nodes += Node(project(v), band, emphasis)
        }
        val layers = if (compact) listOf(-2, 0, 2) else (-3..3).toList()
        val rows = if (compact) listOf(-2, 0, 2) else (-5..5).toList()
        for (layer in layers) {
            val z = layer * .21f
            val band = layer + 3
            // Smaller depth planes near the back/front, with a wide inner
            // plane; independent openings prevent a box or spherical boundary.
            val span = 1.18f - abs(layer) * .13f
            fun v(x: Float, y: Float) = Vec(x, y, z)
            for (row in rows) {
                val y = row * .105f + layer * .018f
                val taper = sqrt((1f - (y / .69f) * (y / .69f)).coerceAtLeast(.05f))
                val width = span * taper
                for (side in listOf(-1f, 1f)) {
                    // Deterministic asymmetric openings, not noise or telemetry.
                    val id = abs(row * 11 + layer * 7 + if (side > 0) 3 else 0)
                    if ((id % 7 == 0 && row != 0) || (abs(layer) == 3 && abs(row) > 3)) continue
                    val inner = side * (.08f + (id % 3) * .035f)
                    val mid = side * width * (.36f + (id % 3) * .09f)
                    val end = side * width * (.74f + (id % 4) * .065f)
                    val step = if (id % 2 == 0) .035f else -.035f
                    val bright = abs(layer) <= 1 && (row == 0 || id % 5 == 0)
                    line(v(inner, y), v(mid, y), band, bright)
                    line(v(mid, y), v(mid + side * .065f, y + step), band, bright)
                    line(v(mid + side * .065f, y + step), v(end, y + step), band, bright)
                    if (!compact && id % 3 == 1) {
                        val tap = mid + side * .13f
                        line(v(tap, y + step), v(tap, y + step + .045f), band)
                        dot(v(tap, y + step + .045f), band)
                    }
                    dot(v(end, y + step), band, bright)
                    // Leave deliberate negative space between neighboring paths.
                    if (!compact && id % 4 == 0 && width > .7f) {
                        line(v(end - side * .16f, y - .04f), v(end - side * .04f, y - .04f), band)
                    }
                }
            }
            // A few transverse interconnects, not a full regular grid.
            for (side in listOf(-1f, 1f)) {
                val x = side * span * .44f
                val y0 = -.32f + layer * .025f
                val y1 = .28f - layer * .018f
                line(v(x, y0), v(x, -.08f), band, layer == 0)
                line(v(x, .08f), v(x, y1), band)
                dot(v(x, y0), band)
            }
        }
        // Central inter-plane connections give the field a coherent depth axis.
        for (i in 0 until layers.lastIndex) {
            val a = layers[i]
            val b = layers[i + 1]
            for (side in listOf(-1f, 1f)) {
                val x = side * .15f
                val y = (if (i % 2 == 0) .07f else -.07f) * side
                line(Vec(x, y, a * .21f), Vec(x, y, b * .21f), b + 3, true)
            }
        }
        // Short, separate focus traces; no concentric rings or enclosing frame.
        line(Vec(-.17f, 0f, 0f), Vec(-.025f, 0f, 0f), 3, true)
        line(Vec(.025f, 0f, 0f), Vec(.17f, 0f, 0f), 3, true)
        dot(Vec(0f, 0f, 0f), 3, true)
        return Field(segments, nodes)
    }
}
