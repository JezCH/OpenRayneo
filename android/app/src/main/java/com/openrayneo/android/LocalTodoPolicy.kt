// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.util.Locale

/** Explicit local device commands. Never interpret arbitrary speech, a partial title,
 * a model's reply, an ambient recording, or a bare item number as a mutation. */
internal object LocalTodoPolicy {
    enum class Kind { READ, ADD, COMPLETE, RESTORE }
    enum class PageAction { RESET, NEXT, PREVIOUS, CURRENT }
    data class Command(val kind: Kind, val title: String = "", val pageAction: PageAction = PageAction.RESET)
    data class Entry(val id: Long, val title: String, val status: Int, val unknown: Boolean)
    sealed interface Selection {
        data class Found(val id: Long) : Selection
        data class Refused(val message: String) : Selection
        data object Add : Selection
    }
    private val prefix = Regex("^(?:안경|레이네오)(?:의)?\\s*할\\s*일\\s*")
    private val read = setOf("안경할일목록", "안경할일목록보여줘", "안경할일목록알려줘",
        "안경할일보여줘", "안경할일알려줘", "안경할일뭐있어", "안경할일뭐있어요",
        "레이네오할일목록", "레이네오할일목록보여줘", "레이네오할일목록알려줘",
        "레이네오할일보여줘", "레이네오할일알려줘")
    private val suffixes = listOf(
        Regex("\\s*완료\\s*취소\\s*(?:해\\s*줘|해\\s*주세요)$") to Kind.RESTORE,
        Regex("\\s*완료\\s*(?:해\\s*줘|해\\s*주세요)$") to Kind.COMPLETE,
        Regex("\\s*추가\\s*(?:해\\s*줘|해\\s*주세요)$") to Kind.ADD)
    private val ambiguous = Regex("하지\\s*말|하지\\s*마|하지\\s*않|말고|그리고|대신|아니면|한꺼번에")
    fun parse(text: String, source: ConversationSource, backfill: Boolean): Command? =
        if (source == ConversationSource.NATIVE && !backfill) parseExplicit(text) else null

    fun parseExplicit(text: String): Command? {
        val clean = KoreanLanguage.normalize(text).trim().trimEnd('.', '!', '。', '！').trim()
        val compact = clean.trimEnd('?', '？').filterNot(Char::isWhitespace)
        val readKey = compact.replaceFirst("안경의", "안경").replaceFirst("레이네오의", "레이네오")
            .replace("보여주세요", "보여줘").replace("알려주세요", "알려줘")
        if (readKey in read) return Command(Kind.READ)
        // Require the checklist namespace, never interpret an unrelated "next" as a todo command.
        val navigation = readKey.removePrefix("안경할일").takeIf { it != readKey }
            ?: readKey.removePrefix("레이네오할일").takeIf { it != readKey }
        val pageAction = when (navigation) {
            "다음페이지", "다음페이지보여줘", "다음쪽", "다음쪽보여줘" -> PageAction.NEXT
            "이전페이지", "이전페이지보여줘", "이전쪽", "이전쪽보여줘" -> PageAction.PREVIOUS
            "현재페이지", "현재페이지보여줘", "다시표시", "다시보여줘" -> PageAction.CURRENT
            "새로고침", "목록새로고침", "목록다시읽어줘", "다시읽어줘", "목록다시읽어주세요", "다시읽어주세요" -> PageAction.RESET
            else -> null
        }
        if (pageAction != null) return Command(Kind.READ, pageAction = pageAction)
        if (clean.endsWith('?') || clean.endsWith('？') || ambiguous.containsMatchIn(clean) ||
            clean.any { it.isISOControl() || it in charArrayOf('"', '\u201c', '\u201d', '\u2018', '\u2019') }) return null
        val head = prefix.find(clean) ?: return null
        val body = clean.substring(head.range.last + 1)
        for ((suffix, kind) in suffixes) {
            val match = suffix.find(body) ?: continue
            val title = body.substring(0, match.range.first).trim()
            if (title.isEmpty() || title.length > 100 ||
                Regex("^(?:${KoreanCommandNumbers.TOKEN})\\s*번$").matches(title)) return null
            return Command(kind, title)
        }
        return null
    }

    private fun key(title: String) = KoreanLanguage.normalize(title).filterNot(Char::isWhitespace).lowercase(Locale.ROOT)
    fun select(command: Command, entries: List<Entry>): Selection {
        require(command.kind != Kind.READ && command.title.isNotBlank())
        if (entries.map { it.id }.distinct().size != entries.size)
            return Selection.Refused("기기 목록의 항목 ID가 중복되어 변경할 수 없습니다.")
        val same = entries.filter { key(it.title) == key(command.title) }
        if (same.any { it.unknown || it.status !in 0..1 })
            return Selection.Refused("같은 이름의 할 일 변경 결과가 미확인입니다. 목록을 다시 읽으세요.")
        if (command.kind == Kind.ADD)
            return if (same.any { it.status == 0 }) Selection.Refused("같은 이름의 미완료 할 일이 이미 있습니다.") else Selection.Add
        val wanted = if (command.kind == Kind.COMPLETE) 0 else 1
        val matches = same.filter { it.status == wanted }
        return when {
            matches.size == 1 -> Selection.Found(matches.single().id)
            matches.size > 1 -> Selection.Refused("같은 이름의 항목이 여러 개입니다. 휴대폰에서 정확한 항목을 선택하세요.")
            same.isNotEmpty() -> Selection.Refused(if (wanted == 0) "이미 완료된 항목입니다." else "이미 미완료인 항목입니다.")
            else -> Selection.Refused("일치하는 할 일이 없습니다. 정확한 제목을 확인하세요.")
        }
    }
}
