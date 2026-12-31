// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class NotificationPreviewPolicyTest {
    @Test fun metadataOnlyDoesNotReadAnyPreviewFields() {
        var reads = 0
        assertEquals("새 알림", NotificationPreviewPolicy.body(false) { reads++; error("not allowed") })
        assertEquals(0, reads)
    }

    @Test fun failedPreviewDoesNotExposePartialTextOrDisableLaterPosts() {
        assertEquals("새 알림", NotificationPreviewPolicy.body(true) { throw IllegalStateException("private") })
        assertEquals("정상 · 내용", NotificationPreviewPolicy.body(true) { "정상" to "내용" })
        assertEquals("정상", NotificationPreviewPolicy.body(true) { "정상" to "정상" })
    }

    @Test fun sensitiveTextBeyondDisplayBudgetStillRedactsWholePreview() {
        assertEquals("새 알림", NotificationPreviewPolicy.body(true) { "가".repeat(110) to "인증번호 123456" })
        assertEquals("새 알림", NotificationPreviewPolicy.body(true) { "normal" to "OTP 123456" })
    }

    @Test fun compatibilityAndInvisibleUnicodeDoNotBypassSensitiveTextScreening() {
        val sensitive = listOf("ＯＴＰ 123456", "O\u200bTP 123456",
            java.text.Normalizer.normalize("인증번호 123456", java.text.Normalizer.Form.NFD),
            "승인\u00a0번호 123456", "pass\u200dword 123456", "확인\u202f코드 123456")
        for (text in sensitive)
            assertEquals("새 알림", NotificationPreviewPolicy.body(true) { "메시지" to text })
        for (text in listOf("오늘 회의", "회의 Ａ", "👩‍💻 업무", "e\u0301", "인천 송도",
            "shipping update", "Pinto beans", "adoption"))
            assertEquals(text, NotificationPreviewPolicy.body(true) { "" to text })
    }

    @Test fun invalidUtf16AndControlCharactersAreNotSent() {
        assertEquals("새 알림", NotificationPreviewPolicy.body(true) { "가\uD800" to "나" })
        assertEquals("새 알림", NotificationPreviewPolicy.body(true) { "가" to "\uDC00나" })
        assertEquals("com.test", NotificationPreviewPolicy.title("\uD800", "com.test"))
        assertEquals("가 나 · 다 라", NotificationPreviewPolicy.body(true) { "가\n나" to "다\u0000라" })
    }

    @Test fun unicodeBoundariesPreserveExistingWireLimits() {
        for (i in 0..150) for (unit in listOf("가", "a", "😀", "👩‍💻", "한", "e\u0301")) {
            val raw = "가".repeat(i) + unit + "끝"
            val body = NotificationPreviewPolicy.body(true) { "" to raw }
            val title = NotificationPreviewPolicy.title(raw, "com.test")
            for ((text, limit) in listOf(body to 100, title to 32)) {
                assertTrue(text.length in 1..limit)
                assertEquals(text, text.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8))
                assertTrue(raw.startsWith(text))
            }
        }
    }
}
