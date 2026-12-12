// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G1-A2: the free-model budget ledger and its 429 cooldown must outlive the process.
 *
 * The cases below are the restart, corruption, clock and storage boundaries listed in the
 * EDITH ledger for this slice: spend keeps counting after a restart, a refused ledger fails
 * closed instead of starting from zero, a clock that moved backwards cannot erase spend, and a
 * failed write refuses the request rather than letting it leave the phone unrecorded.
 */
class FreeBudgetPersistenceTest {
    private var now = 1_700_000_000_000L
    private val custom = "custom-12345678-1234-1234-1234-123456789abc"

    private class MemoryStore(var payload: String? = null) : DurableTextStore {
        var failRead = false
        var failWrite = false
        override fun read(): String? {
            if (failRead) throw IOException("읽기 실패")
            return payload
        }
        override fun write(payload: String) {
            if (failWrite) throw IOException("쓰기 실패")
            this.payload = payload
        }
    }

    private fun admission(store: DurableTextStore, limit: FreeModelAdmission.Limit = FreeModelAdmission.Limit(10, 0, 100, 0)) =
        FreeModelAdmission({ now }, mapOf("api.groq.com" to FreeModelAdmission.Provider("groq", limit, "테스트 한도")), store)

    private fun route(a: FreeModelAdmission) = a.route(custom, "https://api.groq.com/openai/v1", "openai/gpt-oss-120b")

    private fun managed(a: FreeModelAdmission, body: String = "안녕하세요", answer: Int = 16): FreeModelAdmission.Reservation {
        val outcome = a.admit(route(a), body, answer)
        assertTrue("예약되어야 합니다: $outcome", outcome is FreeModelAdmission.Outcome.Managed)
        return (outcome as FreeModelAdmission.Outcome.Managed).reservation
    }

    private fun refused(a: FreeModelAdmission, body: String = "안녕하세요"): String {
        val outcome = a.admit(route(a), body, 16)
        assertTrue("거절되어야 합니다: $outcome", outcome is FreeModelAdmission.Outcome.Refused)
        return (outcome as FreeModelAdmission.Outcome.Refused).code
    }

    @Test fun dailySpendSurvivesRestartAndStillStopsTheNextRequest() {
        val store = MemoryStore()
        val first = admission(store, FreeModelAdmission.Limit(10, 0, 2, 0))
        managed(first)
        managed(first)
        assertEquals(2, first.snapshot("groq").dayRequests)

        val restarted = admission(store, FreeModelAdmission.Limit(10, 0, 2, 0))
        assertEquals(2, restarted.snapshot("groq").dayRequests)
        assertEquals("requests-day", refused(restarted))
    }

    @Test fun eachRestartKeepsCounting() {
        val store = MemoryStore()
        repeat(3) { admission(store, FreeModelAdmission.Limit(10, 0, 100, 0)).let { managed(it) } }
        assertEquals(3, admission(store).snapshot("groq").dayRequests)
    }

    @Test fun reportedUsageIsWhatSurvivesRestart() {
        val store = MemoryStore()
        val first = admission(store)
        val reservation = managed(first)
        first.settle(reservation, FreeModelAdmission.Usage(100, 20))
        assertEquals(120, first.snapshot("groq").dayTokens)

        val restarted = admission(store)
        assertEquals(120, restarted.snapshot("groq").dayTokens)
        assertEquals(1, restarted.snapshot("groq").dayRequests)
    }

    @Test fun missingUsageKeepsTheReservationAfterRestart() {
        val store = MemoryStore()
        val first = admission(store)
        val reservation = managed(first)
        first.settle(reservation, null)
        val reserved = first.snapshot("groq").dayTokens

        val restarted = admission(store)
        assertEquals(reserved, restarted.snapshot("groq").dayTokens)
        assertEquals(1, restarted.snapshot("groq").unknownUsage)
    }

    @Test fun aRepeatedSettleDoesNotCountTheSameUsageTwice() {
        val a = admission(MemoryStore())
        val reservation = managed(a)
        a.settle(reservation, FreeModelAdmission.Usage(100, 20))
        a.settle(reservation, FreeModelAdmission.Usage(9_000, 9_000))
        assertEquals(120, a.snapshot("groq").dayTokens)
    }

    @Test fun cooldownFromA429SurvivesRestartAndExpires() {
        val store = MemoryStore()
        val first = admission(store)
        assertEquals("cooling-down", first.noteFailure(route(first), 429, 90))

        val restarted = admission(store)
        assertEquals("cooling-down", refused(restarted))
        now += 91_000
        managed(admission(store))
    }

    @Test fun aPaymentRequirementSurvivesRestartUntilTheUserActs() {
        val store = MemoryStore()
        val first = admission(store)
        assertEquals("payment", first.noteFailure(route(first), 402))

        val restarted = admission(store)
        assertEquals("payment", refused(restarted))
        assertEquals("payment", refused(restarted))
    }

    @Test fun learnedInputCeilingSurvivesRestart() {
        val store = MemoryStore()
        val first = admission(store, FreeModelAdmission.Limit(10, 8_000, 100, 0))
        first.noteFailure(route(first), 413)
        val ceiling = first.snapshot("groq").let { 4_000 } // upper bound of the halved learned ceiling
        val restarted = admission(store, FreeModelAdmission.Limit(10, 8_000, 100, 0))
        assertEquals("too-large", refused(restarted, "가".repeat(ceiling + 10)))
    }

    @Test fun aLearnedDailyLimitSurvivesRestartAndStillRefusesAtThatNumber() {
        val store = MemoryStore()
        val first = admission(store)
        first.noteRateLimitHeaders(route(first),
            ProviderFailureSignals.RateLimitHeaders(limitRequests = 2, resetRequestsSeconds = 3_600))
        assertEquals(2, first.quota("groq", "openai/gpt-oss-120b")!!.limit.requestsPerDay)

        // The first request after a restart is exactly the one the sheet's 100 used to let
        // through to a 429, so the learned number has to be in the stored payload.
        val restarted = admission(store)
        assertEquals(2, restarted.quota("groq", "openai/gpt-oss-120b")!!.limit.requestsPerDay)
        managed(restarted)
        managed(restarted)
        assertEquals("requests-day", refused(restarted))
    }

    @Test fun aDailyLimitTheProviderRestoredIsForgottenAndStaysForgottenAfterRestart() {
        val store = MemoryStore()
        val first = admission(store)
        first.noteRateLimitHeaders(route(first),
            ProviderFailureSignals.RateLimitHeaders(limitRequests = 2, resetRequestsSeconds = 3_600))
        assertEquals(2, first.quota("groq", "openai/gpt-oss-120b")!!.limit.requestsPerDay)

        // The free tier was raised again: the reply publishes the sheet's own number.
        first.noteRateLimitHeaders(route(first),
            ProviderFailureSignals.RateLimitHeaders(limitRequests = 100, resetRequestsSeconds = 3_600))
        assertEquals(100, first.quota("groq", "openai/gpt-oss-120b")!!.limit.requestsPerDay)
        assertFalse(checkNotNull(store.payload).contains("daily="))

        assertEquals(100, admission(store).quota("groq", "openai/gpt-oss-120b")!!.limit.requestsPerDay)
    }

    @Test fun aPayloadWrittenBeforeTheLearnedDailyLineStillLoads() {
        val older = FreeBudgetLedgerCodec.encode(FreeBudgetLedgerCodec.State(
            now, mapOf("groq" to listOf(FreeBudgetLedgerCodec.Record(now - 1_000, 500, 1))),
            emptyMap(), emptyMap(), emptyMap(), emptyMap()))
        assertFalse(older.contains("daily="))

        val restored = admission(MemoryStore(older))
        assertEquals(1, restored.snapshot("groq").dayRequests)
        assertEquals(100, restored.quota("groq", "openai/gpt-oss-120b")!!.limit.requestsPerDay)
        managed(restored)
    }

    @Test fun aCorruptLedgerFailsClosedInsteadOfResettingTheDay() {
        val store = MemoryStore("openrayneo-free-budget/1\nwritten=1\n이건 우리가 쓴 장부가 아님\n")
        val a = admission(store)
        assertTrue(a.snapshot("groq").ledgerBroken)
        assertEquals("ledger", refused(a))
        // Only an explicit user action may start over.
        a.resetAfterUserAction()
        assertFalse(a.snapshot("groq").ledgerBroken)
        managed(a)
    }

    @Test fun aTruncatedLedgerFailsClosed() {
        val store = MemoryStore("openrayneo-free-budget/1\ncharge=groq,")
        assertEquals("ledger", refused(admission(store)))
    }

    @Test fun anUnreadableStoreFailsClosed() {
        val store = MemoryStore().apply { failRead = true }
        assertEquals("ledger", refused(admission(store)))
    }

    @Test fun aFailedWriteRefusesThatRequestAndLeavesNoCharge() {
        val store = MemoryStore().apply { failWrite = true }
        val a = admission(store)
        assertEquals("ledger-write", refused(a))
        assertEquals(0, a.snapshot("groq").dayRequests)

        store.failWrite = false
        managed(a)
        assertEquals(1, a.snapshot("groq").dayRequests)
        assertEquals(1, admission(store).snapshot("groq").dayRequests)
    }

    @Test fun aClockThatMovedBackwardsChargesTheRecordToThisMinuteInsteadOfDroppingIt() {
        val store = MemoryStore()
        managed(admission(store, FreeModelAdmission.Limit(1, 0, 100, 0)))
        now -= 3_600_000
        val restarted = admission(store, FreeModelAdmission.Limit(1, 0, 100, 0))
        assertEquals("requests-minute", refused(restarted))
        now += 61_000
        managed(admission(store, FreeModelAdmission.Limit(1, 0, 100, 0)))
    }

    @Test fun aChargeOlderThanADayIsNotCountedAfterRestart() {
        val store = MemoryStore(FreeBudgetLedgerCodec.encode(FreeBudgetLedgerCodec.State(
            now, mapOf("groq" to listOf(FreeBudgetLedgerCodec.Record(now - 86_400_001, 5_000, 1))),
            emptyMap(), emptyMap(), emptyMap(), emptyMap())))
        assertEquals(0, admission(store).snapshot("groq").dayRequests)
    }

    @Test fun clearingFailuresAfterAnEditIsAlsoDurable() {
        val store = MemoryStore()
        val first = admission(store)
        first.noteFailure(route(first), 429, 120)
        first.clearFailures("groq")
        managed(admission(store))
    }

    @Test fun theStoredPayloadHoldsNoKeyUrlOrConversation() {
        val store = MemoryStore()
        val a = admission(store)
        managed(a, body = "회사 기밀 대화 내용입니다")
        val saved = checkNotNull(store.payload)
        assertFalse(saved.contains("기밀"))
        assertFalse(saved.contains("http"))
        assertFalse(saved.contains("sk-"))
        assertTrue(saved.startsWith(FreeBudgetLedgerCodec.HEADER))
    }

    @Test fun theFileStoreReplacesAtomicallyAndLeavesNoTempFile() {
        val directory = Files.createTempDirectory("free-budget").toFile()
        try {
            val file = File(directory, "nested/free_budget_ledger.txt")
            val store = FileDurableTextStore(file)
            assertNull(store.read())
            val first = FreeBudgetLedgerCodec.encode(FreeBudgetLedgerCodec.State(1, emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap()))
            val second = FreeBudgetLedgerCodec.encode(FreeBudgetLedgerCodec.State(2, emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap()))
            store.write(first)
            assertEquals(first, store.read())
            store.write(second)
            assertEquals(second, store.read())
            assertFalse(File(file.parentFile, file.name + ".tmp").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun aFileLedgerLeftByAnOlderRunGovernsTheNextAdmission() {
        val directory = Files.createTempDirectory("free-budget").toFile()
        try {
            val store = FileDurableTextStore(File(directory, "free_budget_ledger.txt"))
            val first = admission(store, FreeModelAdmission.Limit(10, 0, 1, 0))
            managed(first)
            val restarted = admission(store, FreeModelAdmission.Limit(10, 0, 1, 0))
            assertEquals("requests-day", refused(restarted))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun theCodecRoundTripsAndRejectsAnythingElse() {
        val state = FreeBudgetLedgerCodec.State(
            now,
            mapOf("groq" to listOf(FreeBudgetLedgerCodec.Record(now, 1_200, 1), FreeBudgetLedgerCodec.Record(now, -300, 0))),
            mapOf("groq" to now + 60_000),
            mapOf("groq" to 4_000),
            mapOf("gemini" to "auth"),
            mapOf("openrouter" to 2),
            mapOf("groq" to 14))
        assertEquals(state, FreeBudgetLedgerCodec.decode(FreeBudgetLedgerCodec.encode(state)))
        for (broken in listOf(
            "",
            "openrayneo-free-budget/1",
            "openrayneo-free-budget/1\nwritten=1\nwat=1",
            "openrayneo-free-budget/1\nwritten=1\ncharge=groq,1,2",
            "openrayneo-free-budget/1\nwritten=1\ncool=groq,-1",
            "openrayneo-free-budget/1\nwritten=1\nineligible=groq,unknown",
            "openrayneo-free-budget/1\nwritten=1\ndaily=groq,0",
            "openrayneo-free-budget/1\nwritten=1\ndaily=groq",
            "openrayneo-free-budget/1\nwritten=1\ndaily=groq,99999999999",
            "openrayneo-free-budget/2\nwritten=1"
        )) {
            assertTrue("거절되어야 합니다: $broken", runCatching { FreeBudgetLedgerCodec.decode(broken) }.isFailure)
        }
        assertTrue(runCatching {
            FreeBudgetLedgerCodec.encode(state.copy(records = mapOf("a,b" to emptyList())))
        }.isFailure)
        assertTrue("한도 0은 쓸 수 없습니다", runCatching {
            FreeBudgetLedgerCodec.encode(state.copy(dailyLimit = mapOf("groq" to 0)))
        }.isFailure)
        val tooMany = buildString {
            append(FreeBudgetLedgerCodec.HEADER).append('\n').append("written=1\n")
            repeat(FreeBudgetLedgerCodec.MAX_PROVIDERS * 4 + 1) { append("daily=p").append(it).append(",5\n") }
        }
        assertTrue("공급자 상한을 넘으면 거절합니다", runCatching { FreeBudgetLedgerCodec.decode(tooMany) }.isFailure)
    }
}
