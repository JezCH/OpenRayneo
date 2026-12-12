// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Independent encrypted namespace, not included in general settings import/export or record sync. */
internal object ChatContinuityStore {
    private val persistence = ChatContinuity.PersistenceGate()
    fun open(context: Context): ChatContinuity {
        val storage = AppSettings(context, "ordinary-chat-context")
        return ChatContinuity({
            val row = persistence.read(storage::read)
            if (!row.keys().hasNext()) ChatContinuity.State()
            else {
                check(row.opt("version") == 1 && row.opt("enabled") is Boolean)
                val items = row.getJSONArray("turns")
                require(items.length() <= ChatContinuity.MAX_TURNS)
                fun readTurns(list: JSONArray): List<ChatContinuity.Turn> {
                    require(list.length() <= ChatContinuity.MAX_TURNS)
                    return List(list.length()) { i ->
                        val item = list.getJSONObject(i)
                        ChatContinuity.Turn(item.getString("source"), item.getString("question"), item.getString("answer"))
                    }
                }
                // v1 files without the optional local archive load unchanged.
                // Old readers ignore the new field, so it never becomes reusable context.
                val wakeEnabled = if (row.has("wakeArchiveEnabled")) {
                    check(row.opt("wakeArchiveEnabled") is Boolean)
                    row.getBoolean("wakeArchiveEnabled")
                } else false
                val wakeItems = if (row.has("wakeTurns")) row.getJSONArray("wakeTurns") else JSONArray()
                ChatContinuity.State(row.getBoolean("enabled"), readTurns(items), wakeEnabled, readTurns(wakeItems))
            }
        }, { state ->
            persistence.write {
                storage.save(JSONObject().put("version", 1).put("enabled", state.enabled).put("turns", json(state.turns))
                    .put("wakeArchiveEnabled", state.wakeArchiveEnabled).put("wakeTurns", json(state.wakeTurns)))
            }
        })
    }
    fun json(turns: List<ChatContinuity.Turn>): JSONArray = JSONArray(turns.map {
        JSONObject().put("source", it.source).put("question", it.question).put("answer", it.answer)
    })
}
