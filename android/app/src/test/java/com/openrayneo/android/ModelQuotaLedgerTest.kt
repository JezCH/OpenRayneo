// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One free bucket per quota scope (EDITH ledger §12-A, §12-D, user research 2026-12-04).
 *
 * Before this, the ledger, the cooldown, the learned input ceiling and the fail-closed state were
 * all keyed by the provider id. On Google that made a 20 RPD model and a 500 RPD model share one
 * day, on Groq it made the two GPT-OSS models share one, and a single 413 narrowed every model of
 * the provider. These tests pin the replacement: a bucket is a model (or a pool the sheet says is
 * shared), a day ends where the provider says it ends, and a refusal only teaches the bucket that
 * produced it.
 */
class ModelQuotaLedgerTest {
    private var now = Instant.parse("2026-12-04T12:00:00Z").toEpochMilli()
    private val custom = "custom-99999999-9999-9999-9999-999999999999"
    private val url = "https://api.examplefree.com/v1"

    // ---------------------------------------------------------------- fixtures

    private fun model(id: String, rpd: Int, rpm: Int = 100, tpm: Int = 200_000,
                      reset: String? = null, group: String? = null) = buildString {
        append("{\"id\": \"").append(id).append("\", \"aliases\": [], \"tier\": \"free\", \"status\": \"ACTIVE\", ")
        if (reset != null) append("\"reset\": \"").append(reset).append("\", ")
        if (group != null) append("\"quotaGroup\": \"").append(group).append("\", ")
        append("\"limits\": {\"rpm\": ").append(rpm).append(", \"tpm\": ").append(tpm)
            .append(", \"rpd\": ").append(rpd).append("}, ")
        append("\"sourceUrl\": \"https://examplefree.com/limits\", \"verifiedAt\": \"2026-12-04\"}")
    }

    private fun sheet(
        models: String,
        rule: String = "any",
        quotaScope: String = "model",
        reset: String? = null,
        providerLimits: String = "{\"rpm\": 30, \"tpm\": 8000, \"rpd\": 100, \"tpd\": 200000}"
    ) = CapabilityRegistry.parse(
        "{\"schema\": 3, \"updatedAt\": \"2026-12-04\", \"providers\": [" +
            "{\"id\": \"examplefree\", \"hosts\": [\"api.examplefree.com\"], \"supplyChain\": \"verified\", " +
            "\"freeModelRule\": \"$rule\", \"quotaScope\": \"$quotaScope\", " +
            (if (reset != null) "\"reset\": \"$reset\", " else "") +
            "\"note\": \"테스트\", \"limits\": $providerLimits, \"models\": [$models]}" +
            "], \"speech\": []}")

    private fun admission(sheet: CapabilityRegistry, store: DurableTextStore = DurableTextStore.None) =
        FreeModelAdmission({ now }, sheet.admissionProviders(), store)

    private fun route(a: FreeModelAdmission, model: String) = a.route(custom, url, model)

    private fun admitted(a: FreeModelAdmission, model: String, body: String = "hi", answer: Int = 16): FreeModelAdmission.Reservation {
        val outcome = a.admit(route(a, model), body, answer)
        assertTrue("$model 은 예약되어야 합니다: $outcome", outcome is FreeModelAdmission.Outcome.Managed)
        return (outcome as FreeModelAdmission.Outcome.Managed).reservation
    }

    private fun refusal(a: FreeModelAdmission, model: String, body: String = "hi", answer: Int = 16): String {
        val outcome = a.admit(route(a, model), body, answer)
        assertTrue("$model 은 거절되어야 합니다: $outcome", outcome is FreeModelAdmission.Outcome.Refused)
        return (outcome as FreeModelAdmission.Outcome.Refused).code
    }

    private fun twoModels(reset: String? = null, alphaRpd: Int = 2, betaRpd: Int = 5) =
        admission(sheet(model("alpha-1", alphaRpd, reset = reset) + ", " + model("beta-1", betaRpd, reset = reset)))

    // ---------------------------------------------------------------- day buckets

    @Test fun aSpentDayOnOneModelDoesNotStopItsSibling() {
        val a = twoModels()
        admitted(a, "alpha-1"); admitted(a, "alpha-1")
        assertEquals("requests-day", refusal(a, "alpha-1"))
        // The sibling's own day was never charged.
        admitted(a, "beta-1")
        assertEquals(2, a.quota("examplefree", "alpha-1")!!.dayRequests)
        assertEquals(1, a.quota("examplefree", "beta-1")!!.dayRequests)
        assertEquals("examplefree/alpha-1", a.quota("examplefree", "alpha-1")!!.scope)
    }

    @Test fun aRejectedPayloadNarrowsOnlyTheModelThatSentIt() {
        val a = sheet(model("alpha-1", 100, rpm = 30, tpm = 8_000) + ", " + model("beta-1", 100, rpm = 30, tpm = 8_000))
            .let { admission(it) }
        val big = "a".repeat(9_000)
        // The 8K TPM model refuses this one request.
        assertEquals("too-large", a.noteFailure(route(a, "alpha-1"), 413))
        assertEquals("too-large", refusal(a, "alpha-1", big))
        // A 413 is one request, not a day: it consumed no request of either model.
        assertEquals(0, a.quota("examplefree", "alpha-1")!!.dayRequests)
        assertEquals(0, a.quota("examplefree", "beta-1")!!.dayRequests)
        // The sibling never learned that ceiling and still takes the same body.
        admitted(a, "beta-1", big)
    }

    @Test fun aMinuteBucketCoolsOnlyItsOwnModelAndSurvivesASiblingSettle() {
        val a = twoModels()
        assertEquals("cooling-down", a.noteFailure(route(a, "alpha-1"), 429, 30))
        assertTrue(a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis > 0)
        assertEquals(0, a.quota("examplefree", "beta-1")!!.coolingRemainingMillis)
        val beta = admitted(a, "beta-1")
        a.settle(beta, FreeModelAdmission.Usage(10, 5))
        // A success on the sibling says nothing about the 429 the other model earned.
        assertTrue(a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis > 0)
        assertEquals("cooling-down", refusal(a, "alpha-1"))
    }

    @Test fun aDailyRefusalWaitsForTheProviderResetNotSixtySeconds() {
        val reset = "calendar-day:America/Los_Angeles"
        val a = admission(sheet(model("alpha-1", 20, reset = reset) + ", " + model("beta-1", 500, reset = reset),
            reset = reset))
        // Google names the metric in the body; this is a per-day bucket.
        val body = """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[
            {"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[
            {"quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}]}}"""
        assertEquals("cooling-down", a.noteFailure(route(a, "alpha-1"), 429, 60, body))
        // 60 seconds is what a flat rule would have waited; the provider resets at its midnight.
        val remaining = a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("하루 창은 60초보다 오래 기다려야 합니다: $remaining", remaining > 3_600_000)
        assertEquals(Instant.parse("2026-12-05T08:00:00Z").toEpochMilli(),
            a.quota("examplefree", "alpha-1")!!.dayResetAtMillis)
        assertEquals("cooling-down", refusal(a, "alpha-1"))
        // The model that still has its own day is not dragged into the wait.
        admitted(a, "beta-1")
        // At the provider's reset the bucket is usable again, without waiting a full 24 hours.
        now = Instant.parse("2026-12-05T08:00:01Z").toEpochMilli()
        admitted(a, "alpha-1")
    }

    @Test fun aDailyRetryAfterExtendingPastMidnightSurvivesRestart() {
        val reset = "calendar-day:America/Los_Angeles"
        val sheet = sheet(model("alpha-1", 20, reset = reset) + ", " + model("beta-1", 500, reset = reset),
            reset = reset)
        val store = MemoryStore()
        now = Instant.parse("2026-12-05T07:59:30Z").toEpochMilli()
        val first = admission(sheet, store)
        assertEquals("cooling-down", first.noteFailure(route(first, "alpha-1"), 429, 120, "requests per day"))
        assertEquals(120_000L, first.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
        now += 30_000
        val restarted = admission(sheet, store)
        assertEquals(90_000L, restarted.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
        assertEquals("cooling-down", refusal(restarted, "alpha-1"))
        admitted(restarted, "beta-1")
        now += 90_000
        admitted(restarted, "alpha-1")
    }

    @Test fun aCalendarRetryAfterIsBoundedByTheExistingSafetyCap() {
        val a = twoModels(reset = "calendar-day:America/Los_Angeles")
        now = Instant.parse("2026-12-05T07:59:30Z").toEpochMilli()
        assertEquals("cooling-down", a.noteFailure(route(a, "alpha-1"), 429, 604_800, "requests per day"))
        assertEquals(93_600_000L, a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
    }

    @Test fun aMinuteWindowIsReadFromTheProvidersOwnWords() {
        val a = twoModels()
        val body = """{"error":{"message":"Rate limit reached for model `openai/gpt-oss-120b` in organization
            `org-1` on tokens per minute (TPM): Limit 8000, Used 3328, Requested 6671"}}"""
        assertEquals("cooling-down", a.noteFailure(route(a, "alpha-1"), 429, null, body))
        val remaining = a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("분당 창은 하루를 기다리지 않습니다: $remaining", remaining <= 60_000)
        assertEquals(0, a.quota("examplefree", "beta-1")!!.coolingRemainingMillis)
    }

    @Test fun aCalendarDayComesBackAtItsLocalMidnightAndARollingDayDoesNot() {
        val reset = "calendar-day:America/Los_Angeles"
        val calendar = admission(sheet(model("alpha-1", 1, reset = reset), reset = reset))
        admitted(calendar, "alpha-1")
        // 23:59 in Los Angeles is still the same day.
        now = Instant.parse("2026-12-05T07:59:00Z").toEpochMilli()
        assertEquals("requests-day", refusal(calendar, "alpha-1"))
        // One second after local midnight the daily request is back.
        now = Instant.parse("2026-12-05T08:00:01Z").toEpochMilli()
        admitted(calendar, "alpha-1")

        val rolling = admission(sheet(model("alpha-1", 1)))
        now = Instant.parse("2026-12-04T12:00:00Z").toEpochMilli()
        admitted(rolling, "alpha-1")
        now = Instant.parse("2026-12-05T07:59:00Z").toEpochMilli()
        assertEquals("requests-day", refusal(rolling, "alpha-1"))
    }

    @Test fun aSharedGroupIsOneBucketBetweenTheModelsThatDeclareIt() {
        val a = admission(sheet(
            model("alpha-1", 3, group = "pool") + ", " + model("beta-1", 3, group = "pool")))
        assertEquals("examplefree#pool", a.quota("examplefree", "alpha-1")!!.scope)
        admitted(a, "alpha-1"); admitted(a, "alpha-1"); admitted(a, "beta-1")
        assertEquals("requests-day", refusal(a, "alpha-1"))
        assertEquals("requests-day", refusal(a, "beta-1"))
    }

    @Test fun aProviderThatSharesEverythingKeepsOnePool() {
        val a = admission(sheet(model("alpha-1", 2) + ", " + model("beta-1", 2), quotaScope = "provider",
            providerLimits = "{\"rpm\": 30, \"tpm\": 8000, \"rpd\": 2, \"tpd\": 200000}"))
        admitted(a, "alpha-1"); admitted(a, "beta-1")
        assertEquals("examplefree", a.quota("examplefree", "alpha-1")!!.scope)
        assertEquals("requests-day", refusal(a, "beta-1"))
        assertEquals("requests-day", refusal(a, "alpha-1"))
    }

    @Test fun anUnlistedModelFallsBackToTheProviderBudgetNotToAListedModelsDay() {
        val a = admission(sheet(model("alpha-1", 500)))
        // Not in the sheet: it gets the provider's conservative 100 RPD and its own bucket.
        assertEquals("examplefree", a.route(custom, url, "gamma-9").scope!!.id)
        assertEquals(100, a.route(custom, url, "gamma-9").limit!!.requestsPerDay)
        admitted(a, "alpha-1")
        assertEquals(0, a.quota("examplefree", "gamma-9")!!.dayRequests)
    }

    // ---------------------------------------------------------------- fail-closed states

    @Test fun aRetiredModelFailsClosedWithoutClosingItsSibling() {
        val a = twoModels()
        assertEquals("retired", a.noteFailure(route(a, "alpha-1"), 404))
        now += 2 * 86_400_000L
        assertEquals("retired", refusal(a, "alpha-1"))
        admitted(a, "beta-1")
        // Only an explicit user action reopens it.
        a.clearFailures("examplefree")
        admitted(a, "alpha-1")
    }

    @Test fun aServerErrorCoolsBrieflyAndDoesNotCloseTheModel() {
        val a = twoModels()
        assertEquals("unavailable", a.noteFailure(route(a, "alpha-1"), 503, 5))
        val remaining = a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("일시 장애는 짧게 기다립니다: $remaining", remaining in 1..5_000)
        assertNull(a.quota("examplefree", "alpha-1")!!.ineligible)
        now += 5_001
        admitted(a, "alpha-1")
        assertEquals(0, a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
    }

    @Test fun aStatusThisPolicyDoesNotKnowTeachesNothing() {
        val a = twoModels()
        assertNull(a.noteFailure(route(a, "alpha-1"), 400))
        assertNull(a.noteFailure(route(a, "alpha-1"), 200))
        assertEquals(0, a.quota("examplefree", "alpha-1")!!.coolingRemainingMillis)
        admitted(a, "alpha-1")
    }

    // ---------------------------------------------------------------- upgrade and restart

    @Test fun aProviderWideChargeFromAnEarlierBuildStillCountsForTheModelScope() {
        val store = MemoryStore(FreeBudgetLedgerCodec.encode(FreeBudgetLedgerCodec.State(
            now,
            mapOf("examplefree" to listOf(
                FreeBudgetLedgerCodec.Record(now - 1_000, 500, 1),
                FreeBudgetLedgerCodec.Record(now - 500, 400, 1))),
            emptyMap(), emptyMap(), emptyMap(), emptyMap())))
        val a = admission(sheet(model("alpha-1", 2) + ", " + model("beta-1", 2)), store)
        // The old provider-wide rows are the same spend the new model bucket would have recorded.
        assertEquals("requests-day", refusal(a, "alpha-1"))
        // Another model of the same provider saw that spend too: it is not handed a fresh day.
        assertEquals("requests-day", refusal(a, "beta-1"))
    }

    @Test fun aCooldownSurvivesARestartAtItsOwnScope() {
        val store = MemoryStore()
        val sheet = sheet(model("alpha-1", 20) + ", " + model("beta-1", 500))
        val first = admission(sheet, store)
        first.noteFailure(route(first, "alpha-1"), 429, 90)
        val restarted = admission(sheet, store)
        assertEquals("cooling-down", refusal(restarted, "alpha-1"))
        admitted(restarted, "beta-1")
    }

    @Test fun aDayWaitSurvivesARestartWithoutBeingClampedToAnHour() {
        val store = MemoryStore()
        val reset = "calendar-day:America/Los_Angeles"
        val sheet = sheet(model("alpha-1", 20, reset = reset), reset = reset)
        val first = admission(sheet, store)
        first.noteFailure(route(first, "alpha-1"), 429, null,
            """{"error":{"details":[{"violations":[{"quotaId":"GenerateRequestsPerDay"}]}]}}""")
        val restarted = admission(sheet, store)
        val remaining = restarted.quota("examplefree", "alpha-1")!!.coolingRemainingMillis
        assertTrue("재시작이 하루 대기를 1시간으로 줄이면 안 됩니다: $remaining", remaining > 3_600_000)
        assertEquals("cooling-down", refusal(restarted, "alpha-1"))
    }

    @Test fun theStoredPayloadKeepsScopesApartAndHoldsNoText() {
        val store = MemoryStore()
        val a = admission(sheet(model("alpha-1", 20) + ", " + model("beta-1", 500)), store)
        admitted(a, "alpha-1", body = "회사 기밀 대화 내용입니다")
        val saved = checkNotNull(store.payload)
        assertTrue(saved.contains("charge=examplefree/alpha-1,"))
        assertFalse(saved.contains("기밀"))
        assertTrue(saved.contains(FreeBudgetLedgerCodec.HEADER))
        // Only the model that spent has a row.
        assertFalse(saved.contains("charge=examplefree/beta-1,"))
    }

    private class MemoryStore(var payload: String? = null) : DurableTextStore {
        override fun read(): String? = payload
        override fun write(payload: String) { this.payload = payload }
    }

    // ---------------------------------------------------------------- the signal reader

    @Test fun theSignalReaderSplitsTheStatusesTheRouterMustTreatDifferently() {
        fun kind(status: Int, retry: Long? = null, body: String? = null) =
            ProviderFailureSignals.classify(status, retry, body).kind
        assertEquals(ProviderFailureSignals.Kind.REQUEST_TOO_LARGE, kind(413))
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, kind(429, 30))
        assertEquals(ProviderFailureSignals.Kind.RATE_MINUTE, kind(429, null, "requests per minute (RPM) exceeded"))
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY, kind(429, null, "free-models-per-day limit"))
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY, kind(429, 600))
        // Nothing said at all: a day wait, the conservative direction.
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY, kind(429))
        assertEquals(ProviderFailureSignals.Kind.UNAVAILABLE, kind(503))
        assertEquals(ProviderFailureSignals.Kind.UNAVAILABLE, kind(500))
        assertEquals(ProviderFailureSignals.Kind.PAYMENT, kind(402))
        assertEquals(ProviderFailureSignals.Kind.AUTH, kind(401))
        assertEquals(ProviderFailureSignals.Kind.RETIRED, kind(404))
        assertEquals(ProviderFailureSignals.Kind.RETIRED, kind(410))
        assertEquals(ProviderFailureSignals.Kind.UNKNOWN, kind(400))
        // A day metric named beside a retry delay still wins: waiting a minute would 429 again.
        assertEquals(ProviderFailureSignals.Kind.RATE_DAY,
            kind(429, 20, "You exceeded your quota: requests per day (RPD)"))
    }

    @Test fun aListedProviderRefusesAModelTheSheetNeverVerified() {
        val sheet = CapabilityRegistry.parse(CapabilityRegistry.BUNDLED_JSON)
        val a = FreeModelAdmission({ now }, sheet.admissionProviders())
        val free = a.route(custom, "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite")
        assertEquals(FreeModelAdmission.Kind.FREE, free.kind)
        assertEquals("gemini/gemini-3.5-flash-lite", free.scope!!.id)
        for (paid in listOf("gemini-4-carbon", "gemini-4-argon", "gemini-3.1-pro", "some-random-model")) {
            val route = a.route(custom, "https://generativelanguage.googleapis.com/v1beta/openai", paid)
            assertEquals("$paid 은 무료 적격성 근거가 없습니다", FreeModelAdmission.Kind.BLOCKED, route.kind)
            assertEquals("blocked", (a.admit(route, "hi") as FreeModelAdmission.Outcome.Refused).code)
        }
        assertNotNull(sheet.model("gemini", "gemini-4-hydrogen"))
    }
}
