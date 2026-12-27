// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.*

/** Labels of actual named route segments only; never a reverse-geocoded
 * guess, an instruction substring, or an invented label for nearby roads. */
internal object NativeMapRoadLabels {
    private fun valid(name: String): Boolean = name.isNotBlank() && name == name.trim() &&
        name !in setOf("0", "null") && name.length <= 192 &&
        name.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } &&
        name.toByteArray(Charsets.UTF_8).let { it.size <= 192 && it.toString(Charsets.UTF_8) == name }

    fun namesFor(provider: String, points: Int, names: List<String>): List<String> =
        if (provider == "tmap" && points in 2..30_000 && names.size == points-1)
            names.map { if (valid(it)) it else "" } else emptyList()

    /** Actual Paint glyph extents relative to its left-aligned baseline. */
    data class Glyph(val left: Float, val top: Float, val right: Float, val bottom: Float)
    data class Label(val text: String, val segment: Int, val anchor: NativeMapScale.Point,
                     val x: Float, val baseline: Float, val box: NativeMapScale.Box)
    private data class Segment(val index: Int, val name: String, val a: NativeMapScale.Point,
                               val b: NativeMapScale.Point) {
        val length = hypot(b.x-a.x,b.y-a.y)
    }

    // Clip for choosing an anchor on the visible part of the actual line;
    // never clamp an offscreen label into a different geographic location.
    private fun visible(a: NativeMapScale.Point, b: NativeMapScale.Point, width: Int,
                        height: Int): Pair<NativeMapScale.Point, NativeMapScale.Point>? {
        var start = 0.0
        var end = 1.0
        val dx = b.x.toDouble()-a.x
        val dy = b.y.toDouble()-a.y
        fun restrict(v: Double, d: Double, limit: Double): Boolean {
            if (d == 0.0) return v in 0.0..limit
            val p = -v/d
            val q = (limit-v)/d
            start = maxOf(start,minOf(p,q))
            end = minOf(end,maxOf(p,q))
            return start <= end
        }
        if (!restrict(a.x.toDouble(),dx,width.toDouble()) ||
            !restrict(a.y.toDouble(),dy,height.toDouble())) return null
        fun point(t: Double) = NativeMapScale.Point((a.x+dx*t).toFloat(),(a.y+dy*t).toFloat())
        return point(start) to point(end)
    }

    fun place(route: List<NativeMapScale.Point>, names: List<String>, width: Int, height: Int,
              reserved: List<NativeMapScale.Box>, maximum: Int,
              measure: (String) -> Glyph): List<Label> {
        if (width < 64 || height < 40 || maximum <= 0 || route.size !in 2..30_000 ||
            names.size != route.size-1 || names.none { it.isNotEmpty() } ||
            route.any { !it.x.isFinite() || !it.y.isFinite() }) return emptyList()
        val visible = ArrayList<Segment>()
        for (i in names.indices) {
            val (a,b) = visible(route[i],route[i+1],width,height) ?: continue
            visible += Segment(i,names[i],a,b)
            // Dense geometry is more important than an optional name.
            if (visible.size > 1024) return emptyList()
        }
        val candidates = visible.filter { valid(it.name) && it.length >= 12f }
            .sortedWith(compareByDescending<Segment> { it.length }.thenBy { it.index }).take(24)
        val result = mutableListOf<Label>()
        val used = mutableSetOf<String>()
        for (segment in candidates) {
            if (segment.name in used) continue
            val g = measure(segment.name)
            val w = g.right-g.left
            val h = g.bottom-g.top
            if (!w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f ||
                w > width-8f || h > height-8f) continue
            val anchor = NativeMapScale.Point((segment.a.x+segment.b.x)/2,(segment.a.y+segment.b.y)/2)
            val nx = -(segment.b.y-segment.a.y)/segment.length
            val ny = (segment.b.x-segment.a.x)/segment.length
            val halfW = w/2+2f
            val halfH = h/2+2f
            val offset = abs(nx)*halfW+abs(ny)*halfH+6f
            if (offset > minOf(64f,width*0.24f)) continue
            for (sign in listOf(1f,-1f)) {
                val cx = anchor.x+sign*nx*offset
                val cy = anchor.y+sign*ny*offset
                val box = NativeMapScale.Box(cx-halfW,cy-halfH,cx+halfW,cy+halfH)
                if (box.left < 2f || box.top < 2f || box.right > width-2f || box.bottom > height-2f ||
                    reserved.any { it.overlaps(box) } || result.any { it.box.expanded(2f).overlaps(box) }) continue
                val safe = box.expanded(3f)
                if (visible.any { NativeMapScale.crosses(it.a,it.b,safe) }) continue
                // If another road (including an unnamed connector) crosses
                // the space between the anchor and text, association is unclear.
                val association = NativeMapScale.Box(minOf(anchor.x,box.left),minOf(anchor.y,box.top),
                    maxOf(anchor.x,box.right),maxOf(anchor.y,box.bottom)).expanded(2f)
                if (visible.any { it.name != segment.name && NativeMapScale.crosses(it.a,it.b,association) }) continue
                result += Label(segment.name,segment.index,anchor,cx-(g.left+g.right)/2,
                    cy-(g.top+g.bottom)/2,box)
                used += segment.name
                break
            }
            if (result.size >= minOf(3,maximum)) break
        }
        return result
    }
}
