// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Bounded, content-free chronological evidence. No raw protocol bytes, text,
 * GPS coordinates, credentials, device IDs, recording data or request IDs.
 * A bound that drops events must say so: a missing row is not proof that
 * nothing happened, so every drop is counted and exported with the rows. */
internal class DiagnosticTimeline(initial: List<String> = emptyList(), private val limit: Int = 400,
                                  private val categoryLimit: Int = 40, dropped: Map<String, Int> = emptyMap()) {
    private val rows = ArrayDeque(initial.takeLast(limit))
    private val last = mutableMapOf<String, String>()
    private val lost = linkedMapOf<String, Int>()
    init { dropped.forEach { (category, count) -> if (count > 0) lost[category] = count } }
    fun add(at: Long, category: String, detail: String, snapshot: Boolean = false): Boolean {
        val value = detail.replace('\n', ' ').replace('\r', ' ').take(600)
        if (snapshot && last[category] == value) return false
        if (snapshot) last[category] = value
        rows.addLast("$at | $category | $value")
        // Continuous caption/answer writes must not evict all navigation or
        // LifeLog evidence. Retain recent events independently per category.
        val matching = rows.indices.filter { categoryOf(rows[it]) == category }
        val excess = matching.size - categoryLimit
        if (excess > 0) {
            matching.take(excess).asReversed().forEach { rows.removeAt(it) }
            lost[category] = (lost[category] ?: 0) + excess
        }
        // The total bound keeps the most informative rows rather than only the
        // newest: many chatty categories (caption frames, READY writes, state
        // snapshots) otherwise push a quiet navigation or link boundary out.
        while (rows.size > limit) {
            var victim = 0
            var victimRank = Int.MAX_VALUE
            for (index in rows.indices) {
                val rank = importance(rows[index])
                // Strict '<' keeps the oldest row of the least important class.
                if (rank < victimRank) { victimRank = rank; victim = index }
            }
            val category = categoryOf(rows[victim])
            rows.removeAt(victim)
            lost[category] = (lost[category] ?: 0) + 1
        }
        return true
    }
    fun entries() = rows.toList()
    fun droppedTotal(): Int = lost.values.sum()
    fun droppedByCategory(): Map<String, Int> = lost.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .associate { it.key to it.value }
    fun droppedJson(): JSONObject = JSONObject().also { value -> lost.forEach { (category, count) -> value.put(category, count) } }
    /** One fixed-vocabulary line for the report header and the persisted read.
     * `dropped=0` is the only state in which a missing event means "not emitted". */
    fun windowSummary(): String {
        val oldest = rows.firstOrNull()?.substringBefore(" | ") ?: "none"
        val byCategory = droppedByCategory().entries.take(5).joinToString(", ") { "${it.key}=${it.value}" }
        return "[Diagnostic window] limit=$limit perCategory=$categoryLimit retained=${rows.size} oldest=$oldest" +
            " dropped=${droppedTotal()}" + (if (byCategory.isEmpty()) "" else " ($byCategory)") +
            "; a missing event may have been dropped by this bound, not never emitted"
    }
    fun clear() { rows.clear(); last.clear(); lost.clear() }
    companion object {
        private fun categoryOf(row: String) = row.substringAfter(" | ").substringBefore(" | ")
        /** 4 user-labelled observation, 3 structural link/navigation boundary,
         * 2 navigation progress or caption timing, 1 recurring state snapshot. */
        private fun importance(row: String): Int {
            val category = categoryOf(row)
            val detail = row.substringAfter(" | $category | ")
            return when {
                category == "link-user-observation" -> 4
                category in STRUCTURAL -> 3
                category == "link-spp" && ("event=failure" in detail || "event=connect-success" in detail) -> 3
                category == "link-decoder" && "event=issue" in detail -> 3
                category.startsWith("wire-") && " type=1 " in detail -> 3
                category.startsWith("navigation") || category.startsWith("native-menu-") ||
                    category.startsWith("wire-") || category in PROGRESS -> 2
                else -> 1
            }
        }
        // A reconnect presence window is a link boundary, not a repeating snapshot: its
        // accept/reject counts are the only evidence that separates "no advertisement"
        // from "scan never registered", so the window bound must not delete it first.
        private val STRUCTURAL = setOf("link-lifecycle", "link-ingress", "link-peer", "link-phase", "link-presence",
            "native-gate", "hint-result", "voice-delivery", "route-provider", "navigation-result", "navigation-handoff",
            "navigation-wire", "navigation-reply", "navigation-schema")
        private val PROGRESS = setOf("caption-latency", "media-asr-timing", "caption-session")
    }
}

/** Separate bounded evidence for a user-labelled A/B/C/D trial. Keep the initial
 * handshake and recent failure even if a later feature streams events.
 * Labels and scope are local diagnostic metadata, not claims about peer state. */
internal class LinkTrialJournal(saved: JSONArray = JSONArray()) {
    private data class Trial(val condition: String, val started: Long, val context: String,
        val rows: MutableList<String> = mutableListOf(), var omitted: Int = 0,
        var ended: Long? = null, var endBoundary: String? = null,
        val last: MutableMap<String, String> = mutableMapOf())
    private val trials = mutableListOf<Trial>()
    init {
        for (i in maxOf(0, saved.length() - 4) until saved.length()) {
            val item = saved.optJSONObject(i) ?: continue
            val rows = item.optJSONArray("rows") ?: JSONArray()
            val values = (0 until minOf(rows.length(), 180)).map { rows.optString(it) }.toMutableList()
            trials.add(Trial(item.optString("condition"), item.optLong("started"),
                item.optString("context"), values, item.optInt("omitted"),
                item.optLong("ended").takeIf { it > 0 }, item.optString("endBoundary").takeIf { it.isNotBlank() }))
        }
    }
    fun begin(condition: String, at: Long, context: String) {
        if (activeCondition == condition) return
        check(activeCondition == null) { "End the active comparison first" }
        // Keep the newest comparison of each condition. Repeated starts must
        // never evict a different baseline or rewrite an active observation.
        trials.removeAll { it.condition == condition }
        trials.add(Trial(condition, at, context))
        while (trials.size > 4) trials.removeAt(0)
    }
    fun end(at: Long) { trials.lastOrNull()?.let { if (it.ended == null) it.ended = at } }
    /** A restored journal is historical evidence, not a new consent/condition.
     * Do not silently label a new service instance with an old active trial.
     * The last retained timestamp is an evidence boundary, not a user stop time. */
    fun closeRestoredActive(): Boolean {
        val trial = trials.lastOrNull()?.takeIf { it.ended == null } ?: return false
        trial.ended = maxOf(trial.started, trial.rows.lastOrNull()?.substringBefore(" | ")?.toLongOrNull() ?: trial.started)
        trial.endBoundary = "service-recreated-last-retained-event"
        return true
    }
    val activeCondition: String? get() = trials.lastOrNull()?.takeIf { it.ended == null }?.condition
    fun add(at: Long, category: String, detail: String, scope: String, snapshot: Boolean): Boolean {
        val trial = trials.lastOrNull()?.takeIf { it.ended == null } ?: return false
        if (!relevant(category)) return false
        // New feature windows must not deduplicate observations against a previous test.
        if (category == "link-user-observation" && detail.startsWith("event=test-")) trial.last.clear()
        val value = ("$scope $detail").replace('\n', ' ').replace('\r', ' ').take(500)
        if (snapshot && trial.last[category] == value) return false
        // READY caption writes repeatedly toggle written=true/false. Preserve the
        // first positive write and real state transitions, not every pending tick.
        // Feature markers clear this cache so an explicit new test gets evidence.
        if (snapshot && category == "display" && "phase=READY" in value && "written=false" in value &&
            trial.last[category] == value.replace("written=false", "written=true")) return false
        if (snapshot) trial.last[category] = value
        if (trial.rows.size >= 180) {
            val candidates = 60 until trial.rows.size
            val remove = candidates.minByOrNull { rowPriority(trial.rows[it]) } ?: 60
            val incoming = "$at | $category | $value"
            if (rowPriority(incoming) < rowPriority(trial.rows[remove])) { trial.omitted++; return true }
            trial.rows.removeAt(remove); trial.omitted++
        }
        trial.rows.add("$at | $category | $value")
        return true
    }
    fun json(): JSONArray = JSONArray().also { array -> trials.forEach { trial ->
        array.put(JSONObject().put("condition", trial.condition).put("started", trial.started)
            .put("context", trial.context).put("ended", trial.ended ?: 0L)
            .put("omitted", trial.omitted).put("endBoundary", trial.endBoundary ?: "").put("rows", JSONArray(trial.rows)))
    } }
    fun export(): String = if (trials.isEmpty()) "No labelled trial. Select a condition before connecting." else
        trials.joinToString("\n\n") { trial ->
            "condition=${trial.condition} userReported=true started=${trial.started} ended=${trial.ended ?: "active"} omitted=${trial.omitted} ${trial.context}" +
                (trial.endBoundary?.let { " endBoundary=$it" } ?: "") + "\n" +
                summarize(trial) + "\n" + trial.rows.joinToString("\n")
        }
    /** Classify only the observed boundary within explicitly marked windows.
     * A missing event is never proof of a firmware state or packet non-emission. */
    private fun summarize(trial: Trial): String {
        fun marker(row: String): String? = if (" | link-user-observation | " in row)
            row.substringAfter("event=").substringBefore(' ') else null
        val featureProtocol = mapOf("test-caption" to "13", "test-hint" to "17", "test-wake" to "d", "test-nav" to "20")
        val results = setOf("official-app-required-on-hud", "native-feature-worked-on-hud", "native-feature-no-result")
        val scopePattern = Regex("serviceEpoch=([0-9]+) g=([0-9]+) spp=([0-9]+)")
        val summaries = mutableListOf<String>()
        var start = -1
        for ((index, row) in trial.rows.withIndex()) {
            val mark = marker(row) ?: continue
            if (mark in featureProtocol) {
                if (start >= 0) summaries.add("feature=${marker(trial.rows[start])} result=missing")
                start = index
            } else if (mark in results && start >= 0) {
                val first = trial.rows[start]
                val feature = marker(first).orEmpty()
                val protocol = featureProtocol[feature] ?: ""
                val window = trial.rows.subList(start + 1, index)
                val scope = scopePattern.find(first)?.value
                val changed = scope == null || scope != scopePattern.find(row)?.value ||
                    window.any { (" | link-phase | " in it && "to=FULL" !in it) ||
                        scopePattern.find(it)?.value?.let { observed -> observed != scope } == true }
                val ingress = window.any { " | wire-0x$protocol | " in it && " type=1 " in it }
                val gate = window.lastOrNull { " | native-gate | " in it && "protocol=0x$protocol " in it }
                    ?.substringAfter("blockedAt=")?.substringBefore(' ')
                val decoderIssue = window.any { " | link-decoder | " in it && "event=issue" in it }
                val malformedEnvelope = window.any { " | wire-parse | " in it && "protocol=0x$protocol " in it }
                val preauthDrop = window.any { " | link-ingress | " in it && "event=preauth-drop" in it &&
                    "protocol=${protocol.toIntOrNull(16)} " in it }
                val boundary = when {
                    trial.condition == "official-only" -> "reference-HUD-only"
                    mark == "native-feature-worked-on-hud" -> "HUD-worked-user-reported"
                    changed || "phase=FULL" !in first -> "link-not-full-or-changed"
                    gate != null -> "host-gate-$gate"
                    ingress -> "start-reached-host; inspect reply/write/audio evidence"
                    preauthDrop -> "host-dropped-preauth-business-frame; feature-correlation-unknown"
                    malformedEnvelope -> "malformed-business-envelope-observed; feature-correlation-unknown"
                    decoderIssue -> "decode-issue-observed; feature-correlation-unknown"
                    trial.omitted > 0 -> "incomplete-retained-window"
                    else -> "no-start-observed; peer-gate-vs-transport-unknown"
                }
                summaries.add("feature=$feature result=$mark boundary=$boundary")
                start = -1
            }
        }
        if (start >= 0) summaries.add("feature=${marker(trial.rows[start])} result=missing")
        return "[Observed boundaries, not root-cause verdicts]\n" + summaries.takeLast(20).joinToString("\n").ifEmpty { "No completed feature observation." }
    }
    fun clear() { trials.clear() }
    companion object {
        private fun rowPriority(row: String): Int {
            val category = row.substringAfter(" | ").substringBefore(" | ")
            return when {
                category == "link-user-observation" -> 3
                category in setOf("link-lifecycle", "link-ingress", "link-peer", "link-phase", "native-gate",
                    "hint-result", "voice-delivery") ||
                    category == "link-spp" && ("event=failure" in row || "event=connect-success" in row) ||
                    category == "link-decoder" && "event=issue" in row ||
                    category.startsWith("wire-0x") && " type=1 " in row -> 2
                category.startsWith("native-menu-") || category in setOf("caption-latency", "navigation-reply", "wire-parse") -> 1
                else -> 0
            }
        }
        fun relevant(category: String): Boolean = category.startsWith("link-") ||
            category.startsWith("native-menu-") || category.startsWith("wire-") ||
            category in setOf("service", "firmware", "connection", "host-capability", "display-wire",
                "voice-wire", "request-wire", "native-gate", "audio", "caption", "caption-latency", "voice-delivery", "hint-result", "display",
                "navigation-reply", "navigation-schema", "navigation-wire", "navigation", "navigation-setup", "navigation-handoff")
    }
}

internal class DiagnosticTrace(context: Context) {
    private val prefs = context.getSharedPreferences("diagnostic-metadata-v1", Context.MODE_PRIVATE)
    private val restored = loadSnapshot(prefs.all)
    private val timeline = restored.timeline
    private val trials = restored.trials
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var pending = false
    private val write = Runnable { pending = false; save() }
    // Only the actual service lifecycle owner closes a previous active trial.
    fun onServiceStarted() { if (trials.closeRestoredActive()) save() }

    /** Persisted-report readers receive immutable text, never a journal writer
     * or a Handler. Both sections come from one preferences snapshot. */
    data class PersistedReport(val timeline: String, val linkTrials: String)
    private data class Snapshot(val timeline: DiagnosticTimeline, val trials: LinkTrialJournal)
    companion object {
        private fun loadSnapshot(values: Map<String, *>): Snapshot {
            val timeline = DiagnosticTimeline(runCatching {
                val saved = JSONArray(values["events"] as? String ?: "[]")
                (maxOf(0, saved.length() - 400) until saved.length()).map { saved.getString(it) }
            }.getOrDefault(emptyList()), dropped = runCatching {
                // A restored window keeps its own loss record; otherwise an
                // incomplete saved report would read as a complete one.
                val saved = JSONObject(values["dropped"] as? String ?: "{}")
                saved.keys().asSequence().associateWith { saved.optInt(it) }
            }.getOrDefault(emptyMap()))
            val trials = LinkTrialJournal(runCatching {
                JSONArray(values["link-trials"] as? String ?: "[]")
            }.getOrDefault(JSONArray()))
            return Snapshot(timeline, trials)
        }

        fun readPersisted(context: Context): PersistedReport {
            val snapshot = loadSnapshot(context.getSharedPreferences("diagnostic-metadata-v1", Context.MODE_PRIVATE).all)
            return PersistedReport(snapshot.timeline.windowSummary() + "\n" + snapshot.timeline.entries().joinToString("\n"),
                snapshot.trials.export())
        }
    }
    private fun save() { prefs.edit().putString("events", JSONArray(timeline.entries()).toString())
        .putString("dropped", timeline.droppedJson().toString())
        .putString("link-trials", trials.json().toString()).apply() }
    // Coalesce bursts of state changes into one private metadata write.
    fun event(category: String, detail: String, snapshot: Boolean = false, scope: String = "") {
        val at = System.currentTimeMillis()
        val added = timeline.add(at, category, detail, snapshot)
        val captured = trials.add(at, category, detail, scope, snapshot)
        if ((added || captured) && !pending) {
            pending = true; main.postDelayed(write, 500L)
        }
    }
    val activeLinkTrial: String? get() = trials.activeCondition
    fun beginLinkTrial(condition: String, scope: String) { trials.begin(condition, System.currentTimeMillis(), scope); flush() }
    fun endLinkTrial() { trials.end(System.currentTimeMillis()); flush() }
    fun flush() { main.removeCallbacks(write); pending = false; save() }
    fun export() = timeline.windowSummary() + "\n" + timeline.entries().joinToString("\n")
    fun exportLinkTrials() = trials.export()
    fun exportLinkHistory() = timeline.entries().filter { LinkTrialJournal.relevant(it.substringAfter(" | ").substringBefore(" | ")) }.takeLast(100).joinToString("\n")
    fun clear() { main.removeCallbacks(write); pending = false; timeline.clear(); trials.clear(); prefs.edit().remove("events").remove("dropped").remove("link-trials").apply() }
}

/** Report wire structure rather than raw JSON or arbitrary capability names. */
internal object DiagnosticCapabilityShape {
    private val versionPattern = Regex("""[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}""")
    fun describe(payload: ByteArray): String {
        if (payload.size !in 1..8192) return "size-invalid"
        val body = runCatching { JSONObject(payload.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return "json-invalid"
        val type = (body.opt("type") as? Int)?.takeIf { it in 1..3 }?.toString() ?: "invalid"
        val ret = when (val value = body.opt("ret")) {
            null -> "absent"
            "OK", "TEMP_UNAVAILABLE", "UNSUPPORTED_TYPE", "INVALID_REQUEST", "INTERNAL_ERROR" -> value.toString()
            else -> "other"
        }
        val list = body.optJSONArray("capabilities")
        if (list == null) return "type=$type ret=$ret entries=absent"
        if (list.length() > 64) return "type=$type ret=$ret entries=oversize"
        var objects = 0
        var pairs = 0
        var other = 0
        val versions = linkedSetOf<String>()
        fun navVersion(value: Any?) {
            versions.add((value as? String)?.takeIf { versionPattern.matches(it) } ?: "invalid")
        }
        for (i in 0 until list.length()) {
            when (val entry = list.opt(i)) {
                is JSONObject -> {
                    val key = entry.keys().let { if (it.hasNext()) it.next() else "" }
                    if (entry.length() == 1 && entry.opt(key) is String) objects++ else other++
                    if (entry.has("app.navigation.main")) navVersion(entry.opt("app.navigation.main"))
                }
                is JSONArray -> {
                    if (entry.length() == 2 && entry.opt(0) is String && entry.opt(1) is String) pairs++ else other++
                    if (entry.opt(0) == "app.navigation.main") navVersion(entry.opt(1))
                }
                else -> other++
            }
        }
        return "type=$type ret=$ret entries=${list.length()} objects=$objects pairs=$pairs other=$other navVersion=${versions.joinToString(",").ifEmpty { "absent" }}"
    }
}
