// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Presentation contract: permission is separate from observed runtime. */
internal object FeatureStatusPolicy {
    enum class Phase(val label: String) {
        OFF("꺼짐"), SETUP("설정 필요"), READY("준비됨"), WAITING("대기 중"),
        ACTIVE("작동 중"), STOPPING("중지 중"), BLOCKED("차단"), ERROR("오류")
    }
    data class Status(val phase: Phase, val detail: String)
    /** Phone-side readiness only. Neither opt-in nor a live link proves a HUD pop-up. */
    enum class PhoneNotificationCondition(val detail: String, val phase: Phase) {
        SELECT_APPS("전달할 앱 선택 필요", Phase.SETUP),
        FORWARDING_OFF("휴대폰 알림 전달 꺼짐", Phase.OFF),
        PERMISSION_REQUIRED("알림 접근 권한 필요", Phase.SETUP),
        SERVICE_WAITING("안경 서비스 실행 대기", Phase.WAITING),
        LISTENER_WAITING("알림 리스너 연결 대기", Phase.WAITING),
        LINK_REQUIRED("안경 통신 연결 필요", Phase.SETUP),
        OUTPUT_OFF("안경 전체 알림 출력 꺼짐", Phase.SETUP),
        FOCUSED("집중 모드 · 전달 제한", Phase.BLOCKED),
        LOCKED_METADATA_OFF("화면 꺼짐·잠금 중 알림 미전달", Phase.SETUP),
        READY("기본 전달 조건 확인 · 실제 표시 미확인", Phase.READY),
    }

    fun phoneNotificationCondition(eligibleCount: Int, forwardingEnabled: Boolean,
                                   permission: Boolean, serviceReady: Boolean, listenerConnected: Boolean,
                                   linkReady: Boolean, outputEnabled: Boolean, focused: Boolean,
                                   lockedMetadata: Boolean): PhoneNotificationCondition = when {
        eligibleCount <= 0 -> PhoneNotificationCondition.SELECT_APPS
        !forwardingEnabled -> PhoneNotificationCondition.FORWARDING_OFF
        !permission -> PhoneNotificationCondition.PERMISSION_REQUIRED
        !serviceReady -> PhoneNotificationCondition.SERVICE_WAITING
        !listenerConnected -> PhoneNotificationCondition.LISTENER_WAITING
        !linkReady -> PhoneNotificationCondition.LINK_REQUIRED
        !outputEnabled -> PhoneNotificationCondition.OUTPUT_OFF
        focused -> PhoneNotificationCondition.FOCUSED
        !lockedMetadata -> PhoneNotificationCondition.LOCKED_METADATA_OFF
        else -> PhoneNotificationCondition.READY
    }

    fun resolve(allowed: Boolean, ready: Boolean, active: Boolean = false,
                waiting: Boolean = false, stopping: Boolean = false,
                blocker: String? = null, error: String? = null,
                readyDetail: String = "사용 가능", setupDetail: String = "설정을 확인하세요",
                activeDetail: String = "실행 중", waitingDetail: String = "실행 조건 대기"): Status = when {
        stopping -> Status(Phase.STOPPING, "종료 및 정리 중")
        error != null -> Status(Phase.ERROR, error)
        active -> Status(Phase.ACTIVE, activeDetail)
        !allowed -> Status(Phase.OFF, "사용 허용 안 됨")
        blocker != null -> Status(Phase.BLOCKED, blocker)
        !ready -> Status(Phase.SETUP, setupDetail)
        waiting -> Status(Phase.WAITING, waitingDetail)
        else -> Status(Phase.READY, readyDetail)
    }
}
