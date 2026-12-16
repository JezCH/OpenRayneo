// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.time.*
import java.util.UUID
import java.util.concurrent.TimeUnit

internal data class CompanionContentState(val dashboard: JSONObject? = null, val todos: List<JSONObject> = emptyList(),
    val schedules: List<JSONObject> = emptyList(), val busy: Boolean = false, val notice: String = "연결 후 안경 콘텐츠 읽기",
    val weather: WeatherCard? = null, val homeWeather: HomeWeather? = null, val automaticWeather: Boolean = false,
    val weatherStatus: String = "날씨 동기화 대기", val todoCursor: TodoHudPages.Cursor? = null,
    val phoneCalendars: List<PhoneCalendarSync.Source> = emptyList(),
    val phoneCalendarSelected: Set<Long> = emptySet(), val phoneCalendarEnabled: Boolean = false,
    val phoneCalendarStatus: String = "휴대폰 캘린더 미연동", val phoneCalendarManaged: Set<Long> = emptySet())

/** Local-only callback from the admitted receipt, never a model or HTTP argument. */
internal typealias ContentMutationPrepared = (ContentReceiptIdentity.Target, JSONObject) -> Unit

/** Stock AP 1.0.7.15 dashboard recommendation type "workpal".
 * A manual, time-labelled projection of the actual existing queue, not a new
 * task, approval, live progress feed or inferred work breakdown. */
internal object DashboardWorkSnapshot {
    const val COMMAND = "recommend_update"
    const val LIMIT = 5
    data class Entry(val name: String, val status: String)
    fun rows(reviews: List<LocalAgentServer.Review>, receipts: List<LocalAgentServer.Receipt>): List<Entry> =
        (reviews.map { Entry(SelectedToolApproval.label(it.name) + " · 승인 대기", "pending") } +
            receipts.filter { it.kind == AiWorkQueuePolicy.Kind.ACTIVE }.map {
                Entry(SelectedToolApproval.label(it.name) + " · " + it.status, "in_progress")
            } + receipts.filter { it.kind == AiWorkQueuePolicy.Kind.ATTENTION }.map {
                Entry(SelectedToolApproval.label(it.name) + " · 재확인: " + it.status, "pending")
            }).take(LIMIT)
    // AP 0x107a295c parses an entire array; 0x107a588c parses the workpal
    // taskId/title/subtasks fields. Empty array is an explicit full clear.
    fun data(entries: List<Entry>, observedTime: String): JSONArray {
        require(entries.size <= LIMIT)
        if (entries.isEmpty()) return JSONArray()
        require(observedTime.isNotBlank())
        val subtasks = JSONArray()
        entries.forEach { entry ->
            require(entry.name.isNotBlank() && entry.status in setOf("pending", "in_progress"))
            subtasks.put(JSONObject().put("name", entry.name.take(96)).put("status", entry.status))
        }
        return JSONArray().put(JSONObject().put("type", "workpal").put("data", JSONArray().put(
            JSONObject().put("taskId", "edith-work-status").put("title", "EDITH " + observedTime + " 조회")
                .put("subtasks", subtasks))))
    }
    fun command(entries: List<Entry>, observedTime: String, timestamp: String): JSONObject =
        JSONObject().put("cmd", COMMAND).put("payload", JSONObject().put("value", 0).put("mode", 0)
            .put("data", data(entries, observedTime)).put("ts", timestamp))
    fun code(body: JSONObject): Int? {
        if (body.optString("cmd") != COMMAND) return null
        val n = (body.optJSONObject("payload")?.opt("code") as? Number)?.toDouble() ?: return null
        return n.toInt().takeIf { n == it.toDouble() && it in 0..1 }
    }
}

/** AP 1.0.7.15 config serializer 0x107a0da0; update parser 0x107a0ef8.
 * simple_mode (0..2) is not style (1..4). widget_enable is an
 * alternative legacy mode input and must not be sent alongside simple_mode. */
internal object StockDashboardLayout {
    data class Fields(val mode: Int, val style: Int, val widgets: List<Int>)
    private fun integer(value: Any?, range: IntRange): Int? {
        val n = (value as? Number)?.toDouble() ?: return null
        return n.toInt().takeIf { n == it.toDouble() && it in range }
    }
    fun read(config: JSONObject): Fields? {
        val mode = integer(config.opt("simple_mode"), 0..2) ?: return null
        val style = integer(config.opt("style"), 1..4) ?: return null
        val array = config.optJSONArray("widgets") ?: return null
        if (array.length() > 9) return null
        val widgets = (0 until array.length()).map { integer(array.opt(it), 1..9) ?: return null }
        if (widgets.distinct().size != widgets.size) return null
        return Fields(mode, style, widgets)
    }
    fun update(mode: Int, widgets: List<Int>, style: Int? = null): JSONObject {
        require(mode in 0..2 && widgets.size in 1..5 && widgets.distinct().size == widgets.size)
        require(style == null || (style in 1..4 && widgets.all { it in 1..9 }))
        return JSONObject().put("simple_mode", mode).put("widgets", JSONArray(widgets)).apply {
            if (style != null) put("style", style)
        }
    }
    fun matches(config: JSONObject, mode: Int, widgets: List<Int>, style: Int): Boolean =
        read(config) == Fields(mode, style, widgets)
}

/** Device-backed content shared by manual pages, model tools and the local Agent API. */
internal class CompanionContent(private val context: Context, private val requests: GlassesRequests,
    private val address: () -> String?, private val changed: () -> Unit,
    private val weatherIdle: () -> Boolean = { true }) {
    @Volatile var state = CompanionContentState(); private set
    private val phoneLocation = PhoneLocation(context)
    private val phoneCalendar = PhoneCalendarSync(context)
    private var calendarAttempt: Triple<Long, LocalDate, ZoneId>? = null
    private val local = context.getSharedPreferences("device-content", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private fun device() = checkNotNull(address()) { "먼저 안경을 완전히 연결하세요" }
    private fun cachedTodos(deviceId: String = device()) = JSONArray(local.getString("todos:" + deviceId, "[]")).objects()
    private fun cache(items: List<JSONObject>, deviceId: String = device()) {
        check(local.edit().putString("todos:" + deviceId, JSONArray(items).toString()).commit())
    }
    private val todoStateLock = Any()
    private fun publishTodos(target: ContentReceiptIdentity.Target, rows: List<JSONObject>) {
        synchronized(todoStateLock) {
            check(receiptTarget() == target) { "안경 연결이 변경되어 이전 할 일 목록 폐기" }
            state = state.copy(todos = rows, todoCursor = retainedTodoCursor(rows))
        }
    }
    private fun strictLong(value: Any?): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        else -> null
    }
    private fun todoStamp(row: JSONObject): TodoStatusObservation.Stamp? {
        if (strictLong(row.opt("eventType")) != 1L) return null
        val id = strictLong(row.opt("eventID")) ?: return null
        val created = strictLong(row.opt("createTime"))?.takeIf { it > 0 } ?: return null
        return TodoStatusObservation.Stamp(id, created, strictLong(row.opt("lastModifiedTime")),
            strictLong(row.opt("offlineCompletedModifiedTime")), row.optString("syncState") == "outcome_unknown")
    }
    private fun todoReport(row: JSONObject, single: Boolean): TodoStatusObservation.Report? {
        if (strictLong(row.opt("eventType")) != 1L) return null
        val id = strictLong(row.opt("eventID"))?.takeIf { it >= 0 } ?: return null
        val modified = strictLong(row.opt("lastModifiedTime"))?.takeIf { it > 0 } ?: return null
        val status = strictLong(row.opt("status"))?.takeIf { it in 0L..1L }?.toInt()
        val important = row.opt("isImportant") as? Boolean
        if ((row.has("status") && status == null) || (row.has("isImportant") && important == null) ||
            (single && status == null) || (status == null && important == null)) return null
        return TodoStatusObservation.Report(id, modified, status, important)
    }
    @Volatile private var weatherAttemptAt = 0L
    @Volatile private var weatherRetryDelay = 30 * 60_000L
    @Volatile private var linkRevision = 0L
    val todoReviewRevision: Long get() = linkRevision
    private val weatherSettingsRevision = java.util.concurrent.atomic.AtomicLong()
    private val weatherWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val weatherMain = android.os.Handler(android.os.Looper.getMainLooper())
    private var initialDeviceSyncFinished = false
    // Stock 1.0.7.15 DashboardRefreshCoordinator -> sendRefreshRequestMessage:
    // Launcher type 19, cmd weather_request/current_weather_request, value=0,
    // mode=0, data="". This is a request, not an update ACK.
    private var peerHomePending = false
    private var peerDetailPending = false
    private var peerWeatherLastStart = 0L

    fun observeWeatherRequest(type: Int, body: JSONObject) {
        if (type != 19 || address() == null) return
        val command = body.optString("cmd")
        if (command != "weather_request" && command != "current_weather_request") return
        val payload = body.optJSONObject("payload") ?: return
        if (payload.opt("value") != 0 || payload.opt("mode") != 0 || payload.opt("data") != "") return
        if (!state.automaticWeather) return // preserve the explicit automatic-refresh opt-out
        if (command == "weather_request") peerDetailPending = true else peerHomePending = true
        // Dispatch after the receive/matcher has finished, not inside it.
        weatherMain.post { pollPeerWeather() }
    }

    /** Coalesce one pending bit per stock request for this authenticated link.
     * Fetch fresh data when permitted; do not discard a request merely because
     * initialization or an interactive session lasts longer than 30 seconds. */
    fun pollPeerWeather() {
        pollPhoneCalendar()
        val now = android.os.SystemClock.elapsedRealtime()
        if (!peerHomePending && !peerDetailPending) return
        if (address() == null || !state.automaticWeather) {
            peerHomePending = false; peerDetailPending = false; return
        }
        if (!initialDeviceSyncFinished || state.busy || !weatherIdle() ||
            (peerWeatherLastStart != 0L && now - peerWeatherLastStart < 5_000L)) return
        // A detailed-card request must not wait behind the home card's own send.
        // Drain detail first; keep the independent home request for the next idle pass.
        val detail = peerDetailPending
        val home = !detail && peerHomePending
        if (detail) peerDetailPending = false
        if (home) peerHomePending = false
        peerWeatherLastStart = now
        syncWeather(home = home, detail = detail, automatic = true, peerRequested = true)
    }

    fun connected() {
        initialDeviceSyncFinished = false
        val id = device()
        calendarAttempt = null
        val calendarEnabled = phoneCalendar.enabled(id)
        state = state.copy(phoneCalendarEnabled = calendarEnabled, phoneCalendarSelected = phoneCalendar.selected(id),
            phoneCalendarManaged = emptySet(),
            phoneCalendarStatus = if (calendarEnabled) "휴대폰 일정 동기화 대기" else "휴대폰 캘린더 미연동")
        phoneCalendar.observe(calendarEnabled)
        state = state.copy(automaticWeather = local.getBoolean("weatherAutomatic:$id", true),
            weather = cachedWeather("weatherCard:$id") { WeatherCard.fromCache(it) },
            homeWeather = cachedWeather("homeWeather:$id") { HomeWeather.fromCache(it) })
        changed()
    }
    /** Last card shown for this glasses; a corrupt cache is dropped rather than shown as weather. */
    private fun <T> cachedWeather(key: String, read: (JSONObject) -> T): T? =
        local.getString(key, null)?.let { runCatching { read(JSONObject(it)) }.getOrNull() }
    fun initialSyncFinished() {
        if (address() == null) return
        initialDeviceSyncFinished = true
        pollPeerWeather()
        if (state.automaticWeather) automaticWeather()
        else if (!state.busy) run { dashboard(); JSONObject().put("readBack", true) }
    }
    fun setAutomaticWeather(enabled: Boolean) {
        check(local.edit().putBoolean("weatherAutomatic:" + device(), enabled).commit())
        weatherSettingsRevision.incrementAndGet()
        if (!enabled) { peerHomePending = false; peerDetailPending = false }
        state = state.copy(automaticWeather = enabled); changed(); if (enabled) automaticWeather(force = true)
    }
    fun onLocationPermissionGranted() {
        weatherAttemptAt = 0L
        if (address() != null && initialDeviceSyncFinished && state.automaticWeather && !state.busy)
            automaticWeather(force = true)
    }
    fun automaticWeather(force: Boolean = false) {
        if (address() == null || !initialDeviceSyncFinished || !state.automaticWeather || state.busy || !weatherIdle() ||
            !force && weatherAttemptAt != 0L && android.os.SystemClock.elapsedRealtime() - weatherAttemptAt < weatherRetryDelay) return
        // Every card comes from the phone's position; without permission there is nothing to send.
        if (!PhoneLocation.allowed(context)) return
        syncWeather(automatic = true)
    }
    fun refresh() = run { dashboard(); events(1); events(0); JSONObject().put("readBack", true) }

    fun readPhoneCalendars() {
        val target = requireContentTarget()
        runWithResult({
            val sources = phoneCalendar.sources()
            requireContentTarget(target)
            state = state.copy(phoneCalendars = sources)
            JSONObject().put("message", "동기화할 휴대폰 캘린더를 선택하세요")
        }) {}
    }
    fun configurePhoneCalendar(selection: Set<Long>, enabled: Boolean) {
        val target = requireContentTarget()
        check(!state.busy)
        if (enabled) {
            check(phoneCalendar.allowed() && selection.isNotEmpty())
            check(state.phoneCalendars.map { it.id }.containsAll(selection)) { "캘린더 목록을 먼저 읽으세요" }
        }
        phoneCalendar.configure(target.device, selection, enabled)
        calendarAttempt = null
        state = state.copy(phoneCalendarSelected = selection, phoneCalendarEnabled = enabled,
            phoneCalendarManaged = phoneCalendar.managedIds(target.device, state.schedules),
            phoneCalendarStatus = if (enabled) "휴대폰 일정 동기화 대기" else "자동 동기화 중지 · 기존 안경 일정 편집 가능")
        changed()
        if (enabled) pollPhoneCalendar()
    }
    fun retryPhoneCalendar() {
        check(state.phoneCalendarEnabled && !state.busy)
        calendarAttempt = null
        pollPhoneCalendar()
    }
    private fun pollPhoneCalendar() {
        val target = receiptTarget() ?: return
        if (!state.phoneCalendarEnabled) return
        if (!phoneCalendar.allowed()) {
            phoneCalendar.observe(false)
            calendarAttempt = null
            if (state.phoneCalendarStatus != "휴대폰 일정 읽기 권한 필요" || state.phoneCalendarManaged.isNotEmpty()) {
                state = state.copy(phoneCalendarStatus = "휴대폰 일정 읽기 권한 필요", phoneCalendarManaged = emptySet()); changed()
            }
            return
        }
        phoneCalendar.observe(true)
        if (!initialDeviceSyncFinished || state.busy || !weatherIdle()) return
        val selection = state.phoneCalendarSelected
        if (selection.isEmpty()) return
        val zone = ZoneId.systemDefault()
        val key = Triple(phoneCalendar.revision.get(), LocalDate.now(zone), zone)
        if (calendarAttempt == key) return
        calendarAttempt = key
        val allowed = {
            receiptTarget() == target && phoneCalendar.allowed() && phoneCalendar.enabled(target.device) &&
                phoneCalendar.selected(target.device) == selection
        }
        state = state.copy(phoneCalendarStatus = "휴대폰 일정 동기화 중")
        requests.withPermission(allowed) {
            runWithResult({
                phoneCalendar.synchronize(target.device, selection, key.second, zone,
                    read = { events(0, target) },
                    send = { body -> requireContentTarget(target); requests.request(22, 5, body, wait = false) },
                    stillAllowed = allowed)
            }) { result ->
                if (receiptTarget() == target) {
                    state = state.copy(phoneCalendarStatus = result.fold(
                        { it.optString("message") }, { it.message ?: "일정 동기화 실패 · 다시 시도하세요" }),
                        phoneCalendarManaged = phoneCalendar.managedIds(target.device, state.schedules))
                    changed()
                }
            }
        }
    }

    fun receiptTarget(): ContentReceiptIdentity.Target? =
        address()?.let { ContentReceiptIdentity.Target(it, linkRevision) }

    private fun requireContentTarget(expected: ContentReceiptIdentity.Target? = null): ContentReceiptIdentity.Target {
        val current = checkNotNull(receiptTarget()) { "먼저 안경을 완전히 연결하세요" }
        check(expected == null || expected == current) { "안경 연결이 변경되어 이전 작업을 종료합니다" }
        return current
    }

    /** Explicit read-only lookup of a previously bound item, never a mutation or receipt settlement. */
    fun verifyReceiptItem(taskId: String, name: String, reference: String, completion: (Result<JSONObject>) -> Unit) {
        val type = checkNotNull(ContentReceiptIdentity.type(name))
        val target = checkNotNull(receiptTarget()) { "먼저 안경을 완전히 연결하세요" }
        runWithResult({
            check(receiptTarget() == target) { "안경 연결이 변경되었습니다" }
            val rows = events(type, target).mapNotNull(ToolTaskReceipts::contentItem)
            check(receiptTarget() == target) { "안경 연결이 변경되었습니다" }
            val item = ContentReceiptIdentity.find(taskId, name, target, reference, rows)
            JSONObject().put("matched", item != null).apply {
                if (item != null) {
                    put("title", item.title)
                    ContentReceiptIdentity.requestedStateMatches(reference, item)?.let { put("requestedStateMatches", it) }
                }
                put("message", if (item == null) "현재 기기 목록에서 해당 항목을 확인하지 못했습니다"
                    else if (ContentReceiptIdentity.isScheduleObservation(reference)) "현재 기기에서 동일 일정 ID 확인 · 생성 신원 미확인"
                    else "현재 기기에서 해당 항목 확인")
            }
        }) { result ->
            if (receiptTarget() == target) completion(result)
            else completion(Result.failure(IllegalStateException("안경 연결이 변경되었습니다")))
        }
    }
    fun disconnected() {
        phoneCalendar.observe(false)
        calendarAttempt = null
        synchronized(todoStateLock) {
            linkRevision++; state = CompanionContentState()
        }
        weatherSettingsRevision.incrementAndGet(); initialDeviceSyncFinished = false; weatherAttemptAt = 0; weatherRetryDelay = 30 * 60_000L
        peerHomePending = false; peerDetailPending = false; peerWeatherLastStart = 0
        changed()
    }
    fun run(work: () -> JSONObject) = runWithResult(work) {}
    fun runWithResult(work: () -> JSONObject, completion: (Result<JSONObject>) -> Unit) {
        check(!state.busy) { "현재 안경 작업을 기다리세요" }
        val revision = linkRevision
        state = state.copy(busy = true, notice = "안경과 동기화 중…"); changed()
        execute(work) { result ->
            if (revision != linkRevision) {
                completion(Result.failure(IllegalStateException("안경 연결이 변경되어 작업이 종료됨")))
                return@execute
            }
            state = state.copy(busy = false, notice = result.fold({
                it.optString("message").ifBlank { if (it.optBoolean("readBack")) "기기 재조회로 확인됨" else if (it.has("readBack")) "기기 변경 결과 미확인 · 다시 읽어 확인하세요" else "작업 결과 수신 · 실제 기기 반영 별도 확인" }
            }, { it.message ?: "작업 실패" }))
            changed()
            completion(result)
        }
    }
    fun execute(work: () -> JSONObject, completion: (Result<JSONObject>) -> Unit) = requests.perform(work, completion)
    fun execute(name: String, args: JSONObject, completion: (Result<JSONObject>) -> Unit,
                prepare: ContentMutationPrepared? = null) = execute({ tool(name, args, prepare) }, completion)

    // Deliberately not an Agent tool and not part of automatic weather/layout sync.
    fun updateWorkDashboard(target: ContentReceiptIdentity.Target, entries: List<DashboardWorkSnapshot.Entry>,
                            observedTime: String, timestamp: String): JSONObject {
        requireContentTarget(target)
        val body = DashboardWorkSnapshot.command(entries, observedTime, timestamp)
        val response = checkNotNull(requests.request(15, 18, body) { type, json ->
            type == 19 && json.optString("cmd") == DashboardWorkSnapshot.COMMAND
        })
        requireContentTarget(target)
        val code = DashboardWorkSnapshot.code(response)
        check(code != null) { "추천 데이터 처리 결과 미확인 · 자동 재전송하지 않습니다." }
        check(code == 0) { "안경이 추천 데이터 스냅샷을 거절했습니다." }
        return JSONObject().put("message", if (entries.isEmpty())
            "추천 데이터 초기화 응답 수신 · 실제 안경 표시 별도 확인"
            else "작업 상태 스냅샷 처리 응답 수신 · 실제 안경 표시 별도 확인")
    }

    fun dashboard(): JSONObject {
        val id = device(); val revision = linkRevision
        val response = launcher("dashboard_config", "", "0")
        val raw = response.getJSONObject("payload").get("data")
        val config = if (raw is JSONObject) raw else JSONObject(raw.toString())
        check(address() == id && linkRevision == revision) { "안경 연결이 변경되어 이전 Dashboard 응답 폐기" }
        state = state.copy(dashboard = config); return config
    }
    fun layout(mode: Int, widgets: List<Int>, style: Int? = null,
               reviewed: StockDashboardLayout.Fields? = null,
               target: ContentReceiptIdentity.Target? = null): JSONObject {
        val payload = StockDashboardLayout.update(mode, widgets, style)
        // The exact-firmware UI supplies the complete last observed layout and
        // current authenticated target. Never silently choose a missing style.
        require(style == null || (reviewed != null && target != null))
        if (target != null) requireContentTarget(target)
        val previous = dashboard()
        if (reviewed != null) check(StockDashboardLayout.read(previous) == reviewed) {
            "안경 홈 설정이 변경되었습니다. 다시 읽고 검토하세요."
        }
        if (target != null) requireContentTarget(target)
        launcher("dashboard_update", payload.toString())
        val added = widgets.filter { id -> id !in previous.optJSONArray("widgets").ints() }
        // Layout writes are independent of weather content. A later explicit/automatic weather
        // sync reads the resulting configuration before sending the detail card.
        if (1 in added) weatherAttemptAt = 0L
        if (6 in added) pushClock()
        val actual = dashboard()
        if (target != null) requireContentTarget(target)
        val same = if (style != null) StockDashboardLayout.matches(actual, mode, widgets, style)
            else actual.optInt("simple_mode", -1) == mode && actual.optJSONArray("widgets").ints() == widgets
        return JSONObject().put("readBack", same).put("config", actual).put("message", if (same) "홈 레이아웃이 재조회로 확인됨 · 실제 안경 표시 별도 확인" else "기기 레이아웃이 요청과 다릅니다. 다시 읽고 확인하세요")
    }
    fun events(eventType: Int, target: ContentReceiptIdentity.Target = requireContentTarget()): List<JSONObject> {
        requireContentTarget(target)
        val rows = mutableListOf<JSONObject>(); var last: JSONObject? = null
        requests.request(22, 15, JSONObject().put("queryType", 0).put("eventType", eventType)
            .put("lastSyncTime", 0).put("eventIDList", JSONArray()).put("needFullData", true)) { type, body ->
            if (type != 16 || !body.has("dataList")) false else {
                rows += body.getJSONArray("dataList").objects().filter { it.optInt("eventType", -1) == eventType }
                if (body.optBoolean("isLastBatch")) { last = body; true } else false
            }
        }
        val response = checkNotNull(last)
        check(response.optBoolean("needFullData") && response.getInt(if (eventType == 1) "todoTotal" else "scheduleTotal") == rows.size &&
            rows.map { it.getLong("eventID") }.distinct().size == rows.size) { "기기 목록이 완전히 반환되지 않아 변경하지 않았습니다" }
        check(receiptTarget() == target) { "안경 연결이 변경되어 이전 목록 폐기" }
        if (eventType == 1) {
            val previous = cachedTodos(target.device)
            // Preserve a strictly newer observed glasses status for the same creation identity.
            // Raw rows still return below for write verification; local history is never wire proof.
            val merged = rows.map { fresh ->
                val freshStamp = todoStamp(fresh)
                val old = previous.singleOrNull { strictLong(it.opt("eventID")) == freshStamp?.id &&
                    it.optString("syncState") == "confirmed_by_glasses" }
                val oldStamp = old?.let(::todoStamp)
                if (old != null && oldStamp != null && freshStamp != null &&
                    TodoStatusObservation.retainStatus(oldStamp, freshStamp)) JSONObject(fresh.toString()).apply {
                    listOf("status", "isImportant", "lastModifiedTime").forEach { if (old.has(it)) put(it, old.opt(it)) }
                    put("syncState", "confirmed_by_glasses")
                } else fresh
            }
            // An absent row is not proof that an unconfirmed add/restore was never applied.
            val retained = previous.filter { (it.optInt("status") == 1 || it.optString("syncState") == "outcome_unknown") &&
                rows.none { row -> row.getLong("eventID") == it.getLong("eventID") } }
            check(receiptTarget() == target)
            cache(merged + retained, target.device)
            publishTodos(target, merged + retained)
        } else synchronized(todoStateLock) {
            check(receiptTarget() == target)
            state = state.copy(schedules = rows, phoneCalendarManaged = phoneCalendar.managedIds(target.device, rows))
        }
        return rows
    }
    /** Read the complete device list; never substitute cached phone data or a model guess. */
    fun localSchedule(day: LocalScheduleRead.Day): JSONObject {
        val rows = events(0).map { row ->
            LocalScheduleRead.Entry(row.getString("title"), row.getLong("startTime"), row.getLong("endTime"))
        }
        return JSONObject().put("readBack", true).put("message", LocalScheduleRead.answer(day, rows))
    }
    /** Preserve verified sections, never infer an empty list from an error.
     * If the first wire read fails, stop rather than send another ambiguous request.
     * The existing operation permission and generation still fence delivery. */
    fun localBriefing(): JSONObject {
        val target = requireContentTarget()
        val scheduleRows = events(0, target)
        val schedule = try {
            val schedules = scheduleRows.map { row ->
                LocalScheduleRead.Entry(row.getString("title"), row.getLong("startTime"), row.getLong("endTime"))
            }
            LocalScheduleRead.answer(LocalScheduleRead.Day.TODAY, schedules)
        } catch (_: org.json.JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: DateTimeException) {
            null
        }
        val todoSummary = try {
            val pending = TodoHudItem.snapshot(events(1, target))
            val unknown = synchronized(todoStateLock) {
                requireContentTarget(target)
                // A newer device observation may supersede the raw wire snapshot.
                // Never describe a stale pending item as the next action.
                check(TodoHudItem.snapshot(state.todos) == pending) { "할 일 목록이 변경되었습니다." }
                state.todos.count { it.optString("syncState") == "outcome_unknown" }
            }
            pending to unknown
        } catch (failure: Exception) {
            if (failure is InterruptedException || failure is java.util.concurrent.CancellationException) throw failure
            requireContentTarget(target)
            null
        }
        requireContentTarget(target)
        return JSONObject().put("readBack", schedule != null && todoSummary != null)
            .put("message", LocalScheduleRead.briefingAnswer(schedule, todoSummary?.first?.size, todoSummary?.second,
                todoSummary?.first?.map { LocalScheduleRead.PendingTodo(it.title, it.important) }.orEmpty()))
    }
    private fun retainedTodoCursor(rows: List<JSONObject>): TodoHudPages.Cursor? =
        state.todoCursor?.takeIf { it.revision == linkRevision &&
            runCatching { TodoHudItem.snapshot(rows) == it.items }.getOrDefault(false) }

    /** A single process-local reviewed page shared by the phone and both voice routes.
     * Preview/answer position is not a physical HUD acknowledgement. */
    fun readTodoPage(display: TodoHudPages.Display, action: LocalTodoPolicy.PageAction, voice: Boolean): JSONObject {
        val target = checkNotNull(receiptTarget()) { "먼저 안경을 완전히 연결하세요." }
        val previous = synchronized(todoStateLock) {
            check(receiptTarget() == target)
            state.todoCursor.also { state = state.copy(todoCursor = null) }
        }
        val items = TodoHudItem.snapshot(events(1, target))
        check(receiptTarget() == target) { "안경 연결이 변경되었습니다." }
        val unknown = state.todos.count { it.optString("syncState") == "outcome_unknown" }
        if (voice && unknown > 0) return JSONObject().put("readBack", true).put("message",
            "기기 미완료 ${items.size}개 · 변경 결과 미확인 ${unknown}개. 휴대폰 목록을 확인하세요.")
        val result = TodoHudPages.voicePage(previous, linkRevision, items, display, action)
        synchronized(todoStateLock) {
            check(receiptTarget() == target && TodoHudItem.snapshot(state.todos) == items) { "할 일 또는 연결 상태가 변경되었습니다." }
            state = state.copy(todoCursor = result.cursor)
        }
        val position = if (result.count > 1) "${result.cursor.index + 1}/${result.count}쪽 · " else ""
        val message = (if (result.restarted) "첫 페이지 · " else "") + position + result.page.text
        return JSONObject().put("readBack", true).put("page", result.cursor.index + 1)
            .put("pages", result.count).put("message", message)
    }

    fun selectTodoPage(expected: TodoHudPages.Cursor, display: TodoHudPages.Display, index: Int) {
        synchronized(todoStateLock) {
            check(!state.busy && receiptTarget() != null && expected.revision == linkRevision &&
                state.todoCursor == expected && TodoHudItem.snapshot(state.todos) == expected.items) {
                "할 일 또는 페이지가 변경되었습니다. 다시 읽으세요."
            }
            state = state.copy(todoCursor = TodoHudPages.selectPage(expected, display, index))
        }
        changed()
    }

    /** Both voice entry points use the same device list and mutation ledger as the phone UI. */
    fun localTodo(command: LocalTodoPolicy.Command, requestId: String): JSONObject {
        if (command.kind == LocalTodoPolicy.Kind.READ) {
            val prefs = context.getSharedPreferences("companion_ui", Context.MODE_PRIVATE)
            val format = TodoHudPages.Display(
                mode = runCatching { TodoHudPages.Mode.valueOf(prefs.getString("todoHudMode", "PAGED").orEmpty()) }
                    .getOrDefault(TodoHudPages.Mode.PAGED),
                rows = prefs.getInt("todoHudRows", 3).coerceIn(2, 10),
                focusRows = prefs.getInt("todoHudFocusRows", 1).coerceIn(1, 3))
            return readTodoPage(format, command.pageAction, voice = true)
        }
        val args = JSONObject().put("request_id", requestId)
        val action = when (command.kind) {
            LocalTodoPolicy.Kind.ADD -> { args.put("title", command.title); "add" }
            LocalTodoPolicy.Kind.COMPLETE -> { args.put("completed", true); "update" }
            LocalTodoPolicy.Kind.RESTORE -> { args.put("completed", false); "update" }
            LocalTodoPolicy.Kind.READ -> error("unexpected read")
        }
        return todo(action, args, voice = command)
    }
    fun todo(action: String, args: JSONObject, reviewed: TodoHudItem? = null,
             voice: LocalTodoPolicy.Command? = null, prepare: ContentMutationPrepared? = null): JSONObject {
        val link = requireContentTarget()
        synchronized(todoStateLock) {
            requireContentTarget(link)
            state = state.copy(todoCursor = null)
        }
        val key = "mutation:" + link.device + ":" + args.optString("request_id").ifBlank { UUID.randomUUID().toString() }
        local.getString(key, null)?.let { saved ->
            val old = JSONObject(saved); return JSONObject().put("eventID", old.getLong("id")).put("duplicate", true)
                .put("items", JSONArray(events(1, link))).put("readBack", false).put("message", "같은 요청이 이미 전송되었습니다. 재조회 결과로 확인하세요. 중복 변경은 없습니다")
        }
        val before = events(1, link)
        if (reviewed != null) {
            check(action == "update" && args.optLong("event_id", -1) == reviewed.id &&
                args.optBoolean("completed") && before.any { TodoHudItem.pending(it) == reviewed }) {
                "검토한 할 일이 변경되었습니다. 목록을 다시 읽으세요."
            }
        }
        requireContentTarget(link)
        val cached = cachedTodos(link.device)
        if (voice != null) {
            // Resolve only after the full device read, on the existing serialized queue.
            // Completed items retained on the phone are usable only when not outcome_unknown.
            val entries = cached.map { row -> LocalTodoPolicy.Entry(row.getLong("eventID"),
                row.getString("title"), row.optInt("status", -1), row.optString("syncState") == "outcome_unknown") }
            when (val selected = LocalTodoPolicy.select(voice, entries)) {
                is LocalTodoPolicy.Selection.Refused -> return JSONObject().put("readBack", false).put("message", selected.message)
                is LocalTodoPolicy.Selection.Found -> {
                    if (voice.kind == LocalTodoPolicy.Kind.COMPLETE) check(before.any {
                        it.getLong("eventID") == selected.id && it.optInt("status", -1) == 0
                    }) { "기기 미완료 목록에서 해당 항목을 확인하지 못했습니다." }
                    args.put("event_id", selected.id)
                }
                LocalTodoPolicy.Selection.Add -> check(action == "add")
            }
        }
        val old = cached.firstOrNull { it.getLong("eventID") == args.optLong("event_id", -1) }
        val now = System.currentTimeMillis()
        val id = if (action == "add") {
            val reserved = cached.map { it.getLong("eventID") }.toSet()
            (80000L until 90000L).firstOrNull { it !in reserved } ?: error("휴대폰 로컬 할 일 ID가 모두 소진됨")
        } else checkNotNull(old) { "해당 할 일을 찾을 수 없습니다. 먼저 목록을 읽으세요" }.getLong("eventID")
        val target = if (action == "add") JSONObject().put("eventType", 1).put("eventID", id).put("createTime", now)
            .put("title", args.getString("title")).put("isImportant", args.optBoolean("important")).put("status", 0).put("eventSource", 0)
            else JSONObject(old.toString())
        if (args.has("title")) { require(args.getString("title").isNotBlank()); target.put("title", args.getString("title")) }
        if (args.has("important")) target.put("isImportant", args.getBoolean("important"))
        if (args.has("completed")) target.put("status", if (args.getBoolean("completed")) 1 else 0)
        target.put("lastModifiedTime", now / 1000)
        val expected = if (prepare != null && action in setOf("add", "update")) ToolTaskReceipts.contentItem(target) else null
        requireContentTarget(link)
        if (action in setOf("add", "update")) prepare?.invoke(link, target)
        requireContentTarget(link)
        // Keep all local evidence attached to the original authenticated device, even
        // if the link drops between durable preparation and the transport's own gate.
        check(local.edit().putString(key, JSONObject().put("id", id).put("action", action).put("item", target).toString()).commit())
        target.put("syncState", "outcome_unknown")
        cache(cached.filter { it.getLong("eventID") != id } + target, link.device)
        requireContentTarget(link)
        if (action == "delete") requests.request(22, 7, JSONObject().put("eventType", 1).put("todoTotal", 1).put("eventIDList", JSONArray().put(id)), wait = false)
        else {
            requests.request(22, 2, JSONObject(target.toString()).apply { remove("syncState") }, wait = false)
            if (action == "update" && args.has("completed")) {
                val pending = (before.filter { it.getLong("eventID") != id } + target).filter { it.optInt("status") != 1 }
                if (pending.isEmpty() || old?.optInt("status") == 1 && !args.getBoolean("completed")) {
                    requireContentTarget(link)
                    requests.request(22, 6, JSONObject().put("total", pending.size).put("isLastBatch", true).put("eventList", JSONArray(pending.map { JSONObject(it.toString()).apply { remove("syncState") } })), wait = false)
                }
            }
        }
        val actual = events(1, link); val found = actual.firstOrNull { it.getLong("eventID") == id }
        val confirmed = if (action == "delete") before.any { it.getLong("eventID") == id } && found == null
            else if (prepare != null) ContentReceiptIdentity.confirmsWrite(expected, found?.let(ToolTaskReceipts::contentItem))
            else found?.let { it.optString("title") == target.optString("title") && it.optInt("status") == target.optInt("status") && it.optBoolean("isImportant") == target.optBoolean("isImportant") } == true
        requireContentTarget(link)
        val finalItems = if (action == "delete" && confirmed) {
            val remaining = cachedTodos(link.device).filter { it.getLong("eventID") != id }
            cache(remaining, link.device)
            publishTodos(link, remaining)
            remaining
        } else cachedTodos(link.device)
        requireContentTarget(link)
        return JSONObject().put("eventID", id).put("readBack", confirmed).put("pendingRemoved", old != null && found == null)
            .put("items", JSONArray(finalItems)).put("message", if (confirmed) "할 일이 재조회로 확인됨" else "할 일 변경을 전송했습니다. 미완료 목록은 재조회했지만 결과는 추가 확인이 필요합니다")
    }
    fun schedule(action: String, args: JSONObject, prepare: ContentMutationPrepared? = null): JSONObject {
        val link = requireContentTarget()
        val mutationKey = "scheduleMutation:" + link.device + ":" + args.optString("request_id").ifBlank { UUID.randomUUID().toString() }
        local.getString(mutationKey, null)?.let { prior ->
            return JSONObject().put("eventID", prior.toLong()).put("duplicate", true).put("readBack", false)
                .put("items", JSONArray(events(0, link))).put("message", "해당 요청은 이미 전송되었습니다. 일정 목록을 확인하세요. 중복 기록은 없습니다")
        }
        val items = events(0, link).map { JSONObject(it.toString()) }.toMutableList()
        val id = if (action == "add") generateSequence(System.currentTimeMillis()) { it + 1 }.first { id -> items.none { it.getLong("eventID") == id } }
            else args.getLong("event_id")
        val existing = items.firstOrNull { it.getLong("eventID") == id }
        check(action == "add" || id !in phoneCalendar.managedIds(link.device, items)) { "휴대폰에서 연동한 일정은 원본 캘린더에서 수정하세요" }
        val target = if (action == "add") JSONObject().put("eventType", 0).put("eventID", id).put("status", 0).put("eventSource", 0).put("createTime", System.currentTimeMillis())
            else JSONObject(checkNotNull(existing) { "일정이 없습니다" }.toString())
        if (action == "delete") items.remove(existing) else {
            if (args.has("title")) target.put("title", args.getString("title"))
            if (args.has("start_time")) target.put("startTime", args.getLong("start_time"))
            if (args.has("end_time")) target.put("endTime", args.getLong("end_time"))
            require(target.optString("title").isNotBlank() && target.getLong("endTime") > target.getLong("startTime")) { "일정에는 제목, 시작 시간, 종료 시간이 필요합니다" }
            val instant = Instant.ofEpochSecond(target.getLong("startTime")); val zone = ZoneId.systemDefault()
            target.put("localTimeOffset", zone.rules.getOffset(instant).totalSeconds)
                .put("isTomorrowSchedule", instant.atZone(zone).toLocalDate() == LocalDate.now(zone).plusDays(1)).put("lastModifiedTime", System.currentTimeMillis())
            items.remove(existing); items += target
        }
        val expected = if (prepare != null && action in setOf("add", "update")) ToolTaskReceipts.contentItem(target) else null
        requireContentTarget(link)
        if (action in setOf("add", "update")) prepare?.invoke(link, target)
        requireContentTarget(link)
        check(local.edit().putString(mutationKey, id.toString()).commit())
        requireContentTarget(link)
        requests.request(22, 5, JSONObject().put("scheduleTotal", items.size).put("isLastBatch", true).put("eventList", JSONArray(items)), wait = false)
        val actual = events(0, link); val row = actual.firstOrNull { it.getLong("eventID") == id }
        val confirmed = if (action == "delete") row == null
            else if (prepare != null) ContentReceiptIdentity.confirmsScheduleValues(expected, row?.let(ToolTaskReceipts::contentItem))
            else row != null && listOf("title", "startTime", "endTime").all { row.opt(it) == target.opt(it) }
        requireContentTarget(link)
        return JSONObject().put("eventID", id).put("readBack", confirmed).put("items", JSONArray(actual)).apply {
            if (prepare != null && action in setOf("add", "update") && confirmed)
                put("message", "현재 일정 ID 및 요청값 재조회 일치 · 생성 신원은 별도 확인")
        }
    }
    fun searchCities(query: String): JSONObject {
        fun search(name: String) = get("https://geocoding-api.open-meteo.com/v1/search?name=" +
            java.net.URLEncoder.encode(name, "UTF-8") + "&count=10&language=ko&format=json").optJSONArray("results").objects()
        val trimmed = query.trim()
        // Open-Meteo lists Korean cities under full administrative names (서울특별시, 부산광역시, 수원시) and
        // short queries only match exactly, so "서울" alone finds nothing. Try those forms for Hangul input.
        val names = if (trimmed.any { it in '가'..'힣' }) {
            val base = trimmed.removeSuffix("특별시").removeSuffix("광역시").removeSuffix("시")
            listOf(trimmed) + listOf("특별시", "광역시", "특별자치시", "시", "군", "구").map { base + it }.filter { it != trimmed }
        } else listOf(trimmed)
        // A failed Korean administrative-name alias must not discard successful
        // results from other aliases. Stop once the exact query yields a full page.
        val attempts = mutableListOf<Result<List<JSONObject>>>()
        for (name in names.distinct()) {
            val attempt = runCatching { search(name) }
            attempts += attempt
            if (attempt.getOrNull()?.size == 10 && attempts.size == 1) break
        }
        if (attempts.none { it.isSuccess }) throw attempts.first().exceptionOrNull()!!
        val cities = attempts.flatMap { it.getOrNull().orEmpty() }.distinctBy { it.optLong("id") }
            .sortedByDescending { it.optLong("population", 0) }.take(10)
        return JSONObject().put("results", JSONArray(cities))
    }
    /** The phone's position, named by the system geocoder (e.g. 강남구) when it can. */
    private fun currentLocationName(location: JSONObject): String {
        val latitude = location.getDouble("latitude"); val longitude = location.getDouble("longitude")
        val place = if (!android.location.Geocoder.isPresent()) null else runCatching {
            @Suppress("DEPRECATION")
            android.location.Geocoder(context, java.util.Locale.KOREAN).getFromLocation(latitude, longitude, 1)?.firstOrNull()
        }.getOrNull()
        return place?.run { subLocality ?: locality ?: subAdminArea ?: adminArea } ?: "현재 위치"
    }
    fun currentWeather(): JSONObject {
        val location = phoneLocation.current()
        val result = forecast(location.getDouble("latitude"), location.getDouble("longitude"))
        result.getJSONObject("current").put("description", description(result.getJSONObject("current").getInt("weather_code")))
        return result
            .put("location", location).put("source", "Open-Meteo").put("fetchedAt", System.currentTimeMillis())
    }
    private fun forecast(latitude: Double, longitude: Double): JSONObject = get(
        "https://api.open-meteo.com/v1/forecast?latitude=$latitude&longitude=$longitude&current=temperature_2m,weather_code,is_day&hourly=temperature_2m,weather_code,is_day,precipitation_probability&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&temperature_unit=celsius&forecast_days=3")
    /** Stock home only needs current temperature and icon. Do not depend on
     * hourly/daily data, reverse geocoding, or a registered card. */
    private fun fetchHomeWeather(): HomeWeather {
        val location = phoneLocation.current()
        val latitude = location.getDouble("latitude"); val longitude = location.getDouble("longitude")
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        val response = get("https://api.open-meteo.com/v1/forecast?latitude=$latitude&longitude=$longitude&current=temperature_2m,weather_code,is_day&temperature_unit=celsius&timezone=auto")
        val current = response.getJSONObject("current")
        val code = current.getInt("weather_code")
        val day = current.getInt("is_day")
        check(day in 0..1) { "현재 날씨의 주야간 구분 오류" }
        return HomeWeather("현재 위치", kotlin.math.round(current.getDouble("temperature_2m")).toInt(),
            icon(code, day == 1), description(code), System.currentTimeMillis())
    }
    /** Detailed card for the phone's position; the label is the device's own place name when known. */
    private fun currentLocationWeather(): WeatherCard {
        val location = phoneLocation.current()
        return forecastCard(location, currentLocationName(location))
    }
    /** Detailed card for a city the user named in conversation. Never registered on the glasses. */
    private fun cityWeatherCard(city: JSONObject): WeatherCard = forecastCard(city, city.getString("name"))
    private fun forecastCard(location: JSONObject, name: String): WeatherCard {
        val latitude = location.getDouble("latitude"); val longitude = location.getDouble("longitude")
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        val response = forecast(latitude, longitude)
        val current = response.getJSONObject("current"); val day = current.optInt("is_day", 1) == 1
        val hourly = response.getJSONObject("hourly")
        val currentTime = LocalDateTime.parse(current.getString("time"))
        val times = hourly.getJSONArray("time")
        val first = (0 until times.length()).lastOrNull { LocalDateTime.parse(times.getString(it)) <= currentTime }
            ?: error("현재 시각에 해당하는 시간별 예보 없음")
        val indices = (first until times.length()).take(5)
        check(indices.size == 5) { "시간별 예보가 충분하지 않습니다" }
        val wireTime = java.time.format.DateTimeFormatter.ofPattern("ha", java.util.Locale.US)
        val hours = indices.map { index ->
            WeatherHour(LocalDateTime.parse(times.getString(index)).format(wireTime).lowercase(java.util.Locale.US),
                kotlin.math.round(hourly.getJSONArray("temperature_2m").getDouble(index)).toInt(),
                icon(hourly.getJSONArray("weather_code").getInt(index), hourly.getJSONArray("is_day").getInt(index) == 1))
        }
        val daily = response.getJSONObject("daily")
        return WeatherCard(name, kotlin.math.round(current.getDouble("temperature_2m")).toInt(),
            icon(current.getInt("weather_code"), day), description(current.getInt("weather_code")),
            "${kotlin.math.round(daily.getJSONArray("temperature_2m_max").getDouble(0)).toInt()}°/" +
                "${kotlin.math.round(daily.getJSONArray("temperature_2m_min").getDouble(0)).toInt()}°",
            hours, System.currentTimeMillis())
    }
    private fun checkWeatherSession(id: String, revision: Long, settingsRevision: Long) {
        check(address() == id && revision == linkRevision && settingsRevision == weatherSettingsRevision.get()) {
            "안경 연결 또는 날씨 설정이 바뀌어 이전 요청 취소"
        }
    }
    private data class PreparedWeather(val home: Result<HomeWeather>?, val card: Result<WeatherCard>?)

    /** Manual/automatic fetches run outside the serialized Bluetooth request queue: the home card
     * leaves as soon as it is ready, and the detail forecast is fetched while that ack is in flight. */
    fun syncWeather(home: Boolean = true, detail: Boolean = true, automatic: Boolean = false, peerRequested: Boolean = false) {
        require(home || detail) { "동기화할 날씨 항목이 없습니다" }
        check(!state.busy) { "현재 안경 작업을 기다리세요" }
        val id = device(); val revision = linkRevision; val settings = weatherSettingsRevision.get()
        state = state.copy(busy = true, notice = if (peerRequested) "안경 날씨 요청 처리 중…" else "날씨 조회 및 안경 동기화 중…")
        weatherAttemptAt = android.os.SystemClock.elapsedRealtime(); changed()
        fun current() = checkWeatherSession(id, revision, settings)
        fun active(): Boolean {
            if (address() != id || revision != linkRevision) return false
            if (settings != weatherSettingsRevision.get()) {
                state = state.copy(busy = false, notice = "날씨 설정 변경으로 이전 조회 취소"); changed()
                return false
            }
            return true
        }
        /** A glasses interaction is in progress: keep the peer's request for a later idle pass. */
        fun defer(pendingHome: Boolean, pendingDetail: Boolean): Boolean {
            if (!automatic || weatherIdle()) return false
            if (peerRequested) {
                peerHomePending = peerHomePending || pendingHome
                peerDetailPending = peerDetailPending || pendingDetail
            }
            weatherAttemptAt = 0L
            state = state.copy(busy = false, notice = "안경 사용 중 · 날씨 자동 동기화 유예"); changed()
            return true
        }
        fun finish(result: Result<JSONObject>) {
            if (!active()) return
            val message = result.fold({ it.optString("message") }, { it.message ?: "날씨 동기화 실패" })
            weatherRetryDelay = if (result.getOrNull()?.optBoolean("complete") == true) 30 * 60_000L else 2 * 60_000L
            if (!home || !detail) weatherAttemptAt = 0L
            state = state.copy(busy = false, notice = message, weatherStatus = message)
            changed()
        }
        fun send(prepared: PreparedWeather, sentHome: Result<Int>?) {
            // Only what has not left yet is kept for the peer's next idle pass.
            if (!active() || defer(sentHome == null && prepared.home != null, prepared.card != null)) return
            requests.perform({
                current()
                sendPreparedWeather(prepared, id, revision, settings, detailRequested = detail, sentHome = sentHome)
            }, ::finish)
        }
        /** Forecast the detail card off the device queue, then send it under a fresh readback. */
        fun fetchDetail(sentHome: Result<Int>?) {
            if (!active() || defer(false, true)) return
            weatherWorker.execute {
                val card = runCatching { current(); currentLocationWeather() }
                weatherMain.post { send(PreparedWeather(null, card), sentHome) }
            }
        }
        weatherWorker.execute {
            val homeCard = if (home) runCatching { current(); fetchHomeWeather() } else null
            weatherMain.post {
                if (!active() || defer(home, detail)) return@post
                if (!detail) {
                    send(PreparedWeather(homeCard, null), null)
                    return@post
                }
                // Home must not wait for the dashboard readback or the detail forecast.
                requests.perform({
                    current()
                    sendHomeWeather(homeCard, id, revision, settings)
                }) { result ->
                    if (!active()) return@perform
                    fetchDetail(result.getOrElse { finish(Result.failure(it)); return@perform })
                }
            }
        }
    }
    /** Agent tool: a named city's forecast. Device independent, so it cannot alter glass content. */
    fun cityWeather(city: JSONObject): JSONObject = JSONObject().put("weather", cityWeatherCard(city).cache())
    /** Agent compatibility: refresh rather than rebasing stale cached timestamps. */
    fun pushWeather(): JSONObject {
        val id = device(); val revision = linkRevision; val settings = weatherSettingsRevision.get()
        fun current() = checkWeatherSession(id, revision, settings)
        val home = sendHomeWeather(if (PhoneLocation.allowed(context)) runCatching { current(); fetchHomeWeather() } else null,
            id, revision, settings)
        current()
        val card = runCatching { current(); currentLocationWeather() }
        current()
        return sendPreparedWeather(PreparedWeather(null, card), id, revision, settings, detailRequested = true, sentHome = home)
    }
    private fun sendHomeWeather(prepared: Result<HomeWeather>?, id: String, revision: Long, settings: Long): Result<Int>? =
        prepared?.mapCatching { card ->
            checkWeatherSession(id, revision, settings)
            val code = weatherAck("current_weather_update", WeatherWire.currentWeatherUpdate(card))
            checkWeatherSession(id, revision, settings)
            // Result 1 is "no new data", not acceptance of this new forecast.
            if (code == 0) {
                check(local.edit().putString("homeWeather:$id", card.cache().toString()).commit())
                state = state.copy(homeWeather = card)
            }
            code
        }
    private fun sendPreparedWeather(prepared: PreparedWeather, id: String, revision: Long, settings: Long,
                                    detailRequested: Boolean, sentHome: Result<Int>? = null): JSONObject {
        fun current() = checkWeatherSession(id, revision, settings)
        current()
        // Home is independent of the Dashboard readback and of the detail forecast.
        val home = sentHome ?: sendHomeWeather(prepared.home, id, revision, settings)
        current()
        // The detail card's identity is whatever layout the device reports right before the ack.
        val config = if (detailRequested) runCatching { dashboard() } else null
        val weatherWidgetEnabled = config?.getOrNull()?.optJSONArray("widgets")?.ints()?.contains(1)
        var identity = ""
        var identityRegistered = false
        val detail = prepared.card?.mapCatching { card ->
            current()
            val snapshot = checkNotNull(config) { "안경 상세 날씨 설정을 읽지 않았습니다" }.getOrThrow()
            // Stock 1.0.7.15 DashboardManager 0x105daa14..0x105daa42
            // ignores detail weather when widget 1 is disabled.
            check(weatherWidgetEnabled != false) { "안경 상세 날씨 위젯이 꺼져 있습니다" }
            identity = WeatherWire.detailIdentity(WeatherWire.registeredIds(snapshot))
            requests.diagnostic("weatherCmd=weather_update stage=prepared locationId=$identity hourlyCount=${card.hourly.size}")
            val code = weatherAck("weather_update", WeatherWire.weatherUpdate(card, identity))
            current()
            // The vector confirms the card identity, not the actual rendered content.
            identityRegistered = runCatching {
                WeatherWire.confirms(identity, WeatherWire.registeredIds(dashboard()))
            }.getOrDefault(false)
            current()
            // Do not replace the last acknowledged forecast on a no-new-data result,
            // even when the same pre-existing identity is still registered.
            if (code == 0 && identityRegistered) {
                check(local.edit().putString("weatherCard:$id", card.cache().toString()).commit())
                state = state.copy(weather = card)
            }
            code
        }
        current()
        fun describe(result: Result<Int>?, absent: String) = result?.fold(
            { if (it == 0) "응답 0" else "응답 1(새 데이터 없음)" },
            { it.message ?: "실패" }) ?: absent
        val homeText = describe(home, if (PhoneLocation.allowed(context)) "요청 안 함" else "위치 권한 필요")
        val detailText = if (detail == null) "요청 안 함" else describe(detail,
            if (weatherWidgetEnabled == false) "안경 상세 날씨 위젯이 꺼져 있습니다" else "요청 안 함")
        val message = "홈: $homeText · 상세: $detailText" +
            (if (detail != null) " · 카드 ${if (identityRegistered) "등록 확인($identity)" else "ID 미확인"}" else "") +
            (if (config?.isFailure == true) " · Dashboard 조회 실패" else "") + " · 실제 안경 표시 확인 필요"
        requests.diagnostic("weatherCmd=weather_update stage=finished dashboardRead=${config?.isSuccess} " +
            "widgetEnabled=$weatherWidgetEnabled detailRequested=$detailRequested cardPrepared=${prepared.card != null} " +
            "cardResult=${detail?.getOrNull() ?: "none"} locationId=$identity identityRegistered=$identityRegistered")
        val complete = config?.isFailure != true && home?.isFailure != true && detail?.isFailure != true &&
            (!detailRequested || identityRegistered)
        return JSONObject().put("sent", "weather").put("complete", complete)
            .put("homeResult", home?.getOrNull() ?: JSONObject.NULL)
            .put("cardResult", detail?.getOrNull() ?: JSONObject.NULL)
            .put("cardIdentity", identity).put("cardIdentityRegistered", identityRegistered).put("readBack", false)
            .put("message", message)
    }
    private fun weatherAck(command: String, data: String): Int {
        val raw = launcher(command, data).optJSONObject("payload")?.opt("value")
        val code = (raw as? Number)?.toInt() ?: -1
        check(raw is Number && raw.toDouble() == code.toDouble() && (code == 0 || code == 1)) {
            when (code) {
                2 -> "기기 네트워크 오류(2)"
                3 -> "기기 서비스 오류(3)"
                4 -> "기기 권한 오류(4)"
                else -> "기기 결과 미확인($code)"
            }
        }
        return code
    }
    fun pushClock(): JSONObject = launcher("clock_update", JSONArray().put(JSONObject().put("location", "현지 시간")
        .put("location_id", ZoneId.systemDefault().id).put("timezone", ZoneId.systemDefault().id).put("offset", ZonedDateTime.now().offset.totalSeconds)).toString())
    fun launcher(command: String, data: String, timestamp: String = (System.currentTimeMillis() / 1000).toString()): JSONObject {
        return checkNotNull(requests.request(15, 18, JSONObject().put("cmd", command).put("payload", JSONObject()
            .put("value", 0).put("mode", 0).put("data", data).put("ts", timestamp))) { type, body -> type == 19 && body.optString("cmd") == command })
    }
    fun tool(name: String, args: JSONObject, prepare: ContentMutationPrepared? = null): JSONObject = when (name) {
        "todo_read" -> JSONObject().put("items", JSONArray(events(1))).put("localItems", JSONArray(state.todos))
        "todo_add", "todo_update", "todo_delete" -> todo(name.substringAfter('_'), args, prepare = prepare)
        "schedule_read" -> JSONObject().put("items", JSONArray(events(0)))
        "schedule_add", "schedule_update", "schedule_delete" -> schedule(name.substringAfter('_'), args, prepare = prepare)
        "weather_search_cities" -> searchCities(args.getString("query"))
        "weather_current" -> currentWeather()
        "location_current" -> phoneLocation.current()
        "weather_get" -> cityWeather(args.getJSONObject("city"))
        "weather_push" -> pushWeather()
        "dashboard_read" -> dashboard()
        "dashboard_update" -> layout(args.getInt("mode"), args.getJSONArray("widgets").ints())
        else -> error("구현되지 않은 기기 도구: $name")
    }
    fun observe(type: Int, body: JSONObject) {
        if (type !in setOf(4,10)) return
        val target = receiptTarget() ?: return
        val updates = if (type == 4) listOf(body) else {
            val array = body.optJSONArray("eventList") ?: return
            (0 until array.length()).mapNotNull { array.optJSONObject(it) }
        }
        val reports = updates.mapNotNull { todoReport(it, type == 4) }
            .groupBy { it.id }.values.mapNotNull { it.singleOrNull() }
        if (reports.isEmpty()) return
        // The receiver runs on main; share the existing device worker with mutations and reads.
        // This task only reads/writes the local cache, never sends a device command.
        requests.perform({
            check(receiptTarget() == target)
            val cached = cachedTodos(target.device)
            var modified = false
            for (report in reports) {
                val old = cached.singleOrNull { strictLong(it.opt("eventID")) == report.id } ?: continue
                val stamp = todoStamp(old) ?: continue
                if (!TodoStatusObservation.accepts(stamp, report)) continue
                report.status?.let { old.put("status", it) }
                report.important?.let { old.put("isImportant", it) }
                old.put("lastModifiedTime", TodoStatusObservation.seconds(report.modified))
                old.put("syncState", "confirmed_by_glasses")
                modified = true
            }
            if (modified) {
                check(receiptTarget() == target)
                cache(cached, target.device)
                publishTodos(target, cached)
            }
            modified
        }) { result ->
            if (receiptTarget() == target && result.getOrNull() == true) changed()
        }
    }
    fun close() { phoneCalendar.observe(false); weatherWorker.shutdownNow(); http.dispatcher.cancelAll(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }
    private fun get(url: String): JSONObject = http.newCall(Request.Builder().url(url).build()).execute().use { response ->
        check(response.isSuccessful) { "날씨 요청 실패: HTTP ${response.code}" }; JSONObject(checkNotNull(response.body).string())
    }
    private fun icon(code: Int, day: Boolean): Int = when (code) {
        0 -> if (day) 100 else 150; 1 -> if (day) 103 else 153; 2 -> if (day) 101 else 151; 3 -> 104
        45,48 -> 501; 51,53,55 -> 309; 56,57,66,67 -> 313; 61 -> 305; 63 -> 306; 65 -> 307
        71 -> 400; 73 -> 401; 75,77 -> 402; 80 -> if (day) 300 else 350; 81,82 -> if (day) 301 else 351
        85,86 -> if (day) 407 else 457; 95,97 -> 302; 96,99 -> 304; else -> 104
    }
    private fun description(code: Int) = when (code) { 0 -> "맑음"; 1,2 -> "구름 많음"; 3 -> "흐림"; 45,48 -> "안개"; in 51..67, in 80..82 -> "비"; in 71..77,85,86 -> "눈"; in 95..99 -> "뇌우"; else -> "날씨" }
}
internal fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else List(length()) { getJSONObject(it) }
internal fun JSONArray?.ints(): List<Int> = if (this == null) emptyList() else List(length()) { getInt(it) }
