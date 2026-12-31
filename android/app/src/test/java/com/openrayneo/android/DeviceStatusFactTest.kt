package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DeviceStatusFactTest {
    @Test fun onlyValidBatteryOrBrightnessEstablishesStatus() {
        assertFalse(hasMeaningfulDeviceStatus(null))
        assertFalse(hasMeaningfulDeviceStatus(JSONObject()))
        assertFalse(hasMeaningfulDeviceStatus(JSONObject().put("other", 1)))
        for (bad in listOf(-1, 101, 1.5, "60", true, JSONObject.NULL)) {
            assertFalse(hasMeaningfulDeviceStatus(JSONObject().put("battery", bad)))
        }
        for (bad in listOf(0, 18, 1.5, "7", true, JSONObject.NULL)) {
            assertFalse(hasMeaningfulDeviceStatus(JSONObject().put("brightness", bad)))
        }
        for (valid in listOf(0, 100)) assertTrue(hasMeaningfulDeviceStatus(JSONObject().put("battery", valid)))
        for (valid in listOf(1, 17)) assertTrue(hasMeaningfulDeviceStatus(JSONObject().put("brightness", valid)))
    }

    @Test fun malformedKnownFieldCannotEnterObservedSnapshot() {
        val raw = JSONObject().put("battery", 101).put("brightness", 7).put("other", 1)
        val clean = normalizedDeviceStatus(raw)
        assertFalse(clean.has("battery"))
        assertEquals(7, clean.optInt("brightness"))
        assertEquals(1, clean.optInt("other"))
        assertTrue(hasMeaningfulDeviceStatus(clean))
        assertEquals(101, raw.optInt("battery"))
    }

    @Test fun validPartialStatusPreservesOnlyValidKnownFields() {
        val clean = normalizedDeviceStatus(JSONObject().put("battery", 0).put("brightness", 1.5))
        assertEquals(0, clean.optInt("battery"))
        assertFalse(clean.has("brightness"))
        assertTrue(hasMeaningfulDeviceStatus(clean))
    }

    @Test fun nullAndTypeCoercionAreNotObservations() {
        val clean = normalizedDeviceStatus(JSONObject().put("battery", "100").put("brightness", JSONObject.NULL))
        assertEquals(0, clean.length())
        assertFalse(hasMeaningfulDeviceStatus(clean))
    }
}
