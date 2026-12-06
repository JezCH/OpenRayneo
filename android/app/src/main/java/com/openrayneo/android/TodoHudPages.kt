// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/** A reviewed item is identified by the device event, not by its display number or fuzzy title. */
internal data class TodoHudItem(val id: Long, val title: String, val modified: Long, val created: Long, val important: Boolean) {
    companion object {
        fun pending(row: JSONObject): TodoHudItem? {
            if (row.optInt("status", -1) != 0 || row.optString("syncState") == "outcome_unknown") return null
            return TodoHudItem(row.getLong("eventID"), row.getString("title"),
                row.optLong("lastModifiedTime"), row.optLong("createTime"), row.optBoolean("isImportant"))
        }

        fun snapshot(rows: List<JSONObject>): List<TodoHudItem> {
            require(rows.all { it.optInt("status", -1) in 0..1 }) { "할 일 상태를 확인할 수 없습니다." }
            require(rows.map { it.getLong("eventID") }.distinct().size == rows.size) { "중복 할 일 ID를 확인하세요." }
            return rows.mapNotNull(::pending)
        }
    }
}

internal object TodoHudPages {
    data class Page(val text: String, val items: List<TodoHudItem>)

    /** Pack up to three short rows. Long rows keep their complete text in consecutive
     * pages, with the same reviewed item identity, using the existing grapheme-safe
     * wire paginator. Never invent an item or truncate a title. */
    fun build(items: List<TodoHudItem>): List<Page> {
        if (items.isEmpty()) return listOf(Page("기기 미완료 할 일 0개", emptyList()))
        val result = mutableListOf<Page>()
        val prefix = "남은 ${items.size}개 | "
        var text = prefix
        val batch = mutableListOf<TodoHudItem>()
        fun flush() {
            if (batch.isEmpty()) return
            result += Page(text, batch.toList())
            batch.clear()
            text = prefix
        }
        items.forEachIndexed { index, item ->
            val title = item.title.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
            val line = "${index + 1}. ${title.ifBlank { "(제목 없음)" }}"
            require(prefix.length + line.length <= ExternalHudText.MAX_INPUT) { "너무 긴 할 일 제목은 휴대폰에서 확인하세요." }
            if (prefix.length + line.length > ExternalHudText.PAGE_LENGTH) {
                flush()
                ExternalHudText.pages(prefix + line).forEach { fragment -> result += Page(fragment, listOf(item)) }
            } else {
                val separator = if (batch.isEmpty()) "" else " / "
                if (batch.size >= 3 || text.length + separator.length + line.length > ExternalHudText.PAGE_LENGTH) flush()
                text += (if (batch.isEmpty()) "" else " / ") + line
                batch += item
            }
        }
        flush()
        return result
    }
}
