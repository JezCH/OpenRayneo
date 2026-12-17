// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/** A reviewed item is identified by the device event, not by its display number or fuzzy title. */
internal data class TodoHudItem(val id: Long, val title: String, val modified: Long, val created: Long, val important: Boolean) {
    companion object {
        fun pending(row: JSONObject): TodoHudItem? = reviewed(row, 0)

        private fun reviewed(row: JSONObject, status: Int): TodoHudItem? {
            if (row.optInt("status", -1) != status || row.optString("syncState") == "outcome_unknown") return null
            return TodoHudItem(row.getLong("eventID"), row.getString("title"),
                row.optLong("lastModifiedTime"), row.optLong("createTime"), row.optBoolean("isImportant"))
        }

        fun snapshot(rows: List<JSONObject>): List<TodoHudItem> = snapshot(rows, 0)

        /** A retained completed row is phone history, not a fresh device confirmation. */
        fun completedHistory(rows: List<JSONObject>): List<TodoHudItem> = snapshot(rows, 1)

        private fun snapshot(rows: List<JSONObject>, status: Int): List<TodoHudItem> {
            require(rows.all { it.optInt("status", -1) in 0..1 }) { "할 일 상태를 확인할 수 없습니다." }
            require(rows.map { it.getLong("eventID") }.distinct().size == rows.size) { "중복 할 일 ID를 확인하세요." }
            return rows.mapNotNull { reviewed(it, status) }
        }
    }
}

internal object TodoHudPages {
    enum class Mode(val label: String) { FOCUS("항목 집중"), PAGED("페이지"), FULL("전체 목록") }
    data class Display(val mode: Mode = Mode.PAGED, val rows: Int = 3, val pushOnPage: Boolean = false, val focusRows: Int = 1) {
        val rowLimit: Int get() = when (mode) {
            Mode.FOCUS -> focusRows.coerceIn(1, 3)
            Mode.PAGED -> rows.coerceIn(2, 10)
            Mode.FULL -> Int.MAX_VALUE
        }
    }
    data class Page(val text: String, val items: List<TodoHudItem>)
    data class Cursor(val revision: Long, val items: List<TodoHudItem>, val display: Display, val index: Int)
    data class VoicePage(val cursor: Cursor, val page: Page, val count: Int, val restarted: Boolean)
    fun selectPage(previous: Cursor, display: Display, index: Int): Cursor {
        val format = display.copy(pushOnPage = false)
        require(index in build(previous.items, format).indices) { "표시할 페이지를 확인하세요." }
        return previous.copy(display = format, index = index)
    }
    class CompletedReview internal constructor(val previous: Cursor, val id: Long)

    fun verifiedCompletion(previous: Cursor?, id: Long, replyId: Long, readBack: Boolean): CompletedReview? {
        if (previous == null || !readBack || id != replyId || previous.items.count { it.id == id } != 1) return null
        return CompletedReview(previous, id)
    }

    /** A verified one-row removal may move the preview, never send a HUD frame. */
    fun nextPreviewAfterCompletion(completion: CompletedReview, fresh: Cursor, hasUnknown: Boolean): Int? {
        val before = completion.previous
        if (hasUnknown || before.revision != fresh.revision || before.display != fresh.display ||
            fresh.index != 0 || fresh.items.isEmpty()) return null
        val removed = before.items.indexOfFirst { it.id == completion.id }
        if (removed < 0 || before.items.filterNot { it.id == completion.id } != fresh.items ||
            fresh.items.distinctBy { it.id }.size != fresh.items.size) return null
        val anchor = fresh.items[minOf(removed, fresh.items.lastIndex)].id
        return build(fresh.items, fresh.display).indexOfFirst { page -> page.items.any { it.id == anchor } }
            .takeIf { it >= 0 }
    }

    /** Re-read every time, and never advance a cursor whose reviewed contents or device generation changed. */
    fun voicePage(previous: Cursor?, revision: Long, items: List<TodoHudItem>, display: Display,
                  action: LocalTodoPolicy.PageAction): VoicePage {
        val format = display.copy(pushOnPage = false)
        val pages = build(items, format)
        val same = previous != null && previous.revision == revision && previous.items == items &&
            previous.display == format && previous.index in pages.indices
        val index = if (!same || action == LocalTodoPolicy.PageAction.RESET) 0 else when (action) {
            LocalTodoPolicy.PageAction.NEXT -> (previous!!.index + 1).coerceAtMost(pages.lastIndex)
            LocalTodoPolicy.PageAction.PREVIOUS -> (previous!!.index - 1).coerceAtLeast(0)
            LocalTodoPolicy.PageAction.CURRENT -> previous!!.index
            LocalTodoPolicy.PageAction.RESET -> 0
        }
        return VoicePage(Cursor(revision, items.toList(), format, index), pages[index], pages.size,
            !same && action != LocalTodoPolicy.PageAction.RESET)
    }
    data class Manuscript(val title: String, val text: String, val count: Int, val unknown: Int,
                          val includesCompleted: Boolean = false)

    /** Pending rows are reviewed against the device read. Optional completed history
     * is explicitly labelled as retained phone data, never a fresh wire readback. */
    fun manuscript(items: List<TodoHudItem>, unknown: Int, completed: List<TodoHudItem>? = null): Manuscript {
        val all = items + completed.orEmpty()
        require(unknown >= 0 && all.map { it.id }.distinct().size == all.size)
        val pendingTitle = "기기 미완료 할 일 · ${items.size}개"
        val title = if (completed == null) pendingTitle
            else "할 일 목록 · 미완료 ${items.size}개 · 휴대폰 완료 기록 ${completed.size}개"
        val body = StringBuilder()
        var bytes = 0
        fun append(value: String) {
            val encoded = value.toByteArray(Charsets.UTF_8)
            require(encoded.size <= TeleprompterFollow.MAX_BYTES - bytes) {
                "원고가 100,000 UTF-8 바이트를 초과합니다. 목록을 줄인 후 다시 시도하세요."
            }
            bytes += encoded.size
            body.append(value)
        }
        append(title + "\n\n")
        if (unknown > 0) append("변경 결과 미확인 ${unknown}개 제외 · 휴대폰 목록 확인 필요\n\n")
        if (completed != null) append(pendingTitle + "\n\n")
        if (items.isEmpty()) append("확인된 미완료 항목 없음\n")
        fun appendItem(index: Int, item: TodoHudItem, mark: String) {
            val text = item.title.replace("\r\n", "\n").replace('\r', '\n')
            require(text.length <= TeleprompterFollow.MAX_BYTES &&
                text.none { it.isISOControl() && it != '\n' && it != '\t' } &&
                text == text.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)) {
                "할 일 제목에 원고로 옮길 수 없는 문자가 있습니다."
            }
            append("${index + 1}. [$mark] " + text.ifBlank { "(제목 없음)" }.replace("\n", "\n    ") + "\n\n")
        }
        items.forEachIndexed { index, item -> appendItem(index, item, " ") }
        completed?.let { history ->
            append("\n휴대폰 보관 완료 기록 · 현재 기기와 일치 여부 미확인\n\n")
            if (history.isEmpty()) append("휴대폰 보관 완료 기록 없음\n")
            history.forEachIndexed { index, item -> appendItem(index, item, "x") }
        }
        return Manuscript(title, body.toString(), all.size, unknown, completed != null)
    }

    /** Focus presents up to three items, paged mode caps the number of rows, and full mode
     * packs as many as the verified wire limit permits. Long rows keep their complete
     * text in consecutive pages with the same reviewed identity. */
    fun build(items: List<TodoHudItem>, display: Display = Display()): List<Page> {
        require(items.map { it.id }.distinct().size == items.size) { "중복 할 일 ID를 확인하세요." }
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
                // Keep the visible list context and item number on every fragment,
                // not only the first page. Reserve its space before splitting.
                val anchor = prefix + "${index + 1}. "
                ExternalHudText.pages(title, ExternalHudText.PAGE_LENGTH - anchor.length).forEach { fragment ->
                    result += Page(anchor + fragment, listOf(item))
                }
            } else {
                val separator = if (batch.isEmpty()) "" else " / "
                if (batch.size >= display.rowLimit || text.length + separator.length + line.length > ExternalHudText.PAGE_LENGTH) flush()
                text += (if (batch.isEmpty()) "" else " / ") + line
                batch += item
            }
        }
        flush()
        return result
    }
}
