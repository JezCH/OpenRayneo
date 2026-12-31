// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Projection of the existing retained service timeline, not a new journal.
 * Independent state snapshots do not establish a common run or recovery. */
internal object NexusTimeline {
    const val LIMIT = 72
    enum class Lane(val category: String, val label: String) {
        LINK("connection", "안경 연결"),
        AUDIO("audio", "안경 음성"),
        HUD("display", "안경 화면"),
        CAPTION("caption", "자막·음성 인식"),
        MEDIA_END("caption-session", "미디어 캡처 종료"),
        RECORD("recording", "기록"),
        NAV("navigation", "순정 내비"),
        AI("ai", "AI 작업"),
        SYNC("record-sync", "기록 동기화"),
        AGENT("agent-endpoint", "Agent 연결"),
        MIGRATION("record-migration", "기록 이전")
    }
    /** Local capture epoch and transport attempt, never a device/request ID or a feature run ID. */
    data class Scope(val epoch: String, val generation: Int, val spp: Int) {
        fun token() = "$epoch.$generation.$spp"
    }
    private val capturePattern = Regex("""serviceEpoch=[0-9]+ g=([0-9]+) spp=([0-9]+) auth=(?:true|false) ready=(?:true|false)""")
    private val scopePattern = Regex("""([0-9a-f]{32})\.([0-9]+)\.([0-9]+)""")
    private val epochPattern = Regex("[0-9a-f]{32}")
    private val snapshotCategories = Lane.entries.filter { it != Lane.MEDIA_END }.map { it.category }.toSet()
    /** Only synchronous state samples get the scope at capture time; never relabel delayed callbacks. */
    fun scopedSnapshot(category: String, detail: String, snapshot: Boolean, epoch: String?, linkScope: String): String {
        if (!snapshot || category !in snapshotCategories || epoch == null || !epochPattern.matches(epoch)) return detail
        if (detail.split(' ').any { it.startsWith("nexusScope=") }) return detail
        val link = capturePattern.matchEntire(linkScope) ?: return detail
        val generation = link.groupValues[1].toIntOrNull() ?: return detail
        val spp = link.groupValues[2].toIntOrNull() ?: return detail
        val scoped = detail.trimEnd() + " nexusScope=" + Scope(epoch, generation, spp).token()
        return if (scoped.length <= 600) scoped else detail
    }
    private fun parseScope(value: String): Scope? {
        val match = scopePattern.matchEntire(value) ?: return null
        return Scope(match.groupValues[1], match.groupValues[2].toIntOrNull() ?: return null,
            match.groupValues[3].toIntOrNull() ?: return null)
    }
    /** Existing media owner UUID is never exported. A domain-separated local
     * correlation tag describes only that capture attempt, not a request or device. */
    fun mediaRunTag(id: String?): String {
        if (id == null || !Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(id)) return ""
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(("nexus-media-v1:" + id).toByteArray(Charsets.UTF_8))
        return " nexusMediaRun=" + digest.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
    data class Event(val ordinal: Int, val at: Long, val lane: Lane, val facts: String, val previous: String?,
                     val scope: Scope? = null, val scopeChanged: Boolean = false,
                     val mediaRun: String? = null, val mediaRunChanged: Boolean = false)
    private data class Sample(val facts: String, val scope: Scope?, val mediaRun: String?)
    data class View(val retained: Int, val dropped: Int, val transitions: Int, val ignored: Int,
                    val duplicates: Int, val malformed: Int, val clockBackwards: Int, val events: List<Event>)
    private val header = Regex("""\[Diagnostic window] limit=\d+ perCategory=\d+ retained=(\d+) oldest=(?:none|\d+) dropped=(\d+)(?: \([^;\r\n]*\))?; a missing event may have been dropped by this bound, not never emitted""")
    private val row = Regex("""(\d+) \| ([a-zA-Z0-9-]+) \| (.*)""")
    private val bool = setOf("true","false")
    private val optionalBool = bool + "null"
    private val failures = setOf("NONE","BIND_FAILED","SETTINGS_FAILED","LISTENER_FAILED","LAN_BIND_FAILED","LOOPBACK_RESTORE_FAILED")
    private val ends = setOf("user-stop","peer-closed","peer-interrupted","system-revoke","start-timeout","supply-stalled","teardown-timeout","service-end","link-changed","link-service-end","start-cancelled","automatic-idle","automatic-paused","automatic-end","automatic-unsupported","automatic-source-unavailable","error")
    private fun facts(lane: Lane, detail: String): String? {
        val values = mutableMapOf<String,String>()
        for (token in detail.split(' ')) {
            val key = token.substringBefore('=', "")
            if (key.isNotEmpty() && values.put(key,token.substringAfter('=')) != null) return null
        }
        val selected = mutableListOf<String>()
        fun take(k: String, allowed: Set<String>): Boolean {
            val v = values[k]?.takeIf { it in allowed } ?: return false
            selected.add("$k=$v"); return true
        }
        fun number(k: String, allowMinusOne: Boolean = false): Boolean {
            val v = values[k]?.toLongOrNull()?.takeIf { it >= if (allowMinusOne) -1L else 0L } ?: return false
            // Counts only distinguish absent/positive evidence; no progress churn.
            selected.add("$k=" + when { v < 0 -> "unknown"; v == 0L -> "none"; else -> "present" })
            return true
        }
        fun firstFinal(): Boolean {
            val v = values["firstFinalMs"]?.toLongOrNull()?.takeIf { it >= -1L } ?: return false
            selected.add("firstFinalMs=" + if (v < 0) "unknown" else "present")
            return true
        }
        fun flags(vararg keys: String) = keys.all { take(it,bool) }
        val valid = when(lane) {
            Lane.LINK -> take("link",setOf("DISCONNECTED","SCANNING","CONNECTING","BLE_ONLY","FULL","RETRY_WAIT","CLOSING")) &&
                flags("disconnecting","foreground") && take("readback",setOf("NONE","PENDING","STATUS_ONLY","SETTINGS_ONLY","VERIFIED","FAILED")) && take("mic",optionalBool)
            Lane.AUDIO -> take("phase",setOf("STOPPED","WAITING_PACKET","WAITING_PCM","RECEIVING","STALLED","FAILED")) &&
                flags("firstPacket","firstPCM","dropped","error")
            Lane.HUD -> take("owner",setOf("APP","YIELDED")) && take("phase",setOf("null","STARTING","LAYOUT","SETTLING","READY","CLOSING")) && flags("written","error")
            Lane.CAPTION -> flags("active","caption","partial","final","asrStarted") && number("retries") &&
                take("media",setOf("IDLE","STARTING","CAPTURING","STOPPING","ERROR")) && number("mediaSamples") &&
                number("mediaDropped") && take("mediaHeard",bool) && number("mediaFinal",true) &&
                ("mediaAsrAttribution" !in values || take("mediaAsrAttribution",setOf("shared")))
            Lane.MEDIA_END -> take("end",ends) && number("samples") && number("dropped") && number("accepted") && take("heard",bool) && number("final",true) &&
                ("asrAttribution" !in values || take("asrAttribution",setOf("shared")))
            Lane.RECORD -> flags("running","stopping","modelReady","decoded","activeRecord","transcriptOnly","error") && firstFinal()
            Lane.NAV -> flags("prepared","calculating","waiting") && take("accepted",optionalBool) && take("ready",optionalBool) &&
                take("closing",optionalBool) && flags("guidanceWrite","hudFrame","mapCommit")
            Lane.AI -> flags("phoneRunning","computerRunning","voicePending","hintPending","stream","preview","answerPresent")
            Lane.SYNC -> take("failure",failures) && flags("exchangeFailed","audioFailed")
            Lane.AGENT -> take("failure",failures)
            Lane.MIGRATION -> flags("previewFailed","transferFailed")
        }
        return if (valid) selected.joinToString(" ") else null
    }
    fun read(report: String): View? {
        val lines = report.lineSequence().toList()
        val windows = lines.indices.filter { lines[it].startsWith("[Diagnostic window]") }
        if (windows.size != 1) return null
        val at = windows.single()
        val m = header.matchEntire(lines[at]) ?: return null
        val retained = m.groupValues[1].toIntOrNull()?.takeIf { it in 0..400 } ?: return null
        val dropped = m.groupValues[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        if (lines.getOrNull(at+1) != "[Nexus retained problem observations v1]") return null
        val end = lines.indexOf("[Nexus retained problem observations end]")
        if (end <= at+1 || lines.count { it == "[Nexus retained problem observations end]" } != 1) return null
        val source = lines.drop(end+1).takeWhile { row.matches(it) }
        if (source.size != retained) return null
        val previous = mutableMapOf<Lane,Sample>()
        val all = mutableListOf<Event>()
        var ignored = 0; var duplicates = 0; var malformed = 0; var backwards = 0
        var lastAt: Long? = null
        for ((index,line) in source.withIndex()) {
            val v = row.matchEntire(line)!!.groupValues
            val time = v[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
            if (lastAt?.let { time < it } == true) { backwards++; previous.clear() }
            lastAt = time
            // Legacy rows can still be compared as unscoped samples, but never across
            // an observed service start or a scoped/unscoped or transport attempt boundary.
            if (v[2] == "service" && v[3].startsWith("start version=")) previous.clear()
            val lane = Lane.entries.firstOrNull { it.category == v[2] }
            if (lane == null) { ignored++; continue }
            val tokens = v[3].split(' ').filter { it.startsWith("nexusScope=") }
            val scope = tokens.singleOrNull()?.substringAfter('=')?.let(::parseScope)
            if (tokens.isNotEmpty() && (tokens.size != 1 || scope == null || lane == Lane.MEDIA_END)) {
                malformed++; previous.remove(lane); continue
            }
            val mediaTokens = v[3].split(' ').filter { it.startsWith("nexusMediaRun=") }
            val mediaRun = mediaTokens.singleOrNull()?.substringAfter('=')?.takeIf(epochPattern::matches)
            if (mediaTokens.isNotEmpty() && (mediaRun == null || lane !in setOf(Lane.CAPTION,Lane.MEDIA_END))) {
                malformed++; previous.remove(lane)
                if (lane == Lane.MEDIA_END) previous.remove(Lane.CAPTION)
                continue
            }
            val f = facts(lane,v[3])
            if (f == null) {
                malformed++; previous.remove(lane)
                if (lane == Lane.MEDIA_END) previous.remove(Lane.CAPTION)
                continue
            }
            // A terminal observation is not a current-link snapshot. Match only its
            // original capture tag, and do not compare later samples to a closed run.
            if (lane == Lane.MEDIA_END && previous[Lane.CAPTION]?.mediaRun == mediaRun)
                previous.remove(Lane.CAPTION)
            val prior = if (lane == Lane.MEDIA_END) null else previous.put(lane,Sample(f,scope,mediaRun))
            val changed = prior != null && prior.scope != scope
            val mediaChanged = prior != null && prior.mediaRun != mediaRun
            val comparable = prior?.takeIf { !changed && !mediaChanged }?.facts
            if (comparable == f) { duplicates++; continue }
            all.add(Event(index+1,time,lane,f,comparable,scope,changed,mediaRun,mediaChanged))
        }
        // Retain a recent sample in every lane, then newest remaining changes.
        // Chronology follows journal order, not possibly adjusted wall clock.
        val chosen = all.groupBy { it.lane }.values.flatMap { it.takeLast(4) }.map { it.ordinal }.toMutableSet()
        all.asReversed().forEach { if (chosen.size < LIMIT) chosen.add(it.ordinal) }
        return View(retained,dropped,all.size,ignored,duplicates,malformed,backwards,all.filter { it.ordinal in chosen })
    }
    fun export(view: View?): String = buildString {
        appendLine("[Nexus retained transitions v1]")
        if (view == null) appendLine("coverage=unavailable-or-invalid")
        else {
            appendLine("coverage=retained-service-window order=journal clock=wall-ms sameRun=unknown recovery=unverified retained=${view.retained} windowDropped=${view.dropped} transitions=${view.transitions} shown=${view.events.size} omittedTransitions=${view.transitions-view.events.size} ignored=${view.ignored} duplicateStates=${view.duplicates} malformed=${view.malformed} clockBackwards=${view.clockBackwards}")
            // Compact local aliases preserve equality without repeating the random epoch
            // token for every protected summary row.
            val epochs = view.events.mapNotNull { it.scope?.epoch }.distinct()
            val mediaRuns = view.events.mapNotNull { it.mediaRun }.distinct()
            appendLine("scopedSamples=${view.events.count { it.scope != null }} scopeChanges=${view.events.count { it.scopeChanged }} scope=local-capture-epoch-and-link-attempt sameFeatureRun=unknown")
            appendLine("mediaCaptureRuns=${mediaRuns.size} mediaScopedSamples=${view.events.count { it.mediaRun != null }} scope=media-capture-attempt-only recovery=unverified")
            view.events.forEach { e ->
                val scope = e.scope?.let { "${epochs.indexOf(it.epoch) + 1}.${it.generation}.${it.spp}" } ?: "unknown"
                val media = e.mediaRun?.let { " mediaRun=${mediaRuns.indexOf(it) + 1}" }.orEmpty() +
                    (if (e.mediaRunChanged) " mediaRunChanged=true" else "")
                appendLine("ordinal=${e.ordinal} at=${e.at} lane=${e.lane.name} kind=${if(e.lane == Lane.MEDIA_END) "terminal-observation" else if(e.previous == null) "baseline-observation" else "state-change"} captureScope=$scope scopeChanged=${e.scopeChanged}$media ${e.facts}")
            }
        }
        appendLine("[Nexus retained transitions end]")
    }
}
