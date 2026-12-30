// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class DisplayPositionPolicyTest {
    @Test fun heightEditPreservesFreshDistance() {
        val reviewed = DisplayPositionPolicy.Values(3,1)
        assertEquals(DisplayPositionPolicy.Values(4,3),
            DisplayPositionPolicy.target(reviewed, reviewed.copy(height = 4), reviewed.copy(distance = 3)))
    }

    @Test fun distanceEditPreservesFreshHeight() {
        val reviewed = DisplayPositionPolicy.Values(3,1)
        assertEquals(DisplayPositionPolicy.Values(6,2),
            DisplayPositionPolicy.target(reviewed, reviewed.copy(distance = 2), reviewed.copy(height = 6)))
    }

    @Test fun sameAxisConflictNeverOverwrites() {
        val reviewed = DisplayPositionPolicy.Values(3,1)
        assertNull(DisplayPositionPolicy.target(reviewed, reviewed.copy(height = 4), reviewed.copy(height = 5)))
        assertNull(DisplayPositionPolicy.target(reviewed, reviewed.copy(distance = 2), reviewed.copy(distance = 3)))
        assertNull(DisplayPositionPolicy.target(reviewed, DisplayPositionPolicy.Values(4,2), DisplayPositionPolicy.Values(3,3)))
    }

    @Test fun alreadyAppliedOrUneditedValuesStayFresh() {
        val reviewed = DisplayPositionPolicy.Values(3,1)
        val requested = DisplayPositionPolicy.Values(4,2)
        assertEquals(requested, DisplayPositionPolicy.target(reviewed, requested, requested))
        assertEquals(requested, DisplayPositionPolicy.target(reviewed, reviewed, requested))
    }

    @Test fun incompleteOrOutOfRangeValuesFailClosed() {
        val good = DisplayPositionPolicy.Values(3,1)
        for (bad in listOf(DisplayPositionPolicy.Values(0,1), DisplayPositionPolicy.Values(7,1),
            DisplayPositionPolicy.Values(3,0), DisplayPositionPolicy.Values(3,4))) {
            assertNull(DisplayPositionPolicy.target(bad, good, good))
            assertNull(DisplayPositionPolicy.target(good, bad, good))
            assertNull(DisplayPositionPolicy.target(good, good, bad))
        }
    }
}
