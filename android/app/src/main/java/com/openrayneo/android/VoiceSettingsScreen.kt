// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.launch
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun VoiceSettingsScreen(model: AppModel, actions: UiActions, initialCategory: Int = 1,
                                 focusRequest: Int = 0, onCategoryChanged: (Int) -> Unit = {}, openPersonalization: () -> Unit) {
    val drafts = model.formDrafts
    // A setting page owns only its displayed keys. Other page drafts stay in
    // the shared ViewModel and are not applied without an explicit save there.
    val voiceKeysByCategory = mapOf(
        0 to listOf("asrEngine", SpeechEnginePolicy.NATIVE_ENGINE_KEY, SpeechEnginePolicy.NATIVE_VOCABULARY_KEY,
            "geminiKey", "asrLanguage", "nativeDualCaptions", "nativeSeparateChannels", "nativeMultiClassic", "asrKeepLoaded"),
        1 to listOf("phoneSpeechLanguage", "answerLanguage", "ttsRate", "ttsPitch", "ttsOutput"),
        2 to listOf("nativeAutoAnswer"),
        3 to listOf("audioChannel", "speakerThreshold", "audioRetention", "glassesVoiceGate",
            "selfVoiceMarginDb", "selfVoiceFloorDb", "selfVoiceHoldMs", "bargeInLevelDb", "bargeInMinMs"),
        4 to listOf("memorySuggestOnSend", "memorySuggestionDays", "memorySuggestionLimit"),
        5 to listOf("memoryPrompt", "memoryAutoSummary", "modelUrl", "modelName", "modelKey"),
        6 to listOf("voiceAlwaysOnStart", "fastRealtimeHints", ReplyCoachPolicy.KEY, ReplyCoachPolicy.SCENE_KEY, ReplyCoachPolicy.COUNT_KEY),
        7 to listOf("answerClearSeconds", CaptionDisplayTimeout.KEY, "answerMaxChars")
    )
    val vocabularyKey = SpeechEnginePolicy.NATIVE_VOCABULARY_KEY
    val vocabularyDraft = drafts[vocabularyKey].orEmpty()
    val vocabularyValidation = remember(vocabularyDraft) {
        runCatching { SpeechEnginePolicy.parseNativeVocabulary(vocabularyDraft) }
    }
    val vocabularyError = vocabularyValidation.exceptionOrNull()?.let {
        if (vocabularyDraft.length > 1500) "1500자 이내로 줄여 주세요. 입력한 내용은 유지했습니다."
        else it.message ?: "한글 용어의 형식을 확인하세요."
    }
    val changedVocabularyError = vocabularyError?.takeIf { vocabularyDraft != model.config.optString(vocabularyKey) }
    var error by remember { mutableStateOf<String?>(null) }
    var category by rememberSaveable { mutableIntStateOf(initialCategory) }
    LaunchedEffect(category) { onCategoryChanged(category) }
    var showStorage by rememberSaveable { mutableStateOf(false) }
    var showExamples by rememberSaveable { mutableStateOf(false) }
    var showCalibration by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val jumpScope = rememberCoroutineScope()
    var appliedFocusRequest by rememberSaveable { mutableIntStateOf(focusRequest) }
    LaunchedEffect(focusRequest) {
        if (focusRequest != 0 && focusRequest != appliedFocusRequest) {
            category = initialCategory
            appliedFocusRequest = focusRequest
            scroll.scrollTo(0)
        }
    }
    Column(Modifier.fillMaxSize().imePadding()) {
      Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (category == 1) {
        SectionLabel("휴대폰 음성 질문 언어")
        val phoneLanguage = KoreanLanguage.phoneInput(drafts["phoneSpeechLanguage"].orEmpty())
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            KoreanLanguage.phoneInputOptions.forEach { (code, label) ->
                OpticalRadioRow(selected = phoneLanguage == code, onClick = { drafts["phoneSpeechLanguage"] = code }, label = label)
            }
        }
        UiDetails("휴대폰 음성 인식 방식", "휴대폰 마이크 언어 · 오프라인 인식")
        SectionLabel("AI 기본 답변 언어")
        val answerLanguage = KoreanLanguage.answerLanguage(drafts["answerLanguage"].orEmpty())
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            KoreanLanguage.answerOptions.forEach { (code, label) ->
                OpticalRadioRow(selected = answerLanguage == code, onClick = { drafts["answerLanguage"] = code }, label = label)
            }
        }
        UiDetails("답변 언어 적용 범위", "기본은 한국어입니다. 일반 AI 답변과 한국어 호출 질문, PC 작업 응답에 적용할 언어를 선택합니다. 사용자가 명시한 번역·다른 언어 요청은 우선합니다. 기록 원문 및 별도 요약 설정은 변경하지 않습니다.")
        TextButton(onClick = { drafts["answerLanguage"] = KoreanLanguage.DEFAULT_LOCALE; drafts["phoneSpeechLanguage"] = KoreanLanguage.DEFAULT_LOCALE }) { Text("기본 한국어로 복원") }
        SectionLabel("한국어 음성 재생")
        Note("기본: 무음 HUD · 직접 재생 시 적용")
        val output = drafts["ttsOutput"].orEmpty().let { if (it == "media") "media" else "headphones" }
        Text("음성 재생 출력 경로")
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            listOf("headphones" to "이어폰 경로 확인 후 재생 (기본)", "media" to "휴대폰 미디어 출력 허용").forEach { (code, label) ->
                OpticalRadioRow(selected = output == code, onClick = { drafts["ttsOutput"] = code }, label = label)
            }
        }
        Note("완전한 무음이 필요하면 HUD만 사용하세요.")
        UiDetails("출력 경로 제한", "이어폰 기본 모드는 미디어 경로를 확인하고 변경 시 재생을 중지합니다. Bluetooth 스피커도 이어폰과 같은 A2DP 유형일 수 있고 경로 전환 순간의 소리를 완전히 차단한다고 보장할 수 없습니다.")
        val rate = drafts["ttsRate"]?.toFloatOrNull()?.takeIf { it.isFinite() && it in 0.75f..1.5f } ?: 1f
        val pitch = drafts["ttsPitch"]?.toFloatOrNull()?.takeIf { it.isFinite() && it in 0.75f..1.25f } ?: 1f
        Text("말하기 속도 · " + String.format(java.util.Locale.KOREA, "%.2f배", rate))
        Slider(value = rate, onValueChange = { drafts["ttsRate"] = it.toString() }, valueRange = 0.75f..1.5f, steps = 14)
        Text("목소리 높이 · " + String.format(java.util.Locale.KOREA, "%.2f배", pitch))
        Slider(value = pitch, onValueChange = { drafts["ttsPitch"] = it.toString() }, valueRange = 0.75f..1.25f, steps = 9)
        TextButton(onClick = { drafts["ttsRate"] = "1.0"; drafts["ttsPitch"] = "1.0"; drafts["ttsOutput"] = "headphones" }) { Text("음성 기본값 복원") }
        }
        if (category == 0) {
        SectionLabel("안경 음성 인식 모델")
        val engine = SpeechRounds.engine(JSONObject().put("asrEngine", drafts["asrEngine"].orEmpty()))
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            SpeechEnginePolicy.options().forEach { (key, label) ->
                OpticalRadioRow(selected = engine == key, onClick = { drafts["asrEngine"] = key }, label = label)
            }
        }
        UiDetails("모델 선택 도움말", "기본은 기기 내장 한국어 Zipformer입니다. 72M·174M은 같은 한국어 음성으로 비교할 수 있는 실험용 내장 모델이며 안경 마이크의 인식 정확도는 아직 검증되지 않았습니다. 선택한 모델만 준비하세요. 두 실험 모델로 한·영 통역을 사용할 때는 별도 내장 Nemotron이 필요합니다. 한국어·영어 혼합은 Nemotron, 일본어·중국어는 Gemini 실시간 전사(무료 키) 또는 Nemotron을 사용합니다. 내장 모델은 자동 준비되며 클라우드로 자동 전환하지 않습니다. SenseVoice는 중국계라 기본 경로에서 빠져 있고 직접 고를 때만 씁니다.")
        SpeechEnginePolicy.replaced(drafts["asrEngine"].orEmpty())?.let {
            Note("저장된 음성 엔진 '$it'은(는) 더 이상 실행되지 않습니다. 중국 클라우드로 음성을 보내던 경로를 없앴기 때문에 기기 내장 한국어 엔진으로 바뀝니다. 저장을 누르면 설정도 정리됩니다.")
        }
        val context = LocalContext.current
        SpeechRounds.model(JSONObject().put("asrEngine", engine))?.let { local ->
            var access by remember { mutableStateOf(android.os.Environment.isExternalStorageManager()) }
            var recheck by remember { mutableIntStateOf(0) }
            val installed = remember(local, local.downloading, access, recheck) { local.installed(context) }
            OpticalHeroPanel {
                Text("선택한 음성 모델", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(local.title, style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { heading() })
                when {
                    local.downloading -> OpticalStateLine("모델 내려받는 중", OpticalStatusTone.WAITING)
                    installed -> OpticalStateLine("모델 파일 준비됨", OpticalStatusTone.READY)
                    else -> OpticalStateLine("모델 파일 준비 필요", OpticalStatusTone.ACTION)
                }
                if (installed) Text(when {
                    local.bundled(context) -> "설치 APK 내장 · 다운로드 불필요"
                    local.shared(context) -> "공용 폴더 사용"
                    else -> "앱 내부 저장소"
                }, style = MaterialTheme.typography.bodyMedium)
                else ToolButton(onClick = { local.download(context.applicationContext) }, enabled = !local.downloading, modifier = Modifier.fillMaxWidth()) {
                    Text(if (local.downloading) "${(local.progress * 100).toInt()}% 진행 중…"
                        else "${local.title} 모델 내려받기 (${local.size}, Wi-Fi 권장" + if (access) ", 공용 폴더에 저장)" else ")")
                }
                if (local.downloading) LinearProgressIndicator(progress = { local.progress }, modifier = Modifier.fillMaxWidth())
                local.message?.takeIf { !local.downloading }?.let { Note(it) }
            }
            // Internal/bundled models remain the ordinary path; broad access is optional.
            if (!local.bundled(context)) {
            ToolOutlinedButton(onClick = { showStorage = !showStorage }, modifier = Modifier.fillMaxWidth()) {
                Text(if (showStorage) "모델 파일 및 백업 접기" else "모델 파일 및 백업 · 고급")
            }
            if (showStorage) {
            val movable = remember(local, local.downloading, access, recheck) { local.movable(context) }
            if (movable) ToolOutlinedButton(onClick = { local.moveToShared(context.applicationContext) }, enabled = !local.downloading, modifier = Modifier.fillMaxWidth()) {
                Text("앱 내부 모델을 공용 폴더로 옮기기 (백업용)")
            }
            Note("모델 폴더: 휴대폰 저장소의 ${LocalModels.SHARED_ROOT}/${local.sharedName}/ (공식 압축 파일을 풀면 같은 폴더명). 필요한 파일: ${local.fileNames.joinToString(", ")}. " +
                "모든 파일 접근을 허용하면 내려받기도 이 폴더에 저장되어, 앱을 지웠다 깔아도 남고 PC로 복사해 백업할 수 있습니다.")
            if (!access) ToolOutlinedButton(onClick = {
                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    android.net.Uri.parse("package:" + context.packageName)))
            }, modifier = Modifier.fillMaxWidth()) { Text("공용 모델 폴더 사용 허용 (모든 파일 접근)") }
            else if (!installed) ToolOutlinedButton(onClick = { recheck++ }, modifier = Modifier.fillMaxWidth()) { Text("복사한 폴더 다시 확인") }
            }
            if (!access) LaunchedEffect(Unit) {
                // Pick up the permission when the user returns from system settings.
                while (true) { kotlinx.coroutines.delay(1000); if (android.os.Environment.isExternalStorageManager()) { access = true; break } }
            }
            }
        }
        val keepLoaded = drafts["asrKeepLoaded"] != "false"
        OpticalCheckRow(checked = keepLoaded, onCheckedChange = { drafts["asrKeepLoaded"] = it.toString() }) {
            Text("기기 내장 ASR 모델을 항상 메모리에 유지")
        }
        UiDetails("메모리 사용량", "켜면 고른 기기 내장 모델을 미리 올려 두어 깨울 때 불러오기 지연(Nemotron은 수 초)이 없습니다. 휴대폰 메모리를 계속 차지합니다(Nemotron 약 700MB, SenseVoice 약 250MB). 끄면 1분 동안 쓰지 않을 때 내립니다.")
        if (engine == SpeechEnginePolicy.GEMINI) {
            SectionLabel("Gemini 실시간 음성 인식 (선택)")
            Note("온라인 · 음성 Google 전송 · 무료 API 키 필요")
            VoiceField(model, "geminiKey", "Gemini API Key", secret = true)
        }
        val asrLanguages = drafts["asrLanguage"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        fun toggleLanguage(code: String, on: Boolean) {
            val selected = if (on) asrLanguages + code else asrLanguages - code
            drafts["asrLanguage"] = listOf("ko", "en").filter { it in selected }.joinToString(",")
        }
        if (SpeechEnginePolicy.koreanOnly(engine)) Text("인식 언어 · 한국어 고정")
        else {
            Text("인식 언어 힌트")
            OpticalCheckRow(checked = "ko" in asrLanguages, onCheckedChange = { toggleLanguage("ko", it) }) { Text("한국어") }
            OpticalCheckRow(checked = "en" in asrLanguages, onCheckedChange = { toggleLanguage("en", it) }) { Text("영어") }
            if (asrLanguages.isEmpty()) Note("언어 자동 감지")
        }
        SectionLabel("안경 기본 AI 호출 전용 음성 모델")
        val nativeKey = SpeechEnginePolicy.NATIVE_ENGINE_KEY
        val nativeEngine = SpeechEnginePolicy.nativeOverride(drafts[nativeKey].orEmpty())
        val savedNative = SpeechEnginePolicy.nativeOverride(model.config.optString(nativeKey))
        val savedEngine = savedNative ?: SpeechRounds.engine(model.config)
        Text("저장된 호출 모델 · " + SpeechEnginePolicy.options().first { it.first == savedEngine }.second)
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            OpticalRadioRow(selected = nativeEngine == null, onClick = { drafts[nativeKey] = "" }, label = "공통 음성 모델 사용")
            SpeechEnginePolicy.options().filter { it.first in SpeechEnginePolicy.nativeOverrides }.forEach { (key, label) ->
                OpticalRadioRow(selected = nativeEngine == key, onClick = { drafts[nativeKey] = key }, label = label)
            }
        }
        nativeEngine?.let { choice ->
            val local = checkNotNull(SpeechRounds.model(JSONObject().put("asrEngine", choice)))
            val installed = remember(local, local.downloading, local.message) { local.installed(context) }
            if (installed) Text("호출용 모델 준비됨 · 한국어 고정")
            else ToolButton(onClick = { local.download(context.applicationContext) }, enabled = !local.downloading,
                modifier = Modifier.fillMaxWidth()) {
                Text(if (local.downloading) "${(local.progress * 100).toInt()}% 진행 중…" else "호출용 모델 내려받기 (${local.size}, Wi-Fi 권장)")
            }
            local.message?.takeIf { !local.downloading }?.let { Note(it) }
        }
        UiDetails("호출 모델 적용 범위", "저장 후 새 안경 기본 AI 대화 세션부터 적용됩니다. 한국어 모델 비교용이며 자막·종일 기록·휴대폰 음성 입력은 변경하지 않습니다. 전용 모델이 준비되지 않으면 호출을 시작하지 않으며 다른 모델이나 클라우드로 자동 전환하지 않습니다. 항상 메모리에 유지 및 자동 응답을 켠 경우 준비된 호출용 모델을 우선 유지하고 다른 기능은 공통 모델을 필요할 때 불러옵니다. 72M·174M의 실제 안경 정확도는 아직 검증되지 않았습니다.")
        if (nativeEngine?.let(SpeechEnginePolicy::experimentalKorean) == true || changedVocabularyError != null) {
            SectionLabel("고유명사·전문용어 인식 강화 (실험)")
            val count = vocabularyValidation.getOrNull()?.size
            OutlinedTextField(vocabularyDraft, {
                if (error == changedVocabularyError) error = null
                drafts[vocabularyKey] = it
            },
                modifier = Modifier.fillMaxWidth(), label = { Text("강화할 한글 용어 (한 줄에 하나)") },
                placeholder = { Text("상호명, 지명, 업무 용어") }, minLines = 2, maxLines = 6,
                shape = OpticalControlShape, isError = vocabularyError != null,
                supportingText = { Text(vocabularyError ?: "한글 2~24음절 · 최대 24개 · 1500자 이내") },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                ))
            if (count != null) Text(if (count == 0) "꺼짐 · 입력 후 저장하면 사용" else "$count/24개 · 새 AI 대화에 적용")
            UiDetails("인식 강화 적용 범위", "직접 입력한 용어만 72M·174M의 새 안경 기본 AI 대화에서 약하게 우선합니다. 모델 토큰에 없는 용어는 적용하지 않습니다. 자막·기록·휴대폰 입력은 그대로이며 등록한 용어는 음성 인식기로만 전달됩니다. 비워 저장하면 끌 수 있습니다. 실제 정확도는 아직 검증 전입니다.")
        }
        SectionLabel("안경 순정 자막")
        val dualCaptions = drafts["nativeDualCaptions"] == "true"
        OpticalCheckRow(checked = dualCaptions, onCheckedChange = { drafts["nativeDualCaptions"] = it.toString() }) {
            Text("한·영 이중 자막 자동 전환 (실험)")
        }
        UiDetails("이중 자막 상세", "다음 안경 자막 시작부터 적용됩니다. 설치된 로컬 음성 모델로만 동작하며, 번역 모델 준비 중에는 원문을 표시합니다. 준비된 로컬 인식 모델이 없으면 기존 자막 모드를 유지합니다. 별도 음성 전송이나 자동 다운로드는 하지 않습니다.")
        OpticalCheckRow(checked = drafts["nativeSeparateChannels"] == "true",
            onCheckedChange = { drafts["nativeSeparateChannels"] = it.toString() }) {
            Text("안경 마이크 채널별 인식 (실험)")
        }
        if (drafts["nativeSeparateChannels"] == "true") {
            OpticalCheckRow(checked = drafts["nativeMultiClassic"] == "true",
                onCheckedChange = { drafts["nativeMultiClassic"] = it.toString() }) {
                Text("다화자 번역: 순정 classic 레이아웃 (실험)")
            }
            UiDetails("번역 레이아웃", "기본은 원문·번역 동시 표시입니다. 선택하면 지원이 확인된 실험용 펌웨어 1.0.7.15의 다음 내장 통역 세션에만 순정 multi_classic 레이아웃을 요청합니다. 자동 한·영 이중 자막, 모노 및 다른 버전에는 적용하지 않습니다. 실제 안경에서의 표시 형태는 검증 전입니다.")
        }
        UiDetails("채널별 인식 상세", "다음 순정 자막·번역 세션부터 기기 내장 ASR에서만 적용합니다. 실제 스테레오 음성이 들어오면 두 채널을 각각 인식하고 현재 표시 문장에 채널 번호를 붙입니다. 모노 입력은 기존 단일 인식을 유지합니다. 펌웨어 1.0.7.15의 일반 전사와 내장 한영 통역에서 실험적으로 순정 다화자 레이아웃을 시도합니다. 다른 버전과 온라인 번역은 기존 화면을 유지합니다. 내장 통역은 발화별 원문과 번역문을 유지하지만 처리량 한도를 넘으면 일부 표시가 생략될 수 있습니다. 실제 안경 화면 적용은 검증되지 않았습니다. 채널별 확정 발화의 음성 구간을 내장 화자 분석기로 분석해 익명 추정 화자(A/B 등)를 표시합니다. 최대 20초 PCM 창과 세션 내 음성 특징을 메모리에만 유지하며 등록된 목소리나 기록에는 접근하지 않습니다. 모델이 바쁘거나 불확실하면 기존 채널 표시를 유지합니다. 순정 다화자 화면은 역할 라벨만 사용하며, 재연결 후 화자 이름은 바뀔 수 있습니다. 인식 부하가 증가할 수 있고 추가 클라우드 인식 연결은 하지 않습니다.")
        }
        if (category == 2) {
        SectionLabel("기본 AI 호출")
        val auto = drafts["nativeAutoAnswer"] == "true"
        OpticalCheckRow(checked = auto, onCheckedChange = { drafts["nativeAutoAnswer"] = it.toString() }) { Text("음성 깨우기로 깨우면 자동 응답") }
        ToolOutlinedButton(onClick = { showExamples = !showExamples }, modifier = Modifier.fillMaxWidth()) {
            Text(if (showExamples) "음성 명령 예시 접기" else "지원 음성 명령 및 동작 예시")
        }
        if (showExamples) {
        UiDetails("기본 호출 지원 범위", "기본 음성 깨우기에서 한국어 안경 배터리·밝기·화면 높이/거리·자동 절전 명령은 기기에서 바로 처리합니다. 다른 질문은 자연어 그대로 AI에 전달합니다. 연결된 Agent에서 실제 조회·작업이 필요한 명시적 요청만 도구 경로로 넘기며, 쓰기 작업에는 기존 승인 절차가 적용됩니다. 별도 호출 접두어는 필요하지 않습니다.")
        UiDetails("타이머·스톱워치 명령 예시", "휴대폰 기반 타이머·스톱워치: 안경 타이머 5분 시작해줘 / 안경 타이머 남은 시간 알려줘 / 안경 타이머 취소해줘 / 안경 스톱워치 시작해줘 / 안경 스톱워치 시간 알려줘 / 안경 스톱워치 중지해줘 / 안경 스톱워치 초기화해줘. 숫자와 시간·분·초 단위의 전사를 지원합니다.")
        Note("안경 내장 기능이 아니라 연결 서비스의 타이머 1개와 스톱워치입니다. 타이머 완료는 휴대폰 알림과 연결 중인 안경 알림으로 요청합니다. 절전 중 알림은 늦어질 수 있고 서비스 종료·수동 연결 해제·기기 변경 시 초기화됩니다. 중요 안전 알람으로 사용하지 마세요. 스톱워치 재시작은 이전 측정값에 이어서 계산합니다.")
        UiDetails("화면·절전 명령 예시", "예: 안경 자동 밝기 상태 알려줘 / 안경 화면 높이를 5단계로 설정해줘 / 안경 화면 거리 3단계로 맞춰줘 / 안경 자동 절전 시간을 60초로 설정해줘. 높이 1~6, 거리 1~3, 절전 5·10·15·25·40·60·120초. 자동 화면 밝기는 조회만 지원합니다.")
        UiDetails("배터리·밝기 명령 예시", "예: 안경 배터리 얼마야 / 안경 밝기 몇 단계야 / 안경 밝기 올려줘 / 안경 밝기 내려줘 / 안경 밝기 7단계로 설정해줘. 밝기는 한 단계씩 또는 1~17단계로 조절하며, 안경의 재조회 결과를 확인합니다.")
        Note("종일 기록의 현재 발화는 도구 없는 짧은 선제 힌트로만 처리합니다. 필요할 때만 표시하며 오래된 힌트는 폐기합니다. 기억 조회·실시간 검색·작업이 필요하면 기본 음성 깨우기 후 원하는 내용을 직접 말하세요. 연결된 Agent의 도구 지원 여부와 기존 승인 절차가 적용됩니다. 힌트 추론은 연결한 DSH Go 모델을 사용합니다.")
        }
        }
        if (category == 6) {
        SectionLabel("앱 집중 모드 · 알림")
        val controlsReady = model.state.available && model.state.glasses.link.phase == LinkPhase.FULL && !model.state.glasses.disconnecting
        OpticalHeroPanel {
        OpticalStateLine(
            if (controlsReady) "즉시 적용 가능한 제어" else "안경 연결 후 제어 가능",
            if (controlsReady) OpticalStatusTone.READY else OpticalStatusTone.WAITING
        )
        OpticalSwitchRow(checked = model.state.focusMode, enabled = controlsReady, onCheckedChange = { enabled ->
            model.attempt { model.service().applyFocusCommand(if (enabled) FocusPolicy.Command.FOCUS_ON else FocusPolicy.Command.FOCUS_OFF) }
        }) {
            Text("집중 모드")
        }
        OpticalSwitchRow(checked = model.state.appNotificationsEnabled, enabled = controlsReady, onCheckedChange = { enabled ->
            model.attempt { model.service().applyFocusCommand(if (enabled) FocusPolicy.Command.NOTIFICATIONS_ON else FocusPolicy.Command.NOTIFICATIONS_OFF) }
        }) {
            Text("OpenRayneo 안경 알림 전송")
        }
        Note("자동 힌트와 일반 알림을 제한합니다. 기록과 직접 요청한 답변은 유지됩니다.")
        }
        UiDetails("집중 모드·알림 상세", "안경 집중 모드 켜줘 / 안경 집중 모드 꺼줘 / 안경 집중 모드 상태 알려줘 / 안경 알림 꺼줘 / 안경 알림 켜줘 / 안경 알림 상태 알려줘. 변경은 즉시 적용됩니다. 집중 모드는 새 종일 AI 힌트와 일반 앱 알림을 막고, 이미 대기 중인 선제 힌트를 취소합니다. 안경 알림 전송을 끄면 타이머 안경 알림도 끄지만 휴대폰 타이머 알림은 유지합니다. 직접 요청한 답변, 녹음·전사·요약, 실시간 화면, 내비게이션은 그대로입니다. 이미 전송한 알림과 다른 앱·기기 자체 알림·명시적 테스트 알림은 제어하지 않습니다. 제조사 방해 금지 설정이 아닙니다. 수동 연결 해제·새 기기 선택·서비스 종료 시 기본값으로 돌아갑니다.")
        val voiceAlwaysOnStart = drafts["voiceAlwaysOnStart"] == "true"
        OpticalCheckRow(checked = voiceAlwaysOnStart, onCheckedChange = { drafts["voiceAlwaysOnStart"] = it.toString() }) {
            Text("음성 깨우기에서 종일 기록 시작 허용")
        }
        Note("예: 안경 종일 기록 시작해줘 / 안경 종일 기록 중지해줘. 시작은 이 허용을 저장한 후 음성 대화를 90초 안에 정상 종료해야 적용됩니다. 기존 기록 마무리 후에 시작하며, 음성 명령은 착용자 인증을 보장하지 않습니다. 주변 참여자의 동의 및 장소 보안 규칙을 확인하세요. 중지 명령은 깨우기 때문에 잠시 멈춘 종일 기록의 재개를 취소합니다. 이 명령으로 시작한 기록은 재연결 자동 복구나 재부팅 후 자동 시작을 허용하지 않습니다.")
        val replyCoach = drafts[ReplyCoachPolicy.KEY] == "true"
        OpticalCheckRow(checked = replyCoach, onCheckedChange = { drafts[ReplyCoachPolicy.KEY] = it.toString() }) {
            Text("실시간 힌트 · 대화 응답 제안")
        }
        if (replyCoach) {
            val scene = ReplyCoachPolicy.scene(drafts[ReplyCoachPolicy.SCENE_KEY].orEmpty())
            val count = ReplyCoachPolicy.optionCount(drafts[ReplyCoachPolicy.COUNT_KEY].orEmpty())
            Text("대화 상황")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ReplyCoachPolicy.Scene.entries.forEach { option ->
                    FilterChip(selected = scene == option, onClick = { drafts[ReplyCoachPolicy.SCENE_KEY] = option.id },
                        label = { Text(option.label) }, shape = OpticalControlShape, modifier = Modifier.heightIn(min = 48.dp))
                }
            }
            Text("응답 초안 수")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (2..3).forEach { n ->
                    FilterChip(selected = count == n, onClick = { drafts[ReplyCoachPolicy.COUNT_KEY] = n.toString() },
                        label = { Text("${n}개") }, shape = OpticalControlShape, modifier = Modifier.heightIn(min = 48.dp))
                }
            }
            Note("선택한 AI에 기존 실시간 듣기 문맥을 보내 확인할 쟁점과 응답 초안 ${count}개를 요청합니다. 듀얼 마이크의 바깥 채널 발화가 대상이며 화자 신원은 확정하지 않습니다. 대화 참여자 동의와 장소의 보안 규칙을 확인하세요.")
        }
        UiDetails("대화 응답 제안 상세", "기존 실시간 듣기 모드에서만 일반 힌트를 대체합니다. 별도 녹음·모델·자동 실행 없이 같은 요청에서 제안하며, 완성된 카드만 표시합니다. 종일 기록·직접 깨우기·번역 및 자막 원문은 변경하지 않습니다. 새 발화나 만료 시 이전 제안을 지웁니다. 사용자가 직접 판단하여 응답하세요.")
        val fastRealtimeHints = drafts["fastRealtimeHints"] == "true"
        OpticalCheckRow(checked = fastRealtimeHints, enabled = !replyCoach, onCheckedChange = { drafts["fastRealtimeHints"] = it.toString() }) {
            Text("실시간 힌트 화면: 빠른 스트리밍 (도구 없는 답변)")
        }
        Note(if (replyCoach) "응답 제안은 완성된 카드만 표시" else if (fastRealtimeHints) "작성 중에도 표시" else "완성된 답변만 표시")
        UiDetails("실시간 힌트 상세", "실시간 힌트는 켜짐/꺼짐 모두 도구 없는 질문 경로입니다. 선택하면 작성 중에도 갱신하고, 끄면 최종 힌트만 표시합니다. 새 발화·화면 전환·만료 시 이전 요청을 중단합니다. 기억 조회·실시간 검색·업무 실행은 일반 Agent 화면 또는 직접 깨우기를 사용하세요. 이전 플러그인은 최종 답변만 표시할 수 있습니다.")
        }
        if (category == 3) {
        SectionLabel("녹음 보존 및 화자 분리")
        val voiceGate = drafts["glassesVoiceGate"] != "false"
        OpticalCheckRow(checked = voiceGate, onCheckedChange = { drafts["glassesVoiceGate"] = it.toString() }) { Text("종일 기록: 안경 음성 감지(VPU/VAD) 구간만 인식") }
        UiDetails("음성 감지 상세", "안경이 말소리로 표시한 구간만 ASR에 보내고 나머지는 무음 처리해 잡음 전사를 줄입니다. 원본 저장 모드의 오디오는 그대로입니다. 기록 화면의 감지 비율이 0%에 가깝다면 꺼 주세요.")
        ToolOutlinedButton(onClick = { showCalibration = !showCalibration }, modifier = Modifier.fillMaxWidth()) {
            Text(if (showCalibration) "음성 감도 조정 접기" else "음성 감도 및 중복 전사 조정 · 고급")
        }
        if (showCalibration) {
        SectionLabel("Hey RayNeo: 답변 중 말로 끊기 감도")
        UiDetails("대화 끊기 상세", "안경 설정의 \"대화 끊기\"가 켜져 있을 때, 답변 중 마이크 소리가 기준보다 큰 상태가 정해진 시간 이상 이어지면 바로 끊습니다(글자 인식을 기다리지 않음). 앱 로그의 \"대화 끊기 진단: 답변 중 마이크 최대 N dBFS\"로 답변 소리 크기를 보고 맞추세요.")
        GateSlider(drafts, "bargeInLevelDb", "감지 기준 소리 크기", -30f, -60f..-10f, 49, { "${it.toInt()} dBFS" },
            "말해도 안 끊기면 내리고(예: -38), 답변 소리나 잡음에 저절로 끊기면 올리세요. 진단 로그의 최대값보다 조금 높게 두면 됩니다.")
        GateSlider(drafts, "bargeInMinMs", "기준 이상이 이어져야 하는 시간", 250f, 50f..1000f, 18, { "${it.toInt()} ms" },
            "짧은 소리에 끊기면 늘리고, 끊기기까지 느리면 줄이세요.")
        SectionLabel("실시간 듣기: 채널 2에서 본인 목소리 걸러내기")
        UiDetails("중복 발화 제거 상세", "채널 1(본인 마이크)이 채널 2(바깥 마이크)보다 기준 이상 크면 본인이 말하는 것으로 보고, 그동안 채널 2를 무음 처리해 같은 말이 다른 사람 발화로 두 번 적히지 않게 합니다. 바깥 소리가 커도 두 채널이 함께 커지므로 비율로 판단합니다. 기록 화면에 무음 처리 비율이 표시되며, 다음 기록부터 적용됩니다.")
        GateSlider(drafts, "selfVoiceMarginDb", "판단 기준 (채널 1이 더 커야 하는 정도)", 6f, 0f..20f, 19, { if (it < 0.5f) "끔" else "${it.toInt()} dB" },
            "상대 말이 잘리면 올리고, 본인 말이 채널 2에 남으면 내리세요.")
        GateSlider(drafts, "selfVoiceFloorDb", "무음 판정 수준 (채널 1이 이보다 작으면 판단 안 함)", -50f, -70f..-20f, 9, { "${it.toInt()} dBFS" },
            "주변이 시끄러워 잡음에도 무음 처리되면 올리고(예: -40), 작게 말할 때 걸러지지 않으면 내리세요.")
        GateSlider(drafts, "selfVoiceHoldMs", "말이 끝난 뒤 유지 시간", 300f, 0f..1000f, 9, { "${it.toInt()} ms" },
            "본인 말 끝부분이 채널 2에 남으면 늘리고, 바로 이어지는 상대 말이 잘리면 줄이세요.")
        }
        val transcriptOnly = AudioRetentionPolicy.transcriptOnly(drafts["audioRetention"].orEmpty())
        OpticalCheckRow(checked = transcriptOnly, onCheckedChange = { drafts["audioRetention"] = if (it) "transcript_only" else "raw_audio" }) {
            Text("새 대화 기록: 원본 음성을 저장하지 않고 전사만 보존")
        }
        Note("미보존 모드는 기기 내장 ASR이 준비된 경우에만 시작합니다. 완료된 전사와 화자 특징·기억은 기존처럼 보존되며 설정한 Agent·요약 서비스에 텍스트가 전달될 수 있습니다. 휴대폰 절전 모드만으로 직접 시작한 전사를 차단하지 않습니다. 심각한 발열·배터리 부족·처리 오류로 중단되면 누락된 음성은 복구할 수 없습니다. 기존 저장 음성 및 진행 중 기록은 변경하지 않습니다. 번역·목소리 등록에는 별도 처리 경로가 적용됩니다.")
        UiDetails("백그라운드 음성", "백그라운드 음성은 안경 연결 포그라운드 서비스를 사용합니다.")
        SectionLabel("채널 및 식별 판단")
        UiDetails("화자 구분 상세", "일반 2채널 동시 처리: 채널 1은 기본 본인, 채널 2는 별도 식별. 종일 기록과 기타 모노 오디오는 전체 화자 식별. 이 옵션은 직접 등록에만 쓰이며 기록 정책은 바뀌지 않습니다.")
        VoiceField(model, "audioChannel", "등록 진단 채널: 0/1 채널 1, 2 채널 2", "0")
        VoiceField(model, "speakerThreshold", "목소리 매칭 임계값 (내 목소리로 보정 필요)", "0.7")
        }
        if (category == 7) {
            SectionLabel("안경 답변 표시")
            HudNumberField(model, "answerClearSeconds", "힌트 답변 유지 시간 (초)",
                "0초: 화면 유지 · 기본 0초")
            HudNumberField(model, "answerMaxChars", "안경 답변 최대 글자 수",
                "0자: 제한 없음 · 기본 ${DEFAULT_ANSWER_MAX_CHARS}자")
            UiDetails("답변 길이 조정", "답변이 안경 화면 아래로 잘리면 숫자를 줄이세요. Agent에게 이 길이 안에서 답하도록 요청합니다.")
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SectionLabel("자막·통역 표시 · 실험")
            Note("펌웨어 1.0.7.15의 채널 분리 자막·통역 전용. 실제 안경 적용은 미확인입니다.")
            HudNumberField(model, CaptionDisplayTimeout.KEY, "자막 지우기 지연 (초)",
                "0초: 전송 안 함 · 기존 타이머는 해제되지 않음 · 기본 0초")
            UiDetails("자막 자동 지우기 적용 범위", "네이티브 스테레오(채널 분리) 자막·통역 경로에서 새 표시 내용이 나갈 때 다음 세션·다음 자막부터 안경에 지연값을 한 번 전달합니다. 기본 단일 채널·폰 재생 자막과 다른 펌웨어에서는 전송하지 않습니다.")
        }
        if (category == 4) {
        SectionLabel("기억 추천 및 개인화")
        OpticalCheckRow(checked = drafts["memorySuggestOnSend"] == "true", onCheckedChange = { drafts["memorySuggestOnSend"] = it.toString() }) {
            Text("질문 작성 중 관련 기록 자동 추천")
        }
        Note("기본 켜짐. 작성 중 휴대폰 내부 검색으로 관련 기록이 있을 때만 추천 버튼을 표시합니다. 일반 전송은 방해하지 않으며, 선택·동의하지 않은 기록은 AI에 보내지 않습니다.")
        Text("추천할 기록 기간")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AutomaticMemoryPolicy.days.forEach { n ->
                FilterChip(drafts["memorySuggestionDays"] == n.toString(), { drafts["memorySuggestionDays"] = n.toString() },
                    label = { Text("${n}일") }, shape = OpticalControlShape, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        Text("최대 추천 개수")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AutomaticMemoryPolicy.limits.forEach { n ->
                FilterChip(drafts["memorySuggestionLimit"] == n.toString(), { drafts["memorySuggestionLimit"] = n.toString() },
                    label = { Text("${n}개") }, shape = OpticalControlShape, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        TextButton(onClick = { drafts["memorySuggestOnSend"] = "true"; drafts["memorySuggestionDays"] = "30"; drafts["memorySuggestionLimit"] = "3" }) { Text("기억 추천 기본값 복원") }
        ToolOutlinedButton(onClick = openPersonalization, modifier = Modifier.fillMaxWidth()) {
            Text("나에 대해 · 개인화 정보 관리")
        }
        Note("개인화 정보와 자동 참조는 별도 화면에서 저장합니다. 이 화면의 음성·기억 편집값은 그대로 유지됩니다.")
        }
        if (category == 5) {
        SectionLabel("기록 요약 모델")
        val autoMemory = SummaryDispatchPolicy.autoEnabled(drafts["memoryAutoSummary"].orEmpty())
        OpticalCheckRow(checked = autoMemory, onCheckedChange = { drafts["memoryAutoSummary"] = it.toString() }) { Text("롤링·하루 마감·기록 종료 요약 자동 생성") }
        Note("끄고 음성 설정을 저장하면 새 자동 요약 요청을 보내지 않습니다. 수동 요약은 가능하며 이미 전송된 요청은 취소되지 않을 수 있습니다. ASR·Agent 전송 설정과는 별개입니다.")
        if (model.aiLegacy) {
            VoiceField(model, "modelUrl", "기존 요약 모델 서비스 주소")
            VoiceField(model, "modelName", "기존 요약 모델 이름")
            VoiceField(model, "modelKey", "기존 요약 모델 API Key", secret = true)
        } else Note("요약 모델: " + AiModelSelection.label(model.config) + " · 설정의 모델 선택에서 변경")
        StructuredVoicePrompt(model, "memoryPrompt", "기억 귀속 및 정리", ConversationPrompts.memory)
        Note("실시간 자막의 한영 번역도 이 모델과 위에서 고른 ASR 엔진을 사용합니다.")
        Note("이 모델은 앱 내 기록 요약에 사용됩니다. 원문, 화자, 서술 대상은 따로 저장됩니다.")
        }
      }
      HorizontalDivider()
      Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        error?.let { OpticalStateLine(it, OpticalStatusTone.ERROR, Modifier.fillMaxWidth()) }
        Text("이 설정 영역의 변경값만 저장합니다. 다른 영역의 초안은 유지됩니다.", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        ToolButton(onClick = {
            val invalid = listOf("speakerThreshold")
                .firstOrNull { key -> val value = drafts[key].orEmpty(); value.isNotBlank() && value.toDoubleOrNull()?.let { it.isFinite() && it in 0.0..1.0 } != true }
            // Validate only the keys owned by this visible setting page.
            val problem = when {
                category == 0 && changedVocabularyError != null -> 0 to changedVocabularyError
                category == 3 && invalid != null -> 3 to "$invalid 값은 0~1 사이여야 함"
                category == 3 && drafts["audioChannel"].orEmpty().isNotBlank() && drafts["audioChannel"]?.toIntOrNull() !in 0..2 -> 3 to "채널은 0, 1, 2 중 하나여야 함"
                category == 7 && drafts["answerMaxChars"].orEmpty().isNotBlank() && drafts["answerMaxChars"]?.toIntOrNull() !in 0..1000 -> 7 to "답변 최대 글자 수는 0~1000이어야 함"
                category == 3 && drafts["selfVoiceMarginDb"].orEmpty().isNotBlank() && drafts["selfVoiceMarginDb"]?.toDoubleOrNull()?.let { it in 0.0..30.0 } != true -> 3 to "본인 목소리 판단 기준은 0~30 dB여야 함"
                category == 7 && drafts["answerClearSeconds"].orEmpty().isNotBlank() && drafts["answerClearSeconds"]?.toIntOrNull() !in 0..3600 -> 7 to "화면 지우기 지연은 0~3600초여야 함"
                category == 7 && drafts[CaptionDisplayTimeout.KEY].orEmpty().isNotBlank() && drafts[CaptionDisplayTimeout.KEY]?.toIntOrNull() !in 0..CaptionDisplayTimeout.MAX_SECONDS -> 7 to "자막 지우기 지연은 0~3600초여야 함"
                else -> null
            }
            error = problem?.second
            if (problem == null) model.saveVoiceDrafts(voiceKeysByCategory.getValue(category))
            else {
                category = problem.first
                if (category == 3) showCalibration = true
                jumpScope.launch { scroll.scrollTo(0) }
            }
        }, modifier = Modifier.fillMaxWidth()) { Text("이 영역 설정 저장") }
        }
      }
    }
}

/** Slider bound to a numeric config draft; [steps] intermediate stops as in Material Slider. */
@Composable
private fun GateSlider(drafts: MutableMap<String, String>, key: String, label: String, default: Float,
                       range: ClosedFloatingPointRange<Float>, steps: Int, format: (Float) -> String, hint: String) {
    val value = drafts[key]?.toFloatOrNull()?.coerceIn(range) ?: default
    Text("$label: ${format(value)}")
    Slider(value, { drafts[key] = Math.round(it).toString() }, valueRange = range, steps = steps, modifier = Modifier.fillMaxWidth())
    Note(hint)
}

/** These HUD settings own integer drafts, not a direct command to the glasses. */
@Composable
private fun HudNumberField(model: AppModel, key: String, label: String, detail: String) {
    OpticalOutlinedField(model.formDrafts[key].orEmpty(), { model.formDrafts[key] = it }, label,
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
        helperText = detail)
}

@Composable
private fun VoiceField(model: AppModel, key: String, label: String, fallback: String = "", secret: Boolean = false) {
    val value = model.formDrafts[key].orEmpty()
    OpticalOutlinedField(value, { model.formDrafts[key] = it }, label,
        modifier = Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text, autoCorrectEnabled = false),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        helperText = if (secret) "입력 내용은 화면에서 가려집니다." else fallback.takeIf { it.isNotBlank() })
}

@Composable
private fun StructuredVoicePrompt(model: AppModel, key: String, title: String, fallback: String) {
    val raw = model.formDrafts[key].orEmpty()
    var expanded by remember { mutableStateOf(false) }
    val initial = remember(key, model.config) {
        if (raw.trim().startsWith("{")) JSONObject(raw) else JSONObject().put("objective", raw.ifBlank { fallback }).put("rules", JSONArray())
    }
    var role by remember(initial) { mutableStateOf(initial.optString("role")) }
    var objective by remember(initial) { mutableStateOf(initial.optString("objective")) }
    var rules by remember(initial) { mutableStateOf(initial.optJSONArray("rules")?.let { a -> (0 until a.length()).joinToString("\n") { a.getString(it) } }.orEmpty()) }
    fun update() {
        model.formDrafts[key] = JSONObject().put("role", role).put("objective", objective)
            .put("rules", JSONArray(rules.lines().map { it.trim() }.filter { it.isNotEmpty() })).toString()
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(onClick = { expanded = !expanded }) { Text(title + if (expanded) " · 접기" else " · 편집") }
            if (expanded) {
                TextButton(onClick = { role = ""; objective = fallback; rules = ""; update() }) { Text("이 버전의 기본 프롬프트로 복원") }
                OutlinedTextField(role, { role = it; update() }, Modifier.fillMaxWidth(), label = { Text("역할") })
                OutlinedTextField(objective, { objective = it; update() }, Modifier.fillMaxWidth(), label = { Text("목표") }, minLines = 3)
                OutlinedTextField(rules, { rules = it; update() }, Modifier.fillMaxWidth(), label = { Text("규칙 (한 줄에 하나)") }, minLines = 3)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VoiceProfilesScreen(model: AppModel) {
    val state = model.state.conversation
    val self = state.people.firstOrNull { it.self }
    var rename by remember { mutableStateOf<VoicePerson?>(null) }
    var merge by remember { mutableStateOf<VoicePerson?>(null) }
    var history by remember { mutableStateOf<VoicePerson?>(null) }
    var split by remember { mutableStateOf<VoicePerson?>(null) }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        OpticalHeroPanel {
            Text("내 목소리", style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(self?.name ?: "본인 프로필 미등록", style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { heading() })
            Note(if (self?.samples?.isNotEmpty() == true) "등록된 샘플 ${self.samples.size}개" else "등록된 음성 특징 없음")
            Note("선명한 목소리는 이름 없는 인물 프로필로 자동 생성되고 기록 간 연결을 시도합니다. 이름 지정, 병합, 분리 또는 과거 발화 선택으로 수정할 수 있으며 음성 특징은 휴대폰에만 저장됩니다. 본인 등록 시 혼자 서너 문장을 말하고 문장마다 잠깐 쉬어 주세요.")
        if (state.running && state.mode == ConversationMode.ENROLL) {
            var confirmed by remember { mutableStateOf(false) }
            Text("음성 ${state.enrollmentTotalSeconds.toInt()}초 · 일관 샘플 ${state.enrollmentSeconds.toInt()}초 · 수신 오디오 ${state.decodedSeconds.toInt()}초", style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
            if (state.enrollmentCanConfirm && !state.enrollmentReady) {
                Note("모델이 샘플 일관성을 의심합니다. 처음부터 끝까지 본인만 말했다면 이 샘플을 수동으로 표시할 수 있고, 다른 사람이 말했다면 다시 녹음하세요.")
                OpticalCheckRow(checked = confirmed, onCheckedChange = { confirmed = it }) {
                    Text("이 음성은 모두 본인이 말한 것임을 확인합니다")
                }
            }
            ToolButton(onClick = { model.service().conversations.saveEnrollment(self?.name ?: "나", true, self?.contactUri, confirmAllSamples = confirmed) }, enabled = !state.stopping && (state.enrollmentReady || state.enrollmentCanConfirm && confirmed)) { Text("내 목소리 저장") }
            ToolOutlinedButton(onClick = { model.service().conversations.stop() }, modifier = Modifier.fillMaxWidth()) { Text("등록 중지") }
        } else ToolButton(onClick = { model.attempt { model.service().startConversation(ConversationMode.ENROLL, ConversationSource.REALTIME, self) } },
            enabled = !state.running && state.modelReady && model.state.glasses.link.phase == LinkPhase.FULL) { Text(if (self?.samples?.isNotEmpty() == true) "내 목소리 다시 등록" else "내 목소리 등록") }
        Note(state.status)
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        val people = state.people.filter { it.mergedInto == null }
        SectionLabel("인물 · ${people.size}명")
        if (people.isEmpty()) Note("아직 등록된 인물이 없습니다.")
        people.forEach { person ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.size(38.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh,
                            OpticalControlShape), contentAlignment = Alignment.Center) {
                            OpticalCommandGlyph(OpticalCommand.AMBIENT, MaterialTheme.colorScheme.primary, Modifier.size(24.dp))
                        }
                        Text(person.name + if (person.self) " · 나" else "", modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium)
                    }
                    if (person.unnamed) Note("자동 생성 · 이름 지정 대기")
                    Note(if (person.samples.isEmpty()) "등록된 목소리 없음" else "등록됨: ${person.samples.size}개 목소리 샘플")
                    if (person.contactUri != null) Note("선택한 연락처와 연결됨")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { rename = person }, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("이름 지정") }
                        TextButton(onClick = { merge = person }, enabled = state.people.count { it.mergedInto == null } > 1, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("병합") }
                        TextButton(onClick = { split = person }, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("분리") }
                    }
                    TextButton(onClick = { history = person }, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("과거 발화 선택하여 수정") }
                    if (person.samples.isNotEmpty()) TextButton(onClick = { model.service().conversations.removeVoice(person.id) }, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape) { Text("목소리 제거 (인물 기록 유지)") }
                }
            }
        }
    }
    rename?.let { person ->
        var name by remember(person.id) { mutableStateOf(person.name) }
        OpticalDecisionDialog(onDismissRequest = { rename = null }, title = { Text("인물 이름 지정") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("인물 이름") }, singleLine = true)
                Note("이 인물의 이름과 연결 표시를 업데이트합니다. 관련 요약과 Agent 결과는 새로 고침 필요로 표시됩니다.")
            }
        }, confirmButton = { OpticalDialogConfirm(onClick = { model.attempt { model.service().conversations.renamePerson(person.id, name.trim()) }; rename = null }, enabled = name.isNotBlank()) { Text("이름 저장") } },
            dismissButton = { OpticalDialogDismiss(onClick = { rename = null }) { Text("취소") } })
    }
    merge?.let { PersonMergeDialog(model, it) { merge = null } }
    history?.let { HistoricalSpeakerDialog(model, it.id, dismiss = { history = null }) }
    split?.let { HistoricalSpeakerDialog(model, it.id, split = true, dismiss = { split = null }) }
}

@Composable
private fun PersonMergeDialog(model: AppModel, initial: VoicePerson, dismiss: () -> Unit) {
    val state = model.state.conversation
    val people = state.people.filter { it.mergedInto == null }
    var sourceIds by remember { mutableStateOf(setOf(initial.id)) }
    var targetId by remember { mutableStateOf<String?>(null) }
    var recordIds by remember { mutableStateOf(emptySet<String>()) }
    val records = state.records.filter { record -> record.segments.any { it.personId in sourceIds } }
    val validRecords = records.filter { it.id in recordIds }
    val affected = validRecords.sumOf { record -> record.segments.count { it.personId in sourceIds } }
    OpticalDecisionDialog(onDismissRequest = dismiss, title = { Text("인물 프로필 병합") }, text = {
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("1. 병합할 프로필", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            people.filter { it.id != targetId }.forEach { person ->
                OpticalCheckRow(checked = person.id in sourceIds,
                    onCheckedChange = { checked -> sourceIds = if (checked) sourceIds + person.id else sourceIds - person.id }) {
                    Text(person.name)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("2. 병합 대상", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                people.filter { it.id !in sourceIds }.forEach { person ->
                    OpticalRadioRow(selected = targetId == person.id, onClick = { targetId = person.id }, label = person.name)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("3. 과거 귀속 수정 범위", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            if (records.isEmpty()) Note("해당 프로필의 수정할 과거 기록이 없습니다.")
            records.forEach { record ->
                OpticalCheckRow(checked = record.id in recordIds,
                    onCheckedChange = { checked -> recordIds = if (checked) recordIds + record.id else recordIds - record.id }) {
                    Text(record.title)
                    Note(java.text.SimpleDateFormat("M월 d일 HH:mm", java.util.Locale.KOREA).format(java.util.Date(record.createdAt)))
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("병합 범위", style = MaterialTheme.typography.labelLarge)
            Text("프로필 ${sourceIds.size}개 · 기록 ${validRecords.size}개 · 발화 ${affected}개",
                style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"))
            Note("관련 요약과 Agent 결과는 새로 고침 필요로 표시됩니다. 선택하지 않은 과거 원문은 현재 귀속을 유지합니다.")
        }
    }, confirmButton = { OpticalDialogConfirm(onClick = {
        model.attempt { model.service().conversations.mergePeople(sourceIds, requireNotNull(targetId), validRecords.map { it.id }.toSet()) }
        dismiss()
    }, enabled = sourceIds.isNotEmpty() && targetId != null && targetId !in sourceIds) { Text("병합 확인") } },
        dismissButton = { OpticalDialogDismiss(onClick = dismiss) { Text("취소") } })
}
