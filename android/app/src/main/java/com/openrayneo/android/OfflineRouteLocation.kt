// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.location.LocationRequest
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Pure policy shared by initial acquisition and the ongoing route stream.
 * A provider name never makes a coarse, old or mock location trustworthy. */
internal object RouteLocationPolicy {
    const val MAX_ACCURACY_METERS = 25.0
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
     * providers. A switch resets route progress/terminal evidence; timestamps
     * must still advance across sources. */
    class Stream(private val ttl: Long) {
        enum class Decision { IGNORE, ACCEPT, SWITCH }
        private var source: String? = null
        private var last = -1L
        fun accept(provider: String, stamp: Long, now: Long): Decision {
            if (stamp <= last || stamp <= 0 || now < stamp || now - stamp >= ttl) return Decision.IGNORE
            val prior = source
            if (prior != null && prior != provider && now - last < ttl) return Decision.IGNORE
            source = provider
            last = stamp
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
        return OfflineRouteProgress.Fix(NaverWalkingCourse.Point(value.latitude, value.longitude),
            value.accuracy.toDouble(), value.elapsedRealtimeNanos / 1_000_000L, speed)
    }

    @SuppressLint("MissingPermission")
    fun watch(context: Context, receive: (OfflineRouteProgress.Fix?) -> Unit): AutoCloseable {
        check(precise(context)) { "정확한 위치 권한이 필요합니다." }
        val manager = checkNotNull(context.getSystemService(LocationManager::class.java))
        val providers = enabledProviders(manager)
        check(providers.isNotEmpty()) { "위치 서비스를 활성화하세요." }
        val stream = RouteLocationPolicy.Stream(NativePhoneGuidance.VALID_FOR_MS)
        val closed = AtomicBoolean(false)
        val registered = mutableListOf<android.location.LocationListener>()
        try {
            providers.forEach { provider ->
                val listener = object : android.location.LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (closed.get()) return
                        if (!precise(context) || !manager.isLocationEnabled) {
                            if (stream.invalidate(provider)) receive(null)
                            return
                        }
                        val now = SystemClock.elapsedRealtime()
                        val stamp = location.elapsedRealtimeNanos / 1_000_000L
                        if (rejection(location, now) != null) {
                            if (stream.invalidate(provider, stamp)) receive(null)
                            return
                        }
                        when (stream.accept(provider, stamp, now)) {
                            RouteLocationPolicy.Stream.Decision.IGNORE -> Unit
                            RouteLocationPolicy.Stream.Decision.ACCEPT -> receive(toFix(location))
                            RouteLocationPolicy.Stream.Decision.SWITCH -> {
                                receive(null) // Never carry terminal/anchor evidence across sources.
                                receive(toFix(location))
                            }
                        }
                    }
                    override fun onProviderDisabled(providerName: String) {
                        if (!closed.get() && stream.invalidate(provider)) receive(null)
                    }
                }
                // One unavailable provider must not prevent a working one.
                if (runCatching {
                    manager.requestLocationUpdates(provider, preciseRequest(), context.mainExecutor, listener)
                }.isSuccess) registered.add(listener)
            }
            check(registered.isNotEmpty()) { "위치 갱신 요청 실패" }
        } catch (error: Exception) {
            closed.set(true)
            registered.forEach { runCatching { manager.removeUpdates(it) } }
            throw error
        }
        return AutoCloseable {
            if (closed.compareAndSet(false, true))
                registered.forEach { runCatching { manager.removeUpdates(it) } }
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
        }.maxByOrNull { it.second.observedAtMs }
        if (cached != null && precise(context) && manager.isLocationEnabled &&
            runCatching { manager.isProviderEnabled(cached.first) }.getOrDefault(false)) {
            val now = SystemClock.elapsedRealtime()
            if (now >= cached.second.observedAtMs &&
                now - cached.second.observedAtMs < NativePhoneGuidance.VALID_FOR_MS) {
                report("cache-" + cached.first)
                return cached.second
            }
        }

        val received = AtomicReference<Pair<String, OfflineRouteProgress.Fix>?>()
        val latch = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val registered = mutableListOf<android.location.LocationListener>()
        try {
            providers.forEach { provider ->
                val listener = object : android.location.LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (closed.get()) return
                        count(provider + "-callback")
                        if (!precise(context) || !manager.isLocationEnabled) { latch.countDown(); return }
                        val reason = rejection(location, SystemClock.elapsedRealtime())
                        if (reason != null) { count(provider + "-" + reason); return }
                        val fix = toFix(location)
                        received.updateAndGet { prior ->
                            if (prior == null || fix.observedAtMs > prior.second.observedAtMs) provider to fix else prior
                        }
                        latch.countDown()
                    }
                    override fun onProviderDisabled(providerName: String) {
                        count(provider + "-disabled")
                        // The other provider may still produce a valid fix.
                    }
                }
                if (runCatching {
                    manager.requestLocationUpdates(provider, preciseRequest(NativeRoutePreparationTiming.GPS_WAIT_MS), context.mainExecutor, listener)
                }.isSuccess) registered.add(listener) else count(provider + "-registration-failed")
            }
            if (registered.isEmpty()) { report("registration-failed"); return null }
            val remaining = NativeRoutePreparationTiming.GPS_WAIT_MS - (SystemClock.elapsedRealtime() - started)
            if (remaining <= 0 || !latch.await(remaining, TimeUnit.MILLISECONDS)) {
                report("timeout"); return null
            }
            val selected = received.get()
            val now = SystemClock.elapsedRealtime()
            if (selected == null || !precise(context) || !manager.isLocationEnabled ||
                !runCatching { manager.isProviderEnabled(selected.first) }.getOrDefault(false) ||
                now < selected.second.observedAtMs ||
                now - selected.second.observedAtMs >= NativePhoneGuidance.VALID_FOR_MS) {
                report("no-current-fix"); return null
            }
            report("live-" + selected.first)
            return selected.second
        } finally {
            closed.set(true)
            registered.forEach { runCatching { manager.removeUpdates(it) } }
        }
    }
}
