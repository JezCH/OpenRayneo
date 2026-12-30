// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NotificationDeliveryGateTest {
    private fun event(key: String = "a", uid: Int = 10, id: Int = 1, channel: String = "chat",
                      posted: Long = 100, text: String = "새 알림", packageName: String? = null) =
        NotificationDeliveryGate.Event(key, uid, id, channel, posted, NotificationDeliveryGate.digest(text), packageName)

    @Test fun idleAndCurrentPassiveCaptureAllowNotificationsButInteractiveOrStoppingDoesNot() {
        for (running in listOf(false, true)) for (stopping in listOf(false, true))
            for (passive in listOf(false, true)) {
                val expected = when {
                    stopping -> false
                    !running -> true
                    else -> passive
                }
                assertEquals("running=$running stopping=$stopping passive=$passive", expected,
                    NotificationDeliveryGate.captureAllows(running, stopping, passive))
            }
    }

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
        assertFalse(gate.deliverIfNew(event(), 63000) { error("late callback after removal") })
        gate.reset(keepRecent = true)
        assertFalse(gate.deliverIfNew(event(), 63000) { error("late callback after reconnect") })
        assertTrue(gate.deliverIfNew(event(posted = 101), 63000) { true })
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

    @Test fun stockPackageUpdatesAreSuppressedForSameActiveInstanceOnly() {
        for (pkg in listOf("com.mi.car.mobile", "com.android.providers.downloads", "com.xiaomi.market")) {
            val gate = NotificationDeliveryGate()
            assertTrue(gate.deliverIfNew(event(packageName = pkg), 0) { true })
            assertFalse(gate.deliverIfNew(event(packageName = pkg, posted = 101, text = "50%"), 3000) { error("same active instance") })
            assertFalse(gate.deliverIfNew(event(packageName = pkg, posted = 102, text = "90%"), 3599999) { error("within stock window") })
            assertTrue(gate.deliverIfNew(event(packageName = pkg, posted = 103), 3600000) { true })
        }
    }

    @Test fun stockRuleDoesNotSuppressNewInstancesOrOrdinaryApps() {
        val gate = NotificationDeliveryGate()
        val pkg = "com.android.providers.downloads"
        assertTrue(gate.deliverIfNew(event(packageName = pkg), 0) { true })
        assertTrue(gate.deliverIfNew(event(packageName = pkg, id = 2), 3000) { true })
        assertTrue(gate.deliverIfNew(event(packageName = pkg, key = "b"), 6000) { true })
        assertTrue(gate.deliverIfNew(event(packageName = "com.example.chat"), 9000) { true })
        assertTrue(gate.deliverIfNew(event(packageName = "com.example.chat", posted = 101), 12000) { true })
    }

    @Test fun stockRuleRemovalAndFailedHandoffDoNotSuppressNewDelivery() {
        val gate = NotificationDeliveryGate()
        val pkg = "com.xiaomi.market"
        assertFalse(gate.deliverIfNew(event(packageName = pkg), 0) { false })
        assertTrue(gate.deliverIfNew(event(packageName = pkg, posted = 101), 1) { true })
        gate.removed("a")
        assertFalse(gate.deliverIfNew(event(packageName = pkg, posted = 101), 3001) { error("removed exact callback") })
        assertTrue(gate.deliverIfNew(event(packageName = pkg, posted = 102), 3001) { true })
        gate.reset(keepRecent = true)
        assertFalse(gate.deliverIfNew(event(packageName = pkg, posted = 102), 3002) { error("reconnected exact callback") })
        assertTrue(gate.deliverIfNew(event(packageName = pkg, posted = 104), 3002) { true })
        gate.reset()
        assertTrue(gate.deliverIfNew(event(packageName = pkg, posted = 103), 3001) { true })
    }
}
