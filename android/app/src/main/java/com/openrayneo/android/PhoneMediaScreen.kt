// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import android.media.session.PlaybackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun PhoneMediaScreen(model: AppModel, actions: UiActions) {
    val context = LocalContext.current.applicationContext
    var snapshot by remember { mutableStateOf(PhoneMediaSession.snapshot(context)) }
    var mediaNotice by remember { mutableStateOf("") }
    var songQuery by remember { mutableStateOf("") }
    var rejectedSearch by remember { mutableStateOf(false) }
    var queue by remember { mutableStateOf<PhoneMediaSession.ReviewedQueue?>(null) }
    var queueNotice by remember { mutableStateOf("") }
    var lyricsNotice by remember { mutableStateOf("") }
    var lrc by remember { mutableStateOf("") }
    var lyricMode by remember { mutableStateOf(TimedLyrics.Mode.ORIGINAL) }
    var singingMode by remember { mutableStateOf(false) }
    val lyricsScope = rememberCoroutineScope()
    var lookupTitle by remember { mutableStateOf("") }
    var lookupArtist by remember { mutableStateOf("") }
    var lookupTrack by remember { mutableStateOf<PhoneMediaSession.Track?>(null) }
    var lookupBusy by remember { mutableStateOf(false) }
    var lookupNotice by remember { mutableStateOf("") }
    var lookupCandidates by remember { mutableStateOf<List<LyricsLookup.Candidate>>(emptyList()) }
    var lookupChoice by remember { mutableStateOf<LyricsLookup.Candidate?>(null) }
    var importedTrack by remember { mutableStateOf<PhoneMediaSession.Track?>(null) }
    var importedCandidate by remember { mutableStateOf<LyricsLookup.Candidate?>(null) }
    var confirmedTrack by remember { mutableStateOf<PhoneMediaSession.Track?>(null) }
    fun sameTrack(a: PhoneMediaSession.Track?, b: PhoneMediaSession.Track?): Boolean =
        a != null && b != null && a.token == b.token && a.mediaId == b.mediaId &&
            a.title == b.title && a.artist == b.artist && a.duration == b.duration
    fun clearLookup() { lookupCandidates = emptyList(); lookupChoice = null; lookupNotice = "" }
    var translatedLrc by remember { mutableStateOf("") }
    var pronunciationLrc by remember { mutableStateOf("") }
    var rejectedTranslation by remember { mutableStateOf(false) }
    var rejectedPronunciation by remember { mutableStateOf(false) }
    val bundleResult = remember(lrc, lyricMode, translatedLrc, pronunciationLrc) {
        if (lrc.isBlank()) null else runCatching { TimedLyrics.bundle(lrc, lyricMode, translatedLrc, pronunciationLrc) }
    }
    val lyricsBundle = bundleResult?.getOrNull()
    val singingCues = remember(lyricsBundle) { lyricsBundle?.timeline?.singingCues.orEmpty() }
    var singingStart by remember(lyricsBundle) { mutableIntStateOf(0) }
    // Do not silently truncate a pasted lyric: retain the previous draft and
    // require an edit or explicit acknowledgement before submitting it.
    var rejectedPaste by remember { mutableStateOf(false) }
    val formatError = bundleResult?.exceptionOrNull()?.message
    val lyricsError = if (rejectedPaste)
        "LRC는 UTF-8 64KB까지 지원합니다. 이전 입력을 유지했습니다. 원고를 줄여 다시 붙여넣으세요."
    else if ((lyricMode.translation && rejectedTranslation) || (lyricMode.pronunciation && rejectedPronunciation))
        "추가 LRC가 64KB를 초과합니다. 이전 입력을 유지했습니다. 다시 입력하세요."
    else formatError
    val prompter = model.state.teleprompter
    val lyricsField = remember { BringIntoViewRequester() }
    var lyricsFocused by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val compact = LocalConfiguration.current.screenWidthDp <= OpticalMetrics.compactScreenWidthDp ||
        density.fontScale > OpticalMetrics.expandedFontScale
    val imeBottom = WindowInsets.ime.getBottom(density)
    // Keep the actual editor visible after the keyboard changes the viewport.
    LaunchedEffect(lyricsFocused, imeBottom, prompter.timedLyrics) {
        if (lyricsFocused && imeBottom > 0 && !prompter.timedLyrics) {
            withFrameNanos {}
            lyricsField.bringIntoView()
        }
    }
    var refreshAfterWrite by remember { mutableIntStateOf(0) }
    var pendingReadback by remember { mutableStateOf<PhoneMediaSession.Readback?>(null) }
    fun refresh() {
        val previous = snapshot.selected
        snapshot = PhoneMediaSession.snapshot(context)
        if (previous != snapshot.selected) { queue = null; queueNotice = ""; pendingReadback = null }
        else if (snapshot.current?.actions?.and(PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM) != PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM)
            queue = null
    }
    LaunchedEffect(model.notificationAllowed, model.state.notificationConnected) { refresh() }
    LaunchedEffect(prompter.timedLyrics) {
        refresh()
        while (prompter.timedLyrics) {
            kotlinx.coroutines.delay(1_000)
            refresh()
        }
    }
    // One readback after a direct action, no polling or background control.
    val refreshGeneration = refreshAfterWrite
    LaunchedEffect(refreshGeneration) {
        if (refreshGeneration != 0) {
            kotlinx.coroutines.delay(PhoneMediaSession.READBACK_DELAY_MS)
            // A newer command may arrive before Compose cancels this effect.
            if (refreshGeneration != refreshAfterWrite) return@LaunchedEffect
            refresh()
            pendingReadback?.let { receipt ->
                PhoneMediaSession.observeReadback(receipt, snapshot)?.let { mediaNotice = it }
            }
            pendingReadback = null
        }
    }
    val item = snapshot.current
    fun send(action: LocalMediaPolicy.Action, searchTarget: String? = null) {
        val token = item?.token ?: return
        pendingReadback = null
        model.attempt {
            val result = PhoneMediaSession.execute(context, action, expected = token, searchTarget = searchTarget)
            mediaNotice = result.message
            pendingReadback = result.readback
            if (result.dispatched) { queue = null; queueNotice = "" }
            refresh()
            if (result.dispatched) refreshAfterWrite++
        }
    }
    Column(modifier = Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OpticalHeroPanel {
                SectionLabel("현재 재생")
                OpticalStateLine(snapshot.status, if (item != null) OpticalStatusTone.READY else OpticalStatusTone.ACTION)
                if (item != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(item.app, style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(item.title.ifBlank { "제목 미확인" }, style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.semantics { heading() })
                    if (item.artist.isNotBlank()) Text(item.artist, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val playbackTone = when (item.playback) {
                        PlaybackState.STATE_PLAYING -> OpticalStatusTone.ACTIVE
                        PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> OpticalStatusTone.WAITING
                        else -> OpticalStatusTone.NEUTRAL
                    }
                    OpticalStateLine("${item.status} · 조회 시점", playbackTone)
                    if (item.position >= 0L && item.duration > 0L) {
                        LinearProgressIndicator(progress = { (item.position.toDouble() / item.duration).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(4.dp))
                        Text("${mediaClock(item.position)} / ${mediaClock(item.duration)} · 조회 시점",
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    OpticalQuickPair(first = { control ->
                        ToolButton(onClick = { send(LocalMediaPolicy.Action.PLAY) }, enabled = item.supports(LocalMediaPolicy.Action.PLAY) && item.playback != PlaybackState.STATE_PLAYING, modifier = control) { Text("재생") }
                    }, second = { control ->
                        ToolOutlinedButton(onClick = { send(LocalMediaPolicy.Action.PAUSE) }, enabled = item.supports(LocalMediaPolicy.Action.PAUSE) && item.playback != PlaybackState.STATE_PAUSED, modifier = control) { Text("일시 정지") }
                    })
                    OpticalQuickPair(first = { control ->
                        ToolOutlinedButton(onClick = { send(LocalMediaPolicy.Action.PREVIOUS) }, enabled = item.supports(LocalMediaPolicy.Action.PREVIOUS), modifier = control) { Text("이전 곡") }
                    }, second = { control ->
                        ToolOutlinedButton(onClick = { send(LocalMediaPolicy.Action.NEXT) }, enabled = item.supports(LocalMediaPolicy.Action.NEXT), modifier = control) { Text("다음 곡") }
                    })
                    if (item.supports(LocalMediaPolicy.Action.SEARCH)) {
                        OpticalOutlinedField(value = songQuery, onValueChange = {
                            if (it.length > 100) rejectedSearch = true
                            else { songQuery = it; rejectedSearch = false }
                        }, label = "곡 또는 가수", modifier = Modifier.fillMaxWidth(), singleLine = true,
                            errorText = when {
                                rejectedSearch -> "검색어는 100자 이하로 입력하세요. 이전 입력 유지."
                                songQuery.isNotBlank() && LocalMediaPolicy.validSearchTarget(songQuery) == null -> "검색어 형식을 확인하세요."
                                else -> null
                            })
                        Note("선택한 앱에 검색어를 전달합니다. 예: 가수: 아이유 / 곡: 밤편지. 앱의 스트리밍·계정 정책이 적용됩니다.")
                        ToolOutlinedButton(onClick = { send(LocalMediaPolicy.Action.SEARCH, songQuery) },
                            enabled = !rejectedSearch && LocalMediaPolicy.validSearchTarget(songQuery) != null,
                            modifier = Modifier.fillMaxWidth()) { Text("검색 재생") }
                    }
                    if (item.actions and PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM != 0L) {
                        ToolOutlinedButton(onClick = {
                            queue = null
                            queueNotice = ""
                            model.attempt {
                                queue = PhoneMediaSession.readQueue(context, item.token)
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text("재생 목록 읽기") }
                        queue?.takeIf { it.token == item.token }?.let { reviewed ->
                            SectionLabel("재생 앱의 공개 목록 · ${reviewed.total}곡")
                            if (reviewed.total > reviewed.entries.size) Note("앞 ${reviewed.entries.size}곡만 표시")
                            reviewed.entries.forEach { entry ->
                                if (entry.title.isNotBlank()) {
                                    ToolOutlinedButton(onClick = {
                                        queue = null
                                        pendingReadback = null
                                        model.attempt {
                                            val result = PhoneMediaSession.selectQueueItem(context, reviewed, entry)
                                            queueNotice = result.message
                                            refresh()
                                            if (result.dispatched) refreshAfterWrite++
                                        }
                                    }, enabled = entry.id != reviewed.activeId, modifier = Modifier.fillMaxWidth()) {
                                        Column {
                                            Text(entry.title)
                                            if (entry.subtitle.isNotBlank()) Note(entry.subtitle)
                                            if (entry.id == reviewed.activeId) Note("목록에서 선택됨")
                                        }
                                    }
                                }
                            }
                            TextButton(onClick = { queue = null }, modifier = Modifier.fillMaxWidth()) { Text("재생 목록 닫기") }
                        }
                    }
                    if (queueNotice.isNotBlank()) Note(queueNotice)
                }
                // Dispatch receipts stay separate from lyrics results and remain visible even if the session ends.
                if (mediaNotice.isNotBlank()) Note(mediaNotice)
                if (!snapshot.authorized) ToolButton(onClick = actions.notificationAccess, modifier = Modifier.fillMaxWidth()) { Text("알림 접근 허용") }
                ToolOutlinedButton(onClick = { model.attempt { refresh() } }, modifier = Modifier.fillMaxWidth()) { Text("재생 정보 새로고침") }
            }
            SectionLabel("제어할 재생 세션")
            OpticalPanel {
                if (snapshot.tracks.isEmpty()) Note("음악·영상 앱에서 재생을 시작한 후 새로고침하세요.")
                snapshot.tracks.forEach { row ->
                    val chosen = row.token == snapshot.selected
                    OpticalCheckRow(checked = chosen, onCheckedChange = {
                        model.attempt {
                            pendingReadback = null
                            if (chosen) PhoneMediaSession.clear() else PhoneMediaSession.select(context, row.token)
                            mediaNotice = ""; refresh()
                        }
                    }) {
                        Column {
                            Text(row.app, style = MaterialTheme.typography.titleSmall)
                            Note(row.label() + " · " + row.status)
                        }
                    }
                }
                if (snapshot.selected != null) ToolOutlinedButton(onClick = { pendingReadback = null; PhoneMediaSession.clear(); mediaNotice = ""; refresh() },
                    modifier = Modifier.fillMaxWidth()) { Text("음성 및 휴대폰 제어 연결 해제") }
            }
            OpticalPanel {
                SectionLabel("가사 HUD")
                if (prompter.timedLyrics || prompter.singingLyrics) {
                    Note(if (prompter.singingLyrics) "음성 따라 가사 · 로컬 ASR" else "재생 시간 동기화")
                    OpticalStateLine(prompter.followStatus.ifBlank { prompter.notice }, OpticalStatusTone.WAITING)
                    if (prompter.singingLyrics) {
                        Note("자동 추적이 멈추면 현재 원고를 유지한 채 앞뒤 줄로 보정할 수 있습니다.")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { model.attempt { model.service().stepSingingLyrics(-1) } },
                                enabled = model.state.available && !prompter.busy && !prompter.paused && prompter.active != null) { Text("이전 가사") }
                            TextButton(onClick = { model.attempt { model.service().stepSingingLyrics(1) } },
                                enabled = model.state.available && !prompter.busy && !prompter.paused && prompter.active != null) { Text("다음 가사") }
                        }
                    }
                    ToolOutlinedButton(onClick = {
                        model.attempt {
                            val done: (Result<org.json.JSONObject>) -> Unit = { result ->
                                result.onFailure { lyricsNotice = it.message ?: "가사 종료 미확인" }
                            }
                            if (prompter.singingLyrics) model.service().stopSingingLyrics(done)
                            else model.service().stopTimedLyrics(done)
                        }
                    }, enabled = model.state.available && !prompter.busy && prompter.active != null,
                        modifier = Modifier.fillMaxWidth()) { Text("가사 표시 중지") }
                } else {
                    OpticalCheckRow(checked = singingMode, onCheckedChange = { singingMode = it; lyricsNotice = "" }) {
                        Text("음성 따라 가사 · 기기 내장 ASR")
                    }
                    val blocker = when {
                        !singingMode && item == null -> "재생 세션 선택 필요"
                        !model.state.available -> "서비스 연결 필요"
                        model.state.glasses.link.phase != LinkPhase.FULL || model.state.glasses.disconnecting -> "안경 연결 필요"
                        prompter.active != null || prompter.busy -> "현재 프롬프터 작업 종료 필요"
                        !singingMode && item != null && (item.title.isBlank() || (item.mediaId.isBlank() && item.artist.isBlank())) -> "곡 식별 정보 부족 · 재생 정보 확인 필요"
                        !singingMode && item != null && (item.playback !in setOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING) ||
                            item.position < 0L || (item.duration >= 0L && item.position >= item.duration)) -> "재생 시간 확인 필요"
                        !singingMode && importedTrack != null && !sameTrack(importedTrack, item) -> "검색 원고의 재생곡 변경 · 새 곡 검색 또는 원고 직접 확인 필요"
                        !singingMode && importedCandidate != null && !sameTrack(confirmedTrack, item) -> "검색 가사와 현재 재생곡 확인 필요"
                        lyricsError != null -> "가사 원고 수정 필요"
                        lrc.isBlank() -> "가사 원고 입력 필요"
                        lyricsBundle == null -> "가사 시간표 확인 필요"
                        singingMode && singingCues.isEmpty() -> "시작할 가사 줄 없음"
                        singingMode && (SpeechRounds.model(model.config) == null || !model.speechConfigured) -> "기기 내장 ASR 설치 및 선택 필요"
                        else -> null
                    }
                    val canStart = blocker == null
                    OpticalStateLine(blocker ?: "조회 조건 충족 · 실행 전 재확인",
                        when {
                            canStart -> OpticalStatusTone.READY
                            lyricsError != null && blocker == "가사 원고 수정 필요" -> OpticalStatusTone.ERROR
                            else -> OpticalStatusTone.ACTION
                        })
                    if (item != null) Text(item.label(), style = MaterialTheme.typography.titleMedium)
                    Text("사용 권한이 있는 가사를 현재 곡과 확인하세요. 원고는 휴대폰·안경 프롬프터에 저장됩니다.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SectionLabel("온라인 가사 찾기")
                    Note("LRCLIB에 아래 곡명·가수만 전달합니다. 음성·기록·재생 앱 식별자는 보내지 않습니다. 검색 후 사용 권한과 실제 버전을 확인해 원고에 적용하세요.")
                    ToolOutlinedButton(onClick = {
                        val fresh = PhoneMediaSession.snapshot(context)
                        val live = fresh.current
                        snapshot = fresh
                        if (live != null) {
                            lookupTitle = live.title; lookupArtist = live.artist; lookupTrack = live; clearLookup()
                        } else lookupNotice = "제어할 재생 세션을 먼저 선택하세요."
                    }, enabled = !lookupBusy, modifier = Modifier.fillMaxWidth()) { Text("현재 곡 정보 가져오기") }
                    OpticalOutlinedField(value = lookupTitle, onValueChange = {
                        if (!lookupBusy && it.length <= 180) { lookupTitle = it; lookupTrack = null; clearLookup() }
                    }, label = "곡명", modifier = Modifier.fillMaxWidth(), singleLine = true)
                    OpticalOutlinedField(value = lookupArtist, onValueChange = {
                        if (!lookupBusy && it.length <= 180) { lookupArtist = it; lookupTrack = null; clearLookup() }
                    }, label = "가수", modifier = Modifier.fillMaxWidth(), singleLine = true)
                    ToolOutlinedButton(onClick = {
                        if (!lookupBusy) model.attempt {
                            val requestedTrack = lookupTrack
                            if (requestedTrack != null) check(sameTrack(requestedTrack, PhoneMediaSession.snapshot(context).current)) {
                                "재생곡이 변경되었습니다. 현재 곡 정보를 다시 가져오세요."
                            }
                            val q = LyricsLookup.query(lookupTitle, lookupArtist, requestedTrack?.duration)
                            clearLookup(); lookupBusy = true
                            lyricsScope.launch {
                                try {
                                    val found = withContext(Dispatchers.IO) { LyricsLookup.search(q) }
                                    if (requestedTrack != null && !sameTrack(requestedTrack, PhoneMediaSession.snapshot(context).current)) {
                                        lookupNotice = "검색 중 곡이 변경되었습니다. 다시 검색하세요."
                                    } else {
                                        lookupCandidates = found
                                        lookupNotice = if (found.isEmpty()) "사용 가능한 시간표 가사 없음 · 직접 입력하세요."
                                            else "후보 ${found.size}개 · 버전과 재생 길이를 확인하세요."
                                    }
                                } catch (cancel: CancellationException) { throw cancel }
                                catch (error: Exception) { lookupNotice = error.message?.take(140) ?: "가사 검색 실패" }
                                finally { lookupBusy = false }
                            }
                        }
                    }, enabled = !lookupBusy && lookupTitle.isNotBlank() && lookupArtist.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()) { Text(if (lookupBusy) "가사 검색 중…" else "LRCLIB 가사 검색") }
                    if (lookupNotice.isNotBlank()) Note(lookupNotice)
                    lookupCandidates.forEach { candidate ->
                        OpticalCheckRow(checked = lookupChoice?.id == candidate.id, onCheckedChange = {
                            lookupChoice = if (lookupChoice?.id == candidate.id) null else candidate
                        }) {
                            Column {
                                Text(candidate.title + " · " + candidate.artist)
                                Note(listOfNotNull(candidate.album.takeIf { it.isNotBlank() },
                                    candidate.durationMs?.let(::mediaClock),
                                    LyricsLookup.durationDifference(candidate, lookupTrack?.duration)?.let { "재생 길이 차이 ${it / 1000.0}초" },
                                    if (candidate.exactMetadata) "제목·가수 일치" else "제목·가수 다름 · 버전 확인").joinToString(" · "))
                            }
                        }
                    }
                    lookupChoice?.let { candidate ->
                        Note("선택 후보의 시간표 원문을 적용하면 기존 원문·번역·발음 초안을 교체합니다. 적용만으로 저장하거나 안경 표시를 시작하지 않습니다.")
                        ToolOutlinedButton(onClick = {
                            model.attempt {
                                val live = PhoneMediaSession.snapshot(context).current
                                val bound = lookupTrack
                                if (bound != null) check(sameTrack(bound, live)) { "재생곡 변경 · 다시 검색하세요." }
                                check(lookupCandidates.any { it === candidate } && lookupChoice === candidate)
                                lrc = candidate.lrc; rejectedPaste = false
                                translatedLrc = ""; pronunciationLrc = ""; lyricMode = TimedLyrics.Mode.ORIGINAL
                                rejectedTranslation = false; rejectedPronunciation = false
                                importedTrack = bound
                                importedCandidate = candidate
                                confirmedTrack = null
                                clearLookup()
                                lyricsNotice = "LRCLIB 원문 적용 · 저장 및 표시 전 확인"
                            }
                        }, enabled = !lookupBusy, modifier = Modifier.fillMaxWidth()) { Text("선택 가사로 원고 교체") }
                    }
                    importedCandidate?.let { candidate ->
                        Note("검색 원고 출처 · LRCLIB #${candidate.id} · ${candidate.title} · ${candidate.artist}" +
                            (candidate.durationMs?.let { " · ${mediaClock(it)}" } ?: ""))
                        if (!singingMode && !sameTrack(confirmedTrack, item)) {
                            Note("검색 후보가 실제 재생 버전과 같은지 확인하세요. 제목·가수·길이가 같아도 시간표가 일치한다는 보장은 없습니다.")
                            ToolOutlinedButton(onClick = {
                                model.attempt {
                                    val fresh = PhoneMediaSession.snapshot(context)
                                    snapshot = fresh
                                    val live = checkNotNull(fresh.current) { "재생 세션을 먼저 선택하세요." }
                                    check(importedCandidate === candidate) { "가사 원고가 변경되었습니다." }
                                    importedTrack = live
                                    confirmedTrack = live
                                    lyricsNotice = "현재 곡과 원고를 직접 확인함 · 실제 시간표 일치 미검증"
                                }
                            }, enabled = item != null, modifier = Modifier.fillMaxWidth()) { Text("이 가사를 현재 곡에 사용 확인") }
                        }
                    }
                    if (importedCandidate != null) {
                        ToolOutlinedButton(onClick = {
                            // Explicitly discard the imported content rather than retaining
                            // a prior song under a new track identity.
                            lrc = ""; translatedLrc = ""; pronunciationLrc = ""
                            lyricMode = TimedLyrics.Mode.ORIGINAL
                            rejectedPaste = false; rejectedTranslation = false; rejectedPronunciation = false
                            importedTrack = null; importedCandidate = null; confirmedTrack = null
                            lyricsNotice = "검색 원고 해제 · 새 가사를 입력하세요."
                        }, modifier = Modifier.fillMaxWidth()) { Text("검색 원고 해제·새 원고 입력") }
                    }
                    OpticalOutlinedField(
                        value = lrc,
                        onValueChange = {
                            if (it.length > 65_536 || it.toByteArray(Charsets.UTF_8).size > 65_536) rejectedPaste = true
                            else { lrc = it; rejectedPaste = false; confirmedTrack = null }
                            lyricsNotice = ""
                        },
                        label = "LRC 가사 원고",
                        placeholder = "[00:01.50] 첫 줄\n[00:05.20] 다음 줄",
                        minLines = if (compact) 1 else 3,
                        maxLines = if (compact) 3 else 6,
                        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(lyricsField)
                            .onFocusChanged { lyricsFocused = it.isFocused },
                        errorText = lyricsError,
                        helperText = "줄마다 시간표 입력 · UTF-8 64KB 이하",
                    )
                    Text("표시 방식")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TimedLyrics.Mode.entries.forEach { mode ->
                            FilterChip(selected = lyricMode == mode, onClick = { lyricMode = mode; lyricsNotice = "" },
                                label = { Text(mode.label) }, shape = OpticalControlShape, modifier = Modifier.heightIn(min = 48.dp))
                        }
                    }
                    if (lyricMode.pronunciation) OpticalOutlinedField(
                        value = pronunciationLrc, onValueChange = {
                            rejectedPronunciation = it.length > 65_536 || it.toByteArray(Charsets.UTF_8).size > 65_536
                            if (!rejectedPronunciation) pronunciationLrc = it
                            lyricsNotice = ""
                        }, label = "발음 LRC", modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 4,
                        errorText = if (rejectedPronunciation) "64KB 초과 · 이전 입력 유지" else null,
                        helperText = "직접 제공한 발음 원고 · 자동 음역 아님")
                    if (lyricMode.translation) OpticalOutlinedField(
                        value = translatedLrc, onValueChange = {
                            rejectedTranslation = it.length > 65_536 || it.toByteArray(Charsets.UTF_8).size > 65_536
                            if (!rejectedTranslation) translatedLrc = it
                            lyricsNotice = ""
                        }, label = "번역 LRC", modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 4,
                        errorText = if (rejectedTranslation) "64KB 초과 · 이전 입력 유지" else null,
                        helperText = "직접 제공한 번역 원고 · 자동 번역 아님")
                    lyricsBundle?.let { bundle ->
                        bundle.pronunciation?.let { Note("발음 일치 ${it.matched}/${it.original} · 미연결 발음 ${it.unmatched}줄") }
                        bundle.translation?.let { Note("번역 일치 ${it.matched}/${it.original} · 미연결 번역 ${it.unmatched}줄") }
                        if (lyricMode != TimedLyrics.Mode.ORIGINAL) {
                            Note("시간표가 맞지 않거나 모호한 추가 가사는 표시하지 않습니다. 원문은 유지합니다.")
                            bundle.timeline.cues.firstOrNull { it.text.contains('\n') }?.let { cue ->
                                Text(cue.text, style = opticalReadingStyle())
                            }
                        }
                    }
                    if (rejectedPaste && lrc.isNotBlank()) {
                        ToolOutlinedButton(onClick = { rejectedPaste = false },
                            modifier = Modifier.fillMaxWidth()) { Text("이전 입력 사용") }
                    }
                    if (singingMode && singingCues.isNotEmpty()) {
                        val cue = singingCues[singingStart]
                        SectionLabel("시작할 가사 줄")
                        Note("${singingStart + 1}/${singingCues.size} · ${mediaClock(cue.millis)}")
                        Text(cue.text, style = opticalReadingStyle())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { singingStart-- }, enabled = singingStart > 0) { Text("이전 줄") }
                            TextButton(onClick = { singingStart++ }, enabled = singingStart < singingCues.lastIndex) { Text("다음 줄") }
                        }
                        Note("안경 음성을 기기 내장 ASR로만 처리합니다. 확정 전사가 현재 또는 바로 다음 가사와 충분히 일치하거나 연속 두 줄과 정확히 일치할 때 다음 줄을 표시합니다. 짧은 가사·반복·인식 실패는 진행하지 않을 수 있습니다. 가창 음성으로 실제 가창자 판정이나 자동 온라인 검색은 하지 않습니다.")
                    }
                    ToolButton(onClick = {
                        model.attempt {
                            val timeline = checkNotNull(lyricsBundle).timeline
                            val done: (Result<org.json.JSONObject>) -> Unit = { result ->
                                lyricsNotice = result.fold({ "가사 원고 시작 응답 · 실제 렌즈 미확인" }, { it.message ?: "가사 시작 실패" })
                            }
                            if (singingMode) model.service().startSingingLyrics(timeline, singingCues[singingStart].byteOffset, done)
                            else {
                                val live = PhoneMediaSession.snapshot(context).current
                                check(sameTrack(item, live)) { "재생곡이 변경되었습니다. 새로고침 후 다시 확인하세요." }
                                if (importedTrack != null) check(sameTrack(importedTrack, live)) { "가사 검색 대상 곡이 변경되었습니다." }
                                if (importedCandidate != null) check(sameTrack(confirmedTrack, live)) { "현재 재생곡과 가사 원고를 직접 확인하세요." }
                                model.service().startTimedLyrics(checkNotNull(live), timeline, done)
                            }
                        }
                    }, enabled = canStart,
                        modifier = Modifier.fillMaxWidth()) { Text(if (singingMode) "저장·음성 따라 가사 시작" else "저장·안경 동기화") }
                }
                if (lyricsNotice.isNotBlank()) Note(lyricsNotice)
                UiDetails("동기화 범위", "사용 권한이 있는 LRC를 붙여넣고 현재 곡과 맞는지 확인하세요. 원고는 기존 휴대폰·안경 프롬프터 자료에 저장됩니다. 재생 시간 모드는 선택 세션의 동일 곡에만 연결합니다. 음성 따라 가사 모드는 사용자가 지정한 원고와 시작 줄을 기준으로 기기 내장 ASR를 사용하며 미디어 세션이 필요 없습니다. 연결 종료·전송 실패 시 자동 재시작하지 않습니다. 원문·번역·발음 LRC를 직접 제공하면 같은 시간표(최대 450ms의 서로 유일한 최근접 포함)에 맞춰 표시합니다. 온라인 가사는 명시 요청으로 LRCLIB에서 검색하고 직접 선택해 적용합니다. 자동 번역·자동 음역은 제공하지 않습니다. 실제 렌즈 표시는 별도 확인해야 합니다.")
            }
            UiDetails("음성 제어 및 개인정보", "선택한 현재 세션만 휴대폰·안경의 명시 요청으로 제어합니다. 앱이나 세션이 종료되면 다시 선택해야 합니다. 예: 음악 현재 곡 알려줘, 음악 다음 곡, 음악 일시 정지, 음악 다시 재생해 줘. 선택 앱이 검색 재생을 지원하면 '음악 검색 재생 아이유 밤편지'처럼 요청할 수 있습니다. 검색어는 선택 앱으로 전달되며 실제 일치 곡·재생 여부는 다시 확인하세요. 모델에 재생 정보를 자동 전송하지 않습니다. 음성 응답은 기존 기록 정책에 따라 남을 수 있습니다. 미디어 앱이 공개하지 않은 곡 정보나 기능은 확인할 수 없습니다.")
    }
}

private fun mediaClock(ms: Long): String = "${ms / 60000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"
