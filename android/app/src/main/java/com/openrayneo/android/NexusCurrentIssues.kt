// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

internal enum class NexusKind { ERROR, ACTION_REQUIRED, RESTRICTION, OBSERVATION_GAP }
internal data class NexusIssue(val id: String, val nodeId: String, val kind: NexusKind,
                              val reason: String, val label: String, val facts: String = "")

/** Presentation only: never change the underlying observations or their counts. */
internal object NexusIssuePresentation {
    fun priority(kind: NexusKind): Int = when (kind) {
        NexusKind.ERROR -> 0
        NexusKind.ACTION_REQUIRED, NexusKind.RESTRICTION -> 1
        NexusKind.OBSERVATION_GAP -> 2
    }

    fun label(kind: NexusKind): String = when (kind) {
        NexusKind.ERROR -> "오류"
        NexusKind.ACTION_REQUIRED -> "조치 필요"
        NexusKind.RESTRICTION -> "제한"
        NexusKind.OBSERVATION_GAP -> "관측 공백"
    }

    fun compact(issues: List<NexusIssue>, limit: Int = 3): List<NexusIssue> =
        issues.filter { it.kind != NexusKind.OBSERVATION_GAP }
            .sortedBy { priority(it.kind) }
            .distinctBy { it.nodeId }
            .take(limit.coerceAtLeast(0))
}

/** Shared independent service observations. No UI owner, raw messages,
 * side effects or inferred causes. App-only rows and guards remain separate. */
internal object NexusCurrentIssues {
    data class Endpoint(val enabled: Boolean, val failure: EndpointFailure?)
    data class Archive(val keyUnavailable: Boolean, val quarantined: Int, val unreadable: Int, val recovered: Int)
    data class Outbox(val keyUnavailable: Boolean, val quarantined: Int, val unreadable: Boolean,
                      val recovered: Boolean, val skipped: Int)
    data class Input(
        val sync: Endpoint, val agent: Endpoint, val exchangeFailed: Boolean, val audioTransferFailed: Boolean,
        val archive: Archive, val outbox: Outbox, val migrationPreviewFailed: Boolean, val migrationFailed: Int,
        val linked: Boolean, val readback: String, val clockSent: Boolean?,
        val audioActive: Boolean, val audioDropped: Int, val mediaCurrent: Boolean, val mediaDropped: Long,
        val navigationClosePending: Boolean, val mediaInterrupted: Boolean, val mediaError: Boolean,
        val hudError: Boolean, val recordError: Boolean, val chatError: Boolean
    )
    /** Independent delivery and execution observations; no causal inference. */
    data class Guards(
        val linked: Boolean, val readback: String, val audioPhase: String,
        val navigationEnabled: Boolean, val notificationsEnabled: Boolean, val focused: Boolean,
        val notificationAllowed: Boolean?, val listenerConnected: Boolean,
        val captionAudioCheck: Boolean, val mediaSamples: Long,
        val approvals: Int, val attention: Int
    )
    fun evaluateGuards(i: Guards): List<NexusIssue> = buildList {
        fun issue(node: String, kind: NexusKind, reason: String, label: String, facts: String = "") {
            add(NexusIssue("$node.$reason", node, kind, reason, label, facts))
        }
        if (i.linked && i.readback == "FAILED") issue("link", NexusKind.ERROR, "DEVICE_READBACK_FAILED", "기기 응답 실패")
        if (i.audioPhase == "FAILED") issue("glasses-audio", NexusKind.ERROR, "AUDIO_DECODER_FAILED", "오디오 디코더 오류")
        if (i.audioPhase == "STALLED") issue("glasses-audio", NexusKind.RESTRICTION, "PCM_STALLED", "최근 PCM 출력 지연")
        fun delivery(node: String) {
            when (i.notificationAllowed) {
                false -> issue(node, NexusKind.RESTRICTION, "NOTIFICATION_PERMISSION", "알림 접근 권한 필요")
                null -> issue(node, NexusKind.OBSERVATION_GAP, "NOTIFICATION_PERMISSION_UNKNOWN", "알림 접근 권한 확인 불가")
                true -> Unit
            }
            if (!i.listenerConnected) issue(node, NexusKind.RESTRICTION, "NOTIFICATION_LISTENER_UNAVAILABLE", "알림 리스너 연결 대기")
            if (!i.linked) issue(node, NexusKind.RESTRICTION, "LINK_NOT_FULL", "안경 전체 연결 필요")
        }
        if (i.navigationEnabled) delivery("navigation")
        if (i.notificationsEnabled) {
            if (i.focused) issue("notifications", NexusKind.RESTRICTION, "FOCUS_POLICY", "집중 모드 전달 제한")
            delivery("notifications")
        }
        if (i.captionAudioCheck) issue("caption", NexusKind.ACTION_REQUIRED, "CAPTION_AUDIO_CHECK", "재생음 PCM 무음 관측", "samples=${i.mediaSamples}")
        if (i.approvals > 0) issue("approval", NexusKind.ACTION_REQUIRED, "APPROVAL_PENDING", "명시 승인 대기", "count=${i.approvals}")
        if (i.attention > 0) issue("ai-work", NexusKind.ACTION_REQUIRED, "AI_WORK_ATTENTION", "작업 재확인 필요", "count=${i.attention}")
    }

    fun evaluate(i: Input): List<NexusIssue> = buildList {
        fun addIssue(node: String, kind: NexusKind, reason: String, label: String, facts: String = "") {
            add(NexusIssue("$node.$reason",node,kind,reason,label,facts))
        }
        fun endpointIssue(node: String, state: Endpoint) {
            val failure = state.failure ?: return
            val label = when (failure) {
                EndpointFailure.BIND_FAILED -> "포트 열기 실패"
                EndpointFailure.SETTINGS_FAILED -> "연결 설정 저장 실패"
                EndpointFailure.LISTENER_FAILED -> "리스너 중단"
                EndpointFailure.LAN_BIND_FAILED -> "LAN 열기 실패 · 로컬 연결은 별도"
                EndpointFailure.LOOPBACK_RESTORE_FAILED -> "로컬 연결 복귀 실패"
            }
            addIssue(node, if (state.enabled) NexusKind.RESTRICTION else NexusKind.ERROR, "ENDPOINT_" + failure.name, label, "listenerEnabled=${state.enabled}")
        }
        endpointIssue("record-sync", i.sync)
        endpointIssue("ai-provider", i.agent)
        if (i.exchangeFailed) addIssue("record-sync", NexusKind.ERROR, "SYNC_EXCHANGE_FAILED", "기록 처리·응답 실패 관측 · 적용 여부 별도 확인")
        if (i.audioTransferFailed) addIssue("record-sync", NexusKind.ERROR, "SYNC_AUDIO_FAILED", "기록 오디오 전송 실패 관측")
        val archive = i.archive
        if (archive.keyUnavailable) addIssue("record-archive", NexusKind.ERROR, "ARCHIVE_KEY_UNAVAILABLE", "기록 키 불일치 · 원본 보존")
        if (archive.quarantined > 0) addIssue("record-archive", NexusKind.RESTRICTION, "ARCHIVE_QUARANTINED", "손상 기록 격리", "count=${archive.quarantined}")
        if (archive.unreadable > 0) addIssue("record-archive", NexusKind.ACTION_REQUIRED, "ARCHIVE_UNREADABLE", "읽기 재시도 필요", "count=${archive.unreadable}")
        if (archive.recovered > 0) addIssue("record-archive", NexusKind.ACTION_REQUIRED, "ARCHIVE_BACKUP_RECOVERED", "이전 저장본 복구 관측", "count=${archive.recovered}")
        val outbox = i.outbox
        if (outbox.keyUnavailable) addIssue("outbox", NexusKind.ERROR, "OUTBOX_KEY_UNAVAILABLE", "작업 대기열 키 불일치")
        if (outbox.quarantined > 0) addIssue("outbox", NexusKind.RESTRICTION, "OUTBOX_QUARANTINED", "작업 대기열 손상 격리", "count=${outbox.quarantined}")
        if (outbox.unreadable) addIssue("outbox", NexusKind.ACTION_REQUIRED, "OUTBOX_UNREADABLE", "작업 대기열 읽기 재시도")
        if (outbox.recovered) addIssue("outbox", NexusKind.ACTION_REQUIRED, "OUTBOX_BACKUP_RECOVERED", "작업 대기열 이전 저장본 복구 관측")
        if (outbox.skipped > 0) addIssue("outbox", NexusKind.ACTION_REQUIRED, "OUTBOX_SKIPPED_ROWS", "읽지 못한 작업 보관", "count=${outbox.skipped}")
        if (i.migrationPreviewFailed) addIssue("migration", NexusKind.ERROR, "MIGRATION_PREVIEW_FAILED", "이전 목록 확인 실패")
        if (i.migrationFailed > 0) addIssue("migration", NexusKind.ERROR, "MIGRATION_TRANSFER_FAILED", "기록 이전 실패 항목", "count=${i.migrationFailed}")
        if (i.linked && i.readback == "STATUS_ONLY") addIssue("link", NexusKind.OBSERVATION_GAP, "DEVICE_SETTINGS_MISSING", "기기 상태 회신 확인 · 설정 회신 미확인")
        if (i.linked && i.readback == "SETTINGS_ONLY") addIssue("link", NexusKind.OBSERVATION_GAP, "DEVICE_STATUS_MISSING", "기기 설정 회신 확인 · 상태 회신 미확인")
        if (i.clockSent == false) addIssue("link", NexusKind.ACTION_REQUIRED, "CLOCK_SEND_FAILED", "안경 시간 전송 실패")
        if (i.audioActive && i.audioDropped > 0) addIssue("glasses-audio", NexusKind.ERROR, "AUDIO_DROP_OBSERVED", "현재 디코더 음성 누락 관측", "count=${i.audioDropped}")
        if (i.mediaCurrent && i.mediaDropped > 0) addIssue("caption", NexusKind.RESTRICTION, "MEDIA_DROP_OBSERVED", "현재 재생음 캡처 누락 관측", "count=${i.mediaDropped}")
        // Keep the historical issue ID stable. This flag is also true after
        // peer END while a voice page prevents release of the reservation.
        if (i.navigationClosePending) addIssue("navigation", NexusKind.ACTION_REQUIRED, "NATIVE_NAV_CLOSE_UNCONFIRMED", "순정 내비 화면 반환 확인 필요")
        if (i.mediaInterrupted) addIssue("caption", NexusKind.ACTION_REQUIRED, "MEDIA_SUBTITLE_PEER_INTERRUPTED", "안경 재생음 자막 세션 중단 관측 · 원인 미확정")
        if (i.mediaError) addIssue("caption", NexusKind.ERROR, "MEDIA_CAPTURE_ERROR", "최근 재생음 캡처 오류")
        if (i.hudError) addIssue("hud", NexusKind.ERROR, "HUD_ERROR_PRESENT", "화면 오류 정보 있음")
        if (i.recordError) addIssue("recording", NexusKind.ACTION_REQUIRED, "RECORD_ERROR_PRESENT", "기록 오류 정보 있음")
        if (i.chatError) addIssue("chat-continuity", NexusKind.ERROR, "CHAT_CONTINUITY_ERROR", "대화 저장 오류")
    }
}
