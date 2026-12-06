// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NavigationToolReceiptTest {
    @Test fun requiresActualMatchedDestinationAndExecutionEvidence() {
        val value = JSONObject().put("trackedDestination", "버거킹 청라점").put("status", "GPS 확인 중")
            .put("pending", true)
        assertEquals(NavigationToolReceipt("버거킹 청라점", "GPS 확인 중"), NavigationToolReceipt.read(value))
        assertNull(NavigationToolReceipt.read(JSONObject(value.toString()).put("pending", false)))
        assertNull(NavigationToolReceipt.read(JSONObject(value.toString()).put("pending", "true")))
        assertNull(NavigationToolReceipt.read(JSONObject(value.toString()).put("trackedDestination", JSONObject.NULL)))
        assertNull(NavigationToolReceipt.read(JSONObject(value.toString()).put("trackedDestination", "")))
        assertNull(NavigationToolReceipt.read(JSONObject(value.toString()).put("status", "")))
        assertNotNull(NavigationToolReceipt.read(JSONObject(value.toString()).put("pending", false).put("started", true)))
    }
}
