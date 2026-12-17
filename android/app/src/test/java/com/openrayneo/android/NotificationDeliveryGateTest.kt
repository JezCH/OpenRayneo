// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NotificationDeliveryGateTest {
    private fun event(key: String = "a", uid: Int = 10, id: Int = 1, channel: String = "chat",
                      posted: Long = 100, text: String = "새 알림") =
        NotificationDeliveryGate.Event(key, uid, id, channel, posted, NotificationDeliveryGate.digest(text))

    @Test fun newPostWithSameTextIsNotAnOldCallback() {
        val gate = NotificationDeliveryGate()
        assertTrue(gate.deliverIfNew(event(), 0) { true })
        assertFalse(gate.deliverIfNew(event(), 4000) { error("duplicate") })
        assertTrue(gate.deliverIfNew(event(posted = 101), 4000) { true })
        assertFalse(gate.deliverIfNew(event(), 8000) { error("old callback") })
    }

    @Test fun distinctKeysAndChannelsStayDistinct() {
        val gate = NotificationDeliveryGate()
        assertTrue(gate.deliverIfNew(event(), 0) { true })
        assertTrue(gate.deliverIfNew(event(key = "b"), 3000) { true })
        assertTrue(gate.deliverIfNew(event(channel = "other"), 6000) { true })
    }

    @Test fun failedHandoffDoesNotConsumeCooldownOrMarkDelivered() {
        val gate = NotificationDeliveryGate()
        assertFalse(gate.deliverIfNew(event(), 0) { false })
        assertTrue(gate.deliverIfNew(event(), 1) { true })
        assertFalse(gate.deliverIfNew(event(posted = 101), 3000) { error("cooldown") })
        assertTrue(gate.deliverIfNew(event(posted = 101), 3001) { true })
    }

    @Test fun exactEventWindowRemovalAndResetRemainBounded() {
        val gate = NotificationDeliveryGate()
        assertTrue(gate.deliverIfNew(event(), 0) { true })
        assertFalse(gate.deliverIfNew(event(), 59999) { error("duplicate") })
        assertTrue(gate.deliverIfNew(event(), 60000) { true })
        gate.removed("a")
        assertTrue(gate.deliverIfNew(event(), 63000) { true })
        gate.reset()
        assertTrue(gate.deliverIfNew(event(), 63000) { true })
    }

    @Test fun changedPreviewAndOldDuplicateAreDistinguishedWithoutStringHashCollisions() {
        val gate = NotificationDeliveryGate()
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertNotEquals(NotificationDeliveryGate.digest("Aa"), NotificationDeliveryGate.digest("BB"))
        assertTrue(gate.deliverIfNew(event(text = "Aa"), 0) { true })
        assertTrue(gate.deliverIfNew(event(text = "BB"), 3000) { true })
        assertFalse(gate.deliverIfNew(event(text = "Aa"), 6000) { error("duplicate") })
    }
}
