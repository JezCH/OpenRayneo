// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.view.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp

internal enum class HudKeyMode { PAGES, ANSWER }

/** Shared, explicitly armed input surface. It never intercepts keys globally. */
@Composable
internal fun ScopedHudKeyControls(
    scopeKey: Any, mode: HudKeyMode, eligible: Boolean, busy: Boolean, canShow: Boolean,
    hasPrevious: Boolean = false, hasNext: Boolean = false, canHide: Boolean = false,
    showTarget: Any = scopeKey,
    previous: () -> Unit = {}, next: () -> Unit = {}, show: () -> Unit, hide: () -> Unit = {},
) {
    val requester = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val presses = remember(windowFocused) { ScopedHudKeys.Presses() }
    val showPress = remember(scopeKey, mode, showTarget, eligible, windowFocused, busy, canShow) { ScopedHudKeys.ShowPress() }
    var focused by remember { mutableStateOf(false) }
    var armed by remember(scopeKey, mode, eligible, windowFocused) { mutableStateOf(false) }
    Text("무음 HUD 키 조작", style = MaterialTheme.typography.labelLarge)
    Note(if (mode == HudKeyMode.PAGES)
        "방향키 또는 Page Up/Down: 미리보기 이동, Enter/가운데/A: 키를 놓으면 현재 페이지 전송, Esc/B: 해제. 이동만으로 전송하지 않습니다."
    else
        "Enter/가운데/A: 키를 놓으면 선택한 AI 답변 표시, 왼쪽: 해당 답변 닫기, Esc/B: 해당 답변 닫고 키 조작 해제. 질문·마이크·업무 승인은 실행하지 않습니다.")
    Column(Modifier.fillMaxWidth().focusRequester(requester)
        .onFocusChanged {
            focused = it.isFocused
            if (!focused) { armed = false; presses.clear(); showPress.clear() }
        }
        .onPreviewKeyEvent { event ->
            val key = event.nativeKeyEvent
            val physical = key.device?.isVirtual == false && (key.flags and KeyEvent.FLAG_SOFT_KEYBOARD) == 0
            if (key.action != KeyEvent.ACTION_DOWN && key.action != KeyEvent.ACTION_UP) return@onPreviewKeyEvent false
            val down = key.action == KeyEvent.ACTION_DOWN
            val repeated = key.repeatCount != 0
            val scope = ScopedHudKeys.Scope(
                armed && eligible, focused, windowFocused, busy, canShow, hasPrevious, hasNext, canHide)
            if (focused && windowFocused && physical &&
                presses.continuation(key.deviceId, key.keyCode, key.downTime, down, repeated, key.isCanceled)) {
                if (!down || key.isCanceled) {
                    val allowed = !down && !repeated && ScopedHudKeys.decide(
                        ScopedHudKeys.Command.SHOW, scope, physical, key.hasNoModifiers(),
                        down = true, repeated = false, cancelled = key.isCanceled) == ScopedHudKeys.Result.SHOW
                    if (showPress.finish(key.deviceId, key.keyCode, key.downTime, allowed)) show()
                }
                return@onPreviewKeyEvent true
            }
            // A distinct press abandons any unfinished display confirmation.
            if (down && !repeated) showPress.clear()
            val command = when (key.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> if (mode == HudKeyMode.PAGES) ScopedHudKeys.Command.PREVIOUS else ScopedHudKeys.Command.HIDE
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (mode == HudKeyMode.PAGES) ScopedHudKeys.Command.NEXT else null
                // Vertical D-pad and page keys support wrist gestures without changing the existing safety scope.
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> if (mode == HudKeyMode.PAGES) ScopedHudKeys.Command.PREVIOUS else null
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (mode == HudKeyMode.PAGES) ScopedHudKeys.Command.NEXT else null
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BUTTON_A -> ScopedHudKeys.Command.SHOW
                KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B -> if (mode == HudKeyMode.PAGES) ScopedHudKeys.Command.DISARM else ScopedHudKeys.Command.EXIT
                else -> null
            }
            val decision = ScopedHudKeys.decide(command, scope,
                physical = physical, unmodified = key.hasNoModifiers(),
                down = down, repeated = repeated, cancelled = key.isCanceled)
            if (decision != ScopedHudKeys.Result.IGNORE && down && !repeated && !key.isCanceled)
                presses.capture(key.deviceId, key.keyCode, key.downTime)
            when (decision) {
                ScopedHudKeys.Result.IGNORE -> false
                ScopedHudKeys.Result.CONSUME -> true
                ScopedHudKeys.Result.PREVIOUS -> { previous(); true }
                ScopedHudKeys.Result.NEXT -> { next(); true }
                ScopedHudKeys.Result.SHOW -> { showPress.begin(key.deviceId, key.keyCode, key.downTime); true }
                ScopedHudKeys.Result.HIDE -> { hide(); true }
                ScopedHudKeys.Result.DISARM -> { armed = false; true }
                ScopedHudKeys.Result.HIDE_AND_DISARM -> { armed = false; hide(); true }
            }
        }.focusable().padding(vertical = 8.dp)) {
        Text(if (armed && focused && windowFocused) "키 입력 대기 중" else "키 입력 비활성",
            style = MaterialTheme.typography.bodyMedium)
    }
    ToolOutlinedButton(onClick = {
        showPress.clear()
        if (armed) armed = false
        else { requester.requestFocus(); armed = focused && windowFocused && eligible }
    }, enabled = armed || (eligible && !busy && windowFocused)) {
        Text(if (armed && focused && windowFocused) "키 조작 해제" else "키 조작 활성화")
    }
    Note("다른 입력창·화면으로 이동하거나 대상 또는 연결 조건이 바뀌면 해제됩니다. Bluetooth HID 입력기는 이 키에 맞춰 설정하세요. Mudra Link·안경 다이얼 실기 호환은 미확인입니다.")
}
