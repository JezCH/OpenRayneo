// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a provider's refusal says about the bucket behind it (EDITH ledger §12-A, §12-D).
 *
 * A 429 is not one thing. The free providers publish their window in several units — `Retry-After`
 * as an integer, as a decimal (`2.5`), or as an HTTP date, and beside it `x-ratelimit-reset-*` as
 * Go durations (`12.5s`, `1m30s`, `450ms`). Reading only an integer `Retry-After` turned every
 * decimal and every header-only 429 into "no wait at all", which the policy then read as a spent
 * day and answered by stopping that model for up to 24 hours. These tests pin the reading and the
 * minute-versus-day decision that follows it.
 */
class ProviderFailureSignalsTest {
    private fun header(
        retryAfterSeconds: Long? = null,
        remainingRequests: Int? = null,
        remainingTokens: Int? = null,
        limitRequests: Int? = null,
        resetRequestsSeconds: Long? = null,
        resetTokensSeconds: Long? = null,
        limitTokens: Int? = null
    ) = ProviderFailureSignals.RateLimitHeaders(
        retryAfterSeconds, remainingRequests, remainingTokens, limitRequests,
        resetRequestsSeconds, resetTokensSeconds, limitTokens)

    // ---------------------------------------------------------------- duration units

    @Test fun aPlainNumberOfSecondsIsReadAsItself() {
        assertEquals(12L, ProviderFailureSignals.parseDurationSeconds("12"))
        assertEquals(12L, ProviderFailureSignals.parseDurationSeconds(" 12 "))
        assertEquals(0L, ProviderFailureSignals.parseDurationSeconds("0"))
    }

    @Test fun aFractionOfASecondRoundsUpSoAWaitNeverEndsEarly() {
        assertEquals(3L, ProviderFailureSignals.parseDurationSeconds("2.1"))
        assertEquals(3L, ProviderFailureSignals.parseDurationSeconds("2.000001"))
        assertEquals(1L, ProviderFailureSignals.parseDurationSeconds("450ms"))
        assertEquals(1L, ProviderFailureSignals.parseDurationSeconds("0.001"))
        assertEquals(13L, ProviderFailureSignals.parseDurationSeconds("12.5"))
    }

    @Test fun aGoDurationIsTheSumOfItsParts() {
        assertEquals(91L, ProviderFailureSignals.parseDurationSeconds("1m30.5s"))
        assertEquals(90L, ProviderFailureSignals.parseDurationSeconds("1m30s"))
        assertEquals(13L, ProviderFailureSignals.parseDurationSeconds("12.5s"))
        assertEquals(3_723L, ProviderFailureSignals.parseDurationSeconds("1h2m3s"))
        assertEquals(0L, ProviderFailureSignals.parseDurationSeconds("0s"))
    }

    @Test fun aValueThatCannotBeReadIsNotAWait() {
        assertNull(ProviderFailureSignals.parseDurationSeconds(null))
        assertNull(ProviderFailureSignals.parseDurationSeconds(""))
        assertNull(ProviderFailureSignals.parseDurationSeconds("   "))
        assertNull(ProviderFailureSignals.parseDurationSeconds("-5"))
        assertNull(ProviderFailureSignals.parseDurationSeconds("-1m"))
        assertNull(ProviderFailureSignals.parseDurationSeconds("soon"))
        assertNull(ProviderFailureSignals.parseDurationSeconds("1m30"))
        assertNull(ProviderFailureSignals.parseDurationSeconds("2.5x"))
        assertNull(ProviderFailureSignals.parseDurationSeconds("1..5"))
    }

    // ---------------------------------------------------------------- Retry-After

    @Test fun retryAfterIsReadAsSecondsADecimalOrAnHttpDate() {
        val now = Instant.parse("2026-12-05T00:00:00Z").toEpochMilli()
        assertEquals(120L, ProviderFailureSignals.parseRetryAfterSeconds("120", now))
        assertEquals(3L, ProviderFailureSignals.parseRetryAfterSeconds("2.5", now))
        assertEquals(30L, ProviderFailureSignals.parseRetryAfterSeconds("Sat, 05 Dec 2026 00:00:30 GMT", now))
        assertEquals("a date already past means now", 0L,
            ProviderFailureSignals.parseRetryAfterSeconds("Fri, 04 Dec 2026 23:59:00 GMT", now))
        assertEquals("a Go duration is tolerated", 90L, ProviderFailureSignals.parseRetryAfterSeconds("1m30s", now))
        assertNull(ProviderFailureSignals.parseRetryAfterSeconds(null, now))
        assertNull(ProviderFailureSignals.parseRetryAfterSeconds("", now))
        assertNull(ProviderFailureSignals.parseRetryAfterSeconds("-3", now))
        assertNull(ProviderFailureSignals.parseRetryAfterSeconds("later", now))
    }

    // ---------------------------------------------------------------- the window decision

    @Test fun aHeaderWithNoNumbersIsStillTheConservativeDay() {
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY, ProviderFailureSignals.classify(429).kind)
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY,
            ProviderFailureSignals.classify(429, null, null, header(remainingRequests = 0)).kind)
    }

    @Test fun aShortRetryAfterIsAMinuteAndAlongOneIsADay() {
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, ProviderFailureSignals.classify(429, 30).kind)
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, ProviderFailureSignals.classify(429, 60).kind)
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY, ProviderFailureSignals.classify(429, 600).kind)
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE,
            ProviderFailureSignals.classify(429, null, null, header(retryAfterSeconds = 3)).kind)
    }

    @Test fun theResetWindowNamesTheWindowWhenTheBodyDoesNot() {
        // Groq/OpenRouter publish the time to the reset of each bucket and nothing in the body.
        val minute = ProviderFailureSignals.classify(429, null, null, header(resetTokensSeconds = 12))
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, minute.kind)
        assertEquals(12L, minute.retryAfterSeconds)

        val day = ProviderFailureSignals.classify(429, null, null, header(resetTokensSeconds = 3_600))
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY, day.kind)
        assertEquals(3_600L, day.retryAfterSeconds)
    }

    @Test fun theLongestNumberDecidesAndTheDayWaitIsTheLongOne() {
        // A short Retry-After next to a long token reset is that reset, not an instant retry.
        val mixed = ProviderFailureSignals.classify(429, 2, null, header(resetTokensSeconds = 90))
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY, mixed.kind)
        assertEquals(90L, mixed.retryAfterSeconds)
        // Two short windows stay a minute, but an unknown balance must not shorten the wait.
        val short = ProviderFailureSignals.classify(429, null, null,
            header(resetRequestsSeconds = 2, resetTokensSeconds = 55))
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, short.kind)
        assertEquals(55L, short.retryAfterSeconds)
    }

    @Test fun retryAfterIsNotShortenedByAnotherReset() {
        val signal = ProviderFailureSignals.classify(429, 30, null, header(resetTokensSeconds = 2))
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, signal.kind)
        assertEquals(30L, signal.retryAfterSeconds)
    }

    @Test fun aNonemptyDailyBucketDoesNotTurnTokenRefusalIntoDayCooldown() {
        val signal = ProviderFailureSignals.classify(429, 8, null, header(
            remainingRequests = 500, remainingTokens = 0,
            resetRequestsSeconds = 3_600, resetTokensSeconds = 7))
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, signal.kind)
        assertEquals(8L, signal.retryAfterSeconds)
    }

    @Test fun bothExhaustedBucketsMustHaveTimeToRecover() {
        val signal = ProviderFailureSignals.classify(429, null, null, header(
            remainingRequests = 0, remainingTokens = 0,
            resetRequestsSeconds = 2, resetTokensSeconds = 55))
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, signal.kind)
        assertEquals(55L, signal.retryAfterSeconds)
    }

    @Test fun positiveTokensMayStillBeInsufficientForTheRequest() {
        val signal = ProviderFailureSignals.classify(429, null, null, header(
            remainingRequests = 500, remainingTokens = 1,
            resetRequestsSeconds = 3_600, resetTokensSeconds = 7))
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, signal.kind)
        assertEquals(7L, signal.retryAfterSeconds)
    }

    @Test fun whatTheBodyNamesBeatsWhatTheHeadersSay() {
        val body = """{"error":{"code":429,"details":[{"violations":[
            {"quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}]}}"""
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY,
            ProviderFailureSignals.classify(429, null, body, header(resetTokensSeconds = 5)).kind)
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE,
            ProviderFailureSignals.classify(429, null, "tokens per minute (TPM) exceeded",
                header(resetTokensSeconds = 3_600)).kind)
    }

    @Test fun theOtherStatusesKeepTheirMeaning() {
        fun kind(status: Int, retry: Long? = null) = ProviderFailureSignals.classify(status, retry).kind
        assertEquals(ProviderFailureSignals.Kind.REQUEST_TOO_LARGE, kind(413))
        assertEquals(ProviderFailureSignals.Kind.UNAVAILABLE, kind(503, 5))
        assertEquals(ProviderFailureSignals.Kind.UNAVAILABLE, kind(500))
        assertEquals(ProviderFailureSignals.Kind.PAYMENT, kind(402))
        assertEquals(ProviderFailureSignals.Kind.AUTH, kind(401))
        assertEquals(ProviderFailureSignals.Kind.RETIRED, kind(404))
        assertEquals(ProviderFailureSignals.Kind.RETIRED, kind(410))
        assertEquals(ProviderFailureSignals.Kind.UNKNOWN, kind(400))
    }

    @Test fun aReplyWithoutHeaderNumbersSaysSoInsteadOfReportingZeros() {
        assertTrue(header().isEmpty)
        assertFalse(header(remainingRequests = 0).isEmpty)
        assertFalse("the token bucket size is a learned number too", header(limitTokens = 6_000).isEmpty)
        assertNull(header().remainingRequests)
        assertNull(header().limitTokens)
    }
}
