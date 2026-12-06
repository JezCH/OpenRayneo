// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Narrow read-only routing for explicit questions. Never turn passive
 * transcripts, general discussion or mutation requests into device commands. */
internal object NativeStatusQuestion {
    enum class Kind { FIRMWARE, NAVIGATION, WORK, WORK_RESULT, PC_WORK }
    private val firmware = Regex("^(?:(?:지금|현재)?(?:우리|내|이)?(?:안경|레이네오)?(?:의)?(?:펌웨어|페메어|허메어|페메|펌웨어버전)(?:는|이|가|을|를)?(?:버전)?(?:은|는|이|가)?(?:어떤버전인데|몇버전이야|몇이야|뭐야|무엇이야|알려줘|확인해봐|확인해줘|확인|어떻게돼))$")
    private val navigation = Regex("^(?:(?:아니|그러면|지금|현재|우리|안경|레이네오|순정)*(?:내비|네비|내비게이션|네비게이션)(?:의)?(?:연동|연결|지원|작동)(?:상태|여부)?(?:를|을|로|는|이|가)?(?:파악해봐|파악해줘|확인해봐|확인해줘|확인|알려줘|어때|돼|되니|됐어))$")
    private val navigationFailure = Regex("^(?:(?:지금|현재|우리|안경|순정)*(?:내비게이션|네비게이션|내비|네비|길안내)(?:가|이|는|은)?(?:왜안돼|왜안되는지확인해봐|왜안되는지확인해줘|안되는이유알려줘|실패원인확인해줘|실패원인알려줘|실패이유확인해봐))$")
    fun parse(text: String, source: ConversationSource, backfill: Boolean): Kind? {
        if (source != ConversationSource.NATIVE || backfill) return null
        return parseExplicit(text)
    }
    fun parseExplicit(text: String): Kind? {
        val normalized = KoreanLanguage.normalize(text).filterNot { it.isWhitespace() }.trimEnd('?', '？', '.', '!', '。', '！')
        return when {
            normalized.lowercase(java.util.Locale.ROOT) in setOf("작업상태알려줘", "작업현황알려줘", "현재작업상태알려줘",
                "현재작업현황알려줘", "ai작업상태알려줘", "ai작업현황알려줘",
                "현재ai작업상태알려줘", "지금ai작업상태알려줘", "현재진행중인작업알려줘",
                "지금진행중인작업알려줘", "현재작업상태확인해줘", "ai작업상태확인해줘") -> Kind.WORK
            normalized.lowercase(java.util.Locale.ROOT) in setOf("최근ai작업결과알려줘",
                "최근ai작업결과확인해줘", "최근도구작업결과알려줘", "최근도구실행결과알려줘",
                "마지막ai작업결과알려줘", "마지막도구작업결과알려줘") -> Kind.WORK_RESULT
            normalized.lowercase(java.util.Locale.ROOT) in setOf("pc작업상태알려줘", "pc작업결과알려줘",
                "컴퓨터작업상태알려줘", "컴퓨터작업결과알려줘", "pc작업상태확인해줘",
                "컴퓨터작업결과확인해줘") -> Kind.PC_WORK
            firmware.matches(normalized) -> Kind.FIRMWARE
            navigation.matches(normalized) || navigationFailure.matches(normalized) -> Kind.NAVIGATION
            else -> null
        }
    }
}
