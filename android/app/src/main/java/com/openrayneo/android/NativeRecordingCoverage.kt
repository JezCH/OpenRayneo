// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.util.BitSet

/** Byte coverage of one explicitly admitted, bounded native recording.
 * Callers serialize writes and freeze the buffer before handing it to a decoder. */
internal class NativeRecordingCoverage(size: Int) {
    val bytes = ByteArray(size)
    private val covered = BitSet(size)
    var count = 0; private set
    val complete get() = count == bytes.size

    fun add(offset: Int, incoming: ByteArray): Boolean {
        require(incoming.isNotEmpty() && offset >= 0 && offset <= bytes.size - incoming.size)
        val end = offset + incoming.size
        var at = covered.nextSetBit(offset)
        while (at >= 0 && at < end) {
            val stop = minOf(covered.nextClearBit(at), end)
            for (i in at until stop) require(bytes[i] == incoming[i - offset]) { "중복 음성 데이터 충돌" }
            at = covered.nextSetBit(stop)
        }
        var fresh = 0
        at = covered.nextClearBit(offset)
        while (at < end) {
            val next = covered.nextSetBit(at)
            val stop = if (next < 0) end else minOf(next, end)
            fresh += stop - at
            at = covered.nextClearBit(stop)
        }
        incoming.copyInto(bytes, offset)
        covered.set(offset, end)
        count += fresh
        return fresh > 0
    }
}
