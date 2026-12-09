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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

@OptIn(ExperimentalFoundationApi::class)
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
    // Do not silently truncate a pasted lyric: retain the previous draft and
    // require an edit or explicit acknowledgement before submitting it.
    var rejectedPaste by remember { mutableStateOf(false) }
    val formatError = remember(lrc) {
        if (lrc.isBlank()) null else try {
            TimedLyrics.parse(lrc)
            null
        } catch (e: IllegalArgumentException) {
            e.message ?: "LRC 원고의 시간표와 형식을 확인하세요."
        }
    }
    val lyricsError = if (rejectedPaste)
        "LRC는 UTF-8 64KB까지 지원합니다. 이전 입력을 유지했습니다. 원고를 줄여 다시 붙여넣으세요."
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
    fun refresh() {
        val previous = snapshot.selected
        snapshot = PhoneMediaSession.snapshot(context)
        if (previous != snapshot.selected) { queue = null; queueNotice = "" }
        else if (snapshot.current?.actions?.and(PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM) != PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM)
            queue = null
    }
    LaunchedEffect(model.notificationAllowed, model.state.notificationConnected) { refresh() }
    // One readback after a direct action, no polling or background control.
    LaunchedEffect(refreshAfterWrite) {
        if (refreshAfterWrite != 0) {
            kotlinx.coroutines.delay(750)
            refresh()
        }
    }
    val item = snapshot.current
    fun send(action: LocalMediaPolicy.Action, searchTarget: String? = null) {
        val token = item?.token ?: return
        model.attempt {
            val result = PhoneMediaSession.execute(context, action, expected = token, searchTarget = searchTarget)
            mediaNotice = result.message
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
                if (snapshot.selected != null) ToolOutlinedButton(onClick = { PhoneMediaSession.clear(); mediaNotice = ""; refresh() },
                    modifier = Modifier.fillMaxWidth()) { Text("음성 및 휴대폰 제어 연결 해제") }
            }
            OpticalPanel {
                SectionLabel("가사 HUD")
                if (prompter.timedLyrics) {
                    OpticalStateLine(prompter.followStatus.ifBlank { prompter.notice }, OpticalStatusTone.WAITING)
                    ToolOutlinedButton(onClick = {
                        model.attempt { model.service().stopTimedLyrics { result ->
                            result.onFailure { lyricsNotice = it.message ?: "가사 종료 미확인" }
                        } }
                    }, enabled = model.state.available && !prompter.busy && prompter.active != null,
                        modifier = Modifier.fillMaxWidth()) { Text("가사 표시 중지") }
                } else {
                    val blocker = when {
                        item == null -> "재생 세션 선택 필요"
                        !model.state.available -> "서비스 연결 필요"
                        model.state.glasses.link.phase != LinkPhase.FULL || model.state.glasses.disconnecting -> "안경 연결 필요"
                        prompter.active != null || prompter.busy -> "현재 프롬프터 작업 종료 필요"
                        item.title.isBlank() || (item.mediaId.isBlank() && item.artist.isBlank()) -> "곡 식별 정보 부족 · 재생 정보 확인 필요"
                        item.playback !in setOf(PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING) ||
                            item.position < 0L || (item.duration >= 0L && item.position >= item.duration) -> "재생 시간 확인 필요"
                        lyricsError != null -> "가사 원고 수정 필요"
                        lrc.isBlank() -> "가사 원고 입력 필요"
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
                    OpticalOutlinedField(
                        value = lrc,
                        onValueChange = {
                            if (it.length > 65_536 || it.toByteArray(Charsets.UTF_8).size > 65_536) rejectedPaste = true
                            else { lrc = it; rejectedPaste = false }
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
                    if (rejectedPaste && lrc.isNotBlank()) {
                        ToolOutlinedButton(onClick = { rejectedPaste = false },
                            modifier = Modifier.fillMaxWidth()) { Text("이전 입력 사용") }
                    }
                    ToolButton(onClick = {
                        val track = item ?: return@ToolButton
                        model.attempt {
                            model.service().startTimedLyrics(track, lrc) { result ->
                                lyricsNotice = result.fold({ "가사 원고 시작 응답 · 실제 렌즈 미확인" }, { it.message ?: "가사 시작 실패" })
                            }
                        }
                    }, enabled = canStart,
                        modifier = Modifier.fillMaxWidth()) { Text("저장·안경 동기화") }
                }
                if (lyricsNotice.isNotBlank()) Note(lyricsNotice)
                UiDetails("동기화 범위", "사용 권한이 있는 LRC를 붙여넣고 현재 곡과 맞는지 확인하세요. 원고는 기존 휴대폰·안경 프롬프터 자료에 저장됩니다. 선택 세션과 동일 곡의 재생 시간으로만 위치를 전송하고, 곡 변경·연결 종료·전송 실패 시 자동 재시작하지 않습니다. 온라인 가사 검색·번역은 제공하지 않습니다. 실제 렌즈 표시는 별도 확인해야 합니다.")
            }
            UiDetails("음성 제어 및 개인정보", "선택한 현재 세션만 휴대폰·안경의 명시 요청으로 제어합니다. 앱이나 세션이 종료되면 다시 선택해야 합니다. 예: 음악 현재 곡 알려줘, 음악 다음 곡, 음악 일시 정지, 음악 다시 재생해 줘. 모델에 재생 정보를 자동 전송하지 않습니다. 음성 응답은 기존 기록 정책에 따라 남을 수 있습니다. 미디어 앱이 공개하지 않은 곡 정보나 기능은 확인할 수 없습니다.")
    }
}

private fun mediaClock(ms: Long): String = "${ms / 60000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"
