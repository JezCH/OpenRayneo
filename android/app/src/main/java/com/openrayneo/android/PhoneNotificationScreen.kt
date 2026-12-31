// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PhoneNotificationScreen(model: AppModel, actions: UiActions) {
    val context = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(PhoneNotificationForwarding.enabled(context)) }
    var allowed by remember { mutableStateOf(PhoneNotificationForwarding.allowed(context)) }
    var lockedMetadata by remember { mutableStateOf(PhoneNotificationForwarding.lockedMetadata(context)) }
    var previews by remember { mutableStateOf(PhoneNotificationForwarding.previews(context)) }
    var search by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("all") }
    var privacyDetails by rememberSaveable { mutableStateOf(false) }
    val apps = remember {
        val pm = context.packageManager
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { (pkg, _) -> !pkg.startsWith("com.openrayneo.") && pkg != NavigationFeed.PACKAGE }
            .distinctBy { it.first }.sortedBy { it.second.lowercase() }
    }
    val query = search.trim()
    val allApps = apps + allowed.filter { pkg -> apps.none { it.first == pkg } }.map { it to it }
    val duplicateNames = allApps.groupingBy { it.second }.eachCount().filterValues { it > 1 }.keys
    val choices = allApps
        .filter { (pkg, name) ->
            (when (filter) { "allowed" -> pkg in allowed; "preview" -> pkg in allowed && pkg in previews; else -> true }) &&
                (name.contains(query, true) || pkg.contains(query, true))
        }
        .sortedWith(compareBy<Pair<String, String>> { it.second.lowercase() }.thenBy { it.first })
    val previewCount = previews.intersect(allowed).size
    val forwarding = model.phoneNotificationSetup()
    val deliveryCondition = FeatureStatusPolicy.phoneNotificationCondition(
        eligibleCount = forwarding.eligibleCount, forwardingEnabled = enabled,
        permission = model.notificationAllowed, serviceReady = model.state.available && model.state.foregroundService,
        listenerConnected = model.state.notificationConnected,
        linkReady = model.state.glasses.link.phase == LinkPhase.FULL && !model.state.glasses.disconnecting,
        outputEnabled = model.state.appNotificationsEnabled, focused = model.state.focusMode,
        lockedMetadata = lockedMetadata)
    val deliveryTone = when (deliveryCondition.phase) {
        FeatureStatusPolicy.Phase.SETUP -> OpticalStatusTone.ACTION
        FeatureStatusPolicy.Phase.WAITING -> OpticalStatusTone.WAITING
        FeatureStatusPolicy.Phase.READY -> OpticalStatusTone.READY
        else -> OpticalStatusTone.NEUTRAL
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            OpticalPanel {
                OpticalSwitchRow(
                    checked = enabled,
                    onCheckedChange = {
                        PhoneNotificationForwarding.setEnabled(context, it)
                        enabled = it
                    },
                ) {
                    Text("휴대폰 알림 전달", style = MaterialTheme.typography.titleMedium)
                    Note(if (enabled) "전달 허용 설정 · ${forwarding.eligibleCount}개 앱" else "전달 중지 · 앱 선택 유지")
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("현재 전달 조건", style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.semantics { heading() })
                OpticalStateLine(deliveryCondition.detail, deliveryTone)
                if (!model.notificationAllowed) ToolButton(onClick = actions.notificationAccess,
                    modifier = Modifier.fillMaxWidth()) { Text("알림 접근 허용") }
                else if (!model.state.notificationConnected) ToolOutlinedButton(onClick = {
                    model.attempt { NavigationNotifications.requestConnection(context) }
                }, modifier = Modifier.fillMaxWidth()) { Text("알림 연결 복구") }
                if (deliveryCondition == FeatureStatusPolicy.PhoneNotificationCondition.OUTPUT_OFF) {
                    ToolOutlinedButton(onClick = {
                        model.attempt { model.service().applyFocusCommand(FocusPolicy.Command.NOTIFICATIONS_ON) }
                    }, modifier = Modifier.fillMaxWidth()) { Text("안경 전체 알림 출력 켜기") }
                    Note("AI 힌트·타이머 알림에도 적용되며 집중 모드는 유지합니다.")
                } else if (deliveryCondition == FeatureStatusPolicy.PhoneNotificationCondition.FOCUSED) {
                    ToolOutlinedButton(onClick = {
                        model.attempt { model.service().applyFocusCommand(FocusPolicy.Command.FOCUS_OFF) }
                    }, modifier = Modifier.fillMaxWidth()) { Text("앱 집중 모드 끄기") }
                    Note("다른 자동 알림과 AI 힌트도 기존 허용 설정에 따라 전달될 수 있습니다.")
                }
                if (forwarding.eligibleCount > 0 && (!enabled || !lockedMetadata)) {
                    ToolButton(onClick = {
                        PhoneNotificationForwarding.enableSelectedIncludingLocked(context)
                        enabled = PhoneNotificationForwarding.enabled(context)
                        lockedMetadata = PhoneNotificationForwarding.lockedMetadata(context)
                    }, modifier = Modifier.fillMaxWidth()) { Text("선택한 앱 알림 켜기 · 잠금 포함") }
                    Note("잠금 중에는 선택한 앱 이름만 표시합니다. 본문은 전달하지 않습니다.")
                }
            }
        }
        item {
            SectionLabel("개인정보 및 잠금 화면")
            OpticalPanel {
                OpticalSwitchRow(
                    checked = lockedMetadata,
                    onCheckedChange = {
                        PhoneNotificationForwarding.setLockedMetadata(context, it)
                        lockedMetadata = it
                    },
                ) {
                    Text("휴대폰 잠금 중 앱 이름 알림", style = MaterialTheme.typography.titleSmall)
                }
                Note(if (lockedMetadata)
                    "잠금 중에는 앱 이름만 전달할 수 있습니다. 앱 이름도 개인정보가 될 수 있습니다."
                else "잠금 중에는 알림을 전달하지 않습니다.")
                Note("잠금 해제 상태에서도 앱별로 본문 미리보기를 허용한 경우에만 본문을 전달할 수 있습니다. 인증·비밀번호 감지는 완전하지 않으므로 민감한 앱의 본문 허용은 끄세요.")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                TextButton(onClick = { privacyDetails = !privacyDetails },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (privacyDetails) "전달 조건 및 개인정보 안내 접기" else "전달 조건 및 개인정보 안내")
                }
                if (privacyDetails) {
                    Note("안경 연결 및 집중 모드 해제 상태에서 새 알림을 보냅니다. 화면이 비어 있는 백그라운드 일상 기록 중에도 전달할 수 있으며, 회의·AI 대화·자막·내비 등 다른 기능과 충돌할 때는 제한합니다. 지난 알림은 다시 보내지 않습니다. 앱 이름도 개인정보가 될 수 있습니다.")
                    Note("본문 미리보기는 앱마다 선택하며 잠금 해제 상태에서만 적용합니다. 외부 AI 전송 및 앱 내 알림 기록 저장은 하지 않습니다.")
                }
            }
        }
        item {
            SectionLabel("전달할 앱 선택")
            OpticalSearchField(search, { search = it }, "앱 검색")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(filter == "all", { filter = "all" }, label = { Text("전체") },
                    modifier = Modifier.heightIn(min = 48.dp))
                FilterChip(filter == "allowed", { filter = "allowed" }, label = { Text("선택한 앱 ${allowed.size}") },
                    modifier = Modifier.heightIn(min = 48.dp))
                FilterChip(filter == "preview", { filter = "preview" }, label = { Text("본문 허용 $previewCount") },
                    modifier = Modifier.heightIn(min = 48.dp))
            }
            Text("${choices.size}개 앱", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(choices, key = { it.first }) { (pkg, name) ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OpticalSwitchRow(
                    checked = pkg in allowed,
                    onCheckedChange = { selected ->
                        allowed = if (selected) allowed + pkg else allowed - pkg
                        PhoneNotificationForwarding.setAllowed(context, allowed)
                        enabled = PhoneNotificationForwarding.enabled(context)
                        previews = PhoneNotificationForwarding.previews(context)
                    },
                ) {
                    Text(name, style = MaterialTheme.typography.titleSmall)
                    if (name in duplicateNames || query.contains('.') || privacyDetails) Note(pkg)
                }
                if (pkg in allowed) Box(Modifier.padding(start = 12.dp)) {
                    OpticalCheckRow(checked = pkg in previews, onCheckedChange = {
                        PhoneNotificationForwarding.setPreview(context, pkg, it)
                        previews = PhoneNotificationForwarding.previews(context)
                    }) {
                        Text("$name · 잠금 해제 시 본문 미리보기",
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
        if (choices.isEmpty()) item {
            Note(when {
                query.isNotBlank() -> "현재 필터에 일치하는 앱이 없습니다."
                filter == "preview" -> "본문 미리보기를 허용한 앱이 없습니다."
                filter == "allowed" -> "선택한 앱이 없습니다."
                else -> "선택할 앱이 없습니다. 설치된 앱을 확인하세요."
            })
            if (query.isNotBlank()) TextButton(onClick = { search = "" },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("검색어 지우기") }
            if (filter != "all") TextButton(onClick = { filter = "all"; search = "" },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("전체 앱 보기") }
        }
    }
}
