package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class CompanionPresenceAdapterRecoveryTest {
    @Test fun oneTransportLossDoesNotInvalidateOtherTransport() {
        val w = CompanionPresenceAdapter.Watch(7, "AA:BB:CC:DD:EE:FF", 1)
        var current: CompanionPresenceAdapter.Watch? = w
        var check: (() -> Boolean)? = null
        val adapter = CompanionPresenceAdapter({ true }, { current },
            { CompanionPresenceAdapter.Association(7, w.address) }, { _, valid -> check = valid })
        adapter.onPresenceEvent(7, CompanionPresenceAdapter.Event.APPEARED, CompanionPresenceAdapter.Source.BLE)
        adapter.onPresenceEvent(7, CompanionPresenceAdapter.Event.APPEARED, CompanionPresenceAdapter.Source.CLASSIC)
        adapter.onPresenceEvent(7, CompanionPresenceAdapter.Event.DISAPPEARED, CompanionPresenceAdapter.Source.BLE)
        assertTrue(check!!.invoke())
        adapter.onPresenceEvent(7, CompanionPresenceAdapter.Event.DISAPPEARED, CompanionPresenceAdapter.Source.CLASSIC)
        assertFalse(check!!.invoke())
        adapter.onPresenceEvent(7, CompanionPresenceAdapter.Event.APPEARED, CompanionPresenceAdapter.Source.BLE)
        current = w.copy(revision = 2)
        assertFalse(check!!.invoke())
    }
    @Test fun mismatchCannotWakeAndRemovalFencesOldHint() {
        val w = CompanionPresenceAdapter.Watch(3, "AA:BB:CC:DD:EE:FF", 1)
        var check: (() -> Boolean)? = null
        val adapter = CompanionPresenceAdapter({ true }, { w },
            { CompanionPresenceAdapter.Association(3, w.address) }, { _, valid -> check = valid })
        adapter.onPresenceEvent(4, CompanionPresenceAdapter.Event.APPEARED)
        assertNull(check)
        adapter.onAssociation(3, "11:22:33:44:55:66", CompanionPresenceAdapter.Event.APPEARED)
        assertNull(check)
        adapter.onPresenceEvent(3, CompanionPresenceAdapter.Event.APPEARED)
        assertTrue(check!!.invoke())
        adapter.onPresenceEvent(3, CompanionPresenceAdapter.Event.REMOVED)
        assertFalse(check!!.invoke())
    }
    @Test fun busyOwnerReceivesLatestIndependentValidHintsAfterDelay() {
        data class Hint(val source: String, val value: Int, val valid: () -> Boolean)
        var bleValid = true
        var aclValid = true
        val inbox = RecoveryHintInbox<Hint>({ it.source }, { it.valid() })
        inbox.offer(Hint("ble", 1) { bleValid })
        inbox.offer(Hint("acl", 2) { aclValid })
        inbox.offer(Hint("ble", 3) { bleValid })
        aclValid = false
        assertEquals(listOf(3), inbox.drain().map { it.value })
        assertTrue(inbox.drain().isEmpty())
        inbox.offer(Hint("ble", 4) { bleValid })
        inbox.offer(Hint("acl", 5) { true })
        inbox.remove("acl")
        bleValid = false
        assertTrue(inbox.drain().isEmpty())
    }

    @Test fun advertisementFreshnessUsesObservationNotDeliveryTime() {
        assertTrue(recentRecoveryAdvertisement(100_000L, 100_000L))
        assertTrue(recentRecoveryAdvertisement(100_000L, 40_001L))
        assertFalse(recentRecoveryAdvertisement(100_000L, 40_000L))
        assertFalse(recentRecoveryAdvertisement(100_000L, 39_999L))
        assertFalse(recentRecoveryAdvertisement(100_000L, 100_001L))
        assertFalse(recentRecoveryAdvertisement(0L, -1L))
        data class Hint(val source: String, val valid: () -> Boolean)
        var now = 100_000L
        var lastSeen = 90_000L
        val inbox = RecoveryHintInbox<Hint>({ it.source }, { it.valid() })
        val ble = Hint("ble") { recentRecoveryAdvertisement(now, lastSeen) }
        val classic = Hint("acl") { true }
        inbox.offer(ble)
        inbox.offer(classic)
        now = 150_000L
        assertEquals(listOf("acl"), inbox.drain().map { it.source })
        now = 151_000L
        lastSeen = 150_000L
        inbox.offer(ble)
        assertEquals(listOf("ble"), inbox.drain().map { it.source })
    }

    @Test fun unboundServiceCannotKeepOldPresenceValid() {
        val w = CompanionPresenceAdapter.Watch(7, "AA:BB:CC:DD:EE:FF", 1)
        var check: (() -> Boolean)? = null
        val adapter = CompanionPresenceAdapter({ true }, { w },
            { CompanionPresenceAdapter.Association(7, w.address) }, { _, valid -> check = valid })
        adapter.onPresenceEvent(7, CompanionPresenceAdapter.Event.APPEARED, CompanionPresenceAdapter.Source.CLASSIC)
        val old = check!!
        assertTrue(old())
        adapter.reset()
        assertFalse(old())
        adapter.onPresenceEvent(7, CompanionPresenceAdapter.Event.APPEARED, CompanionPresenceAdapter.Source.BLE)
        assertTrue(check!!.invoke())
        assertFalse(old())
    }
}
