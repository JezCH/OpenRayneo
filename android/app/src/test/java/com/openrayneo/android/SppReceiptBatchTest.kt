// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class SppReceiptBatchTest {
    private val receipts = listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
    private fun runCase(retireAt: Int, replacement: Boolean = false): Pair<List<Int>, Int> {
        val fence = SppSocketWriteFence()
        var sameSocket = true
        val sent = mutableListOf<Int>()
        var flushes = 0
        val retire = { if (replacement) sameSocket = false else fence.invalidate() }
        // The existing outer fence has admitted the worker. Simulate a
        // terminal callback while the watchdog is scheduled / between writes.
        fence.writeIfOpen {
            SppWriteDeadline.run({ _, _ -> if (retireAt == 0) retire() }, {},
                { sameSocket }, {}, {
                    writeSppReceiptBatch(receipts, { sameSocket && fence.open },
                        { sent += it[0].toInt(); if (sent.size == retireAt) retire() },
                        { flushes++ })
                })
        }
        return sent to flushes
    }
    @Test fun healthyBatchWritesOrderedReceiptsAndFlushesOnce() {
        assertEquals(listOf(1, 2, 3) to 1, runCase(-1))
    }
    @Test fun invalidatedDuringDeadlineRegistrationDoesNotWrite() {
        assertEquals(emptyList<Int>() to 0, runCase(0))
    }
    @Test fun replacedDuringDeadlineRegistrationDoesNotWrite() {
        assertEquals(emptyList<Int>() to 0, runCase(0, true))
    }
    @Test fun readerFailureMidBatchDoesNotSubmitRemainingReceipts() {
        assertEquals(listOf(1) to 0, runCase(1))
        assertEquals(listOf(1, 2) to 0, runCase(2))
    }
    @Test fun oldSocketReplacementMidBatchDoesNotSubmitRemainingReceipts() {
        assertEquals(listOf(1) to 0, runCase(1, true))
        assertEquals(listOf(1, 2) to 0, runCase(2, true))
    }
    @Test fun retiredAfterFinalWriteDoesNotFlush() {
        assertEquals(listOf(1, 2, 3) to 0, runCase(3))
        assertEquals(listOf(1, 2, 3) to 0, runCase(3, true))
    }
}
