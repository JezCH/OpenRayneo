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
    data class Event(val ordinal: Int, val at: Long, val lane: Lane, val facts: String, val previous: String?)
    data class View(val retained: Int, val dropped: Int, val transitions: Int, val ignored: Int,
                    val duplicates: Int, val malformed: Int, val clockBackwards: Int, val events: List<Event>)
    private val header = Regex("""\[Diagnostic window] limit=\d+ perCategory=\d+ retained=(\d+) oldest=(?:none|\d+) dropped=(\d+)(?: \([^;\r\n]*\))?; a missing event may have been dropped by this bound, not never emitted""")
    private val row = Regex("""(\d+) \| ([a-zA-Z0-9-]+) \| (.*)""")
    private val bool = setOf("true","false")
    private val optionalBool = bool + "null"
    private val failures = setOf("NONE","BIND_FAILED","SETTINGS_FAILED","LISTENER_FAILED","LAN_BIND_FAILED","LOOPBACK_RESTORE_FAILED")
    private val ends = setOf("user-stop","peer-closed","peer-interrupted","system-revoke","start-timeout","supply-stalled","teardown-timeout","service-end","link-changed","link-service-end","start-cancelled","error")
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
                number("mediaDropped") && take("mediaHeard",bool) && number("mediaFinal",true)
            Lane.MEDIA_END -> take("end",ends) && number("samples") && number("dropped") && number("accepted") && take("heard",bool) && number("final")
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
        val previous = mutableMapOf<Lane,String>()
        val all = mutableListOf<Event>()
        var ignored = 0; var duplicates = 0; var malformed = 0; var backwards = 0
        var lastAt: Long? = null
        for ((index,line) in source.withIndex()) {
            val v = row.matchEntire(line)!!.groupValues
            val time = v[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
            if (lastAt?.let { time < it } == true) { backwards++; previous.clear() }
            lastAt = time
            val lane = Lane.entries.firstOrNull { it.category == v[2] }
            if (lane == null) { ignored++; continue }
            val f = facts(lane,v[3])
            if (f == null) { malformed++; previous.remove(lane); continue }
            val prior = if (lane == Lane.MEDIA_END) null else previous.put(lane,f)
            if (prior == f) { duplicates++; continue }
            all.add(Event(index+1,time,lane,f,prior))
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
            view.events.forEach { e ->
                appendLine("ordinal=${e.ordinal} at=${e.at} lane=${e.lane.name} kind=${if(e.lane == Lane.MEDIA_END) "terminal-observation" else if(e.previous == null) "baseline-observation" else "state-change"} ${e.facts}")
            }
        }
        appendLine("[Nexus retained transitions end]")
    }
}
