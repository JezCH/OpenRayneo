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
import android.os.HandlerThread
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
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

    /** Per-provider recovery admission. Only actual permission/provider/power
     * eligibility restoration or a newly valid measurement rearms the budget.
     * A screen toggle with no eligibility change cannot reset it. */
    class Recovery {
        private var eligibleBefore: Boolean? = null
        var attempts = 0
            private set
        private var nextAttempt = 0L

        fun validMeasurement() {
            attempts = 0
            nextAttempt = 0L
        }

        fun providerDisabled() {
            // A provider callback is actual ineligibility even when the
            // enabled callback coalesces the next health tick past it.
            eligibleBefore = false
        }

        fun claim(now: Long, eligible: Boolean, registered: Boolean, lastActivity: Long): Boolean {
            val restored = eligible && eligibleBefore == false
            eligibleBefore = eligible
            if (!eligible) return false
            if (restored) validMeasurement()
            val silent = !registered || lastActivity < 0L || now - lastActivity >= 15_000L
            if ((!restored && !silent) || attempts >= 3 || now < nextAttempt) return false
            ++attempts
            nextAttempt = now + (15_000L shl (attempts - 1))
            return true
        }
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
        // Provider callbacks and the lease watchdog share a private serial owner,
        // not the UI looper. Route state remains on the service main loop.
        val thread = HandlerThread("EDITH-route-location").apply { start() }
        val handler = Handler(thread.looper)
        val executor = java.util.concurrent.Executor { task -> handler.post(task) }
        val guard = Any()
        val power = context.getSystemService(PowerManager::class.java)
        val lease = runCatching {
            power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EDITH:Navigation")
                ?.apply { setReferenceCounted(false) }
        }.getOrNull()
        class Source(val provider: String) {
            lateinit var listener: android.location.LocationListener
            fun removeListener() { if (::listener.isInitialized) manager.removeUpdates(listener) }
            var registered = false
            var lastRegistration = -1L
            var lastCallback = -1L
            var lastValid = -1L
            var lastRejection = "none"
            val recovery = RouteLocationPolicy.Recovery()
        }
        val sources = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER)
            .filter { runCatching { manager.hasProvider(it) }.getOrDefault(false) }
            .map { Source(it) }
        var lastRenewal = -1L
        var lastHealthAt = -1L
        var lastStatus = ""
        var receiverRegistered = false
        fun emit(detail: String) = diagnostic("$detail elapsedMs=${SystemClock.elapsedRealtime()}")
        fun deliver(fix: OfflineRouteProgress.Fix?, switched: Boolean, provider: String? = null) {
            context.mainExecutor.execute {
                if (!closed.get()) {
                    val now = SystemClock.elapsedRealtime()
                    if (fix != null && (!precise(context) || provider == null || !enabled(manager, provider))) {
                        receive(null, false)
                    } else if (fix == null || (now >= fix.observedAtMs &&
                        now - fix.observedAtMs < NativePhoneGuidance.VALID_FOR_MS)) {
                        receive(fix, switched)
                    } else {
                        emit("gps-fix-expired-before-route")
                        // Preserve a source-switch fence even if its fix expired in the queue.
                        if (switched) receive(null, false)
                    }
                }
            }
        }
        fun register(source: Source, now: Long): Boolean {
            source.lastRegistration = now
            val ok = runCatching {
                manager.requestLocationUpdates(source.provider, preciseRequest(), executor, source.listener)
            }.onFailure {
                emit("gps-register-failed provider=${source.provider} reason=${it.javaClass.simpleName}")
            }.isSuccess
            source.registered = ok
            return ok
        }
        fun renew(now: Long) {
            if (lastRenewal >= 0L && now - lastRenewal < 15_000L && lease?.isHeld == true) return
            // A failed acquire is retried on the next health tick, not after
            // another 15 seconds without a CPU lease.
            runCatching { lease?.acquire(60_000L); lastRenewal = now }.onFailure {
                emit("gps-wake-lease-unavailable reason=${it.javaClass.simpleName}")
            }
        }
        val healthTick = object : Runnable {
            override fun run() {
                synchronized(guard) {
                    if (closed.get()) return
                    // A throw from any one provider/policy read must not end the
                    // 2 s watchdog: it is the only thing that re-arms a revoked GPS
                    // request, so a dead loop would freeze navigation silently.
                    try {
                    val now = SystemClock.elapsedRealtime()
                    renew(now)
                    val allowed = precise(context) && runCatching { manager.isLocationEnabled }.getOrDefault(false)
                    val mode = power?.locationPowerSaveMode
                    val screenOff = power?.isInteractive == false
                    val restrictedAll = screenOff &&
                        (mode == PowerManager.LOCATION_MODE_ALL_DISABLED_WHEN_SCREEN_OFF ||
                         mode == PowerManager.LOCATION_MODE_THROTTLE_REQUESTS_WHEN_SCREEN_OFF)
                    val restrictedGps = screenOff && mode == PowerManager.LOCATION_MODE_GPS_DISABLED_WHEN_SCREEN_OFF
                    val policy = "allowed=$allowed restrictedAll=$restrictedAll restrictedGps=$restrictedGps idle=${power?.isDeviceIdleMode} " +
                        "interactive=${power?.isInteractive} saver=${power?.isPowerSaveMode} locationMode=$mode"
                    sources.forEach { source ->
                        val enabledNow = allowed && enabled(manager, source.provider)
                        if (!enabledNow) {
                            if (stream.invalidate(source.provider)) deliver(null, false)
                            source.lastRejection = "permission-or-disabled"
                            // Permission/provider disable can revoke a request.
                            // Do not treat its old successful registration as live.
                            if (source.registered) {
                                runCatching { source.removeListener() }
                                source.registered = false
                            }
                        }
                        val eligible = enabledNow && !restrictedAll &&
                            !(restrictedGps && source.provider == LocationManager.GPS_PROVIDER) &&
                            power?.isDeviceIdleMode != true
                        // Leave existing registrations alive during throttling/idle:
                        // Android may still deliver legitimate foreground fixes.
                        // Re-arm immediately when this provider becomes eligible.
                        if (source.recovery.claim(now, eligible, source.registered,
                                maxOf(source.lastRegistration, source.lastCallback))) {
                            val restored = register(source, now)
                            emit("gps-watch-refresh provider=${source.provider} attempt=${source.recovery.attempts} registered=$restored")
                        }
                    }
                    val status = "$policy wakeHeld=${lease?.isHeld == true}"
                    if (status != lastStatus || lastHealthAt < 0 || now - lastHealthAt >= 15_000L) {
                        sources.forEach { source ->
                            val callbackAge = if (source.lastCallback < 0) -1L else now - source.lastCallback
                            val fixAge = if (source.lastValid < 0) -1L else now - source.lastValid
                            emit("gps-watch-health provider=${source.provider} $status callbackAgeMs=$callbackAge " +
                                "fixAgeMs=$fixAge rejection=${source.lastRejection} attempts=${source.recovery.attempts}")
                        }
                        lastStatus = status
                        lastHealthAt = now
                    }
                    } catch (e: Exception) {
                        runCatching { emit("gps-watch-health-error reason=${e.javaClass.simpleName}") }
                    }
                    if (!closed.get()) handler.postDelayed(this, 2_000L)
                }
            }
        }
        val policyReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                handler.removeCallbacks(healthTick)
                handler.post(healthTick)
            }
        }
        fun releaseWatchResources() {
            synchronized(guard) {
                handler.removeCallbacksAndMessages(null)
                if (receiverRegistered) runCatching { context.unregisterReceiver(policyReceiver) }
                sources.forEach { source ->
                    runCatching { source.removeListener() }
                }
                runCatching { if (lease?.isHeld == true) lease.release() }
                thread.quitSafely()
            }
        }
        try {
            synchronized(guard) {
                sources.forEach { source ->
                    source.listener = object : android.location.LocationListener {
                        override fun onLocationChanged(location: Location) {
                            synchronized(guard) {
                                if (closed.get()) return
                                val now = SystemClock.elapsedRealtime()
                                source.lastCallback = now
                                val stamp = location.elapsedRealtimeNanos / 1_000_000L
                                val reason = if (!precise(context) || !enabled(manager, source.provider))
                                    "permission-or-disabled" else rejection(location, now)
                                if (reason != null) {
                                    source.lastRejection = reason
                                    emit("gps-fix-rejected provider=${source.provider} reason=$reason observedAtMs=$stamp")
                                    if (stream.invalidate(source.provider, stamp)) deliver(null, false)
                                    return
                                }
                                source.lastRejection = "none"
                                if (stamp > source.lastValid) {
                                    source.lastValid = stamp
                                    source.recovery.validMeasurement()
                                }
                                val decision = stream.accept(source.provider, stamp, now, location.accuracy.toDouble())
                                if (decision != RouteLocationPolicy.Stream.Decision.IGNORE) {
                                    emit("gps-fix-accepted provider=${source.provider} observedAtMs=$stamp")
                                    deliver(toFix(location), decision == RouteLocationPolicy.Stream.Decision.SWITCH, source.provider)
                                }
                            }
                        }
                        override fun onProviderDisabled(providerName: String) {
                            synchronized(guard) {
                                source.recovery.providerDisabled()
                                if (!closed.get() && stream.invalidate(source.provider)) deliver(null, false)
                            }
                            handler.removeCallbacks(healthTick)
                            handler.post(healthTick)
                        }
                        override fun onProviderEnabled(providerName: String) {
                            handler.removeCallbacks(healthTick)
                            handler.post(healthTick)
                        }
                    }
                }
                val now = SystemClock.elapsedRealtime()
                sources.forEach { source ->
                    if (source.provider in providers) register(source, now)
                }
                check(sources.any { it.registered }) { "위치 갱신 요청 실패" }
                renew(now)
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                    addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    addAction(LocationManager.MODE_CHANGED_ACTION)
                    addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
                }
                receiverRegistered = runCatching {
                    context.registerReceiver(policyReceiver, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
                }.isSuccess
                handler.post(healthTick)
                handler.post {
                    synchronized(guard) {
                        if (!closed.get() && precise(context)) {
                            val candidate = sources.filter { it.registered && enabled(manager, it.provider) }
                                .mapNotNull { source ->
                                    runCatching { manager.getLastKnownLocation(source.provider) }.getOrNull()
                                        ?.takeIf { rejection(it, SystemClock.elapsedRealtime()) == null }
                                        ?.let { source to it }
                                }.maxByOrNull { it.second.elapsedRealtimeNanos }
                            candidate?.let { (source, location) ->
                                val stamp = location.elapsedRealtimeNanos / 1_000_000L
                                val now = SystemClock.elapsedRealtime()
                                if (rejection(location, now) == null && enabled(manager, source.provider)) {
                                    val decision = stream.accept(source.provider, stamp, now, location.accuracy.toDouble())
                                    if (decision != RouteLocationPolicy.Stream.Decision.IGNORE) {
                                        // Cached measurements may seed guidance while still fresh,
                                        // but are not a provider callback or recovery evidence.
                                        emit("gps-fix-cache provider=${source.provider} observedAtMs=$stamp")
                                        deliver(toFix(location), decision == RouteLocationPolicy.Stream.Decision.SWITCH, source.provider)
                                    }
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
        val thread = HandlerThread("EDITH-route-acquire").apply { start() }
        val callbackHandler = Handler(thread.looper)
        val callbackExecutor = java.util.concurrent.Executor { task -> callbackHandler.post(task) }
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
                    manager.requestLocationUpdates(provider, preciseRequest(NativeRoutePreparationTiming.GPS_WAIT_MS), callbackExecutor, listener)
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
            thread.quitSafely()
        }
    }
}
