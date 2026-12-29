// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** The actual private per-START claim gate is tested without constructing an
 * Android Service or widening production visibility. End-to-end START/END
 * transport ordering is covered separately by the host interleaving harness. */
class NativeStartSubmissionBoundaryTest {
    private class Probe {
        private val type = BridgeService::class.java.declaredClasses.single { it.simpleName == "NativeStartProbe" }
        private val session = NativeNavigationStartup.Session(NativeNavigationStartup.Parameters(
            NativeNavigationStartup.Profile.VECTOR_TILE, 1, "ko-KR", "KR", 1, 1, "overseas", "TEST"))
        private val target = type.getDeclaredConstructor(NativeNavigationStartup.Session::class.java,
            NativeLiveNavigation::class.java, String::class.java).apply { isAccessible = true }
            .newInstance(session, null, null)
        private val claim = type.getDeclaredMethod("claimStartSubmission").apply { isAccessible = true }
        private val cancel = type.getDeclaredMethod("cancelBeforeStartSubmission").apply { isAccessible = true }
        fun writerWins(): Boolean = claim.invoke(target) as Boolean
        fun cancelWins(): Boolean = cancel.invoke(target) as Boolean
    }

    @Test fun cancellationBeforeClaimCannotBeReopened() {
        val p = Probe()
        assertTrue(p.cancelWins())
        assertFalse(p.writerWins())
        assertFalse(p.cancelWins())
    }

    @Test fun claimBeforeCancelCannotBeMistakenForUnsubmitted() {
        val p = Probe()
        assertTrue(p.writerWins())
        assertFalse(p.cancelWins())
        assertFalse(p.writerWins())
    }

    @Test fun laterProbeDoesNotInheritPreviousBoundary() {
        val p = Probe()
        assertTrue(p.cancelWins())
        val later = Probe()
        assertTrue(later.writerWins())
        assertFalse(later.cancelWins())
        assertFalse(p.writerWins())
    }

    @Test fun realConcurrentContendersProduceExactlyOneWinner() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(128) {
                val probe = Probe()
                val waiting = CountDownLatch(2)
                val release = CountDownLatch(1)
                val writer = pool.submit<Boolean> {
                    waiting.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    probe.writerWins()
                }
                val cancel = pool.submit<Boolean> {
                    waiting.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    probe.cancelWins()
                }
                assertTrue(waiting.await(5, TimeUnit.SECONDS))
                release.countDown()
                assertTrue("exactly one contender must win",
                    writer.get(5, TimeUnit.SECONDS) xor cancel.get(5, TimeUnit.SECONDS))
                assertFalse(probe.writerWins())
                assertFalse(probe.cancelWins())
            }
        } finally { pool.shutdownNow() }
    }
}
