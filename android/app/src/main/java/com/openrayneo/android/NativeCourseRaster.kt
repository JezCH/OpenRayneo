// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import java.io.ByteArrayOutputStream
import kotlin.math.cos

/**
 * Render the actual user-selected route coordinates into a stock-sized PNG.
 * No basemap, position, turn instruction, ETA, or route/provider identity
 * is invented. A full-course thumbnail is distinct from the optional
 * mini view centered on a measured, validated GPS fix. Only an independently
 * valid measured direction of travel may rotate that mini view; never infer
 * direction from the route, a stale fix, or phone orientation.
 * Session.submitRaster still requires a correlated view and negotiated limits.
 */
internal object NativeCourseRaster {
    class Preview(val mini: ByteArray, val overview: ByteArray)

    internal class PngLimitExceeded : IllegalArgumentException("순정 경로 PNG 크기 한도 초과")

    // Prefer the existing antialiased rendering. Only retry the same geometry
    // without subpixel antialiasing when its PNG is too large.
    internal fun fitPng(maxBytes: Int, draw: (Boolean) -> ByteArray): ByteArray {
        require(maxBytes > 0)
        val first = draw(true)
        if (first.size in 1..maxBytes) return first
        val second = draw(false)
        if (second.size in 1..maxBytes) return second
        throw PngLimitExceeded()
    }

    internal fun negotiatedBytes(limits: NativeNavigationCapabilities.RasterLimits,
                                 view: NativeRasterFrame.View): Int {
        val size = if (view == NativeRasterFrame.View.MINI) limits.mini else limits.overview
        val stock = if (view == NativeRasterFrame.View.MINI) 65_536 else 262_144
        return minOf(stock, size.maxBytes, size.maxFragments * limits.fragmentBytes)
    }

    fun preview(course: NaverWalkingCourse.Course): Preview {
        val renderer = Renderer(course)
        return Preview(renderer.render(NativeRasterFrame.View.MINI),
            renderer.render(NativeRasterFrame.View.OVERVIEW))
    }

    fun render(course: NaverWalkingCourse.Course, view: NativeRasterFrame.View,
               measured: NaverWalkingCourse.Point? = null): ByteArray =
        Renderer(course).render(view, measured)

    // A direction-up view should show more of the route ahead, not equal
    // amounts in front and behind. When direction is unknown, retain north-up
    // and the centered marker rather than implying a forward direction.
    internal data class Viewport(val anchorX: Float, val anchorY: Float, val rotation: Float) {
        fun radiusPixels(width: Int, height: Int): Double = kotlin.math.hypot(
            maxOf(anchorX.toDouble(), width - anchorX.toDouble()),
            maxOf(anchorY.toDouble(), height - anchorY.toDouble()))
    }

    internal fun viewport(width: Int, height: Int, moving: Boolean,
                          travelBearingDegrees: Float?): Viewport {
        val bearing = travelBearingDegrees?.takeIf { moving && it.isFinite() && it >= 0f && it < 360f }
        return Viewport(width / 2f, if (bearing == null) height / 2f else height * 2f / 3f,
            bearing?.let { -it } ?: 0f)
    }

    /** Route-local immutable geometry shared by both views and all measured
     * fixes. Keep projection, bounds and route identity in one renderer.
     * Only the viewport, moving marker and pixels change per observation. */
    class Renderer(private val course: NaverWalkingCourse.Course, private val background: OfflineBasemap.Session? = null,
                   namedRoute: OfflineWalkingRoute.Route? = null) {
        private val points = course.points.also { require(it.size in 2..30_000) }
        // Only the accepted route that owns this exact geometry may supply
        // names. Imported courses and ordinary previews cannot invent names.
        private val roadNames = namedRoute?.takeIf { it.course === course }?.let {
            NativeMapRoadLabels.namesFor(it.provider,points.size,it.segmentRoadNames)
        }.orEmpty()
        private val longitudeScale = cos(Math.toRadians(points.map { it.latitude }.average())).coerceAtLeast(0.000001)
        // North up, longitude unwrapped across the date line.
        private val xy = run {
            var previous = points.first().longitude
            var longitude = previous
            points.mapIndexed { index, point ->
                if (index > 0) {
                    var delta = point.longitude - previous
                    if (delta > 180.0) delta -= 360.0
                    if (delta < -180.0) delta += 360.0
                    longitude += delta
                    previous = point.longitude
                }
                longitude * longitudeScale to point.latitude
            }
        }
        private val minX = xy.minOf { it.first }; private val maxX = xy.maxOf { it.first }
        private val minY = xy.minOf { it.second }; private val maxY = xy.maxOf { it.second }

        fun render(view: NativeRasterFrame.View, measured: NaverWalkingCourse.Point? = null,
                   travelBearingDegrees: Float? = null,
                   maxPngBytes: Int? = null,
                   viewLimits: NativeNavigationCapabilities.ViewLimits? = null,
                   progress: OfflineRouteProgress.RasterProgress? = null,
                   turnPointIndex: Int? = null,
                   nextTurnMeters: Int? = null): ByteArray {
            // Local previews keep the legacy size; live rendering uses the current negotiated view.
            val width = viewLimits?.width ?: if (view == NativeRasterFrame.View.MINI) 184 else 540
            val height = viewLimits?.height ?: if (view == NativeRasterFrame.View.MINI) 90 else 220
            require(if (view == NativeRasterFrame.View.MINI) NativeNavigationCapabilities.supportsMiniSize(width, height)
                else width == 540 && height == 220)
            val stockBound = if (view == NativeRasterFrame.View.MINI) 65_536 else 262_144
            val upperBound = minOf(stockBound, maxPngBytes ?: stockBound)
            val margin = if (view == NativeRasterFrame.View.MINI) 9.0 else 14.0
            val position=measured?.let {
                val first=xy.first().first/longitudeScale
                var lon=it.longitude
                while(lon-first>180) lon-=360
                while(lon-first< -180) lon+=360
                lon*longitudeScale to it.latitude
            }
            val moving=position!=null && view==NativeRasterFrame.View.MINI
            // Clockwise bearing from true north; the screen rotates in the
            // opposite direction about the measured marker. No bearing cache.
            val viewport = viewport(width, height, moving, travelBearingDegrees)
            val rotation = viewport.rotation
            val centerX=if(moving) checkNotNull(position).first else (minX+maxX)/2.0
            val centerY=if(moving) checkNotNull(position).second else (minY+maxY)/2.0
            val zoomTurn = turnPointIndex?.takeIf { moving && it in 1 until xy.lastIndex }
                ?.let { xy[it] }
            val scale = if (moving) 111_195.0 * (zoomTurn?.let {
                NativeMiniZoom.pixelsPerMeter(width, height, viewport.anchorX, viewport.anchorY,
                    rotation, (it.first - centerX) * 111_195.0,
                    (it.second - centerY) * 111_195.0, nextTurnMeters)
            } ?: NativeMiniZoom.BASE) else minOf(
                (width - 2 * margin) / (maxX - minX).coerceAtLeast(1e-12),
                (height - 2 * margin) / (maxY - minY).coerceAtLeast(1e-12))
            fun pixel(point: Pair<Double, Double>) =
                (viewport.anchorX + (point.first - centerX) * scale).toFloat() to
                    (viewport.anchorY - (point.second - centerY) * scale).toFloat()
            // The map reader returns WGS84 geometry, not bitmap tiles. Apply
            // the very same local projection, rotation and scale as the path.
            // The farthest corner from the actual anchor bounds the lookup at
            // every rotation, including the asymmetric forward-looking view.
            val radiusDegrees = viewport.radiusPixels(width, height) / scale
            val mapPaths = if (background == null) null else runCatching {
                background?.lookup(view, centerY, centerX / longitudeScale,
                    radiusDegrees, radiusDegrees / longitudeScale, scale * longitudeScale)?.map { feature ->
                    val shape = Path()
                    feature.points.forEachIndexed { i, p ->
                        val (x,y) = pixel(p.longitude * longitudeScale to p.latitude)
                        if (i == 0) shape.moveTo(x,y) else shape.lineTo(x,y)
                    }
                    feature.kind to shape
                }
            }.getOrNull()
            val path = Path()
            xy.forEachIndexed { index, point ->
                val (x, y) = pixel(point)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            // A bright suffix follows the dimmed full path. Draw it last so
            // repeated/crossing geometry ahead always wins. The split is on
            // the original projected segment, not at the off-path GPS dot.
            val ahead = progress?.takeIf { it.matchesCourse(course, measured) }?.let { part ->
                val a = xy[part.segment]
                val b = xy[part.segment + 1]
                val split = a.first + (b.first - a.first) * part.fraction to
                    a.second + (b.second - a.second) * part.fraction
                Path().apply {
                    val (x,y) = pixel(split)
                    moveTo(x,y)
                    for (i in part.segment + 1 until xy.size) {
                        val (px,py) = pixel(xy[i])
                        lineTo(px,py)
                    }
                }
            }
            fun screen(point: Pair<Double, Double>): NativeRouteTurnMarker.Pixel {
                val (x, y) = pixel(point)
                return NativeRouteTurnMarker.rotated(NativeRouteTurnMarker.Pixel(x, y),
                    NativeRouteTurnMarker.Pixel(viewport.anchorX, viewport.anchorY), rotation)
            }
            val turnMarker = turnPointIndex?.takeIf { measured != null && it in 1 until xy.lastIndex }
                ?.let { screen(xy[it]) }
            // Optional ruler uses the same inverse projection, not provider
            // route length or a fixed zoom label. Preserve actual geometry.
            val scaleProjection = NativeMapScale.Projection(viewport.anchorX, viewport.anchorY,
                centerY, longitudeScale, scale, rotation)
            val scaleRoute by lazy(LazyThreadSafetyMode.NONE) {
                xy.map { screen(it).let { p -> NativeMapScale.Point(p.x,p.y) } }
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                fun draw(antialias: Boolean, includeBackground: Boolean): ByteArray {
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(Color.BLACK)
                    val paint = Paint().apply {
                        isAntiAlias = antialias
                        color = Color.WHITE
                        strokeWidth = if (view == NativeRasterFrame.View.MINI) 2f else 3f
                        strokeCap = Paint.Cap.ROUND
                        strokeJoin = Paint.Join.ROUND
                        style = Paint.Style.STROKE
                    }
                    val saved = canvas.save()
                    canvas.rotate(rotation, viewport.anchorX, viewport.anchorY)
                    if (includeBackground && mapPaths != null) {
                        for (kind in listOf(OfflineBasemap.Kind.BUILDING, OfflineBasemap.Kind.ROAD)) {
                            paint.color = if (kind == OfflineBasemap.Kind.ROAD) Color.rgb(136,136,136) else Color.rgb(70,70,70)
                            paint.strokeWidth = if (kind == OfflineBasemap.Kind.ROAD) 1.5f else 0.8f
                            mapPaths.forEach { (type, shape) -> if (type == kind) canvas.drawPath(shape, paint) }
                        }
                        // Black casing keeps the actual route distinguishable.
                        paint.color = Color.BLACK
                        paint.strokeWidth = if (view == NativeRasterFrame.View.MINI) 5f else 6f
                        canvas.drawPath(path, paint)
                        paint.color = Color.WHITE
                        paint.strokeWidth = if (view == NativeRasterFrame.View.MINI) 2f else 3f
                    }
                    if (ahead != null) {
                        // A preceding planned segment is not proof of travel.
                        // Keep it visible, brighter than the optional road layer,
                        // and preserve full geometry even in the PNG fallback.
                        paint.color = Color.rgb(180,180,180)
                        canvas.drawPath(path, paint)
                        paint.color = Color.WHITE
                        canvas.drawPath(ahead, paint)
                    } else canvas.drawPath(path, paint)
                    // Circle = recorded start; square = recorded end; measured marker below.
                    val (sx, sy) = pixel(xy.first())
                    val (ex, ey) = pixel(xy.last())
                    val radius = if (view == NativeRasterFrame.View.MINI) 4f else 6f
                    canvas.drawCircle(sx, sy, radius, paint)
                    canvas.drawRect(ex - radius, ey - radius, ex + radius, ey + radius, paint)
                    position?.let {
                        val (px,py)=pixel(it)
                        paint.style=Paint.Style.FILL
                        canvas.drawCircle(px,py,3f,paint)
                        paint.style=Paint.Style.STROKE
                        canvas.drawCircle(px,py,6f,paint)
                    }
                    canvas.restoreToCount(saved)
                    // A diamond denotes the upcoming maneuver location, never
                    // a heading arrow. Existing start/end/player and reserved
                    // compass/attribution marks win over a colliding diamond.
                    var shownTurn: NativeRouteTurnMarker.Pixel? = null
                    if (turnMarker != null) {
                        val label = if (includeBackground && mapPaths != null) "© OpenStreetMap" else "ROUTE ONLY"
                        paint.textSize = 8f
                        val attributionWidth = if (background != null) paint.measureText(label) + 6f else 0f
                        val markerRadius = if (view == NativeRasterFrame.View.MINI) 5f else 7f
                        val occupied = listOf(
                            NativeRouteTurnMarker.Occupied(screen(xy.first()), radius + 2f),
                            NativeRouteTurnMarker.Occupied(screen(xy.last()), radius + 3f)
                        ) + listOfNotNull(position?.let {
                            NativeRouteTurnMarker.Occupied(screen(it), 8f)
                        })
                        if (NativeRouteTurnMarker.visible(turnMarker, markerRadius + 2f, width, height,
                                occupied, moving, attributionWidth)) {
                            val x = turnMarker.x
                            val y = turnMarker.y
                            val diamond = Path().apply {
                                moveTo(x, y - markerRadius)
                                lineTo(x + markerRadius, y)
                                lineTo(x, y + markerRadius)
                                lineTo(x - markerRadius, y)
                                close()
                            }
                            paint.style = Paint.Style.STROKE
                            paint.color = Color.BLACK
                            paint.strokeWidth = 4f
                            canvas.drawPath(diamond, paint)
                            paint.color = Color.WHITE
                            paint.strokeWidth = 1.5f
                            canvas.drawPath(diamond, paint)
                            shownTurn = turnMarker
                        }
                    }
                    if (moving) {
                        // A fixed north reference distinguishes travel-up from
                        // north-up fallback. Rotate only the arrow, not its label.
                        val nx = width - 14f
                        val ny = 12f
                        val north = canvas.save()
                        canvas.rotate(rotation, nx, ny)
                        paint.strokeWidth = 1.3f
                        canvas.drawLine(nx, ny + 5f, nx, ny - 5f, paint)
                        canvas.drawLine(nx, ny - 5f, nx - 3f, ny - 1f, paint)
                        canvas.drawLine(nx, ny - 5f, nx + 3f, ny - 1f, paint)
                        canvas.restoreToCount(north)
                        paint.style = Paint.Style.FILL
                        paint.textSize = 8f
                        paint.textAlign = Paint.Align.CENTER
                        canvas.drawText("N", nx, ny + 14f, paint)
                    }
                    if (background != null) {
                        val label = if (includeBackground && mapPaths != null) "© OpenStreetMap" else "ROUTE ONLY"
                        paint.style = Paint.Style.FILL
                        paint.textSize = 8f
                        paint.textAlign = Paint.Align.LEFT
                        paint.color = Color.BLACK
                        canvas.drawRect(0f, height - 11f, paint.measureText(label) + 6f, height.toFloat(), paint)
                        paint.color = Color.WHITE
                        canvas.drawText(label, 3f, height - 2f, paint)
                    }
                    // Never spend another render retry on a decorative ruler:
                    // the existing non-antialiased fallback also omits it.
                    if (antialias) {
                        paint.textSize = if (view == NativeRasterFrame.View.MINI) 8f else 10f
                        fun reserve(p: NativeRouteTurnMarker.Pixel, r: Float) =
                            NativeMapScale.Box(p.x-r,p.y-r,p.x+r,p.y+r)
                        val reserved = buildList {
                            add(reserve(screen(xy.first()),radius+3f))
                            add(reserve(screen(xy.last()),radius+3f))
                            position?.let { add(reserve(screen(it),9f)) }
                            shownTurn?.let { add(reserve(it,if (view == NativeRasterFrame.View.MINI) 8f else 10f)) }
                            if (moving) add(NativeMapScale.Box(width-26f,0f,width.toFloat(),31f))
                            if (background != null) {
                                val credit = if (includeBackground && mapPaths != null) "© OpenStreetMap" else "ROUTE ONLY"
                                // Attribution is always rendered at 8px above.
                                val size = paint.textSize
                                paint.textSize = 8f
                                add(NativeMapScale.Box(0f,height-12f,paint.measureText(credit)+7f,height.toFloat()))
                                paint.textSize = size
                            }
                        }.toMutableList()
                        NativeMapScale.place(width,height,paint.textSize,scaleProjection,
                            scaleRoute,reserved) { paint.measureText(it) }?.let { bar ->
                            reserved += bar.box
                            paint.style = Paint.Style.FILL
                            paint.color = Color.BLACK
                            canvas.drawRect(bar.box.left,bar.box.top,bar.box.right,bar.box.bottom,paint)
                            paint.color = Color.WHITE
                            paint.textAlign = Paint.Align.CENTER
                            canvas.drawText(bar.label,bar.x+bar.pixels/2,bar.y-5f,paint)
                            paint.style = Paint.Style.STROKE
                            paint.strokeWidth = 1f
                            canvas.drawLine(bar.x,bar.y,bar.x+bar.pixels,bar.y,paint)
                            canvas.drawLine(bar.x,bar.y-3f,bar.x,bar.y,paint)
                            canvas.drawLine(bar.x+bar.pixels,bar.y-3f,bar.x+bar.pixels,bar.y,paint)
                        }
                        // Optional source road names are below every existing
                        // route/marker/compass/attribution/ruler in priority.
                        // No extra PNG retry, API request, or inferred labels.
                        if (roadNames.isNotEmpty()) {
                            paint.textSize = if (view == NativeRasterFrame.View.MINI) 10f else 12f
                            paint.textAlign = Paint.Align.LEFT
                            paint.style = Paint.Style.FILL
                            val glyph = android.graphics.Rect()
                            NativeMapRoadLabels.place(scaleRoute,roadNames,width,height,reserved,
                                if (view == NativeRasterFrame.View.MINI) 1 else 3) { text ->
                                paint.getTextBounds(text,0,text.length,glyph)
                                NativeMapRoadLabels.Glyph(glyph.left.toFloat(),glyph.top.toFloat(),
                                    glyph.right.toFloat(),glyph.bottom.toFloat())
                            }.forEach { label ->
                                paint.color = Color.BLACK
                                canvas.drawRect(label.box.left,label.box.top,label.box.right,label.box.bottom,paint)
                                paint.color = Color.WHITE
                                canvas.drawText(label.text,label.x,label.baseline,paint)
                            }
                        }
                    }
                    return ByteArrayOutputStream().use { output ->
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                        output.toByteArray()
                    }
                }
                // Dense routes can produce larger antialiased images. Remove only
                // subpixel antialiasing if needed, not actual route segments.
                // Try the full real background within negotiated limits;
                // then drop only that optional layer, never the actual route.
                val pixels = if (mapPaths != null) runCatching {
                    fitPng(upperBound) { draw(it, true) }
                }.getOrNull() else null
                return pixels ?: fitPng(upperBound) { draw(it, false) }
            } finally {
                bitmap.recycle()
            }
        }
    }
}
