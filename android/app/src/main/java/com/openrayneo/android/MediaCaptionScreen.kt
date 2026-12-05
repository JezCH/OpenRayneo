// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.LocalIndication
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** One explicit input/output request; media still needs Android capture consent. */
internal sealed interface RealtimeCaptionRequest {
    data object AmbientOriginal : RealtimeCaptionRequest
    data object AmbientKorean : RealtimeCaptionRequest
    data class AmbientTranslation(val local: Boolean = false, val bundled: Boolean = true) : RealtimeCaptionRequest
    data class Media(val options: MediaCaptionOptions) : RealtimeCaptionRequest
}

@Composable
internal fun RealtimeCaptionScreen(model: AppModel, startMedia: (MediaCaptionOptions) -> Unit, voiceSettings: () -> Unit, connect: () -> Unit,
    initialInput: String = "ambient", initialOutput: String = "korean") {
    val s = model.state
    val capture = s.mediaCaption
    val mt = s.mediaTranslation
    val context = LocalContext.current
    // Ordinary RECORD_AUDIO permission is configured independently; granting it must not start projection.
    var audioGranted by remember { mutableStateOf(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        audioGranted = granted
        model.notice = if (granted) "오디오 권한 허용 완료 · 자막은 아직 시작하지 않았습니다." else "오디오 권한 미허용 · 주변 대화 자막은 계속 사용할 수 있습니다."
    }
    DisposableEffect(context) {
        val lifecycle = (context as? androidx.lifecycle.LifecycleOwner)?.lifecycle
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) audioGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    // Keep an already authorized, working no-screen-sharing choice available.
    // Without Shizuku, default to the standard Android consent path. Do not
    // switch a saved choice or fall back automatically after an error.
    var backend by rememberSaveable { mutableStateOf(
        if (ShizukuPlayback.status() == ShizukuPlayback.Status.READY) MediaCaptionBackend.SHIZUKU.name
        else MediaCaptionBackend.PROJECTION.name) }
    var shellStatus by remember { mutableStateOf(ShizukuPlayback.status()) }
    LaunchedEffect(Unit) {
        while (true) {
            shellStatus = ShizukuPlayback.status()
            kotlinx.coroutines.delay(1000)
        }
    }
    var input by rememberSaveable(initialInput) { mutableStateOf(initialInput) }
    var output by rememberSaveable(initialOutput) { mutableStateOf(initialOutput) }
    var engine by rememberSaveable { mutableStateOf("bundled") }
    var language by rememberSaveable { mutableStateOf("auto") }
    var translatedLanguage by rememberSaveable { mutableStateOf("auto") }
    var koreanModel by rememberSaveable { mutableStateOf(KoreanMediaModel.DEFAULT.name) }
    var twoPass by rememberSaveable { mutableStateOf(false) }
    // Playback is already digital PCM; start new screens on the direct path. The user can
    // enable denoising for music/noisy content without changing the microphone pipeline.
    var enhancePlayback by rememberSaveable { mutableStateOf(false) }
    var details by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<RealtimeCaptionRequest?>(null) }
    var pending by remember { mutableStateOf<RealtimeCaptionRequest?>(null) }
    var address by remember { mutableStateOf(model.config.optString("offlineTranslationUrl").ifBlank { "http://127.0.0.1:8080/v1" }) }
    var translationModel by remember { mutableStateOf(model.config.optString("offlineTranslationModel")) }
    var localKey by remember { mutableStateOf(model.config.optString("offlineTranslationKey")) }
    val ambient = input == "ambient"
    val inputKey = if (ambient) "ambient" else "media" // restore older YouTube selection as unified media
    val translated = output != "original"
    val active = s.realtimeCaptionActive
    val editable = !active && !mt.preparing && !s.offlinePreparing && pending == null && confirm == null
    val linked = s.hasFullLink
    val sourceLanguage = if (translated) translatedLanguage else language
    val request = if (ambient) {
        if (!translated) RealtimeCaptionRequest.AmbientOriginal
        else if (output == "korean") RealtimeCaptionRequest.AmbientKorean
        else RealtimeCaptionRequest.AmbientTranslation(local = engine == "external", bundled = engine == "bundled")
    } else RealtimeCaptionRequest.Media(MediaCaptionOptions(MediaCaptionScope.ALL_MEDIA, sourceLanguage, translated && sourceLanguage != "ko", MediaCaptionBackend.valueOf(backend), if (sourceLanguage == "ko" || (sourceLanguage == "auto" && !(translated && twoPass))) KoreanMediaModel.valueOf(koreanModel) else KoreanMediaModel.DEFAULT, translated && sourceLanguage == "auto" && twoPass, enhancePlayback))
    fun preparation(item: RealtimeCaptionRequest): String? = when (item) {
        RealtimeCaptionRequest.AmbientOriginal -> null
        RealtimeCaptionRequest.AmbientKorean -> MediaTranslationRoute.AUTO
        is RealtimeCaptionRequest.AmbientTranslation -> MediaTranslationRoute.BILINGUAL.takeIf { item.bundled }
        is RealtimeCaptionRequest.Media -> item.options.language.takeIf { MediaTranslationRoute.required(it, item.options.translateToKorean) }
    }
    val selectedTrial = when ((request as? RealtimeCaptionRequest.Media)?.options?.koreanModel) {
        KoreanMediaModel.FAST -> LocalModels.zipformer72
        KoreanMediaModel.ACCURATE -> LocalModels.zipformer174
        else -> null
    }
    // Observe completion at the screen level so the start button is revalidated even when
    // the download progress is rendered in a separate LazyColumn item.
    val twoPassDownloading = (request as? RealtimeCaptionRequest.Media)?.options?.twoPass == true && LocalModels.nemotron.downloading
    val englishDownloading = !ambient && sourceLanguage == "en" && LocalModels.nemotron.downloading
    val trialDownloading = selectedTrial?.downloading == true || twoPassDownloading || englishDownloading
    val prep = preparation(request)
    val prepared = s.offlineReady && address.trim() == model.config.optString("offlineTranslationUrl") &&
        translationModel.trim() == model.config.optString("offlineTranslationModel") &&
        localKey.trim() == model.config.optString("offlineTranslationKey")
    val problem = if (active || mt.preparing) null else if (!linked) "먼저 안경을 완전히 연결하세요"
        else if (trialDownloading) "선택한 음성 모델을 내려받는 중입니다"
        else if (request is RealtimeCaptionRequest.Media && !audioGranted) "먼저 오디오 권한을 별도로 허용하세요"
        else if (request is RealtimeCaptionRequest.Media && request.options.backend == MediaCaptionBackend.SHIZUKU && shellStatus != ShizukuPlayback.Status.READY) shellStatus.detail
        else if (request is RealtimeCaptionRequest.AmbientTranslation && request.local && !prepared) "저장된 로컬 번역 모델 연결을 먼저 확인하세요"
        else runCatching { model.service().checkRealtimeCaption(request, requirePrepared = false) }
            .exceptionOrNull()?.let { it.message ?: "자막 시작 조건 확인 실패" }
    fun begin(item: RealtimeCaptionRequest) {
        model.attempt {
            val service = model.service()
            service.checkRealtimeCaption(item)
            when (item) {
                is RealtimeCaptionRequest.Media -> startMedia(item.options)
                else -> service.startRealtimeCaption(item)
            }
        }
    }
    fun prepareAndBegin(item: RealtimeCaptionRequest) {
        model.attempt {
            val service = model.service()
            service.checkRealtimeCaption(item, requirePrepared = false)
            val needed = preparation(item)
            if (needed != null && !mt.readyFor(needed)) {
                service.prepareMediaTranslation(needed)
                pending = item
            } else begin(item)
        }
    }
    LaunchedEffect(pending, mt.phase, mt.language, active, request, linked) {
        val item = pending ?: return@LaunchedEffect
        if (item != request || active || !linked) { pending = null; return@LaunchedEffect }
        if (mt.preparing) return@LaunchedEffect
        pending = null
        val lifecycle = (context as? androidx.lifecycle.LifecycleOwner)?.lifecycle
        if (preparation(item)?.let { mt.readyFor(it) } == true) {
            if (lifecycle?.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) begin(item)
            else model.notice = "번역 준비 완료 · 실시간 자막에서 다시 시작하세요."
        }
    }
    val labels = listOf("auto" to "자동 감지", "en" to "영어", "ja" to "일본어", "zh" to "중국어", "ko" to "한국어")
    val startLabel = when (request) {
        is RealtimeCaptionRequest.Media -> if (translated) "재생음 한국어 자막 시작" else "재생음 원문 자막 시작"
        RealtimeCaptionRequest.AmbientKorean -> "주변 대화 한국어 자막 시작"
        RealtimeCaptionRequest.AmbientOriginal -> "주변 대화 원문 자막 시작"
        is RealtimeCaptionRequest.AmbientTranslation -> "한영 양방향 통역 시작"
    }
    // The draft selection is not a live session. Present it only while idle.
    // An active session always uses observed service state, not these controls.
    val selectedOutput = when (output) {
        "original" -> "원문 자막"
        "translated" -> "한영 양방향 통역"
        else -> "한국어 자막 · 자동 번역"
    }
    Column(Modifier.fillMaxSize().imePadding()) {
    LazyColumn(modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "caption-session") { OpticalHeroPanel {
            Text("실시간 자막", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (active) {
                Text(if (capture.busy) "휴대폰 재생음 자막" else s.realtimeCaptionLabel, style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { heading() })
                val status = s.realtimeCaptionStatus
                OpticalStateLine(status.label, when (status.phase) {
                    SystemStatusPolicy.Phase.ACTIVE -> OpticalStatusTone.ACTIVE
                    SystemStatusPolicy.Phase.BUSY, SystemStatusPolicy.Phase.WAITING -> OpticalStatusTone.WAITING
                    SystemStatusPolicy.Phase.ERROR -> OpticalStatusTone.ERROR
                    SystemStatusPolicy.Phase.BLOCKED -> OpticalStatusTone.ACTION
                    else -> OpticalStatusTone.NEUTRAL
                })
                Note(deviceConnectionStatus(s).label)
                if (!linked) ToolOutlinedButton(onClick = connect) { Text("안경 연결 확인") }
                val native = s.glasses.session?.nativeSubtitle
                if (capture.busy) Note("휴대폰 앱에서 시작 · 내부 재생음 전용")
                else if (native?.phoneOriginated == false) {
                    Note("안경 자막 · 안경 마이크")
                    Note(if (native.captions) "원문 자막 · 자동 번역·재생음 없음" else "한영 통역 · 재생음 없음")
                } else Note("휴대폰 앱에서 시작 · 안경 마이크 전용")
                Note(if (capture.busy) capture.detail else if (s.captionActive) s.captionStatus else s.translationStatus)
                Note(s.glasses.displayDescription + " · 실제 안경 표시 별도 확인")
                if (!capture.busy) Note("음성 수신: " + s.glasses.audio.detail)
                Note("변경하려면 자막 중지")
            } else {
                Text(if (ambient) "주변 대화" else "휴대폰 재생음", style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { heading() })
                OpticalQuickPair(
                    first = { modifier -> CaptionSignal(
                        title = "선택 입력",
                        value = if (ambient) "안경 마이크" else "유튜브·게임·영상·음악",
                        glyph = if (ambient) OpticalCommand.AMBIENT else OpticalCommand.VIDEO,
                        modifier = modifier,
                    ) },
                    second = { modifier -> CaptionSignal(
                        title = "선택 출력",
                        value = selectedOutput,
                        glyph = if (output == "translated") OpticalCommand.INTERPRET else OpticalCommand.CAPTION,
                        modifier = modifier,
                    ) },
                )
                Note(deviceConnectionStatus(s).label)
                if (!linked) ToolOutlinedButton(onClick = connect) { Text("안경 연결 확인") }
                if (capture.phase == MediaCapturePhase.ERROR) Text("최근 미디어 종료: " + capture.detail,
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                problem?.let { Text("시작 조건: " + it, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodyMedium) }
                ToolButton(onClick = { if (request is RealtimeCaptionRequest.Media) prepareAndBegin(request) else confirm = request },
                    enabled = editable && linked && problem == null, modifier = Modifier.fillMaxWidth()) {
                    Text(if (mt.preparing) "자막 준비 중…" else startLabel)
                }
                Note("휴대폰에서 시작")
                if (!ambient) {
                    SectionLabel("재생음 수집 방식")
                    Column(Modifier.selectableGroup()) {
                        listOf(MediaCaptionBackend.SHIZUKU to "화면 공유 없음 · Shizuku (실험)",
                            MediaCaptionBackend.PROJECTION to "추가 앱 없음 · Android 시스템 승인").forEach { (mode, label) ->
                            CaptionRadioRow(label, backend == mode.name, editable) { backend = mode.name }
                        }
                    }
                    if (backend == MediaCaptionBackend.PROJECTION.name) {
                        Note("화면 공유 승인 필요 · 영상 미수집")
                        UiDetails("재생음 수집 제한", "화면 공유가 제한되는 환경에서는 작동하지 않을 수 있습니다.")
                    }
                }
                if (!ambient && !audioGranted) ToolOutlinedButton(onClick = { permissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    enabled = editable, modifier = Modifier.fillMaxWidth()) { Text("오디오 권한 허용") }
                if (!ambient && backend == MediaCaptionBackend.SHIZUKU.name) {
                    Note(shellStatus.detail)
                    if (shellStatus == ShizukuPlayback.Status.PERMISSION) ToolOutlinedButton(
                        onClick = { model.attempt { ShizukuPlayback.requestPermission() } }, enabled = editable,
                        modifier = Modifier.fillMaxWidth()) { Text("Shizuku 권한 별도 허용") }
                    if (shellStatus == ShizukuPlayback.Status.OFFLINE) Note("Shizuku 미준비 · 위에서 Android 시스템 승인 방식을 선택하거나 Shizuku를 시작하세요. 자동 전환하지 않습니다.")
                }
                Note("주변 대화·재생음 동시 수집 미지원")
            }
        } }
        if (active) item(key = "caption-active-preview") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("안경 전송 미리보기", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() })
                GlassesOutputPreview(s.glasses)
            }
        }
        if (active && capture.busy) item(key = "caption-observations") { OpticalPanel {
                    Text("재생음 인식·번역", style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() })
                    Note((if (capture.options.backend == MediaCaptionBackend.SHIZUKU) "화면 공유 없는 재생음" else "휴대폰 재생음 · Android 승인") +
                        " · " + labels.first { it.first == capture.options.language }.second +
                        if (MediaTranslationRoute.required(capture.options.language, capture.options.translateToKorean)) " → 한국어" else " 원문")
                    if (capture.options.koreanModel != KoreanMediaModel.DEFAULT) Note("선택 모델: " + capture.options.koreanModel.label)
                    if (capture.options.twoPass) Note("2단계 인식")
                    Note(if (capture.options.enhancePlayback) "재생음 전처리: 배경음 감소" else "재생음 전처리: 원본 PCM")
                    if (s.captionNeedsAudioCheck) {
                        OpticalStateLine("오디오 확인 필요", OpticalStatusTone.ACTION)
                        Note("오디오가 무음입니다. 실제 재생 여부, 재생 앱의 캡처 제한 및 시스템 승인 범위를 확인하세요.")
                    }
                    Note(s.mediaAsrStatus)
                    OpticalQuickPair(
                        first = { modifier -> Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("${s.mediaFinalCount}", style = MaterialTheme.typography.headlineSmall)
                            Note("확정 인식 · 문장")
                        } },
                        second = { modifier -> Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("${mt.completed}", style = MaterialTheme.typography.headlineSmall)
                            Note("번역 · 문장")
                        } },
                    )
                    Note("인식·번역 처리 집계 · 실제 HUD 표시와 별개")
                    TextButton(onClick = { details = !details }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(if (details) "상세 진단 접기" else "상세 진단") }
                    if (details) {
                        Note("PCM ${capture.samples / 16000}초 · ASR 미수용 ${capture.dropped}샘플 · 첫 PCM ${capture.firstPcmMs ?: "대기"} ms")
                        Note("ASR 입력 수락 ${(capture.samples - capture.dropped).coerceAtLeast(0) / 16000}초 · " + s.mediaAsrStatus)
                        Note(mt.detail + " · 생략 ${mt.skipped}문장")
                        Note("최근 확정 번역 · 대기 ${mt.lastQueueMs ?: "대기"} ms · 연산 ${mt.lastMs ?: "대기"} ms · 합계 ${mt.lastTotalMs ?: "대기"} ms (HUD 표시 시간 제외)")
                    }
        } }
        if (!active) item(key = "caption-mode") { OpticalPanel {
            Text("음성 입력", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Column(Modifier.selectableGroup()) {
                listOf("ambient" to "주변 대화 · 안경 마이크", "media" to "휴대폰 재생음 · 영상·게임·음악").forEach { (key, label) ->
                    CaptionRadioRow(label, inputKey == key, editable) {
                        input = key; if (key != "ambient" && output == "translated") output = "korean"
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("자막 출력", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Column(Modifier.selectableGroup()) {
                (listOf("korean" to "한국어 자막 · 자동 번역", "original" to "원문 자막") + if (ambient) listOf("translated" to "한영 양방향 번역") else emptyList()).forEach { (key, label) ->
                    CaptionRadioRow(label, output == key, editable) { output = key }
                }
            }
        } }
        if (!active) item(key = "caption-configuration") {
          Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
              verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("인식 및 번역 설정", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            if (!ambient) {
                Note("오디오 권한: " + if (audioGranted) "허용됨" else "미허용")
                Note("오디오 권한 허용만으로 자막은 시작되지 않습니다.")
                CaptionCheckboxRow("배경음 감소", enhancePlayback, editable) { enhancePlayback = it }
                Note("강연·뉴스는 원본 PCM으로 시작합니다. 음악·효과음이 큰 영상에서 배경음 감소를 켜 비교하세요.")
                if (backend == MediaCaptionBackend.SHIZUKU.name) Note("별도 승인된 shell 서비스로 허용된 재생음만 복제합니다. 실패 시 화면 공유로 자동 전환하지 않습니다.")
            }
            if (!ambient) {
                SectionLabel("원문 언어")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    labels.forEach { (code, label) -> FilterChip(sourceLanguage == code, { if (translated) translatedLanguage = code else language = code }, label = { Text(label) }, enabled = editable) }
                }
                Note(if (!translated) "언어에 맞는 내장 ASR을 사용해 번역 없이 원문을 표시합니다." else if (sourceLanguage == "auto") "혼합 언어를 자동 감지합니다." else "선택한 원문 언어의 인식과 한국어 번역 경로만 사용합니다. 다른 언어가 섞이면 자동 감지로 변경하세요.")
                if (sourceLanguage == "en") {
                    val english = LocalModels.nemotron
                    Note(if (english.installed(context)) "영어 Nemotron 스트리밍 사용" else "영어 SenseVoice 사용 · Nemotron을 받으면 스트리밍 인식 사용")
                    if (!english.installed(context) || english.downloading) ToolOutlinedButton(onClick = { english.download(context.applicationContext) }, enabled = editable && !english.downloading) {
                        Text(if (english.downloading) "모델 받는 중 ${(english.progress * 100).toInt()}%" else "영어 스트리밍 모델 받기 (${english.size})")
                    }
                    english.message?.let { Note(it) }
                }
                if (sourceLanguage == "ko" || (sourceLanguage == "auto" && !(translated && twoPass))) {
                    SectionLabel(if (sourceLanguage == "auto") "자동 감지 · 한국어 빠른 표시" else "한국어 스트리밍 모델 비교")
                    Column(Modifier.selectableGroup()) {
                        KoreanMediaModel.entries.forEach { candidate ->
                            val label = if (sourceLanguage == "auto" && candidate == KoreanMediaModel.DEFAULT) "자동 선택 · 설치된 72M → 174M → 기존 모델" else candidate.label
                            CaptionRadioRow(label, koreanModel == candidate.name, editable) { koreanModel = candidate.name }
                        }
                    }
                    selectedTrial?.let { local ->
                        val downloading = local.downloading
                        if (local.installed(context) && !downloading) Note("모델 파일 준비됨 · 고정 배포 버전")
                        else ToolOutlinedButton(onClick = { local.download(context.applicationContext) },
                            enabled = editable && !downloading) {
                            Text(if (downloading) "모델 받는 중 ${(local.progress * 100).toInt()}%" else "선택 모델 받기 (${local.size})")
                        }
                        local.message?.let { Note(it) }
                    }
                    UiDetails("모델 처리 방식", if (sourceLanguage == "auto") "한국어로 판별된 구간에만 선택한 스트리밍 모델을 사용합니다. SenseVoice 자동 언어 감지와 최종 보정은 유지합니다. 모델 자동 다운로드는 하지 않습니다." else "선택형 320ms INT8 모델 (kangkyu, Apache-2.0). 실제 갤럭시 지연과 정확도는 비교 필요. 한국어로 고정한 경우 번역 연산 없이 출력합니다.")
                }
            }
            if ((ambient && output == "korean") || (!ambient && translated)) {
                if (ambient || sourceLanguage == "auto") Note("한국어는 그대로, 영어·일본어·중국어는 한국어로 자동 번역합니다. SenseVoice와 내장 번역을 사용합니다.")
                if (!ambient && sourceLanguage == "auto" && !twoPass) {
                    Note(if (LocalModels.koreanPreviewModels(KoreanMediaModel.valueOf(koreanModel)).any { it.installed(context) }) "한국어 빠른 표시 모델 준비됨" else "기존 자동 인식 사용 · 빠른 표시 모델 미설치")
                    UiDetails("자동 인식 상세", "한국어 감지 후 스트리밍 중간 자막을 표시하고 SenseVoice로 수정합니다. 최근 한국어 판별을 짧게 재사용하며 언어 변경을 재확인합니다.")
                }
                if (!ambient && sourceLanguage == "auto") {
                    CaptionCheckboxRow("고속 2단계 인식 (실험)", twoPass, editable) { twoPass = it }
                    if (twoPass) {
                        val local = LocalModels.nemotron
                        if (!local.installed(context) || local.downloading) ToolOutlinedButton(
                            onClick = { local.download(context.applicationContext) }, enabled = editable && !local.downloading) {
                            Text(if (local.downloading) "모델 받는 중 ${(local.progress * 100).toInt()}%" else "Nemotron 모델 받기 (${local.size})")
                        }
                        local.message?.let { Note(it) }
                        UiDetails("2단계 인식 상세", "한국어 전용 빠른 표시 대신 Nemotron 다국어 중간 인식을 선택합니다. SenseVoice 최종 보정은 유지합니다. 추가 모델 연산으로 느려질 수도 있습니다.")
                    }
                }

            } else if (ambient && translated) {
                SectionLabel("번역 엔진")
                Column(Modifier.selectableGroup()) {
                    listOf("bundled" to "앱 내장 · 오프라인", "external" to "외부 로컬 서버 (고급)", "cloud" to "기존 AI 번역 (고급)").forEach { (key, label) ->
                        CaptionRadioRow(label, engine == key, editable) { engine = key }
                    }
                }
                if (engine == "external") {
                    Note(s.offlineStatus)
                    OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), enabled = editable, label = { Text("휴대폰 로컬 서버 주소") }, singleLine = true)
                    OutlinedTextField(translationModel, { translationModel = it }, Modifier.fillMaxWidth(), enabled = editable, label = { Text("로컬 모델 이름") }, singleLine = true)
                    OutlinedTextField(localKey, { localKey = it }, Modifier.fillMaxWidth(), enabled = editable, label = { Text("로컬 API 키 (선택)") }, singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                    ToolOutlinedButton(onClick = {
                        model.saveConfig(mapOf("offlineTranslationUrl" to address, "offlineTranslationModel" to translationModel, "offlineTranslationKey" to localKey))
                        model.attempt {
                            check(address.trim() == model.config.optString("offlineTranslationUrl") &&
                                translationModel.trim() == model.config.optString("offlineTranslationModel") &&
                                localKey.trim() == model.config.optString("offlineTranslationKey")) { "로컬 번역 설정 저장 실패" }
                            model.service().translator.offline.prepare(model.config)
                        }
                    }, enabled = editable && translationModel.isNotBlank()) { Text("로컬 모델 연결 시험") }
                    Note("127.0.0.1의 llama.cpp 호환 서버를 사용합니다. 서버의 외부 전송 여부를 확인하세요.")
                } else if (engine == "cloud") Note("설정된 ASR·AI 서비스에 발화가 전달되고 비용이 발생할 수 있습니다.")
                else Note("한국어·영어 양방향 내장 번역 · 별도 서버 없음")
            } else Note("설정된 로컬 음성 인식 모델로 원문을 표시합니다.")
            ToolOutlinedButton(onClick = voiceSettings, enabled = editable) { Text("음성 인식 설정") }
            if (prep != null || mt.preparing) {
                Note(if (mt.language == prep || mt.preparing) mt.detail else "시작하면 내장 번역 모델 자동 준비")
                if (mt.preparing) {
                    if (mt.total > 0) LinearProgressIndicator(progress = { (mt.received.toDouble() / mt.total).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                 }
            }

        } }
        if (!active) item(key = "caption-idle-preview") { GlassesOutputPreview(s.glasses) }
        item(key = "caption-conditions") { Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("이용 조건", style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Note("내장 자막과 번역은 음성·전사를 저장하거나 외부로 전송하지 않습니다. 주변 참여자의 동의와 장소 보안 규칙을 확인하세요.")
            Note("재생음은 선택한 방식의 사용자 승인 후에만 수집합니다. 통화·보호 콘텐츠·캡처 제한 앱은 지원하지 않을 수 있고, 화면 공유 방식은 종료 후 다시 승인해야 하며, Shizuku 방식은 서비스 및 권한이 계속 유효한지 확인합니다.")
            Note("내장 번역: Mozilla Translations / Bergamot 및 공개 Android 구현 기반, 모델 MPL-2.0. 자동 한국어 모드의 번역 오류는 상태에 표시합니다.")
        } }
    }
        // Session control stays outside the scroll area. Diagnostics and
        // the HUD preview can scroll without hiding stop or cancellation.
        if (active || mt.preparing) Surface(color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (active) {
                        ToolButton(onClick = { model.attempt { model.service().stopRealtimeCaption() } },
                            enabled = s.captionStopEnabled, modifier = Modifier.fillMaxWidth()) {
                            Text(s.captionStopLabel)
                        }
                    } else if (mt.preparing) {
                        Note("번역 모델 준비 중 · 자막은 아직 시작되지 않았습니다.")
                        ToolOutlinedButton(onClick = { pending = null; model.attempt { model.service().cancelMediaTranslationPreparation() } },
                            enabled = mt.phase != LocalMediaTranslationPhase.CANCELLING,
                            modifier = Modifier.fillMaxWidth()) { Text("시작 취소") }
                    }
                }
            }
        }
    }
    confirm?.let { item ->
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text("실시간 자막을 시작할까요?") },
            text = { Text(when (item) {
                is RealtimeCaptionRequest.Media -> "Android 승인 후 휴대폰 재생음을 수집합니다. 보호 콘텐츠는 캡처하지 못할 수 있습니다."
                RealtimeCaptionRequest.AmbientKorean -> "안경 마이크와 내장 자동 언어 감지·한국어 번역을 사용합니다. 참여자의 동의와 보안 규칙을 확인하세요."
                is RealtimeCaptionRequest.AmbientTranslation -> if (item.bundled) "안경 마이크와 내장 번역을 사용합니다. 참여자의 동의와 보안 규칙을 확인하세요."
                    else if (item.local) "안경 마이크와 휴대폰 로컬 모델 서버를 사용합니다. 서버의 외부 전송 여부와 참여자 동의를 확인하세요."
                    else "발화가 설정된 외부 음성·AI 서비스로 전달되고 비용이 발생할 수 있습니다. 참여자 동의와 이용량을 확인하세요."
                else -> "안경 마이크로 들은 원문을 로컬에서 인식합니다. 참여자의 동의와 보안 규칙을 확인하세요."
            }) },
            confirmButton = { TextButton(onClick = { confirm = null; prepareAndBegin(item) },
                enabled = !active && linked && problem == null && item == request) { Text("동의하고 시작") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("취소") } })
    }
}

/** Draft signal path only; no signal or output is asserted to be live. */
@Composable
private fun CaptionSignal(title: String, value: String, glyph: OpticalCommand, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.clip(OpticalControlShape).background(colors.surfaceContainerHigh)
        .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OpticalCommandGlyph(glyph, colors.primary, Modifier.size(24.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                androidx.compose.ui.text.buildAnnotatedString {
                    withStyle(androidx.compose.ui.text.SpanStyle(color = colors.onSurfaceVariant,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Normal)) { append("$title: ") }
                    append(value)
                },
                style = MaterialTheme.typography.titleSmall,
            )
        }
    }
}

/** The full label is one semantic, keyboard- and touch-operable choice. */
@Composable
private fun CaptionRadioRow(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = MaterialTheme.shapes.small
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(shape)
            .background(if (selected) colors.surfaceContainerHigh else Color.Transparent)
            .then(if (focused) Modifier.border(2.dp, colors.primary, shape) else Modifier)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton,
                interactionSource = interaction, indication = LocalIndication.current, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(label, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun CaptionCheckboxRow(label: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    OpticalCheckRow(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange) {
        Text(label)
    }
}
