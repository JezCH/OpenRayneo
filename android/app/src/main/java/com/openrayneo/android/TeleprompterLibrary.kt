// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal data class TeleprompterState(val documents: List<JSONObject> = emptyList(), val active: String? = null,
    val paused: Boolean = false, val busy: Boolean = false, val notice: String = "원고를 저장한 뒤 안경으로 전송",
    val smartFollow: Boolean = false, val followStatus: String = "", val followOffset: Int = 0, val followTotal: Int = 0,
    val timedLyrics: Boolean = false, val singingLyrics: Boolean = false)
/** Stock SDK y0.l routes TELEPROMPTER type9 getData() independently of JSON.
 * A packet alone cannot authorize capture. Retain the owned-document gate;
 * only absent/empty metadata is the legacy unidentified-document form. */
internal object TeleprompterAudioIngress {
    fun hasAudio(frame: ProtocolCodec.Frame): Boolean =
        frame.protocol == 0x14 && !frame.acknowledgement &&
            frame.decodedMessage.type == 9 && frame.decodedMessage.audio?.isNotEmpty() == true

    fun owns(frame: ProtocolCodec.Frame, current: TeleprompterState, connected: Boolean): Boolean {
        if (!connected || !current.smartFollow || current.active == null || current.paused || current.busy ||
            !hasAudio(frame)) return false
        val raw = frame.decodedMessage.json
        if (raw.isNullOrEmpty()) return true
        val body = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        if (!body.has("did")) return true
        val did = body.opt("did") as? String ?: return false
        return did.isEmpty() || did == current.active
    }
}

internal class TeleprompterLibrary(private val context: Context, private val requests: GlassesRequests, private val changed: () -> Unit,
    private val followAllowed: () -> Boolean = { true }) {
    private val folder = File(context.filesDir, "scripts").apply { mkdirs() }
    private fun sorted(documents: List<JSONObject>) = TeleprompterDocumentOrder.sort(documents) {
        TeleprompterDocumentOrder.Key(it.getString("did"), it.optBoolean("pinned"), it.optLong("updated", 0))
    }
    @Volatile var state = TeleprompterState(documents = sorted(folder.listFiles().orEmpty().filter { it.extension == "json" }.map { JSONObject(it.readText()) })); private set
    private val messages = LinkedBlockingQueue<Pair<Int, JSONObject>>(64)
    private val transfer = LinkedBlockingQueue<WireFields.Value>(64)
    @Volatile private var task: String? = null
    // The type-2 reply can arrive before sendRaw returns and active is assigned.
    @Volatile private var startingDocument: String? = null
    @Volatile private var disconnected = false
    private var sequence = 0x5300
    @Volatile private var followGeneration = 0L
    // Transport generation also guards writes in GlassesRequests. Keep local
    // state commits atomic with link retirement, without holding this lock over I/O.
    private val operationFence = Any()
    private inline fun <T> withLiveOperation(token: Long, action: () -> T): T = synchronized(operationFence) {
        check(token == followGeneration && !disconnected) { "프롬프터 연결이 변경되었습니다" }
        action()
    }
    // A launch can be admitted after reconnect even while the old local flag
    // is retired; GlassesRequests separately enforces the authenticated link.
    private fun launchCurrent(token: Long, id: String) = token == followGeneration && startingDocument == id
    private fun requireActiveLaunch(token: Long, id: String) = withLiveOperation(token) {
        check(launchCurrent(token, id) && state.active == id) { "프롬프터 원고가 종료되었거나 변경되었습니다" }
    }
    private data class PlaybackSource(val id: String, val text: String)
    @Volatile private var playbackSource: PlaybackSource? = null
    private val main = Handler(Looper.getMainLooper())
    /** A missing clock on the exact reviewed track differs from losing that track.
     * No old playback position is reused to synthesize a cue. */
    data class TimedClock(val sameTrack: Boolean, val position: Long? = null) {
        val usablePosition get() = position?.takeIf { sameTrack && it >= 0L }
    }
    private class TimedSession(val id: String, val timeline: TimedLyrics, val clock: () -> TimedClock,
                               val allowed: () -> Boolean, val generation: Long) {
        var lastOffset = -1
        var sending = false
        var missingSince: Long? = null
        var uncertainOffset: Int? = null
        fun position() = clock().usablePosition
    }
    @Volatile private var timed: TimedSession? = null
    private fun timedCurrent(session: TimedSession) = timed === session && session.generation == followGeneration &&
        !disconnected && session.allowed()
    private fun timedNote(message: String) {
        if (state.followStatus != message) { state = state.copy(followStatus = message); changed() }
    }
    private fun haltTimed(reason: String) {
        timed = null
        timedNote(reason)
    }

    /** Manual scroll is the existing protocol's scroll=3, not a new display or ASR session. */
    fun startTimed(title: String, timeline: TimedLyrics, clock: () -> TimedClock, allowed: () -> Boolean,
                   completion: (Result<JSONObject>) -> Unit) {
        check(!state.busy && state.active == null && !state.smartFollow && !state.timedLyrics && allowed()) {
            "다른 화면 또는 프롬프터를 먼저 종료하세요."
        }
        val current = checkNotNull(clock().usablePosition) { "선택 곡의 재생 시간을 확인할 수 없습니다." }
        // The audited iO implementation deliberately limits its renderer input to
        // BMP glyphs. Preserve the input in the editor, but fail closed before
        // storing or transferring unsupported sequences to the timed HUD.
        fun supported(text: String) = text.none {
            it.isHighSurrogate() || it.isLowSurrogate() ||
                Character.getType(it) == Character.FORMAT.toInt() ||
                it in '\uFE00'..'\uFE0F' || it in '\u2028'..'\u2029'
        }
        require(supported(timeline.text) && supported(title)) {
            "안경 가사 표시에서는 이모지·일부 특수 문자 지원이 확인되지 않았습니다. 원고를 수정한 후 시작하세요."
        }
        val id = save(title, timeline.text)
        val cue = timeline.cueAt(current)
        val initial = TeleprompterReadingPosition(cue.byteOffset, cue.byteOffset)
        val token = synchronized(operationFence) { ++followGeneration }
        val session = TimedSession(id, timeline, clock, allowed, token)
        timed = session
        state = state.copy(timedLyrics = true, followStatus = "가사 원고 전송 중", followOffset = initial.highlight,
            followTotal = timeline.text.toByteArray(Charsets.UTF_8).size)
        startingDocument = id
        // The worker may test permission, but only main is allowed to query MediaSession.
        val launchAllowed = { launchCurrent(token, id) && timed === session && session.generation == followGeneration && allowed() &&
            (Looper.myLooper() != Looper.getMainLooper() || session.position() != null) }
        requests.withPermission(launchAllowed) {
            operation({ play(id, 1, false, timeline.text, initial, token, manual = true) }) { result ->
                if (token == followGeneration) startingDocument = null
                if (timed === session && token == followGeneration) {
                    if (result.isSuccess && state.active == id) {
                        // Preserve the countdown used by the existing start handshake.
                        timedNote("가사 동기화 대기 · 실제 렌즈 미확인")
                        main.postDelayed({ tickTimed(session) }, 3_350L)
                    } else {
                        timed = null
                        state = state.copy(timedLyrics = state.active == id,
                            followStatus = "가사 시작 결과 미확인 · 프롬프터 상태 확인")
                        changed()
                    }
                }
                completion(result)
            }
        }
    }

    /** One unexpected exception (clock/timeline/permission callbacks) must not silently end the
     * 350 ms loop while the UI still says lyrics are syncing. Fail closed and say so instead. */
    private fun tickTimed(session: TimedSession) {
        try {
            tickTimedBody(session)
        } catch (e: Exception) {
            android.util.Log.w("TeleprompterLibrary", "timed lyric tick failed: ${e.javaClass.simpleName}")
            if (timed === session) runCatching { haltTimed("가사 동기화 내부 오류 · 중지 후 다시 시작") }
        }
    }

    private fun tickTimedBody(session: TimedSession) {
        if (timed !== session) return
        if (state.active != session.id || session.generation != followGeneration) {
            timed = null
            if (state.timedLyrics && state.active == null) {
                state = state.copy(timedLyrics = false, followStatus = "가사 동기화 종료")
                changed()
            }
            return
        }
        if (!timedCurrent(session)) { haltTimed("표시 권한 변경 · 동기화 중지, 프롬프터 상태 확인"); return }
        if (!state.busy && !session.sending) {
            val sample = session.clock()
            val current = sample.usablePosition
            if (current == null) {
                // Briefly hold on the exact same track only. Never advance on guessed time.
                // A changed/ended track, lost permission or session cannot use this grace.
                val now = android.os.SystemClock.elapsedRealtime()
                if (sample.sameTrack) {
                    val since = session.missingSince ?: now.also { session.missingSince = it }
                    if (now - since < 3_000L) {
                        timedNote("같은 곡의 재생 시간 대기 · 가사 위치 유지")
                        main.postDelayed({ tickTimed(session) }, 350L)
                        return
                    }
                }
                // Only stop this owned document, under the existing display/transport fence.
                haltTimed("선택 곡 종료·변경 또는 재생 시간 미확인 지속 · 가사 종료 요청")
                runCatching {
                    requests.withPermission({ session.allowed() && session.generation == followGeneration && state.timedLyrics &&
                        (state.active == session.id || state.active == null) }) {
                        control("stop") { result ->
                            if (result.getOrNull()?.optBoolean("readBack") != true)
                                timedNote("가사 종료 미확인 · 프롬프터 상태 확인")
                        }
                    }
                }.onFailure { timedNote("가사 종료 미확인 · 프롬프터 상태 확인") }
                return
            }
            val recovered = session.missingSince != null
            session.missingSince = null
            if (state.paused) {
                session.lastOffset = -1
                timedNote("안경 프롬프터 일시 정지")
            } else {
                val cue = session.timeline.cueAt(current)
                // Do not automatically resend a write whose outcome was uncertain
                // merely because the clock recovered on the same cue.
                if (cue.byteOffset == session.uncertainOffset) {
                    timedNote("이전 가사 위치 미확인 · 다음 위치 대기")
                } else if (cue.byteOffset != session.lastOffset) {
                    session.sending = true
                    val sendAllowed = { timedCurrent(session) && state.active == session.id && !state.paused && !state.busy &&
                        (Looper.myLooper() != Looper.getMainLooper() ||
                            session.position()?.let { session.timeline.cueAt(it).byteOffset == cue.byteOffset } == true) }
                    requests.withPermission(sendAllowed) {
                        requests.perform({
                            send(8, JSONObject().put("action", 1).put("did", session.id)
                                .put("pageOffset", cue.byteOffset).put("highLightOffset", cue.byteOffset).put("autoSync", false))
                        }) { result ->
                            session.sending = false
                            if (timed !== session) return@perform
                            if (result.isSuccess) {
                                session.lastOffset = cue.byteOffset
                                session.uncertainOffset = null
                                state = state.copy(followOffset = cue.byteOffset, followStatus = "가사 위치 전송 · 실제 렌즈 미확인")
                                changed()
                            } else {
                                // A newer cue may replace an expired one, never retry the same
                                // uncertain write. Pause/resume is an explicit user action.
                                val latest = session.position()?.let { session.timeline.cueAt(it).byteOffset }
                                when {
                                    !timedCurrent(session) -> haltTimed("표시 권한 변경 · 동기화 중지, 프롬프터 상태 확인")
                                    latest == null -> {
                                        // A clock gap does not authorize an uncertain write retry.
                                        // The next tick independently distinguishes a short gap
                                        // on this track from a changed/ended track.
                                        session.uncertainOffset = cue.byteOffset
                                        session.lastOffset = cue.byteOffset
                                        timedNote("재생 시간 미확인 · 가사 위치 전송 보류")
                                    }
                                    state.paused || state.busy -> {
                                        session.lastOffset = cue.byteOffset
                                        timedNote("프롬프터 제어 중 · 가사 위치 전송 보류")
                                    }
                                    latest != cue.byteOffset -> {
                                        session.lastOffset = cue.byteOffset
                                        timedNote("이전 가사 위치 미확인 · 최신 위치만 반영")
                                    }
                                    else -> haltTimed("가사 위치 전송 미확인 · 중지 후 다시 시작")
                                }
                            }
                        }
                    }
                } else if (recovered) {
                    timedNote("같은 곡의 재생 시간 재확인 · 실제 렌즈 미확인")
                }
            }
        }
        if (timed === session) main.postDelayed({ tickTimed(session) }, 350L)
    }
    private val follow = TeleprompterFollow(context, { id, page, highlight, allowed, complete ->
        requests.withPermission(allowed) {
            requests.perform({ send(8, JSONObject().put("action", 1).put("did", id).put("pageOffset", page).put("highLightOffset", highlight)) }, complete)
        }
    }, { notice, offset, total -> state = state.copy(followStatus = notice, followOffset = offset, followTotal = total); changed() })
    companion object {
        fun readerPage(document: JSONObject?, pageCount: Int): Int {
            val marker = document?.optJSONObject("readerPosition") ?: return 0
            val page = marker.opt("page") as? Int ?: return 0
            return if (marker.opt("version") == ExternalHudText.READER_VERSION && page in 0 until pageCount) page else 0
        }
        fun playbackPreferences(document: JSONObject?): TeleprompterPlaybackPreferences {
            val stored = document?.optJSONObject("playback")
            return TeleprompterPlaybackPreferences.fromStored(stored?.opt("speed"), stored?.opt("smartFollow"))
        }
        fun resumePosition(document: JSONObject?): TeleprompterReadingPosition? {
            val text = document?.optString("text") ?: return null
            val position = document.optJSONObject("smartFollowPosition") ?: return null
            return TeleprompterReadingPosition.validated(text, position.opt("pageOffset"), position.opt("highLightOffset"))
                ?.takeIf { it.resumable(text) }
        }
    }
    fun save(title: String, text: String, id: String = UUID.randomUUID().toString(),
             playback: TeleprompterPlaybackPreferences? = null): String {
        require(title.isNotBlank() && text.isNotBlank()); require(id.matches(Regex("[A-Za-z0-9-]{1,80}")))
        val existing = state.documents.firstOrNull { it.getString("did") == id }
        val document = (existing?.let { JSONObject(it.toString()) } ?: JSONObject().put("pinned", false))
            .put("did", id).put("title", title).put("text", text).put("updated", System.currentTimeMillis())
        // A different manuscript body invalidates all previous byte positions.
        if (existing?.optString("text") != text) {
            document.remove("smartFollowPosition")
            document.remove("readerPosition")
        }
        if (playback != null) document.put("playback", JSONObject().put("speed", playback.speed).put("smartFollow", playback.smartFollow))
        saveDocument(document)
        return id
    }
    /** Explicit phone reader selection, not device-reported reading progress. */
    fun saveReaderPage(id: String, expectedText: String, page: Int) {
        check(!state.busy && state.active == null) { "현재 프롬프터를 먼저 종료하세요." }
        val document = checkNotNull(state.documents.firstOrNull { it.optString("did") == id }) { "원고가 없습니다." }
        check(document.getString("text") == expectedText) { "원고가 변경되었습니다. 다시 선택하세요." }
        require(page in ExternalHudText.readerPages(expectedText).indices) { "읽기 페이지를 확인하세요." }
        saveDocument(JSONObject(document.toString()).put("readerPosition",
            JSONObject().put("version", ExternalHudText.READER_VERSION).put("page", page)))
    }
    /** Same local metadata mutation as the macOS library. No standalone device sync is implied. */
    fun togglePin(id: String) {
        check(!state.busy && state.active == null) { "현재 프롬프터 재생 또는 전송을 먼저 종료하세요" }
        val existing = checkNotNull(state.documents.firstOrNull { it.getString("did") == id }) { "원고가 없습니다" }
        val document = JSONObject(existing.toString()).put("pinned", !existing.optBoolean("pinned"))
            .put("updated", System.currentTimeMillis())
        saveDocument(document)
    }
    private fun saveDocument(document: JSONObject) {
        val id = document.getString("did")
        require(id.matches(Regex("[A-Za-z0-9-]{1,80}")))
        val file = android.util.AtomicFile(File(folder, "$id.json")); val out = file.startWrite()
        try { out.write(document.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(out) }
        catch (error: Exception) { file.failWrite(out); throw error }
        state = state.copy(documents = sorted(listOf(document) + state.documents.filter { it.getString("did") != id }))
        changed()
    }
    /** Identify activity from our reserved document, not every 0x14 frame.
     * Call before observe() can change active/paused on a peer event. */
    fun ownsDisplayActivity(frame: ProtocolCodec.Frame): Boolean {
        if (frame.protocol != 0x14 || frame.acknowledgement || disconnected) return false
        val current = state
        val message = frame.decodedMessage
        if (message.type == 9) return TeleprompterAudioIngress.owns(frame, current, !disconnected)
        val body = message.json?.let(::JSONObject)
        val did = body?.optString("did").orEmpty()
        if (did.isEmpty() || body == null || body.optInt("code", 1) != 1) return false
        val action = body.optInt("action")
        return when (message.type) {
            2, 3 -> action == 2 && (did == current.active || (current.busy && did == startingDocument))
            5, 8 -> action == 2 && did == current.active ||
                message.type == 5 && action == 1 && (current.smartFollow || current.timedLyrics) && did == current.active
            4, 6 -> (current.timedLyrics || current.singingLyrics) && action in setOf(1, 2) && did == current.active
            else -> false
        }
    }
    fun observe(frame: ProtocolCodec.Frame) {
        if (frame.protocol == 0x11 && task != null) {
            WireFields.parse(frame.payload).firstOrNull()?.let { field ->
                val fields = field.bytes?.let(WireFields::parse).orEmpty()
                if (fields.firstOrNull { it.number == 1 }?.bytes?.toString(Charsets.UTF_8) == task)
                    check(transfer.offer(field)) { "프롬프터 파일 응답 대기열이 가득 참" }
            }
        } else if (frame.protocol == 0x14 && !frame.acknowledgement) {
            val message = frame.decodedMessage
            if (message.type == 9) {
                if (TeleprompterAudioIngress.owns(frame, state, !disconnected)) message.audio?.let(follow::accept)
                return
            }
            val body = message.json?.let(::JSONObject) ?: return
            if (body.optInt("action") == 2) { if (!messages.offer(message.type to body)) { messages.poll(); messages.offer(message.type to body) } }
            // Peer controls and worker readback commits share the same state fence.
            // Follow callbacks and transport remain outside the lock.
            val peerControl = synchronized(operationFence) {
                val current = state
                val id = current.active
                if (disconnected || id == null || body.optInt("action") != 1 || body.optString("did") != id ||
                    message.type !in setOf(4, 5, 6)) return@synchronized null
                val follows = current.smartFollow || current.timedLyrics
                if (!follows && message.type != 6) return@synchronized null
                when (message.type) {
                    4 -> state = current.copy(paused = true)
                    5 -> state = current.copy(paused = false)
                    6 -> {
                        // Retire a transfer already reserved for this document.
                        // Cancel queued writes and wake both blocking waits.
                        if (startingDocument == id && task != null) {
                            startingDocument = null; task = null
                            transfer.clear(); transfer.offer(WireFields.Value(6))
                            messages.clear(); messages.offer(0 to JSONObject())
                        }
                        if (follows) {
                            timed = null; playbackSource = null
                            state = current.copy(active = null, paused = false, smartFollow = false, timedLyrics = false, singingLyrics = false, followStatus = "", notice = "안경이 프롬프터를 종료함")
                        } else state = current.copy(active = null, paused = false, notice = "안경이 프롬프터를 종료함")
                    }
                }
                Triple(id, followGeneration, current)
            } ?: return
            val (id, token, before) = peerControl
            if (before.smartFollow || before.timedLyrics) {
                when (message.type) {
                    4 -> follow.pause(if (body.optBoolean("isCompleted")) before.followTotal else if (body.has("offset")) body.optInt("offset", before.followOffset) else null)
                    5 -> if (!before.busy) follow.resume()
                    6 -> follow.stop()
                }
                changed()
                // The existing macOS controller acknowledges device-initiated pause/resume/stop with action=2.
                requests.withPermission({ !disconnected && token == followGeneration }) {
                    requests.perform({ send(message.type, JSONObject().put("action", 2).put("did", id).put("code", 1)) }) { }
                }
                return
            }
            changed()
        }
    }
    fun start(id: String, speed: Int, completion: (Result<JSONObject>) -> Unit, followConfig: JSONObject? = null,
              resumeSaved: Boolean = false, singing: TimedLyrics? = null, singingOffset: Int = 0,
              sessionAllowed: () -> Boolean = { true }) {
        check(!state.busy && !state.smartFollow && !state.timedLyrics) { "현재 프롬프터를 먼저 종료하세요" }
        val document = state.documents.first { it.getString("did") == id }
        val text = document.getString("text")
        val position = if (singing != null) {
            check(followConfig != null && !resumeSaved && singing.text == text && sessionAllowed())
            require(singing.singingCues.any { it.byteOffset == singingOffset }) { "가사 시작 줄을 다시 선택하세요." }
            require(text.none { it.isSurrogate() || Character.getType(it) == Character.FORMAT.toInt() ||
                it in '\uFE00'..'\uFE0F' || it in '\u2028'..'\u2029' }) { "안경에서 지원하지 않는 가사 문자를 확인하세요." }
            TeleprompterReadingPosition(singingOffset, singingOffset)
        } else if (resumeSaved) {
            check(followConfig != null) { "저장 위치 이어 읽기는 음성 따라 읽기에서만 지원합니다" }
            checkNotNull(resumePosition(document)) { "현재 원고의 확인된 읽기 위치가 없습니다" }
        } else TeleprompterReadingPosition.beginning
        if (followConfig != null) {
            check(state.active == null && followAllowed()) { "다른 표시 및 음성 기능을 먼저 종료하세요" }
            TeleprompterFollow.validate(context, followConfig, text)
        }
        val token = synchronized(operationFence) { ++followGeneration }
        playbackSource = null
        state = state.copy(smartFollow = followConfig != null, singingLyrics = singing != null, followStatus = "",
            followOffset = position.highlight, followTotal = if (singing != null) text.toByteArray(Charsets.UTF_8).size else 0)
        startingDocument = id
        val inherited = requests.permission()
        requests.withPermission({ inherited() && launchCurrent(token, id) }) {
            operation({ play(id, speed, followConfig != null, text, position, token) }) { result ->
                if (token == followGeneration) startingDocument = null
                if (token != followGeneration) { completion(Result.failure(IllegalStateException("프롬프터 연결이 변경됨"))); return@operation }
                if (followConfig != null && result.isSuccess && state.active == id && state.smartFollow) {
                    playbackSource = if (singing == null) PlaybackSource(id, text) else null
                    val started = runCatching { follow.start(id, text, followConfig, position.highlight, singing) {
                        token == followGeneration && !disconnected && state.active == id && state.smartFollow &&
                            !state.paused && !state.busy && followAllowed() && sessionAllowed()
                    } }
                    started.onFailure { state = state.copy(followStatus = it.message ?: "따라 읽기 시작 실패"); changed() }
                } else if (result.isFailure && state.active == null) { state = state.copy(smartFollow = false, singingLyrics = false); changed() }
                completion(result)
            }
        }
    }
    fun startText(title: String, text: String, speed: Int, completion: (Result<JSONObject>) -> Unit) = start(save(title, text), speed, completion)
    private fun play(id: String, speed: Int, smart: Boolean, expectedText: String, position: TeleprompterReadingPosition,
                     token: Long, manual: Boolean = false): JSONObject {
        require(speed in 1..10)
        val document = state.documents.first { it.getString("did") == id }
        val text = document.getString("text")
        check(text == expectedText) { "원고가 변경되었습니다. 다시 선택하세요" }
        val content = text.toByteArray(Charsets.UTF_8)
        // Type 6 STOP submission is not proof that the previous document ended.
        // Reuse the existing type 10 state readback before sending a new list/start.
        val previous = synchronized(operationFence) {
            check(token == followGeneration) { "프롬프터 연결이 변경되었습니다" }
            state.active
        }
        if (previous != null) {
            val stopped = controlBlocking("stop", token)
            check(stopped.optBoolean("readBack") && state.active == null && !disconnected) {
                "이전 프롬프터 종료가 확인되지 않았습니다. 상태를 확인한 후 다시 시작하세요."
            }
        }
        synchronized(operationFence) {
            check(token == followGeneration && state.active == null) { "프롬프터 연결 또는 원고가 변경되었습니다" }
            // Only this newly admitted launch can reset the retired link flag.
            messages.clear(); transfer.clear(); disconnected = false
        }
        val scroll = if (manual) 3 else if (smart) 1 else 2
        val settings = JSONObject().put("countdown", 3).put("scroll", scroll).put("speed", speed).put("gear", 1)
            .put("depth", 1).put("size", 18).put("width", 492).put("leading", 4)
        val item = JSONObject().put("did", id).put("pin", document.optBoolean("pinned")).put("title", document.getString("title")).put("offset", 0)
            .put("scroll", scroll).put("total", content.size).put("timestamp", document.optLong("updated", System.currentTimeMillis()) / 1000)
            .put("preview", text.take(80)).put("timezone", ZonedDateTime.now().offset.totalSeconds)
        send(1, JSONObject().put("action", 2).put("type", 3).put("total", state.documents.size)
            .put("chunkinfo", JSONObject().put("chunkid", 1).put("total_items", 1).put("islast", true)).put("items", JSONArray().put(item)))
        send(2, JSONObject(settings.toString()).put("action", 1).put("did", id).put("total", content.size).put("pageOffset", position.page).put("highLightOffset", position.highlight))
        val taskId = "task_2_${System.currentTimeMillis()}"
        withLiveOperation(token) {
            check(launchCurrent(token, id)) { "프롬프터 시작 요청이 변경되었습니다" }
            state = state.copy(active = id, paused = true)
            task = taskId
        }
        try {
            // MD5 and FNV are required wire fields, matching the official protocol.
            val md5 = MessageDigest.getInstance("MD5").digest(content).joinToString("") { "%02x".format(it.toInt() and 255) }
            val info = WireFields.string(1, taskId) + WireFields.string(2, id) + WireFields.integer(3, content.size.toLong()) + WireFields.string(4, md5) + WireFields.integer(5, 17)
            requests.sendRaw(ProtocolCodec.frame(17, 0, WireFields.bytes(1, info)))
            while (true) {
                requireActiveLaunch(token, id)
                val field = checkNotNull(transfer.poll(30, TimeUnit.SECONDS)) { "안경이 파일 데이터를 요청하지 않아 전송 시간 초과" }
                requireActiveLaunch(token, id)
                if (field.number == 6) error("안경이 프롬프터 파일 전송을 취소함")
                val values = WireFields.parse(checkNotNull(field.bytes))
                fun number(n: Int) = values.firstOrNull { it.number == n }?.integer
                if (field.number == 5) { check(number(2) == 0L) { "안경이 파일 전송을 거부함" }; break }
                if (field.number != 3) continue
                val offset = number(3) ?: 0; val size = minOf(checkNotNull(number(4)), content.size - offset)
                require(offset in 0 until content.size.toLong() && size in 1..60000)
                val chunk = content.copyOfRange(offset.toInt(), (offset + size).toInt())
                val entry = WireFields.string(1, taskId) + WireFields.integer(2, number(2) ?: 0) + WireFields.integer(3, offset) + WireFields.integer(4, size) + WireFields.bytes(5, chunk)
                requests.sendRaw(ProtocolCodec.frame(17, 0, WireFields.bytes(4, entry)))
            }
            accepted(2, id, token)
            Thread.sleep(350) // Firmware startup transition, measured on 1.0.5.12.
            var checksum = 0x811c9dc5u
            for (byte in content) checksum = (checksum xor (byte.toUInt() and 255u)) * 0x01000193u
            send(3, JSONObject(settings.toString()).put("action", 1).put("did", id).put("total", content.size)
                .put("pageOffset", position.page).put("highLightOffset", position.highlight).put("code", 1).put("checksum", checksum.toString(16).padStart(8, '0')))
            accepted(3, id, token)
            withLiveOperation(token) {
                check(launchCurrent(token, id) && state.active == id) { "프롬프터 원고가 종료되었거나 변경되었습니다" }
                state = state.copy(active = id, paused = false)
            }
            return JSONObject().put("did", id).put("accepted", true).put("message", "안경이 프롬프터 재생을 확인함")
        } finally { synchronized(operationFence) { if (task == taskId) task = null } }
    }
    private fun accepted(type: Int, id: String, token: Long) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (true) {
            requireActiveLaunch(token, id)
            val remaining = deadline - System.nanoTime(); check(remaining > 0) { "안경이 프롬프터 요청을 확인하지 않음$type" }
            val (received, body) = checkNotNull(messages.poll(remaining, TimeUnit.NANOSECONDS)) { "프롬프터 확인 시간 초과" }
            requireActiveLaunch(token, id)
            if (received != type || body.optString("did") != id) continue
            check(body.optInt("code") == 1 || type == 2 && body.optInt("code") == 7) { "안경이 프롬프터를 거부함: ${body.optInt("code")}" }; return
        }
    }
    fun control(action: String, completion: (Result<JSONObject>) -> Unit) {
        check(!state.busy) { "프롬프터 전송이 끝날 때까지 기다리세요" }
        val smart = state.smartFollow; val singing = state.singingLyrics; val token = followGeneration
        val wasTimed = state.timedLyrics
        if (wasTimed && action == "stop") timed = null
        val source = playbackSource
        if (smart && action in setOf("pause", "stop")) follow.pause()
        operation({ controlBlocking(action, token) }) { result ->
            if (smart && token == followGeneration) {
                if (result.getOrNull()?.optBoolean("readBack") == true) {
                    when (action) {
                        "stop" -> { playbackSource = null; follow.stop(); state = state.copy(smartFollow = false, singingLyrics = false, followStatus = ""); changed() }
                        "resume" -> follow.resume()
                        "pause" -> {
                            // Only store an actual, correlated pause readback for the same source body.
                            val stored = runCatching { if (singing) null else storePausedPosition(source, result.getOrThrow().optJSONObject("deviceState")) }
                            val position = stored.getOrNull()
                            if (position != null) follow.pause(position.highlight)
                            state = state.copy(notice = when {
                                singing -> "일시정지 확인 · 가사 위치는 세션에만 유지"
                                stored.isFailure -> "일시정지 확인 · 읽기 위치 저장 실패"
                                position == null -> "일시정지 확인 · 위치 미확인, 이전 저장 위치 유지"
                                else -> "일시정지 확인 · 읽기 위치 저장됨 (실제 렌즈 미확인)"
                            })
                            changed()
                        }
                    }
                } else follow.suspend("제어 재조회 실패: 따라 읽기 중지. 상태를 확인하세요")
            }
            if (wasTimed && token == followGeneration) {
                if (result.getOrNull()?.optBoolean("readBack") == true) {
                    if (action == "stop") {
                        timed = null
                        state = state.copy(timedLyrics = false, followStatus = "가사 동기화 종료")
                        changed()
                    } else if (action == "resume") timed?.let { it.lastOffset = -1; it.uncertainOffset = null; it.missingSince = null }
                } else haltTimed("프롬프터 제어 결과 미확인 · 동기화 중지")
            }
            completion(result)
        }
    }
    private fun storePausedPosition(source: PlaybackSource?, actual: JSONObject?): TeleprompterReadingPosition? {
        if (source == null || playbackSource !== source || disconnected || state.active != source.id || !state.paused ||
            actual == null || actual.optString("did") != source.id || actual.optInt("state") != 2) return null
        val document = state.documents.firstOrNull { it.getString("did") == source.id } ?: return null
        if (document.getString("text") != source.text) return null
        if (actual.has("total") && actual.opt("total") != source.text.toByteArray(Charsets.UTF_8).size) return null
        val position = TeleprompterReadingPosition.validated(source.text, actual.opt("pageOffset"), actual.opt("highLightOffset"))
            ?: return null
        val updated = JSONObject(document.toString()).put("smartFollowPosition",
            JSONObject().put("pageOffset", position.page).put("highLightOffset", position.highlight))
        saveDocument(updated)
        return position
    }
    fun stepSinging(delta: Int) {
        check(state.singingLyrics && state.active != null && !state.paused && !state.busy && !disconnected) {
            "현재 활성 가사 원고를 확인하세요."
        }
        follow.stepSinging(delta)
    }
    fun suspendFollow(reason: String) { if (state.smartFollow) follow.suspend(reason) }
    private fun controlBlocking(action: String, token: Long): JSONObject {
        val id = withLiveOperation(token) { checkNotNull(state.active) { "이 앱이 시작한 프롬프터가 없음" } }
        val type = when (action) { "pause" -> 4; "resume" -> 5; "stop" -> 6; else -> error("프롬프터 동작은 다음 중 하나여야 함: pause/resume/stop") }
        messages.clear()
        send(type, JSONObject().put("action", 1).put("did", id).apply { if (type == 4) put("offset", if (state.smartFollow || state.timedLyrics) state.followOffset else 0).put("code", 1).put("isCompleted", false) })
        val actual = checkNotNull(requests.request(20, 10, JSONObject().put("action", 1).put("checksum", "").put("state", JSONObject.NULL).put("pageOffset", 0).put("highLightOffset", 0)) { reply, body -> reply == 10 && body.optInt("action") == 2 })
        check(!actual.has("code") || actual.optInt("code") == 1) { "안경이 프롬프터 상태 조회를 받아들이지 않음" }
        val expected = when (action) { "pause" -> 2; "resume" -> 1; else -> 3 }
        val matched = withLiveOperation(token) {
            val owned = state.active == id || (expected == 3 && state.active == null)
            val confirmed = owned && actual.optInt("state") == expected && (expected == 3 || actual.optString("did") == id)
            if (confirmed) state = state.copy(active = if (expected == 3) null else id, paused = expected == 2)
            confirmed
        }
        return JSONObject().put("did", id).put("readBack", matched).put("deviceState", actual)
            .put("message", if (matched) "프롬프터 상태가 재조회로 확인됨" else "프롬프터 제어를 전송했지만 현재 재조회 값이 요청과 다름")
    }
    private fun send(type: Int, body: JSONObject) = requests.sendRaw(ProtocolCodec.display(20, sequence++ and 65535, type, body.toString(), byteArrayOf()))
    private fun operation(work: () -> JSONObject, completion: (Result<JSONObject>) -> Unit) {
        check(!state.busy) { "프롬프터 전송이 끝날 때까지 기다리세요" }; state = state.copy(busy = true, notice = "안경과 원고 동기화 중…"); changed()
        requests.perform(work) { result -> state = state.copy(busy = false, notice = result.fold({ it.optString("message").ifBlank { "기기에서 확인됨" } }, { it.message ?: "프롬프터 실패" })); changed(); completion(result) }
    }
    fun disconnected() {
        synchronized(operationFence) {
            timed = null; followGeneration++; playbackSource = null; disconnected = true; startingDocument = null; task = null
            transfer.offer(WireFields.Value(6)); messages.offer(0 to JSONObject())
            state = state.copy(active = null, paused = false, smartFollow = false, timedLyrics = false, singingLyrics = false, followStatus = "", notice = "안경 연결이 끊겼습니다. 원고는 휴대폰에 저장되어 있습니다")
        }
        follow.stop(); changed()
    }
    fun close() {
        synchronized(operationFence) {
            timed = null; followGeneration++; playbackSource = null; disconnected = true; startingDocument = null; task = null
        }
        follow.close()
    }
}
