// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import org.mapsforge.core.model.Tile
import org.mapsforge.map.reader.MapFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Runs only in the manifest-declared isolated process. Mapsforge may
 * allocate more than the returned geometry budget while decoding a block.
 * Contain that parser's heap/crash here, not in the live navigation process.
 * Do not retain a descriptor, map instance or unbounded queue across calls. */
class OfflineMapReaderService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var closed = false

    private val endpoint = object : IOfflineMapReader.Stub() {
        override fun validate(source: ParcelFileDescriptor, callback: IOfflineMapResult) {
            execute(source, callback) { byteArrayOf(1) }
        }

        override fun readWindow(source: ParcelFileDescriptor, zoom: Int, x0: Int, y0: Int,
                                x1: Int, y1: Int, callback: IOfflineMapResult) {
            execute(source, callback) { reader ->
                readFeatures(reader, OfflineBasemap.Window(zoom,x0,y0,x1,y1))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = endpoint
    override fun onDestroy() {
        closed = true
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun send(callback: IOfflineMapResult, bytes: ByteArray) {
        // The requester may already have timed out or disconnected.
        try { callback.completed(bytes) } catch (_: Exception) { }
    }

    private fun execute(source: ParcelFileDescriptor, callback: IOfflineMapResult,
                        action: (MapFile) -> ByteArray) {
        if (closed || !busy.compareAndSet(false, true)) {
            runCatching { source.close() }
            send(callback, ByteArray(0))
            return
        }
        try {
            worker.execute {
                val result = try {
                    ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                        require(input.channel.size() in 1..(1024L * 1024 * 1024))
                        val reader = MapFile(input.channel)
                        try { action(reader) } finally { reader.close() }
                    }
                } catch (_: Exception) {
                    ByteArray(0)
                } finally {
                    busy.set(false)
                }
                // Deliberately do not catch fatal VM errors or try to recover
                // a failed heap inside the decoder process.
                if (!closed) send(callback, result)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            busy.set(false)
            runCatching { source.close() }
            send(callback, ByteArray(0))
        }
    }

    private fun readFeatures(reader: MapFile, key: OfflineBasemap.Window): ByteArray {
        if (key.zoom !in 12..18) return ByteArray(0)
        val max = (1 shl key.zoom)-1
        if (key.x0 !in 0..max || key.y0 !in 0..max ||
            key.x1 !in key.x0..max || key.y1 !in key.y0..max ||
            (key.x1-key.x0+1L)*(key.y1-key.y0+1L)>16L) return ByteArray(0)
        val a=Tile(key.x0,key.y0,key.zoom.toByte(),256)
        val b=Tile(key.x1,key.y1,key.zoom.toByte(),256)
        if (!reader.supportsFullArea(Tile.getBoundingBox(a,b),key.zoom.toByte())) return ByteArray(0)
        val result=reader.readMapData(a,b) ?: return ByteArray(0)
        if(result.ways.size>4000) return ByteArray(0)
        val features=ArrayList<OfflineBasemap.Feature>()
        var count=0L
        for(way in result.ways) {
            if(Thread.currentThread().isInterrupted || closed) return ByteArray(0)
            val kind=when {
                way.tags.any { it.key=="highway" && it.value !in setOf("proposed","construction") } -> OfflineBasemap.Kind.ROAD
                way.tags.any { it.key=="building" && it.value!="no" } -> OfflineBasemap.Kind.BUILDING
                else -> continue
            }
            for(line in way.latLongs) {
                if(line.size<2) continue
                count+=line.size
                if(count>OfflineMapReaderWire.MAX_POINTS || features.size>=OfflineMapReaderWire.MAX_FEATURES)
                    return ByteArray(0)
                val points=line.map { p ->
                    if (!p.latitude.isFinite() || !p.longitude.isFinite() ||
                        p.latitude !in -90.0..90.0 || p.longitude !in -180.0..180.0) return ByteArray(0)
                    NaverWalkingCourse.Point(p.latitude,p.longitude)
                }
                features.add(OfflineBasemap.Feature(kind,points))
            }
        }
        return if(features.isEmpty()) ByteArray(0) else OfflineMapReaderWire.encode(features)
    }
}
