// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Pure policy shared by initial acquisition and the ongoing route stream.
 * A provider name never makes a coarse, old or mock location trustworthy. */
internal object RouteLocationPolicy {
    const val MAX_ACCURACY_METERS = 25.0

    /** Android bearing is direction of travel, not phone/head orientation.
     * A stationary or uncertain fix must not rotate the map. These thresholds
     * are conservative phone-side presentation policy, not firmware constants. */
    fun travelBearing(bearing: Float?, bearingAccuracy: Float?, speed: Float?,
                      speedAccuracy: Float?, positionAccuracy: Float): Float? {
        if (bearing == null || !bearing.isFinite() || bearing !in 0f..<360f ||
            bearingAccuracy == null || !bearingAccuracy.isFinite() || bearingAccuracy !in 0f..30f ||
            speed == null || !speed.isFinite() || speed !in 0f..6f ||
            speedAccuracy == null || !speedAccuracy.isFinite() || speedAccuracy < 0f ||
            speed - speedAccuracy < 0.5f ||
            !positionAccuracy.isFinite() || positionAccuracy !in 0f..15f) return null
        return bearing
    }

    fun rejection(mock: Boolean, hasAccuracy: Boolean, accuracy: Double,
                  latitude: Double, longitude: Double, stamp: Long, now: Long, ttl: Long): String? = when {
        mock -> "mock"
        !hasAccuracy || !accuracy.isFinite() || accuracy !in 0.0..MAX_ACCURACY_METERS -> "accuracy"
        !latitude.isFinite() || latitude !in -90.0..90.0 ||
            !longitude.isFinite() || longitude !in -180.0..180.0 -> "coordinate"
        stamp <= 0 || now < stamp || now - stamp >= ttl -> "stale"
        else -> null
    }

    /** Keep a healthy source rather than alternating correlated fixes from two
     * providers, unless a substantially more accurate fresh fix is available.
     * A switch resets route progress/terminal evidence; timestamps still advance.
     * Accuracy is Android's reported estimate, not measured ground truth. */
    class Stream(private val ttl: Long) {
        enum class Decision { IGNORE, ACCEPT, SWITCH }
        private var source: String? = null
        private var last = -1L
        private var lastAccuracy = MAX_ACCURACY_METERS
        fun accept(provider: String, stamp: Long, now: Long,
                   accuracy: Double = MAX_ACCURACY_METERS): Decision {
            if (stamp <= last || stamp <= 0 || now < stamp || now - stamp >= ttl ||
                !accuracy.isFinite() || accuracy !in 0.0..MAX_ACCURACY_METERS) return Decision.IGNORE
            val prior = source
            if (prior != null && prior != provider && now - last < ttl) {
                // Conservative hysteresis: at least 5 m AND a twofold improvement.
                // Do not oscillate on ordinary GNSS accuracy fluctuations.
                if (lastAccuracy - accuracy < 5.0 || accuracy > lastAccuracy / 2.0)
                    return Decision.IGNORE
            }
            source = provider
            last = stamp
            lastAccuracy = accuracy
            return if (prior != null && prior != provider) Decision.SWITCH else Decision.ACCEPT
        }
        fun invalidate(provider: String, stamp: Long? = null): Boolean {
            if (source != provider || (stamp != null && stamp < last)) return false
            source = null
            return true
        }
    }
}

/** Existing precise foreground permission only. Use Android's on-device
 * framework fused provider when available and GNSS as an independent fallback.
 * No Google Play Services dependency, extra permission or fabricated fix. */
internal object OfflineRouteLocation {
    private fun enabledProviders(manager: LocationManager): List<String> =
        if (!manager.isLocationEnabled) emptyList() else
            listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER).filter { provider ->
                runCatching { manager.hasProvider(provider) && manager.isProviderEnabled(provider) }.getOrDefault(false)
            }

    private fun enabled(manager: LocationManager, provider: String): Boolean =
        runCatching { manager.isLocationEnabled && manager.isProviderEnabled(provider) }.getOrDefault(false)

    fun hasEnabledProvider(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(LocationManager::class.java)
        manager != null && enabledProviders(manager).isNotEmpty()
    }.getOrDefault(false)

    private fun preciseRequest(duration: Long? = null): LocationRequest =
        LocationRequest.Builder(1_000L)
            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .setMinUpdateIntervalMillis(1_000L)
            .setMaxUpdateDelayMillis(0L)
            .apply { duration?.let { setDurationMillis(it) } }
            .build()

    private fun precise(context: Context) =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun rejection(value: Location, now: Long): String? = RouteLocationPolicy.rejection(
        value.isMock, value.hasAccuracy(), value.accuracy.toDouble(), value.latitude, value.longitude,
        value.elapsedRealtimeNanos / 1_000_000L, now, NativePhoneGuidance.VALID_FOR_MS)

    private fun toFix(value: Location): OfflineRouteProgress.Fix {
        val speed = if (value.hasSpeed() && value.speed.isFinite() && value.speed in 0f..200f)
            kotlin.math.round(value.speed * 100f).toInt() else null
        val bearing = RouteLocationPolicy.travelBearing(
            value.bearing.takeIf { value.hasBearing() },
            value.bearingAccuracyDegrees.takeIf { value.hasBearingAccuracy() },
            value.speed.takeIf { value.hasSpeed() },
            value.speedAccuracyMetersPerSecond.takeIf { value.hasSpeedAccuracy() }, value.accuracy)
        return OfflineRouteProgress.Fix(NaverWalkingCourse.Point(value.latitude, value.longitude),
            value.accuracy.toDouble(), value.elapsedRealtimeNanos / 1_000_000L, speed, bearing)
    }

    @SuppressLint("MissingPermission")
    // A provider switch delivers its real fix atomically with the reset flag.
    // Null means actual invalidation, not a temporary step in a healthy switch.
    fun watch(context: Context, diagnostic: (String) -> Unit = {},
              receive: (OfflineRouteProgress.Fix?, Boolean) -> Unit): AutoCloseable {
        check(precise(context)) { "정확한 위치 권한이 필요합니다." }
        val manager = checkNotNull(context.getSystemService(LocationManager::class.java))
        val providers = enabledProviders(manager)
        check(providers.isNotEmpty()) { "위치 서비스를 활성화하세요." }
        val stream = RouteLocationPolicy.Stream(NativePhoneGuidance.VALID_FOR_MS)
        val closed = AtomicBoolean(false)
        val registered = mutableListOf<android.location.LocationListener>()
        val registeredProviders = mutableListOf<String>()
        // The location FGS grants ongoing access, but does not keep our own
        // matcher, raster worker and Bluetooth guidance pump awake between
        // callbacks. Keep a bounded lease only for this user-requested route.
        // Never turn on the display or override the system location policy.
        val power = context.getSystemService(PowerManager::class.java)
        val healthHandler = Handler(Looper.getMainLooper())
        val lease = runCatching {
            power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EDITH:Navigation")
                ?.apply { setReferenceCounted(false) }
        }.getOrElse {
            diagnostic("gps-wake-lease-unavailable reason=${it.javaClass.simpleName}")
            null
        }
        val leaseGuard = Any()
        val watchStartedAt = SystemClock.elapsedRealtime()
        var lastCallbackAt = -1L
        var lastAcceptedAt = -1L
        // One refresh per silent outage. Only a new accepted live fix rearms it.
        // Keep the original route, listener identity and measured timestamps.
        var silentRefreshAttempted = false
        var rawCount = 0
        var rejectedCount = 0
        var lastHealth: String? = null
        var previousElapsed = SystemClock.elapsedRealtime()
        var previousUptime = SystemClock.uptimeMillis()
        fun renewLease() {
            synchronized(leaseGuard) {
                if (!closed.get() && lease != null) {
                    runCatching { lease.acquire(60_000L) }.onFailure {
                        diagnostic("gps-wake-lease-unavailable reason=${it.javaClass.simpleName}")
                    }
                }
            }
        }
        val healthTick = object : Runnable {
            override fun run() {
                if (closed.get()) return
                renewLease()
                val now = SystemClock.elapsedRealtime()
                val uptime = SystemClock.uptimeMillis()
                val suspendedMs = (now - previousElapsed - (uptime - previousUptime)).coerceAtLeast(0L)
                val callbackAge = if (lastCallbackAt < 0) -1L else now - lastCallbackAt
                val fixAge = if (lastAcceptedAt < 0) -1L else now - lastAcceptedAt
                val status = when {
                    !precise(context) || !manager.isLocationEnabled -> "permission-or-disabled"
                    now - maxOf(watchStartedAt, lastCallbackAt) >= 15_000L -> "no-callback"
                    fixAge < 0 || fixAge >= NativePhoneGuidance.VALID_FOR_MS -> "no-fresh-fix"
                    else -> "healthy"
                }
                val policy = "interactive=${power?.isInteractive} saver=${power?.isPowerSaveMode} " +
                    "locationMode=${power?.locationPowerSaveMode} idle=${power?.isDeviceIdleMode} " +
                    "wakeHeld=${lease?.isHeld == true}"
                val policyMode = power?.locationPowerSaveMode
                val screenRestricted = power?.isInteractive == false &&
                    (policyMode == PowerManager.LOCATION_MODE_GPS_DISABLED_WHEN_SCREEN_OFF ||
                     policyMode == PowerManager.LOCATION_MODE_ALL_DISABLED_WHEN_SCREEN_OFF ||
                     policyMode == PowerManager.LOCATION_MODE_THROTTLE_REQUESTS_WHEN_SCREEN_OFF)
                // Don't churn subscriptions while Android is explicitly
                // limiting location, or when callbacks still arrive but fixes
                // are inaccurate. Reuse the same provider/listener pair:
                // LocationManager replaces its request rather than adding one.
                if (status == "no-callback" && !silentRefreshAttempted &&
                    !screenRestricted && power?.isDeviceIdleMode != true &&
                    precise(context) && manager.isLocationEnabled) {
                    synchronized(leaseGuard) {
                        if (!closed.get()) {
                            val eligible = registeredProviders.zip(registered)
                                .filter { (provider, _) -> enabled(manager, provider) }
                            if (eligible.isNotEmpty()) {
                                silentRefreshAttempted = true
                                val restored = eligible.count { (provider, listener) ->
                                    runCatching {
                                        manager.requestLocationUpdates(provider, preciseRequest(),
                                            context.mainExecutor, listener)
                                    }.isSuccess
                                }
                                diagnostic("gps-watch-refresh attempted=${eligible.size} registered=$restored")
                            }
                        }
                    }
                }
                val key = "$status $policy"
                if (lastHealth != key || status != "healthy" || suspendedMs >= 1_000L) {
                    diagnostic("gps-watch-health $key callbackAgeMs=$callbackAge fixAgeMs=$fixAge " +
                        "callbacks=$rawCount rejected=$rejectedCount suspendedMs=$suspendedMs")
                }
                lastHealth = key
                previousElapsed = now
                previousUptime = uptime
                rawCount = 0
                rejectedCount = 0
                if (!closed.get()) healthHandler.postDelayed(this, 15_000L)
            }
        }
        fun releaseWatchResources() {
            healthHandler.removeCallbacks(healthTick)
            synchronized(leaseGuard) {
                runCatching { if (lease?.isHeld == true) lease.release() }
            }
            registered.forEach { runCatching { manager.removeUpdates(it) } }
        }
        try {
            providers.forEach { provider ->
                val listener = object : android.location.LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (closed.get()) return
                        lastCallbackAt = SystemClock.elapsedRealtime()
                        rawCount++
                        if (!precise(context) || !enabled(manager, provider)) {
                            rejectedCount++
                            if (stream.invalidate(provider)) {
                                diagnostic("gps-source-invalid provider=$provider reason=permission-or-disabled")
                                receive(null, false)
                            }
                            return
                        }
                        val now = SystemClock.elapsedRealtime()
                        val stamp = location.elapsedRealtimeNanos / 1_000_000L
                        val reason = rejection(location, now)
                        if (reason != null) {
                            rejectedCount++
                            if (stream.invalidate(provider, stamp)) {
                                diagnostic("gps-source-invalid provider=$provider reason=$reason")
                                receive(null, false)
                            }
                            return
                        }
                        when (stream.accept(provider, stamp, now, location.accuracy.toDouble())) {
                            RouteLocationPolicy.Stream.Decision.IGNORE -> Unit
                            RouteLocationPolicy.Stream.Decision.ACCEPT -> {
                                lastAcceptedAt = stamp
                                silentRefreshAttempted = false
                                receive(toFix(location), false)
                            }
                            RouteLocationPolicy.Stream.Decision.SWITCH -> {
                                lastAcceptedAt = stamp
                                silentRefreshAttempted = false
                                diagnostic("gps-source-switch provider=$provider")
                                receive(toFix(location), true) // Reset terminal/anchor evidence atomically.
                            }
                        }
                    }
                    override fun onProviderDisabled(providerName: String) {
                        if (!closed.get() && stream.invalidate(provider)) {
                            diagnostic("gps-source-invalid provider=$provider reason=disabled")
                            receive(null, false)
                        }
                    }
                }
                // One unavailable provider must not prevent a working one.
                if (runCatching {
                    manager.requestLocationUpdates(provider, preciseRequest(), context.mainExecutor, listener)
                }.isSuccess) {
                    registered.add(listener)
                    registeredProviders.add(provider)
                }
            }
            check(registered.isNotEmpty()) { "위치 갱신 요청 실패" }
            diagnostic("gps-watch-registered providers=" + registeredProviders.joinToString(","))
            renewLease()
            healthHandler.postDelayed(healthTick, 15_000L)
            // Route calculation just acquired a real location, but a new
            // listener may wait several seconds for its first callback.
            // Seed from the newest still-valid framework observation once;
            // never restamp a cached fix or let it replace a newer callback.
            context.mainExecutor.execute {
                if (!closed.get() && precise(context)) {
                    val candidate = registeredProviders.mapNotNull { provider ->
                        if (!enabled(manager, provider)) null else
                            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
                                ?.takeIf { rejection(it, SystemClock.elapsedRealtime()) == null }
                                ?.let { provider to it }
                    }.maxByOrNull { it.second.elapsedRealtimeNanos }
                    if (candidate != null) {
                        val (provider, location) = candidate
                        val now = SystemClock.elapsedRealtime()
                        if (!closed.get() && precise(context) && enabled(manager, provider) &&
                            rejection(location, now) == null) {
                            when (stream.accept(provider, location.elapsedRealtimeNanos / 1_000_000L, now, location.accuracy.toDouble())) {
                                RouteLocationPolicy.Stream.Decision.IGNORE -> Unit
                                RouteLocationPolicy.Stream.Decision.ACCEPT -> {
                                    lastAcceptedAt = location.elapsedRealtimeNanos / 1_000_000L
                                    receive(toFix(location), false)
                                }
                                RouteLocationPolicy.Stream.Decision.SWITCH -> {
                                    lastAcceptedAt = location.elapsedRealtimeNanos / 1_000_000L
                                    diagnostic("gps-source-switch provider=$provider")
                                    receive(toFix(location), true)
                                }
                            }
                        }
                    }
                }
            }
        } catch (error: Exception) {
            closed.set(true)
            releaseWatchResources()
            throw error
        }
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) releaseWatchResources()
        }
    }

    /** One bounded acquisition for a user-requested route. Diagnostics contain
     * only provider names and counts, never coordinates or destination text. */
    @SuppressLint("MissingPermission")
    fun current(context: Context, diagnostic: (String) -> Unit = {}): OfflineRouteProgress.Fix? {
        if (!precise(context)) { diagnostic("permission-missing"); return null }
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = enabledProviders(manager)
        if (providers.isEmpty()) { diagnostic("no-enabled-provider"); return null }
        val started = SystemClock.elapsedRealtime()
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        fun count(key: String) { counts.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet() }
        fun report(result: String) = diagnostic("providers=" + providers.joinToString(",") +
            " result=" + result + " elapsedMs=" + (SystemClock.elapsedRealtime() - started) +
            " counts=" + counts.entries.sortedBy { it.key }.joinToString(",") { it.key + ":" + it.value.get() })
        val cached = providers.mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()?.let { location ->
                val reason = rejection(location, SystemClock.elapsedRealtime())
                if (reason == null) provider to toFix(location)
                else { count(provider + "-cache-" + reason); null }
            }
        }
        fun usable(candidate: Pair<String, OfflineRouteProgress.Fix>, now: Long): Boolean =
            enabled(manager, candidate.first) && now >= candidate.second.observedAtMs &&
                now - candidate.second.observedAtMs < NativePhoneGuidance.VALID_FOR_MS
        val cacheNow = SystemClock.elapsedRealtime()
        val bestCache = cached.filter { usable(it, cacheNow) }.maxByOrNull { it.second.observedAtMs }
        if (bestCache != null && precise(context) && usable(bestCache, SystemClock.elapsedRealtime())) {
            report("cache-" + bestCache.first)
            return bestCache.second
        }

        // A callback wakes the worker, not a one-shot success latch. Keep a
        // candidate per source until one is still usable when consumed.
        val received = ConcurrentHashMap<String, OfflineRouteProgress.Fix>()
        val wake = Semaphore(0)
        fun signal() { if (wake.availablePermits() == 0) wake.release() }
        val closed = AtomicBoolean(false)
        val registered = mutableListOf<android.location.LocationListener>()
        try {
            providers.forEach { provider ->
                val listener = object : android.location.LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (closed.get()) return
                        count(provider + "-callback")
                        if (!precise(context) || !enabled(manager, provider)) {
                            received.remove(provider)
                            signal()
                            return
                        }
                        val reason = rejection(location, SystemClock.elapsedRealtime())
                        if (reason != null) {
                            count(provider + "-" + reason)
                            val stamp = location.elapsedRealtimeNanos / 1_000_000L
                            received.computeIfPresent(provider) { _, prior ->
                                prior.takeIf { stamp < prior.observedAtMs }
                            }
                            signal()
                            return
                        }
                        val fix = toFix(location)
                        received.compute(provider) { _, prior ->
                            if (prior == null || fix.observedAtMs > prior.observedAtMs) fix else prior
                        }
                        signal()
                    }
                    override fun onProviderDisabled(providerName: String) {
                        if (closed.get()) return
                        count(provider + "-disabled")
                        received.remove(provider)
                        // The other provider may still produce a valid fix.
                        signal()
                    }
                }
                if (runCatching {
                    manager.requestLocationUpdates(provider, preciseRequest(NativeRoutePreparationTiming.GPS_WAIT_MS), context.mainExecutor, listener)
                }.isSuccess) registered.add(listener) else count(provider + "-registration-failed")
            }
            if (registered.isEmpty()) { report("registration-failed"); return null }
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                if (!precise(context) || !manager.isLocationEnabled) {
                    report("permission-or-location-disabled"); return null
                }
                val now = SystemClock.elapsedRealtime()
                val remaining = NativeRoutePreparationTiming.GPS_WAIT_MS - (now - started)
                if (remaining <= 0) { report("timeout"); return null }
                val selected = received.entries.map { it.key to it.value }
                    .filter { usable(it, now) }.maxByOrNull { it.second.observedAtMs }
                if (selected != null && precise(context) &&
                    received[selected.first] === selected.second && usable(selected, SystemClock.elapsedRealtime())) {
                    report("live-" + selected.first)
                    return selected.second
                }
                // Invalidated or expired first callback is not a reason to
                // abandon the other source or restart the acquisition budget.
                if (!wake.tryAcquire(remaining, TimeUnit.MILLISECONDS)) {
                    report("timeout"); return null
                }
            }
        } finally {
            closed.set(true)
            registered.forEach { runCatching { manager.removeUpdates(it) } }
        }
    }
}
