// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

// Design-token timing: a finite local frame sequence, never a progress meter.
private const val EDITH_APERTURE_ENTER_MS = 520
private const val EDITH_APERTURE_EXIT_MS = 160

internal fun edithApertureStage(progress: Float, startMs: Int, endMs: Int): Float =
    ((progress.coerceIn(0f, 1f) * EDITH_APERTURE_ENTER_MS - startMs) / (endMs - startMs)).coerceIn(0f, 1f)

/** Optical artwork only. Adjacent real state labels and actions remain authoritative.
 * A bounded off-main-thread raster is shared with the static geometry reference.
 * No new recording, permissions, WebView, remote asset or AI request. */
@Composable
internal fun EdithPrecisionCore(
    modifier: Modifier,
    tone: OpticalStatusTone,
    visible: Boolean,
    compact: Boolean = false,
    motionAllowed: Boolean = true,
    requesting: Boolean = false,
    playing: Boolean = false,
    audioModel: AppModel? = null,
    audioSession: Long = 0L,
) {
    val light = MaterialTheme.colorScheme.background.luminance() >= .5f
    // Geometry density follows available space, not whether a real session may move.
    val staticOnly = !motionAllowed || tone == OpticalStatusTone.ACTION || tone == OpticalStatusTone.ERROR
    var artwork by remember(light, compact, staticOnly, visible, audioSession) { mutableStateOf<ImageBitmap?>(null) }
    // Retain only a genuinely neutral raster across session/availability changes.
    // Never carry a previous session's waveform, request sweep or playback pose.
    var neutralArtwork by remember(light, compact) { mutableStateOf<ImageBitmap?>(null) }
    // Preserve only the current pose between effect restarts; never retain PCM.
    val pose = remember(light, compact, staticOnly, visible, audioSession) { DoubleArray(9) }
    val alignment = remember(light, compact, staticOnly, visible) { EdithSpectrum.Motion() }
    val activityMotion = remember(light, compact, staticOnly, visible) { EdithPrecisionGeometry.ActivityMotion() }
    LaunchedEffect(light, compact, visible, requesting, playing, audioModel, audioSession, staticOnly) {
        if (!visible) return@LaunchedEffect
        val motion = ValueAnimator.areAnimatorsEnabled() && !staticOnly
        val qTarget = if(staticOnly) 0.0 else if(requesting) 1.0 else 0.0
        var last = SystemClock.elapsedRealtime()
        var previousKey: List<Int>? = null
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val dt = (now-last).coerceIn(16L,100L).toDouble();last=now
            val snapshot = if(motion && audioSession > 0) audioModel?.precisionAudioSnapshot(audioSession) else null
            val live = snapshot != null && snapshot.startedAt == audioSession && snapshot.active && snapshot.error == null
            val s = if(live && snapshot != null) EdithPrecisionGeometry.measured(snapshot.active, false, snapshot.channels,
                snapshot.left,snapshot.right,snapshot.lastAudio,now) else EdithPrecisionGeometry.Signal()
            // An actual decoder session and actual request are separate facts.
            // The core never invents a speaking envelope or AI progress.
            val spectrum = if(live) snapshot?.opticalSpectrum?.takeIf { it.fresh(now,audioSession) } else null
            val lb=if(s.left>0) spectrum?.left ?: EdithSpectrum.Bands() else EdithSpectrum.Bands()
            val rb=if(s.right>0) spectrum?.right ?: EdithSpectrum.Bands() else EdithSpectrum.Bands()
            val target = doubleArrayOf(qTarget,s.left,s.right,lb.low,lb.mid,lb.high,rb.low,rb.mid,rb.high)
            if(!motion) alignment.snap(qTarget)
            pose[0]=if(motion)alignment.step(qTarget,dt) else qTarget
            for(i in 1 until pose.size){
                val tau = if(target[i]>pose[i])65.0 else 135.0
                pose[i]=if(!motion) 0.0 else pose[i]+(target[i]-pose[i])*(1-exp(-dt/tau))
                if(abs(target[i]-pose[i])<.012)pose[i]=if(motion)target[i]else 0.0
            }
            val settling = motion && (!alignment.settled(qTarget) || (1 until pose.size).any { abs(target[it]-pose[it]) >= .012 })
            val activity = activityMotion.step(!staticOnly && requesting, !staticOnly && playing, dt, motion)
            val dynamic = motion && (live || settling || activity.active)
            // Quantization avoids rebuilding the same image while a decoder is silent.
            val key = pose.map { (it*64).roundToInt() } + listOf((activity.sweep*64).roundToInt(), (activity.playback*64).roundToInt()) + (if(compact) { if(dynamic) 144 else 192 } else if(dynamic) 240 else 384)
            if(key!=previousKey){
                val size=key.last()
                val neutral = !dynamic && key.dropLast(1).all { it == 0 }
                fun publishFrame(frame: ImageBitmap) {
                    artwork = frame
                    if (neutral) neutralArtwork = frame
                }
                suspend fun renderFrame(resolution: Int, antialias: Boolean): ImageBitmap =
                    withContext(Dispatchers.Default) {
                        val pixels=EdithPrecisionGeometry.render(resolution,light,key[0]/64.0,
                            EdithPrecisionGeometry.Signal(key[1]/64.0,key[2]/64.0,
                                EdithSpectrum.Bands(key[3]/64.0,key[4]/64.0,key[5]/64.0),
                                EdithSpectrum.Bands(key[6]/64.0,key[7]/64.0,key[8]/64.0)),compact,antialiasStatic=antialias,sweep=key[9]/64.0,playback=key[10]/64.0)
                        Bitmap.createBitmap(pixels,resolution,resolution,Bitmap.Config.ARGB_8888).asImageBitmap()
                    }
                // The first settled frame used to wait for a 2x supersampled
                // raster (up to 768x768), leaving an empty hero on cold entry.
                // Show the same actual pose with a bounded first pass, then
                // refine it. No placeholder geometry or fabricated activity.
                if (artwork == null && !dynamic) {
                    publishFrame(renderFrame(if (compact) 144 else 192, false))
                }
                publishFrame(renderFrame(size, !dynamic))
                previousKey=key
            }
            if(!dynamic)break
            if(!ValueAnimator.areAnimatorsEnabled()) {
                // Finish once in the static state rather than leaving a moving pose.
                alignment.snap(qTarget);pose.fill(0.0);pose[0]=qTarget
                val stopped = activityMotion.step(false, !staticOnly && playing, 0.0, false)
                val stoppedArtwork=withContext(Dispatchers.Default){
                    val size=if(compact)192 else 384
                    Bitmap.createBitmap(EdithPrecisionGeometry.render(size,light,qTarget,compact=compact,antialiasStatic=true,playback=stopped.playback),size,size,Bitmap.Config.ARGB_8888).asImageBitmap()
                }
                artwork = stoppedArtwork
                if (qTarget == 0.0 && stopped.playback == 0.0) neutralArtwork = stoppedArtwork
                break
            }
            delay(50L)
        }
    }
    // Only an observed request changes this finite decorative aperture. The
    // initial target is already settled on remount, so reopening the screen
    // cannot replay a fake boot. Labels, input, transport and raster scheduling
    // are independent of this animation. System animator scale remains honored.
    val animated = visible && motionAllowed && !staticOnly && ValueAnimator.areAnimatorsEnabled()
    val requested = visible && requesting && !staticOnly
    // A visibility, layout or safety-state change is not a new request.
    // Recreate only this animation's state at its current target when the
    // presentation context changes; no stale sweep on return from IME or lock.
    val aperture = key(visible, compact, staticOnly, animated) {
        animateFloatAsState(
            targetValue = if (requested) 1f else 0f,
            animationSpec = tween(
                durationMillis = if (!animated) 0 else if (requested) EDITH_APERTURE_ENTER_MS else EDITH_APERTURE_EXIT_MS,
                easing = LinearEasing,
            ),
            label = "edith-request-aperture",
        )
    }
    val colors = MaterialTheme.colorScheme
    val rim = colors.outline
    val urgent = tone == OpticalStatusTone.ERROR || tone == OpticalStatusTone.ACTION
    val ink = opticalStatusInk(tone)
    val decorated = modifier.drawWithCache {
        val inset = 2.dp.toPx()
        val cut = 8.dp.toPx().coerceAtMost(size.minDimension / 8f)
        val rail = 12.dp.toPx().coerceAtMost(size.minDimension / 5f)
        val l = inset
        val t = inset
        val r = size.width - inset
        val b = size.height - inset
        val frame = Path().apply {
            moveTo(l + cut, t)
            lineTo(r - cut, t)
            lineTo(r, t + cut)
            lineTo(r, b - cut)
            lineTo(r - cut, b)
            lineTo(l + cut, b)
            lineTo(l, b - cut)
            lineTo(l, t + cut)
            close()
        }
        val stroke = Stroke(1.dp.toPx())
        val canDrawFrame = size.minDimension > 2 * (inset + cut + rail)
        onDrawWithContent {
            // The optical artwork is never hidden or delayed by decoration.
            // Read the animation value only at draw time; no raster rebuild.
            val decorate = visible && canDrawFrame && (!compact || urgent)
            val p = if (animated) aperture.value else if (requested) 1f else 0f
            if (decorate && !compact && !urgent) {
                val surfaceReveal = edithApertureStage(p, 100, 240)
                if (surfaceReveal > 0f) {
                    drawPath(frame, colors.primary.copy(alpha = .035f * surfaceReveal))
                }
            }
            drawContent()
            if (decorate) {
                if (urgent) {
                    // The home route deliberately switches to compact artwork
                    // for approval/error. Preserve a static semantic boundary
                    // there too, without concealing the actual status label.
                    drawPath(frame, ink, style = stroke)
                } else {
                    val frameReveal = edithApertureStage(p, 0, 100)
                    drawPath(frame, rim.copy(alpha = .52f + .38f * frameReveal), style = stroke)
                    val surfaceReveal = edithApertureStage(p, 100, 240)
                    val railReveal = edithApertureStage(p, 240, 420)
                    val accentSettle = edithApertureStage(p, 420, 520)
                    // The existing prism pose/raster follows real signals
                    // independently. Only its surrounding accent is staged.
                    val accent = colors.primary.copy(alpha = .35f * surfaceReveal + .45f * railReveal + .2f * accentSettle)
                    if (surfaceReveal > 0f) {
                        val length = rail * (.4f * surfaceReveal + .6f * railReveal)
                        drawLine(accent, Offset(l + cut, t + inset), Offset(l + cut + length, t + inset), 2.dp.toPx())
                        drawLine(accent, Offset(r - cut - length, b - inset), Offset(r - cut, b - inset), 2.dp.toPx())
                    }
                }
            }
        }
    }
    Box(decorated) {
        val displayed = if (visible) artwork ?: neutralArtwork else null
        displayed?.let { Image(it,contentDescription=null,modifier=Modifier.fillMaxSize(),contentScale=ContentScale.Fit,
            alpha=if(tone==OpticalStatusTone.ERROR).72f else 1f) }
    }
}
