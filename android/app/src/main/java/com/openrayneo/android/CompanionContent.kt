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
    val weatherCities: List<JSONObject> = emptyList(), val weather: JSONObject? = null, val automaticWeather: Boolean = false,
    val homeWeather: JSONObject? = null, val weatherBindings: List<JSONObject> = emptyList(),
    val weatherCards: List<JSONObject> = emptyList(), val weatherStatus: String = "날씨 동기화 대기")

/** Device-backed content shared by manual pages, model tools and the local Agent API. */
internal class CompanionContent(private val context: Context, private val requests: GlassesRequests,
    private val address: () -> String?, private val changed: () -> Unit,
    private val weatherIdle: () -> Boolean = { true }) {
    @Volatile var state = CompanionContentState(); private set
    private val phoneLocation = PhoneLocation(context)
    private val local = context.getSharedPreferences("device-content", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private fun device() = checkNotNull(address()) { "먼저 안경을 완전히 연결하세요" }
    private fun cacheKey() = "todos:" + device()
    private fun cachedTodos() = JSONArray(local.getString(cacheKey(), "[]")).objects()
    private fun cache(items: List<JSONObject>) { check(local.edit().putString(cacheKey(), JSONArray(items).toString()).commit()) }
    @Volatile private var weatherAttemptAt = 0L
    @Volatile private var weatherRetryDelay = 30 * 60_000L
    @Volatile private var linkRevision = 0L
    private val weatherSettingsRevision = java.util.concurrent.atomic.AtomicLong()
    private val weatherWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val weatherMain = android.os.Handler(android.os.Looper.getMainLooper())
    private var initialDeviceSyncFinished = false
    // Stock 1.0.7.15 DashboardRefreshCoordinator -> sendRefreshRequestMessage:
    // Launcher type 19, cmd weather_request/current_weather_request, value=0,
    // mode=0, data="". This is a request, not an update ACK.
    private var peerHomePending = false
    private var peerCitiesPending = false
    private var peerWeatherLastStart = 0L

    fun observeWeatherRequest(type: Int, body: JSONObject) {
        if (type != 19 || address() == null) return
        val command = body.optString("cmd")
        if (command != "weather_request" && command != "current_weather_request") return
        val payload = body.optJSONObject("payload") ?: return
        if (payload.opt("value") != 0 || payload.opt("mode") != 0 || payload.opt("data") != "") return
        if (!state.automaticWeather) return // preserve the explicit automatic-refresh opt-out
        if (command == "weather_request") peerCitiesPending = true else peerHomePending = true
        // Dispatch after the receive/matcher has finished, not inside it.
        weatherMain.post { pollPeerWeather() }
    }

    /** Coalesce one pending bit per stock request for this authenticated link.
     * Fetch fresh data when permitted; do not discard a request merely because
     * initialization or an interactive session lasts longer than 30 seconds. */
    fun pollPeerWeather() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!peerHomePending && !peerCitiesPending) return
        if (address() == null || !state.automaticWeather) {
            peerHomePending = false; peerCitiesPending = false; return
        }
        if (!initialDeviceSyncFinished || state.busy || !weatherIdle() ||
            (peerWeatherLastStart != 0L && now - peerWeatherLastStart < 5_000L)) return
        // A detailed-card request must not wait for a GPS fix or a separate
        // home forecast. Drain detail first; keep the independent home request.
        val cities = peerCitiesPending
        val home = !cities && peerHomePending
        if (cities) peerCitiesPending = false
        if (home) peerHomePending = false
        peerWeatherLastStart = now
        syncWeather(home = home, cities = cities, automatic = true, peerRequested = true)
    }

    private fun bindings(id: String): List<JSONObject> {
        local.getString("weatherBindings:$id", null)?.let { return JSONArray(it).objects() }
        // Migrate the old single selection without treating GPS ID 0 as a city slot.
        val old = local.getString("weatherCity:$id", null)?.let(::JSONObject) ?: return emptyList()
        return if (old.optBoolean("current")) emptyList() else listOf(
            JSONObject(old.toString()).put("slot", old.getLong("id").toString()))
    }
    fun connected() {
        initialDeviceSyncFinished = false
        val id = device()
        val old = local.getString("weatherCard:$id", null)?.let(::JSONObject)
        val oldCity = local.getString("weatherCity:$id", null)?.let(::JSONObject)
        val cards = local.getString("weatherCards:$id", null)?.let { JSONArray(it).objects() }
            ?: if (old != null && oldCity?.optBoolean("current") == false) listOf(old) else emptyList()
        val home = local.getString("homeWeather:$id", null)?.let(::JSONObject)
            ?: old?.takeIf { oldCity?.optBoolean("current") == true }
        state = state.copy(automaticWeather = local.getBoolean("weatherAutomatic:$id", true),
            weather = cards.lastOrNull(), weatherBindings = bindings(id), weatherCards = cards, homeWeather = home)
        changed()
    }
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
        if (!enabled) { peerHomePending = false; peerCitiesPending = false }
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
        // Do not poll GPS without permission. Still read the actual layout once and sync saved cities.
        if (!force && !PhoneLocation.allowed(context) && state.weatherBindings.isEmpty() && state.dashboard != null) return
        syncWeather(automatic = true)
    }
    fun refresh() = run { dashboard(); events(1); events(0); JSONObject().put("readBack", true) }
    fun disconnected() {
        linkRevision++; weatherSettingsRevision.incrementAndGet(); initialDeviceSyncFinished = false; weatherAttemptAt = 0; weatherRetryDelay = 30 * 60_000L
        peerHomePending = false; peerCitiesPending = false; peerWeatherLastStart = 0
        state = CompanionContentState(); changed()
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
    fun execute(name: String, args: JSONObject, completion: (Result<JSONObject>) -> Unit) = execute({ tool(name, args) }, completion)

    fun dashboard(): JSONObject {
        val id = device(); val revision = linkRevision
        val response = launcher("dashboard_config", "", "0")
        val raw = response.getJSONObject("payload").get("data")
        val config = if (raw is JSONObject) raw else JSONObject(raw.toString())
        check(address() == id && linkRevision == revision) { "안경 연결이 변경되어 이전 Dashboard 응답 폐기" }
        state = state.copy(dashboard = config); return config
    }
    fun layout(mode: Int, widgets: List<Int>): JSONObject {
        require(mode in 0..2 && widgets.size in 1..5 && widgets.distinct().size == widgets.size)
        val previous = dashboard()
        launcher("dashboard_update", JSONObject().put("simple_mode", mode).put("widgets", JSONArray(widgets)).toString())
        val added = widgets.filter { id -> id !in previous.optJSONArray("widgets").ints() }
        // Layout writes are independent of city content. A later explicit/automatic weather
        // sync reads the resulting configuration before sending the full city batch.
        if (1 in added) weatherAttemptAt = 0L
        if (6 in added) pushClock()
        val actual = dashboard()
        val same = actual.optInt("simple_mode") == mode && actual.optJSONArray("widgets").ints() == widgets
        return JSONObject().put("readBack", same).put("config", actual).put("message", if (same) "홈 레이아웃이 재조회로 확인됨" else "기기 레이아웃이 요청과 다릅니다. 위젯 콘텐츠가 설정되었는지 확인하세요")
    }
    fun events(eventType: Int): List<JSONObject> {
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
        if (eventType == 1) {
            val completed = cachedTodos().filter { it.optInt("status") == 1 && rows.none { row -> row.getLong("eventID") == it.getLong("eventID") } }
            cache(rows + completed); state = state.copy(todos = rows + completed)
        } else state = state.copy(schedules = rows)
        return rows
    }
    fun todo(action: String, args: JSONObject): JSONObject {
        val key = "mutation:" + device() + ":" + args.optString("request_id").ifBlank { UUID.randomUUID().toString() }
        local.getString(key, null)?.let { saved ->
            val old = JSONObject(saved); return JSONObject().put("eventID", old.getLong("id")).put("duplicate", true)
                .put("items", JSONArray(events(1))).put("readBack", false).put("message", "같은 요청이 이미 전송되었습니다. 재조회 결과로 확인하세요. 중복 변경은 없습니다")
        }
        val before = events(1)
        val old = cachedTodos().firstOrNull { it.getLong("eventID") == args.optLong("event_id", -1) }
        val now = System.currentTimeMillis()
        val id = if (action == "add") {
            val reserved = cachedTodos().map { it.getLong("eventID") }.toSet()
            (80000L until 90000L).firstOrNull { it !in reserved } ?: error("휴대폰 로컬 할 일 ID가 모두 소진됨")
        } else checkNotNull(old) { "해당 할 일을 찾을 수 없습니다. 먼저 목록을 읽으세요" }.getLong("eventID")
        val target = if (action == "add") JSONObject().put("eventType", 1).put("eventID", id).put("createTime", now)
            .put("title", args.getString("title")).put("isImportant", args.optBoolean("important")).put("status", 0).put("eventSource", 0)
            else JSONObject(old.toString())
        if (args.has("title")) { require(args.getString("title").isNotBlank()); target.put("title", args.getString("title")) }
        if (args.has("important")) target.put("isImportant", args.getBoolean("important"))
        if (args.has("completed")) target.put("status", if (args.getBoolean("completed")) 1 else 0)
        target.put("lastModifiedTime", now / 1000)
        check(local.edit().putString(key, JSONObject().put("id", id).put("action", action).put("item", target).toString()).commit())
        target.put("syncState", "outcome_unknown")
        cache(cachedTodos().filter { it.getLong("eventID") != id } + target)
        if (action == "delete") requests.request(22, 7, JSONObject().put("eventType", 1).put("todoTotal", 1).put("eventIDList", JSONArray().put(id)), wait = false)
        else {
            requests.request(22, 2, JSONObject(target.toString()).apply { remove("syncState") }, wait = false)
            if (action == "update" && args.has("completed")) {
                val pending = (before.filter { it.getLong("eventID") != id } + target).filter { it.optInt("status") != 1 }
                if (pending.isEmpty() || old?.optInt("status") == 1 && !args.getBoolean("completed"))
                    requests.request(22, 6, JSONObject().put("total", pending.size).put("isLastBatch", true).put("eventList", JSONArray(pending.map { JSONObject(it.toString()).apply { remove("syncState") } })), wait = false)
            }
        }
        val actual = events(1); val found = actual.firstOrNull { it.getLong("eventID") == id }
        val confirmed = if (action == "delete") before.any { it.getLong("eventID") == id } && found == null
            else found?.let { it.optString("title") == target.optString("title") && it.optInt("status") == target.optInt("status") && it.optBoolean("isImportant") == target.optBoolean("isImportant") } == true
        if (action == "delete" && confirmed) cache(cachedTodos().filter { it.getLong("eventID") != id })
        return JSONObject().put("eventID", id).put("readBack", confirmed).put("pendingRemoved", old != null && found == null)
            .put("items", JSONArray(state.todos)).put("message", if (confirmed) "할 일이 재조회로 확인됨" else "할 일 변경을 전송했습니다. 미완료 목록은 재조회했지만 결과는 추가 확인이 필요합니다")
    }
    fun schedule(action: String, args: JSONObject): JSONObject {
        val mutationKey = "scheduleMutation:" + device() + ":" + args.optString("request_id").ifBlank { UUID.randomUUID().toString() }
        local.getString(mutationKey, null)?.let { prior ->
            return JSONObject().put("eventID", prior.toLong()).put("duplicate", true).put("readBack", false)
                .put("items", JSONArray(events(0))).put("message", "해당 요청은 이미 전송되었습니다. 일정 목록을 확인하세요. 중복 기록은 없습니다")
        }
        val items = events(0).map { JSONObject(it.toString()) }.toMutableList()
        val id = if (action == "add") generateSequence(System.currentTimeMillis()) { it + 1 }.first { id -> items.none { it.getLong("eventID") == id } }
            else args.getLong("event_id")
        val existing = items.firstOrNull { it.getLong("eventID") == id }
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
        check(local.edit().putString(mutationKey, id.toString()).commit())
        requests.request(22, 5, JSONObject().put("scheduleTotal", items.size).put("isLastBatch", true).put("eventList", JSONArray(items)), wait = false)
        val actual = events(0); val row = actual.firstOrNull { it.getLong("eventID") == id }
        val confirmed = if (action == "delete") row == null else row != null && listOf("title", "startTime", "endTime").all { row.opt(it) == target.opt(it) }
        return JSONObject().put("eventID", id).put("readBack", confirmed).put("items", JSONArray(actual))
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
        state = state.copy(weatherCities = cities)
        return JSONObject().put("results", JSONArray(cities))
    }
    /** The phone's position as a weather city, named by the system geocoder (e.g. 강남구) when it can. */
    fun currentCity(): JSONObject {
        val location = phoneLocation.current()
        val latitude = location.getDouble("latitude"); val longitude = location.getDouble("longitude")
        val place = if (!android.location.Geocoder.isPresent()) null else runCatching {
            @Suppress("DEPRECATION")
            android.location.Geocoder(context, java.util.Locale.KOREAN).getFromLocation(latitude, longitude, 1)?.firstOrNull()
        }.getOrNull()
        val name = place?.run { subLocality ?: locality ?: subAdminArea ?: adminArea } ?: "현재 위치"
        return JSONObject().put("id", 0L).put("name", name).put("latitude", latitude).put("longitude", longitude).put("current", true)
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
     * hourly/daily data, reverse geocoding, or a selected city. */
    private fun fetchHomeWeather(): JSONObject {
        val location = phoneLocation.current()
        val latitude = location.getDouble("latitude"); val longitude = location.getDouble("longitude")
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        val response = get("https://api.open-meteo.com/v1/forecast?latitude=$latitude&longitude=$longitude&current=temperature_2m,weather_code,is_day&temperature_unit=celsius&timezone=auto")
        val current = response.getJSONObject("current")
        val code = current.getInt("weather_code")
        val day = current.getInt("is_day")
        check(day in 0..1) { "현재 날씨의 주야간 구분 오류" }
        return JSONObject().put("location", "현재 위치")
            .put("temp", kotlin.math.round(current.getDouble("temperature_2m")).toInt())
            .put("icon", icon(code, day == 1)).put("des", description(code))
            .put("fetchedAt", System.currentTimeMillis())
    }
    private fun fetchWeatherCard(city: JSONObject): JSONObject {
        val latitude = city.getDouble("latitude"); val longitude = city.getDouble("longitude")
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        val response = forecast(latitude, longitude)
        val current = response.getJSONObject("current"); val day = current.optInt("is_day", 1) == 1
        val hourly = response.getJSONObject("hourly"); val data = JSONObject()
        val currentTime = LocalDateTime.parse(current.getString("time"))
        val times = hourly.getJSONArray("time")
        val first = (0 until times.length()).lastOrNull { LocalDateTime.parse(times.getString(it)) <= currentTime }
            ?: error("현재 시각에 해당하는 시간별 예보 없음")
        val indices = (first until times.length()).take(5)
        check(indices.size == 5) { "시간별 예보가 충분하지 않습니다" }
        val wireTime = java.time.format.DateTimeFormatter.ofPattern("ha", java.util.Locale.US)
        for (index in indices) {
            val time = LocalDateTime.parse(times.getString(index)).format(wireTime).lowercase(java.util.Locale.US)
            check(!data.has(time)) { "시간별 예보의 표시 시간이 중복됩니다" }
            data.put(time, JSONArray().put(kotlin.math.round(hourly.getJSONArray("temperature_2m").getDouble(index)).toInt())
                .put(icon(hourly.getJSONArray("weather_code").getInt(index), hourly.getJSONArray("is_day").getInt(index) == 1)))
        }
        val daily = response.getJSONObject("daily")
        val card = JSONObject().put("location", city.getString("name")).put("location_id", city.optString("slot", city.getLong("id").toString()))
            .put("temp", kotlin.math.round(current.getDouble("temperature_2m")).toInt()).put("icon", icon(current.getInt("weather_code"), day))
            .put("des", description(current.getInt("weather_code"))).put("temp_range", "${kotlin.math.round(daily.getJSONArray("temperature_2m_max").getDouble(0)).toInt()}°/${kotlin.math.round(daily.getJSONArray("temperature_2m_min").getDouble(0)).toInt()}°")
            .put("hourly", data)
        return card.put("fetchedAt", System.currentTimeMillis())
    }
    private fun checkWeatherSession(id: String, revision: Long, settingsRevision: Long) {
        check(address() == id && revision == linkRevision && settingsRevision == weatherSettingsRevision.get()) {
            "안경 연결 또는 날씨 설정이 바뀌어 이전 요청 취소"
        }
    }
    private fun saveCity(city: JSONObject, slot: String? = null) {
        val id = device()
        require(!city.optBoolean("current"))
        val chosen = slot ?: city.getLong("id").toString()
        require(chosen.isNotBlank() && (slot != null || chosen != "0"))
        require(city.getDouble("latitude") in -90.0..90.0 && city.getDouble("longitude") in -180.0..180.0)
        val previous = bindings(id)
        val replacement = JSONObject(city.toString()).put("slot", chosen)
            .put("pendingAdd", slot == null)
        val updated = if (previous.any { it.optString("slot") == chosen })
            previous.map { if (it.optString("slot") == chosen) replacement else it }
        else previous + replacement
        check(local.edit().putString("weatherBindings:$id", JSONArray(updated).toString()).commit())
        weatherSettingsRevision.incrementAndGet()
        state = state.copy(weatherBindings = updated)
    }
    /** Existing unknown city IDs require an explicit user binding; never overwrite
     * an unknown full-list entry merely because a provider ID was selected. */
    fun selectWeatherCity(city: JSONObject, slot: String? = null) {
        check(!state.busy)
        saveCity(city, slot)
        syncWeather(home = false)
    }
    private data class PreparedWeather(val home: Result<JSONObject>?, val cities: Result<List<Pair<String, Result<JSONObject>>>>?)
    private data class WeatherPreflight(val home: Result<Int>?, val config: Result<JSONObject>?)
    private fun prepareHome(home: Boolean, current: () -> Unit): Result<JSONObject>? =
        if (home) runCatching { current(); fetchHomeWeather() } else null

    private fun prepareCities(cityList: List<JSONObject>, config: Result<JSONObject>?, allowCityAddition: Boolean,
                              current: () -> Unit): Result<List<Pair<String, Result<JSONObject>>>>? {
        if (cityList.isEmpty()) return null
        val result = runCatching {
            current()
            val before = checkNotNull(config).getOrThrow()
            check(before.optJSONArray("widgets")?.ints()?.contains(1) != false) { "안경 상세 날씨 위젯이 꺼져 있습니다" }
            val slots = cityList.map { it.getString("slot") }
            val authorized = if (allowCityAddition) cityList.filter { it.optBoolean("pendingAdd") }
                .map { it.getString("slot") }.toSet() else emptySet()
            val needed = StockWeatherCityPlan.forFetch(cityIDs(before), slots, authorized)
            val bySlot = cityList.associateBy { it.getString("slot") }
            // Plan from the actual Dashboard first; deleted or unauthorized
            // local bindings never cause network requests. Revalidate the
            // entire identity vector again before the final wire update.
            needed.map { slot ->
                current()
                slot to runCatching { fetchWeatherCard(bySlot.getValue(slot)) }
            }
        }
        return result.takeUnless { it.getOrNull()?.isEmpty() == true }
    }

    /** Manual/automatic fetches run outside the serialized Bluetooth request queue.
     * Home is sent before preflighting and fetching the required detail cards. */
    fun syncWeather(home: Boolean = true, cities: Boolean = true, automatic: Boolean = false, peerRequested: Boolean = false) {
        check(!state.busy) { "현재 안경 작업을 기다리세요" }
        val id = device(); val revision = linkRevision; val settings = weatherSettingsRevision.get()
        val selected = if (cities) bindings(id) else emptyList()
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
        fun defer(homePending: Boolean): Boolean {
            if (!automatic || weatherIdle()) return false
            if (peerRequested) {
                peerHomePending = peerHomePending || homePending
                peerCitiesPending = peerCitiesPending || cities
            }
            weatherAttemptAt = 0L
            state = state.copy(busy = false, notice = "안경 사용 중 · 날씨 자동 동기화 유예"); changed()
            return true
        }
        fun finish(result: Result<JSONObject>) {
            if (!active()) return
            val message = result.fold({ it.optString("message") }, { it.message ?: "날씨 동기화 실패" })
            weatherRetryDelay = if (result.getOrNull()?.optBoolean("complete") == true) 30 * 60_000L else 2 * 60_000L
            if (!home || !cities) weatherAttemptAt = 0L
            state = state.copy(busy = false, notice = message, weatherStatus = message)
            changed()
        }
        fun sendFinal(prepared: PreparedWeather, sentHome: Result<Int>?, homePending: Boolean,
                      preflightConfig: Result<JSONObject>? = null) {
            if (!active() || defer(homePending)) return
            requests.perform({
                current()
                sendPreparedWeather(prepared, id, revision, settings, allowCityAddition = !peerRequested,
                    cityRequested = cities, sentHome = sentHome, preflightConfig = preflightConfig)
            }, ::finish)
        }
        weatherWorker.execute {
            val homeCard = prepareHome(home && PhoneLocation.allowed(context), ::current)
            weatherMain.post {
                if (!active() || defer(home)) return@post
                if (selected.isEmpty()) {
                    // A home-only/no-binding request needs no preflight.
                    sendFinal(PreparedWeather(homeCard, null), null, home)
                    return@post
                }
                requests.perform({
                    current()
                    val homeResult = sendHomeWeather(homeCard, id, revision, settings)
                    current()
                    WeatherPreflight(homeResult, runCatching { dashboard() })
                }) { result ->
                    if (!active()) return@perform
                    val before = result.getOrElse { finish(Result.failure(it)); return@perform }
                    if (defer(false)) return@perform
                    weatherWorker.execute {
                        val cards = prepareCities(selected, before.config, !peerRequested, ::current)
                        weatherMain.post { sendFinal(PreparedWeather(null, cards), before.home, false, before.config) }
                    }
                }
            }
        }
    }
    /** Agent weather_get retains the existing API: query and configure a named city. */
    fun weather(city: JSONObject): JSONObject {
        val id = device(); val revision = linkRevision; val settings = weatherSettingsRevision.get()
        val card = fetchWeatherCard(city)
        checkWeatherSession(id, revision, settings)
        if (city.optBoolean("current")) {
            check(local.edit().putString("homeWeather:$id", card.toString()).commit())
            state = state.copy(homeWeather = card)
        } else {
            saveCity(city, city.optString("slot").takeIf { it.isNotBlank() })
            state = state.copy(weather = card)
        }
        return JSONObject().put("weather", card)
    }
    fun refreshWeather(): JSONObject = pushWeather()
    /** Agent compatibility: refresh rather than rebasing stale cached timestamps. */
    fun pushWeather(): JSONObject {
        val id = device(); val revision = linkRevision; val settings = weatherSettingsRevision.get()
        fun current() = checkWeatherSession(id, revision, settings)
        val selected = bindings(id)
        val home = sendHomeWeather(prepareHome(PhoneLocation.allowed(context), ::current), id, revision, settings)
        current()
        val config = if (selected.isNotEmpty()) runCatching { dashboard() } else null
        val cards = prepareCities(selected, config, true, ::current)
        current()
        return sendPreparedWeather(PreparedWeather(null, cards), id, revision, settings,
            allowCityAddition = true, cityRequested = true, sentHome = home, preflightConfig = config)
    }
    private fun cityIDs(config: JSONObject): List<String> {
        val data = config.optJSONObject("widgets_data")
        val weather = data?.optJSONObject("weather")
        val ids = weather?.optJSONArray("location_ids")
        if (ids == null) {
            // Stock 1.0.7.15 serializer 0x107a12d0 omits the whole widget entry
            // when its identity vector is empty (0x107a12e6..0x107a130e).
            // A valid widgets_data object with no weather key is therefore an
            // empty identity list, even when the weather widget is enabled.
            // Do NOT interpret a missing/malformed entire snapshot or malformed
            // present weather entry as empty; that could erase existing cards.
            val widgets = config.optJSONArray("widgets")
            check(widgets != null && (data != null && !data.has("weather") ||
                !config.has("widgets_data") && 1 !in widgets.ints())) {
                "날씨 위젯의 기존 도시 ID를 읽지 못했습니다"
            }
            return emptyList()
        }
        return List(ids.length()) { index ->
            val raw = ids.get(index)
            check(raw is String || raw is Number) { "날씨 도시 ID 형식 미확인" }
            raw.toString().also { check(it.isNotBlank()) }
        }
    }
    private fun sendHomeWeather(prepared: Result<JSONObject>?, id: String, revision: Long, settings: Long): Result<Int>? =
        prepared?.mapCatching { card ->
            checkWeatherSession(id, revision, settings)
            val wire = JSONObject().put("location", card.getString("location"))
                .put("temp", card.getInt("temp")).put("icon", card.getInt("icon"))
            check(local.edit().putString("homeWeather:$id", card.toString()).commit())
            state = state.copy(homeWeather = card)
            weatherAck("current_weather_update", wire.toString())
        }

    private fun sendPreparedWeather(prepared: PreparedWeather, id: String, revision: Long, settings: Long,
                                    allowCityAddition: Boolean, cityRequested: Boolean,
                                    sentHome: Result<Int>? = null, preflightConfig: Result<JSONObject>? = null): JSONObject {
        fun current() = checkWeatherSession(id, revision, settings)
        current()
        // Home is independent of Dashboard readback, including slow city forecasts.
        val home = sentHome ?: sendHomeWeather(prepared.home, id, revision, settings)
        current()
        // A home-only response has no dependency on dashboard configuration.
        // A city update still requires a fresh snapshot to protect existing IDs.
        val config = if (!cityRequested) null
            else if (prepared.cities?.isSuccess == true || preflightConfig == null) runCatching { dashboard() }
            else preflightConfig // no possible city write: do not repeat a failed/empty preflight
        val configuredCount = config?.getOrNull()?.let { snapshot ->
            runCatching { cityIDs(snapshot).size }.getOrNull()
        }
        val weatherWidgetEnabled = config?.getOrNull()?.optJSONArray("widgets")?.ints()?.contains(1)
        var identityReadBack = false
        val cities = prepared.cities?.mapCatching { cards ->
            current()
            val before = checkNotNull(config).getOrThrow()
            // Stock 1.0.7.15 DashboardManager 0x105daa14..0x105daa42
            // ignores detail weather when widget 1 is disabled. Preserve pending
            // user selections rather than transmitting data that cannot apply.
            check(weatherWidgetEnabled != false) { "안경 상세 날씨 위젯이 꺼져 있습니다" }
            val byID = cards.toMap()
            val existing = cityIDs(before)
            val authorized = if (allowCityAddition) bindings(id).filter { it.optBoolean("pendingAdd") }
                .map { it.getString("slot") }.toSet() else emptySet()
            // Only explicit pending selections may be registered by a periodic
            // retry; peer-triggered requests themselves never add new identities.
            requests.diagnostic("weatherCmd=weather_update stage=plan existingCount=${existing.size} bindingCount=${cards.size} pendingAuthorizedCount=${authorized.size}")
            val expected = StockWeatherCityPlan.ordered(existing, cards.map { it.first }, authorized)
            // Still fail closed when any required card is missing or failed. Never
            // send a shortened identity vector; ignore failures only outside it.
            val ordered = expected.map { byID.getValue(it).getOrThrow() }
            // Retain the complete planned forecast even if transport rejects it.
            check(local.edit().putString("weatherCards:$id", JSONArray(ordered).toString()).commit())
            state = state.copy(weather = ordered.lastOrNull(), weatherCards = ordered)
            val wire = JSONArray(ordered.map { JSONObject(it.toString()).apply { remove("fetchedAt") } })
            requests.diagnostic("weatherCmd=weather_update stage=prepared cityCount=${ordered.size}")
            val code = weatherAck("weather_update", wire.toString())
            current()
            identityReadBack = runCatching { cityIDs(dashboard()) == expected }.getOrDefault(false)
            current()
            if (identityReadBack) {
                val stored = bindings(id)
                if (stored.any { it.optBoolean("pendingAdd") && it.optString("slot") in expected }) {
                    val confirmed = stored.map { binding ->
                        if (binding.optString("slot") in expected)
                            JSONObject(binding.toString()).apply { remove("pendingAdd") }
                        else binding
                    }
                    check(local.edit().putString("weatherBindings:$id", JSONArray(confirmed).toString()).commit())
                    state = state.copy(weatherBindings = confirmed)
                }
            }
            code
        }
        current()
        fun describe(result: Result<Int>?, absent: String) = result?.fold(
            { if (it == 0) "응답 0" else "응답 1(새 데이터 없음)" },
            { it.message ?: "실패" }) ?: absent
        val homeText = describe(home, if (PhoneLocation.allowed(context)) "요청 안 함" else "위치 권한 필요")
        val cityText = describe(cities, if (!cityRequested) "요청 안 함" else if (weatherWidgetEnabled == false) "안경 상세 날씨 위젯이 꺼져 있습니다" else checkNotNull(config).fold({ snapshot ->
            runCatching { cityIDs(snapshot) }.fold({ ids ->
                if (ids.isEmpty()) "등록된 도시 없음 · 날씨 탭에서 도시를 선택하세요"
                else "안경 기존 도시 ${ids.size}개 미연결 · 날씨 탭에서 기존 도시와 지역을 연결하세요"
            }, { it.message ?: "도시 ID 미확인" })
        }, { "Dashboard 조회 실패" }))
        val message = "홈: $homeText · 도시: $cityText" +
            (if (cities != null) " · 도시 ID ${if (identityReadBack) "재조회 일치" else "미확인"}" else "") +
            (if (config?.isFailure == true) " · Dashboard 조회 실패" else "") + " · 실제 안경 표시 확인 필요"
        val noConfiguredCities = cityRequested && cities == null && configuredCount == 0
        requests.diagnostic("weatherCmd=weather_update stage=finished dashboardRead=${config?.isSuccess} widgetEnabled=$weatherWidgetEnabled configuredCount=$configuredCount cityRequested=$cityRequested cityPrepared=${prepared.cities != null} cityResult=${cities?.getOrNull() ?: "none"} identityReadBack=$identityReadBack")
        val complete = config?.isFailure != true && home?.isFailure != true && cities?.isFailure != true &&
            (!cityRequested || noConfiguredCities || cities != null && identityReadBack)
        return JSONObject().put("sent", "weather").put("complete", complete)
            .put("homeResult", home?.getOrNull() ?: JSONObject.NULL)
            .put("cityResult", cities?.getOrNull() ?: JSONObject.NULL)
            .put("cityIdentityReadBack", identityReadBack).put("readBack", false)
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
    fun tool(name: String, args: JSONObject): JSONObject = when (name) {
        "todo_read" -> JSONObject().put("items", JSONArray(events(1))).put("localItems", JSONArray(state.todos))
        "todo_add", "todo_update", "todo_delete" -> todo(name.substringAfter('_'), args)
        "schedule_read" -> JSONObject().put("items", JSONArray(events(0)))
        "schedule_add", "schedule_update", "schedule_delete" -> schedule(name.substringAfter('_'), args)
        "weather_search_cities" -> searchCities(args.getString("query"))
        "weather_current" -> currentWeather()
        "location_current" -> phoneLocation.current()
        "weather_get" -> weather(args.getJSONObject("city"))
        "weather_push" -> pushWeather()
        "dashboard_read" -> dashboard()
        "dashboard_update" -> layout(args.getInt("mode"), args.getJSONArray("widgets").ints())
        else -> error("구현되지 않은 기기 도구: $name")
    }
    fun observe(type: Int, body: JSONObject) {
        if (type !in setOf(4,10) || address() == null) return
        val updates = if (type == 4) listOf(body) else body.optJSONArray("eventList").objects()
        val cached = cachedTodos().toMutableList()
        for (update in updates) {
            val old = cached.firstOrNull { it.optLong("eventID") == update.optLong("eventID", -1) } ?: continue
            listOf("status", "isImportant", "lastModifiedTime").forEach { if (update.has(it)) old.put(it, update.opt(it)) }
            if (old.optString("syncState") != "outcome_unknown") old.put("syncState", "confirmed_by_glasses")
        }
        cache(cached); state = state.copy(todos = cached); changed()
    }
    fun close() { weatherWorker.shutdownNow(); http.dispatcher.cancelAll(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }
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
