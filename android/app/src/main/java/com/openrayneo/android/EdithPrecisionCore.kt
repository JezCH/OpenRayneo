// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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

/** Optical artwork only. Adjacent real state labels and actions remain authoritative.
 * A bounded off-main-thread raster is shared with the static geometry reference.
 * No new recording, permissions, WebView, remote asset or AI request. */
@Composable
internal fun EdithPrecisionCore(
    modifier: Modifier,
    tone: OpticalStatusTone,
    visible: Boolean,
    compact: Boolean = false,
    requesting: Boolean = false,
    audioModel: AppModel? = null,
    audioSession: Long = 0L,
) {
    val light = MaterialTheme.colorScheme.background.luminance() >= .5f
    val blocked = tone == OpticalStatusTone.ACTION || tone == OpticalStatusTone.ERROR
    var artwork by remember(light, compact, blocked) { mutableStateOf<ImageBitmap?>(null) }
    // Preserve only the current pose between effect restarts; never retain PCM.
    val pose = remember(light, compact, blocked) { doubleArrayOf(0.0,0.0,0.0) }
    LaunchedEffect(light, compact, visible, requesting, audioModel, audioSession, blocked) {
        if (!visible) return@LaunchedEffect
        val motion = ValueAnimator.areAnimatorsEnabled() && !blocked && !compact
        val qTarget = if(blocked) 0.0 else if(requesting) 1.0 else 0.0
        var last = SystemClock.elapsedRealtime()
        var previousKey: List<Int>? = null
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val dt = (now-last).coerceIn(16L,100L).toDouble();last=now
            val snapshot = if(motion && audioSession > 0) audioModel?.precisionAudioSnapshot() else null
            val live = snapshot != null && snapshot.startedAt == audioSession && snapshot.active && snapshot.error == null
            val s = if(live && snapshot != null) EdithPrecisionGeometry.measured(snapshot.active, false, snapshot.channels,
                snapshot.left,snapshot.right,snapshot.lastAudio,now) else EdithPrecisionGeometry.Signal()
            // An actual decoder session and actual request are separate facts.
            // The core never invents a speaking envelope or AI progress.
            val target = doubleArrayOf(qTarget,s.left,s.right)
            for(i in pose.indices){
                val tau = if(i==0)95.0 else if(target[i]>pose[i])65.0 else 135.0
                pose[i]=if(!motion) (if(i==0)qTarget else 0.0) else pose[i]+(target[i]-pose[i])*(1-exp(-dt/tau))
                if(abs(target[i]-pose[i])<.012)pose[i]=if(motion||i==0)target[i]else 0.0
            }
            val settling = motion && pose.indices.any { abs(target[it]-pose[it]) >= .012 }
            val dynamic = motion && (live || settling)
            // Quantization avoids rebuilding the same image while a decoder is silent.
            val key = pose.map { (it*64).roundToInt() } + (if(compact)144 else if(dynamic)240 else 384)
            if(key!=previousKey){
                val size=key.last()
                artwork=withContext(Dispatchers.Default){
                    val pixels=EdithPrecisionGeometry.render(size,light,key[0]/64.0,
                        EdithPrecisionGeometry.Signal(key[1]/64.0,key[2]/64.0),compact)
                    Bitmap.createBitmap(pixels,size,size,Bitmap.Config.ARGB_8888).asImageBitmap()
                }
                previousKey=key
            }
            if(!dynamic)break
            if(!ValueAnimator.areAnimatorsEnabled()) {
                // Finish once in the static state rather than leaving a moving pose.
                pose[0]=qTarget;pose[1]=0.0;pose[2]=0.0
                artwork=withContext(Dispatchers.Default){
                    val size=if(compact)144 else 384
                    Bitmap.createBitmap(EdithPrecisionGeometry.render(size,light,qTarget,compact=compact),size,size,Bitmap.Config.ARGB_8888).asImageBitmap()
                }
                break
            }
            delay(50L)
        }
    }
    Box(modifier) {
        artwork?.let { Image(it,contentDescription=null,modifier=Modifier.fillMaxSize(),contentScale=ContentScale.Fit,
            alpha=if(tone==OpticalStatusTone.ERROR).5f else if(tone==OpticalStatusTone.NEUTRAL).82f else 1f) }
    }
}
