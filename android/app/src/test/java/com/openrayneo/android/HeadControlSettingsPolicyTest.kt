// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class HeadControlSettingsPolicyTest {
    private val original = HeadControlSettingsPolicy.Wakeup(false, 45, 14)

    @Test fun enablePreservesFreshAngleAndUnknownCrown() {
        val fresh = original.copy(angle = 60, crown = 999)
        assertEquals(fresh.copy(enabled = true),
            HeadControlSettingsPolicy.wakeup(original, original.copy(enabled = true), fresh))
    }

    @Test fun angleConflictDoesNotOverwriteNewerDeviceEdit() {
        assertNull(HeadControlSettingsPolicy.wakeup(original, original.copy(angle = 50), original.copy(angle = 60)))
        val requested = original.copy(angle = 50)
        assertEquals(requested, HeadControlSettingsPolicy.wakeup(original, requested, requested))
    }

    @Test fun crownConflictAndNoOpPreserveCurrentValue() {
        val fresh = original.copy(crown = 6)
        assertNull(HeadControlSettingsPolicy.wakeup(original, original.copy(crown = 1), fresh))
        assertEquals(fresh, HeadControlSettingsPolicy.wakeup(original, original, fresh))
    }

    @Test fun gestureEnabledAndDirectionAreIndependent() {
        val base = HeadControlSettingsPolicy.Gestures(false, 0)
        assertEquals(HeadControlSettingsPolicy.Gestures(true, 1),
            HeadControlSettingsPolicy.gestures(base, base.copy(enabled = true), base.copy(mode = 1)))
        assertEquals(HeadControlSettingsPolicy.Gestures(true, 1),
            HeadControlSettingsPolicy.gestures(base, base.copy(mode = 1), base.copy(enabled = true)))
    }

    @Test fun incompleteOrUnsupportedValuesCannotBecomeWriteTargets() {
        assertNull(HeadControlSettingsPolicy.wakeup(original, original.copy(angle = 91), original))
        assertNull(HeadControlSettingsPolicy.wakeup(original, original, original.copy(crown = -1)))
        val g = HeadControlSettingsPolicy.Gestures(false, 0)
        assertNull(HeadControlSettingsPolicy.gestures(g, g.copy(enabled = true), g.copy(mode = 2)))
        assertNull(HeadControlSettingsPolicy.gestures(g, g.copy(mode = -1), g))
    }
}
