// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.luminance
import kotlin.math.abs

/**
 * An expressive optical field with a reduced-density small state mark.
 * The geometry is illustrative, never measured activity or progress.
 * Only an observed AI request causes a finite alignment transition.
 */
@Composable
internal fun EdithSpatialCore(
    modifier: Modifier,
    tone: OpticalStatusTone,
    expanded: Boolean,
    requesting: Boolean = false,
) {
    val ink = opticalStatusInk(tone)
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .5f
    val foreground = if (dark && tone == OpticalStatusTone.READY) colors.onSurface else ink
    val field = remember(expanded) { EdithSpatialGeometry.build(compact = !expanded) }
    val alignment = animateFloatAsState(
        targetValue = if (requesting) 1f else 0f,
        animationSpec = tween(320),
        label = "edith-spatial-alignment",
    )
    Spacer(modifier.drawWithCache {
        val unit = minOf(size.width / 2.95f, size.height / 1.58f)
        val focal = Offset(size.width * .5f, size.height * .5f)
        fun position(p: EdithSpatialGeometry.Point) = focal + Offset(p.x * unit, p.y * unit)
        // Group paths by depth and emphasis so static geometry allocates only
        // on size/theme change. Far planes are subdued; nearer traces occlude
        // the visual competition rather than adding all points at full power.
        val paths = Array(7) { Array(2) { Path() } }
        for (segment in field.segments) {
            val a = position(segment.a)
            val b = position(segment.b)
            paths[segment.band][if (segment.emphasis) 1 else 0].apply {
                moveTo(a.x, a.y)
                lineTo(b.x, b.y)
            }
        }
        val nodeGroups = field.nodes.groupBy { it.band }.mapValues { (_, nodes) ->
            nodes.map { position(it.point) to it.emphasis }
        }
        val glow = if (expanded && tone == OpticalStatusTone.READY && dark)
            Brush.radialGradient(
                listOf(ink.copy(alpha = .11f), ink.copy(alpha = 0f)),
                center = focal, radius = unit.coerceAtLeast(1f) * .42f,
            ) else null
        val base = if (expanded) (unit * .0065f).coerceAtLeast(.65f) else (unit * .035f).coerceAtLeast(.7f)
        onDrawBehind {
            if (unit <= 0f) return@onDrawBehind
            glow?.let { drawCircle(it, radius = unit * .42f, center = focal) }
            for (band in 0..6) {
                // Compose animation duration scale is respected by animateFloatAsState.
                val contraction = 1f - alignment.value * (.08f + abs(band - 3) * .026f)
                val depth = band / 6f
                val alpha = if (expanded) .12f + depth * .43f else .32f + depth * .46f
                scale(contraction, contraction, pivot = focal) {
                    drawPath(paths[band][0], ink.copy(alpha = alpha),
                        style = Stroke(width = base * (.72f + depth * .48f), cap = StrokeCap.Butt))
                    drawPath(paths[band][1], foreground.copy(alpha = (alpha + .26f).coerceAtMost(1f)),
                        style = Stroke(width = base * 1.24f, cap = StrokeCap.Butt))
                    nodeGroups[band]?.forEach { (p, bright) ->
                        drawCircle(
                            if (bright) foreground.copy(alpha = .9f) else ink.copy(alpha = alpha),
                            radius = base * if (bright) 1.2f else .72f,
                            center = p,
                        )
                    }
                }
            }
        }
    })
}
