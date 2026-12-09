// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Shared input surface. The caller owns draft/validation; error feedback takes
 * precedence over help. Material retains input, focus, error and IME semantics.
 */
@Composable
internal fun OpticalOutlinedField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    helperText: String? = null,
    errorText: String? = null,
    placeholder: String? = null,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    enabled: Boolean = true,
) {
    val validationError = errorText?.takeIf { it.isNotBlank() }
    val message = validationError ?: helperText?.takeIf { it.isNotBlank() }
    val hint: (@Composable () -> Unit)? = if (placeholder != null) {
        { Text(placeholder) }
    } else null
    val support: (@Composable () -> Unit)? = if (message != null) {
        { Text(message) }
    } else null
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = if (validationError == null) modifier else modifier.semantics { error(validationError) },
        label = { Text(label) },
        placeholder = hint,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        enabled = enabled,
        shape = OpticalControlShape,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        visualTransformation = visualTransformation,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        isError = validationError != null,
        supportingText = support,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            focusedBorderColor = MaterialTheme.colorScheme.primary,
            unfocusedBorderColor = MaterialTheme.colorScheme.outline,
        ),
    )
}

/** One optical search surface; queries remain caller-owned and update as typed. */
@Composable
internal fun OpticalSearchField(value: String, onValueChange: (String) -> Unit, label: String) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Preserve the search label and text area at expanded font sizes. The
    // magnifier is decorative; the clear control and IME action stay available.
    val compact = LocalConfiguration.current.screenWidthDp <= OpticalMetrics.compactScreenWidthDp ||
        LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale
    val searchIcon: (@Composable () -> Unit)? = if (compact) null else {
        { Icon(Icons.Outlined.Search, null) }
    }
    val clearIcon: (@Composable () -> Unit)? = if (value.isEmpty()) null else {
        { IconButton(onClick = { onValueChange("") }) { Icon(Icons.Outlined.Clear, "검색어 지우기") } }
    }
    OpticalOutlinedField(
        value, onValueChange, label, modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); keyboard?.hide() }),
        leadingIcon = searchIcon,
        trailingIcon = clearIcon,
    )
}

/** Quiet secondary information plane. Its asymmetric edge echoes the
 * primary aperture without repeating the focal rails or competing with text.
 */
@Composable
internal fun OpticalPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = OpticalFrameShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f)),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

/** Press is immediate; only the decorative release surface settles.
 * No state, focus, permission or action is deferred by this transition.
 * Compose uses the system animation duration scale.
 */
@Composable
internal fun opticalPressFill(pressed: Boolean, idle: Color, down: Color): Color {
    val fill by animateColorAsState(
        targetValue = if (pressed) down else idle,
        animationSpec = tween(durationMillis = if (pressed) 0 else OpticalMetrics.pressReleaseMillis, easing = LinearOutSlowInEasing),
        label = "optical-press-surface",
    )
    return fill
}

/** One labeled switch target. Keep recovery/navigation actions outside it. */
@Composable
internal fun OpticalSwitchRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    val shape = OpticalControlShape
    val fill = opticalPressFill(enabled && pressed, Color.Transparent, colors.surfaceContainerHigh)
    Row(
        Modifier.fillMaxWidth().heightIn(min = OpticalMetrics.touchTarget).clip(shape)
            .background(if (enabled) fill else Color.Transparent)
            .then(if (enabled && focused) Modifier.border(OpticalMetrics.focusStroke, colors.primary, shape) else Modifier)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch,
                interactionSource = interaction, indication = LocalIndication.current,
                onValueChange = onCheckedChange)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** One semantic checkbox target, including its full explanatory text.
 * Selection changes only the caller's draft; callers own consent and execution.
 */
@Composable
internal fun OpticalCheckRow(
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val shape = OpticalControlShape
    val colors = MaterialTheme.colorScheme
    val idle = if (checked) colors.surfaceContainerHigh else Color.Transparent
    val face = opticalPressFill(enabled && pressed, idle, colors.surfaceContainerHighest)
    Row(
        Modifier.fillMaxWidth().heightIn(min = OpticalMetrics.touchTarget)
            .clip(shape)
            .background(if (enabled) face else idle)
            .then(if (enabled && focused) Modifier.border(OpticalMetrics.focusStroke, colors.primary, shape) else Modifier)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox,
                interactionSource = interaction, indication = LocalIndication.current,
                onValueChange = onCheckedChange)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled,
            modifier = Modifier.padding(top = 2.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
    }
}

/** Preserve platform modal focus/dismissal and semantic action slots. */
@Composable
internal fun OpticalDecisionDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Box(Modifier.semantics { heading() }) { title() } },
        text = text,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
        shape = MaterialTheme.shapes.large,
        containerColor = colors.surfaceContainerLow,
        titleContentColor = colors.onSurface,
        textContentColor = colors.onSurfaceVariant,
        tonalElevation = 0.dp,
    )
}

@Composable
internal fun OpticalDialogConfirm(
    onClick: () -> Unit,
    enabled: Boolean = true,
    destructive: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    if (!destructive) ToolButton(onClick = onClick, enabled = enabled, content = content)
    else {
        val colors = MaterialTheme.colorScheme
        val interaction = remember { MutableInteractionSource() }
        val focused by interaction.collectIsFocusedAsState()
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget),
            shape = OpticalControlShape,
            colors = ButtonDefaults.buttonColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer),
            border = if (enabled && focused) BorderStroke(OpticalMetrics.focusStroke, colors.onErrorContainer) else null,
            interactionSource = interaction,
            content = content,
        )
    }
}

@Composable
internal fun OpticalDialogDismiss(onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    TextButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = OpticalMetrics.touchTarget)
            .then(if (focused) Modifier.border(OpticalMetrics.focusStroke, MaterialTheme.colorScheme.primary, OpticalControlShape) else Modifier),
        shape = OpticalControlShape,
        interactionSource = interaction,
        content = content,
    )
}

/** A single radio target including the full label; callers own selection. */
@Composable
internal fun OpticalRadioRow(
    selected: Boolean,
    onClick: () -> Unit,
    label: String,
    enabled: Boolean = true,
    labelStyle: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    val idle = if (selected) colors.surfaceContainerHigh else Color.Transparent
    val face = opticalPressFill(enabled && pressed, idle, colors.surfaceContainerHighest)
    Row(
        Modifier.fillMaxWidth().heightIn(min = OpticalMetrics.touchTarget).clip(OpticalControlShape)
            .background(if (enabled) face else idle)
            .then(if (enabled && focused) Modifier.border(OpticalMetrics.focusStroke, colors.primary, OpticalControlShape) else Modifier)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton,
                interactionSource = interaction, indication = LocalIndication.current, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(label, modifier = Modifier.weight(1f), style = labelStyle)
    }
}

/** Static original brand artwork, not an indication of AI inference or device readiness. */
@Composable
internal fun OpticalSignature(modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.primary
    val highlight = MaterialTheme.colorScheme.onSurface
    Canvas(modifier) {
        drawEdithPrism(ink, highlight = highlight)
    }
}

/** Original EDITH prism: three separated, solid optical blades around a
 * negative-space core. Same geometry at every size; the expressive variant
 * has a stationary material gradient, not a sensor or activity indicator.
 */
internal fun DrawScope.drawEdithPrism(ink: Color, fraction: Float = 1f, highlight: Color? = null) {
    val u = size.minDimension * fraction / 100f
    if (u <= 0f) return
    val c = center
    fun p(x: Float, y: Float) = Offset(c.x + (x-50f)*u, c.y + (y-50f)*u)
    val blade = Path().apply {
        val a = p(50f,8f); moveTo(a.x,a.y)
        val b = p(83f,27f); lineTo(b.x,b.y)
        val d = p(83f,42f); lineTo(d.x,d.y)
        val e = p(70f,34f); lineTo(e.x,e.y)
        val f = p(50f,22f); lineTo(f.x,f.y)
        val g = p(36f,30f); lineTo(g.x,g.y)
        val h = p(23f,23f); lineTo(h.x,h.y)
        close()
    }
    val material = highlight?.let {
        Brush.linearGradient(listOf(it, ink, ink.copy(alpha = .82f)), start = p(36f,9f), end = p(83f,42f))
    }
    for (angle in listOf(0f, 120f, 240f)) {
        rotate(angle, pivot = c) {
            if (material == null) drawPath(blade, ink) else drawPath(blade, brush = material)
        }
    }
}

/** Photonic field sculpture. Coordinates are a fixed authored 3D surface,
 * not model internals, biometric telemetry, progress, or a targeting reticle.
 * Perspective and depth separate rear light paths, the suspended kernel and
 * front paths. A low-detail projection uses the same topology at icon size.
 */
internal fun DrawScope.drawEdithCore(
    ink: Color,
    fraction: Float = 1f,
    shade: Color? = null,
    highlight: Color? = null,
) {
    val u = size.minDimension * fraction * .42f
    if (u <= 0f) return
    val detailed = shade != null && highlight != null
    val light = highlight ?: ink
    val c = center
    val pi = kotlin.math.PI
    val tau = 2.0 * pi
    // Perspective projection of an optical volume, not a flat set of rings.
    data class Sample(val p: Offset, val depth: Double)
    fun project(x: Double, y: Double, z: Double): Sample {
        val a = x * kotlin.math.cos(.52) + z * kotlin.math.sin(.52)
        val b = -x * kotlin.math.sin(.52) + z * kotlin.math.cos(.52)
        val q = y * kotlin.math.cos(.31) - b * kotlin.math.sin(.31)
        val depth = y * kotlin.math.sin(.31) + b * kotlin.math.cos(.31)
        val f = 3.9 / (3.9 - depth)
        return Sample(Offset(c.x + (a * u * f).toFloat(), c.y - (q * u * f).toFloat()), depth)
    }
    fun surface(t: Double, v: Double): Sample {
        val r = .70 + .31 * kotlin.math.cos(v)
        return project(r * kotlin.math.cos(t), r * kotlin.math.sin(t), .38 * kotlin.math.sin(v))
    }
    fun segment(path: Path, a: Sample, b: Sample) {
        path.moveTo(a.p.x, a.p.y)
        path.lineTo(b.p.x, b.p.y)
    }
    val steps = if (detailed) 84 else 14
    val meridians = if (detailed) 20 else 12
    val contourSteps = if (detailed) 80 else 24
    val contours = if (detailed) listOf(-2.55, -1.72, -.80, .18, .95, 1.85, 2.65)
        else listOf(-2.55, .95)
    // Bucket line segments by projected depth and intensity to avoid a draw
    // call for every strand. The finite artwork has no frame-by-frame loop.
    val back = List(4) { Path() }
    val front = List(4) { Path() }
    fun trace(a: Sample, b: Sample, band: Int) {
        val paths = if (a.depth + b.depth >= 0.0) front else back
        segment(paths[band.coerceIn(0, 3)], a, b)
    }
    for (j in 0 until steps) {
        val phase = j.toDouble() / steps
        // Two opposed openings expose the interior optical field.
        if (phase in 0.107..0.155 || phase in 0.607..0.655) continue
        val t = phase * tau
        for (k in 0 until meridians) {
            val v = -pi + k * tau / meridians
            val next = -pi + (k + 1) * tau / meridians
            val a = surface(t + .24 * kotlin.math.sin(v), v)
            val b = surface(t + .24 * kotlin.math.sin(next), next)
            val specular = kotlin.math.max(0.0, kotlin.math.sin(v))
            val band = if (!detailed) 2 else (specular * 2.8).toInt() + if (j % 7 == 0) 1 else 0
            trace(a, b, band)
        }
    }
    for (v in contours) {
        for (j in 0 until contourSteps) {
            val phase = j.toDouble() / contourSteps
            if (phase in 0.112..0.162 || phase in 0.612..0.662) continue
            trace(surface(phase * tau, v), surface((j + 1) * tau / contourSteps, v), 1)
        }
    }
    if (detailed) {
        drawCircle(brush = Brush.radialGradient(
            listOf(ink.copy(alpha = .13f), ink.copy(alpha = .04f), Color.Transparent),
            center = c, radius = u * 1.12f), radius = u * 1.12f, center = c)
        // A translucent optical lamina gives the front filaments a physical
        // depth cue without introducing a generic bounding frame.
        for (sector in listOf(.15 to .30, .65 to .80)) {
            for (j in 0 until 12) {
                val t0 = (sector.first + (sector.second - sector.first) * j / 12.0) * tau
                val t1 = (sector.first + (sector.second - sector.first) * (j + 1) / 12.0) * tau
                val a = surface(t0, -.25); val b = surface(t1, -.25)
                val d = surface(t1, 1.25); val e = surface(t0, 1.25)
                val plane = Path().apply {
                    moveTo(a.p.x, a.p.y); lineTo(b.p.x, b.p.y)
                    lineTo(d.p.x, d.p.y); lineTo(e.p.x, e.p.y); close()
                }
                drawPath(plane, ink.copy(alpha = if (a.depth + b.depth + d.depth + e.depth > 0.0) .12f else .035f))
            }
        }
    }
    val rearAlpha = if (detailed) listOf(.16f, .24f, .34f, .46f) else listOf(.20f, .30f, .40f, .52f)
    val nearAlpha = if (detailed) listOf(.36f, .52f, .72f, .92f) else listOf(.48f, .65f, .88f, 1f)
    for (i in 0..3) drawPath(back[i], ink.copy(alpha = rearAlpha[i]),
        style = Stroke(width = (if (detailed) .52.dp else .66.dp).toPx()))
    // Suspended focus, independent of the surrounding surface. The same
    // center is retained when the low-detail state mark is drawn.
    if (detailed) {
        drawCircle(brush = Brush.radialGradient(
            listOf(light.copy(alpha = .88f), ink.copy(alpha = .26f), Color.Transparent),
            center = c, radius = u * .31f), radius = u * .31f, center = c)
        for (plane in 0..2) {
            val path = Path()
            for (i in 0..40) {
                val t = i * tau / 40.0
                val a = .24 * kotlin.math.cos(t); val b = .105 * kotlin.math.sin(t)
                val point = when (plane) {
                    0 -> project(a, b, 0.0)
                    1 -> project(a, 0.0, b)
                    else -> project(0.0, a, b)
                }.p
                if (i == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
            }
            drawPath(path, light.copy(alpha = .88f), style = Stroke(.72.dp.toPx()))
        }
    }
    drawCircle(light, radius = u * .043f, center = c)
    for (i in 0..3) {
        val color = if (detailed && i == 3) androidx.compose.ui.graphics.lerp(ink, light, .36f) else ink
        drawPath(front[i], color.copy(alpha = nearAlpha[i]),
            style = Stroke(width = (if (detailed && i == 3) .84.dp else if (detailed) .56.dp else .72.dp).toPx()))
    }
    if (detailed) {
        // Two isolated coupling paths establish the scale of the volume;
        // no graduations or invented readout.
        for ((a, b) in listOf(.25 to 1.75, 3.40 to 4.90)) {
            val path = Path()
            for (i in 0..36) {
                val t = a + (b - a) * i / 36.0
                val p = project(1.10 * kotlin.math.cos(t), 1.10 * kotlin.math.sin(t),
                    -.16 + .25 * kotlin.math.cos(t)).p
                if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            drawPath(path, ink.copy(alpha = .68f), style = Stroke(.8.dp.toPx(), cap = StrokeCap.Round))
        }
    }
}

@Composable
internal fun OpticalActivityHeader(activity: String) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 260.dp && LocalDensity.current.fontScale <= OpticalMetrics.expandedFontScale
        val artSize = if (maxWidth >= 288.dp) 68.dp else 56.dp
        if (wide) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("현재 활동", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(activity, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            }
            OpticalSignature(Modifier.size(artSize))
        } else Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("현재 활동", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(activity, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
        }
    }
}

/** Reflow instead of shrinking labels or hit areas when space is constrained. */
@Composable
internal fun OpticalQuickPair(first: @Composable (Modifier) -> Unit, second: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < OpticalMetrics.pairedLayoutWidth || LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                first(Modifier.fillMaxWidth())
                second(Modifier.fillMaxWidth())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                first(Modifier.weight(1f))
                second(Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun OpticalQuickTile(title: String, subtitle: String, icon: ImageVector, modifier: Modifier, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    Surface(onClick = click, modifier = modifier.heightIn(min = OpticalMetrics.commandHeight),
        shape = OpticalControlShape,
        color = opticalPressFill(pressed, colors.surfaceContainerLow, colors.surfaceContainerHigh),
        border = BorderStroke(if (focused) OpticalMetrics.focusStroke else OpticalMetrics.idleStroke, if (focused) colors.primary else colors.outline),
        interactionSource = interaction) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Action surfaces have a stronger, identifiable boundary; the
            // symbol itself stays quiet and does not pretend to be a live status.
            Box(Modifier.size(28.dp).background(MaterialTheme.colorScheme.primaryContainer,
                MaterialTheme.shapes.extraSmall), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** A unified command surface: one enclosure per task group, with clear
 * physical separators and independently focusable commands. At large text
 * sizes the same reading order becomes a single column.
 */
@Composable
internal fun OpticalCommandBank(
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
    third: @Composable (Modifier) -> Unit,
    fourth: @Composable (Modifier) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val slots = listOf(first, second, third, fourth)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        // A machined instrument plane, not another rounded floating card.
        // Keep distinct visible cell separators and the full focus/press edges.
        shape = OpticalFrameShape,
        color = colors.surfaceContainerLow,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outline),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < OpticalMetrics.pairedLayoutWidth || LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale
            Column(Modifier.padding(vertical = 3.dp)) {
                if (stacked) {
                    slots.forEachIndexed { index, slot ->
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = colors.outline)
                        slot(Modifier.fillMaxWidth())
                    }
                } else {
                    for (index in listOf(0, 2)) {
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = colors.outline)
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                            slots[index](Modifier.weight(1f).fillMaxHeight())
                            Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical = 8.dp).background(colors.outline))
                            slots[index + 1](Modifier.weight(1f).fillMaxHeight())
                        }
                    }
                }
            }
        }
    }
}

/** Home command matrix: a single reading plane rather than nine unrelated
 * cards. Individual controls remain explicit, with no clipped text or hidden
 * status. Narrow/large-font layout is handled by OpticalQuickPair.
 */
@Composable
internal fun OpticalLaunchTile(title: String, subtitle: String, symbol: OpticalCommand,
    modifier: Modifier, banked: Boolean = false, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val shape = if (banked) androidx.compose.ui.graphics.RectangleShape else OpticalControlShape
    val face = opticalPressFill(pressed, colors.surfaceContainerLow, colors.surfaceContainerHigh)
    // The bank supplies the idle boundary; each command retains its own press and focus edge. A press/focus is a local interaction,
    // never a claim that a glass/remote service has completed the action.
    Surface(modifier = modifier.heightIn(min = OpticalMetrics.commandHeight).clip(shape)
        .clickable(interactionSource = interaction, indication = LocalIndication.current,
            role = Role.Button, onClick = click),
        shape = shape, color = face,
        contentColor = colors.onSurface,
        border = if (focused || pressed || !banked)
            BorderStroke(if (focused) OpticalMetrics.focusStroke else OpticalMetrics.idleStroke, if (focused || pressed) colors.primary else colors.outline)
        else null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = if (banked) Alignment.Top else Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            // The optical symbol shares a precision datum with the first title
            // line. The two small corner marks appear only on real input focus
            // or press, never as idle progress/telemetry.
            val glyphInk = colors.primary
            Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                if (focused || pressed) Canvas(Modifier.matchParentSize()) {
                    val inset = 1.dp.toPx()
                    val rail = 5.dp.toPx()
                    val stroke = 1.dp.toPx()
                    drawLine(glyphInk, Offset(inset, inset + rail), Offset(inset, inset), stroke)
                    drawLine(glyphInk, Offset(inset, inset), Offset(inset + rail, inset), stroke)
                    drawLine(glyphInk, Offset(size.width - inset - rail, size.height - inset),
                        Offset(size.width - inset, size.height - inset), stroke)
                    drawLine(glyphInk, Offset(size.width - inset, size.height - inset),
                        Offset(size.width - inset, size.height - inset - rail), stroke)
                }
                OpticalCommandGlyph(symbol, glyphInk, Modifier.size(24.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

/** Compact error/recovery surface. Full real reason is retained; no fake status. */
@Composable
internal fun OpticalRecoveryLink(title: String, detail: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val shape = OpticalControlShape
    Surface(modifier = Modifier.fillMaxWidth().heightIn(min = OpticalMetrics.touchTarget).clip(shape)
        .clickable(interactionSource = interaction, indication = LocalIndication.current,
            role = Role.Button, onClick = onClick),
        shape = shape, color = opticalPressFill(pressed, colors.background, colors.surfaceContainerHigh),
        contentColor = colors.onSurface,
        border = if (focused) BorderStroke(OpticalMetrics.focusStroke, colors.primary) else null) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < OpticalMetrics.pairedLayoutWidth ||
                LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                // Retain the error rail and the entire reason; the chevron
                // is redundant with the semantic button on constrained widths.
                Box(Modifier.width(OpticalMetrics.focusStroke).fillMaxHeight().background(colors.error))
                Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, color = colors.error)
                    if (detail.isNotBlank() && detail != title)
                        Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (!compact)
                    Icon(Icons.Outlined.ChevronRight, null, tint = colors.onSurfaceVariant,
                        modifier = Modifier.padding(end = 4.dp).size(20.dp))
            }
        }
    }
}

/** Original optical symbols for distinct commands; decorative, never telemetry. */
internal enum class OpticalCommand { QUESTION, RECORD, HINT, WAKE, VIDEO, INTERPRET, AMBIENT, TUNE, ROUTE, CAPTION, PROMPTER, TASKS, CLOCK, DISPLAY }

@Composable
internal fun OpticalCommandGlyph(command: OpticalCommand, ink: Color, modifier: Modifier) {
    Canvas(modifier) {
        val u = size.minDimension
        if (u <= 0f) return@Canvas
        val stroke = opticalGlyphStroke(u)
        translate((size.width-u)/2f, (size.height-u)/2f) {
        fun p(x: Float, y: Float) = Offset(x*u, y*u)
        fun line(x: Float, y: Float, xx: Float, yy: Float) =
            drawLine(ink, p(x,y), p(xx,yy), stroke, StrokeCap.Round)
        fun circle(x: Float, y: Float, r: Float) =
            drawCircle(ink, u*r, p(x,y), style = Stroke(stroke))
        fun box(x: Float, y: Float, w: Float, h: Float) =
            drawRoundRect(ink, p(x,y), Size(u*w,u*h),
                androidx.compose.ui.geometry.CornerRadius(u*.07f), style = Stroke(stroke))
        when (command) {
            OpticalCommand.QUESTION -> {
                val bubble = Path().apply {
                    moveTo(u*.18f,u*.18f); lineTo(u*.82f,u*.18f)
                    quadraticTo(u*.88f,u*.18f,u*.88f,u*.24f)
                    lineTo(u*.88f,u*.68f); quadraticTo(u*.88f,u*.74f,u*.82f,u*.74f)
                    lineTo(u*.41f,u*.74f); lineTo(u*.22f,u*.88f); lineTo(u*.22f,u*.74f)
                    lineTo(u*.18f,u*.74f); quadraticTo(u*.12f,u*.74f,u*.12f,u*.68f)
                    lineTo(u*.12f,u*.24f); quadraticTo(u*.12f,u*.18f,u*.18f,u*.18f); close()
                }
                drawPath(bubble,ink,style=Stroke(stroke,cap=StrokeCap.Round,join=androidx.compose.ui.graphics.StrokeJoin.Round))
                line(.28f,.38f,.72f,.38f); line(.28f,.55f,.58f,.55f)
            }
            OpticalCommand.RECORD -> {
                circle(.5f,.5f,.38f)
                drawCircle(ink, u*.13f, p(.5f,.5f))
            }
            OpticalCommand.HINT -> {
                // A single closed outline avoids eight overlapping end caps.
                val aperture = Path().apply {
                    moveTo(u*.5f,u*.08f); lineTo(u*.63f,u*.37f)
                    lineTo(u*.92f,u*.5f); lineTo(u*.63f,u*.63f)
                    lineTo(u*.5f,u*.92f); lineTo(u*.37f,u*.63f)
                    lineTo(u*.08f,u*.5f); lineTo(u*.37f,u*.37f); close()
                }
                drawPath(aperture, ink, style = Stroke(stroke, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                circle(.5f,.5f,.085f)
            }
            OpticalCommand.WAKE -> {
                drawRoundRect(ink,p(.36f,.08f),Size(u*.28f,u*.53f),
                    androidx.compose.ui.geometry.CornerRadius(u*.14f),style=Stroke(stroke))
                drawArc(ink, 0f, 180f, false, p(.23f,.26f), Size(u*.54f,u*.52f), style=Stroke(stroke,cap=StrokeCap.Round))
                line(.5f,.78f,.5f,.92f); line(.35f,.92f,.65f,.92f)
            }
            OpticalCommand.VIDEO -> {
                box(.09f,.17f,.82f,.66f)
                val play = Path().apply {
                    moveTo(u*.38f,u*.32f); lineTo(u*.38f,u*.55f)
                    lineTo(u*.60f,u*.435f); close()
                }
                drawPath(play, ink, style = Stroke(stroke, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                line(.23f,.68f,.43f,.68f); line(.52f,.68f,.77f,.68f)
            }
            OpticalCommand.INTERPRET -> {
                line(.1f,.3f,.88f,.3f); line(.88f,.3f,.7f,.12f); line(.88f,.3f,.7f,.48f)
                line(.9f,.7f,.12f,.7f); line(.12f,.7f,.3f,.52f); line(.12f,.7f,.3f,.88f)
            }
            OpticalCommand.AMBIENT -> {
                for ((i,height) in listOf(.22f,.46f,.78f,.46f,.22f).withIndex()) {
                    val x=.12f+i*.19f
                    line(x,.5f-height/2,x,.5f+height/2)
                }
            }
            OpticalCommand.TUNE -> {
                // Interrupted rails and hollow knobs keep the three controls
                // distinct even on the smallest icon canvas.
                for ((x,y) in listOf(.35f to .26f, .67f to .5f, .43f to .74f)) {
                    line(.10f,y,x-.18f,y); line(x+.18f,y,.90f,y)
                    circle(x,y,.085f)
                }
            }
            OpticalCommand.CAPTION -> {
                box(.09f,.18f,.82f,.64f)
                line(.22f,.43f,.78f,.43f)
                line(.22f,.62f,.47f,.62f); line(.58f,.62f,.78f,.62f)
            }
            OpticalCommand.PROMPTER -> {
                box(.16f,.09f,.68f,.82f)
                line(.30f,.29f,.70f,.29f)
                line(.30f,.46f,.70f,.46f)
                line(.30f,.63f,.55f,.63f)
            }
            OpticalCommand.TASKS -> {
                box(.12f,.16f,.76f,.72f)
                line(.12f,.35f,.88f,.35f)
                line(.32f,.08f,.32f,.25f); line(.68f,.08f,.68f,.25f)
                line(.29f,.57f,.43f,.70f); line(.43f,.70f,.70f,.48f)
            }
            OpticalCommand.CLOCK -> {
                circle(.5f,.55f,.35f)
                line(.5f,.20f,.5f,.08f); line(.38f,.08f,.62f,.08f)
                line(.5f,.55f,.5f,.32f); line(.5f,.55f,.66f,.64f)
            }
            OpticalCommand.DISPLAY -> {
                box(.08f,.18f,.84f,.62f)
                line(.20f,.50f,.31f,.50f); line(.31f,.50f,.39f,.35f)
                line(.39f,.35f,.50f,.65f); line(.50f,.65f,.61f,.42f)
                line(.61f,.42f,.69f,.50f); line(.69f,.50f,.80f,.50f)
            }
            OpticalCommand.ROUTE -> {
                val route = Path().apply {
                    moveTo(u*.12f,u*.43f); lineTo(u*.89f,u*.1f)
                    lineTo(u*.57f,u*.89f); lineTo(u*.43f,u*.57f); close()
                }
                drawPath(route,ink,style=Stroke(stroke,cap=StrokeCap.Round,join=androidx.compose.ui.graphics.StrokeJoin.Round))
                line(.43f,.57f,.89f,.1f)
            }
        }
        }
    }
}

/** An idle workspace uses the existing artwork but puts the actual task first.
 * The artwork never reports microphone, AI or hardware readiness.
 */
@Composable
internal fun OpticalIdleWorkspace(title: String, detail: String, artwork: @Composable (Modifier) -> Unit) {
    OpticalHeroPanel {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth >= 260.dp && LocalDensity.current.fontScale <= OpticalMetrics.expandedFontScale
            if (wide) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                        if (detail.isNotBlank()) Note(detail)
                    }
                    artwork(Modifier.size(80.dp))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                    if (detail.isNotBlank()) Note(detail)
                }
            }
        }
    }
}

/** The archive is a continuous reading surface, not a grid of floating cards.
 * Existing entries remain one explicit navigation target each.
 */
@Composable
internal fun OpticalArchiveEntry(onClick: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val compact = LocalConfiguration.current.screenWidthDp <= OpticalMetrics.compactScreenWidthDp || LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = OpticalMetrics.touchTarget),
        shape = OpticalControlShape,
        color = opticalPressFill(pressed, colors.surfaceContainerLowest, colors.surfaceContainerHigh),
        contentColor = colors.onSurface,
        border = if (focused) BorderStroke(OpticalMetrics.focusStroke, colors.primary) else null,
        interactionSource = interaction) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val showChevron = !compact && maxWidth >= OpticalMetrics.pairedLayoutWidth
            Column {
                Row(Modifier.fillMaxWidth().padding(end = if (showChevron) 8.dp else 0.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), content = content)
                    if (showChevron)
                        Icon(Icons.Outlined.ChevronRight, null, tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(20.dp))
                }
                HorizontalDivider(color = colors.outlineVariant)
            }
        }
    }
}

/** Semantic inks are shared by the existing state policies, without changing their logic. */
internal enum class OpticalStatusTone { NEUTRAL, READY, ACTIVE, WAITING, ACTION, ERROR }

@Composable
internal fun opticalStatusInk(tone: OpticalStatusTone): Color = when (tone) {
    OpticalStatusTone.ACTIVE -> OpticalActiveInk()
    OpticalStatusTone.READY -> MaterialTheme.colorScheme.primary
    OpticalStatusTone.WAITING -> MaterialTheme.colorScheme.secondary
    OpticalStatusTone.ACTION -> MaterialTheme.colorScheme.tertiary
    OpticalStatusTone.ERROR -> MaterialTheme.colorScheme.error
    OpticalStatusTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** Text remains authoritative; the dot is decorative, not a separate accessibility node. */
@Composable
internal fun OpticalStateLine(label: String, tone: OpticalStatusTone, modifier: Modifier = Modifier) {
    val ink = opticalStatusInk(tone)
    val labelStyle = MaterialTheme.typography.labelLarge
    val markerTop = ((with(LocalDensity.current) { labelStyle.lineHeight.toDp() } - 10.dp) / 2).coerceAtLeast(0.dp)
    Row(modifier, verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // Anchor the fixed-size marker to the first line, not the middle of wrapped text.
        // Distinguish status by silhouette as well as color and the actual label.
        OpticalStatusMarker(tone, ink, Modifier.padding(top = markerTop))
        Text(label, color = ink, style = labelStyle, modifier = Modifier.weight(1f))
    }
}

/** Shared decorative silhouette for labeled status rows and the global frame. */
@Composable
internal fun OpticalStatusMarker(tone: OpticalStatusTone, ink: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(10.dp)) {
        val stroke = 1.4.dp.toPx()
        val r = size.minDimension * .36f
        when (tone) {
            OpticalStatusTone.ACTIVE -> drawCircle(ink, r)
            OpticalStatusTone.READY -> {
                drawCircle(ink, r, style = Stroke(stroke))
                drawCircle(ink, r*.35f)
            }
            OpticalStatusTone.WAITING -> drawArc(ink, -90f, 250f, false,
                Offset(center.x-r,center.y-r), Size(r*2,r*2), style = Stroke(stroke, cap = StrokeCap.Round))
            OpticalStatusTone.ACTION -> {
                val p = listOf(Offset(center.x,center.y-r), Offset(center.x+r,center.y),
                    Offset(center.x,center.y+r), Offset(center.x-r,center.y))
                p.indices.forEach { i -> drawLine(ink,p[i],p[(i+1)%4],stroke,StrokeCap.Round) }
            }
            OpticalStatusTone.ERROR -> {
                drawLine(ink,Offset(center.x-r,center.y-r),Offset(center.x+r,center.y+r),stroke,StrokeCap.Round)
                drawLine(ink,Offset(center.x+r,center.y-r),Offset(center.x-r,center.y+r),stroke,StrokeCap.Round)
            }
            OpticalStatusTone.NEUTRAL -> drawLine(ink,Offset(center.x-r,center.y),Offset(center.x+r,center.y),stroke,StrokeCap.Round)
        }
    }
}

/** Additional activities use a restrained row, not another large hero card. */
@Composable
internal fun OpticalActivityActionRow(title: String, action: String, enabled: Boolean, onAction: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 260.dp || LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                ToolOutlinedButton(onClick = onAction, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(action) }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                ToolOutlinedButton(onClick = onAction, enabled = enabled, modifier = Modifier.weight(1f)) { Text(action) }
            }
        }
    }
}

// Active means observed runtime, not merely configuration or readiness.
@Composable
internal fun OpticalActiveInk(): Color =
    if (MaterialTheme.colorScheme.background.luminance() < .5f) Color(0xFFA5E7B6) else Color(0xFF21663C)

/** Presentation only: no inference about streaming, actual execution success or microphone capture. */
internal enum class OpticalAiPhase { UNAVAILABLE, APPROVAL, REQUEST, SETUP, RESPONSE, READY }

// Match the shared status vocabulary; an answer is available, not proof
// that an external operation succeeded. No phase or backend policy changes.
private fun opticalAiTone(phase: OpticalAiPhase): OpticalStatusTone = when (phase) {
    OpticalAiPhase.UNAVAILABLE -> OpticalStatusTone.NEUTRAL
    OpticalAiPhase.APPROVAL, OpticalAiPhase.SETUP -> OpticalStatusTone.ACTION
    OpticalAiPhase.REQUEST -> OpticalStatusTone.WAITING
    OpticalAiPhase.RESPONSE, OpticalAiPhase.READY -> OpticalStatusTone.READY
}

internal fun opticalAiPhase(
    available: Boolean,
    pendingApproval: Boolean,
    running: Boolean,
    ready: Boolean,
    hasAnswer: Boolean,
): OpticalAiPhase = when {
    !available -> OpticalAiPhase.UNAVAILABLE
    pendingApproval -> OpticalAiPhase.APPROVAL
    running -> OpticalAiPhase.REQUEST
    !ready -> OpticalAiPhase.SETUP
    hasAnswer -> OpticalAiPhase.RESPONSE
    else -> OpticalAiPhase.READY
}

/**
 * A single optical instrument with six distinct interior states. The outline
 * is an identity anchor, not telemetry. Only a real request moves the facets
 * once; no rotating scanner, simulated thinking or inferred progress.
 */
@Composable
internal fun OpticalAiIndicator(phase: OpticalAiPhase, modifier: Modifier = Modifier) {
    val alignment by animateFloatAsState(
        targetValue = if (phase == OpticalAiPhase.REQUEST) 1f else 0f,
        animationSpec = tween(180),
        label = "optical-request-alignment",
    )
    val color = opticalStatusInk(opticalAiTone(phase))
    val edgeInk = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(modifier.size(32.dp)) {
        val u = size.minDimension / 100f
        val origin = Offset(center.x - 50*u, center.y - 50*u)
        val stroke = 1.5.dp.toPx()
        fun p(x: Float, y: Float) = Offset(origin.x + x*u, origin.y + y*u)
        fun rail(ink: Color, vararg points: Pair<Float, Float>) {
            val path = Path().apply {
                moveTo(p(points.first().first, points.first().second).x, p(points.first().first, points.first().second).y)
                points.drop(1).forEach { (x,y) -> lineTo(p(x,y).x,p(x,y).y) }
            }
            drawPath(path, ink, style = Stroke(stroke, cap = StrokeCap.Butt))
        }
        // The same split, cut-corner optical boundary in every phase.
        // Stronger rails on an observed request/approval are categorical only.
        val edge = when (phase) {
            OpticalAiPhase.REQUEST, OpticalAiPhase.APPROVAL -> color
            else -> edgeInk
        }
        rail(edge, 42f to 9f, 22f to 9f, 9f to 22f, 9f to 78f, 22f to 91f, 42f to 91f)
        rail(edge, 58f to 9f, 78f to 9f, 91f to 22f, 91f to 78f, 78f to 91f, 58f to 91f)
        when (phase) {
            OpticalAiPhase.APPROVAL -> {
                rail(color, 50f to 25f, 75f to 50f, 50f to 75f, 25f to 50f, 50f to 25f)
                drawLine(color, p(50f,39f), p(50f,50f), stroke, StrokeCap.Round)
                drawCircle(color, stroke*.65f, p(50f,60f))
            }
            OpticalAiPhase.RESPONSE -> {
                // Completed answer exists, not proof of external task success.
                rail(color, 27f to 35f, 73f to 35f)
                rail(color, 27f to 50f, 65f to 50f)
                rail(color, 27f to 65f, 53f to 65f)
            }
            OpticalAiPhase.UNAVAILABLE -> {
                rail(color, 29f to 50f, 71f to 50f)
                rail(color, 61f to 30f, 39f to 70f)
            }
            OpticalAiPhase.SETUP -> {
                // Two independent adjustment rails; distinct from approval.
                for ((y,x) in listOf(37f to 42f, 63f to 58f)) {
                    rail(color, 25f to y, (x-8f) to y)
                    rail(color, (x+8f) to y, 75f to y)
                    drawCircle(color, 4*u, p(x,y), style = Stroke(stroke))
                }
            }
            OpticalAiPhase.READY, OpticalAiPhase.REQUEST -> {
                // The compact core shares the home silhouette. Preserve the
                // existing finite scale change only for an observed request.
                drawEdithCore(color, fraction = .86f - .12f*alignment)
                if (phase == OpticalAiPhase.REQUEST) {
                    rail(color, 46f to 9f, 54f to 9f)
                    rail(color, 46f to 91f, 54f to 91f)
                }
            }
        }
    }
}

@Composable
internal fun OpticalAiStatus(phase: OpticalAiPhase, detail: String, modifier: Modifier = Modifier) {
    val label = when (phase) {
        OpticalAiPhase.UNAVAILABLE -> "서비스 상태 미확인"
        OpticalAiPhase.APPROVAL -> "사용자 확인 필요"
        OpticalAiPhase.REQUEST -> "AI 요청 처리 중"
        OpticalAiPhase.SETUP -> "연결·설정 확인"
        OpticalAiPhase.RESPONSE -> "답변 있음"
        OpticalAiPhase.READY -> "질문 입력 가능"
    }
    val titleStyle = MaterialTheme.typography.titleSmall
    val compact = LocalConfiguration.current.screenWidthDp <= OpticalMetrics.compactScreenWidthDp || LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale
    val statusText: @Composable ColumnScope.() -> Unit = {
        Text(label, style = titleStyle, color = opticalStatusInk(opticalAiTone(phase)))
        if (detail.isNotBlank() && detail != label) Note(detail)
    }
    // The status lives inside a weighted header beside real actions (new
    // conversation, cancel). Screen width alone cannot describe that slot:
    // even a wide phone can leave a narrow reading column while a request runs.
    BoxWithConstraints(modifier) {
        if (compact || maxWidth < OpticalMetrics.pairedLayoutWidth) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp), content = statusText)
        } else {
            val markerTop = ((with(LocalDensity.current) { titleStyle.lineHeight.toDp() } - 32.dp) / 2).coerceAtLeast(0.dp)
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OpticalAiIndicator(phase, Modifier.padding(top = markerTop))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp), content = statusText)
            }
        }
    }
}
