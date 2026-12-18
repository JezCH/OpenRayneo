// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Plain-text export of one saved conversation record, for the system share sheet
 * (stock RayNeo Sessions "share the conversation record"). Pure: no I/O, no clock;
 * the caller decides where the text goes and only on an explicit user tap.
 * Speaker names follow the on-screen rule: bound person name, else "화자 X", else unknown.
 */
internal object RecordTranscriptText {
    fun speakerName(segment: SpeechSegment, people: List<VoicePerson>): String =
        people.firstOrNull { it.id == segment.personId }?.name?.takeIf { it.isNotBlank() }
            ?: if (segment.speaker == "未知") "알 수 없는 화자" else "화자 ${KoreanLanguage.speakerLabel(segment.speaker)}"

    private fun clock(ms: Long): String {
        val s = (ms.coerceAtLeast(0)) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
    }

    /** Above this UTF-8 size the text is saved to a user-chosen file instead of passed through Intent extras (Binder transaction limit ~1 MiB). */
    const val SHARE_INTENT_MAX_BYTES = 100_000

    fun fitsShareIntent(text: String): Boolean = text.toByteArray(Charsets.UTF_8).size <= SHARE_INTENT_MAX_BYTES

    /** Null when there is nothing worth sharing (no transcript lines, summary or markers). */
    fun format(record: ConversationRecord, people: List<VoicePerson>): String? {
        val lines = record.segments.filter { it.text.isNotBlank() }.sortedBy { it.beginMS }
            .map { "[${clock(it.beginMS)}] ${speakerName(it, people)}: ${KoreanLanguage.normalize(it.text.trim())}" }
        val summary = record.summary.takeIf { it.isNotBlank() && !record.summaryStale }
        val markers = record.nativeMarkers.sortedBy { it.positionSeconds }
            .map { "[${clock(it.positionSeconds * 1000)}] " + (it.content.trim().ifBlank { "(메모 없음)" }) }
        if (lines.isEmpty() && summary == null && markers.isEmpty()) return null
        return buildString {
            append(record.title.ifBlank { "대화 기록" }).append('\n')
            if (record.transcriptIncomplete) append("※ 일부 구간이 누락된 전사입니다.\n")
            if (summary != null) append("\n[요약]\n").append(summary.trim()).append('\n')
            if (lines.isNotEmpty()) append("\n[전사]\n").append(lines.joinToString("\n")).append('\n')
            if (markers.isNotEmpty()) append("\n[중요 지점]\n").append(markers.joinToString("\n")).append('\n')
        }.trimEnd() + "\n"
    }
}
