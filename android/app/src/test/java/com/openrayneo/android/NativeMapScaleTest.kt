// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class NativeMapScaleTest {
    private fun point(x: Float,y: Float) = NativeMapScale.Point(x,y)
    private fun projection(latitude: Double = 37.5, rotation: Float = 0f,
                           scale: Double = 111195.0*0.8,
                           routeLatitude: Double = latitude) =
        NativeMapScale.Projection(92f,60f,latitude,cos(Math.toRadians(routeLatitude)),scale,rotation)
    private val path = listOf(point(92f,10f),point(92f,86f))

    @Test fun localRulerMeasuresActualScreenDirection() {
        for (bearing in listOf(0f,30f,90f,180f,270f,359f)) {
            val p = projection(rotation=bearing)
            assertEquals(50.0,checkNotNull(p.groundMeters(20f,40f,40f)),0.1)
        }
        // East-west distance changes when the route projection was centered
        // at a different latitude; a north-south ruler does not.
        assertEquals(50.0,checkNotNull(projection(60.0,90f,routeLatitude=0.0).groundMeters(20f,40f,40f)),0.1)
        assertEquals(25.0,checkNotNull(projection(60.0,0f,routeLatitude=0.0).groundMeters(20f,40f,40f)),0.1)
    }

    @Test fun choosesReadableRoundDistanceAndRespectsActualScale() {
        val p = projection()
        val bar = checkNotNull(NativeMapScale.place(184,90,8f,p,path,emptyList()) { it.length*4f })
        assertEquals(50,bar.meters)
        assertEquals("~50m",bar.label)
        assertEquals(40f,bar.pixels,0.1f)
        assertEquals(50.0,checkNotNull(p.groundMeters(bar.x,bar.y,bar.pixels)),0.1)
        val overview = NativeMapScale.Projection(270f,110f,37.5,cos(Math.toRadians(37.5)),11119.5,0f)
        val big = checkNotNull(NativeMapScale.place(540,220,10f,overview,path,emptyList()) { it.length*5f })
        assertEquals(500,big.meters)
        assertEquals(50f,big.pixels,0.1f)
    }

    @Test fun reservedContentAndRealRouteAlwaysWin() {
        val p = projection()
        val first = checkNotNull(NativeMapScale.place(184,90,8f,p,path,emptyList()) { it.length*4f })
        val other = checkNotNull(NativeMapScale.place(184,90,8f,p,path,listOf(first.box)) { it.length*4f })
        assertFalse(other.box.overlaps(first.box))
        val occupied = NativeMapScale.Box(0f,0f,184f,90f)
        assertNull(NativeMapScale.place(184,90,8f,p,path,listOf(occupied)) { it.length*4f })
        val everywhere = listOf(point(0f,10f),point(184f,10f),point(184f,75f),point(0f,75f))
        assertNull(NativeMapScale.place(184,90,8f,p,everywhere,emptyList()) { it.length*4f })
    }

    @Test fun clippingRejectsRealCrossingsNotJustBoundingBoxes() {
        val b = NativeMapScale.Box(10f,10f,20f,20f)
        assertTrue(NativeMapScale.crosses(point(0f,15f),point(30f,15f),b))
        assertTrue(NativeMapScale.crosses(point(15f,0f),point(15f,30f),b))
        assertTrue(NativeMapScale.crosses(point(0f,0f),point(10f,10f),b))
        assertFalse(NativeMapScale.crosses(point(0f,25f),point(25f,0f),NativeMapScale.Box(15f,15f,20f,20f)))
        assertFalse(NativeMapScale.crosses(point(1f,1f),point(1f,1f),b))
    }

    @Test fun omitsInvalidOrUnreadableRulers() {
        assertNull(projection(89.0).groundMeters(20f,40f,40f))
        assertNull(projection(scale=1.0).groundMeters(20f,40f,40f))
        assertNull(projection(scale=Double.NaN).groundMeters(20f,40f,40f))
        assertNull(NativeMapScale.place(184,90,8f,projection(),path,emptyList()) { 400f })
    }
}
