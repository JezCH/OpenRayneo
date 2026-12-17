// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Test
import org.junit.Assert.*

/**
 * 05 · 2026-12-05 v2014 device log (C): a wake that a gate refused kept the local claim,
 * so a missing peer type-8 held every feature that requires `!nativeActive`. These tests
 * fix one declared outcome per wake and the rule that only an unowned wake is released.
 * They are not device behaviour: a real missing type-8 is still an observation the
 * firmware has to make.
 */
class NativeWakeOwnershipTest {
    private fun ledger(start: Long = 2_000L, defer: Long = 8_000L) = NativeWakeOwnership(start, defer)

    @Test fun everyWakeGetsAGenerationAndTheNewestWins() {
        val owned = ledger()
        assertEquals(1L, owned.arrive("w1", 1_000L))
        assertEquals(1L, owned.arrive("w1", 1_100L)) // the same turn announced again
        assertEquals(2L, owned.arrive("w2", 1_200L))
        // A wake that never started capture is superseded, not left as a second claim.
        val line = owned.line(1_300L)
        assertTrue(line, line.contains("wake=2 state=waiting outcome=none reason=none"))
        assertNull(owned.current()?.takeIf { it == "w1" })
    }

    @Test fun aRefusedWakeIsReleasedAndTheSameRefusalIsNotRepeated() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        assertTrue("a gate that refused must release the claim", owned.reject("w1", "page-in-use", 1_100L))
        assertFalse(owned.reject("w1", "page-in-use", 1_200L))
        val line = owned.line(1_300L)
        assertTrue(line, line.contains("state=closed outcome=rejected reason=page-in-use"))
        assertFalse("a released wake owns nothing", owned.owns("w1"))
        assertNull("a released wake is not a current claim", owned.current())
    }

    @Test fun aRunningCaptureIsNeverClosedByALateGate() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        assertTrue(owned.capture("w1", 1_050L))
        assertTrue(owned.owns("w1"))
        // Captions starting mid-answer must not retire the page that is already answering.
        assertFalse(owned.reject("w1", "caption-active", 1_100L))
        assertTrue(owned.owns("w1"))
        val line = owned.line(1_200L)
        assertTrue(line, line.contains("state=capturing outcome=accepted"))
    }

    @Test fun aDelayedCaptureCannotTakeAnotherTurnsPlace() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        owned.arrive("w2", 1_100L)
        // The start prepared for w1 reaches capture after w2 arrived.
        assertFalse("a superseded wake must not capture", owned.capture("w1", 1_200L))
        assertFalse(owned.owns("w1"))
        assertTrue("the current wake is untouched", owned.capture("w2", 1_250L))
        assertTrue(owned.owns("w2"))
    }

    @Test fun aWakeWaitingForOurOwnFlushStartsWhenTheFlushEnds() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        assertTrue(owned.defer("w1", "record-saving", 1_010L, 5_000L))
        assertEquals("w1", owned.deferred(2_000L))
        assertEquals("record-saving", owned.deferredReason(2_000L))
        assertNull("a flow that does not own the blocker must not resume it", owned.deferred(6_000L))
        assertFalse("a deferred wake is not an owned capture yet", owned.owns("w1"))
        assertTrue(owned.capture("w1", 2_500L))
        assertTrue(owned.owns("w1"))
        // Once capturing, the deferred retry has nothing left to do.
        assertNull(owned.deferred(2_600L))
    }

    @Test fun aDeferredWakePastItsDeadlineIsExpiredAndReported() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        owned.defer("w1", "record-saving", 1_010L, 5_000L)
        assertNull(owned.expire(4_999L))
        assertEquals("w1", owned.expire(5_000L))
        val line = owned.line(5_100L)
        assertTrue(line, line.contains("state=closed outcome=expired reason=waited-too-long"))
        assertNull("an expired wake is released", owned.current())
    }

    @Test fun aWakeThatNeverStartedCannotWaitForever() {
        val owned = ledger(start = 2_000L)
        owned.arrive("w1", 1_000L)
        assertNull(owned.expire(2_999L))
        assertEquals("w1", owned.expire(3_000L))
        assertTrue(owned.line(3_100L).contains("outcome=expired reason=never-started"))
    }

    @Test fun openingHasABoundAndCannotReviveExpiredWake() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        assertTrue(owned.beginOpening("w1", 1_100L))
        assertEquals("capture-opening", owned.deferredReason(1_100L))
        assertFalse(owned.open("w1", 9_100L))
        assertFalse(owned.capture("w1", 9_100L))
        assertFalse(owned.defer("w1", "late", 9_100L))
        assertEquals("w1", owned.expire(9_100L))
        assertFalse(owned.beginOpening("w1", 9_101L))
    }

    @Test fun openingDoesNotExtendExistingHandoffDeadline() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        assertTrue(owned.defer("w1", "record-saving", 1_100L, 5_000L))
        assertTrue(owned.beginOpening("w1", 4_000L))
        assertFalse(owned.capture("w1", 5_000L))
        assertEquals("w1", owned.expire(5_000L))
        owned.arrive("w2", 6_000L)
        assertTrue(owned.beginOpening("w2", 6_010L))
        assertTrue(owned.capture("w2", 6_100L))
    }

    @Test fun matchingCloseCanResumeCurrentWakeBeforeItsDeadlineNotAfter() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        assertTrue(owned.defer("w1", "page-in-use", 1_010L, 4_000L))
        assertEquals("w1", owned.deferredForLocalDrain(3_999L))
        assertNull(owned.deferredForLocalDrain(4_000L))
        assertEquals("w1", owned.expire(4_000L))
        assertNull(owned.deferredForLocalDrain(4_001L))
    }

    @Test fun genericResumeCannotReplayOpeningOrDedicatedHandoffs() {
        for (reason in listOf("capture-opening", "navigation-handoff", "always-on-handoff", "unknown")) {
            val owned = ledger()
            owned.arrive("w1", 1_000L)
            assertTrue(owned.defer("w1", reason, 1_010L, 4_000L))
            assertEquals("w1", owned.deferred(2_000L))
            assertNull(reason, owned.deferredForLocalDrain(2_000L))
        }
    }

    @Test fun genericResumeHonorsNewestWakeAndCaptureOpeningBoundary() {
        val owned = ledger()
        owned.arrive("old", 1_000L)
        owned.defer("old", "page-in-use", 1_010L, 4_000L)
        owned.arrive("new", 1_500L)
        assertNull(owned.deferredForLocalDrain(1_600L))
        assertTrue(owned.defer("new", "record-saving", 1_610L, 5_000L))
        assertEquals("new", owned.deferredForLocalDrain(1_700L))
        assertTrue(owned.beginOpening("new", 1_701L))
        assertNull(owned.deferredForLocalDrain(1_702L))
        assertTrue(owned.reject("new", "capture-opening-ended", 1_703L))
        assertFalse(owned.capture("new", 1_704L))
        assertNull(owned.deferredForLocalDrain(1_705L))
    }

    @Test fun aCapturingWakeIsNotExpiredByTime() {
        // Recognition and page deadlines own that decision; this ledger only releases
        // claims that were never used.
        val owned = ledger(start = 100L)
        owned.arrive("w1", 1_000L)
        owned.capture("w1", 1_010L)
        assertNull(owned.expire(600_000L))
        assertTrue(owned.owns("w1"))
    }

    @Test fun aPeerExitReportsWhetherAClaimWasLeftAndKeepsAnAcceptedWakeAccepted() {
        val unused = ledger()
        unused.arrive("w1", 1_000L)
        assertTrue("an unowned wake leaves a claim to drop", unused.peerExit())
        assertTrue(unused.line(1_100L).contains("outcome=peer-exit reason=peer-type-8"))

        val used = ledger()
        used.arrive("w1", 1_000L)
        used.capture("w1", 1_010L)
        assertFalse("a captured wake has nothing local left to drop", used.peerExit())
        assertTrue("the wake was accepted; how it ended is the reason", used.line(9_000L).contains("outcome=accepted reason=peer-type-8"))
    }

    @Test fun aNewLinkCannotInheritAnOldClaim() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        assertTrue(owned.linkChanged())
        assertTrue(owned.line(1_100L).contains("outcome=peer-exit reason=link-changed"))
        assertFalse("nothing is left to release twice", owned.linkChanged())
    }

    @Test fun anUnknownWakeIsAdoptedInsteadOfBlockingTheFirstWakeAfterRestart() {
        val owned = ledger()
        assertTrue(owned.capture("w-restart", 1_000L))
        assertTrue(owned.owns("w-restart"))
        assertEquals(1L, owned.generationValue())
    }

    @Test fun theDiagnosticLineUsesOnlyClosedVocabulary() {
        val owned = ledger()
        owned.arrive("w1", 1_000L)
        owned.defer("w1", "record-saving", 1_000L, 4_000L)
        val line = owned.line(2_000L)
        // No wake text, address, or free-form sentence: counts and closed tokens only.
        assertTrue(line, line.matches(Regex("wake=1 state=deferred outcome=none reason=record-saving age=1000ms left=2000ms")))
        assertFalse("the wake id must not leak into evidence", line.contains("w1"))
    }
}
