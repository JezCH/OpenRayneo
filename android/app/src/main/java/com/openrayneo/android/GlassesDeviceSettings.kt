// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

internal data class DeviceSettingsState(val status: JSONObject = JSONObject(), val settings: JSONObject = JSONObject(),
    val loaded: Boolean = false, val busy: Boolean = false,
    /** True only while a setting write is in progress; a read-only readback keeps it false so a
     * surface that already holds its own facts is not held back by that read (A01). */
    val mutating: Boolean = false, val notice: String = "안경 연결 후 설정 읽기",
    val readback: DeviceReadback = DeviceReadback.NONE,
    val initialization: DeviceInitialization = DeviceInitialization(),
    val offlineRecordings: NativeOfflineRecordingList? = null,
    val offlineRecordingNotice: String = "목록 미조회",
    val offlineImportBusy: Boolean = false,
    val offlineImportNotice: String = "",
    val nativeLive: NativeLiveRecorderView = NativeLiveRecorderView())

/** Stock syncList is a read-only inventory, not a completed import manifest.
 * Never treat omitted items as empty; retain unknown lengths as unknown. */
internal data class NativeOfflineRecording(val uuid: String, val reportedBytes: Long?)
internal data class NativeOfflineRecordingList(val items: List<NativeOfflineRecording>, val reportedTotal: Int?) {
    companion object {
        private fun nonnegativeLong(value: Any?): Long? = when (value) {
            is Int -> value.toLong().takeIf { it >= 0 }
            is Long -> value.takeIf { it >= 0 }
            // JSON integers are Int/Long in Android. Do not coerce strings,
            // floating-point values, or large exponent notation into offsets.
            else -> null
        }
        fun parse(type: Int, body: JSONObject): NativeOfflineRecordingList? {
            if (type != 12) return null
            if (body.has("action") && nonnegativeLong(body.opt("action")) != 2L) return null
            val array = body.optJSONArray("items") ?: return null
            val total = if (body.has("total_items")) {
                val n = nonnegativeLong(body.opt("total_items")) ?: return null
                if (n != array.length().toLong()) return null
                n.toInt()
            } else null
            val seen = HashSet<String>()
            val result = ArrayList<NativeOfflineRecording>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: return null
                val id = (item.opt("uuid") as? String)?.takeIf { it.isNotBlank() } ?: return null
                if (!seen.add(id)) return null
                val size = nonnegativeLong(item.opt("offlineSize"))?.takeIf { it > 0 }
                result.add(NativeOfflineRecording(id, size))
            }
            return NativeOfflineRecordingList(result, total)
        }
    }
}
internal fun JSONObject.deviceInt(key: String): Int? = (opt(key) as? Number)?.toInt()
internal fun JSONObject.deviceFlag(key: String): Boolean? = when (val value = opt(key)) {
    is Boolean -> value
    is Number -> when (value.toDouble()) { 0.0 -> false; 1.0 -> true; else -> null }
    else -> null
}
/** Exact numeric readback: do not accept fractional numbers, strings, or missing values. */
internal fun exactDeviceInt(value: Any?): Int? {
    val number = (value as? Number)?.toDouble() ?: return null
    return number.toInt().takeIf { number == it.toDouble() }
}

/** Match the initialization read's existing battery/brightness fact contract.
 * Other reported fields may be kept, but do not establish STATUS on their own. */
internal fun hasMeaningfulDeviceStatus(snapshot: JSONObject?): Boolean =
    exactDeviceInt(snapshot?.opt("battery")) in 0..100 ||
        exactDeviceInt(snapshot?.opt("brightness")) in 1..17

/** A malformed numeric field is not a new observation of that field.
 * Preserve other status fields and allow a valid partial report. */
internal fun normalizedDeviceStatus(snapshot: JSONObject): JSONObject =
    JSONObject(snapshot.toString()).apply {
        if (exactDeviceInt(opt("battery")) !in 0..100) remove("battery")
        if (exactDeviceInt(opt("brightness")) !in 1..17) remove("brightness")
    }

/** All requested fields must be present in the same raw reply, not a merged cache. */
internal fun settingIntsMatch(snapshot: JSONObject?, expected: Map<String, Int>): Boolean? {
    val actual = expected.keys.associateWith { key -> exactDeviceInt(snapshot?.opt(key)) }
    if (actual.values.any { it == null }) return null
    return expected.all { (key, value) -> actual[key] == value }
}

/** The stock privacy command writes all four numeric fields. LED is a level (1..6),
 * not a Boolean. Read the whole group before changing one of its fields. */
internal data class PrivacyWireSnapshot(val mic: Boolean, val led: Int, val autoLed: Boolean, val log: Boolean) {
    fun updated(flags: Map<String, Boolean>, ledLevel: Int?): PrivacyWireSnapshot {
        require(flags.keys.all { it in setOf("mic_switch", "led_auto_light", "log_switch") })
        require(ledLevel == null || ledLevel in 1..6)
        return copy(mic = flags["mic_switch"] ?: mic, led = ledLevel ?: led,
            autoLed = flags["led_auto_light"] ?: autoLed, log = flags["log_switch"] ?: log)
    }
    fun json(): JSONObject = JSONObject().put("mic_switch", if (mic) 1 else 0)
        .put("led_light", led).put("led_auto_light", if (autoLed) 1 else 0)
        .put("log_switch", if (log) 1 else 0)
    companion object {
        fun read(group: JSONObject?): PrivacyWireSnapshot? {
            group ?: return null
            val mic = group.deviceFlag("mic_switch") ?: return null
            val led = exactDeviceInt(group.opt("led_light"))?.takeIf { it in 1..6 } ?: return null
            val autoLed = group.deviceFlag("led_auto_light") ?: return null
            val log = group.deviceFlag("log_switch") ?: return null
            return PrivacyWireSnapshot(mic, led, autoLed, log)
        }
    }
}

/** Complete readback predicate for voice-initiated display and auto-lock queries/writes.
 * A write to height or distance needs both fields in the same fresh `displayConfig` group
 * so the untouched axis is preserved and post-write readback can verify both together. */
internal fun hasCompleteVoiceSetting(command: LocalDeviceQuery.Command, snapshot: JSONObject?): Boolean {
    snapshot ?: return false
    return when (command.kind) {
        LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ ->
            LocalDeviceQuery.validSetting(command.kind, exactDeviceInt(snapshot.optJSONObject("displayConfig")?.opt("height")))
        LocalDeviceQuery.Kind.DISPLAY_DISTANCE_READ ->
            LocalDeviceQuery.validSetting(command.kind, exactDeviceInt(snapshot.optJSONObject("displayConfig")?.opt("distance")))
        LocalDeviceQuery.Kind.DISPLAY_HEIGHT_SET, LocalDeviceQuery.Kind.DISPLAY_DISTANCE_SET -> {
            val display = snapshot.optJSONObject("displayConfig") ?: return false
            LocalDeviceQuery.validSetting(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ, exactDeviceInt(display.opt("height"))) &&
                LocalDeviceQuery.validSetting(LocalDeviceQuery.Kind.DISPLAY_DISTANCE_READ, exactDeviceInt(display.opt("distance")))
        }
        LocalDeviceQuery.Kind.AUTO_LOCK_READ, LocalDeviceQuery.Kind.AUTO_LOCK_SET ->
            LocalDeviceQuery.validSetting(LocalDeviceQuery.Kind.AUTO_LOCK_READ, exactDeviceInt(snapshot.opt("autoLockTime")))
        else -> false
    }
}

/** Complete readback predicate for tool-initiated device status/display writes. */
internal fun hasCompleteToolSnapshot(isStatus: Boolean, snapshot: JSONObject?): Boolean {
    snapshot ?: return false
    return if (isStatus) exactDeviceInt(snapshot.opt("brightness")) in 1..17
    else {
        val display = snapshot.optJSONObject("displayConfig") ?: return false
        exactDeviceInt(display.opt("height")) in 1..6 && exactDeviceInt(display.opt("distance")) in 1..3
    }
}

/** Normalize valid fields from a command-only `privacy_config` report (type 6) without
 * treating it as a correlated full settings readback or an initialization settlement.
 * While a local settings mutation is in flight (`mutating == true`), type 6 echoes are ignored
 * so unconfirmed writes never poison cached `mic_switch` or privacy flags; the correlated
 * type 4 `generalSettings` readback settles the actual state instead. */
internal fun normalizedPrivacyReport(data: JSONObject?, mutating: Boolean = false): JSONObject? {
    if (mutating || data == null) return null
    val normalized = JSONObject()
    listOf("mic_switch", "led_auto_light", "log_switch").forEach { key ->
        data.deviceFlag(key)?.let { normalized.put(key, if (it) 1 else 0) }
    }
    exactDeviceInt(data.opt("led_light"))?.takeIf { it in 1..6 }?.let { normalized.put("led_light", it) }
    return normalized.takeIf { it.length() > 0 }
}

internal class GlassesDeviceSettings(private val requests: GlassesRequests, private val changed: () -> Unit,
    private val rewindReady: () -> Boolean = { false }) {
    @Volatile var state = DeviceSettingsState(); private set
    private val main = Handler(Looper.getMainLooper())
    private var revision = 0L
    // Facts belong to one authenticated connection. A settlement posted from the read worker must
    // not land on the next connection's ledger after a disconnect.
    private var connectionEpoch = 0L
    /** Delivered on the main thread for every initialization fact this connection settles. */
    var factObserver: (InitializationFact, FactOutcome) -> Unit = { _, _ -> }
    private fun report(fact: InitializationFact, outcome: FactOutcome, epoch: Long = connectionEpoch) {
        if (!outcome.settled) return
        main.post {
            if (!closed && epoch == connectionEpoch) {
                // The cached current-link value may have been invalidated after
                // the worker obtained its reply, before this callback runs.
                val current = if (outcome == FactOutcome.REPORTED && (
                    fact == InitializationFact.MICROPHONE &&
                        state.settings.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") == null ||
                    fact == InitializationFact.RECORDER && !state.initialization.recorder.confirmed))
                    FactOutcome.ABSENT else outcome
                factObserver(fact, current)
            }
        }
    }
    init {
        requests.ambiguousSettings = ::invalidateAmbiguousMicrophone
        requests.ambiguousRecorderState = ::invalidateAmbiguousRecorder
    }

    private fun invalidateAmbiguousRecorder() {
        if (closed || !state.initialization.recorder.confirmed) return
        // No unknown response may make the recorder available. A queued
        // import/list/navigation must check a fresh observed IDLE instead.
        state = state.copy(initialization = state.initialization.copy(recorder = NativeRecorderState.UNKNOWN))
        invalidateOfflineInventory()
        factObserver(InitializationFact.RECORDER, FactOutcome.INVALIDATED)
        changed()
        // Reuse the bounded existing read-only budget; never restart it here.
        refreshRecorderIfUnconfirmed()
    }

    private fun invalidateAmbiguousMicrophone(body: JSONObject) {
        if (closed) return
        val uncertain = body.optJSONObject("generalSettings")?.optJSONObject("privacyConfig") ?: return
        if (!uncertain.has("mic_switch")) return
        val previous = state.settings.optJSONObject("privacyConfig") ?: return
        if (previous.deviceFlag("mic_switch") == null) return
        // No old or competing reply may establish permission. Keep unrelated
        // settings and let a genuinely correlated read/observed command restore it.
        val settings = JSONObject(state.settings.toString())
        settings.optJSONObject("privacyConfig")?.remove("mic_switch")
        state = state.copy(settings = settings)
        factObserver(InitializationFact.MICROPHONE, FactOutcome.INVALIDATED)
        changed()
    }
    // Read-only recorder (0x0e) re-reads for this connection; main-thread bookkeeping only.
    private var recorderAttempts = 0
    private var recorderReadbackScheduled = false
    // Read-only re-asks tied to one explicit stock start wait, not to the connection.
    private var startWaitReads = 0
    private var startWaitActive = false
    @Volatile private var startWaitGeneration = 0L
    private var startWaitTask: Runnable? = null

    private val recorderDemand = RecorderReadbackDemand()
    @Volatile private var offlineInventoryRevision = 0L
    @Volatile private var closed = false
    /** Two independent, correlated business replies from this connection.
     * A rejected or timed-out read does not make the transport disconnect,
     * and a successful socket write does not become device-readback success. */
    fun refresh(initialize: Boolean = false, completed: () -> Unit = {}) {
        check(!state.busy) { "현재 기기 작업을 기다리세요" }
        val token = ++revision
        // Capture on the owner thread before enqueueing, not when the worker finishes.
        val epoch = connectionEpoch
        state = state.copy(busy = true, readback = DeviceReadback.PENDING, notice = "안경 상태와 설정을 각각 읽는 중…"); changed()
        requests.perform({
            // A native subtitle/hint may arrive as soon as SPP opens, and the stock menu start
            // is admitted on the microphone flag alone. Read the two facts a surface can act on
            // first (settings, then the recorder state) and publish each as it settles, so the
            // remaining optional reads cannot hold that surface back (A01).
            val settings = runCatching {
                if (initialize) readLauncherSnapshot(4, "request_general_settings", "generalSettings",
                    prefer = { it.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") != null })
                else readSettingsForVoice()
            }
            // A read that failed (timeout, rejected write, missing link) is not the same evidence as
            // a reply that arrived without the fact: the ledger's own vocabulary keeps them apart so
            // a diagnosis can tell "안경이 답하지 않았다" from "답에 그 값이 없었다".
            report(InitializationFact.SETTINGS, outcomeOf(settings) { it != null && it.length() > 0 }, epoch)
            // Only the completed preferred initial read (SPP and, when needed, BLE)
            // can settle a missing microphone flag. A partial report is not that boundary.
            if (initialize) report(InitializationFact.MICROPHONE,
                outcomeOf(settings) { it?.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") != null }, epoch)
            // Query only: never start, stop, resume, import, or delete the
            // device's native recording. Firmware 0x09 type 1 is read-only.
            // observeRecorder receives the actual reports in arrival order on
            // the main thread; never overwrite a newer report with an older
            // query result when the remaining initialization finishes.
            val recorder = runCatching {
                requests.request(0x0e, 5, JSONObject().put("uuid", "").put("action", 1)) { type, body ->
                    NativeRecorderState.fromReport(type, body.opt("action"), body.opt("state")).confirmed
                }
            }
            report(InitializationFact.RECORDER,
                outcomeOf(recorder) { row -> row != null &&
                    NativeRecorderState.fromReport(5, row.opt("action"), row.opt("state")).confirmed },
                epoch)
            // A nonempty SPP reply may still lack the fields needed to settle STATUS.
            // Attribute it first, then use the existing one-shot BLE read for a usable fact.
            val status = runCatching { readLauncherSnapshot(1, "request_general_status", "generalStatus",
                prefer = ::hasMeaningfulDeviceStatus) }
            val reported = status.getOrNull()
            val meaningfulStatus = hasMeaningfulDeviceStatus(reported)
            report(InitializationFact.STATUS, outcomeOf(status) { meaningfulStatus }, epoch)
            val readback = DeviceReadback.from(meaningfulStatus, settings.getOrNull()?.length()?.let { it > 0 } == true)
            // Clock sync is a documented send-only command, not an ACK or
            // evidence that firmware applied the clock. No account or pairing writes.
            val clock = if (initialize) runCatching {
                val now = System.currentTimeMillis()
                val zone = java.util.TimeZone.getDefault()
                val data = JSONObject().put("utc", (now / 1000).toString())
                    .put("offset", zone.getOffset(now) / 1000).put("timezone", zone.id)
                requests.request(15, 5, JSONObject().put("cmd", "sync_time")
                    .put("payload", payload(data = data.toString())), wait = false)
            }.isSuccess else null
            val version = runCatching {
                requests.request(0x09, 1, null) { type, body ->
                    type == 1 && canonicalDeviceFirmwareVersion(body.opt("OsVersion")) != null
                }?.let { canonicalDeviceFirmwareVersion(it.opt("OsVersion")) }
            }
            report(InitializationFact.FIRMWARE, outcomeOf(version) { it != null }, epoch)
            Triple(readback, clock, version.getOrNull())
        }) { result ->
            if (!closed && token == revision && epoch == connectionEpoch) {
                val actual = result.getOrNull()
                val readback = actual?.first ?: DeviceReadback.FAILED
                val previous = state.initialization
                state = state.copy(busy = false, readback = readback, notice = readback.label,
                    initialization = DeviceInitialization(true,
                        if (initialize) actual?.second ?: false else previous.clockSent,
                        actual?.third ?: previous.firmwareVersion,
                        previous.recorder))
                changed()
                refreshRecorderIfUnconfirmed()
                completed()
            }
        }
    }

    /**
     * Ask once more, read-only, while the glasses' own recorder state is unread.
     * Bounded by [RecorderReadbackPolicy]; a confirmed state ends the sequence. */
    fun refreshRecorderIfUnconfirmed() {
        if (closed || recorderReadbackScheduled) return
        val observed = if (recorderDemand.pending) NativeRecorderState.UNKNOWN else state.initialization.recorder
        val delay = RecorderReadbackPolicy.nextDelayMs(observed, recorderAttempts) ?: return
        recorderReadbackScheduled = true
        val epoch = connectionEpoch
        main.postDelayed({
            if (closed || epoch != connectionEpoch) return@postDelayed
            if (state.initialization.recorder.confirmed && !recorderDemand.pending) {
                recorderReadbackScheduled = false; return@postDelayed
            }
            recorderAttempts++
            val ticket = recorderDemand.revision
            runCatching { queryRecorderState(epoch, ticket) }.onFailure {
                recorderReadbackScheduled = false
                refreshRecorderIfUnconfirmed()
            }
        }, delay)
    }

    /** A new, explicit stock-menu START can recover an earlier missing mic
     * read. Reuse the serialized Launcher read and its correlation; never
     * write privacy settings or repeat the whole connection initialization.
     * The existing menu window also bounds submission on a busy worker. */
    fun rereadMenuMicrophone(deadlineMs: Long) {
        val epoch = connectionEpoch
        requests.withPermission({ android.os.SystemClock.elapsedRealtime() < deadlineMs }) {
            requests.perform({
                readLauncherSnapshot(4, "request_general_settings", "generalSettings",
                    prefer = { it.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") != null })
            }) { result ->
                if (!closed && epoch == connectionEpoch) {
                    report(InitializationFact.MICROPHONE, outcomeOf(result) {
                        it?.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") != null
                    }, epoch)
                }
            }
        }
    }

    /** A read's result as the ledger records it: a failed read is not a reply that lacked the fact. */
    private inline fun <T> outcomeOf(read: Result<T>, reported: (T) -> Boolean): FactOutcome = when {
        read.isFailure -> FactOutcome.FAILED
        reported(read.getOrThrow()) -> FactOutcome.REPORTED
        else -> FactOutcome.ABSENT
    }

    /**
     * While the user's own stock start is waiting, ask once more inside a budget that belongs to
     * that wait — the automatic sequence ended for this connection, but the user's request is a
     * new, bounded reason to read again, and the device's own report is the only evidence that
     * can let it proceed. [active] is the wait itself, so ending it returns the budget and this
     * can never become a background poll.
     */
    fun rereadRecorderForStartWait(active: Boolean) {
        if (closed) return
        if (!active) {
            startWaitReads = 0
            if (startWaitActive) {
                startWaitActive = false
                startWaitGeneration++
                // Only retire the delayed read owned by this explicit wait.
                // An ordinary connection read or submitted request keeps its
                // ownership until its existing completion callback.
                startWaitTask?.let {
                    main.removeCallbacks(it)
                    startWaitTask = null
                    recorderReadbackScheduled = false
                }
            }
            return
        }
        startWaitActive = true
        if (state.initialization.recorder.confirmed || recorderReadbackScheduled) return
        val delay = RecorderReadbackPolicy.startWaitDelayMs(startWaitReads) ?: return
        startWaitReads++
        recorderReadbackScheduled = true
        val epoch = connectionEpoch
        val waitGeneration = startWaitGeneration
        val task = Runnable {
            if (closed || epoch != connectionEpoch || waitGeneration != startWaitGeneration) return@Runnable
            startWaitTask = null
            if (state.initialization.recorder.confirmed) { recorderReadbackScheduled = false; return@Runnable }
            val ticket = recorderDemand.revision
            val inherited = requests.permission()
            val dispatched = java.util.concurrent.atomic.AtomicBoolean(false)
            runCatching {
                // Revoke an old wait before physical submission, but let an
                // already submitted read settle normally. The connection
                // generation still fences link loss and no read is replayed.
                requests.withPermission({
                    inherited() && !closed && (waitGeneration == startWaitGeneration || dispatched.get())
                }) {
                    queryRecorderState(epoch, ticket) { dispatched.set(true) }
                }
            }.onFailure {
                recorderReadbackScheduled = false
            }
        }
        startWaitTask = task
        if (!main.postDelayed(task, delay)) {
            startWaitTask = null
            recorderReadbackScheduled = false
        }
    }

    /** True while a read this connection scheduled is still unanswered. Read-only view. */
    val recorderReadScheduled: Boolean get() = recorderReadbackScheduled

    /** Firmware 0x0e type 5 action 1 is a read-only query; the report is action 2. */
    private fun queryRecorderState(epoch: Long, ticket: Long, onDispatched: () -> Unit = {}) {
        requests.perform({
            requests.requestWithDispatch(0x0e, 5, JSONObject().put("uuid", "").put("action", 1),
                onDispatched = onDispatched) { type, body ->
                NativeRecorderState.fromReport(type, body.opt("action"), body.opt("state")).confirmed
            }
        }) { result ->
            if (!closed && epoch == connectionEpoch) {
                recorderReadbackScheduled = false
                // Do not reapply query results over the observational cache.
                // Only a fresh correlated read can settle a lifecycle demand.
                val confirmed = result.getOrNull()?.let {
                    NativeRecorderState.fromReport(5, it.opt("action"), it.opt("state")).confirmed
                } == true
                recorderDemand.complete(ticket, confirmed)
                if (ticket != recorderDemand.revision) recorderAttempts = 0
                refreshRecorderIfUnconfirmed()
            }
        }
    }

    /** Stock returns to the foreground with a read-only recorder status query.
     * Reuse the current readback budget and avoid competing with an existing
     * settings/readback operation. Visibility alone is not recorder activity:
     * keep the inventory and last reported state until a real report changes them. */
    fun refreshRecorderOnForeground() {
        if (closed || state.busy || recorderReadbackScheduled) return
        recorderDemand.hint()
        recorderAttempts = 0
        refreshRecorderIfUnconfirmed()
    }

    /** Observed activity invalidates freshness, not the last reported state.
     * Coalesce concurrent hints and use the existing bounded readback budget. */
    fun noteRecorderActivity() {
        if (closed) return
        invalidateOfflineInventory()
        recorderDemand.hint()
        if (!recorderReadbackScheduled) recorderAttempts = 0
        refreshRecorderIfUnconfirmed()
    }

    /** Only explicit device state reports, not transport writes or start ACKs. */
    fun observeRecorder(type: Int, body: JSONObject) {
        if (NativeRecorderState.controlHint(type, body.opt("action"))) {
            noteRecorderActivity()
            return
        }
        val actual = NativeRecorderState.fromReport(type, body.opt("action"), body.opt("state"))
        if (actual == NativeRecorderState.UNKNOWN) return
        if (actual.occupied && state.initialization.recorder != actual) invalidateOfflineInventory()
        state = state.copy(initialization = state.initialization.copy(recorder = actual))
        report(InitializationFact.RECORDER, FactOutcome.REPORTED)
        changed()
    }
    private fun invalidateOfflineInventory() {
        offlineInventoryRevision++
        if (state.offlineRecordings != null) {
            state = state.copy(offlineRecordings = null, offlineRecordingNotice = "녹음 상태 변경 · 목록 다시 조회 필요")
            changed()
        }
    }

    /** Freeze the current list revision for one explicitly selected transfer.
     * Lifecycle hints and connection changes invalidate the permission at the
     * actual transport submission, not only when the UI is refreshed. */
    fun offlineImportPermission(item: NativeOfflineRecording): () -> Boolean {
        check(!closed && !state.busy && !state.offlineImportBusy &&
            state.offlineRecordings?.items?.contains(item) == true)
        val inventory = offlineInventoryRevision
        val parent = requests.permission()
        return { parent() && !closed && inventory == offlineInventoryRevision &&
            state.initialization.recorder == NativeRecorderState.IDLE }
    }

    fun publishNativeLiveRecorder(view: NativeLiveRecorderView) {
        if (closed) return
        state = state.copy(nativeLive = view)
        changed()
    }

    fun publishOfflineImport(busy: Boolean, notice: String) {
        if (closed) return
        state = state.copy(offlineImportBusy = busy, offlineImportNotice = notice)
        changed()
    }

    /** Explicit user request only. First confirm recorder idle, then request
     * type12/action1. No action2, capture, storage or source deletion. */
    fun refreshOfflineRecordings(completion: ((NativeOfflineRecordingList?) -> Unit)? = null) {
        check(!closed && !state.busy && !state.offlineImportBusy) { "현재 기기 작업을 기다리세요" }
        val epoch = connectionEpoch
        val token = ++revision
        val inventory = ++offlineInventoryRevision
        state = state.copy(busy = true, offlineRecordings = null, offlineRecordingNotice = "녹음 상태와 목록 조회 중…")
        changed()
        // Use the same request-window admission at the actual transport submission.
        // A lifecycle hint/disconnect invalidates this whole read, including a type12
        // request queued after IDLE but not yet submitted. Never replay it automatically.
        val parentPermission = requests.permission()
        val allowed = { parentPermission() && !closed && inventory == offlineInventoryRevision }
        requests.withPermission(allowed) { requests.perform({
            val reply = requests.request(0x0e, 5, JSONObject().put("uuid", "").put("action", 1)) { type, body ->
                NativeRecorderState.fromReport(type, body.opt("action"), body.opt("state")).confirmed
            }
            check(reply != null && NativeRecorderState.fromReport(5, reply.opt("action"), reply.opt("state")) == NativeRecorderState.IDLE) {
                "안경 녹음 대기 상태를 확인하지 못했습니다. 녹음을 종료한 뒤 다시 조회하세요."
            }
            check(allowed() && state.initialization.recorder == NativeRecorderState.IDLE) {
                "녹음 상태 변경 · 목록 다시 조회 필요"
            }
            val response = requests.request(0x0e, 12, JSONObject().put("action", 1)) { type, body ->
                NativeOfflineRecordingList.parse(type, body) != null
            }
            checkNotNull(response?.let { NativeOfflineRecordingList.parse(12, it) }) {
                "유효한 녹음 목록 응답 없음"
            }
        }) { result ->
            if (!closed && epoch == connectionEpoch && token == revision) {
                val current = inventory == offlineInventoryRevision && state.initialization.recorder == NativeRecorderState.IDLE
                val list = result.getOrNull()?.takeIf { current }
                val notice = when {
                    list != null && list.reportedTotal != null -> "보고 수량 일치 · 음성 파일은 가져오지 않음"
                    list != null -> "보고된 항목 · 전체 수량 미확인"
                    inventory != offlineInventoryRevision -> "조회 중 녹음 상태 변경 · 다시 조회하세요"
                    else -> "목록 조회 실패 · 안경 녹음 상태와 연결을 확인하세요"
                }
                state = state.copy(busy = false, offlineRecordings = list, offlineRecordingNotice = notice)
                changed()
                completion?.invoke(list)
            }
        } }
    }

    fun disconnected() {
        connectionEpoch++
        offlineInventoryRevision++
        revision++
        // The importer may still be completing already-received local data or
        // cleaning a cancelled transfer. Keep its own state until its callback.
        state = DeviceSettingsState(offlineImportBusy = state.offlineImportBusy,
            offlineImportNotice = state.offlineImportNotice, nativeLive = state.nativeLive)
        recorderAttempts = 0; recorderReadbackScheduled = false; startWaitReads = 0; recorderDemand.reset()
        startWaitActive = false; startWaitGeneration++; startWaitTask = null
        main.removeCallbacksAndMessages(null)
        changed()
    }
    /** Service teardown: no pending readback may touch a closed request queue. */
    fun close() {
        closed = true; recorderReadbackScheduled = false
        startWaitActive = false; startWaitGeneration++; startWaitTask = null
        main.removeCallbacksAndMessages(null)
    }
    private fun readAll(): Pair<JSONObject, JSONObject> {
        val status = checkNotNull(readLauncherSnapshot(1, "request_general_status", "generalStatus")) { "안경 상태 회신 없음" }
        val settings = checkNotNull(readSettingsForVoice()) { "안경 설정 회신 없음" }
        return status to settings
    }
    fun brightness(value: Int) { require(value in 1..17); apply("brightness_change", 2, 3, payload(value), "brightness") { settingIntsMatch(it.status, mapOf("brightness" to value)) } }
    fun display(reviewed: DisplayPositionPolicy.Values, requested: DisplayPositionPolicy.Values) {
        check(state.loaded)
        require(reviewed.valid() && requested.valid())
        fun values(settings: JSONObject?): DisplayPositionPolicy.Values? {
            val group = settings?.optJSONObject("displayConfig") ?: return null
            return DisplayPositionPolicy.Values(
                exactInt(group.opt("height")) ?: return null,
                exactInt(group.opt("distance")) ?: return null
            ).takeIf { it.valid() }
        }
        perform {
            val before = values(readLauncherSnapshot(4, "request_general_settings", "generalSettings",
                requirePreferred = true, prefer = { values(it) != null }))
                ?: error("화면 위치 전체 조회 실패 · 변경하지 않았습니다.")
            val target = DisplayPositionPolicy.target(reviewed, requested, before)
                ?: error("화면 위치 설정이 변경되었습니다. 현재 값을 확인한 뒤 다시 수정하세요.")
            if (target == before) return@perform "화면 위치가 이미 요청값과 일치합니다."
            applyBlocking("display_config", 5, 6,
                payload(data = JSONObject().put("height", target.height).put("distance", target.distance).toString()),
                "displayConfig") { snapshot -> values(snapshot.settings)?.let { it == target } }
        }
    }
    fun autoLock(seconds: Int) { require(seconds in listOf(5,10,15,25,40,60,120)); apply("auto_lock_time", 5, 6, payload(seconds), "autoLockTime") { settingIntsMatch(it.settings, mapOf("autoLockTime" to seconds)) } }
    private fun wakeupValues(settings: JSONObject?): HeadControlSettingsPolicy.Wakeup? {
        val wake = settings?.optJSONObject("wakeupConfig") ?: return null
        val enabled = wake.deviceFlag("headupSwitch") ?: return null
        val angle = exactInt(wake.opt("headupDegree"))?.takeIf { it in 0..90 } ?: return null
        val crown = exactInt(wake.opt("crownSwitch"))?.takeIf { it >= 0 } ?: return null
        return HeadControlSettingsPolicy.Wakeup(enabled, angle, crown)
    }
    private fun readWakeupValues(): HeadControlSettingsPolicy.Wakeup? = wakeupValues(
        readLauncherSnapshot(4, "request_general_settings", "generalSettings",
            requirePreferred = true, prefer = { wakeupValues(it) != null }))
    // The voice/tool head-up action explicitly owns only the enabled field.
    fun headup(enabled: Boolean) = updateWakeup { it.copy(enabled = enabled) }
    fun wakeup(reviewed: HeadControlSettingsPolicy.Wakeup, requested: HeadControlSettingsPolicy.Wakeup) {
        require(reviewed.valid() && requested.valid())
        updateWakeup { HeadControlSettingsPolicy.wakeup(reviewed, requested, it) }
    }
    // Stock writes all three values together. Read them together, preserve an
    // existing unsupported crown selection on head-up edits, and confirm only
    // from a complete fresh reply (not the recursively merged settings cache).
    private fun updateWakeup(targetFor: (HeadControlSettingsPolicy.Wakeup) -> HeadControlSettingsPolicy.Wakeup?) {
        check(state.loaded)
        perform {
            val before = readWakeupValues() ?: error("깨우기 설정의 전체 값을 확인하지 못해 변경하지 않았습니다.")
            val target = targetFor(before)
                ?: error("깨우기 설정이 변경되었습니다. 기기의 현재 값을 확인한 뒤 다시 수정하세요.")
            check(CrownWakePolicy.canSelect(target.crown, before.crown, state.initialization.firmwareVersion, target.crown == 6 && rewindReady())) {
                "현재 펌웨어에서 확인되지 않은 다이얼 동작입니다. 변경하지 않았습니다."
            }
            if (before == target) return@perform "깨우기 설정이 이미 요청값과 일치합니다."
            val data = JSONObject().put("headup_switch", if (target.enabled) 1 else 0)
                .put("headup_degree", target.angle).put("crown_switch", target.crown)
            val missing = sendSettingChange("wakeup_config", 5, 6, payload(data = data.toString()))
            val actual = readWakeupValues()
            when {
                actual == null -> "깨우기 설정을 전송했으나 전체 재조회 값 미확인"
                actual == target -> "깨우기 설정 재조회 일치 · 실제 다이얼 동작은 별도 확인"
                missing -> "변경 응답 미수신 · 재조회 값이 요청과 다릅니다."
                else -> "기기 재조회 값이 요청과 다릅니다."
            }
        }
    }
    fun headGestures(reviewed: HeadControlSettingsPolicy.Gestures, requested: HeadControlSettingsPolicy.Gestures) {
        require(reviewed.valid() && requested.valid())
        check(state.loaded)
        // Stock stores enabled and direction separately; either write can fail.
        // A partial report or a merged previous mode must not confirm both.
        fun values(settings: JSONObject?): HeadControlSettingsPolicy.Gestures? {
            val head = settings?.optJSONObject("headGestures") ?: return null
            val active = head.deviceFlag("enabled") ?: return null
            val direction = exactInt(head.opt("mode"))?.takeIf { it in 0..1 } ?: return null
            return HeadControlSettingsPolicy.Gestures(active, direction)
        }
        fun readValues() = values(readLauncherSnapshot(4, "request_general_settings", "generalSettings",
            requirePreferred = true, prefer = { values(it) != null }))
        perform {
            val before = readValues() ?: error("머리 제스처 설정 전체 조회 실패 · 변경하지 않았습니다.")
            val target = HeadControlSettingsPolicy.gestures(reviewed, requested, before)
                ?: error("머리 제스처 설정이 변경되었습니다. 기기의 현재 값을 확인한 뒤 다시 수정하세요.")
            if (before == target) return@perform "머리 제스처 설정이 이미 요청값과 일치합니다."
            val missing = sendSettingChange("head_gestures", 5, 6, payload(if (target.enabled) 1 else 0, target.mode))
            val after = readValues()
            when {
                after == target -> "머리 제스처 설정 재조회 일치 · 실제 동작은 별도 확인"
                after == null -> "머리 제스처 설정 전체 재조회 미확인"
                missing -> "변경 응답 미수신 · 재조회 값이 요청과 다릅니다."
                else -> "머리 제스처 재조회 값이 요청과 다릅니다."
            }
        }
    }
    fun crown(reviewed: CrownShortcutPolicy.Values, requested: CrownShortcutPolicy.Values) {
        check(state.loaded)
        require(reviewed.validReported() && requested.validReported())
        fun values(settings: JSONObject?): CrownShortcutPolicy.Values? {
            val group = settings?.optJSONObject("crownConfig") ?: return null
            return CrownShortcutPolicy.Values(
                exactInt(group.opt("direction")) ?: return null,
                exactInt(group.opt("double")) ?: return null,
                exactInt(group.opt("longPress")) ?: return null
            ).takeIf { it.validReported() }
        }
        fun readValues() = values(readLauncherSnapshot(4, "request_general_settings", "generalSettings",
            requirePreferred = true, prefer = { values(it) != null }))
        perform {
            val fresh = readValues() ?: error("다이얼 설정 전체 회신 미확인 · 변경하지 않았습니다.")
            val target = CrownShortcutPolicy.target(reviewed, requested, fresh)
                ?: error("다이얼 설정이 변경되었거나 지원되지 않는 동작입니다. 현재 값을 확인하세요.")
            if (target == fresh) return@perform "다이얼 설정이 이미 요청값과 일치합니다."
            val missing = sendSettingChange("crown_config", 5, 6, payload(value = target.direction,
                data = JSONObject().put("double", target.double).put("longPress", target.longPress).toString()))
            val actual = readValues()
            when {
                actual == target -> "다이얼 설정 재조회 일치 · 실제 동작은 별도 확인"
                actual == null -> "다이얼 설정 전송 후 전체 재조회 미확인"
                missing -> "변경 응답 미수신 · 재조회 값이 요청과 다릅니다."
                else -> "다이얼 설정 재조회 값이 요청과 다릅니다."
            }
        }
    }
    fun language(value: String) {
        require(state.settings.optJSONArray("supportedLanguages")?.let { a -> (0 until a.length()).any { a.getString(it) == value } } == true)
        apply("language_change", 5, 6, payload(data = JSONObject().put("currentLang", value).toString()), "currentLang") { (it.settings.opt("currentLang") as? String)?.takeIf(String::isNotBlank)?.let { actual -> actual == value } }
    }
    fun privacy(values: Map<String, Boolean>, ledLevel: Int? = null) {
        check(state.loaded)
        require(values.keys.all { it in setOf("mic_switch", "led_auto_light", "log_switch") })
        require(ledLevel == null || (ledLevel in 1..6 && state.initialization.firmwareVersion == "1.0.7.15"))
        val changes = values.toMap()
        fun readPrivacy(): PrivacyWireSnapshot? = readLauncherSnapshot(4, "request_general_settings", "generalSettings",
            requirePreferred = true, prefer = { PrivacyWireSnapshot.read(it.optJSONObject("privacyConfig")) != null })
            ?.let { PrivacyWireSnapshot.read(it.optJSONObject("privacyConfig")) }
        perform {
            val before = readPrivacy() ?: error("개인정보 설정 전체 회신 미확인 · 변경하지 않았습니다.")
            val target = before.updated(changes, ledLevel)
            if (target == before) return@perform "개인정보 설정이 이미 요청값과 일치합니다."
            val missing = sendSettingChange("privacy_config", 5, 6, payload(data = target.json().toString()))
            val actual = readPrivacy()
            when {
                actual == null -> "개인정보 설정 전송 · 전체 재조회 미확인"
                actual == target -> "안경 재조회로 확인됨"
                missing -> "변경 응답 미수신 · 개인정보 재조회 값이 요청과 다릅니다."
                else -> "개인정보 재조회 값이 요청과 다릅니다."
            }
        }
    }
    /** Explicit device-side AI switch, independent of the phone's response setting.
     * Require a fresh reported value; never treat an ACK or cached merged value as success. */
    fun assistantEnabled(enabled: Boolean) {
        check(state.loaded)
        // The explicit switch is settled only by a correlated reply carrying
        // its actual flag. A nonempty partial settings response is not enough.
        fun readEnabled(): Boolean? =
            readLauncherSnapshot(4, "request_general_settings", "generalSettings",
                requirePreferred = true,
                prefer = { it.optJSONObject("voiceAssistantConfig")?.deviceFlag("enabled") != null })
                ?.optJSONObject("voiceAssistantConfig")?.deviceFlag("enabled")
        perform {
            val before = readEnabled()
                ?: error("안경이 AI 활성화 상태를 보고하지 않았습니다. 변경하지 않았습니다.")
            if (before == enabled) return@perform "안경 AI가 이미 " + if (enabled) "켜져 있습니다." else "꺼져 있습니다."
            try {
                requests.request(15, 16, JSONObject().put("cmd", "set_ai_state")
                    .put("payload", payload(mode = if (enabled) 1 else 0))) { type, body ->
                    type == 17 && body.optString("cmd") in setOf("set_ai_state", "sync_ai_settings")
                }
            } catch (_: IllegalStateException) { /* A fresh full read is the confirmation. */ }
            val actual = readEnabled()
            when (actual) {
                enabled -> "안경 AI 활성화 설정 재조회 일치 · 실제 호출은 별도 확인하세요."
                null -> "안경 AI 변경 후 새 상태를 확인하지 못했습니다."
                else -> "안경 AI 재조회 값이 요청과 다릅니다."
            }
        }
    }
    /** Explicit, read-first initialization of the two documented firmware
     * switches. Never changes microphone privacy, binding, firmware or cloud
     * account. Stop after an unconfirmed write rather than trying guessed commands. */
    fun prepareNativeAssistant(overBle: Boolean = false) {
        if (!overBle) check(state.loaded)
        perform {
            NativeAssistantPreparation(route = if (overBle) "BLE" else "SPP", overBle = overBle,
                read = { readPreparationSettings(overBle) },
                write = { command ->
                    try {
                        requests.request(15, 16, JSONObject().put("cmd", command).put("payload", payload(mode = 1)), overBle = overBle) { type, body ->
                            type == 17 && body.optString("cmd") in setOf(command, "sync_ai_settings")
                        }
                    } catch (_: IllegalStateException) { /* Do not repeat ambiguous writes. */ }
                }).run()
        }
    }
    fun voiceWake(enabled: Boolean) = apply("set_ai_voice_wakeup", 16, 17, payload(mode = if (enabled) 1 else 0), "voiceAssistantConfig") {
        it.settings.optJSONObject("voiceAssistantConfig")?.deviceFlag("voiceWakeup")?.let { actual -> actual == enabled }
    }
    /** Firmware barge-in ("对话打断"): while the assistant answers, speaking cuts it off and starts a new turn. */
    fun interrupt(enabled: Boolean) = apply("set_ai_work_mode", 16, 17, payload(mode = if (enabled) 1 else 0), "voiceAssistantConfig") {
        it.settings.optJSONObject("voiceAssistantConfig")?.deviceFlag("workMode")?.let { actual -> actual == enabled }
    }
    /** Firmware wake word: 1 = 小雷小雷 (Chinese), 2 = English wake word. */
    fun wakeWord(word: Int) {
        require(word in 1..2)
        apply("set_ai_wakeup_word", 16, 17, payload(mode = word), "voiceAssistantConfig") {
            settingIntsMatch(it.settings.optJSONObject("voiceAssistantConfig"), mapOf("wakeupWord" to word))
        }
    }
    fun units(time: Int, temperature: Int, measurement: Int) {
        require(listOf(time, temperature, measurement).all { it in 1..2 })
        val data = JSONObject(checkNotNull(state.settings.optJSONObject("systemUnitsConfig")).toString())
            .put("time_format", time).put("temp_unit", temperature).put("measurement", measurement)
        apply("system_unints_config", 5, 6, payload(data = data.toString()), "systemUnitsConfig") { s -> settingIntsMatch(s.settings.optJSONObject("systemUnitsConfig"),
            mapOf("time_format" to time, "temp_unit" to temperature, "measurement" to measurement)) }
    }
    private fun apply(command: String, type: Int, reply: Int, payload: JSONObject, field: String, matches: (DeviceSettingsState) -> Boolean?) {
        check(state.loaded)
        perform { applyBlocking(command, type, reply, payload, field, matches) }
    }
    private fun applyBlocking(command: String, type: Int, reply: Int, payload: JSONObject, field: String,
                              matches: (DeviceSettingsState) -> Boolean?): String {
        val acknowledgementMissing = sendSettingChange(command, type, reply, payload)
        // A fresh group containing only other fields cannot confirm a requested value
        // inherited from the merged UI cache. A write ACK cannot confirm it either.
        val isStatus = field == "brightness"
        fun snapshot(raw: JSONObject) = if (isStatus) DeviceSettingsState(status = raw) else DeviceSettingsState(settings = raw)
        val raw = readLauncherSnapshot(if (isStatus) 1 else 4,
            if (isStatus) "request_general_status" else "request_general_settings",
            if (isStatus) "generalStatus" else "generalSettings",
            requirePreferred = true, prefer = { matches(snapshot(it)) != null })
        return when (raw?.let { matches(snapshot(it)) }) {
            true -> "안경 재조회로 확인됨"
            false -> if (acknowledgementMissing) "변경 응답을 받지 못했고 현재 재조회 값이 요청과 다름"
                else "기기 재조회 값이 요청과 다릅니다. 현재 값을 확인하세요"
            null -> "전송됨, 기기가 아직 새 값을 보고하지 않음"
        }
    }
    private fun sendSettingChange(command: String, type: Int, reply: Int, payload: JSONObject): Boolean {
        return try {
            requests.request(15, type, JSONObject().put("cmd", command).put("payload", payload)) { t, body -> t == reply &&
                (body.optString("cmd") == command || type == 16 && body.optString("cmd") == "sync_ai_settings") }
            false
        } catch (_: IllegalStateException) { true }
    }
    /** Compare the actual read replies, never the merged UI cache or a write ACK.
     * A false readBack is deliberately not a claim that no effect happened. */
    private fun applyToolBlocking(command: String, type: Int, reply: Int, payload: JSONObject, isStatus: Boolean,
                                  matches: (JSONObject, JSONObject) -> Boolean?): JSONObject {
        val acknowledgementMissing = sendSettingChange(command, type, reply, payload)
        val status = if (isStatus) {
            readLauncherSnapshot(1, "request_general_status", "generalStatus",
                requirePreferred = true, prefer = { hasCompleteToolSnapshot(true, it) }) ?: JSONObject()
        } else {
            runCatching { readLauncherSnapshot(1, "request_general_status", "generalStatus") }.getOrNull() ?: JSONObject()
        }
        val settings = if (isStatus) {
            runCatching { readSettingsForVoice() }.getOrNull() ?: JSONObject()
        } else {
            readLauncherSnapshot(4, "request_general_settings", "generalSettings",
                requirePreferred = true, prefer = { hasCompleteToolSnapshot(false, it) }) ?: JSONObject()
        }
        val matched = matches(status, settings)
        val message = when (matched) {
            true -> "안경 재조회로 확인됨"
            false -> if (acknowledgementMissing) "변경 응답을 받지 못했고 현재 재조회 값이 요청과 다름"
                else "기기 재조회 값이 요청과 다릅니다. 현재 값을 확인하세요"
            null -> "전송됨, 기기가 아직 새 값을 보고하지 않음"
        }
        return JSONObject().put("message", message).put("status", status).put("settings", settings)
            .put("readBack", matched == true)
            .put("readBackState", when (matched) { true -> "matched"; false -> "mismatch"; null -> "unreported" })
    }
    /** Read from the current request's reply, not cached state or an acknowledgement echo. */
    private fun readStatusIntForVoice(key: String, range: IntRange): Int? {
        fun value(snapshot: JSONObject): Int? = exactDeviceInt(snapshot.opt(key))?.takeIf { it in range }
        return readLauncherSnapshot(1, "request_general_status", "generalStatus",
            requirePreferred = true, prefer = { value(it) != null })?.let(::value)
    }
    fun readBatteryForVoice(): Int? = readStatusIntForVoice("battery", 0..100)

    /** Read-only launcher traffic is supported by both upstream SPP and the
     * Turbo IO BLE implementation. Try BLE once if SPP returns no fresh
     * snapshot. Never retry a write or claim the reply came over the route
     * used to send the query (the device may reply on the other channel).
     * An explicit BLE diagnostic stays BLE-only for outgoing requests. */
    private fun readLauncherSnapshot(type: Int, command: String, field: String, overBle: Boolean = false,
                                     requirePreferred: Boolean = false,
                                     prefer: (JSONObject) -> Boolean = { true }): JSONObject? {
        fun read(ble: Boolean): JSONObject? =
            requests.request(15, type, envelope(command), overBle = ble) { reply, body ->
                if (reply != type) false else {
                    val snapshot = body.optJSONObject(field)
                    snapshot != null && snapshot.length() > 0
                }
            }?.optJSONObject(field)
        // A mutation preparation must consume only a correlated matching read reply.
        // Do not return an observation from the matcher before request correlation accepts it.
        if (requirePreferred) {
            // Attribute the correlated reply first; a rejecting matcher leaves A05 reply debt
            // and would HOLD the BLE fallback's complete reply. Judge completeness afterwards.
            return PreparationSnapshotRead(
                spp = { runCatching { read(false) }.getOrNull() },
                ble = { runCatching { read(true) }.getOrNull() }
            ).read(overBle, prefer)
        }
        if (overBle) return read(true)
        // A partial SPP settings snapshot may omit the microphone flag required
        // by native menu entry. Query the existing BLE route once rather than
        // treating a nonempty snapshot as complete. Explicit false is a known
        // value, never a reason to retry or to change microphone permission.
        val primary = runCatching { read(false) }.getOrNull()
        if (primary != null && prefer(primary)) return primary
        // Attribute a nonempty BLE reply before testing completeness, just as on SPP.
        // A correlated partial reply is not an unanswered request: it must not leave
        // phantom A05 debt that blocks the next fresh menu/settings query. Do not use
        // timed-out/held/conflicting values; keep the primary partial when available.
        val fallback = runCatching { read(true) }.getOrNull()
        return fallback?.takeIf(prefer) ?: primary ?: fallback
    }
    // Explicit preparation only: partial settings reports and write ACKs cannot establish
    // the microphone consent and both firmware switch values. Wait for a correlated
    // complete read (or explicit microphone OFF); never authorize from the merged cache.
    private fun readPreparationSettings(overBle: Boolean): JSONObject? =
        readLauncherSnapshot(4, "request_general_settings", "generalSettings", overBle,
            requirePreferred = true, prefer = ::preparationSnapshotComplete)
    private fun readSettingsForVoice(overBle: Boolean = false): JSONObject? =
        readLauncherSnapshot(4, "request_general_settings", "generalSettings", overBle)
    private fun exactInt(value: Any?): Int? = exactDeviceInt(value)
    private fun executeSettingVoice(command: LocalDeviceQuery.Command): String {
        val kind = command.kind
        val height = kind in setOf(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ, LocalDeviceQuery.Kind.DISPLAY_HEIGHT_SET)
        val distance = kind in setOf(LocalDeviceQuery.Kind.DISPLAY_DISTANCE_READ, LocalDeviceQuery.Kind.DISPLAY_DISTANCE_SET)
        val writing = kind in setOf(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_SET, LocalDeviceQuery.Kind.DISPLAY_DISTANCE_SET, LocalDeviceQuery.Kind.AUTO_LOCK_SET)
        val label = if (height) "화면 높이" else if (distance) "화면 거리" else "자동 절전 시간"
        val unit = if (height || distance) "단계" else "초"
        if (writing && !LocalDeviceQuery.validSetting(kind, command.level)) return when {
            height -> "안경 화면 높이는 1~6단계로 지정해 주세요."
            distance -> "안경 화면 거리는 1~3단계로 지정해 주세요."
            else -> "자동 절전 시간은 5, 10, 15, 25, 40, 60, 120초 중에서 지정해 주세요."
        }
        fun readSettingSnapshot(): JSONObject? =
            readLauncherSnapshot(4, "request_general_settings", "generalSettings",
                requirePreferred = true, prefer = { hasCompleteVoiceSetting(command, it) })
        val before = readSettingSnapshot() ?: return "$label 설정을 확인하지 못했습니다."
        val display = before.optJSONObject("displayConfig")
        val oldHeight = exactInt(display?.opt("height"))
        val oldDistance = exactInt(display?.opt("distance"))
        val current = if (height) oldHeight else if (distance) oldDistance else exactInt(before.opt("autoLockTime"))
        if (!LocalDeviceQuery.validSetting(kind, current)) return "$label 설정을 확인하지 못했습니다."
        if (!writing) return "현재 $label: $current$unit"
        val target = checkNotNull(command.level)
        if (target == current) return "이미 $label $current${unit}입니다."
        val newHeight = if (height) target else oldHeight
        val newDistance = if (distance) target else oldDistance
        if ((height || distance) && (newHeight !in 1..6 || newDistance !in 1..3)) return "화면의 다른 설정을 확인하지 못해 변경하지 않았습니다."
        val wire = if (height || distance) "display_config" else "auto_lock_time"
        val data = if (height || distance) payload(data = JSONObject().put("height", newHeight).put("distance", newDistance).toString()) else payload(target)
        try {
            requests.request(15, 5, JSONObject().put("cmd", wire).put("payload", data)) { type, body ->
                type == 6 && body.optString("cmd") == wire
            }
        } catch (_: IllegalStateException) { /* Confirm only by fresh readback, never an ACK. */ }
        val after = readSettingSnapshot() ?: return "$label 변경 결과를 확인하지 못했습니다."
        val actualDisplay = after.optJSONObject("displayConfig")
        val actualHeight = exactInt(actualDisplay?.opt("height"))
        val actualDistance = exactInt(actualDisplay?.opt("distance"))
        val actual = if (height) actualHeight else if (distance) actualDistance else exactInt(after.opt("autoLockTime"))
        if (!LocalDeviceQuery.validSetting(kind, actual)) return "$label 변경 결과를 확인하지 못했습니다."
        val matches = if (height || distance) actualHeight == newHeight && actualDistance == newDistance else actual == target
        return if (matches) "$label ${target}${unit}로 설정했습니다." else "요청한 설정과 재조회 값이 다릅니다. 현재 $label: $actual$unit"
    }

    /** Run on the existing serialized device queue with a current-wake permission. */
    fun executeVoiceCommand(command: LocalDeviceQuery.Command): String {
        if (command.kind == LocalDeviceQuery.Kind.BATTERY)
            return LocalDeviceQuery.batteryAnswer(readBatteryForVoice())
        if (command.kind == LocalDeviceQuery.Kind.AUTO_BRIGHTNESS_READ ||
            command.kind == LocalDeviceQuery.Kind.LED_AUTO_BRIGHTNESS_READ) {
            // Screen brightness and the privacy indicator LED are independent settings.
            val led = command.kind == LocalDeviceQuery.Kind.LED_AUTO_BRIGHTNESS_READ
            val enabled = if (led) {
                readLauncherSnapshot(4, "request_general_settings", "generalSettings",
                    requirePreferred = true,
                    prefer = { it.optJSONObject("privacyConfig")?.deviceFlag("led_auto_light") != null })
                    ?.optJSONObject("privacyConfig")?.deviceFlag("led_auto_light")
            } else {
                readLauncherSnapshot(1, "request_general_status", "generalStatus",
                    requirePreferred = true, prefer = { it.deviceFlag("automaticBrightness") != null })
                    ?.deviceFlag("automaticBrightness")
            }
            val label = if (led) "안경 표시등 자동 밝기" else "안경 화면 자동 밝기"
            return when (enabled) {
                true -> "${label}가 켜져 있습니다."
                false -> "${label}가 꺼져 있습니다."
                null -> "${label} 상태를 확인하지 못했습니다."
            }
        }
        if (command.kind in setOf(LocalDeviceQuery.Kind.DISPLAY_HEIGHT_READ, LocalDeviceQuery.Kind.DISPLAY_HEIGHT_SET,
                LocalDeviceQuery.Kind.DISPLAY_DISTANCE_READ, LocalDeviceQuery.Kind.DISPLAY_DISTANCE_SET,
                LocalDeviceQuery.Kind.AUTO_LOCK_READ, LocalDeviceQuery.Kind.AUTO_LOCK_SET)) return executeSettingVoice(command)
        if (command.kind == LocalDeviceQuery.Kind.BRIGHTNESS_SET && !LocalDeviceQuery.validLevel(command.level))
            return "안경 밝기는 1~17단계로 지정해 주세요."
        val current = readStatusIntForVoice("brightness", 1..17)
            ?: return LocalDeviceQuery.brightnessAnswer(null)
        if (command.kind == LocalDeviceQuery.Kind.BRIGHTNESS_READ)
            return LocalDeviceQuery.brightnessAnswer(current)
        val target = LocalDeviceQuery.target(command, current)
            ?: return LocalDeviceQuery.brightnessAnswer(null)
        if (current == target) return "이미 밝기 ${current}단계입니다."
        try {
            requests.request(15, 2, JSONObject().put("cmd", "brightness_change").put("payload", payload(target))) { type, body ->
                type == 3 && body.optString("cmd") == "brightness_change"
            }
        } catch (_: IllegalStateException) {
            // A lost ACK does not establish failure or success. Read the actual device value.
            // The request queue rechecks the wake permission before any additional wire command.
        }
        val actual = readStatusIntForVoice("brightness", 1..17)
        return when {
            actual == target -> "안경 밝기를 ${target}단계로 설정했습니다."
            actual == null -> "밝기 변경 결과를 확인하지 못했습니다."
            else -> "요청한 밝기와 다릅니다. 현재 ${actual}단계입니다."
        }
    }
    fun readForTool(): JSONObject {
        val (status, settings) = readAll()
        return JSONObject().put("status", status).put("settings", settings)
    }
    fun tool(name: String, args: JSONObject, completion: (Result<JSONObject>) -> Unit) {
        requests.perform({
            readAll()
            when (name) {
                "device_brightness" -> {
                    val value = args.getInt("value"); require(value in 1..17)
                    applyToolBlocking("brightness_change", 2, 3, payload(value), isStatus = true) { status, _ ->
                        exactInt(status.opt("brightness"))?.takeIf { it in 1..17 }?.let { it == value }
                    }
                }
                "device_display" -> {
                    val height = args.getInt("height"); val distance = args.getInt("distance"); require(height in 1..6 && distance in 1..3)
                    applyToolBlocking("display_config", 5, 6, payload(data = JSONObject().put("height", height).put("distance", distance).toString()), isStatus = false) { _, settings ->
                        val display = settings.optJSONObject("displayConfig")
                        val actualHeight = exactInt(display?.opt("height"))?.takeIf { it in 1..6 }
                        val actualDistance = exactInt(display?.opt("distance"))?.takeIf { it in 1..3 }
                        if (actualHeight == null || actualDistance == null) null
                        else actualHeight == height && actualDistance == distance
                    }
                }
                else -> error("알 수 없는 기기 도구: $name")
            }
        }, completion)
    }
    private fun perform(work: () -> String) {
        check(!state.busy) { "현재 기기 작업을 기다리세요" }
        val token = ++revision
        state = state.copy(busy = true, mutating = true, notice = "안경과 동기화 중…"); changed()
        requests.perform(work) { result ->
            if (token == revision) {
                state = state.copy(busy = false, mutating = false, notice = result.getOrElse { it.message ?: "기기 작업 실패" }); changed()
            }
        }
    }
    fun observe(type: Int, body: JSONObject) {
        // Any report of a fact for this connection settles it, whatever read asked for it.
        body.optJSONObject("generalStatus")?.let(::normalizedDeviceStatus)?.takeIf { it.length() > 0 }?.let { data ->
            state = state.copy(status = merge(state.status, data))
            if (hasMeaningfulDeviceStatus(data)) report(InitializationFact.STATUS, FactOutcome.REPORTED)
        }
        body.optJSONObject("generalSettings")?.takeIf { it.length() > 0 }?.let { data ->
            state = state.copy(settings = merge(state.settings, data), loaded = true)
            report(InitializationFact.SETTINGS, FactOutcome.REPORTED)
            if (data.optJSONObject("privacyConfig")?.deviceFlag("mic_switch") != null)
                report(InitializationFact.MICROPHONE, FactOutcome.REPORTED)
        }
        val command = body.optString("cmd"); val payload = body.optJSONObject("payload")
        if (payload != null && ((command in setOf("sync_ai_settings", "system_unints_config", "system_units_config") && type in setOf(6, 17)) ||
                (command == "privacy_config" && type == 6))) {
            val raw = payload.opt("data")
            val data = if (raw is JSONObject) raw else (raw as? String)?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (data != null) {
                when (command) {
                    "sync_ai_settings" -> {
                        val normalized = JSONObject()
                        listOf("ai_state" to "enabled", "ai_voice_wakeup" to "voiceWakeup", "ai_work_mode" to "workMode", "ai_wakeup_word" to "wakeupWord").forEach { (wire, key) -> if (data.has(wire)) normalized.put(key, data.opt(wire)) }
                        state = state.copy(settings = merge(state.settings, JSONObject().put("voiceAssistantConfig", normalized)))
                    }
                    "privacy_config" -> {
                        // Command-only type 6 reports refresh observable privacy/mic state when idle,
                        // while mutating=true suppresses unconfirmed echoes until type 4 readback settles.
                        normalizedPrivacyReport(data, state.mutating)?.let { normalized ->
                            state = state.copy(settings = merge(state.settings, JSONObject().put("privacyConfig", normalized)))
                            if (normalized.deviceFlag("mic_switch") != null)
                                report(InitializationFact.MICROPHONE, FactOutcome.REPORTED)
                        }
                    }
                    else -> {
                        state = state.copy(settings = merge(state.settings, JSONObject().put("systemUnitsConfig", data)))
                        // A same-command payload may be an ACK echo; only full settings reads confirm unit writes.
                    }
                }
            }
        }
        changed()
    }
    private fun merge(previous: JSONObject, next: JSONObject): JSONObject = JSONObject(previous.toString()).apply {
        next.keys().forEach { key -> val old = optJSONObject(key); val value = next.opt(key)
            put(key, if (old != null && value is JSONObject) merge(old, value) else value) }
    }
    private fun payload(value: Int = 0, mode: Int = 0, data: String = "") = JSONObject().put("value", value).put("mode", mode).put("data", data)
    private fun envelope(command: String) = JSONObject().put("cmd", command).put("payload", payload())
}
