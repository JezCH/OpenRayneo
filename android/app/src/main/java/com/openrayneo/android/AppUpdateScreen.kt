// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import java.io.File

@Composable
internal fun AppUpdateScreen(model: AppModel) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val updates = model.updateCheck
    val candidate = updates.candidate
    val currentCandidate = candidate != null && updates.error.isBlank() && !updates.checking
    var pendingInstall by remember { mutableStateOf<AppUpdate.Candidate?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    var signer by remember { mutableStateOf("") }
    var openConfirmation by remember { mutableStateOf(false) }
    var technicalDetails by rememberSaveable { mutableStateOf(false) }
    var releaseDetails by rememberSaveable { mutableStateOf(false) }
    val canRefresh = !updates.downloading && job == null && !updates.checking && AppUpdateInstall.sessionId == null
    val busy = job != null || updates.downloading

    fun needsDisconnect(): Boolean {
        val glasses = model.state.glasses
        return glasses.disconnecting || glasses.link.reconnectWaiting || glasses.link.phase != LinkPhase.DISCONNECTED
    }

    fun idle(): Boolean {
        val s = model.state
        return model.recommendedEditable && !s.deviceSettings.busy && !s.captionActive && !s.mediaCaption.busy &&
            !s.mediaTranslation.preparing && !s.offlinePreparing && !s.speechPlaying &&
            !s.chatContinuityBusy && s.approvals.isEmpty() && s.agentReviews.isEmpty() &&
            !s.agentServer.enabled && !s.recordSync.enabled && !s.glasses.navigation.enabled &&
            !s.glasses.disconnecting && !s.glasses.link.reconnectWaiting && !s.conversation.summarizing &&
            s.glasses.link.phase == LinkPhase.DISCONNECTED &&
            !LocalModels.zipformer.downloading && !LocalModels.senseVoice.downloading && !LocalModels.nemotron.downloading &&
            !KoreanKeywordModels.model.downloading
    }

    // Never cancel independent phone/PC work, migrations, servers or model downloads
    // just to install an update. Keep the existing final idle gate authoritative.
    fun canPrepare(): Boolean {
        val s = model.state
        return idle() || (s.available && needsDisconnect() && !s.migration.busy &&
            !s.phoneRunning && !s.computerRunning && !s.chatContinuityBusy &&
            s.approvals.isEmpty() && s.agentReviews.isEmpty() &&
            !s.agentServer.enabled && !s.recordSync.enabled &&
            !LocalModels.zipformer.downloading && !LocalModels.senseVoice.downloading &&
            !LocalModels.nemotron.downloading && !KoreanKeywordModels.model.downloading)
    }

    suspend fun prepareInstall(item: AppUpdate.Candidate): Boolean {
        fun current() = !updates.checking && updates.error.isBlank() &&
            updates.candidate == item && AppUpdateInstall.sessionId == null
        check(current()) { "최신 업데이트 정보를 확인하세요" }
        check(canPrepare()) { "진행 중인 다른 작업을 먼저 종료하세요" }
        if (needsDisconnect()) {
            status = "안경 연결 및 자동 재연결 중단 중…"
            if (!model.state.glasses.disconnecting) model.service().disconnect()
            // The existing disconnect path closes active pages and recording.
            // Wait for actual link release and record finalization, not a fixed delay.
            val ready = withTimeoutOrNull(30_000L) {
                snapshotFlow { idle() || !current() }.first { it }
            } == true
            if (!current()) {
                status = "업데이트 정보가 변경되었습니다. 다시 확인하세요."
                return false
            }
            if (!ready || !idle()) {
                status = "연결 종료 또는 작업 정리가 완료되지 않았습니다. 아래 차단 원인을 확인하고 다시 시도하세요."
                return false
            }
        }
        check(current() && idle()) { "새 작업이 시작되어 설치를 보류합니다" }
        status = "연결 종료 확인 · 업데이트 준비 중"
        return true
    }

    fun launchWork(work: suspend () -> Unit) {
        if (job != null) return
        val workJob = scope.launch(start = CoroutineStart.LAZY) {
            try { work() }
            catch (e: CancellationException) { status = "작업 취소"; throw e }
            catch (e: Exception) { status = e.message?.take(300) ?: "업데이트 작업 실패" }
            finally { job = null }
        }
        job = workJob
        workJob.start()
    }

    fun requestPermission() {
        status = "이 앱의 APK 설치를 허용한 뒤 다시 눌러 주세요"
        runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + app.packageName))) }
            .onFailure { status = "외부 APK 설치 설정을 열 수 없습니다" }
    }

    suspend fun requestInstall(item: AppUpdate.Candidate, apk: File) {
        if (updates.checking || updates.error.isNotBlank() || updates.candidate != item) {
            status = "업데이트 정보가 변경되었습니다. 다시 확인한 뒤 설치하세요."
            return
        }
        if (!idle()) {
            status = "다운로드 완료 · 새 작업이 시작되어 설치를 보류합니다"
            return
        }
        openConfirmation = true
        try { AppUpdateInstall.install(app, item, apk) { idle() && !updates.checking && updates.error.isBlank() && updates.candidate == item } }
        catch (e: Exception) { openConfirmation = false; throw e }
    }

    // A download belongs to the app model, not to the screen. Only a still-visible
    // explicit install action may continue into Android's confirmation UI.
    LaunchedEffect(pendingInstall, updates.downloading, updates.downloaded, updates.candidate, updates.checking) {
        val item = pendingInstall ?: return@LaunchedEffect
        if (updates.downloading) return@LaunchedEffect
        pendingInstall = null
        val apk = updates.downloaded?.takeIf { updates.downloadCandidate == item } ?: return@LaunchedEffect
        if (updates.candidate != item || updates.checking || updates.error.isNotBlank()) return@LaunchedEffect
        if (!idle()) { status = "다운로드 완료 · 사용 중인 기능 종료 후 설치할 수 있습니다"; return@LaunchedEffect }
        launchWork { requestInstall(item, apk) }
    }

    val pendingConfirmation = AppUpdateInstall.confirmation
    LaunchedEffect(pendingConfirmation, busy) {
        // Only the current, explicit in-app install action may open Android's approval UI.
        // On recreation or when another activity is running, the manual confirmation button remains.
        if (pendingConfirmation != null && !busy && openConfirmation) {
            openConfirmation = false
            if (idle()) runCatching { AppUpdateInstall.launchConfirmation(context, pendingConfirmation) }
                .onFailure { status = "Android 설치 확인 버튼으로 다시 시도하세요" }
        }
    }

    LaunchedEffect(Unit) {
        AppUpdateInstall.restore(app)
        signer = withContext(Dispatchers.IO) { runCatching { AppUpdate.installedSigner(app) }.getOrElse { "확인 실패" } }
    }
    DisposableEffect(Unit) {
        onDispose { job?.cancel() }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (job != null || AppUpdateInstall.stage != null || updates.downloading ||
            AppUpdateInstall.confirmation != null || AppUpdateInstall.canCancel) {
            OpticalPanel {
                Text("업데이트 진행 상태", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
                if (updates.downloading) {
                    val received = if (updates.downloadTotal > 0)
                        UpdateInstallPolicy.fraction(updates.downloadProgress, updates.downloadTotal) else null
                    UpdateStage(UpdateInstallPolicy.download(received))
                    if (updates.downloadStatus.isNotBlank()) Text(updates.downloadStatus, style = MaterialTheme.typography.bodySmall)
                } else if (AppUpdateInstall.stage != null) {
                    UpdateStage(AppUpdateInstall.view)
                } else if (job != null) {
                    OpticalStateLine(status.ifBlank { "설치 준비 중" }, OpticalStatusTone.WAITING)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    OpticalStateLine("설치 요청 상태 확인", OpticalStatusTone.WAITING)
                }
                Note("Android 설치 중에는 남은 시간을 확인할 수 없습니다.")
                if (updates.downloading) ToolOutlinedButton(onClick = { pendingInstall = null; updates.cancelDownload() }, modifier = Modifier.fillMaxWidth()) { Text("다운로드 취소") }
                if (job != null) ToolOutlinedButton(onClick = { job?.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("설치 준비 취소") }
                AppUpdateInstall.confirmation?.let { confirm ->
                    ToolButton(onClick = {
                        if (idle()) runCatching { AppUpdateInstall.launchConfirmation(context, confirm) }
                            .onFailure { status = "설치 확인 화면을 열 수 없습니다. 설치 요청을 취소하고 다시 시도하세요." }
                    }, enabled = !busy && idle(), modifier = Modifier.fillMaxWidth()) { Text("Android 설치 확인") }
                }
                if (AppUpdateInstall.canCancel && !busy)
                    ToolOutlinedButton(onClick = { AppUpdateInstall.cancel(app) }, modifier = Modifier.fillMaxWidth()) { Text("설치 요청 취소") }
            }
        }
        OpticalPanel {
            Text("소프트웨어 업데이트", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            OpticalQuickPair(first = { modifier ->
                Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Note("현재 버전")
                    Text("v" + BuildConfig.VERSION_CODE, style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"))
                }
            }, second = { modifier ->
                Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Note("최신 배포 버전")
                    Text(when {
                        currentCandidate -> "v" + candidate!!.code
                        !updates.checking && updates.error.isBlank() && updates.lastCheckedAt > 0L -> "새 버전 없음"
                        else -> "미확인"
                    }, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
                }
            })
            OpticalStateLine(when {
                updates.checking -> "업데이트 확인 중"
                updates.error.isNotBlank() -> "업데이트 확인 실패"
                currentCandidate -> "새로운 업데이트가 있습니다"
                updates.lastCheckedAt > 0L -> "마지막 확인 시 최신 버전입니다"
                else -> "업데이트를 확인하세요"
            }, when {
                updates.checking -> OpticalStatusTone.ACTIVE
                updates.error.isNotBlank() -> OpticalStatusTone.ERROR
                currentCandidate -> OpticalStatusTone.ACTION
                updates.lastCheckedAt > 0L -> OpticalStatusTone.READY
                else -> OpticalStatusTone.WAITING
            })
            if (updates.checking) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            if (updates.error.isNotBlank()) Text(updates.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Note("최근 성공: " + updates.lastCheckedLabel())
            Note("DSH Go를 사용한다면 같은 배포의 DSH 플러그인도 별도로 업데이트한 뒤 DSH 엔진을 재시작하세요. 앱 업데이트는 APK만 설치합니다. 기억 전송 보호는 호환 플러그인(0.1.13 이상)이 필요하며, 구형 플러그인에는 개인 기억을 전달하지 않습니다.")
            if (job == null && status.isNotBlank()) Text(status)
            if (job == null && AppUpdateInstall.sessionId == null && AppUpdateInstall.status.isNotBlank()) Text(AppUpdateInstall.status)
            if (updates.downloading) Note("화면을 나가도 앱이 실행되는 동안 다운로드를 계속합니다.")
            if (candidate == null) {
                ToolButton(onClick = {
                    pendingInstall = null; status = ""
                    updates.refresh(true)
                }, enabled = canRefresh, modifier = Modifier.fillMaxWidth()) {
                    Text(if (updates.error.isNotBlank()) "다시 확인" else "업데이트 확인")
                }
            }
            candidate?.let { item ->
                val cached = AppUpdate.hasDownloaded(app, item)
                if (!currentCandidate) OpticalStateLine("최신 배포 확인 전에는 설치할 수 없습니다.", OpticalStatusTone.ACTION)
                if (!cached) Note((if (item.delta != null) "변경 패치 · " else "전체 APK · ") +
                    ((item.transferSize + 1048575) / 1048576) + " MiB")
                else Note("받아 둔 APK를 검증 후 재사용합니다.")
                if (needsDisconnect() && canPrepare()) Note("업데이트를 누르면 안경 연결 및 자동 재연결을 중단하고 안전하게 작업을 종료한 뒤 설치합니다.")
                else if (!idle()) Note("작업 종료 후 설치 가능")
                ToolButton(onClick = {
                    if (!app.packageManager.canRequestPackageInstalls()) requestPermission()
                    else launchWork {
                        pendingInstall = null
                        if (prepareInstall(item)) {
                            updates.startDownload(item)
                            pendingInstall = item
                        }
                    }
                }, enabled = !busy && currentCandidate && canPrepare() && AppUpdateInstall.sessionId == null, modifier = Modifier.fillMaxWidth()) {
                    Text(if (needsDisconnect()) "연결 중단 및 업데이트" else "업데이트 설치")
                }
                TextButton(onClick = {
                    pendingInstall = null; status = ""
                    updates.refresh(true)
                }, enabled = canRefresh) { Text("다시 확인") }
                ToolOutlinedButton(onClick = { releaseDetails = !releaseDetails }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (releaseDetails) "변경사항 및 설치 옵션 접기" else "변경사항 및 설치 옵션")
                }
                if (releaseDetails) {
                    Text(item.name, style = MaterialTheme.typography.bodyMedium)
                    Note("전체 APK " + ((item.size + 1048575) / 1048576) + " MiB")
                    if (item.delta != null) Note("변경 패치 " + ((item.delta.size + 1048575) / 1048576) + " MiB · 기존 모델 재사용")
                    SectionLabel("변경사항")
                    Text(item.notes.ifBlank { "배포 변경사항 없음" })
                    if (cached) TextButton(onClick = {
                        if (!app.packageManager.canRequestPackageInstalls()) requestPermission()
                        else launchWork {
                            if (prepareInstall(item)) AppUpdateInstall.openSystemInstaller(context, item) {
                                idle() && !updates.checking && updates.error.isBlank() && updates.candidate == item
                            }
                        }
                    }, enabled = !busy && currentCandidate && canPrepare() && AppUpdateInstall.sessionId == null) {
                        Text("시스템 설치 화면으로 복구 설치 (재다운로드 없음)")
                    }
                    if (!cached) TextButton(onClick = { model.attempt { updates.startDownload(item) } },
                        enabled = !busy && currentCandidate && AppUpdateInstall.sessionId == null) { Text("다운로드만") }
                    if (!cached && item.delta != null) TextButton(onClick = {
                        // Explicit opt-in for the much larger fallback; never silently download it.
                        model.attempt { updates.startDownload(item, forceFull = true) }
                    }, enabled = !busy && currentCandidate && AppUpdateInstall.sessionId == null) {
                        Text("전체 APK 다운로드 (복구용)")
                    }
                }
            }
            if (!updates.downloading && updates.downloadStatus.isNotBlank()) Text(updates.downloadStatus)
        }
        if (!idle() && (currentCandidate || job != null || AppUpdateInstall.sessionId != null || AppUpdateInstall.confirmation != null)) {
            val s = model.state
            val blockers = buildList {
                if (!s.available) add("연결 서비스 준비 중")
                if (s.deviceSettings.busy) add("안경 상태·설정 동기화")
                if (s.glasses.link.reconnectWaiting) add("자동 재연결 대기")
                if (s.glasses.disconnecting || s.glasses.link.phase != LinkPhase.DISCONNECTED) add("안경 연결 또는 연결 전환")
                if (s.conversation.running || s.conversation.stopping || s.conversation.summarizing || s.alwaysOnResumePending) add("기록·요약·자동 재개")
                if (s.nativeWakeAvailable || s.wakeActive || s.wakePending) add("음성 호출")
                if (s.translationActive || s.captionActive || s.mediaCaption.busy || s.mediaTranslation.preparing || s.offlinePreparing) add("통역·자막·모델 준비")
                if (s.phoneRunning || s.computerRunning || s.speechPlaying || s.chatContinuityBusy || s.approvals.isNotEmpty() || s.agentReviews.isNotEmpty()) add("AI·음성 출력·승인 작업")
                if (s.agentServer.enabled) add("외부 Agent 서버")
                if (s.recordSync.enabled) add("기록 동기화 서버")
                if (s.glasses.intent != DisplayIntent.Idle || s.glasses.session != null || s.glasses.navigation.enabled || s.teleprompter.busy || s.teleprompter.active != null) add("안경 화면·길 안내·프롬프터")
                if (s.migration.busy) add("기록 이전")
                if (LocalModels.zipformer.downloading || LocalModels.senseVoice.downloading || LocalModels.nemotron.downloading || KoreanKeywordModels.model.downloading) add("음성 모델 다운로드")
            }
            OpticalPanel {
                OpticalStateLine("설치 차단 원인", OpticalStatusTone.ACTION)
                if (blockers.isEmpty()) Note("현재 작업 상태 확인 필요")
                else blockers.forEach { reason ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("·", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(reason, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Note("진행 중인 다른 작업을 먼저 종료한 뒤 다시 시도하세요.")
            }
        }
        val automaticEnabled = !busy && AppUpdateInstall.sessionId == null
        Surface(modifier = Modifier.fillMaxWidth(), shape = OpticalControlShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface) {
            OpticalSwitchRow(checked = updates.automatic, enabled = automaticEnabled,
                onCheckedChange = updates::changeAutomatic) {
                Text("자동 업데이트 확인", style = MaterialTheme.typography.titleSmall)
                Note("앱 실행·복귀 시, 6시간 간격 · 새 버전 확인 시 휴대폰 알림")
            }
        }
        if (updates.automatic && !model.backgroundNotifications) {
            ToolOutlinedButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
            }, modifier = Modifier.fillMaxWidth()) { Text("업데이트 알림 허용 설정") }
        }
        ToolOutlinedButton(onClick = { technicalDetails = !technicalDetails }, modifier = Modifier.fillMaxWidth()) {
            Text(if (technicalDetails) "개발자 정보 접기" else "개발자 정보")
        }
        if (technicalDetails) OpticalPanel {
            Note("검증 채널 · " + BuildConfig.VERSION_NAME)
            TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/JezCH/OpenRayneo/actions/workflows/android-apk.yml"))) }.onFailure { status = "빌드 목록을 열 수 없습니다" } }) { Text("별도 검증 빌드 목록 열기") }
            SectionLabel("설치 인증서")
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text("설치 인증서 SHA-256: " + signer, style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("검증된 배포는 동일 서명 업데이트로 설치합니다. Android·Galaxy 보안 정책에 따라 설치 승인이 필요할 수 있습니다. 설치가 막히면 기존 앱이 그대로 유지됩니다.",
            style = MaterialTheme.typography.bodySmall)
    }
}

// One row of the install pipeline. The number and the bar are the ones Android and
// this app actually reported; nothing here advances on its own.
@Composable
private fun UpdateStage(view: UpdateInstallView) {
    if (view.headline.isBlank()) return
    if (view.step > 0) Text("단계 " + view.step + " / " + UpdateInstallPolicy.STEPS,
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    OpticalStateLine(view.headline, when {
        view.error -> OpticalStatusTone.ERROR
        view.finished -> OpticalStatusTone.READY
        view.indeterminate || view.fraction != null -> OpticalStatusTone.ACTIVE
        else -> OpticalStatusTone.WAITING
    })
    if (view.detail.isNotBlank()) Text(view.detail, style = MaterialTheme.typography.bodyMedium)
    val fraction = view.fraction
    if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
    else if (view.indeterminate) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
}
