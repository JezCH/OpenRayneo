// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal class ConversationSummarizer {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()
    @Volatile private var call: Call? = null
    fun summarize(record: ConversationRecord, people: List<VoicePerson>, config: JSONObject): ConversationRecord {
        val profile = checkNotNull(AiModelSelection.endpoint(config)) { "모델 선택에서 AI 연결을 설정하세요" }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content",
                ConversationPrompts.render(config.optString("memoryPrompt"), ConversationPrompts.memory) +
                    "\nJSON 반환: summary 문자열, memories 배열. 각 항목에는 source_ids 배열, subject, text, kind가 있고 subject_id는 선택. 각 항목은 반드시 기존 원문 문장 ID를 참조해야 함. 텍스트는 한국어로 작성. transcriptIncomplete가 true이면 전사가 불완전하다는 점을 요약에 명시하고 누락 내용을 추정하지 마세요."))
                .put(JSONObject().put("role", "user").put("content", JSONObject().put("mode", record.mode.name).put("transcriptIncomplete", record.transcriptIncomplete)
                    .put("people", JSONArray(people.map { JSONObject().put("id", it.id).put("name", it.name).put("self", it.self) }))
                    .put("segments", JSONArray(record.segments.map { it.json() })).toString()))
        // The summary and its memories are the longest answer this app asks a model for. A budget
        // that fits only a hint would cut the JSON, and a cut JSON is dropped as an unreadable
        // memory write instead of being stored.
        val content = answer(profile, config, messages).text
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val result = JSONObject(content); val sources = record.segments.associateBy { it.id }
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
        return record.copy(memories = facts, summary = result.getString("summary"), summaryStale = false)
    }

    /**
     * The summary is one read-only model answer, so moving it to the next free candidate costs
     * nothing but a repeat of the same request. The route is recorded the same way as a hint's:
     * a provider that refused on quota is left out, and no paid path is ever tried.
     */
    private fun answer(profile: AiModelSelection.Profile, config: JSONObject, messages: JSONArray): LlmPort.Answer {
        val profiles = AiModelSelection.profiles(config).filter { it.configured }
        var decision = ModelRouter.decide(profile, TaskClass.SUMMARY_MEMORY, TurnLane.TASK, profiles,
            SelectedModelTransport.estimate(messages))
        while (true) {
            try {
                val request = SelectedModelTransport.request(decision.chosen.profile, messages, SUMMARY_ANSWER_TOKENS)
                val current = http.newCall(request); call = current
                return current.execute().use { response -> SelectedModelTransport.read(response) }
            } catch (refusal: ModelCallRefusal) {
                decision = ModelRouter.next(decision, refusal) ?: throw refusal
            }
        }
    }

    fun cancel() { call?.cancel() }
    fun close() { cancel(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }

    private companion object {
        const val SUMMARY_ANSWER_TOKENS = 2_048
    }
}
