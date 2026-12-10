// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Bounded IPC result only, never an arbitrary parcelable graph. The Binder
 * buffer is shared; 330004B is a ceiling, not a delivery guarantee. */
internal object OfflineMapReaderWire {
    const val MAX_FEATURES=2000
    const val MAX_POINTS=20000
    const val MAX_BYTES=4+MAX_FEATURES*5+MAX_POINTS*16

    fun encode(features: List<OfflineBasemap.Feature>): ByteArray {
        require(features.size in 1..MAX_FEATURES)
        var total=0L
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(features.size)
            for(feature in features) {
                require(feature.points.size in 2..MAX_POINTS)
                total+=feature.points.size
                require(total<=MAX_POINTS)
                out.writeByte(feature.kind.ordinal)
                out.writeInt(feature.points.size)
                for(p in feature.points) {
                    require(p.latitude.isFinite() && p.longitude.isFinite() &&
                        p.latitude in -90.0..90.0 && p.longitude in -180.0..180.0)
                    out.writeDouble(p.latitude); out.writeDouble(p.longitude)
                }
            }
        }
        return bytes.toByteArray().also { require(it.size<=MAX_BYTES) }
    }

    fun decode(bytes: ByteArray): List<OfflineBasemap.Feature> {
        require(bytes.size in 4..MAX_BYTES)
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val count=input.readInt()
            require(count in 1..MAX_FEATURES)
            var total=0L
            val features=ArrayList<OfflineBasemap.Feature>(count)
            repeat(count) {
                val kind=OfflineBasemap.Kind.values().getOrNull(input.readUnsignedByte())
                    ?: error("Invalid map feature")
                val points=input.readInt()
                require(points in 2..MAX_POINTS && points<=input.available()/16)
                total+=points
                require(total<=MAX_POINTS)
                val line=ArrayList<NaverWalkingCourse.Point>(points)
                repeat(points) {
                    val lat=input.readDouble(); val lon=input.readDouble()
                    require(lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0)
                    line.add(NaverWalkingCourse.Point(lat,lon))
                }
                features.add(OfflineBasemap.Feature(kind,line))
            }
            require(input.available()==0)
            features
        }
    }
}
