// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class ExternalHudPagePolicyTest {
    @Test fun standardIsExistingPaginationAndShorterPagesKeepText() {
        val draft = "한".repeat(201)
        assertEquals(ExternalHudText.pages(draft), ExternalHudDensity.STANDARD.pages(draft))
        assertEquals(listOf(50,50,50,50,1), ExternalHudDensity.SHORT.pages(draft).map { it.length })
        assertEquals(listOf(75,75,51), ExternalHudDensity.MEDIUM.pages(draft).map { it.length })
        for (density in ExternalHudDensity.entries) {
            assertEquals(draft, density.pages(draft).joinToString(""))
        }
    }

    @Test fun unicodeAndSentenceBoundariesRetainExistingBehavior() {
        for (density in ExternalHudDensity.entries) {
            val text = "가".repeat(density.limit-1) + "😀한 e\u0301 👩‍💻. 끝"
            val pages = density.pages(text)
            assertEquals(text, pages.joinToString(""))
            assertEquals(density.limit-1, pages.first().length)
            assertTrue(pages.all { it.length <= density.limit &&
                it.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == it })
        }
    }

    @Test fun delayedReviewCannotSendDifferentDraftDensityOrPage() {
        val draft = "가".repeat(100) + "나".repeat(100)
        val density = ExternalHudDensity.SHORT
        val review = ExternalHudPageReview(draft, density, 1, density.pages(draft)[1])
        assertEquals(review.text, review.verified(draft,density))
        assertNull(review.verified(draft+"끝",density))
        assertNull(review.verified(draft,ExternalHudDensity.STANDARD))
        assertNull(review.copy(text="다른 페이지").verified(draft,density))
        assertNull(review.copy(index=2).verified(draft,density))
        assertNull(review.copy(index=-1).verified(draft,density))
    }

    @Test fun blankMalformedOrOversizedTextCannotBeSent() {
        val density = ExternalHudDensity.SHORT
        for (draft in listOf("", "   ", "\uD800", "가".repeat(4001))) {
            assertNull(ExternalHudPageReview(draft,density,0,draft).verified(draft,density))
        }
    }

    @Test fun savedReaderPaginationIsNotReflowed() {
        val draft = "가".repeat(251)
        assertEquals(2, ExternalHudText.READER_VERSION)
        assertEquals(ExternalHudDensity.STANDARD.pages(draft), ExternalHudText.readerPages(draft))
    }
}
