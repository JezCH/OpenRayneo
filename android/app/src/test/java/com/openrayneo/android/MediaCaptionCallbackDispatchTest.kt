// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Assert.*
import org.junit.Test

/** Pins the main-queue ordering contract of media caption callbacks: display-only
 * partials coalesce into one slot, but finals/translation evidence ("ordered")
 * are barriers that later partials can never overtake. No Android types used. */
class MediaCaptionCallbackDispatchTest {
    private class Rig {
        var now = 0L
        val queue = ArrayDeque<() -> Unit>()
        val ran = mutableListOf<String>()
        val dispatch = MediaCaptionCallbackDispatch({ queue.addLast(it) }, { now })
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst()() }
    }

    @Test fun aBurstOfPartialsPostsOneSlotAndRunsOnlyTheNewest() {
        val r = Rig()
        r.dispatch.partial { r.ran += "p1" }
        r.dispatch.partial { r.ran += "p2" }
        r.dispatch.partial { r.ran += "p3" }
        assertEquals(1, r.queue.size)
        r.drain()
        assertEquals(listOf("p3"), r.ran)
        assertTrue(r.dispatch.timing().endsWith("중간병합=2"))
    }

    @Test fun aPartialAfterTheSlotRanStartsANewSlot() {
        val r = Rig()
        r.dispatch.partial { r.ran += "a" }
        r.drain()
        r.dispatch.partial { r.ran += "b" }
        assertEquals(1, r.queue.size)
        r.drain()
        assertEquals(listOf("a", "b"), r.ran)
        assertTrue(r.dispatch.timing().endsWith("중간병합=0"))
    }

    @Test fun orderedActionsAreNeverCoalescedAndKeepOrder() {
        val r = Rig()
        r.dispatch.ordered { r.ran += "f1" }
        r.dispatch.ordered { r.ran += "f2" }
        assertEquals(2, r.queue.size)
        r.drain()
        assertEquals(listOf("f1", "f2"), r.ran)
    }

    @Test fun aBarrierSealsThePrecedingPartialSoLaterWordsCannotOvertakeIt() {
        val r = Rig()
        r.dispatch.partial { r.ran += "partial-before" }
        r.dispatch.ordered { r.ran += "final" }
        r.dispatch.partial { r.ran += "partial-after" }
        // The post-barrier partial must open its own slot, not rewrite the sealed one.
        assertEquals(3, r.queue.size)
        r.drain()
        assertEquals(listOf("partial-before", "final", "partial-after"), r.ran)
    }

    @Test fun waitTimingTracksLastAndPeakInMilliseconds() {
        val r = Rig()
        r.now = 1_000_000_000L
        r.dispatch.ordered { }
        r.now += 30_000_000L
        r.drain()
        r.now += 5_000_000_000L
        r.dispatch.ordered { }
        r.now += 10_000_000L
        r.drain()
        assertEquals(" · main 콜백 대기=10ms 최대=30ms 중간병합=0", r.dispatch.timing())
    }

    @Test fun aBackwardsClockNeverReportsNegativeWait() {
        val r = Rig()
        r.now = 5_000_000_000L
        r.dispatch.ordered { }
        r.now = 1_000_000_000L
        r.drain()
        assertEquals(" · main 콜백 대기=0ms 최대=0ms 중간병합=0", r.dispatch.timing())
    }
}
