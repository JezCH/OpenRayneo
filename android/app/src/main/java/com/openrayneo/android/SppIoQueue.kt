// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** One socket writer. Transport receipts may pass queued business writes,
 * but never interrupt an in-progress write. Preserve FIFO within each lane
 * and give normal work a turn after at most four consecutive receipt batches. */
internal class SppIoQueue {
    private val worker = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val receipts = ArrayDeque<() -> Unit>()
    private val normal = ArrayDeque<() -> Unit>()
    private var scheduled = false
    private var closed = false
    private var receiptBurst = 0

    fun execute(acknowledgement: Boolean = false, task: () -> Unit) {
        synchronized(lock) {
            if (closed) throw RejectedExecutionException("SPP I/O closed")
            val queue = if (acknowledgement) receipts else normal
            queue.addLast(task)
            if (!scheduled) {
                scheduled = true
                worker.execute(::runOne)
            }
        }
    }

    private fun runOne() {
        val task = synchronized(lock) {
            if (closed) null
            else if (receipts.isNotEmpty() && (normal.isEmpty() || receiptBurst < 4)) {
                receiptBurst = (receiptBurst + 1).coerceAtMost(4)
                receipts.removeFirst()
            } else {
                receiptBurst = 0
                normal.pollFirst()
            }
        }
        try {
            task?.invoke()
        } finally {
            synchronized(lock) {
                if (!closed && (receipts.isNotEmpty() || normal.isNotEmpty())) worker.execute(::runOne)
                else { scheduled = false; receiptBurst = 0 }
            }
        }
    }

    fun shutdownNow() {
        synchronized(lock) {
            closed = true
            receipts.clear()
            normal.clear()
            worker.shutdownNow()
        }
    }
}
