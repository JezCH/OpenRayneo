// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.Call
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Writes one record's summary and attributed memories with the free models the app already has.
 *
 * A free provider's per-minute tokens are the ceiling for a *whole request* — answer included — so
 * the phone can send about 5,952 input tokens on Groq's 8,000. A recording longer than that used to
 * be handed to the model in one message, whatever its length: the admission refused it, nothing was
 * written, and the record stayed `summaryStale` with no way forward, which is where EDITH's memory
 * round (M2) stopped. Two things made a real conversation exceed that ceiling: the request carried
 * the recognition record of every utterance (~850 tokens each) instead of its transcript (~120), and
 * there was no way to spread a long transcript over more than one request.
 *
 * So a summary now goes like this:
 *  - the transcript only ([SummaryTranscript]), which makes an ordinary record fit one request;
 *  - a plan that cuts the rest into consecutive parts the same admission will accept, with one
 *    utterance indivisible and reported instead of cut ([SummaryPacking]);
 *  - one model call per part, waited for when the free bucket needs its minute to roll over
 *    ([SummaryPacing], [FreeModelAdmission.waitFor]); a day limit or a size this model refused ends
 *    the run with the previous summary untouched instead of waiting for hours;
 *  - a deterministic merge that keeps every part's summary in order, validates every memory
 *    against the utterances of its own part, and appends the constraints and identifiers taken
 *    verbatim from the record ([SummaryConservation]) so a compressed sentence cannot change what
 *    the record says.
 *
 * A record that fits one request behaves as before: one part, one call, the same answer contract,
 * no appended block.
 */
internal class ConversationSummarizer(
    /** Largest input one request may carry for this model; null keeps a single request. */
    private val budgetFor: (AiModelSelection.Profile, Int) -> Int? = SelectedModelTransport::inputBudget,
    /** The exact charged size of the body one part would send (null: measure the text only). */
    private val tokensFor: (AiModelSelection.Profile, JSONArray, Int) -> Int? = SelectedModelTransport::payloadTokens,
    private val estimateFor: (JSONArray) -> Int = SelectedModelTransport::estimate,
    /** How long this model's free bucket needs before it can take one more part. */
    private val bucketWaitFor: (AiModelSelection.Profile, Int, Int) -> Long = SelectedModelTransport::bucketWait,
    /** Pause used while pacing; tests record it, production sleeps until the moment (or a cancel). */
    private val pauseFor: ((Long) -> Unit)? = null,
) {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()
    @Volatile private var call: Call? = null
    @Volatile private var cancelled = false

    /**
     * Parts already written for a record whose transcript has not changed since.
     *
     * A record long enough to need more parts than one run's wait budget is not abandoned: the
     * next automatic summary continues where this one stopped, so the free minute windows are
     * spent on new parts instead of on rewriting the same ones every minute. Any change to the
     * transcript, the mode or the incomplete flag starts over, and a stored run is only reused
     * when the remaining parts are exactly the ones this plan produced.
     */
    private val progress = object : LinkedHashMap<String, Progress>(4, 0.75f, true) {}

    /**
     * Parts already written of a day summary whose records' contributions have not changed.
     *
     * A day written in several parts is the same situation as a long record: a free minute window
     * can end the run after some parts landed, and the next automatic attempt must continue instead
     * of paying for the same parts again. Parts are keyed by what they were written from, so a
     * record whose summary changed (or a new record of that day) starts the day over rather than
     * mixing two days' text.
     */
    private val dayProgress = object : LinkedHashMap<String, List<String>>(4, 0.75f, true) {}

    fun summarize(record: ConversationRecord, people: List<VoicePerson>, config: JSONObject): ConversationRecord {
        cancelled = false
        val profile = checkNotNull(AiModelSelection.endpoint(config)) { "모델 선택에서 AI 연결을 설정하세요" }
        val system = systemInstruction(config)
        fun messagesOf(segments: List<SpeechSegment>) = messages(record, people, segments, system)
        fun tokensOf(target: AiModelSelection.Profile, segments: List<SpeechSegment>): Int {
            val turn = messagesOf(segments)
            return tokensFor(target, turn, SUMMARY_ANSWER_TOKENS) ?: estimateFor(turn)
        }
        val plan = SummaryPacking.plan(record.segments, budgetFor(profile, SUMMARY_ANSWER_TOKENS)) { segments ->
            tokensOf(profile, segments)
        }
        if (plan is SummaryPacking.Plan.TooLarge)
            throw SummaryTooLarge("기록의 한 문장이 무료 모델 한 요청의 입력 한도를 넘습니다(문장 ${plan.tokens}토큰 / 한도 ${plan.budget}토큰) · 이전 요약은 그대로 두었습니다 · 유료 경로로 전환하지 않음")
        val chunks = (plan as SummaryPacking.Plan.Ready).chunks
        val decision = ModelRouter.decide(profile, TaskClass.SUMMARY_MEMORY, TurnLane.TASK,
            AiModelSelection.profiles(config).filter { it.configured }, tokensOf(profile, chunks.first()))
        return if (chunks.size <= 1) one(record, people, decision, messagesOf(chunks.first()))
        else many(record, people, decision, chunks, ::messagesOf, ::tokensOf)
    }

    /** The whole record in one request: the previous behaviour, down to the answer contract. */
    private fun one(record: ConversationRecord, people: List<VoicePerson>, decision: ModelRouter.Decision,
                    messages: JSONArray): ConversationRecord {
        val answer = send(decision, messages)
        val parsed = decode(answer.text, record.segments, people)
        return record.copy(memories = parsed.memories, summary = parsed.summary, summaryStale = false)
    }

    /** One call per part, with the free bucket's own minute waited for between them. */
    private fun many(record: ConversationRecord, people: List<VoicePerson>, first: ModelRouter.Decision,
                     chunks: List<List<SpeechSegment>>,
                     messagesOf: (List<SpeechSegment>) -> JSONArray,
                     tokensOf: (AiModelSelection.Profile, List<SpeechSegment>) -> Int): ConversationRecord {
        val parts = ArrayList<Part>()
        val pacing = Pacing()
        val fingerprint = fingerprintOf(record)
        val ids = chunks.map { chunk -> chunk.map { it.id } }
        val saved = synchronized(progress) { progress[record.id] }
        val resume = saved != null && saved.fingerprint == fingerprint && saved.written <= ids.size &&
            saved.chunkIds.size == ids.size &&
            saved.chunkIds.subList(saved.written, ids.size) == ids.subList(saved.written, ids.size)
        var start = 0
        if (resume) { parts += saved!!.parts; start = saved.written }
        var decision = first
        chunks.forEachIndexed { index, segments ->
            if (index < start) return@forEachIndexed
            fun stop(reason: SummaryPacing.Reason): Nothing {
                // The parts written so far are kept for the next run: nothing is thrown away.
                remember(record.id, fingerprint, parts, ids)
                throw IllegalStateException(SummaryPacing.message(reason, index + 1, chunks.size))
            }
            // The first part asks the provider directly, so a refusal speaks for itself (payment,
            // auth, retired). Every later part asks the bucket first: a part already written means
            // the minute is spent, and a doomed request would only repeat the same refusal.
            if (index > 0) await(decision.chosen.profile, tokensOf(decision.chosen.profile, segments), pacing, ::stop)
            val answer = sendPart(decision, messagesOf(segments),
                tokensOf(decision.chosen.profile, segments), index + 1, chunks.size, pacing, moved = { next ->
                    decision = next
                    // A different provider is a different bucket: ask it, not the one that refused.
                    await(next.chosen.profile, tokensOf(next.chosen.profile, segments), pacing, ::stop)
                })
            val parsed = decode(answer.text, segments, people)
            parts += Part(segments, parsed.summary, parsed.memories)
            remember(record.id, fingerprint, parts, ids)
        }
        synchronized(progress) { progress.remove(record.id) }
        return merge(record, people, parts)
    }

    private fun remember(recordId: String, fingerprint: String, parts: List<Part>, ids: List<List<String>>) {
        synchronized(progress) {
            progress[recordId] = Progress(fingerprint, parts.toList(), ids, parts.size)
            while (progress.size > MAX_REMEMBERED_RUNS) progress.remove(progress.keys.first())
        }
    }

    /** Everything that changes what the parts must say. */
    private fun fingerprintOf(record: ConversationRecord): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(record.mode.name.toByteArray())
        digest.update(record.transcriptIncomplete.toString().toByteArray())
        for (segment in record.segments) {
            digest.update(segment.id.toByteArray())
            digest.update(segment.text.toByteArray())
            digest.update((segment.personId ?: "-").toByteArray())
            digest.update(segment.timelineAt.toString().toByteArray())
        }
        return digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    /**
     * One part of a running summary, handed over as soon as it is written.
     *
     * A record that is summarized *while it grows* must not lose the parts already paid for when a
     * later part meets a free limit, so every part is committed on its own. [coveredThrough] is the
     * boundary this part advances the record's summary to, [segmentIds] and [fingerprint] bind the
     * words it was written from, [memories] is the whole memory list the record should hold now
     * (this record's earlier memories merged with this part's), and [part]/[total] say how far this
     * pass has got, so the screen can show a pass that is moving instead of a silent "정리 중".
     */
    class RunningPart(val text: String, val memories: List<AttributedMemory>, val coveredThrough: Long,
                      val segmentIds: List<String>, val fingerprint: String,
                      val part: Int, val total: Int)

    /** What one running-summary pass did: parts that landed, and why it stopped before the end. */
    class RunningOutcome(val written: Int, val total: Int, val stop: SummaryPacing.Reason?, val message: String?) {
        /** Nothing new was said since the last pass, so no request was made. */
        val idle: Boolean get() = total == 0
        val done: Boolean get() = total == 0 || (stop == null && written == total)
    }

    /**
     * Writes only the part of [record] its running summary has not covered yet.
     *
     * Each part is passed to [commit] the moment it is written; commit returns false when the record
     * no longer holds the speech the part was written from, and this pass then stops without
     * advancing anything further. A free limit that ends the pass after some parts were committed is
     * returned, not thrown, so the caller keeps the completed parts and tells the user they are
     * continued later; a limit on the very first part is thrown exactly as before.
     */
    fun coverTail(record: ConversationRecord, people: List<VoicePerson>, config: JSONObject,
                  commit: (RunningPart) -> Boolean): RunningOutcome {
        cancelled = false
        val profile = checkNotNull(AiModelSelection.endpoint(config)) { "모델 선택에서 AI 연결을 설정하세요" }
        val system = systemInstruction(config)
        fun messagesOf(segments: List<SpeechSegment>) = messages(record, people, segments, system)
        fun tokensOf(target: AiModelSelection.Profile, segments: List<SpeechSegment>): Int {
            val turn = messagesOf(segments)
            return tokensFor(target, turn, SUMMARY_ANSWER_TOKENS) ?: estimateFor(turn)
        }
        val tail = SummaryCoverage.tail(record)
        if (tail.empty) return RunningOutcome(written = 0, total = 0, stop = null, message = null)
        val plan = SummaryPacking.plan(tail.segments, budgetFor(profile, SUMMARY_ANSWER_TOKENS)) { segments -> tokensOf(profile, segments) }
        if (plan is SummaryPacking.Plan.TooLarge)
            throw SummaryTooLarge("기록의 한 문장이 무료 모델 한 요청의 입력 한도를 넘습니다(문장 ${plan.tokens}토큰 / 한도 ${plan.budget}토큰) · 이전 요약은 그대로 두었습니다 · 유료 경로로 전환하지 않음")
        val chunks = (plan as SummaryPacking.Plan.Ready).chunks
        var decision = ModelRouter.decide(profile, TaskClass.SUMMARY_MEMORY, TurnLane.TASK,
            AiModelSelection.profiles(config).filter { it.configured }, tokensOf(profile, chunks.first()))
        val labels = record.segments.associate { segment -> segment.id to label(record, people, segment) }
        // One part over a record nothing has covered yet is exactly the whole-record summary this
        // app wrote before: no time label, the same answer contract.
        val labelled = chunks.size > 1 || record.summary.isNotBlank()
        val pacing = Pacing()
        var memories = record.memories
        var written = 0
        try {
            chunks.forEachIndexed { index, segments ->
                val message = { reason: SummaryPacing.Reason ->
                    // Parts already saved are what the user is told about; before the first part
                    // lands the message says which part could not be sent at all.
                    SummaryPacing.message(reason, if (written > 0) written else index + 1, chunks.size, committed = written > 0)
                }
                fun halt(reason: SummaryPacing.Reason): Nothing = throw RunStopped(reason, message(reason))
                if (index > 0) await(decision.chosen.profile, tokensOf(decision.chosen.profile, segments), pacing, ::halt)
                val answer = sendPart(decision, messagesOf(segments), tokensOf(decision.chosen.profile, segments),
                    index + 1, chunks.size, pacing, { next ->
                        decision = next
                        // A different provider is a different bucket: ask it, not the one that refused.
                        await(next.chosen.profile, tokensOf(next.chosen.profile, segments), pacing, ::halt)
                    }, message)
                val parsed = decode(answer.text, segments, people)
                val text = buildString {
                    if (labelled) append(rangeLabel(record, segments)).append('\n')
                    append(parsed.summary.trim())
                    SummaryConservation.render(SummaryConservation.extract(segments)) { labels[it] }
                        ?.let { block -> append("\n\n").append(block) }
                }
                memories = dedupe(memories + parsed.memories).take(MAX_MEMORIES)
                val through = record.endTimeOf(segments.last())
                val landed = commit(RunningPart(text, memories, through, segments.map { it.id },
                    SummaryCoverage.fingerprint(record, segments), index + 1, chunks.size))
                if (!landed) return RunningOutcome(written, chunks.size, null, null)
                written++
            }
        } catch (stopped: RunStopped) {
            return RunningOutcome(written, chunks.size, stopped.reason, stopped.message)
        }
        return RunningOutcome(written, chunks.size, null, null)
    }

    /** A free limit that ends a running-summary pass after some of its parts already landed. */
    private class RunStopped(val reason: SummaryPacing.Reason, override val message: String) : Exception(message)

    /**
     * A day's summary, written from the summaries its records already have ([DayDigest]).
     *
     * The day used to be planned and sent as one transcript, so an all-day recording cost a second
     * full read of the day (the live summaries had already read it once), the 15-second retry
     * re-planned every utterance each time a free limit cut the run short, and the parts already
     * paid for were lost with the process. Now the day reads at most one summary per record: a
     * record whose own summary covers all of its speech and all of it lies in this day is used as
     * it stands; any other record is read from its own transcript, that record alone. Only the
     * day's records are compressed by a model here, so a normal day is one request.
     *
     * The verbatim block of constraints and identifiers is always appended, from the day's own
     * speech: the record-level blocks are not fed to the model (they would be paraphrased and paid
     * for twice), so this is what keeps a prohibition or a file name checkable in the day's text.
     */
    fun summarizeDay(records: List<ConversationRecord>, date: String, people: List<VoicePerson>,
                     config: JSONObject): String? {
        cancelled = false
        val profile = checkNotNull(AiModelSelection.endpoint(config)) { "모델 선택에서 AI 연결을 설정하세요" }
        val picks = DayDigest.picks(records, date, ::dayOf)
        if (picks.isEmpty()) return null
        val sections = picks.map { pick ->
            when (pick) {
                is DayDigest.Pick.Written -> DayDigest.Section(pick.recordId, pick.fromMS, pick.toMS, pick.summary)
                // The record's own day part, read the way any record is read: in parts that fit one
                // free request, each utterance once, its constraints quoted from its own speech.
                is DayDigest.Pick.Unwritten -> DayDigest.Section(pick.record.id, pick.fromMS, pick.toMS,
                    SummaryConservation.narrative(summarize(pick.record, people, config).summary))
            }
        }
        val system = dayInstruction(config)
        fun messagesOf(part: List<DayDigest.Section>) = dayMessages(date, part, system)
        fun tokensOf(target: AiModelSelection.Profile, part: List<DayDigest.Section>): Int {
            val turn = messagesOf(part)
            return tokensFor(target, turn, DAY_ANSWER_TOKENS) ?: estimateFor(turn)
        }
        val plan = DayDigest.pack(sections, budgetFor(profile, DAY_ANSWER_TOKENS)) { part -> tokensOf(profile, part) }
        if (plan is DayDigest.Plan.TooLarge)
            throw SummaryTooLarge("기록 하나의 요약이 무료 모델 한 요청의 입력 한도를 넘습니다(기록 ${plan.section.recordId} / ${plan.tokens}토큰 / 한도 ${plan.budget}토큰) · 이전 요약은 그대로 두었습니다 · 유료 경로로 전환하지 않음")
        val parts = (plan as DayDigest.Plan.Ready).parts
        var decision = ModelRouter.decide(profile, TaskClass.SUMMARY_MEMORY, TurnLane.TASK,
            AiModelSelection.profiles(config).filter { it.configured }, tokensOf(profile, parts.first()))
        if (parts.size == 1) {
            val text = decodeDay(send(decision, messagesOf(parts.first())).text)
            return mergeDay(records, date, people, listOf(parts.first()), listOf(text))
        }
        val fingerprint = dayFingerprint(date, sections)
        val written = ArrayList(synchronized(dayProgress) { dayProgress[fingerprint] }.orEmpty())
        val pacing = Pacing()
        try {
            parts.forEachIndexed { index, part ->
                if (index < written.size) return@forEachIndexed
                fun halt(reason: SummaryPacing.Reason): Nothing =
                    throw RunStopped(reason, SummaryPacing.message(reason, written.size + 1, parts.size, committed = written.isNotEmpty()))
                if (index > 0) await(decision.chosen.profile, tokensOf(decision.chosen.profile, part), pacing, ::halt)
                val answer = sendPart(decision, messagesOf(part), tokensOf(decision.chosen.profile, part),
                    index + 1, parts.size, pacing, { next ->
                        decision = next
                        // A different provider is a different bucket: ask it, not the one that refused.
                        await(next.chosen.profile, tokensOf(next.chosen.profile, part), pacing, ::halt)
                    }, { reason -> SummaryPacing.message(reason, written.size + 1, parts.size, committed = written.isNotEmpty()) })
                written += decodeDay(answer.text)
                synchronized(dayProgress) {
                    dayProgress[fingerprint] = written.toList()
                    while (dayProgress.size > MAX_REMEMBERED_RUNS) dayProgress.remove(dayProgress.keys.first())
                }
            }
        } catch (stopped: RunStopped) {
            // The run stopped on its own free-limit pacing; the caller decides whether that is a
            // spent window or a pause worth retrying ([SummaryRetryLedger.reasonOf]).
            throw SummaryPacingStop(stopped.reason, stopped.message)
        }
        synchronized(dayProgress) { dayProgress.remove(fingerprint) }
        return mergeDay(records, date, people, parts, written, parts.size)
    }

    /** The day's parts in time order, then what must not be compressed away, quoted from the day. */
    private fun mergeDay(records: List<ConversationRecord>, date: String, people: List<VoicePerson>,
                         parts: List<List<DayDigest.Section>>, written: List<String>, total: Int = 1): String {
        val text = StringBuilder()
        parts.forEachIndexed { index, part ->
            if (index > 0) text.append("\n\n")
            if (total > 1) text.append(rangeLabel(part.first().fromMS, part.last().toMS)).append('\n')
            text.append(written[index].trim())
        }
        val daySegments = ArrayList<SpeechSegment>()
        val labels = HashMap<String, String>()
        records.forEach { record ->
            record.segments.filter { dayOf(record.timeOf(it)) == date }.forEach { segment ->
                daySegments += segment
                labels[segment.id] = label(record, people, segment)
            }
        }
        SummaryConservation.render(SummaryConservation.extract(daySegments)) { labels[it] }
            ?.let { block -> text.append("\n\n").append(block) }
        return text.toString()
    }

    /** Everything a day part was written from; a changed record starts the day over. */
    private fun dayFingerprint(date: String, sections: List<DayDigest.Section>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(date.toByteArray())
        for (section in sections) {
            digest.update(section.recordId.toByteArray())
            digest.update(section.fromMS.toString().toByteArray())
            digest.update(section.toMS.toString().toByteArray())
            digest.update(section.text.toByteArray())
        }
        return digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    private fun decodeDay(content: String): String {
        val text = content.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        return JSONObject(text).getString("summary").trim()
    }

    private fun dayInstruction(config: JSONObject) = ConversationPrompts.render(config.optString("dayPrompt"), DAY_PROMPT) +
        "\nJSON 반환: summary 문자열 하나. 입력에 없는 내용을 만들지 말고, 나온 사람·수치·날짜는 주어진 요약의 표기를 그대로 쓴다. 텍스트는 한국어로 작성."

    private fun dayMessages(date: String, sections: List<DayDigest.Section>, system: String): JSONArray = JSONArray()
        .put(JSONObject().put("role", "system").put("content", system))
        .put(JSONObject().put("role", "user").put("content", JSONObject().put("date", date).put("sections",
            JSONArray(sections.map { section -> JSONObject().put("recordId", section.recordId)
                .put("from", clockLabel(section.fromMS)).put("to", clockLabel(section.toMS)).put("summary", section.text) })).toString()))

    /** Which day an instant belongs to, in this device's timezone. */
    private fun dayOf(at: Long): String = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    /** One request with the existing quota failover — the single-part path, unchanged. */
    private fun send(decision: ModelRouter.Decision, messages: JSONArray): LlmPort.Answer {
        var current = decision
        while (true) {
            try {
                return execute(current, messages)
            } catch (refusal: ModelCallRefusal) {
                current = ModelRouter.next(current, refusal) ?: throw refusal
            }
        }
    }

    /**
     * One part. A minute window is waited for on the same model — that is all it is; a provider
     * that has no quota left is still moved away from, and a limit that waiting cannot lift ends
     * the run with the previous summary in place.
     */
    private fun sendPart(decision: ModelRouter.Decision, messages: JSONArray, inputTokens: Int,
                         part: Int, total: Int, pacing: Pacing,
                         moved: (ModelRouter.Decision) -> Unit,
                         messageOf: (SummaryPacing.Reason) -> String = { SummaryPacing.message(it, part, total) }): LlmPort.Answer {
        var current = decision
        var waited = 0
        while (true) {
            try {
                return execute(current, messages)
            } catch (refusal: ModelCallRefusal) {
                fun stop(reason: SummaryPacing.Reason): Nothing = when {
                    // A minute window is not the user's to fix by shortening anything, so the
                    // pacing message says what happened to this record instead of the refusal's
                    // advice about the request. A day or a cooldown speaks for itself.
                    refusal.code in MINUTE_CODES -> throw IllegalStateException(messageOf(reason))
                    else -> throw refusal
                }
                if (refusal.code in MINUTE_CODES && waited < MAX_PACING_STEPS) {
                    waited++
                    await(current.chosen.profile, inputTokens, pacing, ::stop)
                    continue
                }
                val next = ModelRouter.next(current, refusal)
                if (next != null) {
                    current = next
                    moved(current)
                    continue
                }
                // Nothing free is left to move to; the provider's own cooldown may still lift.
                if (refusal.code in WAITABLE && waited < MAX_PACING_STEPS) {
                    waited++
                    await(current.chosen.profile, inputTokens, pacing, ::stop)
                    continue
                }
                stop(SummaryPacing.Reason.LIMITED)
            }
        }
    }

    private fun execute(decision: ModelRouter.Decision, messages: JSONArray): LlmPort.Answer {
        val request = SelectedModelTransport.request(decision.chosen.profile, messages, SUMMARY_ANSWER_TOKENS)
        val running = http.newCall(request)
        call = running
        return running.execute().use { response -> SelectedModelTransport.read(response) }
    }

    /** Waits for the free bucket, or stops this run when waiting cannot make room. */
    private fun await(profile: AiModelSelection.Profile, inputTokens: Int, pacing: Pacing,
                      stop: (SummaryPacing.Reason) -> Nothing) {
        repeat(MAX_PACING_STEPS) {
            val step = SummaryPacing.step(bucketWaitFor(profile, inputTokens, SUMMARY_ANSWER_TOKENS), pacing.spent)
            when (step) {
                SummaryPacing.Step.Send -> return
                is SummaryPacing.Step.Pause -> { hold(step.millis); pacing.spent += step.millis }
                is SummaryPacing.Step.Stop -> stop(step.reason)
            }
        }
        stop(SummaryPacing.Reason.LIMITED)
    }

    private fun hold(millis: Long) {
        pauseFor?.let { pause -> pause(millis); return }
        val until = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < until) {
            check(!cancelled) { "요약 취소" }
            Thread.sleep(minOf(200L, (until - System.currentTimeMillis()).coerceAtLeast(1L)))
        }
    }

    /**
     * Joins the parts without asking a model again: a model's second rewrite is where detail dies,
     * and a whole-record reduce request would need the very budget the parts were split for. Each
     * part keeps its own time range, the memories are merged by what they say rather than by how
     * the model phrased a subject twice, and the record's constraints and identifiers are appended
     * verbatim so the summary can be checked against the transcript.
     */
    private fun merge(record: ConversationRecord, people: List<VoicePerson>, parts: List<Part>): ConversationRecord {
        val text = StringBuilder()
        parts.forEachIndexed { index, part ->
            if (index > 0) text.append("\n\n")
            text.append(rangeLabel(record, part.segments)).append('\n').append(part.summary.trim())
        }
        val labels = record.segments.associate { segment -> segment.id to label(record, people, segment) }
        SummaryConservation.render(SummaryConservation.extract(record.segments)) { labels[it] }
            ?.let { block -> text.append("\n\n").append(block) }
        val merged = dedupe(parts.flatMap { it.memories })
        val memories = merged.take(MAX_MEMORIES)
        if (memories.size < merged.size)
            text.append("\n\n기억 항목이 많아 앞의 ").append(memories.size).append("건만 저장했습니다 (원문은 기록에 그대로 있음)")
        return record.copy(memories = memories, summary = text.toString(), summaryStale = false)
    }

    /** The same fact said twice in two parts is one memory that cites both utterances. */
    private fun dedupe(all: List<AttributedMemory>): List<AttributedMemory> {
        val seen = HashMap<String, Int>()
        val out = ArrayList<AttributedMemory>()
        for (memory in all) {
            val key = normalize(memory.subject) + '\u0000' + normalize(memory.text) + '\u0000' + memory.kind
            val at = seen[key]
            if (at == null) {
                seen[key] = out.size
                out += memory
            } else {
                val previous = out[at]
                out[at] = previous.copy(sourceIds = (previous.sourceIds + memory.sourceIds).distinct())
            }
        }
        return out
    }

    private fun decode(content: String, segments: List<SpeechSegment>, people: List<VoicePerson>): Part {
        val text = content.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val result = JSONObject(text)
        val sources = segments.associateBy { it.id }
        val memories = result.getJSONArray("memories")
        val facts = (0 until memories.length()).map { index ->
            val item = memories.getJSONObject(index)
            val ids = item.getJSONArray("source_ids").let { list -> List(list.length()) { list.getString(it) } }
            check(ids.isNotEmpty() && ids.all { it in sources }) { "모델의 기억이 존재하지 않는 원문을 참조해 저장하지 않음" }
            val speakerIds = ids.map { sources[it]?.personId }.distinct()
            val subjectId = item.optString("subject_id").takeIf { id -> people.any { it.id == id } }
            AttributedMemory(sourceIds = ids, speakerId = speakerIds.singleOrNull(), subjectId = subjectId,
                subject = item.getString("subject"), text = item.getString("text"), kind = item.optString("kind", "陈述"))
        }
        return Part(segments, result.getString("summary"), facts)
    }

    private fun systemInstruction(config: JSONObject) =
        ConversationPrompts.render(config.optString("memoryPrompt"), ConversationPrompts.memory) +
            "\nJSON 반환: summary 문자열, memories 배열. 각 항목에는 source_ids 배열, subject, text, kind가 있고 subject_id는 선택. 각 항목은 반드시 기존 원문 문장 ID를 참조해야 함. 텍스트는 한국어로 작성. transcriptIncomplete가 true이면 전사가 불완전하다는 점을 요약에 명시하고 누락 내용을 추정하지 마세요."

    private fun messages(record: ConversationRecord, people: List<VoicePerson>, segments: List<SpeechSegment>,
                         system: String): JSONArray = JSONArray()
        .put(JSONObject().put("role", "system").put("content", system))
        .put(JSONObject().put("role", "user").put("content",
            JSONObject().put("mode", record.mode.name).put("transcriptIncomplete", record.transcriptIncomplete)
                .put("people", JSONArray(people.map { JSONObject().put("id", it.id).put("name", it.name).put("self", it.self) }))
                .put("segments", SummaryTranscript.payload(segments)).toString()))

    private fun rangeLabel(record: ConversationRecord, segments: List<SpeechSegment>): String =
        rangeLabel(record.timeOf(segments.first()), record.endTimeOf(segments.last()))

    private fun rangeLabel(fromMS: Long, toMS: Long): String {
        val from = clockLabel(fromMS)
        val to = clockLabel(toMS)
        return if (from == to) from else "$from–$to"
    }

    /** Where an utterance is in the record, so a kept quote can be found again. */
    private fun label(record: ConversationRecord, people: List<VoicePerson>, segment: SpeechSegment): String {
        val who = people.firstOrNull { it.id == segment.personId }?.name
            ?: record.speakerPeople[segment.speaker] ?: segment.speaker
        return clockLabel(record.timeOf(segment)) + " " + who
    }

    private fun clockLabel(at: Long): String = CLOCK.format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))

    private fun normalize(text: String) = text.replace(Regex("\\s+"), " ").trim().lowercase()

    private data class Part(val segments: List<SpeechSegment>, val summary: String, val memories: List<AttributedMemory>)

    /** Parts written so far for one record, and the plan they belong to. */
    private data class Progress(val fingerprint: String, val parts: List<Part>,
                                val chunkIds: List<List<String>>, val written: Int)

    /** How long this run has already waited for free-tier windows. */
    private class Pacing(var spent: Long = 0L)


    fun cancel() { cancelled = true; call?.cancel() }
    fun close() { cancel(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }

    private companion object {
        const val SUMMARY_ANSWER_TOKENS = 2_048
        /** The day reads record summaries, not speech, so its answer is the same size as a record's. */
        const val DAY_ANSWER_TOKENS = 2_048
        val DAY_PROMPT = """너는 하루 동안의 기록을 정리한다. 입력은 그날 기록들의 시간별 요약이다.
            |하루 전체를 시간 순서로 하나의 일일 요약으로 정리한다. 시간대별로 무엇이 있었는지, 결정·할 일·확인할 것이 무엇인지 드러나게 쓴다.
            |주어진 요약에 없는 내용을 추측해 쓰지 않고, 같은 말을 반복하지 않는다. 화자 이름·수치·날짜·파일 이름은 입력의 표기를 그대로 옮긴다.
            |요약들 사이의 시각(from·to)으로 순서를 확인하고, 하루에 여러 기록이 있으면 기록 경계를 넘어 같은 주제를 이어 쓴다.""".trimMargin()
        /** Pauses one part may take before this run gives up on the free tier's window. */
        const val MAX_PACING_STEPS = 4
        /** A wait turns these into an answer; anything else is a day, a size or a closed state. */
        val MINUTE_CODES = setOf("tokens-minute", "requests-minute")
        val WAITABLE = MINUTE_CODES + "cooling-down"
        /** Bound on stored memories when a long record is summarized in many parts. */
        const val MAX_MEMORIES = 240
        /** Records whose unfinished parts are remembered between runs. */
        const val MAX_REMEMBERED_RUNS = 4
        val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}
