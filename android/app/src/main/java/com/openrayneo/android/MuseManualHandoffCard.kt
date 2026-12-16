// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Manual share of text only. No model selection, credentials, automatic invocation or result claim. */
@Composable
internal fun MuseManualHandoffCard(phoneDraft: String) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    var review by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    val policy = MuseManualHandoffPolicy
    OpticalPanel {
        Text("Muse 외부 앱", style = MaterialTheme.typography.titleMedium)
        Note("Android Muse Gadget Everywhere 시험 연결 · 기본 AI 모델은 변경하지 않습니다.")
        UiDetails("연결 조건", "사용자가 신뢰할 수 있는 출처에서 직접 설치하고 페어링한 Muse Gadget Everywhere 0.5.0-beta.1 이상에서 공유 화면을 확인하세요. 무료 이용량과 실제 연결은 별도 확인이 필요합니다. EDITH는 설치, 페어링 또는 인증키 저장을 하지 않습니다.")
        OutlinedTextField(value = text, onValueChange = { next ->
            if (next.length <= policy.MAX_CHARS) {
                text = next
                status = ""
            } else status = "4000자 이내로 입력하세요. 기존 내용은 유지했습니다."
        }, modifier = Modifier.fillMaxWidth(), label = { Text("Muse에 맡길 텍스트") },
            minLines = 2, maxLines = 5,
            supportingText = { Text("${text.length}/${policy.MAX_CHARS}자 · 자동 전송 없음") })
        ToolOutlinedButton(onClick = {
            if (policy.valid(phoneDraft)) {
                text = phoneDraft
                status = ""
            }
        }, enabled = policy.valid(phoneDraft) && text.isEmpty(),
            modifier = Modifier.fillMaxWidth()) { Text("현재 AI 질문 초안 가져오기") }
        ToolButton(onClick = {
            if (policy.valid(text)) {
                review = text
                status = ""
            }
        }, enabled = policy.valid(text), modifier = Modifier.fillMaxWidth()) {
            Text("Muse 앱에서 검토")
        }
        if (status.isNotBlank()) Note(status)
    }
    review?.let { snapshot ->
        OpticalDecisionDialog(
            onDismissRequest = { review = null },
            title = { Text("Muse 앱에 텍스트 공유") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("확인하면 아래 텍스트를 설치된 외부 앱에 전달합니다. 민감한 자료나 비밀키는 제외하고 설치 출처를 직접 확인하세요.")
                    Text("Muse의 공유 화면에서 직접 전송해야 합니다. 무료 한도와 업무 결과는 아직 확인되지 않았습니다.")
                    SelectionContainer { Text(snapshot) }
                }
            },
            confirmButton = {
                OpticalDialogConfirm(onClick = {
                    val approved = policy.reviewed(snapshot, text)
                    review = null
                    if (approved == null) {
                        status = "입력이 변경되었습니다. 다시 검토하세요."
                    } else {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            component = ComponentName(policy.PACKAGE, policy.ACTIVITY)
                            putExtra(Intent.EXTRA_TEXT, approved)
                        }
                        status = try {
                            context.startActivity(share)
                            "Muse 공유 화면 열기 요청 · 전송 및 결과 미확인"
                        } catch (_: ActivityNotFoundException) {
                            "지원되는 Muse Gadget 앱을 찾을 수 없습니다. 설치와 버전을 확인하세요."
                        } catch (_: SecurityException) {
                            "외부 앱이 공유 요청을 허용하지 않았습니다."
                        }
                    }
                }) { Text("외부 앱 열기") }
            },
            dismissButton = { OpticalDialogDismiss(onClick = { review = null }) { Text("취소") } }
        )
    }
}
