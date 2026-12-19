// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordTranscriptTextTest {
    private fun seg(id: String, b: Long, t: String, speaker: String = "A", person: String? = null) =
        SpeechSegment(id = id, beginMS = b, endMS = b + 1000, text = t, speaker = speaker, personId = person)
    private fun rec(vararg s: SpeechSegment, summary: String = "", stale: Boolean = false, markers: List<NativeRecordingMarker> = emptyList(), title: String = "회의") =
        ConversationRecord(mode = ConversationMode.values().first(), title = title, segments = s.toList(), summary = summary, summaryStale = stale, nativeMarkers = markers)

    @Test fun usesBoundNameThenSpeakerLabelThenUnknown() {
        val people = listOf(VoicePerson(id = "p1", name = "민수"))
        val out = RecordTranscriptText.format(rec(seg("1", 0, "안녕", person = "p1"), seg("2", 65_000, "네", "B"), seg("3", 70_000, "음", "未知")), people)!!
        assertTrue(out.contains("[00:00] 민수: 안녕"))
        assertTrue(out.contains("[01:05] 화자 B: 네"))
        assertTrue(out.contains("[01:10] 알 수 없는 화자: 음"))
    }

    @Test fun ordersByTimeAndSkipsBlankLines() {
        val out = RecordTranscriptText.format(rec(seg("2", 5000, "나중"), seg("1", 1000, "먼저"), seg("3", 3000, "  ")), emptyList())!!
        assertTrue(out.indexOf("먼저") < out.indexOf("나중"))
        assertFalse(out.contains("[00:03]"))
    }

    @Test fun staleSummaryIsOmittedFreshOneIncluded() {
        assertFalse(RecordTranscriptText.format(rec(seg("1", 0, "a"), summary = "옛 요약", stale = true), emptyList())!!.contains("[요약]"))
        assertTrue(RecordTranscriptText.format(rec(seg("1", 0, "a"), summary = "새 요약"), emptyList())!!.contains("[요약]\n새 요약"))
    }

    @Test fun markersListedWithPlaceholderForEmptyNote() {
        val m = listOf(NativeRecordingMarker(id = "m", positionSeconds = 3725, content = "", source = "glasses", timeBasis = "t"),
            NativeRecordingMarker(id = "n", positionSeconds = 10, content = " 계약 ", source = "phone", timeBasis = "t"))
        val out = RecordTranscriptText.format(rec(markers = m), emptyList())!!
        assertTrue(out.contains("[00:10] 계약\n[1:02:05] (메모 없음)"))
    }

    @Test fun nothingToShareIsNull() {
        assertNull(RecordTranscriptText.format(rec(seg("1", 0, "  ")), emptyList()))
        assertEquals("회의", RecordTranscriptText.format(rec(summary = "x"), emptyList())!!.lines().first())
    }

    @Test fun shortTranscriptFitsShareIntentLongOneDoesNot() {
        val short = RecordTranscriptText.format(rec(seg("1", 0, "안녕하세요")), emptyList())!!
        assertTrue(RecordTranscriptText.fitsShareIntent(short))
        val many = (0 until 4000).map { seg("s$it", it * 1000L, "가나다라마바사아자차카타파하 가나다라마바사아자차카타파하") }.toTypedArray()
        val long = RecordTranscriptText.format(rec(*many), emptyList())!!
        assertFalse(RecordTranscriptText.fitsShareIntent(long))
        assertTrue(long.contains("[1:06:39]"))
    }

    @Test fun limitCountsUtf8BytesNotChars() {
        val exact = "a".repeat(RecordTranscriptText.SHARE_INTENT_MAX_BYTES)
        assertTrue(RecordTranscriptText.fitsShareIntent(exact))
        assertFalse(RecordTranscriptText.fitsShareIntent("가".repeat(RecordTranscriptText.SHARE_INTENT_MAX_BYTES / 3 + 1)))
    }

    private fun der(kind: String, text: String, agent: String = "local-agent", rev: Int = 1, stale: Boolean = false, id: String = kind + text, tags: List<String> = emptyList()) =
        RecordDerived(id = id, recordId = "r", sourceRevision = rev, kind = kind, text = text, agent = agent, stale = stale, tags = tags)

    @Test fun derivedNotesAndAnalysisAreShared() {
        val r = rec(seg("1", 0, "a")).copy(derived = listOf(der("note", "계약서 확인", "phone-user"), der("analysis", "결정 2건"), der("tags", "", tags = listOf("업무", "계약"))))
        val out = RecordTranscriptText.format(r, emptyList(), true)!!
        assertTrue(out.contains("[분석 및 메모]\n내 메모: 계약서 확인\n분석: 결정 2건\n태그: 업무 · 계약"))
    }

    @Test fun staleAgentResultDroppedButUserMemoKeptFlagged() {
        val r = rec(seg("1", 0, "a")).copy(revision = 2, derived = listOf(der("analysis", "옛 분석", rev = 1), der("note", "내 것", "phone-user", rev = 1)))
        val out = RecordTranscriptText.format(r, emptyList(), true)!!
        assertFalse(out.contains("옛 분석"))
        assertTrue(out.contains("내 메모: 내 것 (원본 기록 변경 후 미검토)"))
    }

    @Test fun followUpEntriesAndBlankNotesSkipped_memoAloneIsShareable() {
        val r = rec().copy(derived = listOf(der("note", "후속", id = FollowUpPolicy.PREFIX + "x"), der("note", "  ", "phone-user")))
        assertNull(RecordTranscriptText.format(r, emptyList(), true))
        val only = rec().copy(derived = listOf(der("note", "메모만", "phone-user")))
        assertTrue(RecordTranscriptText.format(only, emptyList(), true)!!.contains("내 메모: 메모만"))
    }

    @Test fun notesExcludedByDefault_noteOnlyRecordNotShareableWithoutOptIn() {
        val r = rec(seg("1", 0, "a")).copy(derived = listOf(der("note", "비공개 메모", "phone-user"), der("analysis", "분석문")))
        val def = RecordTranscriptText.format(r, emptyList())!!
        assertFalse(def.contains("[분석 및 메모]")); assertFalse(def.contains("비공개 메모"))
        val on = RecordTranscriptText.format(r, emptyList(), true)!!
        assertTrue(on.indexOf("[전사]") < on.indexOf("[분석 및 메모]"))
        assertNull(RecordTranscriptText.format(rec().copy(derived = listOf(der("note", "메모만", "phone-user"))), emptyList()))
    }

    @Test fun hasNotesMatchesFormatDifference() {
        val cases = listOf(
            rec(seg("1", 0, "a")),
            rec(seg("1", 0, "a")).copy(derived = listOf(der("note", "메모", "phone-user"))),
            rec(seg("1", 0, "a")).copy(derived = listOf(der("note", "후속", id = FollowUpPolicy.PREFIX + "x"), der("note", "  ", "phone-user"))),
            rec(seg("1", 0, "a")).copy(revision = 2, derived = listOf(der("analysis", "옛 분석", rev = 1))),
            rec(seg("1", 0, "a")).copy(revision = 2, derived = listOf(der("note", "내 것", "phone-user", rev = 1))),
            rec().copy(derived = listOf(der("note", "메모만", "phone-user"))),
            rec()
        )
        for (r in cases) assertEquals(RecordTranscriptText.format(r, emptyList(), true) != RecordTranscriptText.format(r, emptyList(), false), RecordTranscriptText.hasNotes(r))
    }
}
