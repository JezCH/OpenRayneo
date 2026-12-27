// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** A real route source must supply correlated, fresh navigation and rendered map
 * observations. Notification-only HUD text and place-search coordinates do not
 * satisfy this contract. All mutations are serialized on the service main loop;
 * only canWrite reads the published write ticket from the transport worker. */
internal class NativeLiveNavigation(
    val session: NativeNavigationStartup.Session,
    val route: Route
) {
    interface Route {
        val parameters: NativeNavigationStartup.Parameters
        val generation: Long
        val token: String
        /** Original accepted destination query, not the truncated HUD label.
         * Manual courses without an explicit destination leave it null. */
        val requestedDestination: String? get() = null
        /** Non-null only when the authorized full route producer has bound this
         * route to that actual NAVER walking notification. A notification alone
         * cannot construct a Route or supply its identity or map. */
        val naverWalkNotificationKey: String? get() = null
        /** Latest real observation for this route; null if not available. */
        fun observation(): Observation?
        /** Changes when the source invalidates prior measured evidence.
         * Implementations with mutable epochs must publish it to the write worker. */
        val observationEpoch: Long get() = 0L
        /** Map-only invalidation (e.g. a changed maneuver marker). Never
         * invalidate measured guidance or first-HUD evidence just for pixels. */
        val rasterContentEpoch: Long get() = observationEpoch
        /** A fresh, explicit loss status, never an expired route snapshot. */
        fun weakLocationStatus(now: Long): NativePhoneGuidance.Snapshot? = null
        /** Terminal source failure after real observations, not a guess from missing GPS. */
        val failureReason: String? get() = null
        fun close()
    }
    // A renderer may complete an older, still-fresh real fix while guidance
    // has advanced. Never stamp its pixels with the newer guidance time.
    class Observation(val guidance: NativePhoneGuidance.Snapshot,
                      val miniPng: ByteArray?, val overviewPng: ByteArray?,
                      val mapObservedAtMs: Long = guidance.observedAtMs) {
        fun mapFreshAt(now: Long): Boolean = mapObservedAtMs in 0L..guidance.observedAtMs &&
            now >= mapObservedAtMs && now - mapObservedAtMs < NativePhoneGuidance.VALID_FOR_MS
    }
    class Write(val packet: ByteArray, val observedAtMs: Long,
                val raster: NativeRasterTransfer.Write? = null, val weakLocation: Boolean = false,
                val observationEpoch: Long = 0L,
                val rasterContentEpoch: Long = observationEpoch) {
        @Volatile var retiredForLocation = false
    }
    companion object {
        // Legacy diagnostic threshold; elapsed GPS loss no longer ends a route.
        const val LOCATION_RECOVERY_MS = 60_000L
        const val WEAK_STATUS_INTERVAL_MS = 2_000L
    }
    @Volatile var locationRecoveryPending = false
        private set
    private var lastWeakStatusAt = -1L
    // A GPS-loss status is not a position measurement. Its later timestamp
    // must not suppress a newly matched, still-fresh real fix.
    private var lastMeasuredGuidance = -1L
    private var lastWeakGuidance = -1L
    private var lastMapAt = -1L
    private var lastView = -1L
    private var lastRasterEpoch = -1L
    private var lastRasterContentEpoch = -1L
    // An oversized locally rejected observation is not a transmitted frame.
    // Do not consume the bounded replacement budget repeatedly for its bytes.
    private var lastRejectedMapAt = -1L
    private var lastRejectedView = -1L
    @Volatile private var inFlight: Write? = null
    private var deadline = 0L
    @Volatile private var closed = false
    @Volatile var transportWaiting = false
        private set
    private var rasterUnavailableView: Long? = null
    val mapRecoveryPending: Boolean get() = session.rasterState == NativeRasterTransfer.State.FAILED ||
        rasterUnavailableView == (session.rasterView?.generation ?: 0L)
    private var arrivalSent = false
    private var preferRaster = false
    /** A07: a route-registering guidance frame completed its socket write on this session. */
    var guidanceWriteCompleted = false
        private set
    private val recentMeasuredWrites = linkedMapOf<Long, Long>()

    /** Same SID/route/sequence report, successful measured socket write and
     * current observation epoch. Still not a physical-pixel assertion. */
    fun freshHudEvidence(now: Long): Boolean {
        val observed = session.hudFirstMeasuredAt ?: return false
        return !closed && failure == null &&
            NavigationVoicePolicy.freshRecoveryDisplay(now, observed,
                recentMeasuredWrites[observed] == route.observationEpoch,
                route.observation()?.guidance?.let { it.freshAt(now) && !it.arrival && !it.gpsSignalWeak } == true)
    }
    @Volatile var failure: String? = null
        private set

    /** Returns at most one packet, never renews an old observation's TTL. */
    fun next(sequence: Int, now: Long): Write? {
        if (closed || failure != null || session.phase != NativeNavigationStartup.Session.Phase.READY) return null
        val observation = route.observation()?.takeIf { it.guidance.freshAt(now) }
        val observationEpoch = route.observationEpoch
        val rasterContentEpoch = route.rasterContentEpoch
        // Missing or unmatched guidance is a recoverable state, not measured
        // position evidence. Before first registration, wait without sending
        // weak guidance or raster data.
        val weak = if (observation == null) route.weakLocationStatus(now)
            ?: NativePhoneGuidance.locationUnavailable(now, routeMatchUncertain = true) else null
        if (weak != null) locationRecoveryPending = true
        else if (locationRecoveryPending && observation != null && observation.guidance.observedAtMs > lastMeasuredGuidance) {
            locationRecoveryPending = false
            lastWeakStatusAt = -1L
            preferRaster = false // restore fresh guidance before refreshing the map
        }
        if (inFlight != null) {
            // The socket owner already bounds actual writes and recovers the link.
            // Never release a still-owned write ticket or replay uncertain bytes.
            if (now >= deadline) transportWaiting = true
            return null
        }
        // Preserve a confirmed source termination instead of misreporting it
        // as missing updates. Do not start a replacement while a write is pending.
        route.failureReason?.let { failure = it; return null }
        // Missing measurements and display-only failures do not terminate an
        // accepted route. Expiry, confirmed deviation, peer END and user stop
        // retain their original terminal paths.
        if (session.rasterState == NativeRasterTransfer.State.FAILED) rasterUnavailableView = session.rasterView?.generation ?: 0L
        if (arrivalSent) return null
        // Do not start or continue transmitting stale pixels after the live
        // source expires. A partially transmitted expired frame is not reused.
        // A fresh terminal observation does not send stale image data.
        // Let it finish the route even when an older partial image expired.
        val freshArrival = observation?.guidance?.let {
            it.arrival && it.observedAtMs > lastMeasuredGuidance
        } == true
        if (!freshArrival && session.rasterState == NativeRasterTransfer.State.SENDING &&
            (lastRasterEpoch != observationEpoch || lastRasterContentEpoch != rasterContentEpoch ||
                lastMapAt < 0 || now - lastMapAt >= NativePhoneGuidance.VALID_FOR_MS)) {
            if (!session.discardExpiredPartialRaster()) rasterUnavailableView = session.rasterView?.generation ?: 0L
            // The previous partial frame is retired, not replayed. Guidance
            // can continue and a fresh PNG uses the next frame sequence.
        }
        if (locationRecoveryPending) {
            // Do not send a prior route observation, old map pixels, fake
            // distances or an arrival while waiting for a newly matched fix.
            if (guidanceWriteCompleted && weak != null &&
                weak.observedAtMs > maxOf(lastMeasuredGuidance, lastWeakGuidance) &&
                (lastWeakStatusAt < 0 || now - lastWeakStatusAt >= WEAK_STATUS_INTERVAL_MS)) {
                val packet = session.guidanceFrame(sequence, route.generation, route.token, weak, now)
                lastWeakGuidance = weak.observedAtMs
                lastWeakStatusAt = now
                return Write(packet, weak.observedAtMs, weakLocation = true, observationEpoch = observationEpoch).also {
                    inFlight = it; deadline = now + 5_000L
                }
            }
            return null
        }
        if (observation == null) return null
        val guidance = observation.guidance
        val newGuidance = guidance.observedAtMs > lastMeasuredGuidance
        fun guidanceWrite(): Write {
            val packet = session.guidanceFrame(sequence, route.generation, route.token, guidance, now)
            lastMeasuredGuidance = guidance.observedAtMs
            arrivalSent = guidance.arrival
            preferRaster = true
            return Write(packet, guidance.observedAtMs, observationEpoch = observationEpoch)
        }
        fun rasterWrite(): Write? {
            // Only a new correlated view or a new session may rearm a failed map.
            if (rasterUnavailableView != null && rasterUnavailableView == (session.rasterView?.generation ?: 0L)) return null
            val view = session.rasterView
            if (view != null && observation.mapFreshAt(now) &&
                (view.generation != lastView || observation.mapObservedAtMs > lastMapAt) &&
                (view.generation != lastRejectedView || observation.mapObservedAtMs > lastRejectedMapAt)) {
                val png = if (view.view == NativeRasterFrame.View.MINI) observation.miniPng else observation.overviewPng
                val submission = if (png == null) null else try {
                    session.submitLiveRaster(view, png)
                } catch (_: IllegalArgumentException) {
                    // A bad local PNG is not a broken route or socket. Wait
                    // for a new peer view rather than repeatedly encoding it.
                    rasterUnavailableView = view.generation
                    return null
                }
                when (submission) {
                    NativeRasterTransfer.Submission.ACCEPTED -> {
                        lastView = view.generation
                        lastMapAt = observation.mapObservedAtMs
                        lastRasterEpoch = observationEpoch
                        lastRasterContentEpoch = rasterContentEpoch
                    }
                    NativeRasterTransfer.Submission.TOO_LARGE -> {
                        lastRejectedView = view.generation
                        lastRejectedMapAt = observation.mapObservedAtMs
                    }
                    NativeRasterTransfer.Submission.NOT_READY, null -> Unit
                }
            }
            return session.nextRasterWrite(sequence, now)?.let {
                preferRaster = false
                // A fragment belongs to the observation used to render this PNG,
                // not the newer GPS sample that happens to be available now.
                Write(it.packet, if (it.statusQuery) guidance.observedAtMs else lastMapAt, it,
                    observationEpoch = if (it.statusQuery) observationEpoch else lastRasterEpoch,
                    rasterContentEpoch = if (it.statusQuery) rasterContentEpoch else lastRasterContentEpoch)
            }
        }
        // First guidance registers the route; arrival must not wait behind
        // image fragments. Afterwards alternate when both are available so
        // a continuously updating provider cannot starve requested map frames.
        val write = when {
            // Building the first frame reserves a local sequence/identity;
            // an explicitly unsent frame is NOT a route registration.
            !guidanceWriteCompleted -> if (newGuidance) guidanceWrite() else null
            newGuidance && (guidance.arrival || !preferRaster) -> guidanceWrite()
            else -> rasterWrite() ?: if (newGuidance) guidanceWrite() else null
        }
        if (write != null) { inFlight = write; deadline = now + 5_000L }
        return write
    }
    /** Check immediately before the actual SPP socket submission. Never
     * refresh a queued packet's TTL or send a previous route after close. */
    fun canWrite(write: Write, now: Long): Boolean {
        if (closed || failure != null || transportWaiting || inFlight !== write || write.observedAtMs < 0L) return false
        // A newer peer view supersedes queued map fragments and status queries.
        // This fence cannot recall a socket write that has already started.
        if (write.raster != null && session.rasterView?.generation != write.raster.generation) return false
        // An already in-flight socket write cannot be recalled, but an unsent
        // queued guidance/map fragment must not cross a location-loss boundary.
        if (write.raster?.statusQuery != true &&
            (write.observationEpoch != route.observationEpoch || write.weakLocation != locationRecoveryPending)) {
            write.retiredForLocation = true
            return false
        }
        if (write.raster != null && !write.raster.statusQuery &&
            !NativeRouteTurnMarker.writeEpochCurrent(write.rasterContentEpoch, route.rasterContentEpoch)) return false
        return now >= write.observedAtMs && now - write.observedAtMs < NativePhoneGuidance.VALID_FOR_MS
    }

    fun written(write: Write, success: Boolean, now: Long, notSubmitted: Boolean = false) {
        if (closed || inFlight !== write) return
        inFlight = null
        transportWaiting = false
        if (!success && notSubmitted) {
            // Explicitly unsent bytes are never an ambiguous transport failure.
            // The sequence/measurement watermark is reserved, so use a newer
            // observation rather than replaying this packet.
            if (write.raster == null) {
                arrivalSent = false // no arrival was actually submitted
                return
            }
            if (session.discardUnsentRasterFragment(write.raster)) return
            // The view may have been rejected by the peer while queued.
            // Retire only the map; there was no socket write.
            rasterUnavailableView = write.raster.generation
            return
        }
        write.raster?.let { session.rasterWritten(it, success, now) }
        // A raster view/PNG write is display traffic, not the route registration a guidance
        // frame performs; only the latter counts as guidance evidence (A07).
        if (success && write.raster == null && !write.weakLocation) {
            guidanceWriteCompleted = true
            recentMeasuredWrites[write.observedAtMs] = write.observationEpoch
            if (recentMeasuredWrites.size > 16)
                recentMeasuredWrites.remove(recentMeasuredWrites.keys.first())
        }
        // A real or ambiguous socket failure is NOT a map-only rejection.
        // RayneoConnection invalidates that socket and publishes link loss
        // before invoking completion; BridgeService preserves the route on
        // that authenticated automatic-recovery path. Do not send on the
        // failed session if its callback nevertheless reaches this owner.
        if (!success) failure = "순정 내비 전송 실패"
    }
    val arrived get() = arrivalSent && inFlight == null && failure == null
    /** Retire the SID's writes independently of the accepted route source. */
    fun close(closeRoute: Boolean = true) {
        if (!closed) {
            closed = true
            inFlight = null
            if (closeRoute) runCatching { route.close() }
        }
    }
}
