// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.text.Normalizer
import java.util.Locale

/**
 * One local reading of a Korean navigation request, shared by every gate that has to agree with
 * another: the direct native start, group recall ([ToolSchemaScope.scopeFor]), the per-tool catalog
 * wording ([ToolCatalogIndex]), the selected-model approval and its receipt path.
 *
 * Why this exists (2026-12-04, v1886 실기, Notion §6.2 and §10: "버거킹청라점까지 도보로 길안해줘" was
 * answered as ordinary chat and `native_navigation_start` was never called): each gate owned its own
 * word list, so an ASR spelling a human reads as a command - `길안해`, `길안네`, `걸어서 안내`,
 * `데려다줘`, `가는 길 찾아줘` - was a plain sentence to the app. Adding one cue to one list would
 * leave the next gate disagreeing, so the words and the command grammar live here once and every
 * caller reads them from here.
 *
 * Two levels, never merged: [Intent.namesNavigation] is what the utterance talks about and may admit
 * a read or the navigation tool; [Intent.startRequest] additionally requires the bounded start
 * grammar, a destination stated in this utterance, and no guard. Recognition is not authority.
 *
 * Nothing here calls a model, reads history or writes anything; the utterance alone decides.
 */
internal object NavigationIntentPolicy {
    enum class Mode { UNSPECIFIED, WALK, CAR, PUBLIC }

    /**
     * What one utterance says about navigation. [heads] are the navigation words actually found, so
     * a log or a test can name the spelling that matched instead of guessing at a boolean.
     */
    data class Intent(
        val heads: List<String> = emptyList(),
        val mode: Mode = Mode.UNSPECIFIED,
        val destination: String? = null,
        val status: Boolean = false,
        val phone: Boolean = false,
        val provider: Boolean = false,
        val denied: Boolean = false,
        val explanatory: Boolean = false,
        val directive: Boolean = false,
        val fits: Boolean = true
    ) {
        val namesNavigation: Boolean get() = heads.isNotEmpty()

        /**
         * Wording that may admit the navigation tools for this turn. Admission only: the tool still
         * has to be proposed and pass [NativeDirectNavigationPolicy.decode] and the approval gate.
         */
        val navigational: Boolean
            get() = fits && namesNavigation && (directive || destination != null) &&
                !denied && !explanatory && !status && !phone &&
                (mode == Mode.WALK || mode == Mode.UNSPECIFIED)

        /**
         * The utterance asks to start walking guidance to a place it states itself - the only shape
         * that may execute. The destination is the user's own span, never corrected towards a
         * similar-sounding place.
         */
        val startRequest: Boolean
            get() = fits && destination != null && !denied && !explanatory && !status && !phone && !provider &&
                (mode == Mode.WALK || mode == Mode.UNSPECIFIED)
    }

    /**
     * Korean navigational heads, the spellings ASR actually produced in the field. `길안네` and
     * `길안해` are not misspellings to be corrected in the whole sentence - they are only accepted
     * as the command word of the bounded start grammar below.
     */
    private val HEADS = listOf(
        "길안내", "길안네", "길안해", "길안내해", "길알려", "기를안내", "길가르쳐",
        "길찾기", "길찾아", "경로안내", "경로찾기", "경로찾아", "경로",
        "내비게이션", "내비", "네비", "데려", "데리고", "안내", "가는길", "갈길"
    )

    private val WALK_WORDS = listOf("도보로", "도보", "걸어서", "걸어", "뚜벅이", "워킹")
    private val CAR_WORDS = listOf("차로", "자동차로", "자동차", "운전해서", "운전", "드라이브", "승용차")
    private val PUBLIC_WORDS = listOf("대중교통", "버스로", "버스", "지하철로", "지하철", "전철", "택시", "기차")

    /**
     * Guards, kept from the previous single-policy contract: a question about state, a method, a
     * capability, a cancellation, a quoted example, a hypothetical or another device must never be
     * repurposed as a start.
     */
    private val DENY = listOf(
        "하지마", "하지말", "말아", "않", "취소", "종료", "끄", "상태", "방법", "어떻게",
        "가능한", "가능해", "가능하", "되니", "되나요", "왜", "설명", "예시", "라고",
        "라면", "하면", "휴대폰", "핸드폰", "스마트폰", "자동차", "차로", "운전",
        "대중교통", "버스로", "지하철로", "택시", "자전거"
    )
    private val EXPLAIN = listOf("방법", "어떻게", "가능한", "가능해", "가능하", "되니", "되나요", "왜", "설명", "예시")
    private val STATUS_WORDS = listOf(
        "내비상태", "네비상태", "길안내상태", "경로상태", "안내상태", "내비연결", "네비연결",
        "순정내비", "순정네비", "상태알려", "상태확인", "상태조회", "상태점검"
    )
    private val PHONE = listOf("휴대폰", "핸드폰", "스마트폰", "폰에서", "폰으로")
    private val PROVIDER = listOf("네이버", "카카오", "티맵", "tmap")
    private val QUOTED = listOf("\"", "“", "”", "‘", "’")

    private val DIRECTIVE = listOf(
        "해줘", "해주세요", "해봐", "해보", "해", "찾아줘", "찾아주세요", "찾아봐", "찾아보세요", "안내해",
        "시작해", "켜줘", "켜주세요", "데려다줘", "데려다주세요", "알려줘", "알려주세요",
        "검색해", "검색을해", "부탁", "가자", "갈래"
    )

    /**
     * Destination spellings that are not places: if the span before the command is one of these the
     * utterance states no destination and the caller has to ask.
     */
    private val VAGUE = setOf(
        "여기", "거기", "저기", "어디", "길", "지도", "목적지", "이전목적지", "경로", "장소",
        "도보", "도보로", "걸어서", "걸어", "차", "차로", "운전", "대중교통", "버스", "지하철",
        "택시", "자전거", "내비", "네비", "내비게이션", "안내", "가는길", "갈길", "길안내",
        "그래", "응", "그럼", "그러면", "안경"
    )

    /** Words that make the captured span a sentence fragment rather than a place name. */
    private val NON_PLACE = listOf(
        "그리고", "그러면", "예를들", "만약", "말했", "말해", "요청하", "시도하", "해달", "갈수"
    )

    /** Vague words that disqualify a span once they appear inside it (`여기를 길`). */
    private val VAGUE_INSIDE = listOf("여기", "거기", "저기", "어디", "이전목적지")

    /**
     * Command remnants that mean the lazy capture slid past the place: a destination span never
     * contains a particle or a command word (`홍라버거킹으로길`, `서울역에서 강남역 가는`).
     */
    private val REMNANTS = listOf(
        "까지", "으로", "에서", "을길", "를길", "로길", "길을", "길를", "가는길", "갈길", "안내", "데려다"
    )

    // ---------- the bounded start grammar ----------
    private const val PARTICLE = "(?:까지|으로|로|에|을|를)"
    private const val WALK_MODE = "(?:도보로|도보|걸어서|걸어|뚜벅이로|뚜벅이)"
    private const val HEAD = "(?:길안내|길안네|길안해|길알려|기를안내|길가르쳐|길찾기|길찾아|경로안내|경로찾기|경로찾아|내비게이션|내비|네비)"
    private const val ASK = "(?:해줘|해주세요|해봐|해보세요|해보|해|줘|주세요|부탁해|부탁|시작해줘|시작해주세요|시작해|켜줘|켜주세요|켜봐|켜보세요|켜|찾아줘|찾아주세요|찾아봐|찾아보세요|알려줘|알려주세요|가자|갈래)"
    private const val PLAIN_ASK = "(?:해줘|해주세요|해|줘|주세요|부탁해|부탁|시작해줘|시작해주세요|시작해)"

    /**
     * The observed shapes of "take me there", whitespace already removed, most specific first. The
     * first pattern that matches the whole utterance decides: a span it captured as a vague place
     * means the utterance states no destination, and must not fall through to a wider capture of the
     * same sentence. The destination is the shortest span that leaves a well-formed command, so a
     * place ending in `로` or `에` is not eaten by the particle; `에` inside `에서` is an origin, not a
     * destination marker. A bare `안내해줘` without a place marker or a walking word is ordinary
     * conversation ("사용법 안내해줘"), so those two forms must be present.
     */
    private val START_PATTERNS = listOf(
        Regex("^(.{1,120}?)(?:까지|으로|로|에(?!서))(?:가는|갈)길(?:찾아줘|찾아주세요|찾아봐|찾아보세요|알려줘|알려주세요|알려|찾아|안내해줘|안내해주세요)$"),
        Regex("^(.{1,120}?)${PARTICLE}?(?:데려다|데려|데리고가)(?:줘|주세요|주|가줘|가)$"),
        Regex("^(.{1,120}?)${PARTICLE}${WALK_MODE}?길을안내(?:해줘|해주세요|해봐|해보세요|해)$"),
        // v2061: Korean speech can put the walking modifier after 길을.
        Regex("^(.{1,120}?)(?:까지|으로|로|에(?!서))길을${WALK_MODE}안내(?:해줘|해주세요|해봐|해보세요|해)$"),
        Regex("^(.{1,120}?)${PARTICLE}${WALK_MODE}?(?:안내)$PLAIN_ASK$"),
        Regex("^(.{1,120}?)${WALK_MODE}(?:안내)$PLAIN_ASK$"),
        // Preserve the observed #272 command shape without broadly accepting a bare "봐".
        Regex("^(.{1,120}?)(?:까지|으로|로)(?:기를안내|길안내)봐$"),
        // v2049 field command: an explicit walking destination followed by a compound navigation action.
        Regex("^(.{1,120}?)${PARTICLE}${WALK_MODE}?(?:길안내|경로안내)(?:내비게이션|네비게이션|내비|네비)(?:를)?(?:활성화해줘|활성화해주세요|실행해줘|실행해주세요|시작해줘|시작해주세요|켜줘|켜주세요)$"),
        Regex("^(.{1,120}?)${PARTICLE}?${WALK_MODE}?$HEAD(?:를)?$ASK$")
    )

    // ---------- normalization ----------
    private val SPACES = Regex("\\s+")
    private val TRAILING = charArrayOf('.', '!', '?', '。', '！', '？')

    /** NFKC, single spaces, no trailing sentence punctuation; the form the grammar reads. */
    fun normalize(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()
            .replace(SPACES, " ").trimEnd(*TRAILING).trim()

    /** NFKC, lowercase, no whitespace: the form the command words and place names compare in. */
    fun compact(raw: String): String = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).filterNot(Char::isWhitespace)

    /**
     * The normalized text with whitespace removed, plus the index of every kept character in that
     * text, so a span found positionally can be reported back in the user's own spacing.
     */
    private class Folded(val value: String, private val source: String, private val origin: IntArray) {
        fun slice(start: Int, end: Int): String {
            if (start < 0 || end > origin.size || start >= end) return ""
            return source.substring(origin[start], origin[end - 1] + 1).trim()
        }
    }

    private fun fold(text: String): Folded {
        val builder = StringBuilder(text.length)
        // Char.lowercase(Locale) can expand one code unit to several (e.g. İ).
        // Every emitted unit needs its own original index; input length is not a bound.
        val origin = ArrayList<Int>(text.length)
        for (index in text.indices) {
            val character = text[index]
            if (character.isWhitespace()) continue
            for (lower in character.lowercase(Locale.ROOT)) {
                builder.append(lower)
                origin.add(index)
            }
        }
        return Folded(builder.toString(), text, origin.toIntArray())
    }

    private val FOLLOWUPS = setOf("그래안내해", "그래안내해줘", "그래안내해주세요", "그래길안내해", "그래길안내해줘", "그래길안내해주세요",
        "응안내해", "응안내해줘", "응안내해주세요", "응길안내해", "응길안내해줘", "응길안내해주세요",
        "그럼안내해", "그럼안내해줘", "그럼안내해주세요", "그럼길안내해", "그럼길안내해줘", "그럼길안내해주세요",
        "그러면안내해", "그러면안내해줘", "그러면안내해주세요", "그러면길안내해", "그러면길안내해줘", "그러면길안내해주세요")
    fun isFollowup(raw: String): Boolean = compact(normalize(raw)) in FOLLOWUPS

    /** Only the caller holding a current failed-search turn may use this short form.
     * The new destination must be spoken; history and yes/no never supply it. */
    fun correctedWalkingRequest(raw: String, failedDestination: String): NaverVoiceCommand.Request? {
        if (raw.any { it in "?？\"“”‘’" || it.isISOControl() }) return null
        val text = normalize(raw)
        val prefix = Regex("^(?:아니요|아니)[, ]*")
        val suffix = Regex(" *다시$")
        val body = when {
            prefix.containsMatchIn(text) -> text.replaceFirst(prefix, "").replace(suffix, "")
            suffix.containsMatchIn(text) -> text.replace(suffix, "")
            else -> text // A directional answer to the current failed-search question.
        }.trim()
        if (!Regex("(?:으로|로|까지)$").containsMatchIn(body)) return null
        val request = NativeDirectNavigationPolicy.explicitRequest("$body 길 안내해줘") ?: return null
        if (compact(request.destination) in setOf(compact(failedDestination), "집", "회사")) return null
        return request
    }

    fun parse(raw: String): Intent {
        // ASR may omit every space. A standalone confirmation is never a place.
        if (isFollowup(raw)) return Intent(fits = false)
        val addressed = normalize(raw).replaceFirst(Regex("^(?:그래|그럼|그러면)\\s+"), "")
        // Observed phone command: "어 도보로 <place>으로 길안내해줘".
        // Strip only a bounded leading walking directive, never a destination fragment.
        val leadingWalk = Regex("^(?:(?:어|응|네)\\s+)?(?:도보로|걸어서)\\s+")
        val walkingPrefix = leadingWalk.containsMatchIn(addressed)
        val text = addressed.replaceFirst(leadingWalk, "")
            .replaceFirst(Regex("^안경(?:에서|으로)?\\s+"), "")
            // The recorded ASR suffix contains NFKC jamo U+1165. Repair only the command suffix.
            .replace(Regex("(?<=안내)해보ᅥ$"), "해봐")
        if (text.isEmpty()) return Intent(fits = false)
        val folded = fold(text)
        val foldedText = folded.value
        val heads = HEADS.map { head -> head to foldedText.indexOf(head) }
            .filter { it.second >= 0 }.sortedBy { it.second }.map { it.first }
        val mode = when {
            walkingPrefix || WALK_WORDS.any { foldedText.contains(it) } -> Mode.WALK
            CAR_WORDS.any { foldedText.contains(it) } -> Mode.CAR
            PUBLIC_WORDS.any { foldedText.contains(it) } -> Mode.PUBLIC
            else -> Mode.UNSPECIFIED
        }
        val denied = DENY.any { foldedText.contains(it) } || QUOTED.any { text.contains(it) }
        val explanatory = EXPLAIN.any { foldedText.contains(it) }
        val status = STATUS_WORDS.any { foldedText.contains(it) }
        val phone = PHONE.any { foldedText.contains(it) }
        val provider = PROVIDER.any { foldedText.contains(it) }
        val directive = DIRECTIVE.any { foldedText.contains(it) }
        val destination = if (!denied && !explanatory && !status && !phone && !provider &&
            (mode == Mode.WALK || mode == Mode.UNSPECIFIED)) destinationSpan(folded) else null
        return Intent(heads, mode, destination, status, phone, provider, denied, explanatory, directive,
            fits = foldedText.length in 3..400)
    }

    /** The place the utterance itself states in a start command, in the user's own spelling. */
    private fun destinationSpan(folded: Folded): String? {
        for (pattern in START_PATTERNS) {
            val match = pattern.matchEntire(folded.value) ?: continue
            val range = match.groups[1]?.range ?: return null
            return acceptablePlace(folded.slice(range.first, range.last + 1))
        }
        return null
    }

    private fun acceptablePlace(destination: String): String? {
        if (destination.length !in 1..120) return null
        if (destination.any(Char::isISOControl)) return null
        if (destination.any { it in ",.!?;:。！？" }) return null
        val name = compact(destination)
        if (name.isEmpty() || (name.length < 2 && name != "집")) return null
        if (isVaguePlace(name)) return null
        // "여기를 길 안내해줘" must not become the place "여기를 길".
        if (VAGUE_INSIDE.any { name.contains(it) }) return null
        if (REMNANTS.any { name.contains(it) }) return null
        return destination
    }

    /** True when a normalized place name says nothing about where to go. One list for every gate. */
    fun isVaguePlace(compactName: String): Boolean = compactName in VAGUE || NON_PLACE.any { compactName.contains(it) }

    /**
     * Compact spellings that name the navigation start on their own, generated from the same heads
     * the grammar accepts so the catalog cannot drift from the parser. Only command-shaped phrases:
     * a bare `내비` belongs to the status tool, not here.
     */
    fun commandForms(): List<String> {
        val heads = listOf(
            "길안내", "길을안내", "길안네", "길안해", "길알려", "기를안내", "길가르쳐",
            "길찾기", "길찾아", "경로안내", "경로찾기", "경로찾아"
        )
        val forms = LinkedHashSet<String>()
        for (head in heads) {
            forms.add(head)
            forms.add("도보$head")
            forms.add("걸어서$head")
        }
        forms.addAll(listOf(
            "도보안내", "도보로안내", "걸어서안내",
            "길을도보로안내", "길을도보안내", "길을걸어서안내", "길을걸어안내",
            "데려다줘", "데려다주", "데려줘", "데려가줘", "데리고가줘",
            "가는길", "갈길", "가는길찾아", "가는길알려", "가는길안내"
        ))
        return forms.filter { it.length >= 3 }.toList()
    }

    /**
     * Words that recall the device group for a navigation request, spaced and unspaced because
     * [ToolSchemaScope.scopeFor] matches the raw lowercased utterance. Deliberately no bare `안내`:
     * "사용법 안내해줘" is not navigation, and the group fallback would inline twelve schemas.
     */
    fun recallCues(): List<String> = listOf(
        "길안내", "길 안내", "길을안내", "길을 안내", "길안네", "길안해", "길알려", "길찾", "길 찾",
        "경로안내", "경로 안내", "경로찾", "경로 찾",
        "내비", "네비", "데려다", "데려주", "도보안내", "도보 안내",
        "걸어서안내", "걸어서 안내", "가는길", "가는 길", "갈길",
        "길을도보로안내", "길을 도보로 안내", "길을도보안내", "길을 도보 안내",
        "길을걸어서안내", "길을 걸어서 안내", "길을걸어안내", "길을 걸어 안내"
    )
}

// Explicit, foreground phone turns share the native voice parser. Never make
// question-only, memory-attached or external-Agent turns executable.
internal object PhoneNavigationTurn {
    sealed interface Command {
        data class Start(val request: NaverVoiceCommand.Request) : Command
        data object Status : Command
        data object Followup : Command
        data object Confirm : Command
        data object Retry : Command
    }

    // Retry authority comes only from a recent explicit user start, not a model
    // answer, a stale candidate token or an old completed trip.
    data class RetryScope(val epoch: String, val deadline: Long) {
        fun permits(now: Long, currentEpoch: String, settingsMatch: Boolean,
                    alreadyReady: Boolean, competing: Boolean, channelAdmitted: Boolean = true): Boolean =
            now < deadline && epoch == currentEpoch && settingsMatch && !alreadyReady && !competing && channelAdmitted
    }

    // Shared status is not shared consent. A spoken yes may select only the
    // singleton list presented on the preceding native wake, never a phone token.
    fun nativeSingletonConfirmation(command: Command?, presentedCount: Int, sameQuestion: Boolean): Int? =
        if (command == Command.Confirm && presentedCount == 1 && sameQuestion) 1 else null

    fun parse(question: String, allowTools: Boolean, retainHistory: Boolean,
              hasReferences: Boolean, selectedModel: Boolean, hasNavigationContext: Boolean = false): Command? {
        if (!allowTools || !retainHistory || hasReferences || !selectedModel) return null
        val compact = NavigationIntentPolicy.compact(NavigationIntentPolicy.normalize(question))
        // A confirmation is not itself authority: the service must still have a
        // displayed, matching, unexpired singleton candidate token.
        if (hasNavigationContext && question.none { it in "?？\"“”‘’" } &&
            (NavigationIntentPolicy.isFollowup(question) ||
                compact in setOf("어그래", "그래", "응", "네", "예", "좋아", "맞아")))
            return Command.Confirm
        if (hasNavigationContext && question.none { it in "?？\"“”‘’" } &&
            compact in setOf("다시길안내해줘", "다시길안내해주세요", "다시길안내해", "다시해", "다시해줘", "다시해주세요",
                "다시시도해", "다시시도해줘", "다시시도해주세요", "재시도해", "재시도해줘", "재시도해주세요", "다시실행해", "다시실행해줘", "다시실행해주세요"))
            return Command.Retry
        if (NavigationIntentPolicy.isFollowup(question)) return Command.Followup
        if (hasNavigationContext && compact in setOf("요청처리중인현황을설명해줘", "요청처리중인현황을설명해주세요",
                "어디부분에서중단된건지확인해봐", "어디부분에서중단된건지확인해주세요", "어디부분에서중단된건지확인해보세요",
                "지금어디까지진행됐어", "지금어디까지진행됐어요", "처리현황알려줘", "처리현황알려주세요", "왜안되는거야", "왜안되는거예요", "왜안돼", "왜안돼요", "왜안되는거지",
                "왜안되냐", "왜안되는데", "왜안되는데요", "왜안되는지알려줘", "왜안되는지알려주세요", "어떻게된거야", "어떻게된거예요")) return Command.Status
        NativeDirectNavigationPolicy.explicitRequest(question)?.let { return Command.Start(it) }
        if (compact in setOf("네비연결점검해봐", "내비연결점검해봐", "네비연결점검해줘", "내비연결점검해줘", "네비연결점검해주세요", "내비연결점검해주세요", "네비연결점검해보세요", "내비연결점검해보세요") ||
            NaverVoiceCommand.control(question) == NaverVoiceCommand.Control.STATUS ||
            NativeStatusQuestion.parseExplicit(question) == NativeStatusQuestion.Kind.NAVIGATION)
            return Command.Status
        return null
    }
}
