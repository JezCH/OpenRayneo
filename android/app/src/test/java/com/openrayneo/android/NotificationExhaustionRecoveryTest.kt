// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NotificationExhaustionRecoveryTest {
    private class Env {
        var now=10_000L
        var allowed=true
        var binds=0
        var resets=0
        val tasks=linkedMapOf<Runnable,Long>()
        val r=NotificationRecovery({allowed},{binds++},{resets++},
            {task,delay->tasks[task]=delay},{tasks.remove(it)}, {}, {_,_->}, {}, {now})
        fun next() {
            val entry=tasks.entries.first()
            val task=entry.key
            now+=entry.value
            tasks.remove(task)
            task.run()
        }
        fun exhaust() {
            r.refresh()
            while(tasks.isNotEmpty()) next()
            assertEquals(3,binds)
            assertEquals(NotificationReadPhase.FAILED,r.state.phase)
        }
    }
    @Test fun existingRefreshReopensBoundedBurstAfterCooldown() {
        val e=Env();e.exhaust(); val failedAt=e.now
        repeat(9){e.now+=30_000;e.r.refresh()}
        assertEquals(3,e.binds);assertTrue(e.tasks.isEmpty())
        e.now=failedAt+300_000;e.r.refresh()
        assertEquals(4,e.binds)
        assertEquals(NotificationReadPhase.CONNECTING,e.r.state.phase)
        while(e.tasks.isNotEmpty())e.next()
        assertEquals(6,e.binds)
        e.r.refresh();assertEquals(6,e.binds)
    }
    @Test fun revokedPermissionAfterCooldownNeverBinds() {
        val e=Env();e.exhaust();e.now+=300_000;e.allowed=false;e.r.refresh()
        assertEquals(3,e.binds);assertTrue(e.tasks.isEmpty())
        assertEquals(NotificationReadPhase.NOT_GRANTED,e.r.state.phase)
        e.allowed=true;e.r.refresh();assertEquals(4,e.binds)
    }
    @Test fun explicitManualRecoveryBypassesCooldown() {
        val e=Env();e.exhaust();e.r.refresh(manual=true)
        assertEquals(4,e.binds);assertEquals(NotificationReadPhase.CONNECTING,e.r.state.phase)
    }
    @Test fun lateHealthyReaderCancelsCooldownAndAvoidsRebinding() {
        val e=Env();e.exhaust()
        val reader=object:NavigationNotificationReader {
            override fun snapshot():List<NavigationFeed.Entry> = emptyList()
            override fun unbind() {}
        }
        e.r.connected(reader);e.now+=300_000;e.r.refresh()
        assertEquals(3,e.binds);assertTrue(e.r.owns(reader));assertTrue(e.tasks.isEmpty())
    }
    @Test fun noRefreshMeansNoNewTimerOrBindAfterExhaustion() {
        val e=Env();e.exhaust();e.now+=1_000_000
        assertEquals(3,e.binds);assertTrue(e.tasks.isEmpty())
    }
    @Test fun repeatedRefreshDoesNotOverlapPendingRetry() {
        val e=Env();e.exhaust();e.now+=300_000;e.r.refresh()
        repeat(20){e.r.refresh()}
        assertEquals(4,e.binds);assertEquals(1,e.tasks.size)
    }
}
