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
    private val yaw = -.48f
    private val pitch = .42f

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
        // At status-marker size retain only the same depth axes and focal
        // traces. Rendering the full field at 32dp would collapse into noise.
        if (compact) {
            for (layer in listOf(-2, 0, 2)) {
                val y = layer * .128f
                val band = layer + 3
                for (side in listOf(-1f, 1f)) {
                    val a = Vec(side * .10f, y, -.06f)
                    val b = Vec(side * .40f, y, -.06f)
                    val c = Vec(side * .62f, y, .18f)
                    line(a, b, band, layer == 0)
                    line(b, c, band, layer == 0)
                    if (layer == 0) dot(c, band, true)
                    line(Vec(side * .10f, y, .07f), Vec(side * .31f, y, .07f), band)
                }
            }
            for (side in listOf(-1f, 1f)) {
                line(Vec(side * .10f, -.256f, -.06f), Vec(side * .10f, .256f, -.06f), 3, true)
            }
            dot(Vec(0f, 0f, 0f), 3, true)
            return Field(segments, nodes)
        }
        val layers = (-3..3).toList()
        val rows = (-5..5).toList()
        for (layer in layers) {
            val height = layer * .128f
            val band = layer + 3
            // Smaller depth planes near the back/front, with a wide inner
            // plane; independent openings prevent a box or spherical boundary.
            val span = 1.28f - abs(layer) * .12f
            fun v(x: Float, depth: Float) = Vec(x, height, depth)
            for (row in rows) {
                val y = row * .145f + layer * .022f
                val taper = sqrt((1f - (y / .87f) * (y / .87f)).coerceAtLeast(.05f))
                val width = span * taper
                for (side in listOf(-1f, 1f)) {
                    // Deterministic asymmetric openings, not noise or telemetry.
                    val id = abs(row * 11 + layer * 7 + if (side > 0) 3 else 0)
                    if ((id % 4 == 0 && row != 0) || (abs(layer) >= 2 && abs(row) > 3) || (layer < 0 && abs(row) < 2 && id % 2 == 0)) continue
                    val inner = side * (.13f + (id % 3) * .052f)
                    val mid = side * width * (.36f + (id % 3) * .09f)
                    val end = side * width * (.74f + (id % 4) * .065f)
                    val step = if (id % 2 == 0) .035f else -.035f
                    val bright = (layer == 0 && abs(row) <= 2) || (layer == 2 && id % 5 == 0)
                    line(v(inner, y), v(mid, y), band, bright)
                    line(v(mid, y), v(mid + side * .065f, y + step), band, bright)
                    line(v(mid + side * .065f, y + step), v(end, y + step), band, bright)
                    if (id % 3 == 1) {
                        val tap = mid + side * .13f
                        line(v(tap, y + step), v(tap, y + step + .045f), band)
                        dot(v(tap, y + step + .045f), band)
                    }
                    dot(v(end, y + step), band, bright)
                    // Leave deliberate negative space between neighboring paths.
                    if (id % 4 == 0 && width > .7f) {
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
                line(Vec(x, a * .128f, y), Vec(x, b * .128f, y), b + 3, true)
            }
        }
        run {
            // A sparse pair of upright planes intersects the horizontal field.
            // Only isolated rails are illuminated; the volume remains open.
            for (side in listOf(-1f, 1f)) {
                val x = side * .48f
                val band = if (side > 0) 4 else 2
                for (z in listOf(-.42f, .12f, .46f)) {
                    line(Vec(x, -.38f, z), Vec(x, -.16f, z), band)
                    line(Vec(x, -.16f, z), Vec(x + side * .07f, -.09f, z), band)
                    line(Vec(x + side * .07f, .11f, z), Vec(x + side * .07f, .33f, z), band, z == .12f)
                    dot(Vec(x + side * .07f, .33f, z), band)
                }
                line(Vec(x, -.38f, -.42f), Vec(x, -.38f, -.08f), band)
                line(Vec(x + side * .07f, .33f, .12f), Vec(x + side * .07f, .33f, .46f), band, true)
            }
        }
        // Intersecting focal traces in a compact three-dimensional volume,
        // without wrapping it in an outline. Selective highlights preserve a
        // coherent center in both the full field and the reduced mark.
        for (i in -2..2) {
            val y = i * .074f
            val band = i + 3
            for (side in listOf(-1f, 1f)) {
                line(Vec(side * .025f, y, -.09f), Vec(side * .13f, y, -.09f), band, true)
                line(Vec(side * .13f, y, -.09f), Vec(side * .19f, y, -.025f), band, true)
                line(Vec(side * .19f, y, -.025f), Vec(side * .19f, y, .095f), band)
                dot(Vec(side * .19f, y, .095f), band, i == 0)
                if (i < 2) {
                    line(Vec(side * .07f, y, .05f), Vec(side * .07f, y + .074f, .05f), band, true)
                }
            }
            line(Vec(-.06f, y, .06f), Vec(.06f, y, .06f), band, true)
        }
        // Short, separate focus traces; no concentric rings or enclosing frame.
        line(Vec(-.17f, 0f, 0f), Vec(-.025f, 0f, 0f), 3, true)
        line(Vec(.025f, 0f, 0f), Vec(.17f, 0f, 0f), 3, true)
        dot(Vec(0f, 0f, 0f), 3, true)
        return Field(segments, nodes)
    }
}
