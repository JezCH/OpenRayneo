// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KoreanCommandNumbersTest {
    @Test fun arabicAndSingleDigitsParse() {
        assertEquals(0, KoreanCommandNumbers.parse("0"))
        assertEquals(7, KoreanCommandNumbers.parse("7"))
        assertEquals(42, KoreanCommandNumbers.parse("42"))
        assertEquals(0, KoreanCommandNumbers.parse("영"))
        assertEquals(0, KoreanCommandNumbers.parse("공"))
        assertEquals(1, KoreanCommandNumbers.parse("일"))
        assertEquals(9, KoreanCommandNumbers.parse("구"))
    }

    @Test fun nativeOnesAndTensParse() {
        assertEquals(1, KoreanCommandNumbers.parse("하나"))
        assertEquals(2, KoreanCommandNumbers.parse("두"))
        assertEquals(5, KoreanCommandNumbers.parse("다섯"))
        assertEquals(9, KoreanCommandNumbers.parse("아홉"))
        assertEquals(10, KoreanCommandNumbers.parse("열"))
        assertEquals(20, KoreanCommandNumbers.parse("스물"))
        assertEquals(20, KoreanCommandNumbers.parse("스무"))
        assertEquals(90, KoreanCommandNumbers.parse("아흔"))
        assertEquals(11, KoreanCommandNumbers.parse("열한"))
        assertEquals(21, KoreanCommandNumbers.parse("스물하나"))
        assertEquals(55, KoreanCommandNumbers.parse("쉰다섯"))
        assertEquals(99, KoreanCommandNumbers.parse("아흔아홉"))
    }

    @Test fun sinoSectionsParse() {
        assertEquals(10, KoreanCommandNumbers.parse("십"))
        assertEquals(11, KoreanCommandNumbers.parse("십일"))
        assertEquals(21, KoreanCommandNumbers.parse("이십일"))
        assertEquals(105, KoreanCommandNumbers.parse("백오"))
        assertEquals(111, KoreanCommandNumbers.parse("백십일"))
        assertEquals(1001, KoreanCommandNumbers.parse("천일"))
        assertEquals(9999, KoreanCommandNumbers.parse("구천구백구십구"))
    }

    @Test fun manSectionAcceptsCompoundHighSections() {
        assertEquals(10000, KoreanCommandNumbers.parse("만"))
        assertEquals(10000, KoreanCommandNumbers.parse("일만"))
        assertEquals(90000, KoreanCommandNumbers.parse("구만"))
        assertEquals(10001, KoreanCommandNumbers.parse("일만일"))
        assertEquals(100000, KoreanCommandNumbers.parse("십만"))
        assertEquals(1000000, KoreanCommandNumbers.parse("백만"))
        assertEquals(10000000, KoreanCommandNumbers.parse("천만"))
        assertEquals(100000, KoreanCommandNumbers.parse("일십만"))
        assertEquals(110000, KoreanCommandNumbers.parse("십일만"))
        assertEquals(99000, KoreanCommandNumbers.parse("구만구천"))
        assertEquals(1234567, KoreanCommandNumbers.parse("백이십삼만사천오백육십칠"))
    }

    @Test fun malformedAndUnsupportedFormsStayNull() {
        assertNull(KoreanCommandNumbers.parse(""))
        assertNull(KoreanCommandNumbers.parse("영일"))
        assertNull(KoreanCommandNumbers.parse("일일"))
        assertNull(KoreanCommandNumbers.parse("십십"))
        assertNull(KoreanCommandNumbers.parse("백천"))
        // Strict native grammar: 스무 is the attributive variant of 스물, so
        // 스무하나 is not accepted; the canonical compound is 스물하나.
        assertNull(KoreanCommandNumbers.parse("스무하나"))
        // Native ones do not combine with 만 in this strict token grammar.
        assertNull(KoreanCommandNumbers.parse("한만"))
        // 억 is outside the command token grammar.
        assertNull(KoreanCommandNumbers.parse("일억"))
    }
}
