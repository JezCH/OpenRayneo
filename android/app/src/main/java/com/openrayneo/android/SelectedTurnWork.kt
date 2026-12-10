// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import java.util.UUID

/** Ephemeral correlation only. Durable receipts remain the authority for
 * execution; this index cannot grant approval, retry or change a receipt. */
internal object SelectedTurnWork {
    private const val KEY = "_localSelectedTurn"
    enum class Channel(val label: String) { PHONE("휴대폰"), GLASSES("안경") }
    data class Origin(val id: String, val channel: Channel) {
        fun attach(args: JSONObject): JSONObject = JSONObject(args.toString()).put(KEY,
            JSONObject().put("id", id).put("channel", channel.name))
        companion object {
            fun takeFrom(args: JSONObject): Origin? {
                val value = args.remove(KEY) as? JSONObject ?: return null
                val id = value.optString("id")
                if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false).not()) return null
                val channel = Channel.values().firstOrNull { it.name == value.optString("channel") } ?: return null
                return Origin(id, channel)
            }
        }
    }
    data class Operation(val id: String, val name: String)
    data class Turn(val origin: Origin, val operations: List<Operation>)
    class Index {
        private val turns = linkedMapOf<String, Turn>()
        fun admit(origin: Origin, id: String, name: String) {
            val existing = turns[origin.id]
            if (existing != null && existing.origin != origin) return
            if (existing?.operations?.any { it.id == id } == true) return
            // Selected inference has at most five rounds. Bound this correlation
            // separately from the durable book; no payload or history is copied.
            if ((existing?.operations?.size ?: 0) >= 8) return
            val turn = Turn(origin, existing?.operations.orEmpty() + Operation(id, name))
            turns.remove(origin.id)
            turns[origin.id] = turn
            while (turns.size > 16) turns.remove(turns.keys.first())
        }
        fun latest(): Turn? = turns.values.lastOrNull()
        fun find(id: String): Turn? = turns[id]
    }
    fun summary(turn: Turn, status: (String) -> String?): String = buildString {
        append("AI 도구 작업 · ").append(turn.origin.channel.label).append(" 요청")
        turn.operations.forEach { op ->
            append("\n").append(SelectedToolApproval.label(op.name)).append(" · ")
                .append(status(op.id) ?: "현재 결과 기록 조회 불가")
        }
        append("\n도구별 결과 기준 · 전체 요청 완료 및 실제 기기 효과는 별도 확인")
    }
}
