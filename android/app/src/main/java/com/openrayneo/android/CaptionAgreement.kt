// SPDX-License-Identifier: Apache-2.0
// 제안 코드 · OpenRayneo android/app/src/main/java/com/openrayneo/android/CaptionAgreement.kt (신규)
package com.openrayneo.android

/**
 * 원문·번역문의 "확정 접두" 규칙.
 *
 * - [SourceAgreement]: 연속한 ASR 가설의 공통 접두만 확정한다(whisper_streaming의 LocalAgreement-2).
 *   확정분은 줄이지 않으므로 화면이 뒤로 흔들리지 않는다.
 * - [TargetAgreement]: 확정 원문 접두를 다시 번역해 얻은 두 결과의 공통 접두를
 *   한국어 어절 경계까지만 확정한다(SimulStreaming의 confirmed/unconfirmed 분리).
 *
 * 둘 다 순수 Kotlin이므로 JVM 단위테스트로 고정한다.
 */
// A fixed-language SenseVoice playback round can reuse the existing ordered
// asynchronous correction path without changing auto language or two-pass models.
internal object CaptionSenseVoiceScheduling {
    fun fixedMediaAsync(media: Boolean, interim: Boolean, fixedLanguage: Boolean, twoPass: Boolean): Boolean =
        media && interim && fixedLanguage && !twoPass
}

/** A visible draft from an interrupted ASR round has no future final.
 * Its ordinal is consumed without counting a recognized final; late older
 * translations must not overwrite the visible draft, and the next round
 * starts with a distinct ordinal. Undisplayed hypotheses consume nothing. */
internal object CaptionDraftBoundary {
    fun abandonedOrdinal(latestFinal: Long, shownDraft: Long, koreanPartial: Boolean): Long? =
        if (koreanPartial || shownDraft > latestFinal) latestFinal + 1L else null
}

internal class SourceAgreement {
    val committed = ArrayList<String>()
    var pending: List<String> = emptyList()
        private set
    private var last: List<String>? = null

    /** 새 가설을 넣고 이번에 새로 확정된 단어 목록을 돌려준다. */
    fun push(words: List<String>): List<String> {
        val previous = last
        last = words
        if (previous == null) { pending = words; return emptyList() }

        // 확정 접두가 그대로 유지되는지 먼저 본다. 깨졌으면 확정을 되돌리지도, 늘리지도 않는다.
        val keepsCommitment = words.size >= committed.size && words.subList(0, committed.size) == committed
        if (!keepsCommitment) { pending = words; return emptyList() }

        var common = 0
        while (common < previous.size && common < words.size && previous[common] == words[common]) common++
        val target = maxOf(committed.size, common)
        val newly = words.subList(committed.size, target).toList()
        committed.addAll(newly)
        pending = words.subList(target, words.size).toList()
        return newly
    }

    fun confirmedText(separator: String = " "): String = committed.joinToString(separator)

    fun reset() { committed.clear(); pending = emptyList(); last = null }
}

/** Bounded language context based only on authoritative SenseVoice observations.
 * PCM sample positions are captured when inference is requested, not when it returns. */
internal class KoreanPreviewLanguage {
    private var observedAt = -1L
    private var korean = false

    fun observe(language: String?, at: Long) {
        if (at < 0 || at < observedAt) return
        observedAt = at
        korean = language == "ko"
    }

    fun canCarry(now: Long): Boolean = korean && observedAt >= 0 &&
        now - observedAt in 0..32000L

    companion object {
        const val EARLY_CHECK = 10240 // 640 ms of buffered audio
        const val RECHECK = 64000 // 4 s
        const val GRACE = 16000 // maximum extra 1 s
        fun recheckAt(carried: Boolean) = if (carried) EARLY_CHECK else RECHECK
        fun validFor(carried: Boolean, checking: Boolean) =
            recheckAt(carried) + if (carried || checking) GRACE else 0
    }
}

/** Only replay a prior tail across a contiguous VAD split, never splice speech
 * from a different sentence across a silence gap or replay samples already
 * present in a pre-rolled segment. Both positions use the VAD PCM sample axis. */
internal class MediaCaptionBoundary(private val maxSamples: Int = 8000) {
    private var end = -1L
    private var tail = FloatArray(0)

    fun prefixFor(start: Long): FloatArray =
        if (start >= 0 && start == end) tail else FloatArray(0)

    fun remember(start: Long, samples: FloatArray, emitted: String) {
        if (start < 0 || samples.isEmpty() || emitted.isBlank()) {
            end = -1L
            tail = FloatArray(0)
            return
        }
        end = start + samples.size
        tail = samples.copyOfRange((samples.size - maxSamples).coerceAtLeast(0), samples.size)
    }

    // Text alone cannot prove that an entire newly recognized utterance consists
    // of replayed words. Preserve that real hypothesis instead of erasing it.
    fun removeReplay(previous: String, current: String): String =
        CaptionText.stripRepeatedPrefix(previous, current).ifBlank { current }
}

/** Conservative Korean partial rewriting, inspired by Google arXiv:2312.09463.
 * Caller must provide a same-segment, whole-prefix acoustic result, not a tail
 * window or final from another utterance. Ambiguous alignment returns raw fast text.
 * Character spans retain original fast suffix, including spaces and punctuation. */
internal object KoreanPartialRewrite {
    private const val MAX_CHARS = 160
    private fun normalized(s: String): String = s.filter { it.isLetterOrDigit() }.lowercase()

    fun merge(fast: String, precise: String): String {
        val correction = precise.trim()
        val x = normalized(correction)
        val y = normalized(fast)
        if (x.length !in 4..MAX_CHARS || y.length !in 4..MAX_CHARS) return fast
        // The independent recognizer may still be behind. Require a distinctive
        // right-hand anchor and a unique minimum edit-distance prefix.
        var previous = IntArray(y.length + 1) { it }
        var current = IntArray(y.length + 1)
        for (i in x.indices) {
            current[0] = i + 1
            for (j in y.indices) {
                current[j + 1] = minOf(previous[j + 1] + 1, current[j] + 1,
                    previous[j] + if (x[i] == y[j]) 0 else 1)
            }
            val swap = previous; previous = current; current = swap
        }
        val cost = previous.minOrNull() ?: return fast
        if (cost > minOf(8, x.length / 4)) return fast
        val ends = previous.indices.filter { previous[it] == cost }
        if (ends.size != 1) return fast
        val cut = ends.single()
        if (cut < 3 || y.substring(cut - 3, cut) != x.takeLast(3)) return fast
        // No guessed character count: map normalized prefix back to raw span.
        // Reject exotic case-fold expansion rather than cut at the wrong offset.
        var count = 0
        var end = 0
        while (end < fast.length && count < cut) {
            if (fast[end].isLetterOrDigit()) count++
            end++
        }
        if (count != cut || normalized(fast.substring(0, end)).length != cut) return fast
        var suffix = fast.substring(end)
        if (suffix.isNotEmpty() && correction.last() == suffix.first() && !suffix.first().isLetterOrDigit())
            suffix = suffix.substring(1)
        return correction + suffix
    }
}

internal class CaptionInterimGate {
    private var last: Pair<String, String>? = null
    private var repeated = false

    /** Admit one repeated hypothesis for agreement only after fresh decoding,
     * not on each audio window that reuses the same cached result. */
    fun offer(result: Pair<String, String>, allowRepeat: Boolean, freshDecode: Boolean): Boolean {
        if (result != last) {
            last = result
            repeated = false
            return true
        }
        if (!allowRepeat || !freshDecode || repeated) return false
        repeated = true
        return true
    }

    fun reset() { last = null; repeated = false }
}

/**
 * 가설을 비교할 단위. 띄어쓰기가 있는 글은 어절, 없는 글(일본어·중국어)은 3글자 조각으로 나눈다.
 */
internal fun captionWords(text: String): List<String> {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return emptyList()
    if (trimmed.any { it.isWhitespace() }) return trimmed.split(Regex("\\s+"))
    return trimmed.chunked(3)
}

internal object TargetAgreement {
    /** 확정분을 뺀 꼬리만 갱신할 때 쓰는 이어붙이기 규칙. */
    fun join(confirmed: String, tail: String): String = when {
        confirmed.isEmpty() -> tail
        tail.isEmpty() -> confirmed
        else -> confirmed + " " + tail
    }

    /**
     * 두 번역 결과의 공통 접두를 어절 경계까지 확정한다.
     * 어절 중간에서 자르면 "싶/" 같은 조각이 남으므로 마지막 공백까지만 쓴다.
     * @return (확정된 번역 접두, 아직 확정되지 않은 꼬리)
     */
    fun split(previous: String, current: String): Pair<String, String> {
        if (previous.isEmpty()) return "" to current
        var n = 0
        while (n < previous.length && n < current.length && previous[n] == current[n]) n++
        if (n == 0) return "" to current
        val cut = current.lastIndexOf(' ', n - 1)
        if (cut <= 0) return "" to current
        return current.substring(0, cut) to current.substring(cut + 1)
    }
}

/**
 * 발화 중 휴지 길이를 EMA로 학습해 종료 대기 시간을 정한다(LiveKit DynamicEndpointing과 같은 원리).
 * BGM처럼 침묵이 잘 생기지 않는 환경에서도 하한을 둬 반응성을 지킨다.
 */
internal class AdaptiveSilence(
    private val low: Float = 0.45f,
    private val high: Float = 1.30f,
    private val alpha: Float = 0.9f,
    private val margin: Float = 1.6f,
) {
    private var ema: Float? = null

    /** 문장이 이어졌다고 확인된 휴지(초)만 학습한다. 문장 사이 침묵은 넣지 않는다. */
    fun observePause(seconds: Float) {
        if (seconds <= 0f) return
        ema = ema?.let { alpha * it + (1 - alpha) * seconds } ?: seconds
    }

    fun delay(): Float = ema?.let { (it * margin).coerceIn(low, high) } ?: 0.80f
}

/**
 * 번역 초안의 확정 접두와 미확정 꼬리(SimulStreaming의 confirmed/unconfirmed).
 *
 * 확정 접두는 유지한다. 충돌하는 임시 번역은 합성하지 않고 최종 번역을 기다린다.
 * 두 번역의 공통 접두를 어절 경계까지만 확정하는 [TargetAgreement] 규칙을 그대로 쓴다.
 */
internal class TargetDraft {
    var confirmed = ""
        private set
    var display = ""
        private set

    /** @return 지금 화면에 보여 줄 문장(확정 접두 + 새 꼬리). */
    fun merge(current: String): String {
        val next = current.trim()
        if (next.isEmpty()) return display
        if (confirmed.isNotEmpty() && next != confirmed && !next.startsWith("$confirmed ")) {
            // This is a provisional translation. Do not fabricate a hybrid
            // sentence, and do not withdraw what was already read. The final
            // translation is emitted separately by LiveTranslator.
            return display
        }
        val (common, _) = TargetAgreement.split(display, next)
        if (common.length > confirmed.length) confirmed = common
        display = TargetAgreement.join(confirmed, next.removePrefix(confirmed).trimStart(' '))
        return display
    }

    fun reset() { confirmed = ""; display = "" }
}

/**
 * 3중 적응형 문장 종료 판정. 미디어 스트리밍 자막([StreamASR])에서만 쓴다.
 *
 * - 모델의 blank-run 종료는 **힌트**로만 쓴다. VAD가 확인한 침묵과 문장 종결이 함께 맞을 때 닫는다.
 * - 종결 어미/구두점 + 침묵이면 모델 힌트가 없어도 닫는다(BGM에서 blank가 쌓이지 않는 경우).
 * - 같은 가설이 여러 디코드 단계 동안 그대로면 디코더가 멈춘 것으로 보고, 문장이 끝났을 때 닫는다.
 * - 종결 어미가 없으면 힌트 뒤 1.5배까지 기다리고, 그래도 안 끝나면 상한에서 자른다.
 */
internal class CaptionEndpoint(private val silence: AdaptiveSilence = AdaptiveSilence(low = 0.6f, high = 1.3f),
                               private val maxSegmentSeconds: Float = 18f) {
    enum class Reason { ENDPOINT, SENTENCE, STABILITY, LIMIT }

    private var segmentAt = 0L
    private var lastSpeech = 0L
    private var silentSince = -1L
    private var text = ""
    private var stable = 0

    /** 새 문장 구간을 [atSamples]에서 시작한다. */
    fun reset(atSamples: Long) {
        segmentAt = atSamples; lastSpeech = atSamples; silentSince = -1L; text = ""; stable = 0
    }

    /** VAD 한 창의 결과. [atSamples]는 그 창이 끝난 샘플 위치. */
    fun voice(speaking: Boolean, atSamples: Long) {
        if (speaking) {
            if (silentSince >= 0) {
                // 문장이 이어진 휴지라야 학습한다. 문장을 닫는 침묵은 여기 들어오지 않는다.
                val pause = (atSamples - silentSince) / SAMPLE_RATE
                if (pause >= MIN_LEARNED_PAUSE) silence.observePause(pause)
                silentSince = -1L
            }
            lastSpeech = atSamples
        } else if (silentSince < 0) silentSince = atSamples
    }

    /** 지금 닫아야 하면 그 이유, 아니면 null. */
    fun decide(atSamples: Long, endpoint: Boolean, hypothesis: String): Reason? {
        if (hypothesis.isNotEmpty() && hypothesis == text) stable++ else { text = hypothesis; stable = 0 }
        val quiet = if (silentSince >= 0) (atSamples - silentSince) / SAMPLE_RATE else 0f
        val finished = CaptionText.endsSentence(hypothesis)
        if (finished && quiet >= silence.delay()) return if (endpoint) Reason.ENDPOINT else Reason.SENTENCE
        if (finished && stable >= STABLE_DECODES) return Reason.STABILITY
        if (endpoint && quiet >= silence.delay() * FORCE_FACTOR) return Reason.LIMIT
        if ((atSamples - segmentAt) / SAMPLE_RATE >= maxSegmentSeconds) return Reason.LIMIT
        return null
    }

    private companion object {
        const val SAMPLE_RATE = 16_000f
        const val MIN_LEARNED_PAUSE = 0.3f
        const val STABLE_DECODES = 6
        const val FORCE_FACTOR = 1.5f
    }
}
