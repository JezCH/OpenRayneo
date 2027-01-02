// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class CompanionPresenceTerminalGapTest {
    private class Fixture {
        val watch = CompanionPresenceAdapter.Watch(7, "10:20:30:40:50:60", 1)
        var selection: CompanionPresenceAdapter.Watch? = watch
        var readFails = false
        val tickets = mutableListOf<() -> Boolean>()
        val adapter = CompanionPresenceAdapter({ true },
            { if (readFails) error("temporary store failure") else selection },
            { CompanionPresenceAdapter.Association(it.associationId, it.address) },
            { _, check -> tickets += check })
        fun appear(source: CompanionPresenceAdapter.Source = CompanionPresenceAdapter.Source.BLE) =
            adapter.onPresenceEvent(7, CompanionPresenceAdapter.Event.APPEARED, source)
        fun terminal(event: CompanionPresenceAdapter.Event = CompanionPresenceAdapter.Event.DISAPPEARED,
                     source: CompanionPresenceAdapter.Source = CompanionPresenceAdapter.Source.BLE,
                     id: Int = 7) = adapter.onPresenceEvent(id, event, source)
    }

    @Test fun disappearedWhileSelectionUnavailableCannotReviveOldTicket() {
        val f = Fixture()
        f.appear()
        val old = f.tickets.single()
        assertTrue(old())
        f.selection = null
        assertFalse(old())
        f.terminal()
        f.selection = f.watch
        assertFalse(old())
        f.appear()
        assertTrue(f.tickets.last()())
        assertFalse(old())
    }

    @Test fun removedWhileSelectionThrowsRetiresAllSources() {
        val f = Fixture()
        f.appear()
        f.appear(CompanionPresenceAdapter.Source.CLASSIC)
        val old = f.tickets.toList()
        f.readFails = true
        f.terminal(CompanionPresenceAdapter.Event.REMOVED)
        f.readFails = false
        assertTrue(old.none { it() })
        f.appear()
        assertTrue(f.tickets.last()())
        assertTrue(old.none { it() })
    }

    @Test fun legacyAddressTerminalWhileUnavailableAlsoRetiresEvidence() {
        val f = Fixture()
        f.adapter.onLegacyAddress(f.watch.address, CompanionPresenceAdapter.Event.APPEARED)
        val old = f.tickets.single()
        f.selection = null
        f.adapter.onLegacyAddress(f.watch.address, CompanionPresenceAdapter.Event.DISAPPEARED)
        f.selection = f.watch
        assertFalse(old())
    }

    @Test fun associationTerminalWhileUnavailableAlsoRetiresEvidence() {
        val f = Fixture()
        f.adapter.onAssociation(7, f.watch.address, CompanionPresenceAdapter.Event.APPEARED)
        val old = f.tickets.single()
        f.readFails = true
        f.adapter.onAssociation(7, f.watch.address, CompanionPresenceAdapter.Event.DISAPPEARED)
        f.readFails = false
        assertFalse(old())
    }

    @Test fun oneDisappearedSourceDoesNotDiscardIndependentLiveSource() {
        val f = Fixture()
        f.appear()
        f.appear(CompanionPresenceAdapter.Source.CLASSIC)
        f.selection = null
        f.terminal()
        f.selection = f.watch
        assertTrue(f.tickets.all { it() })
        f.terminal(source = CompanionPresenceAdapter.Source.CLASSIC)
        assertTrue(f.tickets.none { it() })
    }

    @Test fun unrelatedTerminalAndPositiveWhileUnavailableDoNotAdmitOrRetire() {
        val f = Fixture()
        f.appear()
        val old = f.tickets.single()
        f.selection = null
        f.terminal(id = 8)
        f.adapter.onLegacyAddress("20:20:30:40:50:60", CompanionPresenceAdapter.Event.REMOVED)
        f.appear(CompanionPresenceAdapter.Source.CLASSIC)
        assertEquals(1, f.tickets.size)
        f.selection = f.watch
        assertTrue(old())
        f.terminal()
        assertFalse(old())
    }

    @Test fun noPreviouslyAdmittedWatchCannotCreateTicketDuringGap() {
        val f = Fixture()
        f.selection = null
        f.appear()
        f.terminal(CompanionPresenceAdapter.Event.REMOVED)
        f.selection = f.watch
        assertTrue(f.tickets.isEmpty())
        f.appear()
        assertTrue(f.tickets.single()())
    }
}
