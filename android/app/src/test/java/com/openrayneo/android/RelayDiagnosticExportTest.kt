// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The explicit AI task export is what the user hands over when a turn misbehaved. A phone-side
 * (direct) turn used to keep no answer, so its `A:` line was empty — indistinguishable from a
 * request that was never answered or one that failed. These tests pin the three states apart and
 * keep the rows that must not carry text out of the export at all.
 */
class RelayDiagnosticExportTest {
    private fun answer(state: String, text: String?, retained: Boolean = true) =
        RelayDiagnosticExport.answer(state, text, retained)

    private fun block(state: String = RelayOutboxPolicy.COMPLETED, text: String? = null,
                      retained: Boolean = true) = RelayDiagnosticExport.turn(
        createdAt = 1_796_315_000_000L, kind = "hint", state = state, direct = true, delivered = true,
        question = "강남역까지 걸어서 안내해줘", answer = text, retained = retained)

    @Test fun aDirectTurnExportsTheAnswerItGaveTheCaller() {
        assertEquals("도보 24분, 1.8km입니다.", answer(RelayOutboxPolicy.COMPLETED, "도보 24분, 1.8km입니다."))
        assertTrue(block(text = "도보 24분, 1.8km입니다.").endsWith("A: 도보 24분, 1.8km입니다."))
    }

    @Test fun aFailedTurnSaysSoInsteadOfPrintingAnEmptyAnswer() {
        assertEquals("${RelayDiagnosticExport.UNKEPT} · 요청 실패", answer(RelayOutboxPolicy.FAILED, null))
    }

    @Test fun aCompletedTurnWithoutTextIsNotReadAsALayoutAccident() {
        assertEquals("${RelayDiagnosticExport.UNKEPT} · 빈 답변", answer(RelayOutboxPolicy.COMPLETED, "   "))
    }

    @Test fun aTurnThatEndedInAnotherStateNamesThatState() {
        assertEquals("${RelayDiagnosticExport.UNKEPT} · cancelled", answer(RelayOutboxPolicy.CANCELLED, null))
        assertEquals("${RelayDiagnosticExport.UNKEPT} · unknown", answer(RelayOutboxPolicy.UNKNOWN, null))
        assertEquals("${RelayDiagnosticExport.UNKEPT} · running", answer(RelayOutboxPolicy.RUNNING, null))
    }

    @Test fun aMemoryAttachedTurnKeepsNoAnswerEvenWhenExported() {
        assertEquals("${RelayDiagnosticExport.UNKEPT} · 기억 첨부 또는 기록 제외 요청",
            answer(RelayOutboxPolicy.COMPLETED, "기억을 인용한 답", retained = false))
        assertFalse(block(text = "기억을 인용한 답", retained = false).contains("기억을 인용한 답"))
    }

    @Test fun noExportedTurnEverLeavesTheAnswerLineEmpty() {
        val rows = listOf(
            block(), block(text = " "), block(state = RelayOutboxPolicy.FAILED),
            block(state = RelayOutboxPolicy.CANCELLED), block(state = RelayOutboxPolicy.UNKNOWN),
            block(text = "답", retained = false))
        rows.forEach { row ->
            val line = row.substringAfterLast('\n')
            assertTrue("빈 A 줄: $row", line.length > "A: ".length)
            assertTrue("A 줄이 답을 구분하지 않음: $row", line.startsWith("A: ${RelayDiagnosticExport.UNKEPT}") ||
                line.length > "A: ${RelayDiagnosticExport.UNKEPT}".length)
        }
    }

    @Test fun theExportFilterKeepsItsExistingBoundary() {
        // A native task is exported; a task the Agent queued from its own source is not.
        assertTrue(RelayDiagnosticExport.exportable("task", false, "", false, "", false))
        assertTrue(RelayDiagnosticExport.exportable("task", true, "NATIVE", false, "", false))
        assertFalse(RelayDiagnosticExport.exportable("task", true, "AGENT", false, "", false))
        // Past-transcript backfill never leaves the phone.
        assertFalse(RelayDiagnosticExport.exportable("task", false, "", true, "", false))
        // An explicit question is exported only when the caller kept its history.
        assertTrue(RelayDiagnosticExport.exportable("hint", true, "NATIVE", false, "explicit_question", true))
        assertFalse(RelayDiagnosticExport.exportable("hint", true, "NATIVE", false, "explicit_question", false))
        // Passive, ambient and diagnostic turns stay out.
        assertFalse(RelayDiagnosticExport.exportable("hint", true, "ALWAYS_ON", false, "", true))
        assertFalse(RelayDiagnosticExport.exportable("hint", true, "REALTIME", false, "", true))
        assertFalse(RelayDiagnosticExport.exportable("hint", true, "NATIVE", false, "agent_probe", true))
        assertFalse(RelayDiagnosticExport.exportable("hint", true, "NATIVE", false, "record_followup", true))
    }

    @Test fun requestEvidenceKeepsToolResultAndFailureOnTheSameRowWithoutPayload() {
        val evidence = RelayDiagnosticExport.Evidence()
        val step = evidence.startTool("native_navigation_start", true)
        evidence.toolReturned(step, true, mapOf("started" to false, "pending" to true, "private" to true))
        evidence.failed(IllegalStateException("HTTP 429 secret server body"))
        val metadata = evidence.render("glasses-native")
        val row = RelayDiagnosticExport.turn(1L, "hint", "failed", true, false, "질문", null, true, metadata)
        assertTrue(row.contains("source=glasses-native"))
        assertTrue(row.contains("directFailure=http-429"))
        assertTrue(row.contains("native_navigation_start:returned(started=false,pending=true)"))
        assertFalse(row.contains("secret"))
        assertFalse(row.contains("private"))
        assertTrue(row.endsWith("A: ${RelayDiagnosticExport.UNKEPT} · 요청 실패"))
    }

    @Test fun modelTimingSeparatesHeadersFirstDeltaFinalAndTurnCancellation() {
        var now = 100L
        val timing = RelayDiagnosticExport.ModelTiming { now }
        val first = timing.begin()
        now += 20L; timing.headers(first)
        now += 30L; timing.output(first, true)
        now += 40L; timing.output(first, false); timing.end(first, success = true, cancelled = false)
        val second = timing.begin()
        now += 15L; timing.headers(second)
        timing.endTurn(150L)
        now += 10L; timing.end(second, success = false, cancelled = true)
        timing.end(first, success = false, cancelled = true)
        timing.endTurn(500L)
        assertTrue(timing.begin() == null)
        val row = timing.render()
        assertTrue(row.contains("modelCalls=2 modelCallsOmitted=0 directTurnMs=150"))
        assertTrue(row.contains("modelCall1=response-validated(headersMs=20,firstOutputMs=50,outputKind=delta,totalMs=90)"))
        assertTrue(row.contains("modelCall2=cancelled(headersMs=15,firstOutputMs=unobserved,outputKind=none,totalMs=25)"))
        val other = RelayDiagnosticExport.ModelTiming { now }
        repeat(15) { other.begin() }
        assertTrue(other.render().contains("modelCalls=12 modelCallsOmitted=3"))
        assertFalse(RelayDiagnosticExport.Evidence(true).render("other").contains("modelCalls="))
    }

    @Test fun evidenceBoundAndUnknownToolDoNotExposeTextOrClaimExecution() {
        val evidence = RelayDiagnosticExport.Evidence()
        val step = evidence.startTool("private payload", false)
        evidence.toolReturned(step, false, emptyMap())
        repeat(14) { evidence.startTool("device_read", true) }
        val line = evidence.render("phone-explicit")
        assertTrue(line.contains("toolSteps=12 toolStepsOmitted=3"))
        assertTrue(line.contains("other:failure-or-rejected"))
        assertTrue(line.contains("device_read:pending-or-unobserved"))
        assertFalse(line.contains("private payload"))
        assertTrue(RelayDiagnosticExport.Evidence(true).render("other").contains("restored-no-live-trace"))
    }

    @Test fun mixedOrUnknownNativeSpeechStaysMetadataOnlyDespiteHistoryEnvelope() {
        assertFalse(RelayDiagnosticExport.exportable("hint", true, "NATIVE", false, "explicit_question", true, textAllowed = false))
        assertTrue(RelayDiagnosticExport.exportable("hint", true, "NATIVE", false, "explicit_question", true, textAllowed = true))
        assertFalse(RelayDiagnosticExport.exportable("task", true, "NATIVE", false, "", false, textAllowed = false))
        assertTrue(RelayDiagnosticExport.exportable("task", false, "", false, "", false))
        assertFalse(RelayDiagnosticExport.exportable("task", true, "AGENT", false, "", false))
    }

    @Test fun explicitExportRejectsBackfillAndNonExplicitSourceEvenWithHistory() {
        assertFalse(RelayDiagnosticExport.exportable("hint", true, "NATIVE", true, "explicit_question", true))
        assertFalse(RelayDiagnosticExport.exportable("hint", true, "REALTIME", false, "explicit_question", true))
        assertTrue(RelayDiagnosticExport.exportable("hint", true, "", false, "explicit_question", true))
        assertEquals("korean-wake-entry-unknown", RelayDiagnosticExport.source("hint", true, "", "korean_wake"))
        assertEquals("glasses-korean-wake", RelayDiagnosticExport.source("hint", true, "", "korean_wake", RelayDiagnosticExport.WakeEntry.DEDICATED))
        assertEquals("ambient-explicit-wake", RelayDiagnosticExport.source("hint", true, "", "korean_wake", RelayDiagnosticExport.WakeEntry.AMBIENT))
        assertEquals("phone-explicit", RelayDiagnosticExport.source("hint", true, "", "explicit_question"))
        assertEquals("task-no-source", RelayDiagnosticExport.source("task", false, "", ""))
    }

    @Test fun localFindingSeparatesReplyCompletionFromToolEffectsAndFailure() {
        val evidence = RelayDiagnosticExport.Evidence()
        assertTrue(evidence.finding("completed", false).contains("delivery not observed"))
        assertTrue(evidence.finding("completed", true).contains("physical HUD"))
        val step = evidence.startTool("native_navigation_start", true)
        assertTrue(evidence.finding("completed", true).contains("incomplete"))
        evidence.toolReturned(step, false, emptyMap())
        assertTrue(evidence.finding("completed", true).contains("failed or was rejected"))
        evidence.failed(IllegalStateException("HTTP 429 private text"))
        assertTrue(evidence.finding("failed", false).contains("quota"))
        assertFalse(evidence.finding("failed", false).contains("private text"))
        assertTrue(evidence.finding("unknown", false).contains("before any retry"))
        assertTrue(evidence.finding("cancelled", false).contains("may still have executed"))
    }

    @Test fun theStageLineKeepsItsFixedVocabulary() {
        assertEquals("at=1796315000000 kind=hint state=completed direct=true delivered=true",
            RelayDiagnosticExport.stage(1_796_315_000_000L, "hint", "completed", true, true))
    }

    @Test fun aTurnBlockKeepsTheExistingThreeLineShape() {
        val lines = block(text = "답").lines()
        assertEquals(3, lines.size)
        assertTrue(lines[0].startsWith("at="))
        assertEquals("Q: 강남역까지 걸어서 안내해줘", lines[1])
        assertEquals("A: 답", lines[2])
    }

    @Test fun theExportedQuestionAndAnswerStayBounded() {
        val row = block(text = "가".repeat(9_000))
        assertEquals(RelayDiagnosticExport.ANSWER_CHARS, row.substringAfterLast("A: ").length)
        val long = RelayDiagnosticExport.turn(1L, "task", "completed", false, true,
            "나".repeat(9_000), null, true)
        assertEquals(RelayDiagnosticExport.QUESTION_CHARS, long.substringAfterLast("Q: ").substringBefore('\n').length)
    }
    @Test fun timingUsesMonotonicRequestOffsetsAndDoesNotInventMissingBoundaries() {
        var now = 1000L
        val e = RelayDiagnosticExport.Evidence(clockMs = { now })
        val b = RelayDiagnosticExport.Evidence.Boundary.DIRECT_SUBMIT
        now = 1010L; e.mark(b)
        now = 1020L
        val tool = e.startTool("device_read", true)
        now = 1070L; e.toolReturned(tool, true, emptyMap())
        now = 1080L; e.mark(b)
        e.mark(RelayDiagnosticExport.Evidence.Boundary.DIRECT_RETURN)
        now = 1095L; e.mark(RelayDiagnosticExport.Evidence.Boundary.DIRECT_SETTLED)
        val pending = e.render("phone-explicit")
        assertTrue(pending.contains("directSubmitMs=10"))
        assertTrue(pending.contains("directReturnMs=80"))
        assertTrue(pending.contains("directSettledMs=95"))
        assertTrue(pending.contains("callbackReturnMs=unobserved"))
        assertTrue(pending.contains("step1StartMs=20 step1ReturnMs=70 step1ElapsedMs=50"))
        now = 1100L; e.mark(RelayDiagnosticExport.Evidence.Boundary.CALLBACK_RETURN)
        assertTrue(e.render("phone-explicit").contains("callbackReturnMs=100"))
        val restored = RelayDiagnosticExport.Evidence(true) { now }
        restored.mark(b)
        assertTrue(restored.render("other").contains("timing=unavailable-after-restart"))
        assertFalse(restored.render("other").contains("directSubmitMs="))
    }

}
