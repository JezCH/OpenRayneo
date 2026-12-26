// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class CrownShortcutPolicyTest {
    private fun values(direction: Int = 0, double: Int = 13, long: Int = 14) =
        CrownShortcutPolicy.Values(direction, double, long)

    @Test fun directionEditPreservesDeviceReportedNewerShortcuts() {
        val reviewed = values()
        assertEquals(values(direction = 1), CrownShortcutPolicy.target(reviewed,
            reviewed.copy(direction = 1), reviewed))
    }

    @Test fun unchangedFieldsUseFreshReadbackRatherThanStaleUi() {
        val reviewed = values()
        val fresh = values(double = 12, long = 11)
        assertEquals(fresh.copy(direction = 1),
            CrownShortcutPolicy.target(reviewed, reviewed.copy(direction = 1), fresh))
        assertEquals(fresh, CrownShortcutPolicy.target(reviewed, reviewed, fresh))
    }

    @Test fun conflictingEditDoesNotOverwriteNewerDeviceSetting() {
        val reviewed = values(double = 5)
        val request = reviewed.copy(double = 3)
        assertNull(CrownShortcutPolicy.target(reviewed, request, reviewed.copy(double = 2)))
        assertEquals(request, CrownShortcutPolicy.target(reviewed, request, request))
    }

    @Test fun noNewUnverifiedShortcutAssignments() {
        val reviewed = values(double = 5, long = 3)
        for (code in listOf(10,11,12,13,14,999)) {
            assertNull(CrownShortcutPolicy.target(reviewed, reviewed.copy(double = code), reviewed))
            assertNull(CrownShortcutPolicy.target(reviewed, reviewed.copy(longPress = code), reviewed))
        }
        assertNull(CrownShortcutPolicy.target(reviewed, reviewed.copy(longPress = 6), reviewed))
        assertEquals(reviewed.copy(double = 6), CrownShortcutPolicy.target(reviewed,
            reviewed.copy(double = 6), reviewed))
        assertNull(CrownShortcutPolicy.target(reviewed, reviewed.copy(direction = 2), reviewed))
        assertNull(CrownShortcutPolicy.target(reviewed, reviewed, values(long = -1)))
    }

    @Test fun currentOnlyLabelsDoNotBecomeNewChoices() {
        assertTrue(CrownShortcutPolicy.choices(13, false).any { it.first == 13 && it.second.contains("현재값") })
        assertFalse(CrownShortcutPolicy.choices(5, false).any { it.first >= 10 })
        assertTrue(CrownShortcutPolicy.choices(14, true).any { it.first == 14 && it.second.contains("Muse") })
        assertTrue(CrownShortcutPolicy.choices(6, true).any { it.first == 6 })
        assertFalse(CrownShortcutPolicy.choices(5, true).any { it.first == 6 })
    }
}
