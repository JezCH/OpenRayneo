// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class CallNotificationSignalTest {
    @Test fun callCategoryIsRecognizedWithoutOtherMetadata() {
        assertTrue(CallNotificationSignal.matches("call", null, null))
        assertTrue(CallNotificationSignal.matches(" CALL ", "com.example", "general"))
    }

    @Test fun stockInCallPackageAndChannelHintsAreRecognized() {
        assertTrue(CallNotificationSignal.matches(null, " COM.SAMSUNG.ANDROID.INCALLUI ", null))
        assertTrue(CallNotificationSignal.matches("service", "com.example", " ONGOING_CALL "))
    }

    @Test fun absentMetadataAndUnrelatedChannelsAreNotCallHints() {
        assertFalse(CallNotificationSignal.matches(null, null, null))
        assertFalse(CallNotificationSignal.matches("msg", "com.example", "messages"))
        assertFalse(CallNotificationSignal.matches("callback", "com.example", "ongoing_call_history"))
        assertFalse(CallNotificationSignal.matches(" missed_call ", "com.example", "missed_call"))
    }
}
