// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.Activity
import android.companion.BluetoothDeviceFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.CompanionDeviceManager
import android.content.IntentSender
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

/** Deliberate one-time setup; no automatic pairing prompt or map-consent reuse. */
@Composable
internal fun CompanionRecoveryControls(model: AppModel, connected: Boolean) {
    val context = LocalContext.current
    var pending by remember { mutableStateOf(false) }
    var mounted by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) { mounted = true; onDispose { mounted = false; pending = false } }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            pending = false
            notice = "자동 재연결 등록 취소"
        }
    }
    val configured = remember(refresh, connected, model.state.glasses.link.phase) { CompanionRecoveryAccess.configured(context) }
    Note(if (configured) "운영체제 기기 감지 등록 설정됨 · 실제 접힘/펼침 복구는 확인 필요"
        else "한 번 허용하면 등록한 안경이 가까이 왔을 때 앱을 열지 않아도 연결을 시도합니다. 음성·녹음을 자동 시작하지 않습니다.")
    if (configured) {
        ToolOutlinedButton(onClick = { model.attempt {
            model.service().disableCompanionRecovery()
            refresh++
            notice = "자동 감지 사용 중지 · 기존 연결 유지"
        } }, modifier = Modifier.fillMaxWidth()) { Text("자동 감지 허용 철회") }
    } else {
        ToolButton(onClick = { model.attempt {
            val target = checkNotNull(CompanionRecoveryAccess.target(context)) { "먼저 안경을 완전히 연결하세요." }
            fun samePeer() = mounted && runCatching {
                model.service().authenticatedNavigationDevice.equals(target.classic, true) &&
                    CompanionRecoveryAccess.target(context) == target
            }.getOrDefault(false)
            check(samePeer())
            val manager = checkNotNull(context.getSystemService(CompanionDeviceManager::class.java))
            val existing = CompanionRecoveryAccess.matching(context, target).firstOrNull()
            if (existing != null) {
                CompanionRecoveryAccess.enable(context, target, existing)
                refresh++
                notice = "자동 감지 허용 완료 · 실제 연결 시험 필요"
            } else {
                val request = AssociationRequest.Builder()
                    .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(target.classic).build())
                    .setSingleDevice(true).build()
                pending = true
                try {
                    manager.associate(request, context.mainExecutor, object : CompanionDeviceManager.Callback() {
                        override fun onAssociationPending(intentSender: IntentSender) {
                            if (!pending || !samePeer()) { pending = false; return }
                            runCatching { launcher.launch(IntentSenderRequest.Builder(intentSender).build()) }
                                .onFailure { pending = false; notice = "시스템 등록 화면 실행 실패" }
                        }
                        override fun onAssociationCreated(associationInfo: AssociationInfo) {
                            val accepted = pending && samePeer()
                            pending = false
                            if (accepted) {
                                runCatching { CompanionRecoveryAccess.enable(context, target, associationInfo, owned = true) }
                                    .onSuccess { refresh++; notice = "자동 감지 허용 완료 · 실제 연결 시험 필요" }
                                    .onFailure {
                                        CompanionRecoveryAccess.discardNewAssociation(context, associationInfo.id)
                                        notice = "자동 감지 시작 실패 · 기존 연결 유지"
                                    }
                            } else {
                                CompanionRecoveryAccess.discardNewAssociation(context, associationInfo.id)
                                if (mounted) notice = "연결 상태가 변경되어 자동 감지를 허용하지 않았습니다."
                            }
                        }
                        override fun onFailure(errorMessage: CharSequence?) {
                            pending = false
                            if (mounted) notice = "시스템 등록 실패 · 기존 연결 유지"
                        }
                    })
                } catch (error: Exception) { pending = false; throw error }
            }
        } }, enabled = connected && !pending && CompanionRecoveryAccess.supported(context),
            modifier = Modifier.fillMaxWidth()) { Text(if (pending) "시스템 등록 대기 중" else "자동 재연결 허용") }
    }
    if (notice.isNotBlank()) Note(notice)
}
