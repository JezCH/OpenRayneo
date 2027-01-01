// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.util.Locale
import java.util.PriorityQueue

/** Local ranked lexical retrieval; no embeddings, network or automatic transmission. */
internal object AutomaticMemoryPolicy {
    val days = listOf(7, 30, 90)
    val limits = listOf(1, 3, 5)
    data class Options(val days: Int = 30, val limit: Int = 3) {
        init { require(days in AutomaticMemoryPolicy.days && limit in limits) }
    }
    private val stop = setOf("내가", "우리", "저희", "예전에", "이전에", "지난번", "지난", "오늘", "어제", "최근", "기억", "기록",
        "대화", "내용", "관련", "대해서", "대해", "무엇", "뭐야", "뭐예요", "뭐였지", "뭐였어요", "어떻게", "알려줘", "알려주세요", "정리해줘", "정리해주세요", "정리해", "알려", "했어", "했지", "했어요", "했던", "있어", "있어요", "있었어", "있었어요", "확인해줘", "확인해주세요", "확인해", "말해줘", "말해주세요", "말해", "주세요",
        "언제", "누구", "그때", "그거", "그것", "어떤", "무슨", "다시", "좀", "그전에", "했더라", "기억나", "기억나요", "기억해")
    private val particles = listOf("에서는", "에게서", "으로는", "에서", "에게", "으로", "까지", "부터", "은", "는", "이", "가", "을", "를", "의", "에", "도", "와", "과", "로")
    private val tokenPattern = Regex("[가-힣A-Za-z0-9]{2,32}")
    private val whitespace = Regex("\\s+")
    // A context-dependent command is not a topic to look up in recorded speech.
    // Match the entire utterance; named topics and explicit manual searches keep their behavior.
    private val continuationOnly = Regex(
        """^(?:(?:그래|좋아|응|네)(?:[, \t]+|[.!][ \t\r\n]*|[\r\n]+))?(?:(?:제대로|철저하게|철저히|확실하게|더|이어서|계속(?![ \t]++햐[ \t.!?]*+$)|다음[ \t]+단계)[ \t]++)*+(?:(?:조사|개발|작업|진행|저장|적용|흡수)(?:하고|해서)[, \t]+(?:(?:제대로|철저하게|철저히|확실하게|더|이어서|계속(?![ \t]++햐[ \t.!?]*+$)|다음[ \t]+단계)[ \t]++)*+)*+(?:해(?:[ \t]*(?:줘|주세요))?|(?:조사|개발|작업|진행|저장|적용|흡수|계속)[ \t]*(?:해(?:[ \t]*(?:줘|주세요))?|햐))[ \t.!?]*$"""
    )
    private fun normalize(text: String) = KoreanLanguage.normalize(text).trim().lowercase(Locale.ROOT)
    private fun stem(term: String): String {
        if (!term.all { it in '가'..'힣' }) return term
        val suffix = particles.firstOrNull { term.endsWith(it) && term.length - it.length >= 2 }
        return if (suffix == null) term else term.dropLast(suffix.length)
    }
    fun keywords(question: String): List<String> = tokenPattern.findAll(normalize(question))
        .map { it.value }.filterNot { it in stop || stem(it) in stop || it.all(Char::isDigit) }
        .distinctBy(::stem).take(8).toList()
    private data class Term(val literal: String, val root: String, val flexible: Regex?)
    private fun terms(query: String) = keywords(query).map { word ->
        val root = stem(word)
        // Only for a long Hangul term; never bridge punctuation, words in another script or line breaks.
        val flexible = if (root.length >= 4 && root.all { it in '가'..'힣' })
            Regex(root.map { Regex.escape(it.toString()) }.joinToString("[ \\t]*")) else null
        Term(word, root, flexible)
    }
    private data class Match(val index: Int, val strength: Int, val length: Int)
    private data class ShortCompound(val left: String, val right: String)

    /** Explicit related search can recover ASR spacing differences for adjacent short
     * Hangul roots. Do not join across punctuation, newlines, or a first-word particle. */
    private fun shortCompounds(query: String, terms: List<Term>): List<ShortCompound> {
        val roots = terms.map { it.root }.filter { it.length == 2 && it.all { ch -> ch in '가'..'힣' } }.toSet()
        return tokenPattern.findAll(query).zipWithNext().mapNotNull { (first, second) ->
            val left = first.value
            val right = stem(second.value)
            val gap = query.substring(first.range.last + 1, second.range.first)
            if (left in roots && right in roots && left != right && gap.isNotEmpty() && gap.all { it == ' ' || it == '\t' })
                ShortCompound(left, right) else null
        }.distinct().toList()
    }

    private fun compoundEvidence(compounds: List<ShortCompound>, words: List<MatchResult>): Map<String, Match> {
        if (compounds.isEmpty()) return emptyMap()
        val found = mutableMapOf<String, Match>()
        for (compound in compounds) {
            val joined = compound.left + compound.right
            val word = words.firstOrNull { it.value == joined || stem(it.value) == joined } ?: continue
            found.putIfAbsent(compound.left, Match(word.range.first, 2, compound.left.length))
            found.putIfAbsent(compound.right, Match(word.range.first + compound.left.length, 2, compound.right.length))
        }
        return found
    }
    private fun match(term: Term, text: String, words: List<MatchResult>): Match? {
        // Short terms must be an entire token or the stem of a token, not an arbitrary substring.
        val whole = words.firstOrNull { it.value == term.literal || it.value == term.root || stem(it.value) == term.root }
        if (whole != null) return Match(whole.range.first, if (whole.value == term.literal) 4 else 3, term.root.length)
        if (term.root.length < 3) return null
        val literal = text.indexOf(term.literal)
        if (literal >= 0) return Match(literal, 3, term.literal.length)
        val root = text.indexOf(term.root)
        if (root >= 0) return Match(root, 2, term.root.length)
        val split = term.flexible?.find(text) ?: return null
        return Match(split.range.first, 1, term.root.length)
    }
    /** Rank only already-consented shared-chat turns; record auto-attachment admission is unchanged. */
    fun continuityScore(question: String, previousQuestion: String, previousAnswer: String): Int {
        if (continuationOnly.matches(question.trim())) return 0
        val queryTerms = terms(question).filter { it.root.length >= 3 || it.root.all { ch -> ch in '가'..'힣' } }
        if (queryTerms.isEmpty()) return 0
        val texts = listOf(previousQuestion, previousAnswer).map { value ->
            val text = normalize(value)
            text to tokenPattern.findAll(text).toList()
        }
        val matched = queryTerms.filter { term -> texts.any { (text, words) -> match(term, text, words) != null } }
            .mapTo(mutableSetOf()) { it.root }
        // A Korean ASR compound may be written as two adjacent short words in the query
        // but as one word in history. Count both terms only on a whole-token/stem match.
        // Never join across punctuation, line breaks, stop words, or a first-word particle.
        val query = normalize(question)
        val shortRoots = queryTerms.map { it.root }.filter { it.length == 2 && it.all { ch -> ch in '가'..'힣' } }.toSet()
        for ((first, second) in tokenPattern.findAll(query).zipWithNext()) {
            val left = first.value
            val right = stem(second.value)
            if (left !in shortRoots || right !in shortRoots) continue
            val gap = query.substring(first.range.last + 1, second.range.first)
            if (gap.isEmpty() || gap.any { it != ' ' && it != '\t' }) continue
            val joined = left + right
            if (texts.any { (_, words) -> words.any { it.value == joined || stem(it.value) == joined } }) {
                matched += left
                matched += right
            }
        }
        return matched.size
    }

    private data class Candidate(val hit: MemoryReferencePolicy.Hit, val key: String, val coverage: Int) {
        fun recencyRank() = MemoryRecencyPolicy.Rank(coverage, hit.score, hit.source.start)
    }
    private val ordinaryRanking = compareByDescending<Candidate> { it.hit.score }
        .thenByDescending { it.hit.source.start }.thenBy { it.hit.source.recordId }.thenBy { it.hit.source.segmentId }

    private data class Evidence(val score: Int, val matches: List<Match>, val coverage: Int)
    private data class RankedExcerpt(val hit: MemoryReferencePolicy.Hit, val coverage: Int)
    private fun evidence(text: String, phrase: String, flexiblePhrase: Regex?, terms: List<Term>,
                         compounds: List<ShortCompound>, automatic: Boolean, clippedWordStart: Boolean = false,
                         clippedWordEnd: Boolean = false): Evidence? {
        val exact = text.replace(whitespace, " ").contains(phrase)
        val spaced = !exact && flexiblePhrase?.containsMatchIn(text) == true
        val words = tokenPattern.findAll(text).filterNot {
            (clippedWordStart && it.range.first == 0) || (clippedWordEnd && it.range.last == text.lastIndex)
        }.toList()
        val joined = compoundEvidence(compounds, words)
        val matches = terms.mapNotNull { match(it, text, words) ?: joined[it.root] }
        if (!exact && !spaced && matches.isEmpty()) return null
        // Preserve the existing unattended-reference admission boundary.
        if (automatic && !spaced && (matches.isEmpty() || (matches.size == 1 && matches[0].length < 3))) return null
        return Evidence((if (exact) 1000 else if (spaced) 800 else 0) + matches.size * 100 +
            matches.sumOf { it.strength * 10 + it.length.coerceAtMost(12) }, matches,
            if (exact || spaced) terms.size else matches.size)
    }

    /**
     * Score the exact original-text excerpt, not unrelated words elsewhere in a long transcript.
     * Overlapping half-width windows plus actual term/phrase anchors preserve dense local evidence.
     * Every returned reference still belongs to the same source/revision; no extra data is sent.
     */
    private fun bestExcerpt(source: MemoryReferencePolicy.Source, text: String, query: String,
                            phrase: String, flexiblePhrase: Regex?, exactPhrase: Regex,
                            terms: List<Term>, compounds: List<ShortCompound>, full: Evidence, automatic: Boolean): RankedExcerpt? {
        val raw = source.text
        if (raw.length <= MemoryReferencePolicy.MAX_TEXT) return RankedExcerpt(MemoryReferencePolicy.excerpt(source, 0, full.score), full.coverage)
        val width = MemoryReferencePolicy.MAX_TEXT
        var best: RankedExcerpt? = null
        fun consider(index: Int) {
            // Mirror the source excerpt's UTF-16 start, so a clipped word is not mistaken for a whole word.
            val start = (index.coerceIn(0, raw.length) - 32).coerceAtLeast(0)
                .let { if (it > 0 && it < raw.length && raw[it].isLowSurrogate()) it - 1 else it }
            val hit = MemoryReferencePolicy.excerpt(source, index, 0)
            val end = start + hit.excerpt.length
            val left = start > 0 && raw[start - 1].isLetterOrDigit() && raw[start].isLetterOrDigit()
            val right = end < raw.length && end > 0 && raw[end - 1].isLetterOrDigit() && raw[end].isLetterOrDigit()
            val rank = evidence(normalize(hit.excerpt), phrase, flexiblePhrase, terms, compounds, automatic, left, right) ?: return
            if (best == null || rank.score > best!!.hit.score) best = RankedExcerpt(hit.copy(score = rank.score), rank.coverage)
        }
        // Preserve exact phrase, including irregular whitespace, and real term anchors.
        raw.indexOf(query.trim(), ignoreCase = true).takeIf { it >= 0 }?.let(::consider)
        exactPhrase.find(raw)?.range?.first?.let(::consider)
        flexiblePhrase?.find(raw)?.range?.first?.let(::consider)
        for (term in terms) {
            raw.indexOf(term.literal, ignoreCase = true).takeIf { it >= 0 }?.let(::consider)
            raw.indexOf(term.root, ignoreCase = true).takeIf { it >= 0 }?.let(::consider)
            term.flexible?.find(raw)?.range?.first?.let(::consider)
        }
        // Normalization can change UTF-16 offsets; never use such offsets as raw coordinates.
        if (text.length == raw.length && text == raw.lowercase(Locale.ROOT)) {
            full.matches.forEach { consider(it.index) }
        }
        if ((best?.hit?.score ?: -1) >= full.score) return best
        // A later occurrence can be more relevant than a term's first occurrence.
        // Each evaluation is bounded to MAX_TEXT; no full-text re-scan per window.
        var offset = 0
        while (offset < raw.length) {
            consider((offset.toLong() + 32L).coerceAtMost(raw.length.toLong()).toInt())
            if ((best?.hit?.score ?: -1) >= full.score || raw.length - offset <= width) break
            offset += width / 2
        }
        // Do not attach an excerpt without admissible evidence merely because the whole source matched.
        return best
    }

    /** User-facing manual search permits partial term matches; the exact external tool contract is unchanged. */
    fun related(query: String, limit: Int, records: Sequence<MemoryReferencePolicy.Source>,
                automatic: Boolean = false, linkedRecords: Boolean = false): MemoryReferencePolicy.Result {
        require(limit in 1..MemoryReferencePolicy.MAX_RESULTS && !(automatic && linkedRecords))
        if (automatic && continuationOnly.matches(query.trim())) return MemoryReferencePolicy.Result(emptyList(), false)
        val latest = MemoryRecencyPolicy.topic(query)
        val searchQuery = latest ?: query
        val phrase = normalize(searchQuery).replace(whitespace, " ")
        val terms = terms(searchQuery)
        // Unattended automatic attachment keeps its existing admission and ranking.
        val compounds = if (automatic) emptyList() else shortCompounds(normalize(searchQuery), terms)
        val lexicalRanking = if (latest == null) ordinaryRanking else {
            val latestOrder = MemoryRecencyPolicy.order(OrdinaryContextPolicy.MIN_SCORE)
            Comparator<Candidate> { left, right ->
                val comparison = latestOrder.compare(left.recencyRank(), right.recencyRank())
                if (comparison != 0) comparison else ordinaryRanking.compare(left, right)
            }
        }
        val ranking = if (linkedRecords) compareByDescending<Candidate> { it.hit.score > 0 }.then(lexicalRanking) else lexicalRanking
        val compactPhrase = phrase.replace(" ", "")
        val flexiblePhrase = if (compactPhrase.length in 4..32 && phrase.all { it in '가'..'힣' || it == ' ' })
            Regex(compactPhrase.map { Regex.escape(it.toString()) }.joinToString("[ \\t]*")) else null
        if (phrase.isBlank() || (automatic && terms.isEmpty())) return MemoryReferencePolicy.Result(emptyList(), false)
        val exactPhrase = Regex(phrase.split(" ").joinToString("\\s+") { Regex.escape(it) }, RegexOption.IGNORE_CASE)
        // Bound working storage to the returned limit + one, including duplicate filtering.
        val best = PriorityQueue<Candidate>(limit + 1, ranking.reversed())
        for (source in records) {
            if (source.recordId.isBlank() || source.segmentId.isBlank() || source.text.isBlank()) continue
            val text = normalize(source.text)
            val full = evidence(text, phrase, flexiblePhrase, terms, compounds, automatic)
            val match = full?.let { bestExcerpt(source, text, searchQuery, phrase, flexiblePhrase, exactPhrase, terms, compounds, it, automatic) }
                ?: if (linkedRecords) RankedExcerpt(MemoryReferencePolicy.excerpt(source, 0, 0), 0) else continue
            val candidate = Candidate(match.hit, if (automatic) text.replace(whitespace, " ") else "", match.coverage)
            if (automatic || linkedRecords) {
                val duplicate = best.firstOrNull { if (linkedRecords) it.hit.source.recordId == source.recordId else it.key == candidate.key }
                if (duplicate != null) {
                    if (ranking.compare(candidate, duplicate) >= 0) continue
                    best.remove(duplicate)
                }
            }
            if (best.size < limit + 1) best.add(candidate)
            else if (ranking.compare(candidate, best.peek()) < 0) { best.poll(); best.add(candidate) }
        }
        return MemoryReferencePolicy.Result(best.toList().sortedWith(ranking).take(limit).map { it.hit }, best.size > limit)
    }
    fun search(question: String, options: Options, now: Long, records: Sequence<MemoryReferencePolicy.Source>): MemoryReferencePolicy.Result {
        val from = (now - options.days * 86_400_000L).coerceAtLeast(0)
        val scope = MemoryTimeScope.resolve(question, now)
        if (scope == null && MemoryTimeScope.hasLeadingDate(question)) return MemoryReferencePolicy.Result(emptyList(), false)
        return related(scope?.query ?: question, options.limit, records.filter {
            it.start >= from && it.end <= now && it.end > it.start &&
                it.stable && !it.mixed && !it.incomplete && (scope == null || scope.contains(it.start, it.end))
        }, automatic = true)
    }
}
