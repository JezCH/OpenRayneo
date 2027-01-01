// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SppSocketWriteFenceTest {
    @Test fun closedFenceDoesNotClaimRequestDebt() {
        val fence = SppSocketWriteFence()
        fence.invalidate()
        var claims = 0
        assertFalse(sppSubmissionAllowed({ fence.open }) { claims++; true })
        assertEquals(0, claims)
    }

    @Test fun invalidationDuringClaimRemainsUncertainButDoesNotWrite() {
        val fence = SppSocketWriteFence()
        var claims = 0
        assertFalse(sppSubmissionAllowed({ fence.open }) { claims++; fence.invalidate(); true })
        assertEquals(1, claims)
    }

    @Test fun permissionFailureDoesNotPoisonHealthySocket() {
        val fence = SppSocketWriteFence()
        assertFalse(sppSubmissionAllowed({ fence.open }) { false })
        assertFalse(sppSubmissionAllowed({ fence.open }) { error("cancelled") })
        assertTrue(fence.open)
    }

    @Test fun healthyClaimExactlyOnce() {
        val fence = SppSocketWriteFence()
        var claims = 0
        assertTrue(sppSubmissionAllowed({ fence.open }) { claims++; true })
        assertEquals(1, claims)
    }

    private fun await(latch:CountDownLatch) = assertTrue(latch.await(5,TimeUnit.SECONDS))

    @Test fun terminalWriteFailureFencesQueuedAckAndBusinessBeforeOwnerCallback() {
        val fence=SppSocketWriteFence()
        val queue=SppIoQueue()
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val done=CountDownLatch(3)
        val attempted=AtomicInteger()
        val rejected=AtomicInteger()
        try {
            queue.execute {
                try {
                    fence.writeIfOpen {
                        attempted.incrementAndGet()
                        entered.countDown()
                        await(release)
                        throw IOException("synthetic partial write")
                    }
                    fail("write error must propagate")
                } catch (_:IOException) {
                    // The owner has not closed the socket yet.
                } finally { done.countDown() }
            }
            await(entered)
            listOf(true,false).forEach { ack ->
                queue.execute(acknowledgement=ack) {
                    if (!fence.writeIfOpen { attempted.incrementAndGet() }) rejected.incrementAndGet()
                    done.countDown()
                }
            }
            release.countDown()
            await(done)
            assertEquals(1,attempted.get())
            assertEquals(2,rejected.get())
            assertFalse(fence.open)
        } finally { release.countDown();queue.shutdownNow() }
    }

    @Test fun readerInvalidationBeforeQueuedWriteDoesNotExecuteIt() {
        val fence=SppSocketWriteFence()
        val queue=SppIoQueue()
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val done=CountDownLatch(1)
        val attempted=AtomicInteger()
        try {
            queue.execute { entered.countDown();await(release) }
            await(entered)
            queue.execute(acknowledgement=true) {
                fence.writeIfOpen { attempted.incrementAndGet() }
                done.countDown()
            }
            fence.invalidate()
            release.countDown()
            await(done)
            assertEquals(0,attempted.get())
        } finally { release.countDown();queue.shutdownNow() }
    }

    @Test fun laterOldSocketFailureCannotPoisonReplacement() {
        val old=SppSocketWriteFence()
        val replacement=SppSocketWriteFence()
        old.invalidate()
        assertFalse(old.writeIfOpen { fail("old socket reused") })
        assertTrue(replacement.writeIfOpen {})
        old.invalidate()
        assertTrue(replacement.open)
    }

    @Test fun successDoesNotPoisonHealthySocket() {
        val fence=SppSocketWriteFence()
        var count=0
        repeat(3) { assertTrue(fence.writeIfOpen { count++ }) }
        assertEquals(3,count)
        assertTrue(fence.open)
    }

    @Test fun admittedWriteIsNotRetroactivelyReplayedOrCancelled() {
        val fence=SppSocketWriteFence()
        var count=0
        assertTrue(fence.writeIfOpen { count++;fence.invalidate() })
        assertFalse(fence.writeIfOpen { count++ })
        assertEquals(1,count)
    }
}
