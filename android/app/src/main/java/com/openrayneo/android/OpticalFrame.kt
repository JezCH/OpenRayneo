// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A single optical frame language for the five real destinations. */
// Keep optical geometry for the focal plane, not every button or content group.
internal val OpticalFrameShape = RoundedCornerShape(topStart = 8.dp, topEnd = 18.dp, bottomEnd = 8.dp, bottomStart = 18.dp)
internal val OpticalControlShape = RoundedCornerShape(10.dp)
private val OpticalFocalCut = 12.dp
private val OpticalFocalShape = CutCornerShape(OpticalFocalCut)

/** EDITH-inspired optical aperture: a machined, opaque reading plane.
 * The two edge accents are stationary material highlights, never status.
 * No texture, simulated telemetry or glow is placed behind text.
 */
@Composable
internal fun Modifier.opticalFocalEdge(): Modifier {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .5f
    return drawWithCache {
        val inset = .5f
        val left = inset
        val top = inset
        val right = size.width - inset
        val bottom = size.height - inset
        val cut = OpticalFocalCut.toPx().coerceAtMost((size.minDimension / 2f - inset).coerceAtLeast(0f))
        val outline = Path().apply {
            moveTo(left + cut, top)
            lineTo(right - cut, top)
            lineTo(right, top + cut)
            lineTo(right, bottom - cut)
            lineTo(right - cut, bottom)
            lineTo(left + cut, bottom)
            lineTo(left, bottom - cut)
            lineTo(left, top + cut)
            close()
        }
        val edge = Brush.linearGradient(
            0f to colors.primary.copy(alpha = if (dark) .46f else .32f),
            .34f to colors.outlineVariant,
            1f to colors.outlineVariant,
            start = Offset.Zero, end = Offset(size.width * .72f, size.height * .82f),
        )
        // Short interrupted rails emphasize the aperture without adding a second
        // frame or reducing the measured content/interaction area.
        val rail = 28.dp.toPx().coerceAtMost((size.width - 2f * cut - 4f).coerceAtLeast(0f) / 3f)
        val railInset = 2.dp.toPx()
        val gleam = colors.primary.copy(alpha = if (dark) .82f else .68f)
        // A narrow inner bevel gives the machined aperture a material edge.
        // Keep it inside the existing content inset, with no light behind text.
        val bevel = 3.dp.toPx()
        val bevelCut = (cut - bevel * .6f).coerceAtLeast(0f)
        val upperFacet = Path().apply {
            moveTo(left + bevel, top + bevel + bevelCut)
            lineTo(left + bevel + bevelCut, top + bevel)
            lineTo(right - bevel - bevelCut, top + bevel)
        }
        val lowerFacet = Path().apply {
            moveTo(right - bevel, bottom - bevel - bevelCut)
            lineTo(right - bevel - bevelCut, bottom - bevel)
            lineTo(left + bevel + bevelCut, bottom - bevel)
        }
        val highlight = if (dark) colors.onSurface.copy(alpha = .08f) else Color.White.copy(alpha = .82f)
        val shadow = colors.onSurface.copy(alpha = if (dark) .035f else .09f)
        onDrawWithContent {
            drawContent()
            if (size.width > 1f && size.height > 1f) {
                drawPath(outline, brush = edge, style = Stroke(1f))
                if (size.minDimension > 2f * (cut + bevel)) {
                    drawPath(upperFacet, color = highlight, style = Stroke(1f))
                    drawPath(lowerFacet, color = shadow, style = Stroke(1f))
                }
                if (rail > 0f && size.height > 2f * (cut + railInset)) {
                    drawLine(gleam, Offset(left + cut + railInset, top + railInset),
                        Offset(left + cut + railInset + rail, top + railInset), 1.5.dp.toPx(), StrokeCap.Butt)
                    drawLine(gleam, Offset(right - cut - railInset - rail, bottom - railInset),
                        Offset(right - cut - railInset, bottom - railInset), 1.5.dp.toPx(), StrokeCap.Butt)
                }
            }
        }
    }
}
private val FrameTabs = CompanionRoutePolicy.workspaces

@Composable
internal fun OpticalFrameHeader(title: String, isDetail: Boolean, compact: Boolean, back: () -> Unit, settings: () -> Unit,
    status: (@Composable () -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val dense = compact || LocalDensity.current.fontScale > 1.3f
    Column(Modifier.fillMaxWidth().background(colors.background)
        .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        Row(Modifier.fillMaxWidth().heightIn(min = if (dense) 48.dp else 56.dp)
            .padding(horizontal = if (dense) 8.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (dense) 4.dp else 8.dp)) {
            if (isDetail) IconButton(onClick = back) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "뒤로") }
            else Box(Modifier.size(if (dense) 28.dp else 36.dp), contentAlignment = Alignment.Center) {
                OpticalFrameGlyph(FrameTabs.firstOrNull { it.second == title }?.first ?: 0, colors.primary,
                    Modifier.size(if (dense) 22.dp else 30.dp))
            }
            Text(title, style = if (dense || isDetail) MaterialTheme.typography.titleLarge
                else MaterialTheme.typography.headlineSmall,
                modifier = Modifier.weight(1f).semantics { heading() })
            status?.invoke()
            if (!isDetail) IconButton(onClick = settings) { Icon(Icons.Outlined.Settings, "설정") }
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
}

/** Width allocation preserves full names and minimum targets before equal spacing.
 * If required widths exceed the viewport, the caller scrolls instead of shrinking. */
internal fun opticalTabWidths(available: Float, minimums: List<Float>): List<Float> {
    if (minimums.isEmpty()) return emptyList()
    val required = minimums.map { it.coerceAtLeast(48f) }
    val equal = available / required.size
    if (required.all { it <= equal }) return List(required.size) { equal }
    val extra = ((available - required.sum()) / required.size).coerceAtLeast(0f)
    return required.map { it + extra }
}

/** No Material navigation pill: a flat optical instrument strip with a selected edge. */
@Composable
internal fun OpticalFrameNavigation(selected: Int, pending: Int, select: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val enlarged = density.fontScale > 1.3f
    val measurer = rememberTextMeasurer(cacheSize = 16)
    val labelStyle = MaterialTheme.typography.labelMedium
    val minimums = FrameTabs.map { (_, label) ->
        val measured = listOf(FontWeight.Medium, FontWeight.SemiBold).maxOf { weight ->
            measurer.measure(AnnotatedString(label), style = labelStyle.copy(fontWeight = weight),
                softWrap = false, maxLines = 1).size.width
        }
        // Keep normal type scaling, both selection weights and a rounding cushion.
        maxOf(48f, with(density) { measured.toDp().value } + 4f)
    }
    val stripScroll = rememberScrollState()
    Column(Modifier.fillMaxWidth().background(colors.background)
        .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))) {
        HorizontalDivider(color = colors.outlineVariant)
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            val widths = opticalTabWidths(maxWidth.value, minimums)
            val scrollTabs = minimums.sum() > maxWidth.value
            Row(Modifier.fillMaxWidth().selectableGroup()
                .then(if (scrollTabs) Modifier.horizontalScroll(stripScroll) else Modifier)) {
            FrameTabs.forEachIndexed { position, (index, label) ->
                val active = selected == index
                val ink = if (active) colors.primary else colors.onSurfaceVariant
                val interaction = remember { MutableInteractionSource() }
                val focused by interaction.collectIsFocusedAsState()
                val pressed by interaction.collectIsPressedAsState()
                val shape = CutCornerShape(bottomStart = 8.dp, bottomEnd = 8.dp)
                val idle = if (active) colors.surfaceContainerLow else Color.Transparent
                val face = opticalPressFill(pressed, idle, colors.surfaceContainerHigh)
                // The shallow selected plane is distinct from a press or keyboard focus.
                // Do not change the destination, selection semantics, or tab hit area.
                val tabWidth = if (scrollTabs) Modifier.width(widths[position].dp)
                    else Modifier.weight(widths[position])
                Column(tabWidth.heightIn(min = 60.dp)
                    .clip(shape)
                    .background(face)
                    .then(if (focused) Modifier.border(2.dp, colors.primary, shape) else Modifier)
                    .selectable(selected = active, onClick = { select(index) }, role = Role.Tab,
                        interactionSource = interaction, indication = LocalIndication.current),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    // A short registration bar belongs only to the selected destination.
                    // Its angled ends echo the aperture without implying progress.
                    Box(Modifier.width(28.dp).height(2.dp)
                        .background(if (active) colors.primary else Color.Transparent, CutCornerShape(1.dp)))
                    BadgedBox(badge = {
                        if (index == CompanionRoutePolicy.HOME && pending > 0) Badge { Text(pending.toString()) }
                    }) {
                        Box(
                            Modifier.padding(top = if (enlarged) 1.dp else 3.dp)
                                .size(width = 42.dp, height = if (enlarged) 24.dp else 30.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            // The prism's separated blades need the full icon canvas;
                            // its actual silhouette is inset. Keep the slot and tab hit target.
                            OpticalFrameGlyph(index, ink, Modifier.size(24.dp))
                        }
                    }
                    Text(label, color = ink, style = labelStyle,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1, softWrap = false,
                        modifier = Modifier.padding(bottom = if (enlarged) 4.dp else 6.dp))
                }
            }
            }
        }
    }
}

/** Shared 24-unit master stroke for original outline glyphs, at least one physical pixel. */
internal fun opticalGlyphStroke(side: Float): Float = (side * 1.65f / 24f).coerceAtLeast(1f)

/** Shared EDITH prism and original destination glyphs, including the Nexus graph. */
@Composable
internal fun OpticalFrameGlyph(index: Int, color: Color, modifier: Modifier = Modifier) {
    if (index == 0) {
        // Use the same original EDITH geometry as the workspace and ready state.
        // The functional shell mark remains flat and uses the caller's selection ink.
        Canvas(modifier) { drawEdithPrism(color) }
        return
    }
    Canvas(modifier) {
        val side = size.minDimension
        if (side <= 0f) return@Canvas
        val stroke = opticalGlyphStroke(side)
        val insetX = (size.width - side) / 2f
        val insetY = (size.height - side) / 2f
        fun p(x: Float, y: Float) = Offset(insetX + x*side, insetY + y*side)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(color, p(x1,y1), p(x2,y2), stroke, StrokeCap.Round)
        fun outline(vararg points: Pair<Float, Float>) {
            val path = Path().apply {
                val closed = points.first() == points.last()
                val first = p(points.first().first, points.first().second)
                moveTo(first.x, first.y)
                val tail = if (closed) points.drop(1).dropLast(1) else points.drop(1)
                tail.forEach { point -> val position = p(point.first, point.second); lineTo(position.x, position.y) }
                if (closed) close()
            }
            drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round,
                join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
        when (index) {
            CompanionRoutePolicy.HOME -> {
                // The optical shell retains its EDITH prism; Home gets a
                // separate, recognizable outline with a single doorway.
                outline(.12f to .45f,.50f to .12f,.88f to .45f)
                outline(.22f to .38f,.22f to .88f,.78f to .88f,.78f to .38f)
                outline(.42f to .88f,.42f to .60f,.58f to .60f,.58f to .88f)
            }
            1 -> {
                outline(.16f to .5f,.5f to .16f,.84f to .5f,.5f to .84f,.16f to .5f)
                line(.5f,.37f,.5f,.63f); line(.37f,.5f,.63f,.5f)
            }
            2 -> {
                outline(.13f to .28f,.5f to .08f,.87f to .28f,.5f to .48f,.13f to .28f)
                outline(.13f to .49f,.5f to .69f,.87f to .49f)
                outline(.13f to .7f,.5f to .9f,.87f to .7f)
            }
            3 -> {
                for (x in listOf(.12f,.58f)) for (y in listOf(.12f,.58f))
                    outline(x to y,(x+.3f) to y,(x+.3f) to (y+.3f),x to (y+.3f),x to y)
            }
            CompanionRoutePolicy.NEXUS -> {
                // Distinct graph glyph for the real Nexus monitor.
                line(.50f,.20f,.20f,.72f); line(.50f,.20f,.80f,.72f); line(.20f,.72f,.80f,.72f)
                listOf(p(.50f,.20f), p(.20f,.72f), p(.80f,.72f), p(.50f,.55f)).forEach { center ->
                    drawCircle(color, radius = side * .085f, center = center)
                }
            }
            else -> {
                // Recenter the shallow glasses silhouette; use equal visual
                // insets instead of putting the outer stems at the viewport edge.
                outline(.08f to .40f,.15f to .73f,.43f to .73f,.47f to .40f,.08f to .40f)
                outline(.53f to .40f,.57f to .73f,.85f to .73f,.92f to .40f,.53f to .40f)
                line(.47f,.44f,.53f,.44f); line(.08f,.40f,.08f,.27f); line(.92f,.40f,.92f,.27f)
            }
        }
    }
}

/** Primary display area: deliberate optical geometry, not a generic rounded card. */
@Composable
internal fun OpticalHeroPanel(content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    // A restrained optical edge is isolated from the opaque reading plane.
    // No dynamic light, blur or shader behind text.
    Column(Modifier.fillMaxWidth().clip(OpticalFocalShape)
        .background(colors.surfaceContainerLow)
        .opticalFocalEdge()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun OpticalWorkspaceHeading(
    title: String, detail: String, glyph: Int,
    detailColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showGlyph = maxWidth >= 300.dp && LocalDensity.current.fontScale <= 1.3f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = detailColor)
            }
            if (showGlyph)
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    OpticalFrameGlyph(glyph, colors.primary, Modifier.size(32.dp))
                }
        }
    }
}
