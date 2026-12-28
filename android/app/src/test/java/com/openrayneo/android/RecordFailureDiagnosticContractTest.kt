package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class RecordFailureDiagnosticContractTest {
    private val stages = linkedMapOf(
        "ASR" to DiagnosticIncidentKind.RECORD_ASR_FAILURE,
        "LIVE_UNAVAILABLE" to DiagnosticIncidentKind.RECORD_LIVE_UNAVAILABLE,
        "CAPTURE_START" to DiagnosticIncidentKind.RECORD_CAPTURE_START_FAILURE,
        "BACKLOG" to DiagnosticIncidentKind.RECORD_BACKLOG_FAILURE,
        "PROCESSING" to DiagnosticIncidentKind.RECORD_PROCESSING_FAILURE,
        "INPUT_LOSS" to DiagnosticIncidentKind.RECORD_INPUT_LOSS,
        "TRANSPORT" to DiagnosticIncidentKind.RECORD_TRANSPORT_FAILURE,
        "METADATA" to DiagnosticIncidentKind.RECORD_METADATA_FAILURE,
        "RAW_WRITE" to DiagnosticIncidentKind.RECORD_RAW_WRITE_FAILURE,
        "REPLAY" to DiagnosticIncidentKind.RECORD_REPLAY_FAILURE,
        "REPORTED" to DiagnosticIncidentKind.RECORD_REPORTED_ERROR
    )

    @Test fun stageKindsMatchProducerVocabulary() {
        for ((stage, kind) in stages) {
            for (source in listOf("REALTIME", "NATIVE", "ALWAYS_ON")) {
                assertEquals(kind, DiagnosticIncidentKind.classify("recording-failure", "source=$source stage=$stage"))
            }
            assertEquals("recording", kind.node)
            assertEquals("event", kind.countMode)
        }
        for (detail in listOf("", "source=REALTIME", "source=REALTIME stage=UNRECOGNIZED", "source=REALTIME stage=asr")) {
            assertNull(DiagnosticIncidentKind.classify("recording-failure", detail))
        }
    }

    @Test fun persistedEventCountsRemainSeparateFromErrorSnapshot() {
        val journal = DiagnosticIncidentJournal()
        stages.keys.forEachIndexed { index, stage ->
            journal.observe(1000L + index, "recording-failure", "source=REALTIME stage=$stage", 3859)
            journal.observe(2000L + index, "recording-failure", "source=NATIVE stage=$stage", 3860)
        }
        journal.observe(3000, "recording", "error=true", 3860, true)
        journal.observe(3001, "recording", "error=true", 3860, true)
        val restored = DiagnosticIncidentJournal(journal.json())
        val report = restored.export()
        val view = requireNotNull(DiagnosticIncidentJournal.readReport(report))
        assertEquals(12, view.rows.size)
        assertFalse(view.priorLoss)
        stages.values.forEach { kind ->
            val row = view.rows.single { it.kind == kind }
            assertEquals(2L, row.count)
            assertEquals(3859, row.firstBuild)
            assertEquals(3860, row.lastBuild)
        }
        assertEquals(1L, view.rows.single { it.kind == DiagnosticIncidentKind.RECORD_ERROR_STATE }.count)
        assertFalse(report.contains("source="))
    }

    @Test fun failureSurvivesWindowPressureAndRemainsCountedWhenEvicted() {
        val timeline = DiagnosticTimeline(limit=10, categoryLimit=4)
        val journal = DiagnosticIncidentJournal()
        fun event(time: Long, category: String, detail: String) {
            if (timeline.add(time, category, detail)) journal.observe(time, category, detail, 3860)
        }
        event(1000, "recording-failure", "source=REALTIME stage=ASR")
        repeat(100) { event(1001L + it, "recording", "error=false detail=$it") }
        assertTrue(timeline.entries().any { it.contains("source=REALTIME stage=ASR") })
        repeat(10) { event(2000L + it, "recording-failure", "source=REALTIME stage=INPUT_LOSS") }
        assertFalse(timeline.entries().any { it.contains("stage=ASR") })
        assertTrue(timeline.droppedByCategory().getValue("recording-failure") > 0)
        val rows = requireNotNull(DiagnosticIncidentJournal.readReport(journal.export())).rows
        assertEquals(1L, rows.single { it.kind == DiagnosticIncidentKind.RECORD_ASR_FAILURE }.count)
        assertEquals(10L, rows.single { it.kind == DiagnosticIncidentKind.RECORD_INPUT_LOSS }.count)
    }

    @Test fun externalAgentFailureDoesNotPolluteRecordingIncidentHistory() {
        for (source in listOf("REALTIME", "NATIVE", "ALWAYS_ON")) {
            val journal = DiagnosticIncidentJournal()
            journal.observe(1000, "recording-failure", "source=$source stage=ASR", 3886)
            journal.observe(1001, "recording", "error=true", 3886, true)
            // A separate external Agent task failure must not manufacture a
            // recording failure or consume the existing genuine incident.
            journal.observe(1002, "ai-routing", "external task failure", 3886)
            val restored = DiagnosticIncidentJournal(journal.json())
            val rows = requireNotNull(DiagnosticIncidentJournal.readReport(restored.export())).rows
            assertEquals(2, rows.size)
            assertEquals(1L, rows.single { it.kind == DiagnosticIncidentKind.RECORD_ASR_FAILURE }.count)
            assertEquals(1L, rows.single { it.kind == DiagnosticIncidentKind.RECORD_ERROR_STATE }.count)
            assertFalse(rows.any { it.kind == DiagnosticIncidentKind.RECORD_REPORTED_ERROR })
            // True capture reports remain visible after the unrelated failure.
            restored.observe(1003, "recording-failure", "source=$source stage=REPORTED", 3886)
            val after = requireNotNull(DiagnosticIncidentJournal.readReport(restored.export())).rows
            assertEquals(1L, after.single { it.kind == DiagnosticIncidentKind.RECORD_REPORTED_ERROR }.count)
        }
    }
}
