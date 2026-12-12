// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A03: a stock menu start that arrives before the link is FULL and the microphone flag has been
 * read is held for a bounded window and admitted exactly once, or ends in a refusal that names
 * the fact that never came. These are the edge cases the earlier fixed 1.5 s drop got wrong.
 */
class EarlyNativeMenuHoldTest {
    private fun request(sid: String = "s-1", protocol: Int = 0x13, at: Long = 0L, epoch: Long = 1L) =
        EarlyMenuRequest(protocol, sid, "SPP", epoch, at)

    private fun facts(now: Long, mic: Boolean?, full: Boolean = false, live: Boolean = true,
                      busy: Boolean = false, epoch: Long = 1L, settled: Boolean = false) =
        EarlyMenuFacts(epoch = epoch, live = live, linkFull = full, mic = mic, busy = busy,
            initializationSettled = settled, now = now)

    private fun hold(queue: EarlyNativeMenuQueue, request: EarlyMenuRequest) {
        queue.linkChanged(request.epoch)
        assertTrue(queue.offer(request) is EarlyMenuStep.Hold)
    }

    @Test fun earlyRequestBeforeReadyIsHeldAndNeverAnswered() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        val step = queue.step(facts(now = 500L, mic = null))
        assertTrue(step is EarlyMenuStep.Hold)
        // The same request is still the one held: nothing was answered on its behalf.
        assertEquals("s-1", queue.current()?.sid)
    }

    @Test fun delayedReadinessAdmitsExactlyOnce() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        // Link becomes FULL at 3 s but the microphone flag has not been read yet.
        assertTrue(queue.step(facts(now = 3_000L, mic = null, full = true)) is EarlyMenuStep.Hold)
        // The settings reply lands at 8 s: the later of the two facts decides.
        val admit = queue.step(facts(now = 8_000L, mic = true, full = true))
        assertTrue(admit is EarlyMenuStep.Admit)
        assertEquals("s-1", (admit as EarlyMenuStep.Admit).request.sid)
        // No duplicate delivery, however many readiness events follow.
        assertTrue(queue.step(facts(now = 8_100L, mic = true, full = true)) is EarlyMenuStep.Idle)
        assertTrue(queue.step(facts(now = 9_000L, mic = true, full = true)) is EarlyMenuStep.Idle)
    }

    @Test fun microphoneReportedBeforeLinkFullWaitsForFull() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        // BLE may report settings while the SPP link is still CONNECTING.
        assertTrue(queue.step(facts(now = 1_000L, mic = true, full = false)) is EarlyMenuStep.Hold)
        assertTrue(queue.step(facts(now = 2_000L, mic = true, full = true)) is EarlyMenuStep.Admit)
    }

    @Test fun retransmissionKeepsTheOriginalWindow() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        // A retransmission at 12 s must not buy another full window.
        val again = queue.offer(request(at = 12_000L))
        assertTrue(again is EarlyMenuStep.Hold)
        assertEquals(0L, (again as EarlyMenuStep.Hold).request.receivedAt)
        val edge = EarlyNativeMenuQueue.HOLD_WINDOW_MS
        assertTrue(queue.step(facts(now = edge - 1, mic = null, full = true)) is EarlyMenuStep.Hold)
        val expired = queue.step(facts(now = edge, mic = null, full = true))
        assertTrue(expired is EarlyMenuStep.Refuse)
        assertEquals(EarlyMenuRefusal.MIC_UNREPORTED, (expired as EarlyMenuStep.Refuse).reason)
    }

    @Test fun reportedOffMicrophoneIsRefusedAndNeverAdmitted() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        val refused = queue.step(facts(now = 2_000L, mic = false, full = true))
        assertTrue(refused is EarlyMenuStep.Refuse)
        assertEquals(EarlyMenuRefusal.MIC_DISABLED, (refused as EarlyMenuStep.Refuse).reason)
        assertNull(queue.current())
        // A later report cannot revive a request that was already refused.
        assertTrue(queue.step(facts(now = 3_000L, mic = true, full = true)) is EarlyMenuStep.Idle)
    }

    @Test fun neverReportedMicrophoneEndsAtTheWindowWithItsOwnReason() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        val edge = EarlyNativeMenuQueue.HOLD_WINDOW_MS
        assertTrue(queue.step(facts(now = edge - 1, mic = null, full = true)) is EarlyMenuStep.Hold)
        val expired = queue.step(facts(now = edge, mic = null, full = true))
        assertTrue(expired is EarlyMenuStep.Refuse)
        assertEquals(EarlyMenuRefusal.MIC_UNREPORTED, (expired as EarlyMenuStep.Refuse).reason)
    }

    @Test fun aSettledReadWithoutTheFlagRefusesWithoutWaitingForTheWindow() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        // Initialization has finished (successfully or not) and still no microphone flag: the
        // request must not sit until the backstop, because nothing else is in flight.
        val refused = queue.step(facts(now = 2_000L, mic = null, full = true, settled = true))
        assertTrue(refused is EarlyMenuStep.Refuse)
        assertEquals(EarlyMenuRefusal.MIC_UNREPORTED, (refused as EarlyMenuStep.Refuse).reason)
    }

    @Test fun linkThatNeverBecomesFullEndsAsLinkNotReady() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        assertTrue(queue.step(facts(now = 5_000L, mic = true, full = false)) is EarlyMenuStep.Hold)
        val expired = queue.step(facts(now = EarlyNativeMenuQueue.HOLD_WINDOW_MS, mic = true, full = false))
        assertTrue(expired is EarlyMenuStep.Refuse)
        assertEquals(EarlyMenuRefusal.LINK_NOT_READY, (expired as EarlyMenuStep.Refuse).reason)
    }

    @Test fun anotherFeatureTakingTheGlassesRefusesInsteadOfStarting() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        val refused = queue.step(facts(now = 4_000L, mic = true, full = true, busy = true))
        assertTrue(refused is EarlyMenuStep.Refuse)
        assertEquals(EarlyMenuRefusal.SESSION_ACTIVE, (refused as EarlyMenuStep.Refuse).reason)
        assertTrue(queue.step(facts(now = 5_000L, mic = true, full = true)) is EarlyMenuStep.Idle)
    }

    @Test fun disconnectDropsTheHeldRequestAndNeverAdmitsItLater() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        val refused = queue.step(facts(now = 2_000L, mic = true, full = true, live = false))
        assertTrue(refused is EarlyMenuStep.Refuse)
        assertEquals(EarlyMenuRefusal.LINK_NOT_READY, (refused as EarlyMenuStep.Refuse).reason)
        assertTrue(queue.step(facts(now = 3_000L, mic = true, full = true)) is EarlyMenuStep.Idle)
    }

    @Test fun newConnectionEpochInvalidatesTheOldRequest() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L, epoch = 1L))
        assertEquals("s-1", queue.linkChanged(2L)?.sid)
        assertNull(queue.current())
        // Readiness from the new connection must never admit the old SID.
        assertTrue(queue.step(facts(now = 2_000L, mic = true, full = true, epoch = 2L)) is EarlyMenuStep.Idle)
    }

    @Test fun staleEpochInTheSameQueueIsRefusedWithoutDispatch() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L, epoch = 1L))
        val refused = queue.step(facts(now = 500L, mic = true, full = true, epoch = 2L))
        assertTrue(refused is EarlyMenuStep.Refuse)
        assertEquals(EarlyMenuRefusal.STALE_EPOCH, (refused as EarlyMenuStep.Refuse).reason)
    }

    @Test fun aNewStartReplacesTheHeldOneAndTheOldSidIsNeverAdmitted() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(sid = "s-1", at = 0L))
        val second = queue.offer(request(sid = "s-2", at = 1_000L))
        assertTrue(second is EarlyMenuStep.Hold)
        assertEquals("s-2", (second as EarlyMenuStep.Hold).request.sid)
        val late = request(sid = "s-1", at = 1_500L)
        assertEquals(EarlyMenuRefusal.SUPERSEDED, queue.refusalFor(late))
        assertEquals(EarlyMenuRefusal.SUPERSEDED, (queue.offer(late) as EarlyMenuStep.Refuse).reason)
        assertEquals("s-2", queue.current()?.sid)
        assertEquals(1_000L, queue.current()?.receivedAt)
        val admit = queue.step(facts(now = 2_000L, mic = true, full = true))
        assertTrue(admit is EarlyMenuStep.Admit)
        assertEquals("s-2", (admit as EarlyMenuStep.Admit).request.sid)
        assertNull(queue.current())
        assertEquals(EarlyMenuRefusal.SUPERSEDED, queue.refusalFor(late))
        queue.linkChanged(2L)
        assertNull(queue.refusalFor(request(sid = "s-1", epoch = 2L)))
        assertTrue(queue.offer(request(sid = "s-1", epoch = 2L)) is EarlyMenuStep.Hold)
    }

    @Test fun peerCancelBeforeReadinessLeavesNothingToAdmit() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        assertEquals("s-1", queue.cancel()?.sid)
        assertTrue(queue.step(facts(now = 1_000L, mic = true, full = true)) is EarlyMenuStep.Idle)
        // clearEarlyNativeMenu also runs when a newer start bypasses the hold queue.
        // Both direct-ready and deferred retransmissions of the retired SID must refuse.
        val late = request(at = 1_500L)
        assertEquals(EarlyMenuRefusal.CANCELLED, queue.refusalFor(late))
        assertEquals(EarlyMenuRefusal.CANCELLED, (queue.offer(late) as EarlyMenuStep.Refuse).reason)
        assertTrue(queue.step(facts(now = 20_000L, mic = true, full = true)) is EarlyMenuStep.Idle)
        assertTrue(queue.offer(request(sid = "new", at = 20_100L)) is EarlyMenuStep.Hold)
        assertTrue(queue.step(facts(now = 20_200L, mic = true, full = true)) is EarlyMenuStep.Admit)
        queue.linkChanged(2L)
        assertNull(queue.refusalFor(request(epoch = 2L)))
        assertTrue(queue.offer(request(epoch = 2L)) is EarlyMenuStep.Hold)
    }

    @Test fun aRefusedSidIsAnsweredAtOnceWhenThePeerRepeatsIt() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        val first = queue.step(facts(now = 1_000L, mic = false, full = true))
        assertEquals(EarlyMenuRefusal.MIC_DISABLED, (first as EarlyMenuStep.Refuse).reason)
        // The same start must not be held for another window, and must not be admitted
        // just because the microphone was turned on afterwards.
        val repeat = queue.offer(request(at = 2_000L))
        assertTrue(repeat is EarlyMenuStep.Refuse)
        assertEquals(EarlyMenuRefusal.MIC_DISABLED, (repeat as EarlyMenuStep.Refuse).reason)
        assertNull(queue.current())
        // A new connection may ask again.
        queue.linkChanged(2L)
        assertTrue(queue.offer(request(at = 3_000L, epoch = 2L)) is EarlyMenuStep.Hold)
    }

    @Test fun holdIsBoundedSoARequestCannotHangForever() {
        val queue = EarlyNativeMenuQueue()
        hold(queue, request(at = 0L))
        var step: EarlyMenuStep = queue.step(facts(now = 0L, mic = null, full = false))
        var elapsed = 0L
        while (step is EarlyMenuStep.Hold && elapsed < 60_000L) {
            elapsed += 250L
            step = queue.step(facts(now = elapsed, mic = null, full = false))
        }
        assertTrue(step is EarlyMenuStep.Refuse)
        assertTrue(elapsed <= EarlyNativeMenuQueue.HOLD_WINDOW_MS)
        assertEquals(EarlyNativeMenuQueue.HOLD_WINDOW_MS, queue.holdWindowMs)
        // The window is longer than the two-transport settings read it waits on (6 s + 6 s).
        assertTrue(queue.holdWindowMs > 12_000L)
    }

    @Test fun microphoneLabelsDistinguishOffFromUnread() {
        assertNotEquals(nativeMenuMicLabel(false), nativeMenuMicLabel(null))
        assertTrue(nativeMenuMicLabel(false).contains("꺼져"))
        assertTrue(nativeMenuMicLabel(null).contains("미확인"))
        assertEquals("", nativeMenuMicLabel(true))
    }

    @Test fun everyRefusalHasItsOwnWording() {
        val labels = EarlyMenuRefusal.values().map(::earlyMenuRefusalLabel)
        assertEquals(labels.size, labels.toSet().size)
        assertTrue(labels.none { it.isBlank() })
    }
}
