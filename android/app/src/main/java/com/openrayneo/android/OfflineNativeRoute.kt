// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.Executors

/** Own the real, locally calculated course and measured GPS for ONE native
 * session. The route token identifies our own immutable route, not NAVER.
 * The wire contract must be independently verified before enabling sending. */
internal class OfflineNativeRoute(
    context: Context,
    private val course: OfflineWalkingRoute.Route,
    override val parameters: NativeNavigationStartup.Parameters,
    private val wire: Wire,
    internal val requiresProviderSelection: Boolean = false,
    private val diagnostic: (String) -> Unit = {},
    override val requestedDestination: String? = null,
    private val recoverySettingsCurrent: (() -> Boolean)? = null,
    private val minimumFixAt: Long = 0L,
    initialRasterLimits: NativeNavigationCapabilities.RasterLimits? = null,
    private val changed: () -> Unit
) : NativeLiveNavigation.Route {
    internal class Wire(val travelMode: Int, val guidingState: Int, val unitSystem: Int,
                        val drivingSide: Int, val noManeuver: Int, private val maneuvers: Map<Int, Int>) {
        init {
            require(travelMode in 1..3 && guidingState in 1..3 &&
                unitSystem in 1..2 && drivingSide in 0..2)
            require(noManeuver in 0..24 && maneuvers.values.all { it in 0..24 && it != noManeuver })
        }
        fun maneuver(code: Int?): Int? = if(code==null) noManeuver else maneuvers[code]
    }
    companion object {
        internal fun settingsPermitNewSession(requiresProviderSelection: Boolean,
                                             settingsCurrent: (() -> Boolean)?): Boolean =
            !requiresProviderSelection ||
                (settingsCurrent != null && runCatching { settingsCurrent() }.getOrDefault(false))

        /** The correlated peer END must report MOBILE_APP_CLOSE. A user/peer
         * stop, timeout, disconnect, changed consent or other reason never restarts. */
        fun mayRestartAfterEnd(reason: Int, sameEpoch: Boolean, connected: Boolean): Boolean =
            reason == 2 && sameEpoch && connected

        // Official app 1.0.30, libapp SHA 5d196b14..., exact
        // 0x1c4f8f4 -> PP+0x52650 (60-entry semantic map).
        // Evidence: Rayneo-Original runs 46144064096 / 46144213745.
        // BRouter Formatter timode=2 source codes -> canonical RayNeo wire.
        // Generic U-turn (15) has no verified direction; exit 17/18 is
        // not proven equivalent to an on/off-ramp. Do not guess them.
        internal val verifiedManeuvers: Map<Int, Int> = mapOf(
            1 to 2, 2 to 4, 3 to 3, 4 to 5,
            5 to 7, 6 to 6, 7 to 8, 8 to 17, 9 to 18,
            10 to 9, 11 to 10, 13 to 19, 14 to 19
        )
        internal const val VERIFIED_NO_MANEUVER = 0
        internal const val VERIFIED_GUIDING_STATE = 1
        // Exact stock OverseaSessionProfile construction: AOT
        // 0x33edb6c..0x33edb80 selects ride=3, walk=2;
        // 0x33edc10..0x33edcc8 selects US=2, other regions=1;
        // 0x33edc50..0x33edcd8 selects left-traffic region set=2,
        // others=1. KR is neither US nor the left-traffic region set.
        // Evidence: Rayneo-Original runs 46144382648 and 46144765172.
        internal const val VERIFIED_WALKING_MODE = 2
        internal const val VERIFIED_KR_UNIT_SYSTEM = 1
        internal const val VERIFIED_KR_DRIVING_SIDE = 1
        fun verifiedWire(): Wire? = Wire(VERIFIED_WALKING_MODE, VERIFIED_GUIDING_STATE,
            VERIFIED_KR_UNIT_SYSTEM, VERIFIED_KR_DRIVING_SIDE,
            VERIFIED_NO_MANEUVER, verifiedManeuvers)

        // Exact BRouter VoiceHint.java at ff7b616df988dbd82c9869368638065a7595b11d.
        // These are text labels, not RayNeo maneuver integers.
        fun turnLabel(code: Int?): String = when (code) {
            1 -> "직진"; 2 -> "좌회전"; 3 -> "왼쪽 전방"; 4 -> "급좌회전"
            5 -> "우회전"; 6 -> "오른쪽 전방"; 7 -> "급우회전"
            8 -> "왼쪽 유지"; 9 -> "오른쪽 유지"; 10 -> "좌측 유턴"
            11 -> "우측 유턴"; 13, 14 -> "회전교차로"; 15 -> "유턴"
            17 -> "왼쪽 출구"; 18 -> "오른쪽 출구"
            else -> ""
        }
        fun snapshot(progress: OfflineRouteProgress.Progress, wire: Wire,
                     speedMpsX100: Int? = null): NativePhoneGuidance.Snapshot? {
            val turn = progress.nextTurn
            // Official APK PP+0x52650 maps "unknown"/"mergeUnspecified" to 0.
            // A valid BRouter generic U-turn or exit has a real instruction
            // but no proven equivalent stock icon. Preserve distance/text/map
            // using that explicit unknown symbol, as with Kakao text-only
            // maneuvers. Do not invent a left/right U-turn or ramp symbol.
            val primary = turn?.nativeManeuver ?: wire.maneuver(turn?.sourceCode)
                ?: if (turn?.sourceCode in setOf(15, 17, 18) && turnLabel(turn?.sourceCode).isNotBlank())
                    wire.noManeuver else return null
            val following = progress.followingTurn?.nativeManeuver ?: wire.maneuver(progress.followingTurn?.sourceCode) ?: wire.noManeuver
            val roundabout = turn?.sourceCode in 13..14
            val exit = if(roundabout) {
                val hint=checkNotNull(turn)
                if((hint.sourceCode==13 && hint.exit !in 1..32) ||
                    (hint.sourceCode==14 && hint.exit !in -32..-1)) return null
                kotlin.math.abs(hint.exit)
            } else {
                if(turn!=null && turn.exit!=0) return null
                0
            }
            val instruction=turn?.instruction ?: if(roundabout) "회전교차로 ${exit}번 출구" else turnLabel(turn?.sourceCode)
            val distance=if(turn==null) -1 else progress.nextTurnMeters ?: return null
            return runCatching {
                NativePhoneGuidance.Snapshot(progress.observedAtMs, wire.guidingState,
                    primary, following, exit, speedMpsX100 ?: -1, distance, progress.remainingMeters,
                    progress.remainingEstimateSeconds ?: -1, progress.currentRoadName, progress.nextRoadName,
                     instruction, false, false)
            }.getOrNull()
        }
        /** Only the confirmed local arrival tracker calls this. */
        fun arrivalSnapshot(progress: OfflineRouteProgress.Progress, wire: Wire,
                            speedMpsX100: Int?): NativePhoneGuidance.Snapshot =
            NativePhoneGuidance.Snapshot(progress.observedAtMs, 4, 23, wire.noManeuver,
                0, speedMpsX100 ?: -1, -1, progress.remainingMeters, -1, "", "",
                "목적지 도착 범위 확인", false, true)
    }
    // Starting a new session or provider request must still use the original
    // accepted settings. A manually imported course has no provider consent.
    fun acceptedSettingsCurrent(): Boolean =
        settingsPermitNewSession(requiresProviderSelection, recoverySettingsCurrent)
    fun rerouteSettings(): (() -> Boolean)? =
        recoverySettingsCurrent?.takeIf { requiresProviderSelection && acceptedSettingsCurrent() }

    // At most one automatic replacement per explicitly selected journey.
    // A replacement route inherits a zero budget; no endless restart loop.
    internal val provider get() = course.provider
    var remainingAutomaticReroutes = if (requiresProviderSelection) 1 else 0
        internal set
    val requestedEnd get() = course.requestedEnd

    /** Accepted provider course and original settings contract. HUD handoffs
     * may retain the live tracker separately; a replacement never replays an
     * old SID or extends the original recovery deadline. */
    internal class RecoveryPlan(val course: OfflineWalkingRoute.Route, val wire: Wire,
        val destination: String, val displayDestination: String, val rerouteBudget: Int,
        val settingsCurrent: () -> Boolean) {
        fun afterReroute(replacement: OfflineWalkingRoute.Route,
                         replacementSettingsCurrent: () -> Boolean): RecoveryPlan {
            require(rerouteBudget > 0 && course.requestedEnd != null &&
                replacement.provider == course.provider &&
                replacement.requestedEnd == course.requestedEnd &&
                settingsCurrent() && replacementSettingsCurrent())
            // The original destination, provider consent and one-shot budget
            // belong to the journey, not the new HUD SID.
            return RecoveryPlan(replacement, wire, destination, displayDestination, 0) {
                settingsCurrent() && replacementSettingsCurrent()
            }
        }

        fun boundedDeadline(previous: Long): Long =
            minOf(previous, course.expiresAtElapsedMs ?: Long.MAX_VALUE)
    }
    fun recoveryPlan(now: Long): RecoveryPlan? {
        val destination = requestedDestination ?: return null
        val settings = recoverySettingsCurrent ?: return null
        if (!requiresProviderSelection || closed || terminal || failureReason != null ||
            arrivalConfirmed || current?.guidance?.arrival == true || !course.usableAt(now) || !settings()) return null
        return RecoveryPlan(course, wire, destination, parameters.destination, remainingAutomaticReroutes, settings)
    }
    // Expiry, rendering and other source failures are not measured deviation.
    var confirmedDeviation = false
        private set
    private val terminalTracker = OfflineRouteProgress.TerminalTracker()
    var recoveryArrivalPending = false
        private set
    // Terminal evidence must survive freshness expiry while no HUD is attached.
    var arrivalConfirmed = false
        private set
    override var failureReason: String? = null
        private set
    override val generation = 1L
    override val token = UUID.randomUUID().toString()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val renderWorker = Executors.newSingleThreadExecutor()
    // Each stateful engine is confined to its own worker. Rendering cannot
    // delay the next measured guidance update or route terminal decision.
    private val matcher by lazy(LazyThreadSafetyMode.NONE) { OfflineRouteProgress.Matcher(course) }
    private val background = runCatching { OfflineBasemap.selected(context, course.provider) }.getOrNull()
    private val renderer by lazy(LazyThreadSafetyMode.NONE) {
        NativeCourseRaster.Renderer(course.course, background, course)
    }
    private class RenderTicket(val epoch: Long, val fix: OfflineRouteProgress.Fix,
                               val progress: OfflineRouteProgress.RasterProgress?,
                               val turnIndex: Int?, val nextTurnMeters: Int?)
    private class Rendered(val observedAtMs: Long, val mini: ByteArray?, val overview: ByteArray?)
    private var rasterLimits = initialRasterLimits

    // The actual START capability snapshot is authoritative. A re-query during
    // preparation may change it; retire only old rendering, never measured GPS.
    fun applyRasterLimits(limits: NativeNavigationCapabilities.RasterLimits) {
        if (rasterLimits == limits) return
        rasterLimits = limits
        invalidateRender()
    }
    @Volatile private var renderEpoch = 0L
    override val rasterContentEpoch: Long get() = renderEpoch
    private var currentTurnIndex: Int? = null
    private var renderBusy = false
    private var pendingRender: RenderTicket? = null
    private var rendered: Rendered? = null
    private var watch: AutoCloseable? = null
    private var closed = false
    private var busy = false
    private var latest: OfflineRouteProgress.Fix? = null
    private var current: NativeLiveNavigation.Observation? = null
    private var progressAnchor: OfflineRouteProgress.Anchor? = null
    @Volatile private var revision = 0L
    override val observationEpoch: Long get() = revision
    private var lastSeenAt = -1L
    private var locationInvalid = true
    // A fresh fix may be valid but have no defensible position on the course.
    // Keep this separate from provider loss, matcher work and encoding failure.
    private var matchIssue: OfflineRouteProgress.MatchIssue? = null
    private var terminal = false
    init {
        try {
            diagnostic("gps-watch-start")
            watch = OfflineRouteLocation.watch(context, diagnostic) { fix, sourceChanged ->
                if (!closed && !terminal) {
                    val invalid = fix == null || !fix.accuracyMeters.isFinite() || fix.accuracyMeters !in 0.0..25.0
                    val accepted = fix?.takeIf { !invalid && it.observedAtMs >= minimumFixAt && it.observedAtMs > lastSeenAt }
                    if (invalid || sourceChanged) {
                        // Retire old matcher/render work before publishing a new source.
                        // A valid replacement fix is not itself a GPS-loss observation.
                        locationInvalid = true
                        matchIssue = null
                        ++revision
                        terminalTracker.reset()
                        recoveryArrivalPending = false
                        progressAnchor = null
                        latest = null
                        current = null
                        currentTurnIndex = null
                        invalidateRender()
                        if (accepted == null) {
                            diagnostic("gps-fix-invalid-or-inaccurate")
                            changed()
                        }
                    }
                    if (accepted != null) {
                        diagnostic("gps-fix-valid observedAtMs=${accepted.observedAtMs} elapsedMs=${SystemClock.elapsedRealtime()}")
                        lastSeenAt = accepted.observedAtMs
                        locationInvalid = false
                        latest = accepted
                        // On a valid switch the pump sees the fresh measured fix as
                        // pending matching, never the intermediate reset as lost GPS.
                        if (sourceChanged) changed()
                        process()
                    }
                }
            }
        } catch (error: Exception) {
            background?.close()
            worker.shutdownNow()
            renderWorker.shutdownNow()
            throw error
        }
    }
    private fun process() {
        if (closed || terminal || busy) return
        val fix = latest ?: return
        val ticket = revision
        val previous = progressAnchor
        latest = null
        busy = true
        worker.execute {
            val result = runCatching {
                val assessment = matcher.assess(fix, SystemClock.elapsedRealtime(), previous)
                diagnostic((if (assessment.progress != null) "gps-route-matched" else if (assessment.confidentlyOffRoute) "gps-off-route-candidate" else "gps-route-match-unavailable reason=${assessment.matchIssue?.name ?: "UNKNOWN"}") + " observedAtMs=${fix.observedAtMs} elapsedMs=${SystemClock.elapsedRealtime()}")
                val guidance = assessment.progress?.let { snapshot(it, wire, fix.speedMpsX100) }
                if (assessment.progress != null && guidance == null) diagnostic("guidance-encoding-rejected")
                assessment to guidance
            }.onFailure { diagnostic("route-observation-failure=" + it.javaClass.simpleName) }.getOrNull()
            main.post {
                busy = false
                if (closed) return@post
                if (ticket == revision) {
                    val now = SystemClock.elapsedRealtime()
                    val assessment = result?.first ?: OfflineRouteProgress.Assessment(null)
                    if (assessment.anchor != null && fix.observedAtMs <= now &&
                        now-fix.observedAtMs < NativePhoneGuidance.VALID_FOR_MS) progressAnchor = assessment.anchor
                    else if (assessment.confidentlyOffRoute) progressAnchor = null
                    val decision = terminalTracker.observe(assessment, fix.observedAtMs, now)
                    // A fresh but not yet confirmed arrival candidate must not
                    // start a new navigation session after link recovery.
                    recoveryArrivalPending = decision == null && assessment.arrivalCandidate
                    current = when (decision) {
                        OfflineRouteProgress.Terminal.ARRIVED -> {
                            arrivalConfirmed = true
                            diagnostic("arrival-confirmed")
                            // Continue sampling until the session actually sends
                            // the terminal frame and closes. Never freeze a
                            // pre-READY arrival timestamp or renew its TTL.
                            val arrived = arrivalSnapshot(checkNotNull(assessment.progress), wire, fix.speedMpsX100)
                            NativeLiveNavigation.Observation(arrived, null, null)
                        }
                        OfflineRouteProgress.Terminal.OFF_ROUTE -> {
                            diagnostic("deviation-confirmed")
                            terminal = true
                            confirmedDeviation = true
                            failureReason = "실제 경로 이탈 확인 · 안내 종료, 새 경로 요청 필요"
                            null
                        }
                        null -> result?.second?.takeIf { it.freshAt(now) }
                            ?.let { NativeLiveNavigation.Observation(it, null, null) }
                    }
                    val guidance = current?.guidance
                    val nextIssue = assessment.matchIssue?.takeIf {
                        decision == null && it.recoverable && result != null &&
                            fix.observedAtMs <= now && now - fix.observedAtMs < NativePhoneGuidance.VALID_FOR_MS
                    }
                    if (matchIssue != nextIssue) {
                        diagnostic("gps-route-recovery reason=${nextIssue?.name ?: "CLEARED"}")
                        // Fence any not-yet-submitted measured guidance/map or
                        // recovery status at the loss/reacquisition boundary.
                        if ((matchIssue == null) != (nextIssue == null)) ++revision
                        matchIssue = nextIssue
                    }
                    val nextTurnIndex = guidance?.takeIf { !it.arrival && !it.gpsSignalWeak }?.let {
                        NativeRouteTurnMarker.acceptedIndex(assessment.rasterTurnIndex, course.course.points.lastIndex,
                            it.maneuver, it.nextActionDistanceM, fix.observedAtMs, it.observedAtMs)
                    }
                    // A map containing a superseded turn marker must not be
                    // submitted with the next maneuver. Retire only map pixels;
                    // do not invalidate measured guidance/recovery evidence.
                    val turnChanged = nextTurnIndex != currentTurnIndex
                    currentTurnIndex = nextTurnIndex
                    if (guidance == null || guidance.arrival) {
                        invalidateRender()
                    } else {
                        if (turnChanged) invalidateRender()
                        // Only the most recent accepted fix waits for rendering.
                        pendingRender = RenderTicket(renderEpoch, fix,
                            assessment.rasterProgress?.takeIf { it.matches(course, fix) }, nextTurnIndex,
                            guidance.nextActionDistanceM.takeIf { nextTurnIndex != null })
                    }
                    if (terminal) {
                        latest = null
                        runCatching { watch?.close() }
                        watch = null
                    }
                    changed()
                }
                process()
                processRender()
            }
        }
    }

    private fun invalidateRender() {
        ++renderEpoch
        pendingRender = null
        rendered = null
    }

    private fun processRender() {
        if (closed || terminal || renderBusy) return
        val ticket = pendingRender ?: return
        pendingRender = null
        val fix = ticket.fix
        val now = SystemClock.elapsedRealtime()
        if (ticket.epoch != renderEpoch || now < fix.observedAtMs ||
            now - fix.observedAtMs >= NativePhoneGuidance.VALID_FOR_MS) return
        // Snapshot the limits on the route owner thread; renderEpoch fences
        // any worker result generated under superseded negotiation.
        val limits = rasterLimits ?: return
        renderBusy = true
        renderWorker.execute {
            fun image(view: NativeRasterFrame.View): ByteArray? = runCatching {
                renderer.render(view, fix.point,
                    if (view == NativeRasterFrame.View.MINI) fix.travelBearingDegrees else null,
                    NativeCourseRaster.negotiatedBytes(limits, view),
                    if (view == NativeRasterFrame.View.MINI) limits.mini else limits.overview,
                    ticket.progress, ticket.turnIndex, ticket.nextTurnMeters)
            }.onFailure {
                diagnostic("raster-render-failure view=${view.name} reason=${it.javaClass.simpleName}")
            }.getOrNull()
            // One view's size/render failure must not discard a valid other view.
            val mini = image(NativeRasterFrame.View.MINI)
            val full = image(NativeRasterFrame.View.OVERVIEW)
            if (mini != null || full != null)
                diagnostic("raster-ready observedAtMs=${fix.observedAtMs} elapsedMs=${SystemClock.elapsedRealtime()} miniBytes=${mini?.size ?: 0} overviewBytes=${full?.size ?: 0}")
            val result = Rendered(fix.observedAtMs, mini, full)
            main.post {
                renderBusy = false
                if (closed || terminal) return@post
                val guidance = current?.guidance
                val received = SystemClock.elapsedRealtime()
                if (ticket.epoch == renderEpoch && guidance != null &&
                    !guidance.arrival && guidance.freshAt(received) &&
                    result.observedAtMs <= guidance.observedAtMs &&
                    received >= result.observedAtMs &&
                    received - result.observedAtMs < NativePhoneGuidance.VALID_FOR_MS &&
                    result.observedAtMs > (rendered?.observedAtMs ?: -1L)) {
                    rendered = result
                    changed()
                }
                processRender()
            }
        }
    }

    override fun weakLocationStatus(now: Long): NativePhoneGuidance.Snapshot? {
        if (closed || terminal || failureReason != null || !course.usableAt(now)) return null
        // No valid fix and an explicitly unresolved route match both mean
        // guidance is unavailable, but a pending matcher or renderer alone
        // must not masquerade as either condition.
        if (!locationInvalid && lastSeenAt >= 0 && now >= lastSeenAt &&
            now - lastSeenAt < NativePhoneGuidance.VALID_FOR_MS) {
            return if (matchIssue != null) NativePhoneGuidance.locationUnavailable(now, routeMatchUncertain = true)
                else null
        }
        return NativePhoneGuidance.locationUnavailable(now)
    }

    override fun observation(): NativeLiveNavigation.Observation? {
        val now = SystemClock.elapsedRealtime()
        if (!course.usableAt(now)) {
            current = null
            invalidateRender()
            if (failureReason == null) {
                failureReason = "실제 경로 사용시간 만료 · 새 경로 요청 필요"
                diagnostic("route-source-expired")
            }
            return null
        }
        val observation = current?.takeIf { !closed && it.guidance.freshAt(now) } ?: return null
        val image = rendered?.takeIf {
            it.observedAtMs <= observation.guidance.observedAtMs &&
                now >= it.observedAtMs && now - it.observedAtMs < NativePhoneGuidance.VALID_FOR_MS
        } ?: return observation
        return NativeLiveNavigation.Observation(observation.guidance, image.mini, image.overview,
            image.observedAtMs)
    }
    override fun close() {
        if (closed) return
        closed = true
        ++revision
        latest = null
        current = null
        invalidateRender()
        progressAnchor = null
        runCatching { watch?.close() }
        watch = null
        background?.close()
        worker.shutdownNow()
        renderWorker.shutdownNow()
    }
}
