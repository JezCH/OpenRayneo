// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val Pine = Color(0xFF256B52)
internal val SignalGreen = Color(0xFFB8EFCD)
internal val LensBlack = Color(0xFF13251D)
// Optical V3: opaque, independently checked foreground/background roles.
private val Day =
    lightColorScheme(
        primary = Color(0xFF005D80),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFD9EDF7),
        onPrimaryContainer = Color(0xFF12384C),
        secondary = Color(0xFF526275),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFE4EAF1),
        onSecondaryContainer = Color(0xFF26394D),
        tertiary = Color(0xFF805000),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFFEAC8),
        onTertiaryContainer = Color(0xFF4B2E00),
        error = Color(0xFFA3293D),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFCE0E4),
        onErrorContainer = Color(0xFF731A2A),
        background = Color(0xFFF2F6FA),
        onBackground = Color(0xFF152333),
        surface = Color(0xFFF2F6FA),
        onSurface = Color(0xFF152333),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFFFFFFF),
        surfaceContainer = Color(0xFFE9EFF5),
        surfaceContainerHigh = Color(0xFFE0E8F0),
        surfaceContainerHighest = Color(0xFFD7E1EB),
        surfaceVariant = Color(0xFFE0E8F0),
        onSurfaceVariant = Color(0xFF526275),
        outline = Color(0xFF6C7F92),
        outlineVariant = Color(0xFFC7D3DF),
        inverseSurface = Color(0xFF233347),
        inverseOnSurface = Color(0xFFF0F6FF),
        inversePrimary = Color(0xFF83DFFF),
        surfaceTint = Color(0xFF005D80),
        scrim = Color(0xFF000000),
    )
private val Night =
    darkColorScheme(
        primary = Color(0xFF83DFFF),
        onPrimary = Color(0xFF091923),
        primaryContainer = Color(0xFF173B4D),
        onPrimaryContainer = Color(0xFFC9F0FF),
        secondary = Color(0xFFA7B6CA),
        onSecondary = Color(0xFF182737),
        secondaryContainer = Color(0xFF253344),
        onSecondaryContainer = Color(0xFFE2EAF4),
        tertiary = Color(0xFFFFD28B),
        onTertiary = Color(0xFF402900),
        tertiaryContainer = Color(0xFF4D3518),
        onTertiaryContainer = Color(0xFFFFE5BA),
        error = Color(0xFFFFA7AD),
        onError = Color(0xFF561923),
        errorContainer = Color(0xFF53232D),
        onErrorContainer = Color(0xFFFFDADD),
        background = Color(0xFF090E17),
        onBackground = Color(0xFFF0F6FF),
        surface = Color(0xFF090E17),
        onSurface = Color(0xFFF0F6FF),
        surfaceContainerLowest = Color(0xFF090E17),
        surfaceContainerLow = Color(0xFF111923),
        surfaceContainer = Color(0xFF141E2C),
        surfaceContainerHigh = Color(0xFF1D2A3A),
        surfaceContainerHighest = Color(0xFF253344),
        surfaceVariant = Color(0xFF253344),
        onSurfaceVariant = Color(0xFFA7B6CA),
        outline = Color(0xFF657D94),
        outlineVariant = Color(0xFF344457),
        inverseSurface = Color(0xFFDFEAF4),
        inverseOnSurface = Color(0xFF152333),
        inversePrimary = Color(0xFF005D80),
        surfaceTint = Color(0xFF83DFFF),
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
                    // Explicit sans-serif role, retaining platform glyph fallback and fontScale.
                    // OEMs may still map this family to the user's system font.
                    // A bundled, licensed Korean family requires a verified binary first.
                    displayLarge = it.displayLarge.copy(fontFamily = FontFamily.SansSerif),
                    displayMedium = it.displayMedium.copy(fontFamily = FontFamily.SansSerif),
                    displaySmall = it.displaySmall.copy(fontFamily = FontFamily.SansSerif),
                    labelSmall = it.labelSmall.copy(fontFamily = FontFamily.SansSerif, fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = 0.sp),
                    headlineLarge = it.headlineLarge.copy(fontFamily = FontFamily.SansSerif, fontSize = 32.sp, lineHeight = 40.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
                    headlineMedium = it.headlineMedium.copy(fontFamily = FontFamily.SansSerif, fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
                    headlineSmall = it.headlineSmall.copy(fontFamily = FontFamily.SansSerif, fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
                    titleLarge = it.titleLarge.copy(fontFamily = FontFamily.SansSerif, fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
                    titleMedium = it.titleMedium.copy(fontFamily = FontFamily.SansSerif, fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
                    titleSmall = it.titleSmall.copy(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
                    bodyLarge = it.bodyLarge.copy(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 25.sp),
                    bodyMedium = it.bodyMedium.copy(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 22.sp),
                    bodySmall = it.bodySmall.copy(fontFamily = FontFamily.SansSerif, fontSize = 13.sp, lineHeight = 20.sp),
                    labelLarge = it.labelLarge.copy(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 20.sp),
                    labelMedium = it.labelMedium.copy(fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 18.sp),
                )
            },
        content = content,
    )
}

@Composable
internal fun GlassesArtwork(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    Canvas(modifier.semantics { contentDescription = "RayNeo 스마트 안경 윤곽" }) {
        val w = size.width
        val h = size.height
        // Original optical schematic, not a photograph or a measured CAD model.
        val stroke = 1.45.dp.toPx()
        val quiet = color.copy(alpha = .25f)
        fun p(x: Float, y: Float) = Offset(w*x,h*y)
        for (left in listOf(true, false)) {
            val x = if (left) .08f else .54f
            val lens = Path().apply {
                moveTo(w*x,h*.34f)
                quadraticTo(w*(x+.16f),h*.26f,w*(x+.36f),h*.35f)
                lineTo(w*(x+.39f),h*.43f)
                quadraticTo(w*(x+.37f),h*.69f,w*(x+.29f),h*.73f)
                quadraticTo(w*(x+.13f),h*.8f,w*(x+.045f),h*.68f)
                quadraticTo(w*x,h*.54f,w*x,h*.34f)
                close()
            }
            drawPath(lens, androidx.compose.ui.graphics.Brush.verticalGradient(
                listOf(color.copy(alpha=.19f), color.copy(alpha=.025f)), startY=h*.26f,endY=h*.8f))
            drawPath(lens, color, style=Stroke(stroke))
            val inner = Path().apply {
                moveTo(w*(x+.04f),h*.39f)
                quadraticTo(w*(x+.17f),h*.34f,w*(x+.32f),h*.39f)
                lineTo(w*(x+.34f),h*.45f)
            }
            drawPath(inner, quiet, style=Stroke(.8.dp.toPx()))
        }
        val bridge = Path().apply {
            moveTo(w*.44f,h*.4f); quadraticTo(w*.5f,h*.31f,w*.56f,h*.4f)
        }
        drawPath(bridge,color,style=Stroke(stroke))
        drawLine(color,p(.08f,.36f),p(.025f,.18f),stroke)
        drawLine(color,p(.93f,.36f),p(.975f,.18f),stroke)
        drawLine(quiet,p(.035f,.18f),p(.18f,.27f),.8.dp.toPx())
        drawLine(quiet,p(.965f,.18f),p(.82f,.27f),.8.dp.toPx())
        drawLine(quiet,p(.06f,.87f),p(.94f,.87f),.7.dp.toPx())
        for (x in listOf(.06f,.5f,.94f)) drawLine(quiet,p(x,.84f),p(x,.9f),.7.dp.toPx())

    }
}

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

@Composable
internal fun ToolButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    // Primary actions use a quiet titanium reading plane; saturated cyan is
    // reserved for the optical mark and meaningful selected/ready states.
    val dark = MaterialTheme.colorScheme.background == Night.background
    Button(onClick, modifier.heightIn(min = 50.dp), enabled, shape = OpticalControlShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (dark) Color(0xFFE7F2FA) else Color(0xFF17384B),
            contentColor = if (dark) Color(0xFF142333) else Color.White),
        content = content)
}

@Composable
internal fun ToolOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(
        onClick,
        modifier.heightIn(min = 48.dp),
        enabled,
        shape = OpticalControlShape,
        border = androidx.compose.foundation.BorderStroke(1.dp,
            if (enabled) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface.copy(alpha = .12f)),
        content = content,
    )
}
