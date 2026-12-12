// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * A07 — the stock navigation feature reports three separate things, never one.
 *
 * The defect ledger (05 결함 원장 A07) recorded `nativeNavCoreReadbackFinished = true` on
 * completion: one boolean stood for "we asked the glasses", and every surface read it as "the
 * feature is ready". The stock 1.0.6.11 contract proves these are different facts on different
 * sides of the link:
 *
 *  - **attempted**: this phone wrote something — a prepared provider route, the 0x06
 *    `app.navigation.main` registry entry, or the 0x20 START_REQUEST. A socket write says the
 *    bytes left the phone; it says nothing about the peer.
 *  - **verified**: the peer replied on this authenticated connection — the 0x30 navigation
 *    capability reply (0x31), START_REPLY (type 2, code 0, profile fields matching) and
 *    GLASS_READY (type 4 with `runtime_version`). These are the only evidence of admission; the
 *    outgoing reply to a glasses-originated preset is still only an attempt.
 *  - **feature ready**: the real chain ran — a genuine provider route was prepared *and*
 *    START_REPLY/GLASS_READY arrived *and* a route-registering guidance frame was written *and*
 *    the peer reported its first HUD frame (0x32 `reason=HUD_FIRST_FRAME`, carrying this
 *    session's sid/route identity). The raster commit (0x36 COMMITTED) is recorded as extra
 *    evidence. Physical pixels on the lens are never observable from this process, so the
 *    highest level still says so.
 *
 * The same split is the standard way to keep a reported state from pretending to be the desired
 * state: Kubernetes reports `status.observedGeneration` next to the spec generation so that
 * "written" and "observed by the component that acts on it" are never confused (Kubernetes API
 * conventions, `ObservedGeneration`). This file is that model for the navigation feature: a
 * level is only reached by its own evidence, a lower level never promotes itself, and the level
 * names the evidence that is still missing.
 *
 * A second consequence is that an attempt must not erase verification: a capability re-query, a
 * failed START write or a closed diagnostic session does not un-learn what the peer already
 * reported on this connection, so [NavigationEvidenceLatch] keeps the highest level this
 * connection actually reached while the live snapshot keeps describing the current attempt.
 */
internal enum class NavigationEvidenceLevel(val rank: Int, val title: String, val claim: String) {
    /** Nothing was written for the native navigation feature on this connection. */
    NONE(0, "시도 없음", "순정 내비 시도 없음"),

    /** This phone wrote a route/registry/START; no peer reply proves admission yet. */
    ATTEMPTED(1, "시도만 확인", "이번 연결에 순정 내비 시도만 있고 안경 회신은 미확인"),

    /** The peer replied on this connection: capability profile, START_REPLY and GLASS_READY. */
    VERIFIED(2, "안경 회신 확인", "공급자→START→READY 회신 확인 · 길 안내·HUD 전송 미확인"),

    /** The real chain ran through a route-registering guidance frame and the peer's first HUD frame. */
    FEATURE_READY(3, "기능 확인", "공급자→START→READY→HUD 첫 프레임 확인 · 실물 화면 미확인"),
}

/**
 * Evidence collected for one connection (or one diagnostic session within it). Every field is a
 * separate observation; none is inferred from another.
 */
internal data class NavigationEvidence(
    /** A genuine configured/prepared provider route exists (not a preview, GPX or notification). */
    val providerRoutePrepared: Boolean = false,
    /** The 0x06 `app.navigation.main 1.0.0.0` registry entry was written and not left pending/dirty. */
    val hostRegistryWriteCompleted: Boolean = false,
    /** The 0x20 START_REQUEST write completed on the socket (or a 0x20 preset reply was written). */
    val startWriteCompleted: Boolean = false,
    /** The peer's 0x31 navigation capabilities (phoneGuidance/guidance/raster) arrived on this link. */
    val peerCapabilitiesReported: Boolean = false,
    /** START_REPLY type 2 code 0 with matching profile fields arrived on this link. */
    val startReplyAccepted: Boolean = false,
    /** GLASS_READY type 4 with a runtime version and matching profile arrived on this link. */
    val glassReady: Boolean = false,
    /** A route-registering guidance frame (not a raster view request) completed its socket write. */
    val guidanceWriteCompleted: Boolean = false,
    /** The peer reported 0x32 HUD_FIRST_FRAME correlated with this session's route identity. */
    val hudFirstFrameReported: Boolean = false,
    /** The peer committed the raster map (0x36 COMMITTED); extra evidence, never required alone. */
    val mapCommitReported: Boolean = false,
) {
    val level: NavigationEvidenceLevel get() = when {
        // The whole real chain, each step by its own evidence. A route we prepared and a START we
        // wrote are not enough, and neither is a HUD frame without a route-registering guidance
        // frame before it.
        providerRoutePrepared && startReplyAccepted && glassReady &&
            guidanceWriteCompleted && hudFirstFrameReported -> NavigationEvidenceLevel.FEATURE_READY
        // Every one of these is a peer reply on this authenticated connection.
        peerCapabilitiesReported && startReplyAccepted && glassReady -> NavigationEvidenceLevel.VERIFIED
        providerRoutePrepared || hostRegistryWriteCompleted || startWriteCompleted -> NavigationEvidenceLevel.ATTEMPTED
        else -> NavigationEvidenceLevel.NONE
    }

    /** What the next level still needs, in the order the real chain produces it. */
    val nextMissing: String get() = when (level) {
        NavigationEvidenceLevel.NONE -> "공급자 경로·휴대폰 등록·START 시도"
        NavigationEvidenceLevel.ATTEMPTED ->
            if (!peerCapabilitiesReported) "안경 0x31 기능 회신"
            else if (!startReplyAccepted) "START_REPLY(0x20 type 2 code 0)"
            else "GLASS_READY(0x20 type 4)"
        NavigationEvidenceLevel.VERIFIED -> when {
            !providerRoutePrepared -> "실제 공급자 경로 준비"
            !guidanceWriteCompleted -> "경로 등록 길 안내 전송"
            !hudFirstFrameReported -> "안경 HUD 첫 프레임 회신(0x32 HUD_FIRST_FRAME)"
            else -> "실물 화면 확인(앱이 관찰 불가)"
        }
        NavigationEvidenceLevel.FEATURE_READY -> "실물 화면 확인(앱이 관찰 불가)"
    }

    /** One line for the readiness screen and diagnostics; the level never claims the next one. */
    val summary: String get() = level.claim + " · 다음 증거: " + nextMissing +
        if (mapCommitReported) " · 지도 저장 회신 확인" else ""
}

/**
 * The highest level this connection reached, kept across attempts. A re-query or a closed
 * diagnostic session does not erase peer evidence that already arrived; a new connection does,
 * because nothing about a link carries over (same rule as [InitializationLedger]).
 */
internal class NavigationEvidenceLatch {
    var current = NavigationEvidence()
        private set
    private var best: NavigationEvidence? = null

    /** Records the live snapshot; keeps the best evidence seen on this connection. */
    @Synchronized fun record(evidence: NavigationEvidence) {
        current = evidence
        val previous = best
        if (previous == null || evidence.level.rank >= previous.level.rank) best = evidence
    }

    /** The level to report: the best this connection proved, not just the newest attempt. */
    @Synchronized fun reported(): NavigationEvidence {
        val previous = best ?: return current
        return if (previous.level.rank >= current.level.rank) previous else current
    }

    @Synchronized fun reset() {
        current = NavigationEvidence()
        best = null
    }
}
