// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * What one free request may carry.
 *
 * A free provider publishes a per-minute token ceiling (Groq: 8,000) and the answer is reserved
 * from the same bucket (2,048 for a summary, 512 for a hint), so a single request can carry about
 * 5,952–7,488 input tokens. The app sends the ordinary chat history as up to four turns of
 * 1,000/1,800 characters plus the memory references, and nothing selected that content: a
 * conversation whose recent turns were long produced a request the phone refused to send
 * ("문맥을 줄여 다시 시도하세요") although the user had no way to reduce it — the free path stopped
 * answering exactly when the conversation became useful. A 413 narrows the learned input ceiling
 * of that model and makes the same turn fail again, so the refusal was not self-correcting.
 *
 * This keeps the request inside the ceiling by giving up the least valuable part of the context
 * first, in a fixed order. The current utterance, its speech segments and the memory grant are
 * never touched. Every removed entry is counted, so the answer can say what the model did not see
 * instead of implying that it saw everything, and a turn that cannot fit even after trimming is
 * refused before it spends the free bucket rather than after the provider refuses it.
 */
internal object PromptContextBudget {
    /** One context part that may be reduced, and which end of it is worth least. */
    private class Reducible(val key: String, val dropOldestFirst: Boolean, val label: String, val unit: String)

    /**
     * Ordered by what the conversation loses: earlier turns are "참고일 뿐" (the instruction says so),
     * a repeated earlier request is next, and a memory reference is given up last because an answer
     * that cites the user's own record is the point of the memory path.
     */
    private val reducibles = listOf(
        Reducible("history", dropOldestFirst = true, label = "이전 대화", unit = "턴"),
        Reducible("previousExplicitTurns", dropOldestFirst = true, label = "이전 요청", unit = "건"),
        Reducible("references", dropOldestFirst = false, label = "참고 자료", unit = "건"),
    )

    data class Fitted(val data: JSONObject, val dropped: Map<String, Int>, val overflow: Boolean) {
        /** Fixed vocabulary that joins the answer's route line, e.g. `context=history-2`. */
        val summary: String
            get() = if (dropped.isEmpty()) "context=full" else "context=" + reducibles
                .filter { (dropped[it.key] ?: 0) > 0 }
                .joinToString(",") { it.key + "-" + dropped[it.key] }

        /** What the user is told when the model answered without part of the context. */
        val notice: String?
            get() = if (dropped.isEmpty()) null else "참고: 무료 모델 한도에 맞춰 " + reducibles
                .filter { (dropped[it.key] ?: 0) > 0 }
                .joinToString(", ") { it.label + " " + dropped[it.key] + it.unit } + "을 보내지 않았습니다"
    }

    /**
     * [budget] is the largest input the selected model accepts in one request, or null for an
     * endpoint the free policy does not manage — such a request keeps exactly its previous body.
     * [measure] returns the token estimate of the request that would be sent with a given payload,
     * so the fixed instruction and the current utterance are counted, not just the trimmed part.
     */
    fun fit(data: JSONObject, budget: Int?, measure: (JSONObject) -> Int): Fitted {
        if (budget == null || measure(data) <= budget) return Fitted(data, emptyMap(), false)
        val work = JSONObject(data.toString())
        val dropped = LinkedHashMap<String, Int>()
        for (reducible in reducibles) {
            while (measure(work) > budget) {
                val entries = entries(work, reducible.key) ?: break
                if (entries.length() == 0) break
                entries.remove(if (reducible.dropOldestFirst) 0 else entries.length() - 1)
                dropped[reducible.key] = (dropped[reducible.key] ?: 0) + 1
                // A reference result that lost hits must still say there was more to find.
                if (reducible.key == "references") work.optJSONObject("references")?.put("more", true)
            }
        }
        return Fitted(work, dropped, measure(work) > budget)
    }

    private fun entries(data: JSONObject, key: String): JSONArray? =
        data.optJSONArray(key) ?: data.optJSONObject(key)?.optJSONArray("items")
}
