// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class ExternalHudTextTest {
    @Test fun singingTracksOnlyNearbyPrimaryLinesAtUtf8CueBoundaries() {
        val raw = "[00:01]오늘도 함께 걸어갑니다\n[00:05]푸른 하늘을 바라봅니다\n[00:09]오늘도 함께 걸어갑니다\n[00:13]새로운 길을 열어갑니다"
        val translated = "[00:01]Translation first line\n[00:05]Translation second line"
        val timeline = TimedLyrics.bundle(raw, TimedLyrics.Mode.TRANSLATED, translated).timeline
        val rows = timeline.singingCues
        assertEquals(4, rows.size)
        val t = TimedLyrics.SingingTracker(timeline, rows[0].byteOffset)
        assertNull(t.adjacentOffset(rows[0].byteOffset, -1))
        assertEquals(rows[1].byteOffset, t.adjacentOffset(rows[0].byteOffset, 1))
        assertEquals(rows[0].byteOffset, t.adjacentOffset(rows[1].byteOffset, -1))
        assertNull(t.adjacentOffset(rows.last().byteOffset, 1))
        assertNull(t.adjacentOffset(rows[0].byteOffset + 1, 1))
        assertNull(t.matchFinal("Translation first line", 1_000L))
        assertNull(t.matchFinal("새로운 길을 열어갑니다", 2_000L))
        assertNull(t.matchFinal("오늘도 함께", 3_000L))
        assertEquals(rows[1].byteOffset, t.matchFinal("오늘도 함께 걸어갑니다", 4_000L)?.byteOffset)
        assertNull(t.matchFinal("오늘도 함께 걸어갑니다", 5_000L))
        assertEquals(rows[2].byteOffset, t.matchFinal("푸른 하늘을 바라봅니다", 6_000L)?.byteOffset)
        t.seek(rows[2].byteOffset)
        assertEquals(rows[3].byteOffset, t.matchFinal("오늘도 함께 걸어갑니다", 7_000L)?.byteOffset)
        val duplicate = TimedLyrics.parse("[00:01]오늘도 함께 걸어갑니다\n[00:05]오늘도 함께 걸어갑니다\n[00:09]새로운 길을 열어갑니다")
        assertNull(TimedLyrics.SingingTracker(duplicate, duplicate.singingCues.first().byteOffset).matchFinal("오늘도 함께 걸어갑니다", 8_000L))
        assertTrue(rows.all { cue -> timeline.text.toByteArray(Charsets.UTF_8).copyOfRange(cue.byteOffset,
            timeline.text.toByteArray(Charsets.UTF_8).size).toString(Charsets.UTF_8).startsWith(cue.text) })
    }


    @Test fun lyricsLookupRanksFullMetadataAndFiltersInvalidInstrumentalAndDuplicateRows() {
        val q = LyricsLookup.query("가사 시험", "가수 & 이름", 180_000L)
        val endpoint = LyricsLookup.endpoint(q)
        assertTrue(endpoint.startsWith("https://lrclib.net/api/search?track_name="))
        assertTrue(endpoint.contains("%26"))
        assertFalse(endpoint.contains("180000"))
        fun row(id: Int, title: String, duration: Int, raw: String = "[00:01]테스트 가사 문장") =
            org.json.JSONObject().put("id", id).put("trackName", title).put("artistName", q.artist)
                .put("albumName", "시험 앨범").put("duration", duration).put("instrumental", false)
                .put("syncedLyrics", raw)
        val rows = org.json.JSONArray().put(row(1, "가사 시험 (Live)", 180))
            .put(row(2, q.title, 195)).put(row(3, q.title, 181))
            .put(row(3, q.title, 181)).put(row(4, q.title, 180).put("instrumental", true))
            .put(row(5, q.title, 180, "시간표 없음"))
            .put(row(6, q.title, 180, "[00:01]😀"))
        val found = LyricsLookup.parse(rows.toString(), q)
        assertEquals(listOf(3L, 2L, 1L), found.map { it.id })
        assertTrue(found.first().exactMetadata)
        assertFalse(found.last().exactMetadata)
        assertTrue(LyricsLookup.matchesMetadata(found.first(), q))
        assertFalse(LyricsLookup.matchesMetadata(found.last(), q))
        assertEquals(1000L, LyricsLookup.durationDifference(found.first(), q.durationMs))
        assertNull(LyricsLookup.durationDifference(found.first(), -1L))
        assertTrue(runCatching { LyricsLookup.query("곡\n제목", "가수") }.isFailure)
        assertTrue(runCatching { LyricsLookup.query("곡", "") }.isFailure)
    }


    @Test fun longTextKeepsEveryPage() {
        val raw = "한".repeat(251)
        val pages = ExternalHudText.pages(raw)
        assertEquals(listOf(100, 100, 51), pages.map { it.length })
        assertEquals(raw, pages.joinToString(""))
        assertTrue(pages.all(ExternalHudText::validPage))
    }
    @Test fun prefersCompleteSentenceNearPageEnd() {
        val first = "가".repeat(74) + ". "
        val second = "다음 문장의 내용은 " + "나".repeat(60) + "."
        val raw = first + second
        val pages = ExternalHudText.pages(raw)
        assertEquals(first, pages.first())
        assertEquals(raw, pages.joinToString(""))
        assertTrue(pages.all(ExternalHudText::validPage))
    }
    @Test fun doesNotMistakeDecimalForSentenceBoundary() {
        val raw = "가".repeat(72) + " 3.14 " + "나".repeat(40)
        val pages = ExternalHudText.pages(raw)
        assertEquals(100, pages.first().length)
        assertEquals(raw, pages.joinToString(""))
    }
    @Test fun doesNotSplitSurrogatePair() {
        val raw = "가".repeat(99) + "\uD83D\uDE00" + "끝"
        val pages = ExternalHudText.pages(raw)
        assertEquals(99, pages.first().length)
        assertEquals(raw, pages.joinToString(""))
        assertTrue(pages.all(ExternalHudText::validPage))
    }
    @Test fun controlCharactersAndBlankInput() {
        assertEquals(listOf("가 나 다"), ExternalHudText.pages("가\n나\t다"))
        assertTrue(ExternalHudText.pages("\n\t ").isEmpty())
        assertFalse(ExternalHudText.validPage("가\n나"))
        assertFalse(ExternalHudText.validPage(" "))
        assertFalse(ExternalHudText.validPage("가".repeat(101)))
    }
    @Test fun blankOnlyPagesAreNotPresentedAsSendableContent() {
        val pages = ExternalHudText.pages("가".repeat(100) + " ".repeat(200) + "나")
        assertEquals(listOf("가".repeat(100), "나"), pages)
        assertTrue(pages.all(ExternalHudText::validPage))
    }
    @Test fun transportSuccessDoesNotClaimDisplayConfirmation() {
        val pending = ExternalHudTransfer(2, ExternalHudTransfer.Phase.WRITING)
        assertTrue(pending.busy)
        val written = pending.complete(true)
        assertEquals(2, written.page)
        assertFalse(written.busy)
        assertEquals(ExternalHudTransfer.Phase.WRITTEN, written.phase)
        assertTrue(written.label.contains("표시 미확인"))
        assertEquals(written, written.complete(false))
        val failed = pending.complete(false)
        assertFalse(failed.busy)
        assertEquals(ExternalHudTransfer.Phase.FAILED, failed.phase)
    }
    @Test fun explicitTodoVoiceNavigationRechecksSnapshotAndNeverWraps() {
        val next = LocalTodoPolicy.PageAction.NEXT
        val prev = LocalTodoPolicy.PageAction.PREVIOUS
        val reset = LocalTodoPolicy.PageAction.RESET
        assertEquals(next, LocalTodoPolicy.parseExplicit("안경 할 일 다음 페이지 보여줘")?.pageAction)
        assertEquals(prev, LocalTodoPolicy.parseExplicit("레이네오의 할 일 이전 쪽")?.pageAction)
        assertEquals(reset, LocalTodoPolicy.parseExplicit("안경 할 일 목록 다시 읽어줘")?.pageAction)
        assertNull(LocalTodoPolicy.parseExplicit("다음 페이지"))
        assertNull(LocalTodoPolicy.parseExplicit("안경 할 일 다음 페이지 말고 삭제해줘"))
        val items = (1L..4L).map { TodoHudItem(it, "항목$it", 1L, 1L, false) }
        val format = TodoHudPages.Display(TodoHudPages.Mode.PAGED, rows = 2)
        val first = TodoHudPages.voicePage(null, 1L, items, format, reset)
        assertEquals(0, first.cursor.index)
        val phoneSelection = TodoHudPages.selectPage(first.cursor, format.copy(pushOnPage = true), 1)
        assertEquals(1, phoneSelection.index)
        assertEquals(format, phoneSelection.display)
        assertEquals(1, TodoHudPages.voicePage(phoneSelection, 1L, items, format, LocalTodoPolicy.PageAction.CURRENT).cursor.index)
        assertEquals(0, TodoHudPages.voicePage(phoneSelection, 1L, items, format, prev).cursor.index)
        assertTrue(runCatching { TodoHudPages.selectPage(first.cursor, format, 2) }.isFailure)
        val second = TodoHudPages.voicePage(first.cursor, 1L, items, format, next)
        assertEquals(1, second.cursor.index)
        assertEquals(items.drop(2), second.page.items)
        assertEquals(1, TodoHudPages.voicePage(second.cursor, 1L, items, format, next).cursor.index)
        assertEquals(0, TodoHudPages.voicePage(second.cursor, 1L, items, format, prev).cursor.index)
        for (changed in listOf(
            TodoHudPages.voicePage(second.cursor, 2L, items, format, next),
            TodoHudPages.voicePage(second.cursor, 1L, items.drop(1), format, next),
            TodoHudPages.voicePage(second.cursor, 1L, items, format.copy(rows = 3), next))) {
            assertTrue(changed.restarted)
            assertEquals(0, changed.cursor.index)
        }
    }
    @Test fun todoDisplayModesKeepReviewedIdentityAndWireLimit() {
        val items = (1L..10L).map { TodoHudItem(it, "항목$it", 1L, 1L, false) }
        val focus = TodoHudPages.build(items, TodoHudPages.Display(TodoHudPages.Mode.FOCUS))
        assertEquals(items.map { listOf(it) }, focus.map { it.items })
        val groupedFocus = TodoHudPages.build(items, TodoHudPages.Display(TodoHudPages.Mode.FOCUS, focusRows = 3))
        assertEquals(listOf(3, 3, 3, 1), groupedFocus.map { it.items.size })
        assertEquals(items, groupedFocus.flatMap { it.items })
        val paged = TodoHudPages.build(items, TodoHudPages.Display(TodoHudPages.Mode.PAGED, 2))
        assertEquals(listOf(2, 2, 2, 2, 2), paged.map { it.items.size })
        val all = TodoHudPages.build(items, TodoHudPages.Display(TodoHudPages.Mode.FULL))
        assertTrue(all.size < paged.size)
        assertEquals(items, all.flatMap { it.items })
        assertTrue((focus + paged + all).all { ExternalHudText.validPage(it.text) })
        val longItem = items.first().copy(title = "한".repeat(240))
        for (mode in TodoHudPages.Mode.entries) {
            val pages = TodoHudPages.build(listOf(longItem) + items.drop(1), TodoHudPages.Display(mode))
            assertTrue(pages.all { ExternalHudText.validPage(it.text) })
            assertEquals(listOf(longItem) + items.drop(1), pages.flatMap { it.items }.distinct())
            assertEquals(240, pages.joinToString("") { it.text }.count { it == '한' })
        }
        assertEquals(1, TodoHudPages.build(emptyList(), TodoHudPages.Display(TodoHudPages.Mode.FULL)).size)
    }
    @Test fun longTodoContinuationKeepsVisibleIdentityAndCompleteText() {
        val first = TodoHudItem(1L, "짧은 항목", 1L, 1L, false)
        val title = "가".repeat(79) + "😀" + "한" + "나".repeat(170)
        val second = TodoHudItem(2L, title, 1L, 1L, false)
        for (mode in TodoHudPages.Mode.entries) {
            val pages = TodoHudPages.build(listOf(first, second), TodoHudPages.Display(mode))
            val parts = pages.filter { it.items == listOf(second) }
            val anchor = "남은 2개 | 2. "
            assertTrue(parts.size > 1)
            assertTrue(parts.all { it.text.startsWith(anchor) && ExternalHudText.validPage(it.text) })
            assertEquals(title, parts.joinToString("") { it.text.removePrefix(anchor) })
            val fragments = parts.map { it.text.removePrefix(anchor) }
            assertTrue(fragments.all { it == it.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) })
            assertEquals(1, fragments.count { it.contains("한") })
            assertEquals(listOf(first, second), pages.flatMap { it.items }.distinct())
            assertEquals("남은 2개 | 1. 짧은 항목", pages.first().text)
        }
        assertEquals(ExternalHudText.pages(title), ExternalHudText.pages(title, ExternalHudText.PAGE_LENGTH))
    }
    @Test fun reviewedTodoManuscriptPreservesOrderAndDistinguishesUncertainRows() {
        val first = TodoHudItem(4L, "현장 확인", 1L, 1L, true)
        val second = TodoHudItem(7L, "자료 정리\r\n보고", 2L, 2L, false)
        val script = TodoHudPages.manuscript(listOf(first, second), 2)
        assertEquals(2, script.count)
        assertEquals(2, script.unknown)
        assertTrue(script.text.contains("변경 결과 미확인 2개 제외"))
        assertTrue(script.text.contains("1. [ ] 현장 확인\n\n2. [ ] 자료 정리\n    보고"))
        assertTrue(TodoHudPages.manuscript(emptyList(), 0).text.contains("확인된 미완료 항목 없음"))
        assertTrue(runCatching { TodoHudPages.manuscript(listOf(first, first), 0) }.isFailure)
        assertTrue(runCatching { TodoHudPages.manuscript(listOf(first.copy(title = "가".repeat(34_000))), 0) }.isFailure)
        assertTrue(runCatching { TodoHudPages.manuscript(listOf(first.copy(title = "bad\u0000title")), 0) }.isFailure)
    }
    @Test(expected = IllegalArgumentException::class)
    fun oversizedInputRejected() { ExternalHudText.pages("가".repeat(4001)) }

    @org.junit.Test fun readerPagesSupportLongManuscriptsWithoutDiscardingCharacters() {
        val body = "가".repeat(9001) + "끝"
        val pages = ExternalHudText.readerPages(body)
        org.junit.Assert.assertEquals(body, pages.joinToString(""))
        org.junit.Assert.assertTrue(pages.all(ExternalHudText::validPage))
        org.junit.Assert.assertEquals(ExternalHudText.pages("한 문장입니다."), ExternalHudText.readerPages("한 문장입니다."))
        org.junit.Assert.assertTrue(runCatching { ExternalHudText.readerPages("가".repeat(33334)) }.isFailure)
        org.junit.Assert.assertTrue(runCatching { ExternalHudText.readerPages("\uD800") }.isFailure)
    }

    @org.junit.Test fun readerPageChunkBoundariesPreserveInternalSeparators() {
        val cases = listOf(
            "가".repeat(3999) + " " + "나",
            "가".repeat(4000) + " " + "나",
            "가".repeat(3999) + "\n" + "나",
            "  " + "가".repeat(4000) + "\r\n" + "나  ",
            "가".repeat(3999) + "🙂 나"
        )
        for (body in cases) {
            val expected = body.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
            val pages = ExternalHudText.readerPages(body)
            org.junit.Assert.assertEquals(expected, pages.joinToString(""))
            org.junit.Assert.assertTrue(pages.all(ExternalHudText::validPage))
        }
        org.junit.Assert.assertEquals(2, ExternalHudText.READER_VERSION)
    }
}
