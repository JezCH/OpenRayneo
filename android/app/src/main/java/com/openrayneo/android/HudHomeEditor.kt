// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.Application
import android.content.Context
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay

/** Read the existing application's current state, not a second data store or speculative telemetry. */
internal fun hudHomeFacts(model: AppModel, now: Long = System.currentTimeMillis()): HudHomeFacts {
    val s = model.state
    if (!s.available) return HudHomeFacts.unavailable()
    val connected = s.hasFullLink
    val battery = if (connected && s.deviceSettings.loaded && s.deviceSettings.readback == DeviceReadback.VERIFIED)
        s.deviceSettings.status.deviceInt("battery")?.takeIf { it in 0..100 } else null
    val header = (if (connected) "연결" else "연결 대기") + " · " + (battery?.let { "$it%" } ?: "배터리 —")
    val recording = when {
        s.conversation.stopping -> "기록 종료 중"
        s.conversation.running -> "기록 세션"
        s.alwaysOnResumePending -> "기록 복구 대기"
        else -> null
    }
    val other = when {
        s.aiApprovalCount > 0 -> "AI 승인 대기"
        s.glasses.navigation.enabled || s.glasses.intent == DisplayIntent.NativeNavigation -> "내비 세션"
        s.realtimeCaptionActive -> "자막 세션"
        s.phoneRunning || s.computerRunning || s.voiceAiPending -> "AI 처리 중"
        s.glasses.error != null -> "화면 확인 필요"
        else -> "대기"
    }
    val priority = if (recording == null) other else if (other == "대기") recording else "$recording · $other"
    val zone = ZoneId.systemDefault()
    val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val begin = today.atStartOfDay(zone).toEpochSecond()
    val end = today.plusDays(1).atStartOfDay(zone).toEpochSecond()
    val content = s.content
    // The existing state does not distinguish never-read empty lists from verified empty.
    // Do not display a fabricated zero; nonempty lists are explicitly recent observations.
    val tasks = if (connected && content.todos.isNotEmpty()) "최근 " + content.todos.count {
        it.optInt("status", -1) != 1 || it.optString("syncState") == "outcome_unknown"
    } + "건" else "미확인"
    val schedules = if (connected && content.schedules.isNotEmpty()) "최근 " + content.schedules.count {
        it.optLong("startTime", Long.MAX_VALUE) < end && it.optLong("endTime", Long.MIN_VALUE) > begin
    } + "건" else "미확인"
    val weather = content.homeWeather?.takeIf { connected && now - it.fetchedAt in 0L..3_600_000L }
        ?.let { "${it.temp}°C" } ?: "미확인"
    return HudHomeFacts(header, priority, mapOf(
        HudHomeMetric.WEATHER to weather,
        HudHomeMetric.TASKS to tasks,
        HudHomeMetric.SCHEDULE to schedules,
        HudHomeMetric.AI to when {
            s.phoneRunning || s.computerRunning || s.voiceAiPending -> "처리 중"
            model.aiConfigured -> "설정됨"
            else -> "미설정"
        },
        HudHomeMetric.WORK to when {
            s.aiApprovalCount > 0 -> "승인 ${s.aiApprovalCount.coerceAtMost(999)}"
            s.aiAttentionCount > 0 -> "확인 ${s.aiAttentionCount.coerceAtMost(999)}"
            s.aiActiveToolCount > 0 -> "작업 ${s.aiActiveToolCount.coerceAtMost(999)}"
            else -> "대기"
        },
        HudHomeMetric.NAVIGATION to if (s.glasses.navigation.enabled || s.glasses.intent == DisplayIntent.NativeNavigation) "세션" else "대기",
        HudHomeMetric.CAPTIONS to if (s.realtimeCaptionActive) "세션" else if (s.mediaCaption.busy) "전환 중" else "대기",
        HudHomeMetric.NOTIFICATIONS to if (model.notificationAllowed) "허용" else "미허용",
        HudHomeMetric.TIMER to when {
            s.timerRunning -> "타이머"
            s.stopwatchRunning -> "스톱워치"
            else -> "대기"
        }
    ))
}

/** The Activity's existing ViewModelStore owns this test-only link. It survives
 * navigating away from settings, but is closed when the owner is destroyed.
 * Settings persist independently; the temporary pairing credential does not. */
internal class HudHomeEditorModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("edith_hud_home_profile_v1", Context.MODE_PRIVATE)
    private val initial = prefs.getString("profile", null)?.let {
        runCatching { HudHomeProfile.parse(org.json.JSONObject(it)) }.getOrNull()
    } ?: HudHomeProfile()
    var saved by mutableStateOf(initial); private set
    var draft by mutableStateOf(initial)
    var page by mutableIntStateOf(0)
    var previewExpanded by mutableStateOf(false)
    var pairing by mutableStateOf<String?>(null); private set
    private val main = Handler(Looper.getMainLooper())
    private var link: HudHomeLocalLink? = null
    fun save() {
        check(prefs.edit().putString("profile", draft.json().toString()).commit()) { "HUD 홈 설정 저장 실패" }
        saved = draft
    }
    fun resetDraft() { draft = saved; page = 0; previewExpanded = false }
    fun start(model: AppModel) {
        check(link == null)
        val created = HudHomeLocalLink {
            val latch = CountDownLatch(1)
            val result = AtomicReference<String?>()
            main.post {
                try {
                    if (link != null) result.set(HudHomeFrame(saved, hudHomeFacts(model)).json().toString())
                } finally { latch.countDown() }
            }
            if (latch.await(700, TimeUnit.MILLISECONDS)) result.get() else null
        }
        link = created
        pairing = created.token
    }
    fun stop() { val current = link; link = null; pairing = null; current?.close() }
    override fun onCleared() { stop(); super.onCleared() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HudHomeEditor(model: AppModel, controller: HudHomeEditorModel = viewModel()) {
    val draft = controller.draft
    var now by remember { mutableStateOf(LocalDateTime.now()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = LocalDateTime.now() } }
    val facts = hudHomeFacts(model, now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
    val pages = draft.pages()
    val page = controller.page.coerceIn(0, pages.lastIndex)
    val clipboard = LocalClipboardManager.current
    OpticalHeroPanel {
        Text("EDITH 안경 홈", style = MaterialTheme.typography.titleMedium)
        OpticalStateLine("540 × 220 배치 미리보기 · 실제 렌즈 표시 별도",
            OpticalStatusTone.NEUTRAL)
        HudHomePreview(HudHomeFrame(draft, facts), page, now, controller.previewExpanded)
        if (draft.style == HudHomeStyle.QUIET) TextButton(onClick = { controller.previewExpanded = !controller.previewExpanded }) {
            Text(if (controller.previewExpanded) "간결 화면 미리보기" else "정보 화면 미리보기")
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { controller.page = page - 1; controller.previewExpanded = true }, enabled = page > 0,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("이전 정보") }
            Text("${page + 1} / ${pages.size}", Modifier.align(androidx.compose.ui.Alignment.CenterVertically))
            TextButton(onClick = { controller.page = page + 1; controller.previewExpanded = true }, enabled = page < pages.lastIndex,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("다음 정보") }
        }
        if (draft != controller.saved) Note("편집 중 · 저장된 홈과 다릅니다.")
        else Note("휴대폰에 저장된 EDITH 홈 구성 · 순정 홈 설정과 별개")
    }
    SectionLabel("디자인")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        HudHomeStyle.entries.forEach { style ->
            FilterChip(draft.style == style, { controller.draft = draft.copy(style = style); controller.previewExpanded = false },
                label = { Text(style.label) }, modifier = Modifier.heightIn(min = 48.dp), shape = OpticalControlShape)
        }
    }
    Note("시간·날짜·연결·배터리·중요 세션 상태는 고정. 정보 중심은 정보 글자 우선, 간결은 시계 우선입니다.")
    SectionLabel("표시할 정보와 순서")
    (draft.metrics + HudHomeMetric.entries.filterNot { it in draft.metrics }).forEach { metric ->
        val index = draft.metrics.indexOf(metric)
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(index >= 0, { checked ->
                val items = if (checked) draft.metrics + metric else draft.metrics - metric
                controller.draft = draft.copy(metrics = items); controller.page = 0
            }, modifier = Modifier.size(48.dp).semantics { contentDescription = metric.label + " 표시" })
            Text((if (index >= 0) "${index + 1}. " else "") + metric.label, Modifier.weight(1f))
            if (index >= 0) {
                TextButton(onClick = {
                    controller.draft = draft.copy(metrics = draft.metrics.toMutableList().apply { add(index - 1, removeAt(index)) })
                }, enabled = index > 0, modifier = Modifier.heightIn(min = 48.dp)
                    .semantics { contentDescription = metric.label + " 위로" }) { Text("↑") }
                TextButton(onClick = {
                    controller.draft = draft.copy(metrics = draft.metrics.toMutableList().apply { add(index + 1, removeAt(index)) })
                }, enabled = index < draft.metrics.lastIndex, modifier = Modifier.heightIn(min = 48.dp)
                    .semantics { contentDescription = metric.label + " 아래로" }) { Text("↓") }
            }
        }
    }
    ToolButton(onClick = { model.attempt { controller.save() } }, enabled = draft != controller.saved,
        modifier = Modifier.fillMaxWidth()) { Text("EDITH 홈 설정 저장") }
    if (draft != controller.saved) TextButton(onClick = controller::resetDraft) { Text("저장값으로 되돌리기") }
    UiDetails("안경 적용 · 개발 연결", "현재 독립 HUD 전송은 미지원입니다. 공식 SDK 개발판으로만 설정과 선택한 상태값을 전달할 수 있습니다. 이 연결은 같은 휴대폰 내부, 읽기 전용입니다. 순정 앱과 EDITH 동시 연결 및 렌즈 표시는 별도 검증이 필요합니다.")
    if (controller.pairing == null) {
        ToolOutlinedButton(onClick = { model.attempt { controller.start(model) } }, modifier = Modifier.fillMaxWidth()) {
            Text("공식 SDK 개발 연결 허용")
        }
    } else {
        Note("개발 연결 열림 · 아래 코드를 SDK 개발판의 연결 화면에 한 번 입력하세요. 휴대폰 앱 종료 또는 중지하면 만료됩니다.")
        TextButton(onClick = { controller.pairing?.let { clipboard.setText(AnnotatedString(it)) } }) {
            Text("일회용 연결 코드 복사")
        }
        ToolOutlinedButton(onClick = controller::stop, modifier = Modifier.fillMaxWidth()) { Text("개발 연결 중지") }
    }
    HorizontalDivider()
    SectionLabel("순정 안경 홈 설정")
}

/** Fixed optical geometry in logical device pixels; preview of the shared frame,
 * not a claim about LVGL glyph rasterization. Settings controls retain normal dp. */
@Composable
private fun HudHomePreview(frame: HudHomeFrame, page: Int, now: LocalDateTime, expanded: Boolean) {
    val style = if (expanded && frame.profile.style == HudHomeStyle.QUIET) HudHomeStyle.OPTICAL else frame.profile.style
    val slots = frame.profile.pages()[page]
    val time = now.format(DateTimeFormatter.ofPattern("HH:mm"))
    val date = now.format(DateTimeFormatter.ofPattern("MM.dd"))
    val day = listOf("월","화","수","목","금","토","일")[now.dayOfWeek.value - 1] + "요일"
    val summary = listOf(time, date, day, frame.facts.header, frame.facts.priority) +
        slots.map { it.label + " " + (frame.facts.values[it] ?: "미확인") }
    Canvas(Modifier.fillMaxWidth().aspectRatio(540f / 220f).semantics {
        contentDescription = "안경 홈 배치 미리보기. " + summary.joinToString(" · ")
    }) {
        val c = drawContext.canvas.nativeCanvas
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val ink = 0xff44ff66.toInt(); val mid = 0xff2ca544.toInt(); val dim = 0xff174f22.toInt()
        fun rect(x: Float, y: Float, w: Float, h: Float, color: Int) {
            p.color = color; c.drawRect(x, y, x+w, y+h, p)
        }
        fun text(value: String, x: Float, y: Float, w: Float, h: Float, font: Float, color: Int, center: Boolean = false) {
            p.color = color; p.textSize = font; p.typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.NORMAL)
            p.textAlign = Paint.Align.LEFT
            var v = value
            if (p.measureText(v) > w) {
                val n = p.breakText(v, true, (w - p.measureText("…")).coerceAtLeast(0f), null)
                v = v.take(n.coerceAtLeast(0)) + "…"
            }
            c.save(); c.clipRect(x,y,x+w,y+h)
            val offset = if (center) (w - p.measureText(v))/2f else 0f
            c.drawText(v, x+offset, y+(h-p.ascent()-p.descent())/2f, p); c.restore()
        }
        c.save(); c.scale(size.width/540f, size.height/220f)
        c.drawColor(android.graphics.Color.BLACK)
        rect(16f,10f,4f,18f,ink); text("E D I T H",30f,8f,174f,24f,20f,ink)
        text(frame.facts.header,278f,8f,246f,24f,18f,mid)
        rect(16f,34f,508f,2f,dim)
        if (style == HudHomeStyle.QUIET) {
            text(time,16f,54f,508f,84f,56f,ink,true)
            text("$date $day",16f,140f,508f,28f,20f,mid,true)
        } else {
            text(time,16f,40f,294f,60f,style.clockSize.toFloat(),ink)
            rect(320f,42f,2f,55f,dim)
            text(date,338f,40f,186f,32f,26f,ink)
            text(day,338f,72f,186f,25f,18f,mid)
            rect(16f,103f,508f,3f,dim)
            rect(16f,103f,508f*(now.hour*60+now.minute)/1440f,3f,ink)
            slots.forEachIndexed { i, metric ->
                val x = 16f+i*172f
                rect(x,116f,160f,2f,dim)
                text(metric.label,x,120f,160f,25f,18f,mid)
                text(frame.facts.values[metric] ?: "미확인",x,145f,160f,36f,style.valueSize.toFloat(),ink)
            }
        }
        rect(16f,184f,508f,1f,dim)
        text(frame.facts.priority,16f,188f,402f,24f,18f,ink)
        text("${page+1}/${frame.profile.pages().size}",456f,188f,68f,24f,18f,mid,true)
        c.restore()
    }
}
