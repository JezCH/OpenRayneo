// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class MemorySourceRevisionTest {
    private val scope = setOf("t1")
    private val old = TopicPolicy.LinkSnapshot(listOf(TopicPolicy.Topic("t1", "업무", setOf("r1", "r2"))))
    private fun updated(snapshot: TopicPolicy.LinkSnapshot, next: List<TopicPolicy.Topic>, rev: String) =
        snapshot.updated(next) { rev }

    @Test fun oldLinkCannotReviveAfterUnlinkAndRelinkWithoutAnInterveningCheck() {
        val expected = old.linkVersions("r1", scope)
        var current = old
        val dependency = OrdinaryContextPolicy.Dependency("grant", emptyMap(),
            setOf(OrdinaryContextPolicy.RecordVersion("r1", 1, "s1", "hash")),
            emptyMap(), true) { current.retains("r1", scope, expected) }
        assertTrue(dependency.isCurrent(false))
        current = updated(current, TopicPolicy.link(current.topics, "t1", "r1", false), "unused")
        // No dependency check occurs while the record is absent.
        current = updated(current, TopicPolicy.link(current.topics, "t1", "r1", true), "first-new-link")
        assertEquals(old.topics, current.topics)
        assertFalse(dependency.isCurrent(false))
        assertFalse(current.retains("r1", scope, expected))
        assertTrue(current.retains("r2", scope, old.linkVersions("r2", scope)))
        val newer = current.linkVersions("r1", scope)
        current = updated(current, TopicPolicy.link(current.topics, "t1", "r1", false), "unused")
        current = updated(current, TopicPolicy.link(current.topics, "t1", "r1", true), "second-new-link")
        assertFalse(current.retains("r1", scope, newer))
        assertTrue(current.retains("r1", scope, current.linkVersions("r1", scope)))
    }

    @Test fun unrelatedLinkAndTopicMetadataEditsDoNotInvalidateAnExistingLink() {
        val expected = old.linkVersions("r1", scope)
        var current = updated(old, TopicPolicy.link(old.topics, "t1", "r3", true), "added-r3")
        current = updated(current, TopicPolicy.rename(current.topics, "t1", "현장 업무"), "unused")
        current = updated(current, TopicPolicy.setFavourite(current.topics, "t1", true), "unused")
        current = updated(current, TopicPolicy.link(current.topics, "t1", "r2", false), "unused")
        assertTrue(current.retains("r1", scope, expected))
        assertEquals(setOf("r1", "r3"), current.linkedRecords(scope))
        assertEquals("added-r3", current.linkVersions("r3", scope).single().revision)
    }

    @Test fun aContinuouslyApprovedSecondLinkKeepsItsOriginalAuthorization() {
        val original = TopicPolicy.LinkSnapshot(old.topics + TopicPolicy.Topic("t2", "프로젝트", setOf("r1")))
        val both = setOf("t1", "t2")
        val expected = original.linkVersions("r1", both)
        var current = updated(original, TopicPolicy.link(original.topics, "t1", "r1", false), "unused")
        current = updated(current, TopicPolicy.link(current.topics, "t1", "r1", true), "new-t1")
        assertTrue(current.retains("r1", both, expected))
        assertFalse(current.retains("r1", scope, expected))
        current = updated(current, TopicPolicy.remove(current.topics, "t2"), "unused")
        assertFalse(current.retains("r1", both, expected))
        assertEquals(setOf("t1"), current.revisions.keys)
    }

    @Test fun oldOneShotConsentCannotReturnToTheSameRecipientAfterModelSwitch() {
        val owner = Any()
        val target = MemoryConsentPolicy.Target("route-a", "A", recipientEpoch = 5)
        val consent = MemoryConsentPolicy.Consent(owner, target, "t1", "digest")
        assertTrue(MemoryConsentPolicy.matches(consent, owner, target.copy(), "t1", "digest"))
        assertFalse(MemoryConsentPolicy.matches(consent, owner, target.copy(recipientEpoch = 7), "t1", "digest"))
        assertFalse(MemoryConsentPolicy.matches(consent, owner, target, "t1", "new-source-digest"))
    }
}
