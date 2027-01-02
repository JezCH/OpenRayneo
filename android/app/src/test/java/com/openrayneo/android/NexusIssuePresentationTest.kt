// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Test

class NexusIssuePresentationTest {
    private fun issue(node: String, kind: NexusKind, suffix: String = kind.name) =
        NexusIssue("$node.$suffix", node, kind, suffix, suffix)

    @Test fun laterErrorWinsOverEarlierRestrictionForTheSameNode() {
        val restriction = issue("link", NexusKind.RESTRICTION)
        val error = issue("link", NexusKind.ERROR)
        val input = listOf(restriction, issue("audio", NexusKind.ACTION_REQUIRED), error)
        assertEquals(listOf(error, input[1]), NexusIssuePresentation.compact(input))
        assertEquals(restriction, input.first())
    }

    @Test fun errorsPrecedeOtherNodesBeforeThePreviewLimit() {
        val input = listOf(issue("a", NexusKind.ACTION_REQUIRED),
            issue("b", NexusKind.RESTRICTION), issue("c", NexusKind.ACTION_REQUIRED),
            issue("d", NexusKind.ERROR), issue("e", NexusKind.ERROR))
        assertEquals(listOf(input[3], input[4], input[0]), NexusIssuePresentation.compact(input))
    }

    @Test fun stableTiesKeepOriginalOrderAndGapsAreNotActionable() {
        val input = listOf(issue("g", NexusKind.OBSERVATION_GAP),
            issue("a", NexusKind.RESTRICTION), issue("b", NexusKind.ACTION_REQUIRED),
            issue("a", NexusKind.ACTION_REQUIRED), issue("c", NexusKind.RESTRICTION))
        assertEquals(listOf(input[1], input[2], input[4]), NexusIssuePresentation.compact(input))
        assertEquals(emptyList<NexusIssue>(), NexusIssuePresentation.compact(input.take(1)))
        assertEquals(emptyList<NexusIssue>(), NexusIssuePresentation.compact(input, 0))
        assertEquals(emptyList<NexusIssue>(), NexusIssuePresentation.compact(input, -1))
    }

    @Test fun allFourKindsHaveExplicitDistinctLabelsAndPriority() {
        assertEquals(listOf("오류", "조치 필요", "제한", "관측 공백"),
            NexusKind.entries.map(NexusIssuePresentation::label))
        assertEquals(listOf(0, 1, 1, 2), NexusKind.entries.map(NexusIssuePresentation::priority))
    }
}
