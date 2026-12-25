// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import java.util.UUID

/** Stock 1.0.6.11 phone-originated start (0x10761594, 0x10741458),
 * reply (0x105c6f58), ready (0x105c5070), initial revision=1 and
 * route registration (0x1073d764, 0x1073c18c). No transport side effects.
 * A real route source and exact peer profile must be established before
 * sending guidance or a map. A separately consented, stationary START/READY/END
 * diagnostic may test session negotiation without sending route data. */
internal object NativeNavigationStartup {
    // Firmware phase14 admission table: verified EDITH host contract.
    const val HOST_CAPABILITY_NAME = "app.navigation.main"
    const val HOST_CAPABILITY_VERSION = "1.0.0.0"

    /** A real configured or prepared provider plus current-link registry write.
     * The peer's START_REPLY remains the only evidence of admission. */
    fun hostRegistered(source: Boolean, written: Boolean, pending: Boolean, dirty: Boolean) =
        source && written && !pending && !dirty

    /** Existing authorized one-off route only: registration is independent of
     * GPS freshness, map rendering and a pending peer re-query. Losing the
     * route, actual peer profile, source consent or terminal state still
     * withdraws this limited support. */
    fun oneOffHostSupported(peerRasterReported: Boolean, sourceMatches: Boolean,
                            settingsCurrent: Boolean, failed: Boolean, arrived: Boolean) =
        peerRasterReported && sourceMatches && settingsCurrent && !failed && !arrived

    /** The prior one-off START gate, kept independent of host registration. */
    fun oneOffStartReady(fresh: Boolean, arrived: Boolean, miniMap: Boolean, overviewMap: Boolean) =
        fresh && !arrived && miniMap && overviewMap

    internal class WriteDeadline {
        companion object {
            const val WRITE_MS = 15_000L
            const val REPLY_MS = 5_000L
        }
        enum class Expiry { WRITE, REPLY }
        private var queuedAt: Long? = null
        private var writtenAt: Long? = null
        fun submitted(now: Long) {
            check(queuedAt == null)
            queuedAt = now
        }
        fun written(now: Long) {
            check(queuedAt != null && writtenAt == null)
            writtenAt = now
        }
        fun expired(now: Long): Expiry? {
            val sent = writtenAt
            if (sent != null) return if (now - sent >= REPLY_MS) Expiry.REPLY else null
            val queued = queuedAt ?: return null
            return if (now - queued >= WRITE_MS) Expiry.WRITE else null
        }
    }
    /** Close an existing matching peer SID, not a fabricated successful start.
     * Stock 0x105c91d2 -> 0x10740ea4 validates current SID and normal end reason.
     * No peer acknowledgement is implied by writing this packet. */
    fun phoneCloseFrame(sequence: Int, sid: String): ByteArray {
        require(sid.matches(Regex("(?i)([0-9a-f]{32}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})")))
        return ProtocolCodec.display(0x20, sequence, 3, JSONObject().put("sid", sid)
            .put("reason_code", 2).put("text", "MOBILE_APP_CLOSE").toString())
    }
    /** Terminal negative reply to a validated glasses-originated preset.
     * Stock 1.0.6.11 START_REPLY parser 0x107610b0 accepts code 0..15;
     * 0x10741fa6/0x107420ee sends nonzero non-confirmation codes through
     * the terminal rejection path. Generic code 15, not a guessed
     * provider-specific or firmware-version error. No successful profile. */
    fun rejectInitialPresetFrame(sequence: Int, sid: String, reason: String): ByteArray {
        require(sequence in 0..65535)
        require(sid.matches(Regex("(?i)([0-9a-f]{32}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})")))
        require(reason.isNotBlank() && reason.toByteArray(Charsets.UTF_8).size <= 128 &&
            reason.none(Char::isISOControl))
        return ProtocolCodec.display(0x20, sequence, 2, JSONObject().put("sid", sid)
            .put("code", 15).put("text", reason).toString())
    }

    internal enum class Profile(val map: String, val scene: String) {
        RASTER_FRAME("REMOTE_RASTER_FRAME_V1", "NONE"),
        VECTOR_TILE("REMOTE_VECTOR_TILE_V1", "ROUTE_SCENE_V1"),
        GOOGLE_RASTER("GOOGLE_RASTER_V1", "ROUTE_SCENE_V1")
    }
    internal class Parameters(
        val profile: Profile,
        val travelMode: Int,
        val locale: String,
        val region: String,
        val unitSystem: Int,
        val drivingSide: Int,
        val area: String,
        val destination: String
    ) {
        init {
            require(travelMode in 1..3 && unitSystem in 1..2 && drivingSide in 0..2)
            require(locale.length in 2..35 && locale.matches(Regex("[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*")))
            require(region.matches(Regex("[A-Z]{2}")))
            require(area in setOf("overseas", "mainland"))
            require(destination.isNotBlank() && destination.toByteArray(Charsets.UTF_8).size <= 96 &&
                destination.none(Char::isISOControl))
        }
        fun profileJson() = JSONObject().put("engine_profile", "PHONE_GUIDANCE_V1")
            .put("map_profile", profile.map).put("route_scene_profile", profile.scene)
        fun json() = profileJson().put("travel_mode", travelMode).put("locale", locale)
            .put("region", region).put("unit_system", unitSystem).put("driving_side", drivingSide)
            .put("area", area).put("destination_name", destination)
        // Report only known field names and missing/mismatch status, never peer
        // values, identifiers, coordinates or destination data.
        fun mismatchFields(body: JSONObject, reply: Boolean): List<String> {
            val expected = linkedMapOf<String, Any>("engine_profile" to "PHONE_GUIDANCE_V1",
                "map_profile" to profile.map, "route_scene_profile" to profile.scene)
            if (reply) expected.putAll(mapOf("travel_mode" to travelMode, "locale" to locale,
                "region" to region, "unit_system" to unitSystem, "driving_side" to drivingSide))
            return expected.mapNotNull { (key, value) ->
                when {
                    !body.has(key) || body.isNull(key) -> "$key:missing"
                    body.opt(key) != value -> "$key:mismatch"
                    else -> null
                }
            }
        }
        fun matchesProfile(body: JSONObject) = mismatchFields(body, reply = false).isEmpty()
        fun matchesReply(body: JSONObject) = mismatchFields(body, reply = true).isEmpty()
        override fun toString() = "Parameters(profile=" + profile.name + ")"
    }

    /** Session identity is local to this phone-hosted navigation, not a provider route ID.
     * Live guidance requires a genuine route source. The start-only diagnostic
     * must not generate a route identity, guidance or map frame.
     * No success claim on transport writes or uncorrelated peer messages. */
    internal class Session(
        val parameters: Parameters,
        private val sid: String = UUID.randomUUID().toString()
    ) {
        init {
            require(sid.matches(Regex("(?i)([0-9a-f]{32}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})")))
        }
        enum class Phase { NEW, STARTING, READY, SCENE_PENDING, SCENE_ACCEPTED, REJECTED, ENDED }
        var phase = Phase.NEW
            private set
        var startAccepted = false
            private set
        var glassReady = false
            private set
        var incompatibleStartReply = false
            private set
        var incompatibleReady = false
            private set
        private var startMismatch = emptyList<String>()
        private var readyMismatch = emptyList<String>()
        // Compatibility is scoped to a session with a positively validated
        // default-mode startup response, not inferred from a raw frame.
        private var peerUsesDefaultMode = false
        private var startIngress: String? = null
        private var readyIngress: String? = null
        val startupEvidence: String get() =
            "START_REPLY " + when {
                startAccepted -> "확인"
                presetReplySent -> "응답 송신"
                rejectionCode != null -> "거부($rejectionCode)"
                incompatibleStartReply -> "규격 불일치(" + startMismatch.joinToString(",") + ")"
                else -> startIngress ?: "미수신"
            } + " / GLASS_READY " + when {
                glassReady -> "확인"
                incompatibleReady -> "규격 불일치(" + readyMismatch.joinToString(",") + ")"
                else -> readyIngress ?: "미수신"
            }

        /** A device-originated END_REQUEST, including after the local close
         * packet was created. No transport ACK or physical-screen inference. */
        fun matchesSid(value: String): Boolean = sid == value
        fun peerEndReason(message: ProtocolCodec.Message): Int? =
            (body(message, 3)?.opt("reason_code") as? Int)?.takeIf { it in 1..7 }
        private var scene: NativeRouteScene.Encoded? = null
        private var endSent = false
        private var closedDuringStartup = false
        // A locally prepared route is not proof of acceptance by the glasses.
        private var route: NativeRouteScene.Identity? = null
        private var nextGuidanceSequence = 1L
        private var lastMeasuredGuidanceAt = -1L
        private var lastWeakGuidanceAt = -1L
        // Bounded same-SID correspondence; the live owner checks actual write completion.
        private val recentMeasuredGuidance = linkedMapOf<Long, Long>()
        var hudFirstMeasuredAt: Long? = null
            private set
        private var rasterLimits: NativeNavigationCapabilities.RasterLimits? = null
        private var raster: NativeRasterTransfer? = null

        // Latched, correlated peer milestones; neither is proof of physical pixels.
        var hudFirstFrameMs: Long? = null
            private set
        var mapCommitObserved = false
            private set
        val displayEvidence: String get() =
            "HUD 첫 프레임 회신 " + (hudFirstFrameMs?.let { "확인(${it}ms)" } ?: "미확인") +
                " / PNG 저장 회신 " + (if (mapCommitObserved) "확인" else "미확인") +
                (raster?.recoveryStatus?.let { " / $it" } ?: "") +
                " / 실물 화면 미확인"

        private fun uint(body: JSONObject, key: String): Long? = when (val n = body.opt(key)) {
            is Int -> n.toLong().takeIf { it >= 0 }
            is Long -> n.takeIf { it in 0..0xffffffffL }
            else -> null
        }

        /** Stock 1.0.6.11 0x105C6A40..0x105C6CA4 status serializer,
         * UI 0x108BFEAC -> 0x10737C5C first-frame milestone. Require
         * the active route and already emitted guidance, not just a SID. */
        private fun receiveFirstHudFrame(message: ProtocolCodec.Message) {
            if (phase != Phase.READY && phase != Phase.SCENE_ACCEPTED) return
            if (message.version != 1 || message.type != 0x32 || message.mode !in setOf(0L, 1L) ||
                message.sequence != 0L || message.audio?.isNotEmpty() == true) return
            val text = message.json ?: return
            if (text.length !in 1..8192) return
            val body = runCatching { JSONObject(text) }.getOrNull() ?: return
            val active = route ?: return
            if (body.opt("sid") != sid || !parameters.matchesProfile(body) ||
                uint(body, "route_revision") != active.revision ||
                uint(body, "route_generation") != active.generation ||
                body.opt("route_token") != active.token ||
                body.opt("reason") != "HUD_FIRST_FRAME") return
            val guidance = uint(body, "last_guidance_seq") ?: return
            if (guidance !in 1L until nextGuidanceSequence) return
            val elapsed = uint(body, "hud_first_frame_ms") ?: return
            if (hudFirstFrameMs == null) hudFirstFrameMs = elapsed
            recentMeasuredGuidance[guidance]?.let { hudFirstMeasuredAt = it }
        }

        /** Use only limits from this authenticated connection's actual 0x31 reply. */
        fun configureRaster(capabilities: NativeNavigationCapabilities) {
            check(phase == Phase.NEW && parameters.profile == Profile.RASTER_FRAME)
            check(capabilities.phoneGuidance && capabilities.guidance && capabilities.maps)
            rasterLimits = checkNotNull(capabilities.raster)
        }

        val rasterView get() = raster?.viewRequest
        val rasterState get() = raster?.state
        val rasterMapReport get() = raster?.mapReport
        fun submitRaster(request: NativeRasterTransfer.ViewRequest, png: ByteArray): Boolean =
            raster?.submit(request, png) == true
        fun submitLiveRaster(request: NativeRasterTransfer.ViewRequest, png: ByteArray) =
            raster?.submitResult(request, png) ?: NativeRasterTransfer.Submission.NOT_READY
        fun nextRasterWrite(sequence: Int, nowMs: Long) = raster?.nextWrite(sequence, nowMs)
        fun discardExpiredPartialRaster(): Boolean = raster?.discardExpiredPartial() == true
        fun discardUnsentRasterFragment(write: NativeRasterTransfer.Write): Boolean =
            raster?.discardUnsentFragment(write) == true
        fun rasterWritten(write: NativeRasterTransfer.Write, success: Boolean, nowMs: Long) {
            raster?.written(write, success, nowMs)
        }
        var rejectionCode: Int? = null
            private set
        /** First confirmed reason of a correlated peer END, latched when the
         * session transitions to ENDED by receiving it. A local close frame
         * alone leaves this null, so no unconfirmed reason is ever implied. */
        var confirmedPeerEndReason: Int? = null
            private set

        /** Caller must verify actual negotiated capabilities and source availability
         * for live navigation. The bounded start-only probe sends no guidance.
         * Code 0 is a request, never a received ACK. */
        fun startFrame(sequence: Int): ByteArray {
            check(phase == Phase.NEW)
            if (parameters.profile == Profile.RASTER_FRAME) check(rasterLimits != null)
            val body = parameters.json().put("sid", sid).put("trigger", 1).put("code", 0)
            val packet = ProtocolCodec.display(0x20, sequence, 1, body.toString())
            phase = Phase.STARTING
            return packet
        }
        /** Reply to an already validated initial glasses preset, using its SID.
         * GLASS_READY is still required; this outgoing reply is not peer ACK. */
        fun acceptInitialPresetFrame(sequence: Int): ByteArray {
            check(phase == Phase.NEW && parameters.profile == Profile.RASTER_FRAME && rasterLimits != null)
            val packet = ProtocolCodec.display(0x20, sequence, 2,
                parameters.json().put("sid", sid).put("code", 0).put("text", "").toString())
            phase = Phase.STARTING
            presetReplySent = true
            return packet
        }
        private var presetReplySent = false
        // v2043 field trace: START_REPLY and GLASS_READY arrived on SPP with
        // PbMsg mode=0, while the older 1.0.6.11 static serializer uses mode=2.
        // Mode is not the session identity; still require the exact SID and
        // zero inner sequence, version, type and a bounded JSON-only body.
        private fun envelopeProblem(message: ProtocolCodec.Message, type: Int): String? = when {
            message.type != type -> "type"
            message.version != 1 -> "version"
            message.sequence != 0L -> "sequence"
            message.mode != 2L && !(message.mode == 0L && (type in setOf(2, 4) ||
                (type == 3 && peerUsesDefaultMode))) -> "mode"
            message.audio?.isNotEmpty() == true -> "binary"
            message.json.orEmpty().length !in 1..8192 -> "json-size"
            else -> null
        }
        private fun body(message: ProtocolCodec.Message, type: Int): JSONObject? {
            if (envelopeProblem(message, type) != null) return null
            return runCatching { JSONObject(checkNotNull(message.json)) }.getOrNull()?.takeIf { it.opt("sid") == sid }
        }
        private fun ingressEvidence(message: ProtocolCodec.Message, type: Int): String {
            val problem = envelopeProblem(message, type)
            if (problem != null) return "수신·규격 불일치($problem)"
            val parsed = runCatching { JSONObject(checkNotNull(message.json)) }.getOrNull()
                ?: return "수신·JSON 오류"
            return if (parsed.opt("sid") != sid) "수신·세션 불일치" else "수신·본문 검증 대기"
        }
        private fun readyProblems(response: JSONObject): List<String> {
            val runtime = response.opt("runtime_version") as? String
            return parameters.mismatchFields(response, reply = false) +
                if (runtime.isNullOrBlank() || runtime.toByteArray(Charsets.UTF_8).size > 128)
                    listOf("runtime_version:missing/invalid") else emptyList()
        }

        /** Cancellation can overtake a valid startup reply. Learn the observed
         * default encoding only for the closing SID, without resurrecting START,
         * READY, raster, or a route. The service restricts this to the same link. */
        fun observeClosingStartupMode(message: ProtocolCodec.Message): Boolean {
            if (!closedDuringStartup || !endSent || phase != Phase.ENDED ||
                peerUsesDefaultMode || message.mode != 0L) return false
            val valid = when (message.type) {
                2 -> {
                    if (startAccepted || presetReplySent) return false
                    val reply = body(message, 2) ?: return false
                    val code = reply.opt("code") as? Int ?: return false
                    code in 1..52 || (code == 0 && parameters.matchesReply(reply))
                }
                4 -> {
                    if (glassReady) return false
                    val response = body(message, 4) ?: return false
                    readyProblems(response).isEmpty()
                }
                else -> false
            }
            if (valid) peerUsesDefaultMode = true
            return valid
        }

        fun receive(message: ProtocolCodec.Message) {
            if (phase == Phase.NEW || phase == Phase.ENDED) return
            if (message.type == 0x32) {
                receiveFirstHudFrame(message)
                return
            }
            if (message.type == 3) {
                val reason = peerEndReason(message)
                if (reason != null) {
                    if (confirmedPeerEndReason == null) confirmedPeerEndReason = reason
                    phase = Phase.ENDED
                    scene = null
                    route = null
                    raster?.close()
                    raster = null
                }
                return
            }
            if (phase == Phase.STARTING) {
                when (message.type) {
                    2 -> {
                        if (startAccepted || presetReplySent) return
                        startIngress = ingressEvidence(message, 2)
                        val reply = body(message, 2) ?: return
                        val code = reply.opt("code") as? Int
                        if (code == null || code !in 0..52) {
                            startIngress = "수신·code 오류"
                            return
                        }
                        if (code != 0) {
                            // A valid negative START_REPLY still establishes the
                            // lifecycle envelope of this exact SID. Accept its
                            // subsequent END in that mode without accepting START
                            // or authorizing any route/display data.
                            if (message.mode == 0L) peerUsesDefaultMode = true
                            // Confirmation or rejection: never auto-confirm.
                            rejectionCode = code
                            phase = Phase.REJECTED
                            return
                        }
                        startMismatch = parameters.mismatchFields(reply, reply = true)
                        if (startMismatch.isNotEmpty()) {
                            incompatibleStartReply = true
                            return
                        }
                        if (message.mode == 0L) peerUsesDefaultMode = true
                        startAccepted = true
                    }
                    4 -> {
                        if (glassReady) return
                        readyIngress = ingressEvidence(message, 4)
                        val response = body(message, 4) ?: return
                        readyMismatch = readyProblems(response)
                        if (readyMismatch.isNotEmpty()) {
                            incompatibleReady = true
                            return
                        }
                        if (message.mode == 0L) peerUsesDefaultMode = true
                        glassReady = true
                    }
                }
                if ((startAccepted || presetReplySent) && glassReady) phase = Phase.READY
            } else if (phase == Phase.READY && raster?.receive(rasterEnvelope(message)) == true) {
                if (message.type == 0x36 && raster?.state == NativeRasterTransfer.State.COMMITTED)
                    mapCommitObserved = true
                return
            } else if (phase == Phase.SCENE_PENDING && scene?.committed(message) == true) {
                phase = Phase.SCENE_ACCEPTED
            }
        }

        // The live peer omitted mode for both lifecycle messages. On that
        // exact validated session, allow the same default encoding for known
        // raster controls only; the downstream parser still checks every
        // SID, route, view, frame, CRC, dimension and result field. The raster
        // variant is a compatibility inference, not yet field-observed.
        private fun rasterEnvelope(message: ProtocolCodec.Message): ProtocolCodec.Message {
            if (!peerUsesDefaultMode || message.mode != 0L) return message
            return when (message.type) {
                0x36, 0x37, 0x38 -> message.copy(mode = 1L)
                0x39 -> message.copy(mode = 2L)
                else -> message
            }
        }

        /** First scene registers revision=1 in stock runtime. The provider supplies
         * the genuine route token and both geometries; no guessed local segment. */
        fun initialScene(generation: Long, token: String, sceneId: String,
                         overview: NativeRouteScene.Geometry, local: NativeRouteScene.Geometry): List<NativeRouteScene.Fragment> {
            check(phase == Phase.READY && parameters.profile.scene == "ROUTE_SCENE_V1")
            val identity = NativeRouteScene.Identity(sid, 1, generation, token)
            val encoded = NativeRouteScene.encode(identity, sceneId, parameters.travelMode, overview, local)
            route = identity
            scene = encoded
            phase = Phase.SCENE_PENDING
            return encoded.fragments
        }

        /** Prepare 0x34 only after matching START_REPLY and GLASS_READY.
         * Raster/NONE registers revision 1 through the first genuine update;
         * scene profiles require an acknowledged initial scene first.
         * This initial implementation refuses route replacement/rerouting.
         * It does not manufacture observations or refresh stale provider data. */
        fun guidanceFrame(sequence: Int, generation: Long, token: String,
                          snapshot: NativePhoneGuidance.Snapshot, nowMs: Long): ByteArray {
            check((parameters.profile == Profile.RASTER_FRAME && phase == Phase.READY) ||
                (parameters.profile.scene == "ROUTE_SCENE_V1" && phase == Phase.SCENE_ACCEPTED))
            // Wire order is guidance_seq. A weak-status observation has no
            // measured position; do not advance the real-fix watermark with it.
            val previous = if (snapshot.gpsSignalWeak)
                maxOf(lastMeasuredGuidanceAt, lastWeakGuidanceAt) else lastMeasuredGuidanceAt
            check(snapshot.observedAtMs > previous && snapshot.freshAt(nowMs))
            val identity = route ?: NativeRouteScene.Identity(sid, 1, generation, token)
            check(identity.generation == generation && identity.token == token)
            val packet = NativePhoneGuidance.frame(sequence, identity, nextGuidanceSequence,
                parameters, snapshot, nowMs)
            route = identity
            if (parameters.profile == Profile.RASTER_FRAME && raster == null) {
                raster = NativeRasterTransfer(identity, checkNotNull(rasterLimits))
            }
            if (!snapshot.gpsSignalWeak && !snapshot.arrival) {
                recentMeasuredGuidance[nextGuidanceSequence] = snapshot.observedAtMs
                if (recentMeasuredGuidance.size > 16)
                    recentMeasuredGuidance.remove(recentMeasuredGuidance.keys.first())
            }
            nextGuidanceSequence++
            if (snapshot.gpsSignalWeak) lastWeakGuidanceAt = snapshot.observedAtMs
            else lastMeasuredGuidanceAt = snapshot.observedAtMs
            return packet
        }

        /** Explicit phone-side termination. Stock reason table index 2 = MOBILE_APP_CLOSE.
         * The returned packet is not a proof of device-side termination. */
        fun closeFrame(sequence: Int): ByteArray? {
            if (phase == Phase.NEW || phase == Phase.ENDED || endSent) return null
            closedDuringStartup = phase == Phase.STARTING
            endSent = true
            phase = Phase.ENDED
            scene = null
            route = null
            raster?.close()
            raster = null
            return phoneCloseFrame(sequence, sid)
        }
        override fun toString() = "Session(phase=" + phase.name + ")"
    }
}
