// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Per-service readiness for the facts the app learns from the glasses after the authenticated
 * link reaches FULL (05 결함 원장 A01).
 *
 * The previous readiness was monolithic. `BridgeService` started one initialization job on the
 * FULL transition, and that job read four independent facts in a single blocking operation on the
 * one device-request queue: the launcher settings snapshot (which carries
 * `privacyConfig.mic_switch`), the recorder state (0x0e), the general status and the firmware
 * version (0x09) — plus a send-only clock sync. While it ran, `DeviceSettingsState.busy` was true
 * and one aggregate `DeviceReadback` stood for "the device answered". Every surface read the same
 * aggregate, so:
 *
 *  - a surface whose own facts had already arrived still waited until the last optional read
 *    finished, and
 *  - one slow or missing read (a firmware query that waited out both transports, or a status
 *    reply the firmware never sent) held back surfaces that never needed it.
 *
 * This ledger records each fact on its own — unrequested, in flight, or settled as reported /
 * absent / failed — and answers per surface whether that surface's *minimal* facts are known.
 * A missing fact is never treated as a known one, and a settled absence is reported with the fact
 * that is missing instead of an open-ended "waiting for initialization".
 *
 * The clock sync is deliberately not a fact: it is a send-only command whose application the
 * firmware never confirms, so no surface may wait for it.
 */

/** One read-only fact the app asks the glasses for once per authenticated connection. */
internal enum class InitializationFact(
    /** Short name for the diagnostics line. */
    val title: String,
    /** Shown while the fact is still being read. */
    val awaiting: String,
    /** Shown once the read settled without the fact. */
    val missing: String,
) {
    SETTINGS("설정", "안경 설정 회신 대기", "안경 설정을 읽지 못함"),
    MICROPHONE("마이크", "안경 마이크 상태 확인 대기", "안경 마이크 상태를 확인하지 못함"),
    RECORDER("녹음 상태", "안경 녹음 상태 확인 대기", "안경 녹음 상태를 확인하지 못함"),
    STATUS("상태", "안경 상태 회신 대기", "안경 상태를 읽지 못함"),
    FIRMWARE("펌웨어", "펌웨어 버전 확인 대기", "펌웨어 버전을 확인하지 못함"),
    ;

    companion object {
        /** Every fact the connection's initialization read requests. */
        val ALL: List<InitializationFact> = entries.toList()
    }
}

/** What this authenticated connection knows about one fact. */
internal enum class FactOutcome {
    /** No read for this fact has been started or reported for this connection. */
    UNREQUESTED,

    /** A read is in flight. */
    PENDING,

    /** The glasses reported the fact for this connection. */
    REPORTED,

    /** The read completed and the glasses' reply did not contain the fact. */
    ABSENT,

    /** The read itself failed or was abandoned; nothing was learned. */
    FAILED,
    /** Explicit invalidation of an observed value; stored as ABSENT, not a failed later read. */
    INVALIDATED,
    ;

    /** A settled fact is no longer in flight, whether or not it was learned. */
    val settled: Boolean get() = this == REPORTED || this == ABSENT || this == FAILED || this == INVALIDATED
}

/** A glass-facing surface that may act only on the facts it actually needs. */
internal enum class ServiceSurface(val label: String, val ready: String) {
    /** A stock menu start (0x13 subtitle / 0x17 AI hint) held for this connection's microphone flag. */
    EARLY_MENU_START("순정 메뉴", "안경 마이크 상태 확인됨 · 시작 조건 별도"),

    /** Preparing and starting a real stock navigation session. */
    NATIVE_NAVIGATION("순정 내비", "순정 내비 시작 조건 확인됨 · 기능 동작은 별도 증거"),

    /** The device settings / status presentation (state and settings snapshot, status, version). */
    DEVICE_SETUP("기기 설정", "상태·설정·펌웨어 회신 확인"),
    ;

    companion object {
        /**
         * The minimal fact set each surface needs. Adding a surface means adding its row here:
         * a surface never inherits another surface's facts.
         */
        fun required(surface: ServiceSurface): List<InitializationFact> = when (surface) {
            // A partial general-settings report can settle SETTINGS while the microphone
            // read is still waiting for its BLE fallback. Keep the two facts separate.
            EARLY_MENU_START -> listOf(InitializationFact.MICROPHONE)
            // A stock navigation start needs the current settings snapshot and a *reported*
            // recorder state; it does not wait for status, firmware or the clock.
            NATIVE_NAVIGATION -> listOf(InitializationFact.SETTINGS, InitializationFact.RECORDER)
            DEVICE_SETUP -> listOf(InitializationFact.SETTINGS, InitializationFact.STATUS, InitializationFact.FIRMWARE)
        }
    }
}

internal enum class ReadinessState { READY, WAITING, BLOCKED }

internal data class ServiceReadiness(
    val surface: ServiceSurface,
    val state: ReadinessState,
    /** Facts still in flight or not yet requested when the rest are known. */
    val waitingFor: List<InitializationFact>,
    /** User-facing explanation of the state; never claims a fact that was not reported. */
    val reason: String,
) {
    val ready: Boolean get() = state == ReadinessState.READY
}

/**
 * Records each initialization fact separately for one authenticated connection. Main-thread
 * bookkeeping in the service; synchronized so a fact reported from a worker-posted callback can
 * never interleave with a link reset.
 */
internal data class PeerCapabilityObservation(val result: String?, val capabilities: Map<String, String>,
                                              val source: String)

/** Null = not sent / not observed. Empty map = a real empty list.
 * A successful local write is never evidence of peer application. */
internal data class LinkCapabilityEvidence(
    val generation: Int? = null,
    val bleHostCapabilities: Map<String, String>? = null,
    val sppHostCapabilities: Map<String, String>? = null,
    val peerReply: PeerCapabilityObservation? = null,
    val peerChange: PeerCapabilityObservation? = null,
    val latestPeer: PeerCapabilityObservation? = null,
    val firstPreFullReply: PeerCapabilityObservation? = null,
    val firstPreFullChange: PeerCapabilityObservation? = null,
) {
    /** Different transports have no proved shared delivery order. A conflicting
     * successful reply and change are evidence of two observations, not proof
     * that either registry is currently authoritative. Never prefer a type
     * unconditionally; retain both raw observations and permit convergence. */
    val peerOrderingAmbiguous: Boolean
        get() {
            val reply = peerReply ?: return false
            val change = peerChange ?: return false
            return reply.result == "OK" && change.result == null &&
                reply.source != change.source && reply.capabilities != change.capabilities
        }

    val peerCapabilities: Map<String, String>?
        get() = if (peerOrderingAmbiguous) null
            else latestPeer?.takeIf { it.result == null || it.result == "OK" }?.capabilities

    fun summary(): String {
        fun support(value: Map<String, String>?) = when {
            value == null -> "미전송"
            value.isEmpty() -> "빈 목록 전송"
            else -> "${value.size}개 지원 전송"
        }
        fun peer(value: PeerCapabilityObservation?) =
            value?.let { "${it.source} ${it.result ?: "UPDATE"} ${it.capabilities.size}개" } ?: "미수신"
        return "세대=${generation ?: "-"} · BLE=${support(bleHostCapabilities)} · SPP=${support(sppHostCapabilities)}" +
            " · FULL 전 첫 회신=${peer(firstPreFullReply)} · FULL 전 첫 통지=${peer(firstPreFullChange)}" +
            " · 기기 최신 회신=${peer(peerReply)} · 최신 변경 통지=${peer(peerChange)} · 순서=${if (peerOrderingAmbiguous) "미확인" else "수신순"} · 안경 등록 적용 미확인"
    }
}

internal class InitializationLedger {
    private val outcomes = LinkedHashMap<InitializationFact, FactOutcome>()
    private var capability = LinkCapabilityEvidence()

    @Synchronized fun capabilityEvidence(): LinkCapabilityEvidence = capability

    /** Only authenticated current ingress/dispatch, never delayed completion. */
    @Synchronized fun beginCapabilityGeneration(generation: Int): Boolean {
        val previous = capability.generation
        if (previous != null && generation < previous) return false
        if (previous != generation) capability = LinkCapabilityEvidence(generation = generation)
        return true
    }

    @Synchronized fun hostCapabilityWritten(generation: Int, ble: Boolean,
                                            capabilities: Map<String, String>): Boolean {
        if (capability.generation != generation) return false
        val snapshot = capabilities.toMap()
        capability = if (ble) capability.copy(bleHostCapabilities = snapshot)
            else capability.copy(sppHostCapabilities = snapshot)
        return true
    }

    /** Type 3 is not a type 2 query receipt. */
    @Synchronized fun observePeerCapability(generation: Int, kind: Int,
                                            observation: PeerCapabilityObservation, preFull: Boolean = false): Boolean {
        if (capability.generation != generation) return false
        val snapshot = observation.copy(capabilities = observation.capabilities.toMap())
        return when (kind) {
            2 -> {
                capability = capability.copy(peerReply = snapshot, latestPeer = snapshot,
                    firstPreFullReply = capability.firstPreFullReply ?: snapshot.takeIf { preFull && it.source == "BLE" })
                true
            }
            3 -> {
                capability = capability.copy(peerChange = snapshot, latestPeer = snapshot,
                    firstPreFullChange = capability.firstPreFullChange ?: snapshot.takeIf { preFull && it.source == "BLE" })
                false
            }
            else -> false
        }
    }

    @Synchronized fun outcome(fact: InitializationFact): FactOutcome = outcomes[fact] ?: FactOutcome.UNREQUESTED

    /** True once a read for this fact ended; a settled absence is a fact, not something in flight. */
    @Synchronized fun isSettled(fact: InitializationFact): Boolean = outcome(fact).settled

    /** Mark a fact as being read. An already settled fact is not downgraded to in flight. */
    @Synchronized fun begin(fact: InitializationFact) {
        if (!outcome(fact).settled) outcomes[fact] = FactOutcome.PENDING
    }

    @Synchronized fun beginAll(facts: Collection<InitializationFact> = InitializationFact.ALL) = facts.forEach(::begin)

    /** A new explicit menu request may retry a failed/missing read, not
     * an already reported fact or a read that is still running. */
    @Synchronized fun retryMissing(fact: InitializationFact): Boolean {
        if (outcome(fact) !in setOf(FactOutcome.ABSENT, FactOutcome.FAILED)) return false
        outcomes[fact] = FactOutcome.PENDING
        return true
    }

    /** Record what a finished read found. Only settled outcomes are accepted. */
    @Synchronized fun settle(fact: InitializationFact, outcome: FactOutcome) {
        require(outcome.settled) { "정착되지 않은 사실 상태는 기록하지 않습니다: $outcome" }
        if (outcome == FactOutcome.INVALIDATED) {
            outcomes[fact] = FactOutcome.ABSENT
            return
        }
        // A failed subsequent read does not erase an observed fact on this link.
        // The value itself is owned by the current-link device report handler.
        if (outcomes[fact] != FactOutcome.REPORTED || outcome == FactOutcome.REPORTED)
            outcomes[fact] = outcome
    }

    /** A connection's read was abandoned or failed before it settled: do not leave facts in flight. */
    @Synchronized fun abandon() {
        outcomes.forEach { (fact, outcome) ->
            if (outcome == FactOutcome.UNREQUESTED || outcome == FactOutcome.PENDING) outcomes[fact] = FactOutcome.FAILED
        }
    }

    /** A new authenticated link owns its own facts; nothing carries over. */
    @Synchronized fun reset() {
        outcomes.clear()
        capability = LinkCapabilityEvidence()
    }

    @Synchronized fun readiness(surface: ServiceSurface): ServiceReadiness {
        val required = ServiceSurface.required(surface)
        val waiting = required.filter { val outcome = outcome(it); outcome == FactOutcome.UNREQUESTED || outcome == FactOutcome.PENDING }
        val unlearned = required.firstOrNull { val outcome = outcome(it); outcome == FactOutcome.ABSENT || outcome == FactOutcome.FAILED }
        return when {
            // A settled absence is reported with the fact that is missing, even while another
            // required read is still in flight.
            unlearned != null -> ServiceReadiness(surface, ReadinessState.BLOCKED, waiting, unlearned.missing)
            waiting.isNotEmpty() -> ServiceReadiness(surface, ReadinessState.WAITING, waiting, waiting.first().awaiting)
            else -> ServiceReadiness(surface, ReadinessState.READY, emptyList(), surface.ready)
        }
    }

    /** Diagnostics only: one token per fact, never a claim that a value was usable. */
    @Synchronized fun summary(): String = InitializationFact.ALL.joinToString(" · ") { fact ->
        fact.title + "=" + when (outcome(fact)) {
            FactOutcome.UNREQUESTED -> "미요청"
            FactOutcome.PENDING -> "대기"
            FactOutcome.REPORTED -> "확인"
            FactOutcome.ABSENT, FactOutcome.INVALIDATED -> "회신없음"
            FactOutcome.FAILED -> "실패"
        }
    }
}
