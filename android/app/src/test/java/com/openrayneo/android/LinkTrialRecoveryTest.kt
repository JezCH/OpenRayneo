// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class LinkTrialRecoveryTest {
    @Test fun initialRetryDoesNotConsumeFirstEstablishedLinkRecovery() {
        val budget = SppRecoveryBudget()
        // User trace: initial RFCOMM IOException, second attempt succeeds,
        // actual data for 56.509s, then a read exception.
        assertTrue(budget.take(false, true, 0))
        budget.connected()
        assertTrue(budget.take(true, true, 56_509))
        assertTrue(budget.initialUsed)
        assertTrue(budget.liveUsed)
        // Failed replacement socket must fall back instead of retrying forever.
        assertFalse(budget.take(false, true, 0))
    }

    @Test fun repeatedUnstableLiveFailuresAreBoundedButStableLinkRearms() {
        val budget = SppRecoveryBudget()
        budget.connected()
        assertTrue(budget.take(true, true, 100))
        budget.connected()
        assertFalse(budget.take(true, true, 59_999))
        assertTrue(budget.take(true, true, 60_000))
        assertFalse(budget.take(false, true, 0))
        budget.reset()
        assertTrue(budget.take(false, true, 0))
        assertFalse(budget.take(false, true, 0))
        budget.reset()
        assertFalse(budget.take(false, false, 0))
    }

    @Test fun fourConditionsAndRepeatedStartPreserveOtherBaselines() {
        val journal = LinkTrialJournal()
        val conditions = listOf("official-only", "own-only", "coexistence-observed", "reset-own-only")
        conditions.forEachIndexed { index, condition ->
            journal.begin(condition, index * 100L + 1, "fixture")
            journal.begin(condition, index * 100L + 2, "repeated tap")
            journal.end(index * 100L + 3)
        }
        assertEquals(4, journal.json().length())
        assertTrue(conditions.all { journal.export().contains("condition=$it") })
        journal.begin("own-only", 500, "new comparison")
        assertEquals(4, journal.json().length())
        assertEquals("own-only", journal.activeCondition)
        assertEquals("own-only", LinkTrialJournal(journal.json()).activeCondition)
        assertTrue(runCatching { journal.begin("reset-own-only", 501, "unexpected switch") }.isFailure)
        assertEquals("own-only", journal.activeCondition)
        assertTrue(conditions.all { journal.export().contains("condition=$it") })
    }

    @Test fun lowPriorityStreamingCannotEvictLaterObservationOrGate() {
        val journal = LinkTrialJournal()
        journal.begin("own-only", 1, "fixture")
        repeat(60) { journal.add(it + 2L, "display", "initial=$it", "fixture", false) }
        repeat(120) { journal.add(it + 62L, "link-user-observation", "event=test-caption index=$it", "fixture", false) }
        journal.add(500, "display", "later low-priority", "fixture", false)
        val rows = journal.json().getJSONObject(0).getJSONArray("rows")
        assertEquals(180, rows.length())
        assertFalse(journal.export().contains("later low-priority"))
        assertTrue(journal.export().contains("index=0"))
        assertTrue(journal.export().contains("index=119"))
        assertTrue(journal.export().contains("omitted=1"))
    }
}
