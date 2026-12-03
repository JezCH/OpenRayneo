// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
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
    val allApps = apps + allowed.filter { pkg -> apps.none { it.first == pkg } }.map { it to it }
    val duplicateNames = allApps.groupingBy { it.second }.eachCount().filterValues { it > 1 }.keys
    val choices = allApps
        .filter { (pkg, name) ->
            (when (filter) { "allowed" -> pkg in allowed; "preview" -> pkg in allowed && pkg in previews; else -> true }) &&
                (name.contains(search, true) || pkg.contains(search, true))
        }
        .sortedWith(compareBy<Pair<String, String>> { it.second.lowercase() }.thenBy { it.first })
    val previewCount = previews.intersect(allowed).size
    val deliveryCondition = when {
        !enabled -> "알림 전달 사용 안 함" to OpticalStatusTone.NEUTRAL
        !model.notificationAllowed -> "알림 접근 권한 필요" to OpticalStatusTone.ACTION
        !model.state.notificationConnected -> "알림 리스너 연결 대기" to OpticalStatusTone.WAITING
        !model.state.available -> "서비스 상태 미확인" to OpticalStatusTone.WAITING
        model.state.glasses.link.phase != LinkPhase.FULL || model.state.glasses.disconnecting -> "안경 통신 연결 필요" to OpticalStatusTone.ACTION
        model.state.focusMode -> "집중 모드 · 전달 제한" to OpticalStatusTone.NEUTRAL
        allowed.isEmpty() -> "전달할 앱 선택 필요" to OpticalStatusTone.ACTION
        else -> "기본 전달 조건 확인" to OpticalStatusTone.READY
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            OpticalPanel {
                NotificationSwitchRow(
                    checked = enabled,
                    onCheckedChange = {
                        PhoneNotificationForwarding.setEnabled(context, it)
                        enabled = it
                    },
                ) {
                    Text("휴대폰 알림 전달", style = MaterialTheme.typography.titleMedium)
                    Note(if (enabled) "전달 허용 설정 · ${allowed.size}개 앱" else "전달 중지 · 앱 선택 유지")
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("현재 전달 조건", style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.semantics { heading() })
                OpticalStateLine(deliveryCondition.first, deliveryCondition.second)
                if (deliveryCondition.second == OpticalStatusTone.READY) {
                    Note("실제 알림 전송은 새 알림 및 실행 중인 기능에 따라 결정됩니다.")
                }
                if (!model.notificationAllowed) ToolButton(onClick = actions.notificationAccess,
                    modifier = Modifier.fillMaxWidth()) { Text("알림 접근 허용") }
                else if (!model.state.notificationConnected) ToolOutlinedButton(onClick = {
                    model.attempt { NavigationNotifications.requestConnection(context) }
                }, modifier = Modifier.fillMaxWidth()) { Text("알림 연결 복구") }
            }
        }
        item {
            SectionLabel("개인정보 및 잠금 화면")
            OpticalPanel {
                NotificationSwitchRow(
                    checked = lockedMetadata,
                    onCheckedChange = {
                        PhoneNotificationForwarding.setLockedMetadata(context, it)
                        lockedMetadata = it
                    },
                ) {
                    Text("휴대폰 잠금 중 앱 이름 알림", style = MaterialTheme.typography.titleSmall)
                    Note("화면이 꺼져도 앱 이름만 표시. 본문은 표시하지 않습니다.")
                }
                Note("기본은 앱 이름만 표시합니다. 인증·비밀번호 감지는 완전하지 않으므로 민감한 앱의 본문 허용은 끄세요.")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                TextButton(onClick = { privacyDetails = !privacyDetails },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (privacyDetails) "전달 조건 및 개인정보 안내 접기" else "전달 조건 및 개인정보 안내")
                }
                if (privacyDetails) {
                    Note("안경 연결, 집중 모드 해제, 안경 화면·녹음 등 다른 기능이 쉬는 중일 때만 새 알림을 보냅니다. 지난 알림은 다시 보내지 않습니다. 앱 이름도 개인정보가 될 수 있습니다.")
                    Note("본문 미리보기는 앱마다 선택하며 잠금 해제 상태에서만 적용합니다. 외부 AI 전송 및 앱 내 알림 기록 저장은 하지 않습니다.")
                }
            }
        }
        item {
            SectionLabel("전달할 앱 선택")
            OutlinedTextField(
                search, { search = it }, Modifier.fillMaxWidth(), label = { Text("앱 검색") },
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = { if (search.isNotEmpty()) IconButton(onClick = { search = "" }) { Icon(Icons.Outlined.Clear, "검색어 지우기") } },
                singleLine = true,
                shape = OpticalControlShape,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                ),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(filter == "all", { filter = "all" }, label = { Text("전체") },
                    modifier = Modifier.heightIn(min = 48.dp))
                FilterChip(filter == "allowed", { filter = "allowed" }, label = { Text("선택한 앱 ${allowed.size}") },
                    modifier = Modifier.heightIn(min = 48.dp))
                FilterChip(filter == "preview", { filter = "preview" }, label = { Text("본문 허용 $previewCount") },
                    modifier = Modifier.heightIn(min = 48.dp))
            }
            Note("표시된 앱 ${choices.size}개")
        }
        items(choices, key = { it.first }) { (pkg, name) ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                NotificationSwitchRow(
                    checked = pkg in allowed,
                    onCheckedChange = { selected ->
                        allowed = if (selected) allowed + pkg else allowed - pkg
                        PhoneNotificationForwarding.setAllowed(context, allowed)
                        previews = PhoneNotificationForwarding.previews(context)
                    },
                ) {
                    Text(name, style = MaterialTheme.typography.titleSmall)
                    if (name in duplicateNames || search.contains('.') || privacyDetails) Note(pkg)
                    Note(when {
                        pkg !in allowed -> "전달 안 함"
                        pkg in previews -> "잠금 해제 시 본문 허용"
                        else -> "앱 이름만 표시"
                    })
                }
                if (pkg in allowed) Box(Modifier.padding(start = 12.dp)) {
                    OpticalCheckRow(checked = pkg in previews, onCheckedChange = {
                        PhoneNotificationForwarding.setPreview(context, pkg, it)
                        previews = PhoneNotificationForwarding.previews(context)
                    }) {
                        Text("$name · 잠금 해제 시 본문 미리보기 허용",
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
        if (choices.isEmpty()) item {
            Note(when {
                search.isNotBlank() -> "검색 결과가 없습니다."
                filter == "preview" -> "본문 미리보기를 허용한 앱이 없습니다."
                filter == "allowed" -> "선택한 앱이 없습니다."
                else -> "선택할 앱이 없습니다. 설치된 앱을 확인하세요."
            })
            if (search.isNotBlank()) TextButton(onClick = { search = "" },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("검색어 지우기") }
            if (filter != "all") TextButton(onClick = { filter = "all" },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("전체 앱 보기") }
        }
    }
}

/** Settings are permissions, not proof of delivery. The switch owns the whole
 * row, with a separate pressed surface and visible keyboard focus. */
@Composable
private fun NotificationSwitchRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(shape)
            .background(if (pressed) colors.surfaceContainerHigh else Color.Transparent)
            .then(if (focused) Modifier.border(2.dp, colors.primary, shape) else Modifier)
            .toggleable(value = checked, role = Role.Switch,
                interactionSource = interaction, indication = LocalIndication.current,
                onValueChange = onCheckedChange)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
        Switch(checked = checked, onCheckedChange = null)
    }
}
