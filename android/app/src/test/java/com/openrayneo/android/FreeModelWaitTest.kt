// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When one free bucket can take the next part of a long summary: a minute window is a wait, a spent
 * day or a size this model refused is not.
 */
class FreeModelWaitTest {
    private var now = 1_700_000_000_000L
    private val custom = "custom-12345678-1234-1234-1234-123456789abc"
    private fun admission(providers: Map<String, FreeModelAdmission.Provider> = FreeModelAdmission.DEFAULT_PROVIDERS) =
        FreeModelAdmission({ now }, providers)
    private fun groq(a: FreeModelAdmission) = a.route(custom, "https://api.groq.com/openai/v1", "openai/gpt-oss-120b")

    @Test fun anEmptyBucketNeedsNoWait() {
        assertEquals(0L, admission().waitFor(groq(admission()), 5_952, 2_048))
    }

    @Test fun aBucketThatJustTookAFullRequestWaitsForThatChargeToAgeOut() {
        val a = admission()
        val route = groq(a)
        val body = "가".repeat(5_100)
        assertTrue(a.admit(route, body, 2_048) is FreeModelAdmission.Outcome.Managed)
        now += 10_000
        val wait = a.waitFor(route, 5_952, 2_048)
        assertTrue("wait=$wait", wait in 49_000..50_000)
        now += 50_000
        assertEquals("the minute has rolled over", 0L, a.waitFor(route, 5_952, 2_048))
    }

    @Test fun theWaitIsOnlyAsLongAsTheChargeInFrontOfIt() {
        val a = admission()
        val route = groq(a)
        assertTrue(a.admit(route, "가".repeat(1_000), 512) is FreeModelAdmission.Outcome.Managed)
        now += 55_000
        assertEquals(5_000L, a.waitFor(route, 5_952, 2_048))
    }

    @Test fun aRequestLargerThanTheWholeMinuteCanNeverBeAdmitted() {
        assertEquals(Long.MAX_VALUE, admission().waitFor(groq(admission()), 7_000, 2_048))
    }

    @Test fun aSpentDayIsNotWaitedFor() {
        val a = admission(mapOf("api.groq.com" to FreeModelAdmission.Provider(
            "groq", FreeModelAdmission.Limit(tokensPerMinute = 8_000, tokensPerDay = 6_000), "test")))
        val route = groq(a)
        assertTrue(a.admit(route, "가".repeat(4_000), 512) is FreeModelAdmission.Outcome.Managed)
        assertEquals(Long.MAX_VALUE, a.waitFor(route, 1_000, 512))
    }

    @Test fun aSizeTheModelAlreadyRefusedIsNotWaitedFor() {
        val a = admission()
        val route = groq(a)
        a.noteFailure(route, 413)
        assertEquals(Long.MAX_VALUE, a.waitFor(route, 5_952, 2_048))
        assertEquals("a smaller part still fits the narrowed ceiling", 0L, a.waitFor(route, 3_000, 2_048))
    }

    @Test fun aCooldownIsReportedAsItsRemainingTime() {
        val a = admission()
        val route = groq(a)
        a.noteFailure(route, 429, retryAfterSeconds = 20)
        val wait = a.waitFor(route, 1_000, 512)
        assertTrue("wait=$wait", wait in 19_000..20_000)
        now += 20_000
        assertEquals(0L, a.waitFor(route, 1_000, 512))
    }

    @Test fun anEndpointOutsideTheFreePolicyNeverWaits() {
        val a = admission()
        assertEquals(0L, a.waitFor(a.route(custom, "https://example.org/v1", "any"), 200_000, 2_048))
        assertEquals(0L, a.waitFor(a.route(AiModelSelection.CHATGPT_PLAN, AiModelSelection.GPT_URL, "any"), 200_000, 2_048))
    }

    @Test fun askingForTheWaitSpendsNothing() {
        val a = admission()
        val route = groq(a)
        repeat(5) { a.waitFor(route, 5_952, 2_048) }
        assertEquals(0, a.snapshot("groq").minuteRequests)
    }
}
