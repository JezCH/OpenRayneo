// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Stateful 48kHz→16kHz low-pass decimator; both timestamps and filter history span Opus packets. */
internal class ConversationAudio {
    private val taps = FloatArray(63) { index ->
        val x = index - 31
        val ideal = if (x == 0) 0.3 else sin(0.3 * PI * x) / (PI * x)
        (ideal * (0.54 - 0.46 * cos(2 * PI * index / 62))).toFloat()
    }.let { values -> val sum = values.sum(); FloatArray(values.size) { values[it] / sum } }
    private val history = FloatArray(63)
    private var cursor = 0
    private var phase = 0
    fun convert(left: ShortArray): FloatArray {
        val output = FloatArray((left.size + 2) / 3); var count = 0
        for (index in left.indices) {
            val value = left[index].toFloat()
            history[cursor] = value / 32768
            if (++phase == 3) {
                phase = 0; var sum = 0f
                for (tap in taps.indices) sum += taps[tap] * history[(cursor - tap + 63) % 63]
                output[count++] = sum
            }
            cursor = (cursor + 1) % 63
        }
        return output.copyOf(count)
    }
}

// Packet metadata belongs to a decoder input timestamp, never to a separate FIFO
// that can drift when inputs are dropped. Unknown or nonmatching output is ungated.
internal object VoicePacketActivity {
    fun durationUs(packet: ByteArray): Long {
        require(packet.isNotEmpty())
        val toc = packet[0].toInt() and 255
        val frameUs = when {
            toc and 128 != 0 -> 2_500L shl ((toc ushr 3) and 3)
            toc and 96 == 96 -> if (toc and 8 != 0) 20_000L else 10_000L
            else -> (10_000L shl ((toc ushr 3) and 3)).coerceAtMost(60_000L)
        }
        val count = when (toc and 3) {
            0 -> 1
            3 -> { require(packet.size >= 2); packet[1].toInt() and 63 }
            else -> 2
        }
        return (frameUs * count).also { require(it in 2500L..120000L && count > 0) }
    }

    fun mask(value: Any?, present: Boolean, count: Int): Long? {
        if (!present) return 0L
        val number = value as? Number ?: return null
        val n = number.toLong()
        return n.takeIf { count in 1..31 && n in 0L..((1L shl count) - 1L) && number.toDouble() == n.toDouble() }
    }

    // Lead-in is bounded by the actual packet durations and the already
    // received batch; never buffer or delay new input to look into the future.
    fun batch(durations: List<Long>, vpu: Long?, vad: Long?, present: Boolean): List<Boolean?> {
        if (!present || vpu == null || vad == null || durations.any { it !in 2500L..120000L })
            return List(durations.size) { null }
        val bits = vpu or vad
        return durations.indices.map { i ->
            var elapsed = 0L
            var active = false
            for (j in i until durations.size) {
                if (elapsed > 200_000L) break
                if ((bits and (1L shl j)) != 0L) { active = true; break }
                elapsed += durations[j]
            }
            active
        }
    }

    class Ledger {
        private data class Tag(val durationUs: Long, val active: Boolean)
        private val pending = linkedMapOf<Long, Tag>()
        fun clear() = pending.clear()
        fun admit(timestamp: Long, duration: Long, active: Boolean?) {
            if (active == null) return
            pending[timestamp] = Tag(duration, active)
            while (pending.size > 256) pending.remove(pending.keys.first())
        }
        fun take(timestamp: Long, frames: Int): Boolean? {
            val tag = pending.remove(timestamp) ?: return null
            return tag.active.takeIf { frames > 0 && frames.toLong() * 1_000_000L == tag.durationUs * 48_000L }
        }
    }
}
