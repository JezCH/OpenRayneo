// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import kotlinx.coroutines.delay

/** A shared identity: open geometric facets, not a simulated neural network.
 * Audio is read only from the already-running glasses decoder, never captured here.
 * No continuous animation on the idle/compact AI status mark. */
@Composable
internal fun EdithOpticalCore(
    modifier: Modifier,
    tone: OpticalStatusTone,
    compact: Boolean,
    requesting: Boolean = false,
    audioModel: AppModel? = null,
    audioSession: Long = 0L,
) {
    val visible = audioModel?.uiVisible == true
    val sample = remember(audioModel, audioSession, visible) {
        mutableStateOf(EdithOpticalGeometry.Signal())
    }
    // Sample only the existing volatile decoder snapshot, while this artwork
    // is composed, the host is visible and that exact decoder is active.
    // Do not increase AppModel refreshes or touch the audio processing worker.
    LaunchedEffect(audioModel, audioSession, visible) {
        if (audioModel == null || !visible || audioSession <= 0L) return@LaunchedEffect
        while (true) {
            val a = audioModel.opticalAudioSnapshot()
            if (a == null || !a.active || a.error != null || a.startedAt != audioSession) {
                sample.value = EdithOpticalGeometry.Signal()
                break
            }
            sample.value = EdithOpticalGeometry.signal(a.active, a.error != null, a.channels,
                a.left, a.right, a.lastAudio, SystemClock.elapsedRealtime())
            delay(50L)
        }
    }
    val l = animateFloatAsState(sample.value.left, tween(if (sample.value.left > 0f) 90 else 160),
        label = "edith-left-envelope")
    val r = animateFloatAsState(sample.value.right, tween(if (sample.value.right > 0f) 90 else 160),
        label = "edith-right-envelope")
    val request = animateFloatAsState(if (requesting) 1f else 0f, tween(280), label = "edith-alignment")
    val colors = MaterialTheme.colorScheme
    val ink = opticalStatusInk(tone)
    val dark = colors.background.luminance() < .5f
    val highlight = if (dark && tone == OpticalStatusTone.READY) colors.onSurface else ink
    val idle = remember(compact) {
        EdithOpticalGeometry.project(compact, 0f, EdithOpticalGeometry.Signal())
    }
    Canvas(modifier) {
        val unit = if (compact) minOf(size.width / 2.1f, size.height / 1.8f)
            else minOf(size.width / 2.95f, size.height / 2.05f)
        if (unit <= 0f) return@Canvas
        val q = request.value
        val a = EdithOpticalGeometry.Signal(l.value, r.value)
        val faces = if (q == 0f && a.left == 0f && a.right == 0f) idle
            else EdithOpticalGeometry.project(compact, q, a)
        val line = (unit * if (compact) .035f else .012f).coerceAtLeast(.65f)
        fun point(p: EdithOpticalGeometry.Vertex) = center + Offset(p.x*unit,p.y*unit)
        for (face in faces) {
            val pts = face.vertices.map(::point)
            val path = Path().apply {
                moveTo(pts[0].x,pts[0].y)
                pts.drop(1).forEach { lineTo(it.x,it.y) }
                close()
            }
            val depth = ((face.depth+1f)/2f).coerceIn(0f,1f)
            if (face.layer == 2) {
                // Solid identity remains readable without any surrounding glow.
                drawPath(path, ink.copy(alpha = if (dark) .80f else .85f))
            } else if (!compact) {
                // A narrow directional reflection, not an entire luminous plate.
                val start = pts.minBy { it.y }
                val end = pts.maxBy { it.y }
                val brush = Brush.linearGradient(
                    listOf(ink.copy(alpha = .18f+.10f*depth), ink.copy(alpha = .025f)),
                    start = start, end = end,
                )
                drawPath(path, brush)
            }
            drawPath(path, ink.copy(alpha = if (compact) .72f else .32f+.46f*depth),
                style = Stroke(line, cap = StrokeCap.Butt))
            if (!compact || face.layer == 2) {
                drawLine(highlight.copy(alpha = .55f+.35f*depth), pts[0], pts[1],
                    strokeWidth = line*1.45f, cap = StrokeCap.Butt)
            }
        }
    }
}
