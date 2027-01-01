// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

/** Local, explicitly synthetic evidence of the real display components.
 * No AppModel, service, credential, network, or actual permission decision. */
class DialogueEvidenceActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scene = intent.getStringExtra("scene")
        val appearance = intent.getStringExtra("appearance")
        if (!BuildConfig.DEBUG || scene !in setOf("turn", "approval", "input") ||
            appearance !in setOf("light", "dark")) {
            finish()
            return
        }
        setContent {
            CompanionTheme(appearance!!) {
                var result by remember { mutableStateOf("합성 결과: 미응답") }
                val request = remember(scene) {
                    if (scene == "input") {
                        val option = JSONObject().put("label", "합성 선택 A")
                        val question = JSONObject().put("id", "synthetic")
                            .put("question", "합성 응답 항목을 선택하세요")
                            .put("options", JSONArray().put(option))
                        CodexClient.Request("synthetic-input", "item/tool/requestUserInput",
                            JSONObject().put("questions", JSONArray().put(question)), "")
                    } else CodexClient.Request("synthetic-approval", "item/commandExecution/requestApproval",
                        JSONObject(), "합성 작업의 실행 여부를 확인합니다. 실제 PC 명령은 실행하지 않습니다.")
                }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState())
                        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("합성 검증 전용 · 외부 실행 없음", style = MaterialTheme.typography.titleMedium)
                        if (scene == "turn") {
                            ConversationTurn(
                                "합성 질문: 다음 작업의 준비 내용과 확인 사항을 정리해 주세요.",
                                "합성 답변: 원본 자료와 필요한 확인 사항을 구분합니다.\n\n추가 작업은 실제 승인이 있어야 실행할 수 있습니다.\n\n```\nSYNTHETIC_CODE_ONLY\n```",
                                "휴대폰")
                        } else {
                            PcRequestCard(request) { buildPayload ->
                                val payload = buildPayload()
                                result = when {
                                    scene == "input" &&
                                        payload.optJSONObject("answers")?.optJSONObject("synthetic")
                                            ?.optJSONArray("answers")?.optString(0) == "합성 선택 A" &&
                                        payload.length() == 1 -> "합성 결과: 응답"
                                    scene == "approval" && payload.length() == 1 &&
                                        payload.optString("decision") == "accept" -> "합성 결과: 허용"
                                    scene == "approval" && payload.length() == 1 &&
                                        payload.optString("decision") == "decline" -> "합성 결과: 거부"
                                    else -> "합성 결과: 잘못된 응답"
                                }
                            }
                            Text(result, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }
    }
}
