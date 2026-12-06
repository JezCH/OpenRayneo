// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
internal fun PhoneMediaScreen(model: AppModel, actions: UiActions) {
    val context = LocalContext.current.applicationContext
    var snapshot by remember { mutableStateOf(PhoneMediaSession.snapshot(context)) }
    var notice by remember { mutableStateOf("") }
    var refreshAfterWrite by remember { mutableIntStateOf(0) }
    fun refresh() { snapshot = PhoneMediaSession.snapshot(context) }
    LaunchedEffect(model.notificationAllowed, model.state.notificationConnected) { refresh() }
    // One readback after a direct action, no polling or background control.
    LaunchedEffect(refreshAfterWrite) {
        if (refreshAfterWrite != 0) {
            kotlinx.coroutines.delay(750)
            refresh()
        }
    }
    val item = snapshot.current
    fun send(action: LocalMediaPolicy.Action) {
        val token = item?.token ?: return
        model.attempt {
            val result = PhoneMediaSession.execute(context, action, expected = token)
            notice = result.message
            refresh()
            if (result.dispatched) refreshAfterWrite++
        }
    }
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            OpticalPanel {
                SectionLabel("현재 재생")
                OpticalStateLine(snapshot.status, if (item != null) OpticalStatusTone.READY else OpticalStatusTone.ACTION)
                if (item != null) {
                    Text(item.app, style = MaterialTheme.typography.labelLarge)
                    Text(item.title.ifBlank { "제목 미확인" }, style = MaterialTheme.typography.headlineSmall)
                    if (item.artist.isNotBlank()) Text(item.artist, style = MaterialTheme.typography.bodyMedium)
                    Text(item.status, style = MaterialTheme.typography.titleSmall)
                    if (item.position >= 0L && item.duration > 0L) {
                        LinearProgressIndicator(progress = { (item.position.toDouble() / item.duration).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth())
                        Note("${item.position / 60000}:${(item.position / 1000 % 60).toString().padStart(2, '0')} / ${item.duration / 60000}:${(item.duration / 1000 % 60).toString().padStart(2, '0')} · 조회 시점")
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ToolOutlinedButton(onClick = { send(LocalMediaPolicy.Action.PREVIOUS) }, enabled = item.supports(LocalMediaPolicy.Action.PREVIOUS), modifier = Modifier.weight(1f)) { Text("이전 곡") }
                        ToolOutlinedButton(onClick = { send(LocalMediaPolicy.Action.NEXT) }, enabled = item.supports(LocalMediaPolicy.Action.NEXT), modifier = Modifier.weight(1f)) { Text("다음 곡") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ToolButton(onClick = { send(LocalMediaPolicy.Action.PLAY) }, enabled = item.supports(LocalMediaPolicy.Action.PLAY) && item.playback != android.media.session.PlaybackState.STATE_PLAYING, modifier = Modifier.weight(1f)) { Text("재생") }
                        ToolOutlinedButton(onClick = { send(LocalMediaPolicy.Action.PAUSE) }, enabled = item.supports(LocalMediaPolicy.Action.PAUSE) && item.playback != android.media.session.PlaybackState.STATE_PAUSED, modifier = Modifier.weight(1f)) { Text("일시 정지") }
                    }
                    if (notice.isNotBlank()) Note(notice)
                }
                if (!snapshot.authorized) ToolButton(onClick = actions.notificationAccess, modifier = Modifier.fillMaxWidth()) { Text("알림 접근 허용") }
                ToolOutlinedButton(onClick = { model.attempt { refresh() } }, modifier = Modifier.fillMaxWidth()) { Text("재생 정보 새로고침") }
            }
        }
        item {
            SectionLabel("제어할 재생 세션")
            OpticalPanel {
                if (snapshot.tracks.isEmpty()) Note("음악·영상 앱에서 재생을 시작한 후 새로고침하세요.")
                snapshot.tracks.forEach { row ->
                    val chosen = row.token == snapshot.selected
                    OpticalCheckRow(checked = chosen, onCheckedChange = {
                        model.attempt {
                            if (chosen) PhoneMediaSession.clear() else PhoneMediaSession.select(context, row.token)
                            notice = ""; refresh()
                        }
                    }) {
                        Column {
                            Text(row.app, style = MaterialTheme.typography.titleSmall)
                            Note(row.label() + " · " + row.status)
                        }
                    }
                }
                if (snapshot.selected != null) ToolOutlinedButton(onClick = { PhoneMediaSession.clear(); notice = ""; refresh() },
                    modifier = Modifier.fillMaxWidth()) { Text("음성 및 휴대폰 제어 연결 해제") }
            }
        }
        item {
            UiDetails("음성 제어 및 개인정보", "선택한 현재 세션만 휴대폰·안경의 명시 요청으로 제어합니다. 앱이나 세션이 종료되면 다시 선택해야 합니다. 예: 음악 현재 곡 알려줘, 음악 다음 곡, 음악 일시 정지, 음악 다시 재생해 줘. 모델에 재생 정보를 자동 전송하지 않습니다. 음성 응답은 기존 기록 정책에 따라 남을 수 있습니다. 미디어 앱이 공개하지 않은 곡 정보나 기능은 확인할 수 없습니다.")
        }
    }
}
