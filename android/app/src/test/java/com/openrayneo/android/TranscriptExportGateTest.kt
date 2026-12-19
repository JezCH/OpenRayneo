package com.openrayneo.android

import com.openrayneo.android.TranscriptExportGate.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TranscriptExportGateTest {
    private val text = "제목\n[00:01] 안녕"

    @Test fun sameRecordAndTextWrites() {
        val t = TranscriptExportGate.ticket("r1", text)
        assertEquals(Outcome.WRITE, TranscriptExportGate.decide(t, true, "r1", text))
    }
    @Test fun nullUriIsCancelEvenWithoutTicket() {
        assertEquals(Outcome.CANCELLED, TranscriptExportGate.decide(null, false, "r1", text))
        assertEquals(Outcome.CANCELLED, TranscriptExportGate.decide(TranscriptExportGate.ticket("r1", text), false, "r1", null))
    }
    @Test fun lostTicketOrTextWithUriRetries() {
        assertEquals(Outcome.RETRY, TranscriptExportGate.decide(null, true, "r1", text))
        assertEquals(Outcome.RETRY, TranscriptExportGate.decide(TranscriptExportGate.ticket("r1", text), true, "r1", null))
    }
    @Test fun changedTextRetries() {
        val t = TranscriptExportGate.ticket("r1", text)
        assertEquals(Outcome.RETRY, TranscriptExportGate.decide(t, true, "r1", text + " 수정"))
    }
    @Test fun otherRecordNeverSubstituted() {
        val t = TranscriptExportGate.ticket("r1", text)
        assertEquals(Outcome.RETRY, TranscriptExportGate.decide(t, true, "r2", text))
        assertNotEquals(TranscriptExportGate.ticket("r1", text), TranscriptExportGate.ticket("r2", text))
    }
}
