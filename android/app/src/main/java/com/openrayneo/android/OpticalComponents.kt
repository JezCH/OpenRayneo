// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Opaque information plane; no glow behind functional text. */
@Composable
internal fun OpticalPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

/** Static original brand artwork, not an indication of AI inference or device readiness. */
@Composable
internal fun OpticalSignature(modifier: Modifier = Modifier) {
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    Image(
        painter = painterResource(if (dark) R.drawable.optical_idle_dark else R.drawable.optical_idle_light),
        contentDescription = null,
        modifier = modifier,
    )
}

@Composable
internal fun OpticalActivityHeader(activity: String) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 260.dp && LocalDensity.current.fontScale <= 1.3f
        val artSize = if (maxWidth >= 288.dp) 56.dp else 48.dp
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
        if (maxWidth < 300.dp || LocalDensity.current.fontScale > 1.3f) {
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
    Surface(onClick = click, modifier = modifier.heightIn(min = 64.dp),
        shape = OpticalControlShape, color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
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

/** Home command matrix: a single reading plane rather than nine unrelated
 * cards. Individual controls remain explicit, with no clipped text or hidden
 * status. Narrow/large-font layout is handled by OpticalQuickPair.
 */
@Composable
internal fun OpticalLaunchTile(title: String, subtitle: String, icon: ImageVector,
    modifier: Modifier, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = click, modifier = modifier.heightIn(min = 64.dp),
        shape = MaterialTheme.shapes.small, color = colors.surfaceContainerLow,
        contentColor = colors.onSurface) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, tint = colors.primary, modifier = Modifier.size(22.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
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
            val wide = maxWidth >= 260.dp && LocalDensity.current.fontScale <= 1.3f
            if (wide) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                        Note(detail)
                    }
                    artwork(Modifier.size(80.dp))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                    Note(detail)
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
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLowest,
        contentColor = MaterialTheme.colorScheme.onSurface) {
        Column {
            Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), content = content)
                if (LocalDensity.current.fontScale <= 1.3f)
                    Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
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
    Row(modifier, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // Distinguish status by silhouette as well as color and the actual label.
        Canvas(Modifier.size(10.dp)) {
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
        Text(label, color = ink, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
    }
}

/** Additional activities use a restrained row, not another large hero card. */
@Composable
internal fun OpticalActivityActionRow(title: String, action: String, enabled: Boolean, onAction: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 260.dp || LocalDensity.current.fontScale > 1.3f) {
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
 * A small optical aperture: a single 180ms transition on observed request-state
 * changes, never a looping thinking animation or a progress percentage.
 * Compose respects the system animation duration scale. Text changes immediately.
 */
@Composable
internal fun OpticalAiIndicator(phase: OpticalAiPhase, modifier: Modifier = Modifier) {
    val alignment by animateFloatAsState(
        targetValue = if (phase == OpticalAiPhase.REQUEST) 1f else 0f,
        animationSpec = tween(180),
        label = "optical-request-alignment",
    )
    val color = when (phase) {
        OpticalAiPhase.APPROVAL -> MaterialTheme.colorScheme.tertiary
        OpticalAiPhase.REQUEST, OpticalAiPhase.RESPONSE -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Canvas(modifier.size(32.dp)) {
        val stroke = 1.75.dp.toPx()
        val r = size.minDimension * .35f
        val c = center
        val a = if (phase == OpticalAiPhase.REQUEST || phase == OpticalAiPhase.READY) alignment else 0f
        when (phase) {
            OpticalAiPhase.APPROVAL -> {
                val points = listOf(Offset(c.x, c.y-r), Offset(c.x+r,c.y), Offset(c.x,c.y+r), Offset(c.x-r,c.y))
                points.indices.forEach { i -> drawLine(color, points[i], points[(i+1)%4], stroke, StrokeCap.Round) }
                drawCircle(color, stroke, c)
            }
            OpticalAiPhase.RESPONSE -> {
                drawLine(color, Offset(c.x-r,c.y-r*.45f), Offset(c.x+r,c.y-r*.45f), stroke, StrokeCap.Round)
                drawLine(color, Offset(c.x-r,c.y+r*.45f), Offset(c.x+r*.35f,c.y+r*.45f), stroke, StrokeCap.Round)
            }
            OpticalAiPhase.UNAVAILABLE, OpticalAiPhase.SETUP -> {
                drawCircle(color, r, c, style = Stroke(stroke))
                drawLine(color, Offset(c.x-r*.55f,c.y+r*.55f), Offset(c.x+r*.55f,c.y-r*.55f), stroke, StrokeCap.Round)
            }
            else -> {
                val d = r * (.42f - .27f * a)
                val arcSize = Size(2*r, 2*r)
                drawArc(color, 115f, 130f, false, Offset(c.x-r+d,c.y-r), arcSize, style=Stroke(stroke, cap=StrokeCap.Round))
                drawArc(color, -65f, 130f, false, Offset(c.x-r-d,c.y-r), arcSize, style=Stroke(stroke, cap=StrokeCap.Round))
                drawCircle(color, stroke, c)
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
        OpticalAiPhase.SETUP -> "연결 또는 설정 확인"
        OpticalAiPhase.RESPONSE -> "답변 있음"
        OpticalAiPhase.READY -> "질문 입력 가능"
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OpticalAiIndicator(phase)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall,
                color = if (phase == OpticalAiPhase.APPROVAL) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface)
            if (detail.isNotBlank() && detail != label) Note(detail)
        }
    }
}
