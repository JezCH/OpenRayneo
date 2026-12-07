// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Local, user-provided LRC only. Time groups map to byte offsets in exactly
 * the same UTF-8 text transferred by the existing teleprompter library. */
internal class TimedLyrics private constructor(val text: String, val cues: List<Cue>) {
    data class Cue(val millis: Long, val byteOffset: Int, val text: String)
    fun cueAt(position: Long): Cue {
        var lo = 0
        var hi = cues.lastIndex
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (cues[mid].millis <= position) lo = mid else hi = mid - 1
        }
        return cues[lo]
    }

    companion object {
        private val timestamp = Regex("""^\[(\d{1,3}):([0-5]?\d)(?:[.:](\d{1,3}))?]""")
        private val offsetTag = Regex("""^\[offset:([+-]?\d{1,6})]$""", RegexOption.IGNORE_CASE)
        private val metaTag = Regex("""^\[(?:ar|ti|al|by|au|length|re|ve|id|la):[^\]\r\n]*]$""", RegexOption.IGNORE_CASE)
        private val inlineTag = Regex("""(?:<|\[)\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?(?:>|\])""")

        fun parse(raw: String): TimedLyrics {
            require(raw.length <= 65_536 && raw.toByteArray(Charsets.UTF_8).size <= 65_536) { "LRC는 UTF-8 64KB까지 지원합니다." }
            val entries = mutableListOf<Pair<Long, String>>()
            var offset: Long? = null
            for (line in raw.removePrefix("\uFEFF").lineSequence()) {
                var rest = line.trim()
                if (rest.isEmpty()) continue
                val off = offsetTag.matchEntire(rest)
                if (off != null) {
                    require(offset == null) { "중복 offset 태그" }
                    offset = off.groupValues[1].toLong()
                    require(offset in -60_000L..60_000L) { "offset 범위 초과" }
                    continue
                }
                if (metaTag.matches(rest)) continue
                val times = mutableListOf<Long>()
                while (true) {
                    val tag = timestamp.find(rest) ?: break
                    val fraction = tag.groupValues[3].padEnd(3, '0').toLong()
                    times.add(tag.groupValues[1].toLong() * 60_000L + tag.groupValues[2].toLong() * 1000L + fraction)
                    rest = rest.substring(tag.value.length).trimStart()
                    require(times.size <= 64) { "한 줄에 너무 많은 시간표" }
                }
                require(times.isNotEmpty()) { "시간표가 없는 LRC 줄 또는 지원하지 않는 태그" }
                require(!inlineTag.containsMatchIn(rest)) { "단어별 시간표는 아직 지원하지 않습니다." }
                val text = rest.trim().replace('\t', ' ')
                require(text.length <= 400 && text.none { it.isISOControl() }) { "가사 한 줄의 길이 또는 제어 문자 확인" }
                // A UTF-8 roundtrip must preserve the supplied text (no orphan surrogates).
                require(text.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == text) { "올바르지 않은 유니코드 가사" }
                times.forEach { entries.add(it to text) }
                require(entries.size <= 512) { "가사 시간표는 최대 512개입니다." }
            }
            require(entries.any { it.second.isNotBlank() }) { "시간표가 있는 가사가 없습니다." }
            val groups = entries.map { (time, value) -> (time - (offset ?: 0L)).coerceAtLeast(0L) to value }
                .groupBy({ it.first }, { it.second }).toSortedMap()
            if (groups.firstKey() > 0L) groups[0L] = listOf("")
            val text = StringBuilder()
            val cues = mutableListOf<Cue>()
            var bytes = 0
            for ((time, lines) in groups) {
                // An explicit silent interval (or intro) has a visible neutral marker;
                // do not show the next lyric before its timestamp.
                val block = lines.distinct().filter { it.isNotBlank() }.joinToString("\n").ifBlank { "·" }
                if (text.isNotEmpty()) { text.append('\n'); bytes++ }
                cues.add(Cue(time, bytes, block))
                text.append(block)
                bytes += block.toByteArray(Charsets.UTF_8).size
            }
            require(bytes <= 65_536) { "펼친 원고가 너무 큽니다." }
            return TimedLyrics(text.toString(), cues.toList())
        }
    }
}
