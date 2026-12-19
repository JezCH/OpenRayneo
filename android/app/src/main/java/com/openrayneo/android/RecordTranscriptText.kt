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

    /**
     * One "연결된 분석 및 메모" entry as the record screen labels it. The user's own memo is always kept
     * (flagged when the record changed after it was written); an agent result that is stale is dropped.
     */
    internal fun derivedLine(d: RecordDerived, recordRevision: Int): String? {
        val userMemo = d.kind == "note" && d.agent == "phone-user"
        val outdated = d.stale || d.sourceRevision != recordRevision
        if (outdated && !userMemo) return null
        val body = listOf(d.text.trim(), d.tags.filter { it.isNotBlank() }.joinToString(" · ")).filter { it.isNotEmpty() }.joinToString(" ")
        if (body.isEmpty()) return null
        val label = when { userMemo -> "내 메모"; d.kind == "analysis" -> "분석"; d.kind == "tags" -> "태그"; else -> "추가 메모" }
        return "$label: $body" + if (outdated) " (원본 기록 변경 후 미검토)" else ""
    }

    /** True when [format] would add a [분석 및 메모] section; avoids rendering the whole transcript just to compare. */
    fun hasNotes(record: ConversationRecord): Boolean =
        record.derived.any { !it.id.startsWith(FollowUpPolicy.PREFIX) && derivedLine(it, record.revision) != null }

    /**
     * Null when there is nothing worth sharing. Default scope is title, summary, transcript and markers
     * (the #728 scope); linked analysis and the user's own memos ([분석 및 메모], placed after [전사]) are
     * included only when the caller passes [includeNotes] = true after an explicit user choice.
     * With [includeNotes] = false, a record holding only notes is therefore null.
     */
    fun format(record: ConversationRecord, people: List<VoicePerson>, includeNotes: Boolean = false): String? {
        val lines = record.segments.filter { it.text.isNotBlank() }.sortedBy { it.beginMS }
            .map { "[${clock(it.beginMS)}] ${speakerName(it, people)}: ${KoreanLanguage.normalize(it.text.trim())}" }
        val summary = record.summary.takeIf { it.isNotBlank() && !record.summaryStale }
        val markers = record.nativeMarkers.sortedBy { it.positionSeconds }
            .map { "[${clock(it.positionSeconds * 1000)}] " + (it.content.trim().ifBlank { "(메모 없음)" }) }
        val notes = if (!includeNotes) emptyList() else record.derived.filterNot { it.id.startsWith(FollowUpPolicy.PREFIX) }.mapNotNull { derivedLine(it, record.revision) }
        if (lines.isEmpty() && summary == null && markers.isEmpty() && notes.isEmpty()) return null
        return buildString {
            append(record.title.ifBlank { "대화 기록" }).append('\n')
            if (record.transcriptIncomplete) append("※ 일부 구간이 누락된 전사입니다.\n")
            if (summary != null) append("\n[요약]\n").append(summary.trim()).append('\n')
            if (lines.isNotEmpty()) append("\n[전사]\n").append(lines.joinToString("\n")).append('\n')
            if (notes.isNotEmpty()) append("\n[분석 및 메모]\n").append(notes.joinToString("\n")).append('\n')
            if (markers.isNotEmpty()) append("\n[중요 지점]\n").append(markers.joinToString("\n")).append('\n')
        }.trimEnd() + "\n"
    }
}
