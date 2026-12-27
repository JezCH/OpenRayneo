// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Pure presentation policy shared by foreground UI and persistent service notification.
 * No probing, network activity, persisted telemetry or action side effects. */
internal object SystemStatusPolicy {
    enum class Phase { OFF, READY, WAITING, ACTIVE, BUSY, BLOCKED, ERROR, UNKNOWN }
    data class Status(val phase: Phase, val label: String)
    fun link(phase: String, retry: Boolean, closing: Boolean): Status = when {
        closing || phase == "CLOSING" -> Status(Phase.BUSY, "연결 해제 중")
        phase == "FULL" -> Status(Phase.READY, "연결됨")
        phase == "BLE_ONLY" -> Status(Phase.BLOCKED, "BLE만 연결")
        phase == "SCANNING" -> Status(Phase.BUSY, "검색 중")
        phase == "CONNECTING" -> Status(Phase.BUSY, "연결 중")
        retry || phase == "RETRY_WAIT" -> Status(Phase.WAITING, "재연결 대기")
        phase == "DISCONNECTED" -> Status(Phase.OFF, "미연결")
        else -> Status(Phase.UNKNOWN, "미확인")
    }
    fun capture(running: Boolean, stopping: Boolean, replay: Boolean, transcriptOnly: Boolean,
                resume: Boolean, pcm: String, enrollment: Boolean): Status = when {
        stopping -> Status(Phase.BUSY, if (replay) "재전사 마무리 중" else "기록 마무리 중")
        running && replay -> Status(Phase.ACTIVE, "재전사 중")
        resume -> Status(Phase.WAITING, "기록 재연결 대기")
        !running -> Status(Phase.OFF, "기록 꺼짐")
        pcm == "FAILED" -> Status(Phase.ERROR, "음성 수신 오류")
        pcm == "STALLED" -> Status(Phase.WAITING, "오디오 패킷 수신 · PCM 출력 지연")
        pcm != "RECEIVING" -> Status(Phase.WAITING, "음성 수신 대기")
        enrollment -> Status(Phase.ACTIVE, "목소리 등록 중")
        transcriptOnly -> Status(Phase.ACTIVE, "전사 기록 중")
        else -> Status(Phase.ACTIVE, "녹음 중")
    }
    /** Presentation of the two existing navigation paths. A native page
     * reservation is not GPS, a measured route, or a physical HUD receipt. */
    data class NavigationPresentation(val status: Status, val native: Boolean = false, val needsAction: Boolean = false)
    fun navigation(available: Boolean, nativeClosePending: Boolean, nativeOwned: Boolean,
                   nativeRoutePending: Boolean, nativeCheckPending: Boolean, feedSwitchPending: Boolean,
                   feedEnabled: Boolean, notificationAllowed: Boolean, listenerConnected: Boolean,
                   linked: Boolean, instructionPresent: Boolean, pageReady: Boolean,
                   writeMatched: Boolean): NavigationPresentation {
        if (!available) return NavigationPresentation(Status(Phase.UNKNOWN, "미확인"))
        // The same reducer flag covers missing native END and a confirmed
        // END with a competing voice page still open. Do not claim END is
        // missing; only the local display reservation is not fully released.
        if (nativeClosePending) return NavigationPresentation(Status(Phase.WAITING, "순정 내비 화면 반환 확인 필요"), native = true, needsAction = true)
        if (nativeOwned) return NavigationPresentation(Status(Phase.BUSY, "순정 내비 세션 사용 중"), native = true)
        if (nativeRoutePending) return NavigationPresentation(Status(Phase.BUSY, "순정 내비 요청 처리 중"), native = true)
        val permissionMissing = feedEnabled && (!notificationAllowed || !listenerConnected)
        if (feedSwitchPending) return NavigationPresentation(Status(Phase.BUSY, "기록 종료·전환 대기"), needsAction = permissionMissing)
        if (feedEnabled) return NavigationPresentation(when {
            permissionMissing || !linked -> Status(Phase.BLOCKED, "연결 대기")
            !instructionPresent -> Status(Phase.WAITING, "최신 안내 대기")
            pageReady && writeMatched -> Status(Phase.ACTIVE, "안내 전송 확인")
            pageReady -> Status(Phase.BUSY, "안내 내용 전송 대기")
            else -> Status(Phase.BUSY, "화면 준비")
        }, needsAction = permissionMissing)
        if (nativeCheckPending) return NavigationPresentation(Status(Phase.WAITING, "순정 내비 규격 확인 중"), native = true)
        return NavigationPresentation(Status(Phase.OFF, "꺼짐"))
    }

    fun receiver(enabled: Boolean, recent: Boolean): Status = when {
        !enabled -> Status(Phase.OFF, "꺼짐")
        recent -> Status(Phase.READY, "수신 확인")
        else -> Status(Phase.WAITING, "수신 대기")
    }
    /** Direct configuration is not evidence of a received AI response. */
    fun selectedAi(available: Boolean, legacy: Boolean, configured: Boolean, recent: Boolean,
                   recentAnswer: Boolean = false): Status = when {
        !available -> Status(Phase.UNKNOWN, "미확인")
        legacy -> receiver(configured, recent)
        !configured -> Status(Phase.BLOCKED, "설정 필요")
        recentAnswer -> Status(Phase.READY, "최근 AI 응답 수신")
        else -> Status(Phase.READY, "설정됨 · 응답 미확인")
    }
    /** Live request/receipt facts are independent of configuration and prior replies.
     * A voice capture or an arbitrary speech playback is not an AI response. */
    fun aiQuestion(available: Boolean, interactiveFromVoice: Boolean?,
                   phoneRunning: Boolean, voicePending: Boolean): Status {
        if (!available) return Status(Phase.UNKNOWN, "AI 요청 미확인")
        val phone = phoneRunning || interactiveFromVoice == false
        val voice = voicePending || interactiveFromVoice == true
        return when {
            phone && voice -> Status(Phase.BUSY, "휴대폰·안경 AI 처리 중")
            voice -> Status(Phase.BUSY, "안경 AI 응답 처리 중")
            phone -> Status(Phase.BUSY, "휴대폰 AI 요청 처리 중")
            else -> Status(Phase.OFF, "AI 요청 대기")
        }
    }

    /** Keep approval and actual live execution independently visible; the
     * attention count may contain approval rows, so do not add them together. */
    fun aiActivities(available: Boolean, question: Status, approvals: Int,
                     activeTools: Int, attention: Int, computerRunning: Boolean): List<Status> =
        if (!available) emptyList() else buildList {
            if (approvals > 0) add(Status(Phase.WAITING, "승인 대기 ${approvals}건"))
            if (activeTools > 0) add(Status(Phase.ACTIVE, "AI 도구 실행 ${activeTools}건"))
            if (question.phase == Phase.BUSY) add(question)
            if (computerRunning) add(Status(Phase.BUSY, "PC 작업 처리 중"))
            if (attention > 0 && approvals == 0) add(Status(Phase.WAITING, "AI 업무 대기·재확인 ${attention}건"))
        }

    /** Playback evidence is cumulative within the current capture, not a live VU
     * meter or evidence that ASR/HUD has produced output. Keep the session visible
     * in working filters even while it is silent. */
    enum class PlaybackObservation(val status: Status) {
        STARTING(Status(Phase.BUSY, "재생음 시작 중")),
        STOPPING(Status(Phase.BUSY, "재생음 종료 중")),
        WAITING(Status(Phase.BUSY, "재생음 수신 대기")),
        SILENT(Status(Phase.BUSY, "재생음 PCM 수신 · 무음")),
        DETECTED(Status(Phase.ACTIVE, "재생음 감지 이력 있음")),
    }
    fun playback(phase: String, samples: Long, heardNonzero: Boolean): PlaybackObservation = when {
        phase == "STOPPING" -> PlaybackObservation.STOPPING
        phase == "STARTING" -> PlaybackObservation.STARTING
        heardNonzero -> PlaybackObservation.DETECTED
        samples > 0 -> PlaybackObservation.SILENT
        else -> PlaybackObservation.WAITING
    }
    // Reuse the existing five seconds of 16 kHz PCM threshold. This is a
    // troubleshooting cue, not a timeout or proof that capture is broken.
    fun playbackNeedsCheck(observation: PlaybackObservation, samples: Long): Boolean =
        observation == PlaybackObservation.SILENT && samples >= 80_000

    /** A single next destination for the Home recording/hint entries. The
     * service still owns execution guards; this function only routes the user. */
    enum class HomeEntryKind { CONNECT, CONNECTION, WORKSPACE, SPEECH, AI, CONSENT }
    data class HomeEntry(val kind: HomeEntryKind, val route: String? = null)
    fun homeEntry(linked: Boolean, connecting: Boolean, conflict: String?,
                  speechReady: Boolean, hint: Boolean, aiReady: Boolean, aiRoute: String): HomeEntry = when {
        !linked -> HomeEntry(if (connecting) HomeEntryKind.CONNECTION else HomeEntryKind.CONNECT)
        conflict != null -> HomeEntry(HomeEntryKind.WORKSPACE, conflict)
        !speechReady -> HomeEntry(HomeEntryKind.SPEECH, "voice-asr")
        hint && !aiReady -> HomeEntry(HomeEntryKind.AI, aiRoute)
        else -> HomeEntry(HomeEntryKind.CONSENT)
    }

    /** A11: what the last open of the encrypted record archive had to set aside or retry. */
    fun archive(recovery: ConversationRecovery): Status = when {
        recovery.keyUnavailable -> Status(Phase.ERROR, "키 불일치 · 파일 보존")
        recovery.quarantined.isNotEmpty() -> Status(Phase.BLOCKED, "손상 " + recovery.quarantined.size + "개 격리")
        recovery.recovered.isNotEmpty() -> Status(Phase.WAITING, "이전 저장본 " + recovery.recovered.size + "개 복구")
        recovery.unreadable.isNotEmpty() -> Status(Phase.WAITING, "읽기 재시도 " + recovery.unreadable.size + "개")
        else -> Status(Phase.READY, "정상")
    }
    /** A11 for the Agent outbox: the same one damaged file, on the queue side. */
    fun outbox(recovery: RelayOutboxRecovery): Status = when {
        recovery.keyUnavailable -> Status(Phase.ERROR, "키 불일치 · 파일 보존")
        recovery.quarantined.isNotEmpty() -> Status(Phase.BLOCKED, "손상 " + recovery.quarantined.size + "개 격리")
        recovery.recovered -> Status(Phase.WAITING, "이전 저장본 복구")
        recovery.unreadable -> Status(Phase.WAITING, "읽기 재시도")
        recovery.skippedRows > 0 -> Status(Phase.WAITING, "읽지 못한 작업 " + recovery.skippedRows + "건 보관")
        else -> Status(Phase.READY, "정상")
    }
    fun activity(active: Boolean, allowed: Boolean = active): Status =
        if (active) Status(Phase.ACTIVE, "작동 중") else if (allowed) Status(Phase.READY, "켜짐") else Status(Phase.OFF, "꺼짐")
}
