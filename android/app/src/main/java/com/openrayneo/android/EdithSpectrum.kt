// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.*

/** Presentation-only FFT for the existing PCM16 decoder. No capture, I/O or persistent samples.
 * A decoder worker owns this object; readers see only immutable normalized band levels. */
internal object EdithSpectrum {
    private const val N = 2048
    private const val RATE = 48_000.0
    data class Bands(val low: Double = 0.0, val mid: Double = 0.0, val high: Double = 0.0) {
        fun quantized() = listOf(low, mid, high).map { (it.coerceIn(0.0, 1.0)*64).roundToInt() }
    }
    data class Sample(val left: Bands, val right: Bands, val at: Long, val session: Long) {
        fun fresh(now: Long, startedAt: Long): Boolean = session == startedAt && at > 0 && now >= at && now-at <= 350
    }
    private val hann = DoubleArray(N) { .5-.5*cos(2*PI*it/(N-1)) }
    private val cosTable = DoubleArray(N/2) { cos(-2*PI*it/N) }
    private val sinTable = DoubleArray(N/2) { sin(-2*PI*it/N) }
    private val rev = IntArray(N) { Integer.reverse(it) ushr (32-11) }
    private val scale = 2/hann.sum()
    private fun level(v: Double) = if(v <= 0 || !v.isFinite()) 0.0 else ((20*log10(v)+54)/42).coerceIn(0.0,1.0)
    class Window {
        private val left = DoubleArray(N)
        private val right = DoubleArray(N)
        private val re = DoubleArray(N)
        private val im = DoubleArray(N)
        private var used = 0
        private var session = 0L
        private var lastAt = 0L
        private var stereo = false
        fun reset() { used=0;session=0;lastAt=0;stereo=false;left.fill(0.0);right.fill(0.0);re.fill(0.0);im.fill(0.0) }
        /** Non-overlapping 42.7 ms windows; at most the latest complete window is returned.
         * A large decoder output is bounded to its latest 2048 samples. */
        fun accept(l: ShortArray, r: ShortArray, at: Long, generation: Long): Sample? {
            if(l.isEmpty() || at<=0 || generation<=0 || (r.isNotEmpty() && r.size!=l.size)) { reset();return null }
            val two=r.isNotEmpty()
            if(session!=generation || stereo!=two || at<lastAt || at-lastAt>150) { reset();session=generation;stereo=two }
            lastAt=at
            val start=(l.size-N).coerceAtLeast(0)
            if(start>0)used=0
            var result: Sample?=null
            for(i in start until l.size) {
                left[used]=l[i]/32768.0
                if(two)right[used]=r[i]/32768.0
                if(++used==N) {
                    val a=analyze(left);val b=if(two)analyze(right)else a
                    result=Sample(a,b,at,generation);used=0
                    // Do not retain completed speech windows.
                    left.fill(0.0);right.fill(0.0);re.fill(0.0);im.fill(0.0)
                }
            }
            return result
        }
        private fun analyze(input: DoubleArray): Bands {
            for(i in 0 until N){re[rev[i]]=input[i]*hann[i];im[rev[i]]=0.0}
            var width=2
            while(width<=N){val half=width/2;val stride=N/width
                for(base in 0 until N step width) for(j in 0 until half){val a=base+j;val b=a+half;val k=j*stride;val x=re[b]*cosTable[k]-im[b]*sinTable[k];val y=re[b]*sinTable[k]+im[b]*cosTable[k];re[b]=re[a]-x;im[b]=im[a]-y;re[a]+=x;im[a]+=y}
                width*=2
            }
            val peaks=DoubleArray(3)
            for(k in 1 until N/2){val f=k*RATE/N;val band=when{f<80->continue;f<400->0;f<1800->1;f<=6000->2;else->break};peaks[band]=max(peaks[band],hypot(re[k],im[k])*scale)}
            return Bands(level(peaks[0]),level(peaks[1]),level(peaks[2]))
        }
    }
    /** Analytic critically damped step for a constant target. Unlike frame-based
     * lerp, the position and velocity remain continuous on request reversals. */
    class Motion {
        var position=0.0;private set
        private var velocity=0.0
        fun snap(target: Double){position=target.coerceIn(0.0,1.0);velocity=0.0}
        fun step(target: Double, dtMs: Double): Double {
            val t=target.coerceIn(0.0,1.0);val dt=dtMs.coerceIn(0.0,100.0)/1000
            val omega=20.0;val d=position-t;val c=velocity+omega*d;val decay=exp(-omega*dt)
            position=t+(d+c*dt)*decay;velocity=(velocity-omega*c*dt)*decay
            if(position !in 0.0..1.0){position=position.coerceIn(0.0,1.0);velocity=0.0}
            if(settled(t))snap(t)
            return position
        }
        fun settled(target: Double)=abs(position-target)<.008 && abs(velocity)<.06
    }
}
