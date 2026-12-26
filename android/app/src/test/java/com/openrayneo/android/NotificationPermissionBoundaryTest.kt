// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NotificationPermissionBoundaryTest {
    private class Reader : NavigationNotificationReader {
        var onSnapshot: () -> Unit = {}
        var unbinds = 0
        override fun snapshot(): List<NavigationFeed.Entry> { onSnapshot(); return emptyList() }
        override fun unbind() { unbinds++ }
    }

    private class Env {
        var allowed = true
        var checks = 0
        var binds = 0
        var publishes = 0
        val tasks = mutableSetOf<Runnable>()
        val changes = mutableListOf<NotificationReadState>()
        val reader = Reader()
        val recovery = NotificationRecovery(
            authorized = { checks++; allowed },
            bind = { binds++ },
            resetBinding = {},
            schedule = { task, _ -> tasks.add(task) },
            cancel = { tasks.remove(it) },
            changed = { changes.add(it) },
            replace = { _, _ -> publishes++ },
            log = {},
        )
        fun connected() {
            recovery.connected(reader)
            assertEquals(NotificationReadPhase.CONNECTED, recovery.state.phase)
            assertTrue(recovery.owns(reader))
        }
        fun denied() {
            assertEquals(NotificationReadPhase.NOT_GRANTED, recovery.state.phase)
            assertTrue(tasks.isEmpty())
        }
    }

    @Test fun revokeBeforeListenerDisconnectRejectsPostedCallback() {
        val e = Env()
        e.connected()
        e.allowed = false
        assertFalse(e.recovery.owns(e.reader))
        e.denied()
        assertFalse(e.recovery.owns(e.reader))
        assertEquals(1, e.publishes)
    }

    @Test fun revokedCallbackBeforeHealthRefreshClearsOwnership() {
        val e = Env()
        e.connected()
        e.allowed = false
        assertFalse(e.recovery.owns(e.reader))
        e.denied()
        e.allowed = true
        assertFalse(e.recovery.owns(e.reader)) // no auto-revival of old reader
        e.recovery.refresh()
        assertEquals(1, e.binds)
        val newReader = Reader()
        e.recovery.connected(newReader)
        assertTrue(e.recovery.owns(newReader))
        assertFalse(e.recovery.owns(e.reader))
    }

    @Test fun permissionLostDuringInitialSnapshotDoesNotPublishReady() {
        val e = Env()
        e.reader.onSnapshot = { e.allowed = false }
        e.recovery.connected(e.reader)
        e.denied()
        assertEquals(0, e.publishes)
        assertFalse(e.recovery.owns(e.reader))
    }

    @Test fun permissionLostDuringRefreshSnapshotDoesNotPublishReady() {
        val e = Env()
        e.connected()
        e.reader.onSnapshot = { e.allowed = false }
        e.recovery.refresh()
        e.denied()
        assertEquals(1, e.publishes)
    }

    @Test fun staleReaderDoesNotCheckPermissionOrRetireCurrentOwner() {
        val e = Env()
        e.connected()
        val count = e.checks
        e.allowed = false
        assertFalse(e.recovery.owns(Reader()))
        assertEquals(count, e.checks)
        assertEquals(NotificationReadPhase.CONNECTED, e.recovery.state.phase)
        assertFalse(e.recovery.owns(e.reader))
        e.denied()
    }

    @Test fun validCallbackAndRefreshContinueWithoutRebind() {
        val e = Env()
        e.connected()
        assertTrue(e.recovery.owns(e.reader))
        e.recovery.refresh()
        assertTrue(e.recovery.owns(e.reader))
        assertEquals(2, e.publishes)
        assertEquals(0, e.binds)
        assertTrue(e.tasks.isEmpty())
    }

    @Test fun initiallyDeniedListenerNeverPublishesOrBinds() {
        val e = Env()
        e.allowed = false
        e.recovery.connected(e.reader)
        e.denied()
        assertFalse(e.recovery.owns(e.reader))
        assertEquals(0, e.publishes)
        assertEquals(0, e.binds)
    }

    @Test fun lateRevokedDisconnectDoesNotRebind() {
        val e = Env()
        e.connected()
        e.allowed = false
        e.recovery.owns(e.reader)
        e.recovery.disconnected(e.reader)
        e.denied()
        assertEquals(0, e.binds)
    }
}
