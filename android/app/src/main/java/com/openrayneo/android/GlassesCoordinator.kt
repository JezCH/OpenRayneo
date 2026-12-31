// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Pure decision logic. The service commits the state before executing effects or accepting callbacks. */
internal object GlassesCoordinator {
    fun reduce(previous: GlassesState, event: GlassesEvent): GlassesTransition {
        // The service owns the stock 0x20 session until its bounded close.
        // Never create a competing legacy page while that reservation is held.
        if (previous.intent == DisplayIntent.NativeNavigation && event !is GlassesEvent.LinkChanged &&
            event !is GlassesEvent.NavigationChanged && event !is GlassesEvent.ExternalPage &&
            event != GlassesEvent.Disconnect && event != GlassesEvent.BeginConnection &&
            event != GlassesEvent.ReleaseNativeNavigation && event != GlassesEvent.NativeNavigationCloseUnconfirmed &&
            event != GlassesEvent.NativeNavigationCloseWaitingForVoice)
            return GlassesTransition(previous, emptyList())
        var state = previous
        val effects = mutableListOf<GlassesEffect>()
        var nativeSubtitle: NativeSubtitleStart? = null
        var nativeHint: NativeHintStart? = null
        fun cancelRestore() {
            if (state.restoreRevision != null) effects += GlassesEffect.CancelRestore
            state = state.copy(restoreRevision = null)
        }
        fun setIntent(intent: DisplayIntent) {
            cancelRestore()
            val failedClose = state.session?.failureCloseRequiresPeer == true
            state = state.copy(intent = intent, revision = state.revision + 1,
                ownership = DisplayOwnership.APP, nativeHintEnded = false, nativeNavigationClosePending = false,
                mediaSubtitleInterrupted = false, answerPermit = null,
                blockedRevision = if (failedClose) state.revision + 1 else null,
                error = if (failedClose) state.error else null,
                captionMode = intent == DisplayIntent.Translation && state.captionMode,
                mediaCaptionMode = intent == DisplayIntent.Translation && state.mediaCaptionMode,
                translation = if (intent == DisplayIntent.Translation) state.translation else TranslationView())
        }
        // A stop/cleanup is not a fresh selection. Retain all outstanding
        // peer ownership evidence rather than reconstructing just the owner.
        fun cleanupIntent(intent: DisplayIntent) {
            val before = state
            setIntent(intent)
            if (before.ownership == DisplayOwnership.YIELDED)
                state = state.copy(ownership = before.ownership, nativeHintEnded = before.nativeHintEnded,
                    mediaSubtitleInterrupted = before.mediaSubtitleInterrupted,
                    nativeNavigationClosePending = before.nativeNavigationClosePending,
                    error = before.error)
        }
        fun resetSession() {
            cancelRestore()
            effects += GlassesEffect.ResetPage
            effects += GlassesEffect.StopAudio
            effects += GlassesEffect.CancelCloseTimeout
            state = state.copy(session = null, audio = AudioState())
        }
        // Abandoning a navigation-dependent display must also retire its feed.
        // A normal answer overlay still restores navigation; abandonment
        // cancels it. An unrelated page does not stop the feed.
        fun stopAbandonedNavigation(page: PageSession?) {
            val answer = state.intent as? DisplayIntent.Answer
            if ((state.navigation.enabled || state.navigation.frame != null) &&
                (page?.mode == PageMode.NAVIGATION || state.intent == DisplayIntent.Navigation ||
                    answer?.returnTo == ReturnTarget.NAVIGATION)) {
                state = state.copy(navigation = state.navigation.copy(enabled = false, frame = null))
                effects += GlassesEffect.StopFollowing
            }
        }
        fun returnIntent(target: ReturnTarget): DisplayIntent = when (target) {
            ReturnTarget.NAVIGATION -> if (state.navigation.enabled) DisplayIntent.Navigation else DisplayIntent.Idle
            ReturnTarget.PROMPT_STANDBY -> DisplayIntent.PromptStandby
            ReturnTarget.IDLE -> DisplayIntent.Idle
        }
        fun showAnswer(content: AnswerContent) {
            val target = when (val intent = state.intent) {
                DisplayIntent.Navigation -> ReturnTarget.NAVIGATION
                DisplayIntent.PromptStandby, DisplayIntent.BlankPrompt -> ReturnTarget.PROMPT_STANDBY
                is DisplayIntent.Answer -> intent.returnTo
                DisplayIntent.Idle, DisplayIntent.Translation, DisplayIntent.NativeNavigation -> ReturnTarget.IDLE
            }
            setIntent(DisplayIntent.Answer(content.ref, target))
            state = state.copy(answer = content)
        }
        when (event) {
            GlassesEvent.BeginConnection -> {
                resetSession()
                setIntent(DisplayIntent.Idle)
                state = state.copy(navigation = state.navigation.copy(enabled = false, frame = null))
                effects += GlassesEffect.StopFollowing
                state = state.copy(link = LinkState(LinkPhase.CONNECTING, "안경에 연결 중"), disconnecting = false)
            }
            is GlassesEvent.LinkChanged -> {
                val lost = state.link.phase == LinkPhase.FULL && event.state.phase != LinkPhase.FULL
                if (lost) {
                    resetSession()
                    // Navigation is an explicitly selected ongoing feed. A stale answer,
                    // capture page or blank prompt must not reopen on automatic reconnect.
                    val resumeNavigation = state.navigation.enabled &&
                        (state.intent == DisplayIntent.Navigation ||
                            (state.intent as? DisplayIntent.Answer)?.returnTo == ReturnTarget.NAVIGATION)
                    // Ownership is local to the lost link just like its close tickets.
                    // APP is admission for a future fresh start, not evidence of HUD idle.
                    // Any new peer page activity will yield again before a start.
                    state = state.copy(intent = if (resumeNavigation) DisplayIntent.Navigation else DisplayIntent.Idle,
                        ownership = DisplayOwnership.APP,
                        captionMode = false, mediaCaptionMode = false, nativeHintEnded = false, nativeNavigationClosePending = false,
                        mediaSubtitleInterrupted = false, translation = TranslationView(), standby = TranslationView(),
                        revision = state.revision + 1, answerPermit = null, blockedRevision = null, error = null)
                }
                state = state.copy(link = event.state)
                if (state.disconnecting && event.state.phase == LinkPhase.DISCONNECTED) state = state.copy(disconnecting = false)
            }
            is GlassesEvent.NavigationChanged -> {
                state = state.copy(navigation = event.state)
            }
            is GlassesEvent.SelectNavigation -> {
                setIntent(DisplayIntent.Navigation)
                state = state.copy(navigation = event.state)
                effects += GlassesEffect.FollowNavigation(checkNotNull(event.state.key))
            }
            is GlassesEvent.ResumeNavigation -> {
                // A temporary native voice handoff may restore only its exact selected feed.
                if (state.link.phase == LinkPhase.FULL && !state.disconnecting &&
                    state.ownership == DisplayOwnership.APP && state.intent == DisplayIntent.Idle &&
                    state.session == null && state.error == null && state.navigation.enabled &&
                    state.navigation.key == event.key && state.navigation.frame != null)
                    setIntent(DisplayIntent.Navigation)
            }
            GlassesEvent.ReselectAfterNativeHint -> {
                if (state.link.phase == LinkPhase.FULL && !state.disconnecting && state.nativeHintEnded &&
                    state.ownership == DisplayOwnership.YIELDED && state.intent == DisplayIntent.Idle &&
                    state.session == null && !state.navigation.enabled)
                    setIntent(DisplayIntent.Idle)
            }
            GlassesEvent.ReselectAfterMediaSubtitle -> {
                if (state.canReselectMediaSubtitle) setIntent(DisplayIntent.Idle)
            }
            GlassesEvent.ReserveNativeNavigation -> {
                if (state.link.phase == LinkPhase.FULL && !state.disconnecting &&
                    state.intent == DisplayIntent.Idle && state.session == null && !state.navigation.enabled &&
                    state.ownership == DisplayOwnership.APP && state.error == null)
                    setIntent(DisplayIntent.NativeNavigation)
            }
            GlassesEvent.ReleaseNativeNavigation -> if (state.intent == DisplayIntent.NativeNavigation)
                setIntent(DisplayIntent.Idle)
            GlassesEvent.NativeNavigationCloseUnconfirmed -> if (state.intent == DisplayIntent.NativeNavigation) {
                resetSession()
                setIntent(DisplayIntent.Idle)
                state = state.copy(ownership = DisplayOwnership.YIELDED, nativeNavigationClosePending = true,
                    error = "순정 내비 종료 회신 미확인 · 새 길 안내 요청 시 이전 종료 상태 확인")
            }
            GlassesEvent.NativeNavigationCloseWaitingForVoice -> {
                if (state.intent == DisplayIntent.NativeNavigation) {
                    resetSession()
                    setIntent(DisplayIntent.Idle)
                    state = state.copy(ownership = DisplayOwnership.YIELDED, nativeNavigationClosePending = true,
                        error = "순정 내비 종료 확인 · 안경 AI 종료 회신 대기")
                } else if (state.nativeNavigationClosePending && state.ownership == DisplayOwnership.YIELDED &&
                    state.intent == DisplayIntent.Idle && state.session == null)
                    state = state.copy(error = "순정 내비 종료 확인 · 안경 AI 종료 회신 대기")
            }
            GlassesEvent.NativeNavigationPeerClosed, GlassesEvent.ReselectAfterNativeNavigation -> {
                // The service supplies either matching peer END evidence or a fresh explicit
                // request under the existing bounded retry policy. Neither starts a page.
                if (state.link.phase == LinkPhase.FULL && !state.disconnecting &&
                    state.nativeNavigationClosePending && state.ownership == DisplayOwnership.YIELDED &&
                    state.intent == DisplayIntent.Idle && state.session == null && !state.navigation.enabled)
                    setIntent(DisplayIntent.Idle)
            }
            GlassesEvent.StopNavigation -> {
                val current = state.intent
                val next = if (current is DisplayIntent.Answer && current.returnTo == ReturnTarget.NAVIGATION)
                    current.copy(returnTo = ReturnTarget.IDLE) else if (current == DisplayIntent.Navigation) DisplayIntent.Idle else current
                if (next != current) cleanupIntent(next)
                // Stop the navigation feed, not an unrelated caption/answer
                // or an unresolved native close reservation.
                state = state.copy(navigation = state.navigation.copy(enabled = false, frame = null))
                effects += GlassesEffect.StopFollowing
            }
            is GlassesEvent.ForgetAnswer -> {
                if (state.answer?.ref?.source == event.source) state = state.copy(answer = null)
                val intent = state.intent as? DisplayIntent.Answer
                if (intent?.ref?.source == event.source) setIntent(returnIntent(intent.returnTo))
            }
            GlassesEvent.PauseDisplay -> cleanupIntent(DisplayIntent.Idle)
            is GlassesEvent.ClosePromptForCaption -> {
                val page = state.session
                if (page != null && page.id == event.id &&
                    NavigationEntryPolicy.canReleasePassivePrompt(state, captureBusy = false)) {
                    cleanupIntent(DisplayIntent.Idle)
                    state = state.copy(session = page.copy(captionCloseRequiresPeer = true))
                }
            }
            GlassesEvent.PreparePrompter -> {
                // Explicit user choice, unlike PauseDisplay. Never discard
                // a pending stock navigation close to open a document.
                if (state.link.phase == LinkPhase.FULL && !state.disconnecting &&
                    !state.nativeNavigationClosePending) setIntent(DisplayIntent.Idle)
            }
            GlassesEvent.OpenStandby -> {
                setIntent(DisplayIntent.PromptStandby)
                state = state.copy(standby = TranslationView())
            }
            is GlassesEvent.StartNativeHint -> {
                if (state.link.phase != LinkPhase.FULL || state.disconnecting || state.session != null ||
                    state.intent != DisplayIntent.Idle || state.navigation.enabled) return GlassesTransition(state, emptyList())
                setIntent(DisplayIntent.PromptStandby)
                state = state.copy(standby = TranslationView())
                nativeHint = event.request
            }
            is GlassesEvent.StandbyText -> state = state.copy(standby = event.view)
            GlassesEvent.StartTranslation -> {
                setIntent(DisplayIntent.Translation)
                state = state.copy(captionMode = false, mediaCaptionMode = false, translation = TranslationView())
            }
            is GlassesEvent.StartNativeSubtitle -> {
                if (state.link.phase != LinkPhase.FULL || state.disconnecting || state.session != null ||
                    state.intent != DisplayIntent.Idle || state.navigation.enabled) return GlassesTransition(state, emptyList())
                setIntent(DisplayIntent.Translation)
                state = state.copy(captionMode = event.request.captions, mediaCaptionMode = event.media, translation = TranslationView())
                nativeSubtitle = event.request
            }
            GlassesEvent.StartCaption -> {
                setIntent(DisplayIntent.Translation)
                state = state.copy(captionMode = true, mediaCaptionMode = false, translation = TranslationView())
            }
            GlassesEvent.StartMediaCaption -> {
                setIntent(DisplayIntent.Translation)
                state = state.copy(captionMode = true, mediaCaptionMode = true, translation = TranslationView())
            }
            is GlassesEvent.TranslationText -> if (state.intent == DisplayIntent.Translation &&
                state.session?.let { it.nativePaused && it.nativeSubtitle != null && it.receivesGlassesAudio } != true)
                state = state.copy(translation = event.view)
            GlassesEvent.ClearDisplay -> if (state.session?.mode == PageMode.PROMPT && state.ownership == DisplayOwnership.APP) {
                setIntent(DisplayIntent.BlankPrompt)
            }
            GlassesEvent.RetryAudio -> state.session?.takeIf {
                state.link.phase == LinkPhase.FULL && state.ownership == DisplayOwnership.APP &&
                    !state.disconnecting && it.receivesGlassesAudio && !it.nativePaused && it.phase in setOf(PagePhase.LAYOUT, PagePhase.SETTLING, PagePhase.READY)
            }?.let {
                state = state.copy(audio = AudioState(AudioPhase.WAITING_PACKET, "디코더 재시작됨, 새 안경 오디오 패킷 대기"))
                effects += GlassesEffect.StopAudio
                effects += GlassesEffect.StartAudio(it.id, if (it.mode == PageMode.NAVIGATION) 1 else 2)
            }
            GlassesEvent.DismissAnswer -> (state.intent as? DisplayIntent.Answer)?.let { setIntent(returnIntent(it.returnTo)) }
            GlassesEvent.Disconnect -> {
                setIntent(DisplayIntent.Idle)
                state = state.copy(navigation = state.navigation.copy(enabled = false, frame = null))
                effects += GlassesEffect.StopFollowing
                state = state.copy(disconnecting = true)
            }
            is GlassesEvent.AnswerRequested -> state = state.copy(answerPermit = AnswerPermit(event.ref, state.revision))
            is GlassesEvent.CancelAnswer -> if (state.answerPermit?.ref?.source == event.source) state = state.copy(answerPermit = null)
            is GlassesEvent.AnswerCompleted -> {
                if (state.answerPermit == event.permit && event.permit.ref == event.content.ref &&
                    event.permit.revision == state.revision && state.link.phase == LinkPhase.FULL &&
                    state.ownership == DisplayOwnership.APP && !state.disconnecting) showAnswer(event.content)
            }
            is GlassesEvent.RevealAnswer -> if (!state.disconnecting) showAnswer(event.content)
            is GlassesEvent.SessionSignal -> {
                val session = state.session
                if (session?.id != event.id) return GlassesTransition(state, emptyList())
                when (val signal = event.signal) {
                    is PageSignal.Closed -> if (session.phase == PagePhase.CLOSING) {
                        effects += GlassesEffect.CancelCloseTimeout
                        val closeError = signal.error ?: if (session.requiresPeerClose && !signal.peerConfirmed)
                            "안경 화면 종료 회신 미확인 · 안경 화면을 종료한 뒤 연결을 다시 시작하세요" else null
                        state = state.copy(session = null)
                        if (closeError != null) {
                            // A thrown executor close can still own its local SID.
                            // Retire that executor as well; never transfer an unconfirmed lease.
                            stopAbandonedNavigation(session)
                            resetSession()
                            setIntent(DisplayIntent.Idle)
                            state = state.copy(error = closeError, blockedRevision = state.revision,
                                ownership = DisplayOwnership.YIELDED)
                        } else if (session.failureCloseRequiresPeer && signal.peerConfirmed) {
                            // Retire only the failed, correlated page. A later
                            // explicit request still passes its own start gates.
                            setIntent(DisplayIntent.Idle)
                        }
                    }
                    PageSignal.PeerSubtitleClosed -> {
                        // A matched terminal subtitle releases only this local page.
                        // No automatic new page, no inferred peer readiness. The next
                        // explicit feature still has its own wire start/accept gates.
                        if (session.nativeSubtitle == null) return GlassesTransition(state, emptyList())
                        resetSession()
                        setIntent(DisplayIntent.Idle)
                    }
                    is PageSignal.Ended -> {
                        // Matched terminal page control abandons its return target.
                        // Keeping the feed enabled would block a fresh feature.
                        val confirmedPhoneStandby = signal.phoneStandbyClosed &&
                            state.intent == DisplayIntent.PromptStandby && session.phase == PagePhase.READY &&
                            session.mode == PageMode.PROMPT && session.nativeHint == null &&
                            session.nativeSubtitle == null && session.writtenContent?.key == "standby" &&
                            session.content.key == "standby"
                        stopAbandonedNavigation(session)
                        resetSession()
                        setIntent(DisplayIntent.Idle)
                        state = state.copy(ownership = DisplayOwnership.YIELDED, error = signal.message,
                            nativeHintEnded = (signal.nativeHintClosed && session.nativeHint != null) || confirmedPhoneStandby,
                            mediaSubtitleInterrupted = signal.mediaPeerEndReason == 3 &&
                                signal.message == null && session.nativeSubtitle?.phoneOriginated == true &&
                                !session.receivesGlassesAudio)
                    }
                    else -> if (session.phase != PagePhase.CLOSING) when (signal) {
                        PageSignal.NativePaused -> if ((session.nativeSubtitle != null || session.nativeHint != null) && !session.nativePaused) {
                            cancelRestore()
                            state = state.copy(session = session.copy(nativePaused = true),
                                translation = if (session.nativeSubtitle != null && session.receivesGlassesAudio) TranslationView() else state.translation,
                                audio = AudioState(detail = "안경에서 일시정지 · 음성 수신 중지"))
                            effects += GlassesEffect.StopAudio
                        }
                        is PageSignal.NativeResumed -> if (session.nativePaused &&
                            (session.nativeSubtitle != null || session.nativeHint != null)) {
                            state = state.copy(session = session.copy(nativePaused = false,
                                phase = if (session.writtenContent == session.content) PagePhase.READY else PagePhase.SETTLING),
                                audio = if (session.receivesGlassesAudio) AudioState(AudioPhase.WAITING_PACKET, "안경에서 재개 · 실제 오디오 대기")
                                    else AudioState(detail = "휴대폰 내부 재생음만 사용"))
                            if (session.receivesGlassesAudio) effects += GlassesEffect.StartAudio(session.id, signal.channels)
                        }
                        is PageSignal.AudioAwaitingPeer -> if (session.receivesGlassesAudio) {
                            state = state.copy(audio = AudioState(AudioPhase.WAITING_PACKET, "안경 시작 응답 전송됨 · 실제 오디오 대기"))
                            effects += GlassesEffect.StartAudio(session.id, signal.channels)
                        }
                        is PageSignal.AudioAccepted -> {
                            if (session.receivesGlassesAudio) {
                                state = state.copy(audio = AudioState(AudioPhase.WAITING_PACKET, "오디오 세션 확인됨, 안경 오디오 대기"))
                                effects += GlassesEffect.StartAudio(session.id, signal.channels)
                            } else state = state.copy(audio = AudioState(detail = "휴대폰 내부 재생음만 사용"))
                        }
                        PageSignal.LayoutPending -> state = state.copy(session = session.copy(phase = PagePhase.LAYOUT))
                        PageSignal.Settling -> state = state.copy(session = session.copy(phase = PagePhase.SETTLING))
                        is PageSignal.Written -> {
                            val latest = signal.content == session.content
                            state = state.copy(session = session.copy(writtenContent = signal.content,
                                phase = if (latest) PagePhase.READY else session.phase))
                            val answer = state.intent as? DisplayIntent.Answer
                            if (latest && answer?.returnTo == ReturnTarget.NAVIGATION && state.navigation.enabled && state.restoreRevision != state.revision) {
                                cancelRestore()
                                state = state.copy(restoreRevision = state.revision)
                                effects += GlassesEffect.ScheduleRestore(session.id, state.revision, answer.ref)
                            }
                        }
                        is PageSignal.Failed -> {
                            // Cancel the failed intent rather than reopening it after close.
                            // Check its return target before setIntent discards it.
                            stopAbandonedNavigation(session)
                            setIntent(DisplayIntent.Idle)
                            state = state.copy(session = session.copy(failureCloseRequiresPeer = true),
                                error = signal.message, blockedRevision = state.revision, answerPermit = null)
                        }
                        else -> Unit
                    }
                }
            }
            is GlassesEvent.AudioChanged -> if (state.session?.id == event.id && state.session?.receivesGlassesAudio == true && state.session?.nativePaused == false && state.session?.phase != PagePhase.CLOSING) state = state.copy(audio = event.state)
            is GlassesEvent.RestoreAnswer -> {
                val answer = state.intent as? DisplayIntent.Answer
                val session = state.session
                if (session?.id == event.id && session.phase == PagePhase.READY &&
                    state.revision == event.revision && answer?.ref == event.ref &&
                    state.link.phase == LinkPhase.FULL && state.ownership == DisplayOwnership.APP &&
                    !state.disconnecting && !session.nativePaused && state.error == null &&
                    session.writtenContent == session.content) {
                    // Timed clearing preserves the live hint standby audio, but
                    // must return navigation or close a standalone answer.
                    setIntent(if (event.clearStandby && answer.returnTo == ReturnTarget.PROMPT_STANDBY)
                        DisplayIntent.BlankPrompt else returnIntent(answer.returnTo))
                }
            }
            is GlassesEvent.CloseTimedOut -> if (state.session?.id == event.id && state.session?.phase == PagePhase.CLOSING) {
                state.session?.let { stopAbandonedNavigation(it) }
                resetSession()
                setIntent(DisplayIntent.Idle)
                state = state.copy(error = "안경 화면 종료 미확인 · 안경 화면을 종료한 뒤 연결을 다시 시작하세요",
                    blockedRevision = state.revision, ownership = DisplayOwnership.YIELDED)
            }
            is GlassesEvent.ExternalPage -> {
                if (state.ownership == DisplayOwnership.YIELDED && state.session == null && state.intent == DisplayIntent.Idle)
                    return GlassesTransition(state.copy(nativeHintEnded = false, nativeNavigationClosePending = false,
                        mediaSubtitleInterrupted = false, error = event.description), emptyList())
                // The service cancels its voice handoff on external ownership.
                // Retire a navigation-dependent display before losing its intent.
                stopAbandonedNavigation(state.session)
                resetSession()
                setIntent(DisplayIntent.Idle)
                state = state.copy(ownership = DisplayOwnership.YIELDED, error = event.description)
            }
        }

        val target = target(state, nativeSubtitle ?: state.session?.nativeSubtitle, nativeHint ?: state.session?.nativeHint)
        val session = state.session
        if (state.link.phase == LinkPhase.FULL && session != null && session.phase != PagePhase.CLOSING &&
            (target == null || target.first != session.mode || session.receivesGlassesAudio == state.mediaCaptionMode || state.blockedRevision == state.revision ||
                (session.nativeSubtitle != null && state.intent != DisplayIntent.Translation) ||
                (session.nativeHint != null && state.intent == DisplayIntent.Translation))) {
            cancelRestore()
            state = state.copy(session = session.copy(phase = PagePhase.CLOSING), audio = AudioState())
            effects += GlassesEffect.StopAudio
            effects += GlassesEffect.ScheduleCloseTimeout(session.id)
            effects += GlassesEffect.ClosePage(session.id)
        } else if (state.link.phase == LinkPhase.FULL && target != null && state.blockedRevision != state.revision) {
            if (session == null) {
                val newSession = PageSession(state.nextSession, target.first, PagePhase.STARTING, target.second, receivesGlassesAudio = !state.mediaCaptionMode, nativeSubtitle = nativeSubtitle, nativeHint = nativeHint)
                state = state.copy(session = newSession, nextSession = state.nextSession + 1)
                effects += GlassesEffect.StartPage(newSession)
            } else if (session.phase != PagePhase.CLOSING && session.content != target.second) {
                state = state.copy(session = session.copy(content = target.second))
                effects += GlassesEffect.UpdatePage(session.id, target.second)
            }
        }
        if (state.disconnecting && state.session == null && state.link.phase != LinkPhase.CLOSING) {
            state = state.copy(link = LinkState(LinkPhase.CLOSING, "안경 연결 해제 중"))
            effects += GlassesEffect.DisconnectTransport
        }
        return GlassesTransition(state, effects)
    }

    private fun target(state: GlassesState, native: NativeSubtitleStart?, hint: NativeHintStart?): Pair<PageMode, PageContent>? {
        if (state.disconnecting || state.ownership != DisplayOwnership.APP) return null
        return when (val intent = state.intent) {
            DisplayIntent.Idle, DisplayIntent.NativeNavigation -> null
            DisplayIntent.BlankPrompt -> PageMode.PROMPT to PageContent("blank", "　", "　")
            DisplayIntent.PromptStandby -> if (hint != null) PageMode.PROMPT to PageContent("standby", state.standby.source, state.standby.target, final = state.standby.final)
                else PageMode.PROMPT to PageContent("standby", state.standby.source.ifBlank { "OpenRayneo" }, state.standby.target.ifBlank { "실시간 힌트 준비됨" })
            DisplayIntent.Translation -> if (native != null) {
                // Caption UI has a title in source and recognized text in target.
                // The stock subtitle page needs only actual transcript/translation.
                // Stock Type 12 has only the role label 0/1. Do not invent
                // person labels or retransmit finalized segments for phone metadata.
                val speaker = state.translation.speakerLabel.takeUnless { native.segmentedPresentation }
                if (native.captions) PageMode.PROMPT to PageContent("caption", state.translation.target,
                    final = state.translation.final, captionSegment = state.translation.captionSegment, speakerLabel = speaker)
                else PageMode.PROMPT to PageContent("translation", state.translation.source,
                    state.translation.target.takeUnless { it == "…" }, state.translation.final, state.translation.captionSegment, speaker)
            } else if (state.mediaCaptionMode)
                PageMode.PROMPT to PageContent("media-caption", state.translation.source.ifBlank { "미디어 원문 자막" },
                    state.translation.target.ifBlank { "휴대폰 재생음을 기다립니다" })
            else if (state.captionMode)
                PageMode.PROMPT to PageContent("caption", state.translation.source.ifBlank { "실시간 자막" },
                    state.translation.target.ifBlank { "말하면 자막이 표시됩니다" })
            else PageMode.PROMPT to PageContent("translation",
                state.translation.source.ifBlank { "실시간 번역 · 한국어 ↔ 영어" }, state.translation.target.ifBlank { "말하면 번역됩니다" })
            DisplayIntent.Navigation -> state.navigation.frame?.takeIf { state.navigation.enabled }?.let {
                PageMode.NAVIGATION to PageContent("navigation", it)
            }
            is DisplayIntent.Answer -> state.answer?.takeIf { it.ref == intent.ref }?.let {
                PageMode.PROMPT to PageContent("${it.ref.source}:${it.ref.taskId}", it.question.ifBlank { "Agent" }, it.text)
            }
        }
    }
}
