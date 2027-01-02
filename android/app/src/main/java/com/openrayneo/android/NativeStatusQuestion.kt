// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Narrow read-only routing for explicit questions. Never turn passive
 * transcripts, general discussion or mutation requests into device commands. */
internal object NativeStatusQuestion {
    enum class Kind { FIRMWARE, NAVIGATION, WORK, WORK_RESULT, PC_WORK, PHONE_BATTERY, PHONE_STATUS, PC_DELEGATION_ANSWER, SHARED_ANSWER, SELF_STATUS, DEVELOPMENT_REPORT }
    private val firmware = Regex("^(?:(?:지금|현재)?(?:우리|내|이)?(?:안경|레이네오)?(?:의)?(?:펌웨어|페메어|허메어|페메|펌웨어버전)(?:는|이|가|을|를)?(?:버전)?(?:은|는|이|가)?(?:어떤버전인데|어떤버전인데요|몇버전이야|몇버전이에요|몇버전인가요|몇이야|몇이에요|몇인가요|뭐야|뭐예요|무엇이야|무엇이에요|알려줘|알려주세요|확인해봐|확인해줘|확인해주세요|확인해보세요|확인|어떻게돼요|어떻게돼))$")
    private val navigation = Regex("^(?:(?:아니|그러면|지금|현재|우리|안경|레이네오|순정)*(?:내비|네비|내비게이션|네비게이션)(?:의)?(?:연동|연결|지원|작동)(?:상태|여부)?(?:를|을|로|는|이|가)?(?:파악해봐|파악해줘|파악해주세요|파악해보세요|확인해봐|확인해줘|확인해주세요|확인해보세요|확인|알려줘|알려주세요|어때요|어때|돼요|돼|되니|됐어요|됐어))$")
    private val navigationFailure = Regex("^(?:(?:지금|현재|우리|안경|순정)*(?:내비게이션|네비게이션|내비|네비|길안내)(?:가|이|는|은)?(?:왜안돼|왜안돼요|왜안되는지확인해봐|왜안되는지확인해줘|왜안되는지확인해주세요|왜안되는지확인해보세요|안되는이유알려줘|안되는이유알려주세요|실패원인확인해줘|실패원인확인해주세요|실패원인알려줘|실패원인알려주세요|실패이유확인해봐|실패이유확인해보세요))$")
    // Explicit phone subject only; unqualified battery questions remain glasses queries.
    private val phoneBattery = Regex("^(?:지금|현재)?(?:내)?(?:휴대폰|핸드폰|스마트폰|폰|갤럭시)(?:의)?(?:(?:배터리|베터리|밧데리)(?:잔량)?(?:이|가|은|는|을|를)?(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|얼마야|얼마예요|얼마에요|얼마인가요|얼마남았어|얼마남았어요|얼마나남았어|얼마나남았어요|얼마남았나요|얼마나남았나요|몇(?:퍼센트|프로|%)(?:야|예요|에요|인가요|남았어|남았어요|남았나요)?|상태)|충전(?:상태|여부)?(?:이|가|은|는|을|를)?(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|중이야|중이에요|중인가요|중이니|되고있어|되고있어요|되고있나요))$")
    private val phoneStatus = Regex("^(?:지금|현재)?(?:내)?(?:휴대폰|핸드폰|스마트폰|폰|갤럭시)(?:의)?(?:전체)?(?:상태|현황)(?:를|을|은|는|이|가)?(?:확인|확인해줘|확인해주세요|알려줘|알려주세요|보여줘|보여주세요|어때요|어때|어떻게돼요|어떻게돼)$")
    enum class PhoneCharge { CHARGING, FULL, DISCHARGING, NOT_CHARGING, UNKNOWN }
    data class PhoneBattery(val level: Int, val scale: Int, val charge: PhoneCharge) {
        val percent: Int? get() = if (scale > 0 && level in 0..scale) (level.toLong() * 100 / scale).toInt() else null
        val charging: Boolean? get() = when (charge) {
            PhoneCharge.CHARGING -> true
            PhoneCharge.DISCHARGING, PhoneCharge.NOT_CHARGING -> false
            PhoneCharge.FULL, PhoneCharge.UNKNOWN -> null // Full is not evidence of current charging.
        }
        fun answer() = phoneBatteryAnswer(level, scale, charge)
    }
    /** An observation of app-side state, not a device command or a physical HUD readback.
     * Media labels are only for an explicit local answer and never serialized to a tool receipt. */
    data class PhoneStatus(val sampledAt: Long, val battery: PhoneBattery, val mediaPermission: Boolean?,
                           val mediaStatus: String, val playbackStatus: String?, val mediaLabel: String?,
                           val lyricsState: String, val link: String, val recordingState: String,
                           val aiConfigured: Boolean) {
        fun toolResult() = org.json.JSONObject()
            .put("sampledAt", sampledAt).put("scope", "phone_app_observation")
            .put("phoneBatteryPercent", battery.percent ?: org.json.JSONObject.NULL)
            .put("phoneChargeState", battery.charge.name)
            .put("phoneCharging", battery.charging ?: org.json.JSONObject.NULL)
            .put("mediaPermission", mediaPermission ?: org.json.JSONObject.NULL)
            .put("mediaStatus", mediaStatus)
            .put("selectedPlaybackStatus", playbackStatus ?: org.json.JSONObject.NULL)
            .put("mediaDetailsLocalOnly", true)
            .put("lyricsTeleprompterStatus", lyricsState)
            .put("glassesLinkPhase", link).put("recordingState", recordingState)
            .put("aiConfigured", aiConfigured).put("physicalHudObserved", false)
        fun answer(includeMediaDetails: Boolean = true): String = buildString {
            append(battery.answer())
            append("\n미디어: ").append(playbackStatus ?: mediaStatus)
            append("\n가사: ").append(lyricsState)
            append("\n안경 연결: ").append(link).append(" · 기록: ").append(recordingState)
            append("\nAI 설정: ").append(if (aiConfigured) "구성됨" else "미구성")
            append(" · 실제 HUD 미확인")
            if (includeMediaDetails && !mediaLabel.isNullOrBlank()) append("\n선택 미디어: ").append(mediaLabel)
        }
    }
    fun phoneBatteryAnswer(level: Int, scale: Int, charge: PhoneCharge): String {
        val percent = PhoneBattery(level, scale, charge).percent
        val battery = percent?.let { "휴대폰 배터리 ${it}%" } ?: "휴대폰 배터리 잔량 미확인"
        val charging = when (charge) {
            PhoneCharge.CHARGING -> "충전 중"
            PhoneCharge.FULL -> "충전 완료"
            PhoneCharge.DISCHARGING, PhoneCharge.NOT_CHARGING -> "충전 중 아님"
            PhoneCharge.UNKNOWN -> "충전 상태 미확인"
        }
        return "$battery · $charging"
    }
    fun parse(text: String, source: ConversationSource, backfill: Boolean): Kind? {
        if (source != ConversationSource.NATIVE || backfill) return null
        return parseExplicit(text)
    }
    /** Explicit read-only decision inbox, never a request to approve or execute. */
    fun decisionBrief(text: String): Boolean {
        if (text.length > 120 || text.any { it.isISOControl() }) return false
        val normalized = KoreanLanguage.normalize(text).filterNot(Char::isWhitespace)
            .trimEnd('?', '？', '.', '!', '。', '！')
            .replaceFirst(Regex("^이디스[,，]?"), "")
        return normalized in setOf("결정할일알려줘", "결정할일알려주세요", "승인대기알려줘",
            "승인대기알려주세요", "승인대기몇건이야", "승인대기몇건이에요", "승인대기몇건인가요", "승인대기건수알려줘", "승인대기건수알려주세요",
            "결정대기알려줘", "결정대기알려주세요", "결정대기확인해줘", "결정대기확인해주세요")
    }

    fun decisionAnswer(appPending: Int, pcPending: Int?, attention: Int): String =
        "앱 AI 승인 대기 ${appPending}건 · 재확인 ${attention}건\n" +
            (pcPending?.let { "PC 승인·응답 대기 ${it}건" } ?: "PC 미연결 · 현재 승인 상태 미확인") +
            "\n휴대폰 AI 작업함에서 확인하세요."

    fun parseExplicit(text: String): Kind? {
        val normalized = KoreanLanguage.normalize(text).filterNot { it.isWhitespace() }.trimEnd('?', '？', '.', '!', '。', '！')
        return when {
            decisionBrief(text) -> Kind.WORK
            normalized.replace(",", "").replace("，", "") in setOf(
                "개발용리포트만들어줘", "개발리포트만들어줘", "개발용보고서만들어줘",
                "진단보고서만들어줘", "진단리포트만들어줘", "개발용리포트생성해줘",
                "이디스개발용리포트만들어줘", "이디스진단보고서만들어줘",
                "지금발생한문제를조사하고개발용리포트를만들어줘",
                "이디스지금발생한문제를조사하고개발용리포트를만들어줘",
                "대화포함개발리포트만들어줘", "개발용리포트에대화내용도포함해줘",
                "개발용리포트만들어주세요", "개발리포트만들어주세요", "개발용보고서만들어주세요",
                "진단보고서만들어주세요", "진단리포트만들어주세요", "개발용리포트생성해주세요",
                "이디스개발용리포트만들어주세요", "이디스진단보고서만들어주세요",
                "지금발생한문제를조사하고개발용리포트를만들어주세요",
                "이디스지금발생한문제를조사하고개발용리포트를만들어주세요",
                "대화포함개발리포트만들어주세요", "개발용리포트에대화내용도포함해주세요",
                "진단보고서미리보기") -> Kind.DEVELOPMENT_REPORT
            normalized in setOf("현재네상태를파악해봐", "네상태를파악해봐", "현재네상태를파악해보세요", "네상태를파악해보세요", "네상태알려줘", "현재네상태알려줘",
                "이디스상태알려줘", "이디스현재상태알려줘", "이디스자기진단해줘", "자기진단해줘",
                "시스템상태알려줘", "현재시스템상태알려줘", "시스템상태확인해줘", "전체시스템상태알려줘",
                "네상태알려주세요", "현재네상태알려주세요", "이디스상태알려주세요", "이디스현재상태알려주세요",
                "이디스자기진단해주세요", "자기진단해주세요", "시스템상태알려주세요", "현재시스템상태알려주세요",
                "시스템상태확인해주세요", "전체시스템상태알려주세요") -> Kind.SELF_STATUS
            normalized.lowercase(java.util.Locale.ROOT) in setOf("작업상태알려줘", "작업현황알려줘", "현재작업상태알려줘",
                "현재작업현황알려줘", "ai작업상태알려줘", "ai작업현황알려줘",
                "현재ai작업상태알려줘", "지금ai작업상태알려줘", "현재진행중인작업알려줘",
                "지금진행중인작업알려줘", "현재작업상태확인해줘", "ai작업상태확인해줘",
                "작업상태알려주세요", "작업현황알려주세요", "현재작업상태알려주세요", "현재작업현황알려주세요",
                "ai작업상태알려주세요", "ai작업현황알려주세요", "현재ai작업상태알려주세요", "지금ai작업상태알려주세요",
                "현재진행중인작업알려주세요", "지금진행중인작업알려주세요", "현재작업상태확인해주세요", "ai작업상태확인해주세요") -> Kind.WORK
            normalized.lowercase(java.util.Locale.ROOT) in setOf("최근ai작업결과알려줘",
                "최근ai작업결과확인해줘", "최근도구작업결과알려줘", "최근도구실행결과알려줘",
                "마지막ai작업결과알려줘", "마지막도구작업결과알려줘",
                "최근ai작업결과알려주세요", "최근ai작업결과확인해주세요", "최근도구작업결과알려주세요", "최근도구실행결과알려주세요",
                "마지막ai작업결과알려주세요", "마지막도구작업결과알려주세요") -> Kind.WORK_RESULT
            normalized.lowercase(java.util.Locale.ROOT) in setOf("pc작업상태알려줘", "pc작업결과알려줘",
                "컴퓨터작업상태알려줘", "컴퓨터작업결과알려줘", "pc작업상태확인해줘",
                "컴퓨터작업결과확인해줘", "pc작업상태알려주세요", "pc작업결과알려주세요",
                "컴퓨터작업상태알려주세요", "컴퓨터작업결과알려주세요", "pc작업상태확인해주세요",
                "컴퓨터작업결과확인해주세요") -> Kind.PC_WORK
            normalized.lowercase(java.util.Locale.ROOT) in setOf("pc위임답변보여줘", "pc위임답변알려줘",
                "pc위임답변읽어줘", "컴퓨터위임답변보여줘", "컴퓨터위임답변알려줘", "컴퓨터위임답변읽어줘",
                "pc위임답변보여주세요", "pc위임답변알려주세요", "pc위임답변읽어주세요",
                "컴퓨터위임답변보여주세요", "컴퓨터위임답변알려주세요", "컴퓨터위임답변읽어주세요") -> Kind.PC_DELEGATION_ANSWER
            normalized in setOf("공유대화마지막답변보여줘", "공유대화마지막답변다시보여줘",
                "공유대화최근답변알려줘", "마지막공유답변보여줘", "마지막공유답변다시보여줘",
                "최근공유답변보여줘", "최근공유답변알려줘",
                "공유대화마지막답변보여주세요", "공유대화마지막답변다시보여주세요", "공유대화최근답변알려주세요",
                "마지막공유답변보여주세요", "마지막공유답변다시보여주세요", "최근공유답변보여주세요",
                "최근공유답변알려주세요") -> Kind.SHARED_ANSWER
            phoneBattery.matches(normalized) -> Kind.PHONE_BATTERY
            phoneStatus.matches(normalized) || normalized.lowercase(java.util.Locale.ROOT) in setOf(
                "checkmyphonestatus", "showmyphonestatus", "getphonestatus", "whatismyphonestatus",
                "이디스휴대폰상태알려줘", "edith휴대폰상태알려줘", "이디스휴대폰상태알려주세요", "edith휴대폰상태알려주세요") -> Kind.PHONE_STATUS
            firmware.matches(normalized) -> Kind.FIRMWARE
            navigation.matches(normalized) || navigationFailure.matches(normalized) -> Kind.NAVIGATION
            else -> null
        }
    }
}
