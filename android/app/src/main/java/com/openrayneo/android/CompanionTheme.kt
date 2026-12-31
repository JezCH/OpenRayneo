// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Pine = Color(0xFF256B52)
internal val SignalGreen = Color(0xFFB8EFCD)
internal val LensBlack = Color(0xFF13251D)
/** Shared optical interaction metrics. Preserve existing geometry across controls;
 * artwork and route-specific layouts may have their own measured dimensions.
 */
internal object OpticalMetrics {
    val touchTarget = 48.dp
    val primaryButtonHeight = 50.dp
    val commandHeight = 64.dp
    val idleStroke = 1.dp
    val focusStroke = 2.dp
    val pairedLayoutWidth = 300.dp
    const val compactScreenWidthDp = 360
    const val expandedFontScale = 1.3f
    const val pressReleaseMillis = 120
}

// Optical/POLAR system: EDITH's own Korean terminal palette; opaque semantic roles.
// Reference: SANABI UI study, 2026-12-27 (proposed product tokens, not game assets).
private val Day =
    lightColorScheme(
        primary = Color(0xFF005B62),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFD5F0ED),
        onPrimaryContainer = Color(0xFF103B3D),
        secondary = Color(0xFF3D6266),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFE2EEEE),
        onSecondaryContainer = Color(0xFF142D31),
        tertiary = Color(0xFF805000),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFFEAC8),
        onTertiaryContainer = Color(0xFF4B2E00),
        error = Color(0xFFA3293D),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFCE0E4),
        onErrorContainer = Color(0xFF731A2A),
        background = Color(0xFFF0F7F7),
        onBackground = Color(0xFF142D31),
        surface = Color(0xFFF0F7F7),
        onSurface = Color(0xFF142D31),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFFFFFFF),
        surfaceContainer = Color(0xFFEAF3F3),
        surfaceContainerHigh = Color(0xFFE2EEEE),
        surfaceContainerHighest = Color(0xFFD8E8E8),
        surfaceVariant = Color(0xFFE2EEEE),
        onSurfaceVariant = Color(0xFF3D6266),
        outline = Color(0xFF597E81),
        outlineVariant = Color(0xFFD6E7E7),
        inverseSurface = Color(0xFF18383C),
        inverseOnSurface = Color(0xFFE7F6F4),
        inversePrimary = Color(0xFF72E5DD),
        surfaceTint = Color(0xFF005B62),
        scrim = Color(0xFF000000),
    )
private val Night =
    darkColorScheme(
        primary = Color(0xFF72E5DD),
        onPrimary = Color(0xFF081416),
        primaryContainer = Color(0xFF183F43),
        onPrimaryContainer = Color(0xFFC1FFF7),
        secondary = Color(0xFF9CC1C0),
        onSecondary = Color(0xFF10282C),
        secondaryContainer = Color(0xFF244347),
        onSecondaryContainer = Color(0xFFE7F6F4),
        tertiary = Color(0xFFFFD28B),
        onTertiary = Color(0xFF402900),
        tertiaryContainer = Color(0xFF4D3518),
        onTertiaryContainer = Color(0xFFFFE5BA),
        error = Color(0xFFFFA7AD),
        onError = Color(0xFF561923),
        errorContainer = Color(0xFF53232D),
        onErrorContainer = Color(0xFFFFDADD),
        background = Color(0xFF081416),
        onBackground = Color(0xFFE7F6F4),
        surface = Color(0xFF081416),
        onSurface = Color(0xFFE7F6F4),
        surfaceContainerLowest = Color(0xFF081416),
        surfaceContainerLow = Color(0xFF10282C),
        surfaceContainer = Color(0xFF132F33),
        surfaceContainerHigh = Color(0xFF18383C),
        surfaceContainerHighest = Color(0xFF244347),
        surfaceVariant = Color(0xFF244347),
        onSurfaceVariant = Color(0xFF9CC1C0),
        outline = Color(0xFF6B9396),
        outlineVariant = Color(0xFF244347),
        inverseSurface = Color(0xFFE2EEEE),
        inverseOnSurface = Color(0xFF142D31),
        inversePrimary = Color(0xFF005B62),
        surfaceTint = Color(0xFF72E5DD),
        scrim = Color(0xFF000000),
    )

@Composable
internal fun CompanionTheme(appearance: String, content: @Composable () -> Unit) {
    val dark = appearance == "dark" || appearance == "system" && isSystemInDarkTheme()
    val view = LocalView.current
    if (!view.isInEditMode)
        SideEffect {
            (view.context as? ComponentActivity)?.enableEdgeToEdge(
                statusBarStyle =
                    if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    else
                        SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT,
                        ),
                navigationBarStyle =
                    if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    else
                        SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT,
                        ),
            )
        }
    MaterialTheme(
        colorScheme = if (dark) Night else Day,
        shapes =
            Shapes(
                extraSmall = RoundedCornerShape(6.dp),
                small = RoundedCornerShape(10.dp),
                medium = RoundedCornerShape(14.dp),
                large = RoundedCornerShape(16.dp),
                extraLarge = RoundedCornerShape(24.dp),
            ),
        typography =
            Typography().let {
                it.copy(
                    // Respect the platform/user font choice. Specify hierarchy and
                    // scalable spacing, not a replacement family.
                    labelSmall = it.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp),
                    headlineLarge = it.headlineLarge.copy(fontSize = 32.sp, lineHeight = 40.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
                    headlineMedium = it.headlineMedium.copy(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
                    headlineSmall = it.headlineSmall.copy(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
                    titleLarge = it.titleLarge.copy(fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
                    titleMedium = it.titleMedium.copy(fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
                    titleSmall = it.titleSmall.copy(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
                    bodyLarge = it.bodyLarge.copy(fontSize = 16.sp, lineHeight = 25.sp, letterSpacing = 0.1.sp),
                    bodyMedium = it.bodyMedium.copy(fontSize = 14.sp, lineHeight = 22.sp, letterSpacing = 0.1.sp),
                    bodySmall = it.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.1.sp),
                    labelLarge = it.labelLarge.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
                    labelMedium = it.labelMedium.copy(fontSize = 12.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
                )
            },
        content = content,
    )
}

@Composable
internal fun GlassesArtwork(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .5f
    // Stylized frontal optical assembly, not a product photograph or CAD.
    // Left/right geometry shares one mirrored master, under one light direction.
    Box(modifier.semantics { contentDescription = "RayNeo 스마트 안경 윤곽" }.drawWithCache {
        val w = size.width
        val h = size.height
        fun x(v: Float, right: Boolean) = w * (if (right) 1f-v else v)
        fun y(v: Float) = h*v
        fun lens(right: Boolean, inner: Boolean): Path = Path().apply {
            if (inner) {
                moveTo(x(.105f,right),y(.365f))
                cubicTo(x(.16f,right),y(.34f),x(.32f,right),y(.34f),x(.421f,right),y(.385f))
                cubicTo(x(.434f,right),y(.405f),x(.427f,right),y(.61f),x(.389f,right),y(.667f))
                cubicTo(x(.335f,right),y(.735f),x(.203f,right),y(.735f),x(.156f,right),y(.666f))
                cubicTo(x(.118f,right),y(.61f),x(.106f,right),y(.48f),x(.105f,right),y(.365f))
            } else {
                moveTo(x(.076f,right),y(.32f))
                cubicTo(x(.16f,right),y(.282f),x(.34f,right),y(.29f),x(.455f,right),y(.348f))
                cubicTo(x(.47f,right),y(.37f),x(.458f,right),y(.63f),x(.414f,right),y(.703f))
                cubicTo(x(.345f,right),y(.80f),x(.19f,right),y(.797f),x(.131f,right),y(.704f))
                cubicTo(x(.082f,right),y(.63f),x(.077f,right),y(.48f),x(.076f,right),y(.32f))
            }
            close()
        }
        val frames = listOf(lens(false,false),lens(true,false))
        val lenses = listOf(lens(false,true),lens(true,true))
        val temples = listOf(false,true).map { right -> Path().apply {
            moveTo(x(.093f,right),y(.35f))
            lineTo(x(.031f,right),y(.20f))
            quadraticTo(x(.024f,right),y(.177f),x(.045f,right),y(.18f))
            lineTo(x(.208f,right),y(.26f))
        } }
        val bridge = Path().apply {
            moveTo(w*.452f,h*.397f)
            cubicTo(w*.474f,h*.342f,w*.526f,h*.342f,w*.548f,h*.397f)
        }
        // One studio light across both lenses, rather than two mirrored
        // highlights that make the assembly look like two unrelated icons.
        val frameMaterial = Brush.linearGradient(
            0f to (if (dark) Color(0xFF647783) else Color(0xFFB1BFC8)),
            .23f to (if (dark) Color(0xFF354651) else Color(0xFF778C99)),
            .62f to (if (dark) Color(0xFF1B2B38) else Color(0xFF435967)),
            1f to (if (dark) Color(0xFF101B24) else Color(0xFF293D4A)),
            start = Offset(w*.15f,h*.20f), end = Offset(w*.72f,h*.81f),
        )
        val glass = Brush.linearGradient(
            0f to color.copy(alpha = if(dark) .26f else .15f),
            .42f to colors.surfaceContainerHigh.copy(alpha = .16f),
            .7f to colors.surfaceContainerLowest.copy(alpha = .78f),
            1f to color.copy(alpha = .10f),
            start = Offset(w*.11f,h*.20f), end = Offset(w*.84f,h*.84f),
        )
        // A narrow reflected softbox, not a glowing outline or a fake HUD.
        val softbox = Brush.linearGradient(
            0f to Color.Transparent,
            .35f to Color.Transparent,
            .49f to Color(0xFFF0F8FF).copy(alpha = if (dark) .30f else .55f),
            .59f to Color.Transparent,
            1f to Color.Transparent,
            start = Offset(w*.19f,h*.08f), end = Offset(w*.62f,h*.74f),
        )
        val rim = Brush.linearGradient(
            0f to (if(dark) Color(0xFFE0EDF5) else Color(0xFFEAF4F8)),
            .27f to (if(dark) Color(0xFF8299A9) else Color(0xFF8499A8)),
            .61f to (if(dark) Color(0xFF334A59) else Color(0xFF394F60)),
            1f to (if(dark) Color(0xFF526C7A) else Color(0xFF263D4B)),
            start=Offset(w*.15f,h*.19f),end=Offset(w*.78f,h*.82f),
        )
        val seal = Brush.linearGradient(
            listOf(Color(0xFF0C1821).copy(alpha = .82f),
                Color(0xFF7197AB).copy(alpha = .32f)),
            start=Offset(w*.16f,h*.26f),end=Offset(w*.74f,h*.77f),
        )
        val frameStroke=Stroke(1.05.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round)
        val innerStroke=Stroke(.8.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round)
        val templeStroke=Stroke(2.5.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round)
        val seamStroke=Stroke(1.35.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round)
        val bevels = listOf(false,true).map { right -> Path().apply {
            moveTo(x(.088f,right),y(.325f))
            cubicTo(x(.16f,right),y(.302f),x(.31f,right),y(.306f),x(.414f,right),y(.35f))
        } }
        onDrawBehind {
            temples.forEach {
                drawPath(it,frameMaterial,style=templeStroke)
                drawPath(it,rim,style=seamStroke)
            }
            // The bridge is drawn behind the rims, so its ends meet the frame.
            drawPath(bridge,frameMaterial,style=templeStroke)
            drawPath(bridge,rim,style=frameStroke)
            frames.forEach { drawPath(it,frameMaterial);drawPath(it,rim,style=frameStroke) }
            lenses.forEach { lens ->
                drawPath(lens,colors.surfaceContainerLowest)
                drawPath(lens,glass)
                clipPath(lens) { drawRect(softbox) }
                drawPath(lens,seal,style=innerStroke)
            }
            bevels.forEach { drawPath(it,rim,style=Stroke(.65.dp.toPx(),cap=StrokeCap.Round)) }
        }
    })
}

/** Stable, long-form phone reading surface; never use for streaming or edit controls.
 * The text and locale remain untouched; the platform handles paragraph breaks.
 */
@Composable
internal fun opticalReadingStyle() = MaterialTheme.typography.bodyLarge.copy(
    lineHeight = 26.sp, letterSpacing = 0.sp, lineBreak = LineBreak.Paragraph,
)

@Composable
internal fun SectionLabel(text: String) {
    // Typography and whitespace carry the hierarchy; no repeating decorative rail.
    Column(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(text, style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
    }
}

@Composable
internal fun Note(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun ContentCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Reading groups use a quiet information plane. The stronger frame is
    // reserved for the focal panel and identifiable controls.
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        contentColor = MaterialTheme.colorScheme.onSurface) {
        Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        }
    }
}

@Composable
internal fun StatusPill(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier,
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            text,
            Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

/** Keep label space before decorative insets on narrow and enlarged layouts. */
@Composable
private fun opticalButtonContentPadding(): PaddingValues =
    if (LocalConfiguration.current.screenWidthDp <= OpticalMetrics.compactScreenWidthDp || LocalDensity.current.fontScale > OpticalMetrics.expandedFontScale)
        PaddingValues(horizontal = 12.dp, vertical = 8.dp)
    else ButtonDefaults.ContentPadding

@Composable
internal fun ToolButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    // Titanium face, not a readiness signal. Keep the idle palette and all
    // Material button semantics; only actual input interactions affect the finish.
    val dark = MaterialTheme.colorScheme.background == Night.background
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val idleFace = if (dark) Color(0xFFE7F2FA) else Color(0xFF17384B)
    val pressedFace = if (dark) Color(0xFFC5DCEB) else Color(0xFF254F64)
    val face = opticalPressFill(enabled && pressed, idleFace, pressedFace)
    val ink = if (dark) Color(0xFF142333) else Color.White
    // A narrow directional bevel, confined to the perimeter. The opaque
    // reading face is never blurred or overlaid by a decorative highlight.
    val rim = remember(dark, pressed) {
        if (dark) {
            if (pressed) Brush.verticalGradient(listOf(Color(0xFF708A9B), Color(0xFFE3EFF7)))
            else Brush.verticalGradient(listOf(Color.White, Color(0xFF9BB1C0)))
        } else {
            if (pressed) Brush.verticalGradient(listOf(Color(0xFF132C3A), Color(0xFF638193)))
            else Brush.verticalGradient(listOf(Color(0xFF55778B), Color(0xFF0D2735)))
        }
    }
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = OpticalMetrics.primaryButtonHeight),
        enabled = enabled,
        shape = OpticalControlShape,
        colors = ButtonDefaults.buttonColors(containerColor = face, contentColor = ink),
        contentPadding = opticalButtonContentPadding(),
        border = when {
            !enabled -> null
            focused -> BorderStroke(OpticalMetrics.focusStroke, ink)
            else -> BorderStroke(OpticalMetrics.idleStroke, rim)
        },
        interactionSource = interaction,
        content = content,
    )
}

@Composable
internal fun ToolOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = OpticalMetrics.touchTarget),
        enabled = enabled,
        shape = OpticalControlShape,
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = opticalPressFill(enabled && pressed, Color.Transparent, colors.surfaceContainerHigh),
        ),
        contentPadding = opticalButtonContentPadding(),
        border = when {
            !enabled -> BorderStroke(OpticalMetrics.idleStroke, colors.onSurface.copy(alpha = .12f))
            focused -> BorderStroke(OpticalMetrics.focusStroke, colors.primary)
            pressed -> BorderStroke(OpticalMetrics.idleStroke, colors.primary)
            else -> BorderStroke(OpticalMetrics.idleStroke, colors.outline)
        },
        interactionSource = interaction,
        content = content,
    )
}
