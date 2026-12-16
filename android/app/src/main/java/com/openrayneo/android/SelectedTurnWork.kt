// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import java.util.UUID

/** Local correlation only. Durable receipts remain the authority for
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
    data class Operation(val id: String, val name: String, val receiptKey: String? = null)
    data class Turn(val origin: Origin, val operations: List<Operation>, val restored: Boolean = false)
    class Index {
        private val turns = linkedMapOf<String, Turn>()
        fun admit(origin: Origin, id: String, name: String, receiptKey: String? = null): Turn? {
            val existing = turns[origin.id]
            if (existing != null && existing.origin != origin) return null
            if (existing?.operations?.any { it.id == id } == true) return null
            // Selected inference has at most five rounds. Bound this correlation
            // separately from the durable book; no payload or history is copied.
            if ((existing?.operations?.size ?: 0) >= 8) return null
            val turn = Turn(origin, existing?.operations.orEmpty() + Operation(id, name, receiptKey))
            turns.remove(origin.id)
            turns[origin.id] = turn
            while (turns.size > 16) turns.remove(turns.keys.first())
            return turn
        }
        fun latest(): Turn? = turns.values.lastOrNull()
        fun find(id: String): Turn? = turns[id]
    }
    /** One bounded local checkpoint of the last durably recorded turn, not a task queue.
     * Only opaque references are saved. Unrecorded reads, prompts, arguments and results
     * never enter this checkpoint. An unreadable store is not an empty store. */
    class Checkpoint(private val load: () -> String, private val save: (String) -> Unit) {
        private var loaded = false
        private var blocked = false
        private var saved: Turn? = null
        private fun readOnce() {
            if (loaded) return
            loaded = true
            try { saved = load().takeIf { it.isNotEmpty() }?.let(::decode) }
            catch (_: Exception) { blocked = true }
        }
        fun remember(turn: Turn) {
            val durable = turn.operations.filter { it.receiptKey != null }
            if (durable.isEmpty()) return
            readOnce()
            if (blocked) return
            val next = turn.copy(operations = durable, restored = true)
            try { save(encode(next)); saved = next }
            catch (_: Exception) { blocked = true; saved = null }
        }
        fun restore(turnId: String?, current: (Operation) -> Boolean): Turn? {
            readOnce()
            if (blocked) return null
            val turn = saved ?: return null
            if (turnId != null && turn.origin.id != turnId) return null
            return turn.takeIf { it.operations.any(current) }
        }
        private fun encode(turn: Turn): String = buildString {
            append("selected-turn/1\n").append(turn.origin.id).append('|').append(turn.origin.channel.name)
            turn.operations.forEach { append('\n').append(it.id).append('|').append(it.name).append('|').append(it.receiptKey) }
        }.also { decode(it) }
        private fun decode(raw: String): Turn {
            require(raw.length <= 4096)
            val lines = raw.split('\n')
            require(lines.size in 3..10 && lines[0] == "selected-turn/1")
            val origin = lines[1].split('|')
            require(origin.size == 2 && UUID.fromString(origin[0]).toString() == origin[0])
            val operations = lines.drop(2).map { line ->
                val f = line.split('|')
                require(f.size == 3 && f[0].length in 1..128 && f[0].all { it.isLetterOrDigit() || it in "._:@-" })
                require(f[1].length in 1..128 && f[1].all { it.isLetterOrDigit() || it in "._:@-" })
                require(f[2].matches(Regex("[0-9a-f]{64}")))
                Operation(f[0], f[1], f[2])
            }
            require(operations.map { it.id }.distinct().size == operations.size)
            return Turn(Origin(origin[0], Channel.valueOf(origin[1])), operations, restored = true)
        }
    }
    fun summary(turn: Turn, status: (String) -> String?): String = buildString {
        append(if (turn.restored) "저장된 AI 도구 작업 · " else "AI 도구 작업 · ").append(turn.origin.channel.label).append(" 요청")
        if (turn.restored) append("\n최근 저장된 영수증 기준 · 현재 세션이나 전체 작업 기록은 아님")
        turn.operations.forEach { op ->
            append("\n").append(SelectedToolApproval.label(op.name)).append(" · ")
                .append(status(op.id) ?: "현재 결과 기록 조회 불가")
        }
        append("\n도구별 결과 기준 · 전체 요청 완료 및 실제 기기 효과는 별도 확인")
    }
}
