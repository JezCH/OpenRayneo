// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationQuantityCheckTest {
    @Test fun supportedScalesStillCompare() {
        assertTrue(TranslationQuantityCheck.contradicts("$5 million", "$6 million"))
        assertFalse(TranslationQuantityCheck.contradicts("$5 million", "500만 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("100만 달러", "$1 million"))
        assertTrue(TranslationQuantityCheck.contradicts("5만 달러", "6만 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("5백만 달러", "$5 million"))
        assertTrue(TranslationQuantityCheck.contradicts("5 kg", "6 kg"))
        assertFalse(TranslationQuantityCheck.contradicts("5 kg", "5kg"))
    }

    @Test fun koreanTenMillionAndHundredThousandScalesCompare() {
        assertTrue(TranslationQuantityCheck.contradicts("5천만 달러", "6천만 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("5천만 달러", "$50 million"))
        assertTrue(TranslationQuantityCheck.contradicts("5십만 달러", "6십만 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("5십만 달러", "$500 thousand"))
    }

    @Test fun koreanCompoundEokWithCheonmanOrBaekmanLowPartCompares() {
        assertTrue(TranslationQuantityCheck.contradicts("1억5천만 달러", "1억6천만 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("1억5천만 달러", "$150 million"))
        assertFalse(TranslationQuantityCheck.contradicts("1억5백만 달러", "$105 million"))
        assertFalse(TranslationQuantityCheck.contradicts("1억5만 달러", "$100050 thousand"))
    }

    @Test fun overlappingKoreanCompoundStaysAmbiguousAndPassesThrough() {
        assertFalse(TranslationQuantityCheck.contradicts("1억10천만 달러", "2억 달러"))
    }

    @Test fun englishHundredIsNotReadAsPlainDollars() {
        assertFalse(TranslationQuantityCheck.contradicts("$5 hundred", "500 달러"))
        assertTrue(TranslationQuantityCheck.contradicts("$5 hundred", "600 달러"))
    }

    @Test fun stackedEnglishScalesStayAmbiguousAndPassThrough() {
        assertFalse(TranslationQuantityCheck.contradicts("$5 hundred thousand", "50만 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("$5 hundred thousand", "500 달러"))
    }

    @Test fun checkedRejectsAContradictionWithTheSpokenReason() {
        val error = runCatching {
            TranslationQuantityCheck.checked("5천만 달러", "6천만 달러")
        }.exceptionOrNull()
        assertEquals("번역 수치 불일치 · 원문 확인", error!!.message)
        assertEquals("500 달러", TranslationQuantityCheck.checked("$5 hundred", "500 달러"))
    }
}
