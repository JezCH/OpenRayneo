// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/**
 * Device-driven stock 1.0.6.11 remote raster controller.
 * 0x39 mode2/seq0 view request serializer 0x105C5474, 0x38 mode1/seq0
 * state serializer 0x105C58B4, generation producer 0x1075264C and
 * identity gate 0x10751454 (runs 46127602414, 46127650206, 46127685237).
 * Call on the session owner's serialized event loop. No timer, rendering,
 * location access, or transport is hidden inside this controller.
 */
internal class NativeRasterTransfer(
    private val route: NativeRouteScene.Identity,
    private val limits: NativeNavigationCapabilities.RasterLimits
) {
    internal class ViewRequest internal constructor(
        val generation: Long, val view: NativeRasterFrame.View,
        val width: Int, val height: Int
    ) {
        override fun toString() = "ViewRequest(" + view.name + ")"
    }

    enum class State { WAITING_VIEW, WAITING_IMAGE, SENDING, AWAITING_COMMIT, QUERYING, COMMITTED, FAILED, CLOSED }
    enum class Submission { ACCEPTED, NOT_READY, TOO_LARGE }
    var state = State.WAITING_VIEW
        private set
    // Published to the transport worker solely for the pre-write view fence.
    @Volatile var viewRequest: ViewRequest? = null
        private set
    private var nextFrameSequence = 1L
    private var encoded: NativeRasterFrame.Encoded? = null
    private var nextFragment = 0
    private var deadline = 0L
    private var statusQueries = 0
    // Bound replacement of expired/unavailable frames on one peer view.
    // A fresh view request or a confirmed commit renews this map-only budget.
    private var abandonedFrames = 0
    val recoveryStatus: String? get() = when {
        state == State.FAILED && !blockedTransport -> "지도 회신 거부 · 방향 안내 유지 · 새 뷰 요청 대기"
        state == State.WAITING_VIEW && commitUnconfirmed -> "지도 저장 회신 미확인 · 방향 안내 유지 · 새 뷰 요청 대기"
        imageSizeLimited -> if (state == State.WAITING_VIEW)
            "지도 PNG 크기 제한 · 방향 안내 유지 · 새 뷰 요청 대기"
            else "지도 PNG 크기 제한 · 새 이미지 대기 · 방향 안내 유지"
        abandonedFrames == 0 -> null
        state == State.WAITING_VIEW -> "지도 갱신 보류 · 새 뷰 요청 대기"
        else -> "지도 갱신 중 · 이전 프레임 미완료"
    }
    private var commitUnconfirmed = false
    private var imageSizeLimited = false
    // An outstanding transport callback survives a superseding view. Do not
    // issue a new frame until the old write has completed.
    private var outstanding: Write? = null
    private var writeDeadline = 0L
    internal class MapReport(val frameReady: Boolean, val committedSequence: Long,
                             val guidanceSequence: Long, val errorCode: Int)
    var mapReport: MapReport? = null
        private set
    private var blockedTransport = false
    var failureCode: Long? = null
        private set

    internal class Write internal constructor(
        val packet: ByteArray, internal val generation: Long, internal val finalFragment: Boolean,
        internal val statusQuery: Boolean
    ) {
        override fun toString() = "RasterWrite(bytes=" + packet.size + ")"
    }

    private fun uint(body: JSONObject, field: String): Long? = when (val v = body.opt(field)) {
        is Int -> v.toLong().takeIf { it >= 0 }
        is Long -> v.takeIf { it in 0..0xffffffffL }
        else -> null
    }

    private fun request(message: ProtocolCodec.Message): ViewRequest? {
        if (message.version != 1 || message.type != 0x39 || message.mode != 2L ||
            message.sequence != 0L || message.audio?.isNotEmpty() == true) return null
        val text = message.json ?: return null
        if (text.length !in 1..8192) return null
        val body = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (body.opt("sid") != route.sid || body.opt("route_token") != route.token ||
            uint(body, "route_revision") != route.revision || uint(body, "route_generation") != route.generation ||
            body.opt("codec") != "PNG") return null
        val generation = uint(body, "view_generation")?.takeIf { it > 0 } ?: return null
        val view = when (body.opt("view_mode")) {
            "MINI" -> NativeRasterFrame.View.MINI
            "OVERVIEW" -> NativeRasterFrame.View.OVERVIEW
            else -> return null
        }
        val size = if (view == NativeRasterFrame.View.MINI) limits.mini else limits.overview
        if (uint(body, "width") != size.width.toLong() || uint(body, "height") != size.height.toLong()) return null
        return ViewRequest(generation, view, size.width, size.height)
    }

    // 0x38 is status telemetry, not the CRC-correlated 0x36 commit.
    private fun readMapReport(message: ProtocolCodec.Message): MapReport? {
        if (message.version != 1 || message.type != 0x38 || message.mode != 1L ||
            message.sequence != 0L || message.audio?.isNotEmpty() == true) return null
        val text = message.json ?: return null
        if (text.length !in 1..8192) return null
        val body = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val view = viewRequest ?: return null
        if (body.opt("sid") != route.sid || body.opt("route_token") != route.token ||
            uint(body, "route_revision") != route.revision || uint(body, "route_generation") != route.generation ||
            uint(body, "view_generation") != view.generation || body.opt("view_mode") != view.view.name) return null
        val committed = uint(body, "last_committed_frame_seq") ?: return null
        val guidance = uint(body, "last_guidance_seq") ?: return null
        val ready = body.opt("frame_ready") as? Boolean ?: return null
        val code = body.opt("error_code") as? Int ?: return null
        return MapReport(ready, committed, guidance, code)
    }

    /** Return true only for a correlated new request, map status or frame reply.
     * An old or duplicate request must never restart an already processed view. */
    fun receive(message: ProtocolCodec.Message): Boolean {
        if (state == State.CLOSED || blockedTransport) return false
        if (message.type == 0x39) {
            val request = request(message) ?: return false
            if (request.generation <= (viewRequest?.generation ?: 0L)) return false
            viewRequest = request
            mapReport = null
            encoded = null
            nextFragment = 0
            nextFrameSequence = 1L
            deadline = 0
            statusQueries = 0
            failureCode = null
            abandonedFrames = 0
            commitUnconfirmed = false
            imageSizeLimited = false
            state = State.WAITING_IMAGE
            return true
        }
        if (message.type == 0x38) {
            mapReport = readMapReport(message) ?: return false
            return true
        }
        if (state !in setOf(State.AWAITING_COMMIT, State.QUERYING)) return false
        val reply = encoded?.reply(message) ?: return false
        when (reply) {
            NativeRasterFrame.Reply.Committed -> { abandonedFrames = 0; finish(State.COMMITTED) }
            NativeRasterFrame.Reply.Pending -> {
                // Do not retransmit a pending frame. At most one more status
                // query may be scheduled using the existing deadline.
                if (statusQueries >= MAX_STATUS_QUERIES) deferUnconfirmedCommit(43)
                else state = State.AWAITING_COMMIT
            }
            NativeRasterFrame.Reply.NotFound -> {
                // Stock status handler 0x10751D50 checks committed, assembly
                // and decode keys before returning FRAME_NOT_FOUND (42).
                // Only accept this as a replacement opportunity after a query.
                if (statusQueries > 0) abandonFrame(42) else finish(State.FAILED, 42)
            }
            is NativeRasterFrame.Reply.Rejected -> finish(State.FAILED, reply.code)
        }
        return true
    }

    /** The renderer must return the exact current request, with bytes for that
     * route and view. A newer request invalidates any asynchronous render result.
     * Additional fresh images may be submitted after a positive commit. */
    fun submit(request: ViewRequest, png: ByteArray): Boolean =
        submitResult(request, png) == Submission.ACCEPTED

    fun submitResult(request: ViewRequest, png: ByteArray): Submission {
        if (blockedTransport || request !== viewRequest ||
            state !in setOf(State.WAITING_IMAGE, State.COMMITTED) || outstanding != null ||
            nextFrameSequence !in 1..0xffffffffL) return Submission.NOT_READY
        val size = if (request.view == NativeRasterFrame.View.MINI) limits.mini else limits.overview
        // A renderer may obey the fixed stock dimensions/maximum yet exceed
        // a smaller peer-negotiated byte or fragment limit. Reject locally,
        // before allocating a frame sequence or producing any wire bytes.
        if (png.size > size.maxBytes || png.size.toLong() > size.maxFragments.toLong() * limits.fragmentBytes) {
            abandonFrame()
            imageSizeLimited = true
            return Submission.TOO_LARGE
        }
        val key = NativeRasterFrame.Key(route, request.generation, nextFrameSequence)
        val frame = NativeRasterFrame.encode(limits, key, request.view, png)
        encoded = frame
        nextFrameSequence++
        nextFragment = 0
        statusQueries = 0
        deadline = 0
        failureCode = null
        imageSizeLimited = false
        state = State.SENDING
        return Submission.ACCEPTED
    }

    /** At most one packet outstanding. Timeout is a conservative phone-side
     * policy, not a recovered firmware timing constant. No blind fragment retry. */
    fun nextWrite(transportSequence: Int, nowMs: Long): Write? {
        require(transportSequence in 0..65535 && nowMs in 0..Long.MAX_VALUE - REPLY_TIMEOUT_MS)
        if (blockedTransport || state == State.CLOSED) return null
        if (outstanding != null) {
            if (nowMs >= writeDeadline) {
                outstanding = null
                blockedTransport = true
                finish(State.FAILED)
            }
            return null
        }
        val request = viewRequest ?: return null
        val frame = encoded ?: return null
        val write = when (state) {
            State.SENDING -> {
                val fragment = frame.fragments[nextFragment]
                val final = nextFragment == frame.fragments.lastIndex
                Write(fragment.frame(transportSequence), request.generation, final, false).also {
                    nextFragment++
                    if (final) {
                        // Device response can precede the final transport callback.
                        state = State.AWAITING_COMMIT
                        deadline = nowMs + REPLY_TIMEOUT_MS
                    }
                }
            }
            State.AWAITING_COMMIT -> {
                if (nowMs < deadline) return null
                if (statusQueries >= MAX_STATUS_QUERIES) {
                    deferUnconfirmedCommit()
                    return null
                }
                Write(frame.statusQuery(transportSequence), request.generation, false, true).also {
                    statusQueries++
                    state = State.QUERYING
                    deadline = nowMs + REPLY_TIMEOUT_MS
                }
            }
            State.QUERYING -> {
                if (nowMs >= deadline) {
                    if (statusQueries >= MAX_STATUS_QUERIES) deferUnconfirmedCommit()
                    else state = State.AWAITING_COMMIT
                }
                return null
            }
            else -> return null
        }
        outstanding = write
        writeDeadline = nowMs + REPLY_TIMEOUT_MS
        return write
    }

    /** A transport callback does not mean decode or HUD success. A failed or
     * timed-out write leaves delivery uncertain; stop until session reset. */
    fun written(write: Write, success: Boolean, nowMs: Long) {
        require(nowMs in 0..Long.MAX_VALUE - REPLY_TIMEOUT_MS)
        if (outstanding !== write) return
        outstanding = null
        if (state == State.CLOSED) return
        if (!success) {
            blockedTransport = true
            finish(State.FAILED)
            return
        }
        if (write.generation != viewRequest?.generation) return
        if (state in setOf(State.AWAITING_COMMIT, State.QUERYING) &&
            (write.finalFragment || write.statusQuery)) deadline = nowMs + REPLY_TIMEOUT_MS
    }

    /** Only at a settled local write boundary. Stock 1.0.6.11
     * 0x1075209A..B2 compares active assembly identity and frame sequence,
     * accepting a newer frame through its replacement path. Never resend
     * an expired fragment or reset the frame sequence on the same view. */
    fun discardExpiredPartial(): Boolean {
        if (blockedTransport || outstanding != null || state != State.SENDING) return false
        abandonFrame()
        return true
    }

    /** The transport explicitly confirms that this packet never reached
     * OutputStream.write. A superseded view retires its fragment OR query.
     * An unsent status query may retire the unconfirmed image but cannot
     * invalidate a correlated reply already received while it was queued.
     * This is not an I/O failure or uncertain delivery. */
    fun discardUnsentFragment(write: Write): Boolean {
        if (blockedTransport || outstanding !== write) return false
        if (write.generation != viewRequest?.generation) {
            outstanding = null
            return true // a newer peer view already retired this frame/query
        }
        if (write.statusQuery) {
            when (state) {
                State.QUERYING, State.AWAITING_COMMIT -> deferUnconfirmedCommit()
                State.COMMITTED, State.WAITING_IMAGE, State.WAITING_VIEW -> Unit
                // Keep explicit peer rejection or any actual transport failure terminal.
                else -> return false
            }
            outstanding = null
            return true
        }
        if (state !in setOf(State.SENDING, State.AWAITING_COMMIT)) return false
        outstanding = null
        abandonFrame()
        return true
    }

    /** A completed socket write but no correlated commit (or a still-pending
     * decode) is not a transport failure. Retire the image without claiming
     * it was displayed, and await a strictly newer peer view. Never replay
     * this uncertain frame. Guidance and actual END remain independent. */
    private fun deferUnconfirmedCommit(code: Long? = null) {
        commitUnconfirmed = true
        finish(State.WAITING_VIEW, code)
        mapReport = null
    }

    private fun abandonFrame(code: Long? = null) {
        abandonedFrames++
        // One initial frame plus at most two fresh replacements. If still
        // unsuccessful, preserve guidance, wait for a strictly newer view.
        finish(if (abandonedFrames <= 2) State.WAITING_IMAGE else State.WAITING_VIEW, code)
        mapReport = null
    }

    fun close() {
        finish(State.CLOSED)
        viewRequest = null
        outstanding = null
        mapReport = null
    }

    private fun finish(next: State, code: Long? = null) {
        state = next
        failureCode = code
        encoded = null
        deadline = 0
    }

    private companion object {
        const val REPLY_TIMEOUT_MS = 5_000L
        const val MAX_STATUS_QUERIES = 2
    }
}
