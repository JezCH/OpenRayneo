// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class BleBusyExhaustionPolicyTest {
    private fun action(
        busy: Boolean = true,
        authenticated: Boolean = true,
        bleOnly: Boolean = false,
        ready: Boolean = false,
        optional: Boolean = true,
        guarded: Boolean = true,
        tracks: Boolean = true,
        completion: Boolean = false,
    ) = bleBusyExhaustionDisposition(busy, authenticated, bleOnly, ready, optional, guarded, tracks, completion)

    @Test fun explicitlyMarkedOptionalInitialProbeIsTheOnlyPreFullIsolation() {
        assertEquals(BleBusyDisposition.DROP_OPTIONAL_INITIAL_PROBE, action())
        assertEquals(BleBusyDisposition.ORDINARY, action(optional = false))
        assertEquals(BleBusyDisposition.ORDINARY, action(optional = false, completion = true))
        assertEquals(BleBusyDisposition.ORDINARY, action(ready = true))
    }

    @Test fun ordinaryFullControlRequiresGuardAndCompletionAndReceiptBookkeeping() {
        assertEquals(BleBusyDisposition.FAIL_FULL_CONTROL, action(ready = true, optional = false, completion = true))
        assertEquals(BleBusyDisposition.ORDINARY, action(ready = true, optional = false))
        assertEquals(BleBusyDisposition.ORDINARY, action(ready = true, optional = false, completion = true, tracks = false))
        assertEquals(BleBusyDisposition.ORDINARY, action(ready = true, optional = false, completion = true, guarded = false))
    }

    @Test fun authenticationBleOnlyAndExplicitNonSubmissionAreNotBypassed() {
        for (ready in listOf(false, true)) {
            val optional = !ready
            val completion = ready
            assertEquals(BleBusyDisposition.ORDINARY, action(ready = ready, optional = optional, completion = completion, busy = false))
            assertEquals(BleBusyDisposition.ORDINARY, action(ready = ready, optional = optional, completion = completion, authenticated = false))
            assertEquals(BleBusyDisposition.ORDINARY, action(ready = ready, optional = optional, completion = completion, bleOnly = true))
        }
    }

    @Test fun invalidOptionalMarkerShapesFailClosed() {
        assertEquals(BleBusyDisposition.ORDINARY, action(guarded = false))
        assertEquals(BleBusyDisposition.ORDINARY, action(tracks = false))
        assertEquals(BleBusyDisposition.ORDINARY, action(completion = true))
        assertEquals(BleBusyDisposition.ORDINARY, action(ready = true, completion = true))
    }

    @Test fun allReachableQueueShapesPreserveReviewedExhaustionDecision() {
        var cases = 0
        var optionalDrops = 0
        var fullFailures = 0
        for (bits in 0 until 256) {
            val b = (0..7).map { bits and (1 shl it) != 0 }
            val (busy, authenticated, bleOnly, ready, optional) = b
            val guarded = b[5]
            val tracks = b[6]
            val completion = b[7]
            // The actual enqueueBleFrame contract rejects these combinations.
            if (tracks && !guarded || optional && (!guarded || !tracks || completion)) continue
            val expected = when {
                !busy || !authenticated || bleOnly -> BleBusyDisposition.ORDINARY
                !ready && optional -> BleBusyDisposition.DROP_OPTIONAL_INITIAL_PROBE
                ready && tracks && completion -> BleBusyDisposition.FAIL_FULL_CONTROL
                else -> BleBusyDisposition.ORDINARY
            }
            assertEquals("bits=$bits", expected, action(busy, authenticated, bleOnly, ready, optional, guarded, tracks, completion))
            cases++
            if (expected == BleBusyDisposition.DROP_OPTIONAL_INITIAL_PROBE) optionalDrops++
            if (expected == BleBusyDisposition.FAIL_FULL_CONTROL) fullFailures++
        }
        assertEquals(112, cases)
        assertEquals(1, optionalDrops)
        assertEquals(1, fullFailures)
    }

    @Test fun explicitBusyExhaustionOfOptionalFrameDoesNotTransferPhantomDebt() {
        val probe = InitialLauncherProbe()
        probe.start(0L)
        for (now in listOf(0L, 80L, 240L, 560L, 1200L)) {
            assertTrue(probe.claim(now))
            probe.onBusyNotSubmitted()
        }
        assertEquals(BleBusyDisposition.DROP_OPTIONAL_INITIAL_PROBE, action())
        assertNull(probe.handoff(1200L))
        assertFalse(probe.claim(1300L))
    }

    @Test fun actualSubmissionStillTransfersUncertainReplyDebt() {
        val probe = InitialLauncherProbe()
        probe.start(0L)
        assertTrue(probe.claim(0L))
        probe.onBusyNotSubmitted()
        assertTrue(probe.claim(80L))
        assertEquals(BleBusyDisposition.ORDINARY, action(busy = false))
        assertEquals(7500L, probe.handoff(100L))
        assertNull(probe.handoff(101L))
    }

    @Test fun observedReplyStillSettlesProbeWithoutDebt() {
        val probe = InitialLauncherProbe()
        probe.start(0L)
        assertTrue(probe.claim(0L))
        assertTrue(probe.observeBeforeHandoff(300L))
        assertNull(probe.handoff(350L))
    }
}
