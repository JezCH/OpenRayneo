// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Phone-side boundary evidence, NOT correlated distributed traces.
 * Each observation has its own scope. Never turn design edges green
 * merely because two endpoints are ready. No text, IDs or payloads.
 */
internal object NexusBoundaries {
    enum class Outcome { OBSERVED, WAITING, RESTRICTED, ERROR, INACTIVE, UNKNOWN }
    enum class Kind(val from: String, val to: String, val label: String, val related: List<String>) {
        LINK("glasses", "phone-transport", "안경 → 휴대폰 연결", listOf("link")),
        READBACK("device-reply", "phone-settings", "기기 응답 → 앱 상태", listOf("link","glasses-mic","firmware-ai")),
        PACKET("glasses-audio", "phone-packet", "안경 음성 → 패킷 수신", listOf("glasses-audio","link")),
        PCM("phone-packet", "phone-pcm", "패킷 → PCM 디코딩", listOf("glasses-audio","asr-config")),
        MEDIA_PCM("phone-playback", "media-pcm", "휴대폰 재생음 → PCM", listOf("caption")),
        MEDIA_FINAL("media-session", "asr-final", "미디어 자막 → 확정 인식", listOf("caption","asr-config")),
        HUD_WRITE("phone-page", "local-write", "앱 화면 → 로컬 전송 완료", listOf("hud","link")),
        HUD_PHYSICAL("local-write", "physical-hud", "로컬 전송 → 실제 안경 표시", listOf("hud")),
        NOTIFICATION("android-listener", "navigation-entry", "알림 → 선택된 길 안내", listOf("navigation","notifications"));
    }
    data class Input(
        val available: Boolean,
        val linkPhase: String, val disconnecting: Boolean, val bluetoothAllowed: Boolean,
        val readback: String,
        val audioActive: Boolean, val audioPhase: String, val audioPackets: Long, val audioSamples: Long,
        val audioDropped: Int,
        val mediaPhase: String, val mediaSession: Boolean, val mediaSamples: Long,
        val mediaNonzero: Boolean, val mediaDropped: Long, val mediaFinals: Long,
        val hudYielded: Boolean, val hudError: Boolean, val pagePhase: String?,
        val pagePaused: Boolean, val pageWritten: Boolean,
        val navigationEnabled: Boolean, val notificationAllowed: Boolean,
        val listenerConnected: Boolean, val instructionPresent: Boolean
    )
    data class Observation(val kind: Kind, val outcome: Outcome, val reason: String, val facts: String)
    fun evaluate(i: Input): List<Observation> {
        fun observation(k: Kind, state: Outcome, code: String, facts: String = "") = Observation(k,state,code,facts)
        if (!i.available) return Kind.entries.map { observation(it, Outcome.UNKNOWN, "SERVICE_UNAVAILABLE") }
        val full = i.bluetoothAllowed && i.linkPhase == "FULL" && !i.disconnecting
        val audioFacts = "packets=${i.audioPackets} samples=${i.audioSamples} dropped=${i.audioDropped} scope=decoder-generation"
        val mediaFacts = "samples=${i.mediaSamples} nonzero=${i.mediaNonzero} dropped=${i.mediaDropped} scope=capture-attempt"
        val mediaRunning = i.mediaSession && i.mediaPhase in setOf("STARTING","CAPTURING","STOPPING")
        return listOf(
            when {
                !i.bluetoothAllowed -> observation(Kind.LINK, Outcome.RESTRICTED, "BLUETOOTH_PERMISSION")
                i.disconnecting || i.linkPhase == "CLOSING" -> observation(Kind.LINK, Outcome.WAITING, "LINK_CLOSING")
                full -> observation(Kind.LINK, Outcome.OBSERVED, "FULL_LINK", "scope=current-link")
                i.linkPhase == "BLE_ONLY" -> observation(Kind.LINK, Outcome.RESTRICTED, "SPP_INCOMPLETE")
                i.linkPhase in setOf("SCANNING","CONNECTING","RETRY_WAIT") -> observation(Kind.LINK, Outcome.WAITING, "LINK_PENDING")
                i.linkPhase == "DISCONNECTED" -> observation(Kind.LINK, Outcome.INACTIVE, "LINK_DISCONNECTED")
                else -> observation(Kind.LINK, Outcome.UNKNOWN, "LINK_UNKNOWN")
            },
            when {
                !full -> observation(Kind.READBACK, Outcome.UNKNOWN, "FULL_LINK_NOT_CURRENT")
                i.readback == "VERIFIED" -> observation(Kind.READBACK, Outcome.OBSERVED, "STATUS_AND_SETTINGS_REPLY")
                i.readback in setOf("STATUS_ONLY","SETTINGS_ONLY") -> observation(Kind.READBACK, Outcome.WAITING, i.readback)
                i.readback == "FAILED" -> observation(Kind.READBACK, Outcome.ERROR, "READBACK_FAILED")
                else -> observation(Kind.READBACK, Outcome.WAITING, "READBACK_PENDING")
            },
            when {
                !i.audioActive -> observation(Kind.PACKET, Outcome.INACTIVE, "DECODER_INACTIVE")
                !full -> observation(Kind.PACKET, Outcome.UNKNOWN, "FULL_LINK_NOT_CURRENT",audioFacts)
                i.audioPhase == "WAITING_PACKET" -> observation(Kind.PACKET, Outcome.WAITING, "NO_RECENT_PACKET",audioFacts)
                i.audioPhase == "FAILED" && i.audioPackets > 0 -> observation(Kind.PACKET, Outcome.OBSERVED, "PACKET_SEEN_BEFORE_DECODER_FAILURE",audioFacts)
                i.audioPhase in setOf("WAITING_PCM","STALLED","RECEIVING") && i.audioPackets > 0 -> observation(Kind.PACKET, Outcome.OBSERVED, "PACKET_RECEIVED",audioFacts)
                else -> observation(Kind.PACKET, Outcome.UNKNOWN, "PACKET_EVIDENCE_UNKNOWN",audioFacts)
            },
            when {
                !i.audioActive -> observation(Kind.PCM, Outcome.INACTIVE, "DECODER_INACTIVE")
                !full -> observation(Kind.PCM, Outcome.UNKNOWN, "FULL_LINK_NOT_CURRENT",audioFacts)
                i.audioPhase == "FAILED" -> observation(Kind.PCM, Outcome.ERROR, "DECODER_FAILED",audioFacts)
                i.audioPhase == "STALLED" -> observation(Kind.PCM, Outcome.RESTRICTED, "PCM_STALLED",audioFacts)
                i.audioPhase == "RECEIVING" && i.audioSamples > 0 && i.audioDropped == 0 -> observation(Kind.PCM, Outcome.OBSERVED, "PCM_RECEIVED",audioFacts)
                i.audioPhase == "RECEIVING" && i.audioDropped > 0 -> observation(Kind.PCM, Outcome.RESTRICTED, "PCM_WITH_LOSS",audioFacts)
                i.audioPhase in setOf("WAITING_PACKET","WAITING_PCM") -> observation(Kind.PCM, Outcome.WAITING, i.audioPhase,audioFacts)
                else -> observation(Kind.PCM, Outcome.UNKNOWN, "PCM_EVIDENCE_UNKNOWN",audioFacts)
            },
            when {
                i.mediaPhase == "ERROR" -> observation(Kind.MEDIA_PCM, Outcome.ERROR, "MEDIA_CAPTURE_ERROR",mediaFacts)
                !mediaRunning -> observation(Kind.MEDIA_PCM, Outcome.INACTIVE, "MEDIA_INACTIVE")
                i.mediaDropped > 0 -> observation(Kind.MEDIA_PCM, Outcome.RESTRICTED, "MEDIA_LOSS_OBSERVED",mediaFacts)
                i.mediaSamples > 0 && i.mediaNonzero -> observation(Kind.MEDIA_PCM, Outcome.OBSERVED, "MEDIA_NONZERO_SEEN",mediaFacts)
                i.mediaSamples > 0 -> observation(Kind.MEDIA_PCM, Outcome.OBSERVED, "MEDIA_PCM_SILENT",mediaFacts)
                else -> observation(Kind.MEDIA_PCM, Outcome.WAITING, "MEDIA_PCM_PENDING",mediaFacts)
            },
            when {
                !mediaRunning -> observation(Kind.MEDIA_FINAL, Outcome.UNKNOWN, "NO_CURRENT_MEDIA_ATTEMPT")
                i.mediaFinals > 0 -> observation(Kind.MEDIA_FINAL, Outcome.OBSERVED, "MEDIA_FINAL_SEEN","count=${i.mediaFinals} scope=capture-attempt")
                else -> observation(Kind.MEDIA_FINAL, Outcome.WAITING, "MEDIA_FINAL_PENDING","count=0 scope=capture-attempt")
            },
            when {
                i.hudError -> observation(Kind.HUD_WRITE, Outcome.ERROR, "HUD_ERROR_PRESENT")
                i.hudYielded -> observation(Kind.HUD_WRITE, Outcome.RESTRICTED, "HUD_YIELDED")
                !full -> observation(Kind.HUD_WRITE, Outcome.UNKNOWN, "FULL_LINK_NOT_CURRENT")
                i.pagePhase == null -> observation(Kind.HUD_WRITE, Outcome.INACTIVE, "NO_APP_PAGE")
                i.pagePaused -> observation(Kind.HUD_WRITE, Outcome.RESTRICTED, "PAGE_PAUSED")
                i.pagePhase == "READY" && i.pageWritten -> observation(Kind.HUD_WRITE, Outcome.OBSERVED, "CURRENT_CONTENT_WRITE_MATCH","scope=current-app-page physicalHud=unknown")
                else -> observation(Kind.HUD_WRITE, Outcome.WAITING, "CURRENT_CONTENT_WRITE_PENDING")
            },
            observation(Kind.HUD_PHYSICAL, Outcome.UNKNOWN, "PHYSICAL_HUD_UNOBSERVED"),
            when {
                !i.navigationEnabled -> observation(Kind.NOTIFICATION, Outcome.INACTIVE, "NAV_FEED_OFF")
                !i.notificationAllowed -> observation(Kind.NOTIFICATION, Outcome.RESTRICTED, "NOTIFICATION_PERMISSION")
                !i.listenerConnected -> observation(Kind.NOTIFICATION, Outcome.RESTRICTED, "LISTENER_NOT_CONNECTED")
                i.instructionPresent -> observation(Kind.NOTIFICATION, Outcome.OBSERVED, "SELECTED_INSTRUCTION_PRESENT","scope=retained-selected-entry freshness=unknown")
                else -> observation(Kind.NOTIFICATION, Outcome.WAITING, "INSTRUCTION_PENDING")
            }
        )
    }
    fun export(observations: List<Observation>, capturedAt: Long): String = buildString {
        appendLine("[Nexus phone boundary evidence v1]")
        appendLine("capturedAt=$capturedAt count=${observations.size} scope=independent-current-snapshots correlatedRun=unknown physicalHud=unknown")
        observations.forEach { e ->
            appendLine("boundary=${e.kind.name} from=${e.kind.from} to=${e.kind.to} outcome=${e.outcome} reason=${e.reason} related=${e.kind.related.joinToString(",")}" + if (e.facts.isBlank()) "" else " ${e.facts}")
        }
        appendLine("[Nexus phone boundary evidence end]")
    }
}
