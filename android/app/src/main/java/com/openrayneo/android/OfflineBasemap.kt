// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import android.net.Uri
import org.mapsforge.core.model.Tile
import org.mapsforge.map.reader.MapFile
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
            MapFile(temporary).close()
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
        if (provider in setOf("brouter", "gpx") && enabled(context)) Session(pack(context)) else null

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
    class Session internal constructor(private val file: File) : AutoCloseable {
        private val size = file.length()
        private val stamp = file.lastModified()
        private val worker = Executors.newSingleThreadExecutor()
        private val cache = mutableMapOf<NativeRasterFrame.View, Cached>()
        private val loading = mutableSetOf<NativeRasterFrame.View>()
        private var closed = false
        private fun samePack() = file.isFile && file.length() == size && file.lastModified() == stamp

        @Synchronized fun lookup(view: NativeRasterFrame.View, latitude: Double, longitude: Double,
                                 latRadius: Double, lonRadius: Double, pixelsPerLonDegree: Double): List<Feature>? {
            if (closed || !samePack()) return null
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
            if (Thread.currentThread().isInterrupted || !samePack()) return null
            val fileReader = MapFile(file)
            try {
                val a = Tile(key.x0, key.y0, key.zoom.toByte(), 256)
                val b = Tile(key.x1, key.y1, key.zoom.toByte(), 256)
                if (!fileReader.supportsFullArea(Tile.getBoundingBox(a, b), key.zoom.toByte())) return null
                val result = fileReader.readMapData(a, b) ?: return null
                if (result.ways.size > 4_000) return null
                val output = ArrayList<Feature>()
                var count = 0L
                for (way in result.ways) {
                    if (Thread.currentThread().isInterrupted) return null
                    val kind = when {
                        way.tags.any { it.key == "highway" && it.value !in setOf("proposed", "construction") } -> Kind.ROAD
                        way.tags.any { it.key == "building" && it.value != "no" } -> Kind.BUILDING
                        else -> continue
                    }
                    for (line in way.latLongs) {
                        if (line.size < 2) continue
                        count += line.size
                        if (count > 60_000 || output.size >= 4_000) return null
                        val points = line.map { p ->
                            if (!p.latitude.isFinite() || !p.longitude.isFinite() ||
                                p.latitude !in -90.0..90.0 || p.longitude !in -180.0..180.0) return null
                            NaverWalkingCourse.Point(p.latitude, p.longitude)
                        }
                        output.add(Feature(kind, points))
                    }
                }
                return output.takeIf { it.isNotEmpty() && samePack() }
            } finally {
                fileReader.close()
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
