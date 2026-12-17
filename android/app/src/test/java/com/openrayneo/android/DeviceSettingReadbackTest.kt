// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceSettingReadbackTest {
    private fun privacy(mic: Int = 1, led: Int = 4) = JSONObject()
        .put("mic_switch", mic).put("led_light", led).put("led_auto_light", 0).put("log_switch", 1)

    @Test fun partialGroupCannotConfirmPreviouslyCachedFields() {
        assertNull(settingIntsMatch(JSONObject().put("height", 3), mapOf("height" to 3, "distance" to 2)))
        assertNull(settingIntsMatch(JSONObject().put("height", 3).put("distance", "2"), mapOf("height" to 3, "distance" to 2)))
        assertNull(settingIntsMatch(JSONObject().put("height", 3).put("distance", 2.5), mapOf("height" to 3, "distance" to 2)))
        assertEquals(true, settingIntsMatch(JSONObject().put("height", 3).put("distance", 2), mapOf("height" to 3, "distance" to 2)))
        assertEquals(false, settingIntsMatch(JSONObject().put("height", 3).put("distance", 1), mapOf("height" to 3, "distance" to 2)))
    }

    @Test fun privacyWritePreservesFreshUntouchedValuesAndNumericLed() {
        val fresh = checkNotNull(PrivacyWireSnapshot.read(privacy(mic = 0, led = 4)))
        val target = fresh.updated(mapOf("log_switch" to false), null)
        assertFalse(target.mic)
        assertEquals(4, target.led)
        assertEquals(4, target.json().getInt("led_light"))
        assertEquals(0, target.json().getInt("mic_switch"))
        assertEquals(0, target.json().getInt("led_auto_light"))
        assertEquals(0, target.json().getInt("log_switch"))
        assertEquals(target, PrivacyWireSnapshot.read(target.json()))
    }

    @Test fun incompleteOrMalformedPrivacyCannotBecomeWriteOrConfirmation() {
        assertNull(PrivacyWireSnapshot.read(privacy().apply { remove("mic_switch") }))
        assertNull(PrivacyWireSnapshot.read(privacy().apply { remove("led_light") }))
        assertNull(PrivacyWireSnapshot.read(privacy().put("led_light", true)))
        assertNull(PrivacyWireSnapshot.read(privacy(led = 0)))
        assertNull(PrivacyWireSnapshot.read(privacy(led = 7)))
        assertNull(PrivacyWireSnapshot.read(privacy().put("led_light", 2.5)))
        assertNull(PrivacyWireSnapshot.read(privacy().put("mic_switch", 2)))
    }

    @Test fun ledIsExplicitLevelNotBooleanToggle() {
        val fresh = checkNotNull(PrivacyWireSnapshot.read(privacy()))
        assertEquals(6, fresh.updated(emptyMap(), 6).led)
        assertTrue(runCatching { fresh.updated(mapOf("led_light" to false), null) }.isFailure)
        assertTrue(runCatching { fresh.updated(emptyMap(), 0) }.isFailure)
    }

    @Test fun commandOnlyPrivacyReportNormalizesValidFieldsWithoutConfirmingFullGroup() {
        val micOnly = checkNotNull(normalizedPrivacyReport(JSONObject().put("mic_switch", 0)))
        assertEquals(0, micOnly.getInt("mic_switch"))
        assertEquals(1, micOnly.length())
        assertNull(PrivacyWireSnapshot.read(micOnly))

        val mixed = checkNotNull(normalizedPrivacyReport(JSONObject()
            .put("mic_switch", 2)
            .put("led_light", 5)
            .put("log_switch", 1)))
        assertFalse(mixed.has("mic_switch"))
        assertEquals(5, mixed.getInt("led_light"))
        assertEquals(1, mixed.getInt("log_switch"))

        assertNull(normalizedPrivacyReport(JSONObject().put("led_light", true).put("mic_switch", 2)))
        assertNull(normalizedPrivacyReport(JSONObject().put("mic_switch", 1), mutating = true))
    }

    @Test fun voiceSettingReadbackRequiresCompleteDisplayPairOrValidAutoLock() {
        val heightOnly = JSONObject().put("displayConfig", JSONObject().put("height", 3))
        val bothDisplay = JSONObject().put("displayConfig", JSONObject().put("height", 3).put("distance", 2))
        val readHeight = LocalDeviceQuery.Command(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ)
        val setHeight = LocalDeviceQuery.Command(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_SET, 4)
        assertTrue(hasCompleteVoiceSetting(readHeight, heightOnly))
        assertFalse(hasCompleteVoiceSetting(setHeight, heightOnly))
        assertTrue(hasCompleteVoiceSetting(setHeight, bothDisplay))

        val readLock = LocalDeviceQuery.Command(LocalDeviceQuery.Kind.AUTO_LOCK_READ)
        assertFalse(hasCompleteVoiceSetting(readLock, JSONObject().put("autoLockTime", 20)))
        assertTrue(hasCompleteVoiceSetting(readLock, JSONObject().put("autoLockTime", 15)))

        val resolved = PreparationSnapshotRead(
            spp = { heightOnly },
            ble = { bothDisplay }
        ).read(overBle = false) { hasCompleteVoiceSetting(setHeight, it) }
        assertEquals(2, resolved?.getJSONObject("displayConfig")?.getInt("distance"))

        val rejected = PreparationSnapshotRead(
            spp = { heightOnly },
            ble = { JSONObject().put("displayConfig", JSONObject().put("height", 3)) }
        ).read(overBle = false) { hasCompleteVoiceSetting(setHeight, it) }
        assertNull(rejected)
    }

    @Test fun toolSnapshotReadbackRejectsPartialStatusAndDisplayGroups() {
        val batteryOnly = JSONObject().put("battery", 88)
        val fullStatus = JSONObject().put("battery", 88).put("brightness", 12)
        assertFalse(hasCompleteToolSnapshot(isStatus = true, batteryOnly))
        assertTrue(hasCompleteToolSnapshot(isStatus = true, fullStatus))

        val resolvedStatus = PreparationSnapshotRead(
            spp = { batteryOnly },
            ble = { fullStatus }
        ).read(overBle = false) { hasCompleteToolSnapshot(isStatus = true, it) }
        assertEquals(12, resolvedStatus?.getInt("brightness"))

        val distanceOnly = JSONObject().put("displayConfig", JSONObject().put("distance", 2))
        val fullDisplay = JSONObject().put("displayConfig", JSONObject().put("height", 4).put("distance", 2))
        assertFalse(hasCompleteToolSnapshot(isStatus = false, distanceOnly))
        assertTrue(hasCompleteToolSnapshot(isStatus = false, fullDisplay))

        val rejectedDisplay = PreparationSnapshotRead(
            spp = { distanceOnly },
            ble = { null }
        ).read(overBle = false) { hasCompleteToolSnapshot(isStatus = false, it) }
        assertNull(rejectedDisplay)
    }
}
