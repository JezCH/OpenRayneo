// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.text.Normalizer

/** Explicit current media command, not an inferred action from ordinary conversation. */
internal object LocalMediaPolicy {
    enum class Action(val label: String) { READ("재생 정보"), PLAY("재생"), PAUSE("일시 정지"), NEXT("다음 곡"), PREVIOUS("이전 곡"), SEARCH("검색 재생") }
    /** A playing clock must have a current monotonic timestamp and credible
     * speed. Falling back to the old raw position after extrapolation expires
     * rewinds the lyric display. Unknown is distinct from the start of a song.
     * Paused/buffering clocks use only the reported position, never an invented speed. */
    fun playbackPosition(base: Long, duration: Long, playing: Boolean, observedAt: Long,
                         now: Long, speed: Float): Long {
        if (base < 0L) return -1L
        val position = if (playing) {
            if (observedAt <= 0L || observedAt > now || !speed.isFinite() || speed !in 0f..8f)
                return -1L
            val age = now - observedAt
            if (age > 300_000L) return -1L
            (base.toDouble() + age * speed.toDouble()).coerceAtMost(Long.MAX_VALUE.toDouble()).toLong()
        } else base
        return if (duration > 0L) position.coerceAtMost(duration) else position
    }

    private val subject = Regex("^(?:휴대폰(?:의)?)?(?:음악|미디어)(?:을|를|의)?")
    private val queries = setOf("현재곡", "현재곡알려줘", "현재곡알려주세요", "지금곡알려줘", "지금곡알려주세요", "재생정보", "재생정보알려줘", "재생정보알려주세요", "재생상태확인", "재생상태알려줘", "재생상태알려주세요", "지금뭐듣고있어", "지금무슨곡이야", "지금뭐듣고있어요", "지금무슨곡이에요")
    private val explicitPlay = setOf("재생재개", "재생재개해줘", "재생계속해줘", "재생재개해주세요", "재생계속해주세요")
    private val explicitPause = setOf("재생일시정지", "재생일시정지해줘", "재생일시정지해주세요")
    private val actions = mapOf(
        // Conversational aliases below require the explicit music/media subject.
        // They resume/pause only the existing selected session, never search or switch apps.
        Action.PLAY to setOf("재생", "재생해줘", "재생해주세요", "계속재생해줘", "계속재생해주세요", "다시재생해줘", "다시재생해주세요",
            "틀어줘", "틀어주세요", "이어서틀어줘", "이어서틀어주세요", "이어서재생해줘", "이어서재생해주세요",
            "계속틀어줘", "계속틀어주세요") + explicitPlay,
        Action.PAUSE to setOf("일시정지", "일시정지해줘", "일시정지해주세요", "멈춰", "멈춰줘", "멈춰주세요",
            "잠깐멈춰줘", "잠깐멈춰주세요", "잠시멈춰줘", "잠시멈춰주세요") + explicitPause,
        Action.NEXT to setOf("다음곡", "다음곡으로", "다음곡재생해줘", "다음곡으로넘겨줘", "다음곡틀어줘", "다음노래", "다음노래틀어줘", "다음노래재생해줘",
            "다음곡재생해주세요", "다음곡으로넘겨주세요", "다음곡틀어주세요", "다음노래틀어주세요", "다음노래재생해주세요"),
        Action.PREVIOUS to setOf("이전곡", "이전곡으로", "이전곡재생해줘", "이전곡으로돌려줘", "이전곡틀어줘", "이전노래", "이전노래틀어줘", "이전노래재생해줘",
            "이전곡재생해주세요", "이전곡으로돌려주세요", "이전곡틀어주세요", "이전노래틀어주세요", "이전노래재생해주세요"))
    // A named search uses an explicit prefix and keeps the actual query intact.
    // Do not turn a general question, a quote or a compound command into playback.
    private val searchPrefix = Regex("^(?:휴대폰\\s*)?음악\\s*검색\\s*재생(?:\\s*[:：]\\s*|\\s+)(.+)$")
    private val mixedSpeech = Regex("(?:그리고|그런데|하지만|말고|하지\\s*마|하지\\s*말|라고\\s*(?:말|했|하))")
    data class SearchSpec(val query: String, val artist: String? = null, val title: String? = null)
    private val labeledSearch = Regex("""^(가수|곡)\s*[:：]\s*(.*)$""")
    private val artistTitle = Regex("""^가수\s*[:：]\s*(.+?)\s*/\s*곡\s*[:：]\s*(.+)$""")
    private val nestedLabel = Regex("""(?:^|[\s/])(?:가수|곡)\s*[:：]""")

    private fun cleanSearchText(text: String): String? {
        if (text.length > 100 || text.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() ||
                Character.getType(it) == Character.LINE_SEPARATOR.toInt() || Character.getType(it) == Character.PARAGRAPH_SEPARATOR.toInt() }) return null
        val value = Normalizer.normalize(text.trim(), Normalizer.Form.NFC)
        // Reject malformed surrogate input instead of silently changing a search term.
        if (value != value.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)) return null
        return value.takeIf { it.isNotBlank() && it.any(Char::isLetterOrDigit) &&
            it.length <= 100 && it.toByteArray(Charsets.UTF_8).size <= 400 }
    }
    /** Explicit labels only; never guess whether a possessive or a slash in
     * an ordinary song title separates an artist from a song. Invalid labeled
     * requests fail closed rather than becoming an unrelated generic search. */
    private fun parseCleanSearch(value: String): SearchSpec? {
        fun field(raw: String): String? = cleanSearchText(raw)?.takeUnless { nestedLabel.containsMatchIn(it) }
        val label = labeledSearch.matchEntire(value) ?: return SearchSpec(value)
        val combined = artistTitle.matchEntire(value)
        if (combined != null) {
            val artist = field(combined.groupValues[1]) ?: return null
            val title = field(combined.groupValues[2]) ?: return null
            return SearchSpec("$artist $title", artist, title)
        }
        val target = field(label.groupValues[2]) ?: return null
        return if (label.groupValues[1] == "가수") SearchSpec(target, artist = target)
            else SearchSpec(target, title = target)
    }
    fun searchSpec(text: String): SearchSpec? = cleanSearchText(text)?.let(::parseCleanSearch)
    fun validSearchTarget(text: String): String? = cleanSearchText(text)?.takeIf { parseCleanSearch(it) != null }

    fun searchTarget(text: String): String? {
        if (text.length > 160 || text.any { it.isISOControl() }) return null
        val value = searchPrefix.matchEntire(Normalizer.normalize(text.trim(), Normalizer.Form.NFC))?.groupValues?.get(1) ?: return null
        if (value.endsWith('?') || value.endsWith('？') || value.contains(';') || value.contains('；') || mixedSpeech.containsMatchIn(value)) return null
        return validSearchTarget(value.trimEnd('.', '。', '!', '！'))
    }
    fun parse(text: String): Action? {
        if (text.length > 160 || text.any { it.isISOControl() }) return null
        if (searchTarget(text) != null) return Action.SEARCH
        val compact = Normalizer.normalize(text, Normalizer.Form.NFC).trim().filterNot(Char::isWhitespace)
        val head = subject.find(compact)
        val tail = if (head == null) compact else compact.substring(head.range.last + 1)
        if (head != null && tail.trimEnd('?', '？', '.', '。', '!', '！') in queries) return Action.READ
        if (tail.endsWith('?') || tail.endsWith('？')) return null
        val command = tail.trimEnd('.', '。', '!', '！')
        // Stock local music intents allow a track command without repeating the music subject.
        // Keep exact Korean track/transport phrases only; never claim generic "stop",
        // "next", or "play" outside the existing explicit music grammar.
        if (head == null) {
            return when {
                command in actions.getValue(Action.NEXT) -> Action.NEXT
                command in actions.getValue(Action.PREVIOUS) -> Action.PREVIOUS
                command in explicitPlay -> Action.PLAY
                command in explicitPause -> Action.PAUSE
                else -> null
            }
        }
        return actions.entries.firstOrNull { command in it.value }?.key
    }
}
