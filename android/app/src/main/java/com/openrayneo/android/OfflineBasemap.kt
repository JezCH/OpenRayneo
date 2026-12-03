// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import kotlin.math.*

/** Optional user-imported OSM vector background. This is not a route provider.
 * No downloaded tiles, GPS network requests, automatic provider changes or
 * persistent location/route cache. Use the same coordinates as the HUD path. */
internal object OfflineBasemap {
    private const val MAX_BYTES = 1024L * 1024 * 1024
    private const val MAX_LAT = 85.05112878
    private fun pack(context: Context) = File(context.noBackupFilesDir, "hud-offline-basemap.map")
    private fun prefs(context: Context) = context.getSharedPreferences("hud_offline_basemap", Context.MODE_PRIVATE)
    fun available(context: Context) = pack(context).isFile
    fun enabled(context: Context) = available(context) && prefs(context).getBoolean("enabled", false)
    fun setEnabled(context: Context, value: Boolean) {
        require(!value || available(context))
        prefs(context).edit().putBoolean("enabled", value).apply()
    }

    /** The source document is never written/deleted. Keep the old local copy
     * until a new bounded file has passed the upstream header parser. */
    @Synchronized fun importPack(context: Context, uri: Uri) {
        val target = pack(context)
        val temporary = File.createTempFile("hud-basemap-", ".part", target.parentFile)
        try {
            val source = checkNotNull(context.contentResolver.openInputStream(uri)) { "지도 파일을 열 수 없습니다." }
            source.use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(count > 0 && size + count <= MAX_BYTES) { "1GiB 이하의 .map 파일을 선택하세요." }
                        require(temporary.usableSpace >= count.toLong() + 128L * 1024 * 1024) { "지도 파일을 저장할 여유 공간이 부족합니다." }
                        output.write(buffer, 0, count)
                        size += count
                    }
                    require(size > 0) { "빈 지도 파일입니다." }
                    output.fd.sync()
                }
            }
            check(OfflineMapReaderClient.validate(context, temporary)) { "지도 파일 형식 또는 읽기 상태를 확인하세요." }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            setEnabled(context, true)
        } finally {
            // Only our own abandoned import staging file; never the user's source.
            temporary.delete()
        }
    }

    // Proprietary route data is not combined with a third-party basemap until
    // its provider-specific display/combination terms have been checked.
    fun selected(context: Context, provider: String): Session? =
        if (provider in setOf("brouter", "gpx") && enabled(context)) Session(context.applicationContext, pack(context)) else null

    internal data class Window(val zoom: Int, val x0: Int, val y0: Int, val x1: Int, val y1: Int)
    internal fun window(latitude: Double, longitude: Double, latRadius: Double,
                        lonRadius: Double, pixelsPerLonDegree: Double): Window? {
        if (!latitude.isFinite() || !longitude.isFinite() || !latRadius.isFinite() ||
            !lonRadius.isFinite() || latRadius <= 0 || lonRadius <= 0 ||
            !pixelsPerLonDegree.isFinite() || pixelsPerLonDegree <= 0) return null
        val south = latitude - latRadius
        val north = latitude + latRadius
        val west = longitude - lonRadius
        val east = longitude + lonRadius
        // Do not stitch opposite sides of a dateline or use polar Mercator.
        if (south < -MAX_LAT || north > MAX_LAT || west < -180 || east >= 180) return null
        val ideal = log2(pixelsPerLonDegree * 360.0 / 256.0)
        if (!ideal.isFinite() || ideal < 12) return null
        for (zoom in ideal.roundToInt().coerceIn(12, 18) downTo 12) {
            val n = 1 shl zoom
            fun x(lon: Double) = floor((lon + 180) / 360 * n).toInt().coerceIn(0, n - 1)
            fun y(lat: Double): Int {
                val rad = Math.toRadians(lat)
                return floor((1 - ln(tan(rad) + 1 / cos(rad)) / PI) / 2 * n)
                    .toInt().coerceIn(0, n - 1)
            }
            val key = Window(zoom, x(west), y(north), x(east), y(south))
            if ((key.x1 - key.x0 + 1L) * (key.y1 - key.y0 + 1L) <= 16L) return key
        }
        return null
    }

    enum class Kind { BUILDING, ROAD }
    class Feature(val kind: Kind, val points: List<NaverWalkingCourse.Point>)
    private class Cached(val key: Window, val features: List<Feature>?)

    /** Separate bounded I/O worker: map file decoding must never delay a fresh
     * GPS/guidance frame. At most one load per view, two cached windows.
     * Never display a cached window for a different request or replaced pack. */
    class Session internal constructor(private val context: Context, private val file: File) : AutoCloseable {
        private val size = file.length()
        private val stamp = file.lastModified()
        private val worker = Executors.newSingleThreadExecutor()
        private val cache = mutableMapOf<NativeRasterFrame.View, Cached>()
        private val loading = mutableSetOf<NativeRasterFrame.View>()
        private var closed = false
        @Volatile private var readerUnavailable = false
        private fun samePack() = file.isFile && file.length() == size && file.lastModified() == stamp

        @Synchronized fun lookup(view: NativeRasterFrame.View, latitude: Double, longitude: Double,
                                 latRadius: Double, lonRadius: Double, pixelsPerLonDegree: Double): List<Feature>? {
            if (closed || readerUnavailable || !samePack()) return null
            val key = window(latitude, longitude, latRadius, lonRadius, pixelsPerLonDegree) ?: return null
            cache[view]?.takeIf { it.key == key }?.let { return it.features }
            if (loading.add(view)) worker.execute {
                val decoded = runCatching { read(key) }.getOrNull()
                synchronized(this) {
                    loading.remove(view)
                    if (!closed && samePack()) cache[view] = Cached(key, decoded)
                }
            }
            return null
        }

        private fun read(key: Window): List<Feature>? {
            if (Thread.currentThread().isInterrupted || readerUnavailable || !samePack()) return null
            val bytes = OfflineMapReaderClient.read(context, file, key)
            if (bytes == null) {
                // An isolated parser crash, bind failure or timeout is not a
                // reason to restart it repeatedly during the same journey.
                readerUnavailable = true
                return null
            }
            if (!samePack() || bytes.isEmpty()) return null
            return runCatching { OfflineMapReaderWire.decode(bytes) }.getOrElse {
                readerUnavailable = true
                null
            }
        }

        @Synchronized override fun close() {
            closed = true
            cache.clear()
            loading.clear()
            worker.shutdownNow()
        }
    }
}
