// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.*

/** Provider-neutral progress against actual calculated geometry. An ambiguous
 * match (parallel paths, loops, crossing) is not a usable navigation fix.
 * Never reinterpret BRouter turn codes as stock RayNeo maneuver codes. */
internal object OfflineRouteProgress {
    data class Fix(val point: NaverWalkingCourse.Point, val accuracyMeters: Double, val observedAtMs: Long,
                   val speedMpsX100: Int? = null, val travelBearingDegrees: Float? = null)
    data class Progress(val observedAtMs: Long, val remainingMeters: Int,
                        val nextTurn: OfflineWalkingRoute.Turn?, val nextTurnMeters: Int?,
                        val remainingEstimateSeconds: Int?, val lateralMeters: Int,
                        val followingTurn: OfflineWalkingRoute.Turn? = null,
                        val currentRoadName: String = "", val nextRoadName: String = "")
    private data class Candidate(val segment: Int, val fraction: Double, val lateral: Double, val along: Double)
    private const val R = 6_371_000.0
    private fun longitudeDelta(a: Double, b: Double): Double {
        val d = b-a
        return when { d > 180 -> d-360; d < -180 -> d+360; else -> d }
    }
    private fun distance(a: NaverWalkingCourse.Point,b: NaverWalkingCourse.Point): Double {
        val lat=Math.toRadians(b.latitude-a.latitude)
        val lon=Math.toRadians(longitudeDelta(a.longitude,b.longitude))
        return 2*R*asin(sqrt((sin(lat/2).pow(2)+cos(Math.toRadians(a.latitude))*cos(Math.toRadians(b.latitude))*sin(lon/2).pow(2)).coerceIn(0.0,1.0)))
    }
    // Bound to one immutable route instance and the most recent measured fix.
    // A prior position is not a new fix and never extends guidance freshness.
    data class Anchor internal constructor(val route: OfflineWalkingRoute.Route,
                                          val alongMeters: Double, val observedAtMs: Long,
                                          val accuracyMeters: Double) {
        override fun toString() = "Anchor(redacted)"
    }
    /** Display-only partition of the planned route, not a recorded walked
     * track. Tied to the exact accepted measurement and route instance. */
    class RasterProgress internal constructor(val route: OfflineWalkingRoute.Route,
                                              private val fix: Fix,
                                              val segment: Int, val fraction: Double) {
        fun matches(route: OfflineWalkingRoute.Route, fix: Fix) =
            this.route === route && this.fix === fix
        fun matchesCourse(course: NaverWalkingCourse.Course, point: NaverWalkingCourse.Point?) =
            route.course === course && fix.point == point &&
                segment in 0 until course.points.lastIndex && fraction.isFinite() && fraction in 0.0..1.0
        override fun toString() = "RasterProgress(redacted)"
    }
    enum class MatchIssue(val recoverable: Boolean) {
        INVALID_INPUT(false), EMPTY_GEOMETRY(false), OUTSIDE_CORRIDOR(true),
        AMBIGUOUS(true), CONTINUITY(true)
    }
    data class Assessment(val progress: Progress?, val confidentlyOffRoute: Boolean = false,
                          val arrivalCandidate: Boolean = false, val anchor: Anchor? = null,
                          val matchIssue: MatchIssue? = null, val rasterProgress: RasterProgress? = null,
                          val rasterTurnIndex: Int? = null)
    enum class Terminal { ARRIVED, OFF_ROUTE }
    /** Three distinct consecutive recent measurements spanning two seconds.
     * A poor/ambiguous fix resets the candidate. Initial conservative policy. */
    class TerminalTracker {
        private var kind: Terminal? = null
        private var first = -1L
        private var last = -1L
        private var count = 0
        fun reset() { kind = null; first = -1L; last = -1L; count = 0 }
        fun observe(assessment: Assessment, stamp: Long, now: Long): Terminal? {
            if (stamp < 0 || now < stamp || now-stamp >= NativePhoneGuidance.VALID_FOR_MS) {
                reset(); return null
            }
            if (stamp <= last) return null
            val candidate = when {
                assessment.arrivalCandidate -> Terminal.ARRIVED
                assessment.confidentlyOffRoute -> Terminal.OFF_ROUTE
                else -> null
            }
            if (candidate == null) { reset(); last = stamp; return null }
            if (candidate != kind || last < 0 || stamp-last > 3_000L) {
                kind = candidate; first = stamp; count = 0
            }
            last = stamp; ++count
            return candidate.takeIf { count >= 3 && stamp-first >= 2_000L }
        }
    }
    fun match(route: OfflineWalkingRoute.Route, fix: Fix, nowMs: Long): Progress? =
        assess(route, fix, nowMs).progress

    /** Absence of a match is not proof of deviation: ambiguous crossings,
     * poor GPS and incomplete geometry must never trigger a new route. */
    fun assess(route: OfflineWalkingRoute.Route, fix: Fix, nowMs: Long,
               previous: Anchor? = null): Assessment =
        Matcher(route).assess(fix, nowMs, previous)

    /** One immutable course's expensive length calculation belongs to the
     * session, not each incoming location. Only the projections depend on GPS.
     * The route worker owns this matcher. No global route cache. */
    class Matcher(private val route: OfflineWalkingRoute.Route) {
        private val points = route.course.points
        private val lengths = DoubleArray(if (points.size in 2..30_000) points.size - 1 else 0) {
            distance(points[it], points[it + 1])
        }
        private val prefix = DoubleArray(lengths.size + 1).also { sums ->
            lengths.forEachIndexed { i, length -> sums[i + 1] = sums[i] + length }
        }
        private val incomplete = lengths.any { it > 1000.0 }

        fun assess(fix: Fix, nowMs: Long, previous: Anchor? = null): Assessment {
            if (!route.usableAt(nowMs) || fix.observedAtMs < 0 || nowMs < fix.observedAtMs ||
                nowMs-fix.observedAtMs >= NativePhoneGuidance.VALID_FOR_MS ||
                !fix.accuracyMeters.isFinite() || fix.accuracyMeters !in 0.0..25.0 ||
                !fix.point.latitude.isFinite() || !fix.point.longitude.isFinite() ||
                fix.point.latitude !in -90.0..90.0 || fix.point.longitude !in -180.0..180.0) return Assessment(null, matchIssue = MatchIssue.INVALID_INPUT)
            if (lengths.isEmpty()) return Assessment(null, matchIssue = MatchIssue.EMPTY_GEOMETRY)
            val candidates=ArrayList<Candidate>()
            val scale=cos(Math.toRadians(fix.point.latitude))
            fun xy(p: NaverWalkingCourse.Point) = Pair(
                R*Math.toRadians(longitudeDelta(fix.point.longitude,p.longitude))*scale,
                R*Math.toRadians(p.latitude-fix.point.latitude))
            val maxLateral=minOf(30.0,fix.accuracyMeters+12.0)
            var minLateral=Double.POSITIVE_INFINITY
            for(i in lengths.indices) {
                val length=lengths[i]
                if(length > 1000.0) continue
                if(length < 0.01) continue
                val (ax,ay)=xy(points[i]); val (bx,by)=xy(points[i+1])
                val dx=bx-ax; val dy=by-ay; val squared=dx*dx+dy*dy
                if(squared < 0.0001) continue
                val f=(-(ax*dx+ay*dy)/squared).coerceIn(0.0,1.0)
                val lateral=hypot(ax+f*dx,ay+f*dy)
                minLateral=minOf(minLateral,lateral)
                if(lateral<=maxLateral) candidates.add(Candidate(i,f,lateral,prefix[i]+f*length))
            }
            val nearest=candidates.minByOrNull { it.lateral } ?: return Assessment(null,
                !incomplete && minLateral.isFinite() && fix.accuracyMeters <= 15.0 &&
                    minLateral > 45.0 + fix.accuracyMeters, matchIssue = MatchIssue.OUTSIDE_CORRIDOR)
            // Adjacent projections of the same junction are equivalent. When
            // there are distinct possible positions, a recent verified observation
            // may exclude branches that cannot be reached at walking speed.
            // Keep the global GPS error test; continuity alone cannot create a match.
            val plausible=candidates.filter { it.lateral<=nearest.lateral+fix.accuracyMeters }
            val separation=maxOf(25.0,2*fix.accuracyMeters)
            // All plausible positions must fit within one equivalence span.
            // A nearest projection between two alternatives can be close to
            // each individually while the outer alternatives are far apart.
            fun ambiguous(pool: List<Candidate>): Boolean =
                pool.maxOf { it.along } - pool.minOf { it.along } > separation
            val prior=previous?.takeIf { it.route===route && fix.observedAtMs-it.observedAtMs in 1L..5_000L }
            val best=if(prior==null) {
                if(ambiguous(plausible)) return Assessment(null, matchIssue = MatchIssue.AMBIGUOUS)
                nearest
            } else {
                // Generous upper bound (6 m/s plus both GNSS error radii);
                // allows backtracking. No forced monotonic progress or snapped jump.
                val reach=6.0*(fix.observedAtMs-prior.observedAtMs)/1000.0+
                    prior.accuracyMeters+fix.accuracyMeters
                val reachable=plausible.filter { abs(it.along-prior.alongMeters)<=reach }
                val candidate=reachable.minByOrNull { it.lateral } ?: return Assessment(null, matchIssue = MatchIssue.CONTINUITY)
                if(ambiguous(reachable)) return Assessment(null, matchIssue = MatchIssue.AMBIGUOUS)
                candidate
            }
            val remaining=(prefix.last()-best.along).coerceAtLeast(0.0)
            // If a fix is near a turn, retain it until the measured progress
            // exceeds its location by the uncertainty margin; never declare arrival.
            val nextIndex=route.turns.indexOfFirst {
                it.pointIndex in prefix.indices && prefix[it.pointIndex]>=best.along-fix.accuracyMeters
            }
            val next=route.turns.getOrNull(nextIndex)
            val following=if(next!=null) route.turns.drop(nextIndex+1).firstOrNull {
                it.pointIndex>next.pointIndex
            } else null
            val nextDistance=next?.let { (prefix[it.pointIndex]-best.along).coerceAtLeast(0.0).roundToInt() }
            // A road label is optional display evidence. Never select a name
            // from an ambiguous GPS corridor or propagate a name across a gap.
            val roads = route.segmentRoadNames.takeIf { route.provider == "tmap" && it.size == lengths.size }
            val currentRoad = if (roads == null) "" else
                plausible.map { roads[it.segment] }.distinct().singleOrNull().orEmpty()
            val nextRoad = if (roads == null || next == null) "" else
                roads.getOrNull(next.pointIndex).orEmpty()
            val times=route.pointTimesSeconds
            val estimate=if(times!=null && times.size==points.size && times.last()>times.first()) {
                val elapsed=times[best.segment]+best.fraction*(times[best.segment+1]-times[best.segment])
                (times.last()-elapsed).takeIf { it.isFinite() && it in 0.0..604800.0 }?.roundToInt()
            } else null
            // Require both requested and snapped endpoint, including GPS uncertainty.
            val end = route.requestedEnd
            val nearDestination = !incomplete && end != null && fix.accuracyMeters <= 10.0 &&
                remaining <= 20.0 && distance(fix.point, end)+fix.accuracyMeters <= 25.0 &&
                distance(fix.point, points.last())+fix.accuracyMeters <= 25.0
            // Keep every plausible current position and its uncertainty
            // brightly visible. Only dim the preceding planned geometry.
            // Do not remember the maximum: a user may genuinely backtrack.
            val cutoff = plausible.minOf { it.along } - fix.accuracyMeters
            val rasterProgress = if (!incomplete && cutoff.isFinite() && cutoff > 0.0 &&
                cutoff <= prefix.last()) {
                val index = prefix.binarySearch(cutoff)
                val segment = (if (index >= 0) index else -index - 2)
                    .coerceIn(0, lengths.lastIndex)
                val fraction = if (lengths[segment] > 0.0)
                    ((cutoff - prefix[segment]) / lengths[segment]).coerceIn(0.0, 1.0) else 0.0
                RasterProgress(route, fix, segment, fraction)
            } else null
            return Assessment(Progress(fix.observedAtMs,remaining.roundToInt(),next,nextDistance,estimate,best.lateral.roundToInt(),following,currentRoad,nextRoad),
                arrivalCandidate = nearDestination,
                anchor = Anchor(route,best.along,fix.observedAtMs,fix.accuracyMeters),
                rasterProgress = rasterProgress,
                rasterTurnIndex = next?.pointIndex?.takeIf { !incomplete && it in 1 until points.lastIndex })
        }
    }
}
