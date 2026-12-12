// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.PersistableBundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

internal class DraftRewriteFactMismatch : IllegalStateException("편집 결과의 보호 토큰이 변경되었습니다.")
internal class KoreanProseRewriteRejected : IllegalStateException("문체 편집 보존 검사 실패")

/** One review surface for both the EDITH composer and Android's explicit text selection.
 * Neither entry point runs the model or modifies text on opening. */
@Composable
internal fun DraftRewriteDialog(
    original: String,
    profile: AiModelSelection.Profile,
    submit: (DraftRewritePreset, (Result<String>) -> Unit) -> (() -> Unit),
    onCopied: () -> Unit = {},
    replaceSelection: ((String) -> Unit)? = null,
    caller: String? = null,
    replacementLabel: String = "선택 문장 교체",
    shortcutHint: String? = null,
    dismiss: () -> Unit,
) {
    var cancel by remember { mutableStateOf<(() -> Unit)?>(null) }
    var active by remember { mutableStateOf(true) }
    var waiting by remember { mutableStateOf(false) }
    var preset by remember { mutableStateOf(DraftRewritePreset.CLEAN) }
    var presetMenu by remember { mutableStateOf(false) }
    var edited by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    fun close() {
        active = false
        cancel?.invoke()
        cancel = null
        dismiss()
    }
    fun copyResult(result: String) {
        try {
            val clip = ClipData.newPlainText("EDITH 편집 결과", result)
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            onCopied()
            close()
        } catch (_: Exception) {
            error = "결과를 복사하지 못했습니다."
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            active = false
            cancel?.invoke()
        }
    }
    AlertDialog(onDismissRequest = ::close,
        title = { Text("문장 다듬기") },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(OpticalMetrics.touchTarget / 4)) {
                Text("${profile.label} · ${profile.model}", style = MaterialTheme.typography.labelLarge)
                Text("선택 모델에 원문만 전송합니다. AI 이용량이 사용될 수 있습니다. 업무 실행·기억 첨부·안경 자동 출력은 하지 않습니다. 민감한 내용은 제외하세요.")
                if (caller != null) Text("원래 앱: $caller" + if (replaceSelection == null) " · 복사만 가능" else " · 선택 영역 교체 가능",
                    style = MaterialTheme.typography.labelMedium)
                Box {
                    OutlinedButton(enabled = !waiting, onClick = { presetMenu = true }) {
                        Text("편집 방식: " + preset.label)
                    }
                    DropdownMenu(expanded = presetMenu, onDismissRequest = { presetMenu = false }) {
                        DraftRewritePreset.entries.forEach { option ->
                            DropdownMenuItem(text = { Text(option.label) }, onClick = {
                                if (!waiting && option != preset) {
                                    preset = option
                                    edited = null
                                    error = null
                                }
                                presetMenu = false
                            })
                        }
                    }
                }
                shortcutHint?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                Text("원문", style = MaterialTheme.typography.labelLarge)
                SelectionContainer { Text(original) }
                if (waiting) Text("문장 편집 중…")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                edited?.let {
                    HorizontalDivider()
                    Text("편집 결과 · 사실과 수치를 확인하세요", style = MaterialTheme.typography.labelLarge)
                    if (preset == DraftRewritePreset.HUMANIZE && remember(original, it) {
                            KoreanProseRewrite.assess(original, it) == KoreanProseRewrite.Verdict.REVIEW
                        }) Text("변경 폭이 크거나 의미 보존을 확인하기 어렵습니다. 원문과 대조한 뒤 적용하세요.", color = MaterialTheme.colorScheme.error)
                    SelectionContainer { Text(it) }
                    if (replaceSelection != null) TextButton(onClick = { copyResult(it) }) {
                        Text("결과 복사")
                    }
                }
            }
        },
        confirmButton = {
            val result = edited
            if (result == null) TextButton(enabled = !waiting, onClick = {
                waiting = true
                error = null
                try {
                    cancel = submit(preset) { response ->
                        if (active) {
                            waiting = false
                            cancel = null
                            response.fold({ edited = it }, { failure ->
                                error = if (failure is DraftRewriteFactMismatch)
                                    "수치·날짜·링크 표기가 달라져 적용하지 않았습니다. 원문은 유지됩니다."
                                else if (failure is KoreanProseRewriteRejected)
                                    "변경 폭이 크거나 인용·의무·추측 표현이 손실되어 적용하지 않았습니다. 원문은 유지됩니다."
                                else "문장을 편집하지 못했습니다. 모델 연결 또는 이용량을 확인하세요. 원문은 유지됩니다."
                            })
                        }
                    }
                } catch (_: Exception) {
                    waiting = false
                    error = "선택 모델 연결이나 현재 작업 상태를 확인하세요. 원문은 유지됩니다."
                }
            }) { Text("AI로 다듬기") }
            else TextButton(onClick = {
                if (replaceSelection != null) {
                    try {
                        replaceSelection(result)
                        close()
                    } catch (_: IllegalStateException) {
                        error = "원래 입력이 변경되어 교체하지 않았습니다. 결과를 복사하거나 다시 편집하세요."
                    }
                } else copyResult(result)
            }) { Text(if (replaceSelection != null) replacementLabel else "결과 복사") }
        },
        dismissButton = { TextButton(onClick = ::close) { Text(if (waiting) "취소" else "닫기") } })
}

/** Android hands only the user-selected text to this exported activity.
 * No intent extras are accepted as model/command/permission configuration.
 * Bind to the existing companion service, never start a new service for a caller. */
internal class DraftProcessTextActivity : ComponentActivity() {
    private var bridge by mutableStateOf<BridgeService?>(null)
    private var profile by mutableStateOf<AiModelSelection.Profile?>(null)
    private var status by mutableStateOf("EDITH 연결 확인 중…")
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (isFinishing || isDestroyed) return
            val service = (binder as? BridgeService.LocalBinder)?.service
            bridge = service
            profile = runCatching { service?.draftRewriteProfile() }.getOrNull()
            if (profile == null) status = "EDITH에서 사용할 AI 모델을 먼저 설정하세요."
        }
        override fun onServiceDisconnected(name: ComponentName) {
            bridge = null
            profile = null
            status = "EDITH 연결이 종료되었습니다. 다시 선택하세요."
        }
        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        // Selected work text is not a task snapshot or recent-app preview.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val original = runCatching {
            if (intent.action != Intent.ACTION_PROCESS_TEXT || intent.type != "text/plain") null
            else intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        }.getOrNull()
        if (original == null || original.isBlank() || original.length > 2000 ||
            original.all { it.isWhitespace() || it.category == CharCategory.FORMAT }) {
            android.widget.Toast.makeText(this, "1~2000자의 일반 문장을 선택하세요.", android.widget.Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val caller = callingPackage
        // Missing or malformed read-only flag is not permission to replace text.
        val readOnly = runCatching { intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true) }.getOrDefault(true)
        val mayReplace = !readOnly && !caller.isNullOrBlank()
        val appearance = getSharedPreferences("companion_ui", Context.MODE_PRIVATE).getString("appearance", "system") ?: "system"
        setContent {
            CompanionTheme(appearance) {
                Surface(Modifier.fillMaxSize()) {
                    val selected = profile
                    val service = bridge
                    if (selected != null && service != null) {
                        key(service, selected) {
                            DraftRewriteDialog(original, selected,
                                submit = { mode, completion -> service.rewriteDraft(original, selected, mode, completion) },
                                caller = caller ?: "확인되지 않은 앱",
                                replaceSelection = if (mayReplace) ({ text: String ->
                                    // Return to the verified Android activity-result recipient only.
                                    // The host remains responsible for whether it applies the result.
                                    setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, text))
                                }) else null,
                                dismiss = { finish() })
                        }
                    } else AlertDialog(onDismissRequest = { finish() },
                        title = { Text("EDITH 문장 다듬기") },
                        text = { Text(status) },
                        confirmButton = { TextButton(onClick = { finish() }) { Text("닫기") } })
                }
            }
        }
        bound = runCatching { bindService(Intent(this, BridgeService::class.java), connection, 0) }.getOrDefault(false)
        if (!bound) status = "EDITH를 먼저 실행한 뒤 문장을 다시 선택하세요."
    }

    override fun onStop() {
        super.onStop()
        // A different task or window must not inherit an old selection/result.
        if (!isChangingConfigurations && !isFinishing) finish()
    }

    override fun onDestroy() {
        if (bound) unbindService(connection)
        super.onDestroy()
    }
}
