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

    @Test fun bareEnglishDollarAmountsCompare() {
        assertTrue(TranslationQuantityCheck.contradicts("5 million dollars", "6 million dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("5 million dollars", "500만 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("5 million dollars", "$5 million"))
        assertTrue(TranslationQuantityCheck.contradicts("5 dollars", "6 dollars"))
        assertTrue(TranslationQuantityCheck.contradicts("5 hundred dollars", "6 hundred dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("5 hundred dollars", "500 달러"))
        assertTrue(TranslationQuantityCheck.contradicts("5 million USD", "6 million USD"))
        assertTrue(TranslationQuantityCheck.contradicts("500 USD", "600 USD"))
        assertFalse(TranslationQuantityCheck.contradicts("500 USD", "500 dollars"))
    }

    @Test fun stackedBareDollarScalesStayAmbiguousAndPassThrough() {
        assertFalse(TranslationQuantityCheck.contradicts("5 hundred thousand dollars", "50만 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("5 hundred thousand dollars", "500 달러"))
    }

    @Test fun kmAndGramUnitsCompareWithinSameUnitOnly() {
        assertTrue(TranslationQuantityCheck.contradicts("5 km", "6 km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 km", "5 km"))
        assertTrue(TranslationQuantityCheck.contradicts("5 km/h", "6 km/h"))
        assertFalse(TranslationQuantityCheck.contradicts("5 km/h", "6 km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 km", "5000 m"))
        assertTrue(TranslationQuantityCheck.contradicts("5 g", "6 g"))
        assertTrue(TranslationQuantityCheck.contradicts("5 mg", "6 mg"))
        assertFalse(TranslationQuantityCheck.contradicts("5 g", "5000 mg"))
    }

    @Test fun englishDollarCaseVariantsCompare() {
        assertTrue(TranslationQuantityCheck.contradicts("5 Million Dollars", "6 Million Dollars"))
        assertTrue(TranslationQuantityCheck.contradicts("5 million Dollars", "6 million Dollars"))
        assertTrue(TranslationQuantityCheck.contradicts("5 million usd", "6 million usd"))
        assertTrue(TranslationQuantityCheck.contradicts("5 MILLION USD", "6 MILLION USD"))
        assertTrue(TranslationQuantityCheck.contradicts("$5 Million", "$6 Million"))
        assertTrue(TranslationQuantityCheck.contradicts("5 Million Dollars", "6 million dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("5 Million Dollars", "500만 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("5 million usd", "$5 million"))
        assertFalse(TranslationQuantityCheck.contradicts("$5 Million", "500만 달러"))
    }

    @Test fun stackedEnglishDollarCaseVariantsStayAmbiguousAndPassThrough() {
        assertFalse(TranslationQuantityCheck.contradicts("5 Hundred Thousand Dollars", "500 달러"))
        assertFalse(TranslationQuantityCheck.contradicts("$5 Hundred Thousand", "500 달러"))
    }

    @Test fun technicalUnitsKeepTheirCaseSensitivity() {
        assertFalse(TranslationQuantityCheck.contradicts("5 KM", "6 KM"))
        assertFalse(TranslationQuantityCheck.contradicts("5 KM", "6 km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 Mg", "6 Mg"))
    }

    @Test fun englishWordUnitsCompareWithAbbreviations() {
        assertTrue(TranslationQuantityCheck.contradicts("5 kilometres", "6 km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 kilometres", "5 km"))
        assertTrue(TranslationQuantityCheck.contradicts("5 kilometers", "6 kilometres"))
        assertTrue(TranslationQuantityCheck.contradicts("5 metres", "6 meters"))
        assertFalse(TranslationQuantityCheck.contradicts("5 metres", "5 meters"))
        assertFalse(TranslationQuantityCheck.contradicts("5 metres", "500 centimetres"))
        assertTrue(TranslationQuantityCheck.contradicts("5 kilograms", "6 kg"))
        assertTrue(TranslationQuantityCheck.contradicts("5 grams", "6 g"))
        assertTrue(TranslationQuantityCheck.contradicts("5 milligrams", "6 mg"))
        assertTrue(TranslationQuantityCheck.contradicts("5 millimetres", "6 mm"))
        assertTrue(TranslationQuantityCheck.contradicts("5 centimetres", "6 cm"))
        assertFalse(TranslationQuantityCheck.contradicts("5 kilometres", "5000 metres"))
    }

    @Test fun koreanWordUnitsCompareWithAbbreviations() {
        assertTrue(TranslationQuantityCheck.contradicts("5킬로미터", "6km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 킬로그램", "5kg"))
        assertTrue(TranslationQuantityCheck.contradicts("5미터", "6 metres"))
        assertFalse(TranslationQuantityCheck.contradicts("5밀리그램", "6그램"))
        assertTrue(TranslationQuantityCheck.contradicts("5그램을", "6g"))
    }

    @Test fun colloquialKiroWordUnitsCompare() {
        assertTrue(TranslationQuantityCheck.contradicts("5 kilometres", "6 키로미터"))
        assertFalse(TranslationQuantityCheck.contradicts("5 kilometres", "5 킬로미터"))
        assertTrue(TranslationQuantityCheck.contradicts("5키로미터", "6km"))
        assertTrue(TranslationQuantityCheck.contradicts("5 kilograms", "6 키로그램"))
        assertFalse(TranslationQuantityCheck.contradicts("5 킬로그램", "5kg"))
        assertTrue(TranslationQuantityCheck.contradicts("5키로그램을", "6kg"))
        assertFalse(TranslationQuantityCheck.contradicts("5 킬로미터 매 시간", "6km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 킬로그램", "6그램"))
    }

    @Test fun wordUnitCaseVariantsAndBoundariesStayConservative() {
        assertTrue(TranslationQuantityCheck.contradicts("5 Kilometres", "6 kilometres"))
        assertTrue(TranslationQuantityCheck.contradicts("5 METRES", "6 metres"))
        assertFalse(TranslationQuantityCheck.contradicts("5 metresx", "6 metres"))
        assertFalse(TranslationQuantityCheck.contradicts("5 meterage", "6 metres"))
        assertFalse(TranslationQuantityCheck.contradicts("5 m", "6 m"))
        assertFalse(TranslationQuantityCheck.contradicts("5 kilometres per hour", "6 km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 km per hour", "6 km"))
        assertFalse(TranslationQuantityCheck.contradicts("5킬로미터 매 시간", "6km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 million", "6 million"))
    }

    @Test fun compoundNounsAndRatesAreNotAbsoluteQuantities() {
        assertFalse(TranslationQuantityCheck.contradicts("5미터기", "6 metres"))
        assertFalse(TranslationQuantityCheck.contradicts("5그램당", "6 g"))
        assertFalse(TranslationQuantityCheck.contradicts("5키로그램당", "6 kg"))
        assertFalse(TranslationQuantityCheck.contradicts("5kg당", "6 kg"))
        assertFalse(TranslationQuantityCheck.contradicts("5 달러당", "6 dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("5 dollars per hour", "6 dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("USD 5 dollars per hour", "6 dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("USD 5 million dollars per year", "6 dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("$5 dollars/hour", "6 dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("$5 million USD per year", "6 dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("5 kg PER hour", "6 kg"))
        assertFalse(TranslationQuantityCheck.contradicts("5킬로그램 per hour", "6 kg"))
        assertFalse(TranslationQuantityCheck.contradicts("5 달러 per hour", "6 dollars"))
        assertFalse(TranslationQuantityCheck.contradicts("6 dollars", "USD 5 dollars per hour"))
        assertFalse(TranslationQuantityCheck.contradicts("6 kg", "5 kg PER hour"))
        assertTrue(TranslationQuantityCheck.contradicts("USD 5 dollars", "6 dollars"))
        assertTrue(TranslationQuantityCheck.contradicts("$5 million USD total", "6 dollars"))
        assertTrue(TranslationQuantityCheck.contradicts("5 kg person", "6 kg"))
        assertFalse(TranslationQuantityCheck.contradicts("5 km/h당", "6 km/h"))
        assertTrue(TranslationQuantityCheck.contradicts("5키로그램을", "6 kg"))
        assertTrue(TranslationQuantityCheck.contradicts("5미터에서", "6 metres"))
        assertTrue(TranslationQuantityCheck.contradicts("5그램", "6 g"))
        assertTrue(TranslationQuantityCheck.contradicts("5달러입니다", "6 dollars"))
        assertTrue(TranslationQuantityCheck.contradicts("5 km/h", "6 km/h"))
    }

    @Test fun checkedRejectsAContradictionWithTheSpokenReason() {
        val error = runCatching {
            TranslationQuantityCheck.checked("5천만 달러", "6천만 달러")
        }.exceptionOrNull()
        assertEquals("번역 수치 불일치 · 원문 확인", error!!.message)
        assertEquals("500 달러", TranslationQuantityCheck.checked("$5 hundred", "500 달러"))
    }

    @Test fun perHourSlashAndHyphenFormsPassThrough() {
        assertFalse(TranslationQuantityCheck.contradicts("5 km per-hour", "6 km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 kilometres/hour", "6 km"))
        assertFalse(TranslationQuantityCheck.contradicts("5 km/hour", "6 km"))
        assertFalse(TranslationQuantityCheck.contradicts("5킬로미터/시간", "6km"))
        // The exact slash form km/h still compares as before.
        assertTrue(TranslationQuantityCheck.contradicts("5 km/h", "6 km/h"))
        assertFalse(TranslationQuantityCheck.contradicts("5 km/h", "6 km"))
    }
}
