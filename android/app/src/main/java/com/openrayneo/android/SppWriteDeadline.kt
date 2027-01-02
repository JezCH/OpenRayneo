// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** A deadline starts on the I/O worker, not when a frame enters its queue.
 * The main thread may abort only the exact current socket. The winner of the
 * terminal race decides the local outcome; a timed-out write is never replayed. */
internal object SppWriteDeadline {
    const val LIMIT_MS = 15_000L

    fun run(schedule: (Runnable, Long) -> Unit, cancel: (Runnable) -> Unit,
            isCurrent: () -> Boolean, onTimeout: () -> Unit, write: () -> Unit) {
        val finished = AtomicBoolean(false)
        val deadline = Runnable {
            if (isCurrent() && finished.compareAndSet(false, true)) onTimeout()
        }
        schedule(deadline, LIMIT_MS)
        try {
            write()
            if (!finished.compareAndSet(false, true)) throw IOException("SPP 쓰기 제한 시간 초과 · 전송 결과 불확실")
        } finally {
            finished.set(true)
            cancel(deadline)
        }
    }
}

/** Only claim a request after the exact socket and existing write deadline
 * are ready. Recheck because a synchronous admission callback can retire it.
 * A claim that races retirement remains conservatively uncertain. */
internal fun sppSubmissionAllowed(isCurrent: () -> Boolean, claim: () -> Boolean): Boolean =
    isCurrent() && runCatching(claim).getOrDefault(false) && isCurrent()

/** Shared by the reader, normal writer and priority receipt writer of one
 * socket only. Publish a terminal failure before posting main-thread recovery;
 * a queued write must never continue on that dead socket. A new socket gets
 * a new fence. No claim of cancelling an already submitted write. */
internal class SppSocketWriteFence {
    @Volatile private var invalidated = false
    val open: Boolean get() = !invalidated

    fun invalidate() { invalidated = true }

    fun writeIfOpen(write: () -> Unit): Boolean {
        if (!open) return false
        try {
            write()
            return true
        } catch (failure: Exception) {
            invalidate()
            throw failure
        }
    }
}

// A receipt batch may outlive its socket while a previous frame or the
// watchdog is running. Recheck at each new submission, not just queue entry.
// An already submitted write remains uncertain; do not replay it.
internal fun writeSppReceiptBatch(receipts: List<ByteArray>, isCurrent: () -> Boolean,
                                  write: (ByteArray) -> Unit, flush: () -> Unit) {
    for (receipt in receipts) {
        if (!isCurrent()) return
        write(receipt)
    }
    if (isCurrent()) flush()
}
