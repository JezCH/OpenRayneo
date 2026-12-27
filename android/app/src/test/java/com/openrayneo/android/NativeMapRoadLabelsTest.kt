// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class NativeMapRoadLabelsTest {
    private fun p(x: Number,y: Number) = NativeMapScale.Point(x.toFloat(),y.toFloat())
    private fun glyph(s: String) = NativeMapRoadLabels.Glyph(-1f,-9f,s.length*10f,2f)
    private val name = "양화로"
    private val straight = listOf(p(12,45),p(172,45))
    private fun place(route: List<NativeMapScale.Point>, names: List<String>,
                      reserved: List<NativeMapScale.Box> = emptyList(), width: Int = 184,
                      height: Int = 90, maximum: Int = 1) =
        NativeMapRoadLabels.place(route,names,width,height,reserved,maximum,::glyph)

    @Test fun providerAndGeometryAreAuthoritative() {
        assertTrue(NativeMapRoadLabels.namesFor("kakao",2,listOf(name)).isEmpty())
        assertTrue(NativeMapRoadLabels.namesFor("gpx",2,listOf(name)).isEmpty())
        assertEquals(listOf(name,""),NativeMapRoadLabels.namesFor("tmap",3,listOf(name,"")))
        assertTrue(NativeMapRoadLabels.namesFor("tmap",3,listOf(name)).isEmpty())
        assertEquals(listOf(""),NativeMapRoadLabels.namesFor("tmap",2,listOf("\u202e$name")))
        val result = place(straight,listOf(name)).single()
        assertEquals(name,result.text)
        assertEquals(0,result.segment)
        assertEquals(p(92,45),result.anchor)
        assertFalse(NativeMapScale.crosses(straight[0],straight[1],result.box.expanded(3f)))
    }

    @Test fun reservedMarkerAndRulerWinBeforeRoadText() {
        val one = place(straight,listOf(name)).single()
        val alternate = place(straight,listOf(name),listOf(one.box)).single()
        assertFalse(alternate.box.overlaps(one.box))
        assertTrue(place(straight,listOf(name),listOf(one.box,alternate.box)).isEmpty())
    }

    @Test fun neverInventsOrClampsNames() {
        for (bad in listOf("","\u202e$name","\u0000$name",name.repeat(25)))
            assertTrue(place(straight,listOf(bad)).isEmpty())
        assertTrue(place(straight,listOf(name,name)).isEmpty())
        assertTrue(place(listOf(p(-90,45),p(-20,45)),listOf(name)).isEmpty())
        assertEquals(p(92,45),place(listOf(p(-90,45),p(300,45)),listOf(name)).single().anchor)
        assertTrue(place(listOf(p(0,0),p(Float.NaN,1)),listOf(name)).isEmpty())
    }

    @Test fun overlappingUnknownOrConflictingRoadsAreNotLabeled() {
        val overlap = listOf(p(12,45),p(172,45),p(12,45))
        assertTrue(place(overlap,listOf(name,"다른길")).isEmpty())
        assertTrue(place(overlap,listOf(name,"")).isEmpty())
        val repeated = (0..1100).map { p(50+it%2,45) }
        assertTrue(place(repeated,List(1100){name}).isEmpty())
    }

    @Test fun deduplicatesNamesAndBoundsCount() {
        val multi = listOf(p(20,30),p(220,30),p(220,100),p(20,100),p(20,180),p(220,180))
        val names = listOf(name,"",name,"","소공로")
        val labels = place(multi,names,width=540,height=220,maximum=3)
        assertEquals(setOf(name,"소공로"),labels.map { it.text }.toSet())
        assertEquals(2,labels.size)
        assertEquals(1,place(multi,names,width=540,height=220,maximum=1).size)
    }

    @Test fun rotatedViewportKeepsWholeTextAndActualRoadAssociation() {
        var placed = 0
        for (w in listOf(184,540)) for (h in listOf(90,220)) for (angle in 0 until 360 step 3) {
            val rad = Math.toRadians(angle.toDouble())
            val dx = cos(rad)*minOf(w,h)*0.8
            val dy = sin(rad)*minOf(w,h)*0.8
            val pts = listOf(p(w/2.0-dx,h/2.0-dy),p(w/2.0+dx,h/2.0+dy))
            val reserved = listOf(NativeMapScale.Box(w-26f,0f,w.toFloat(),31f),
                NativeMapScale.Box(0f,h-12f,64f,h.toFloat()))
            val found = place(pts,listOf(name),reserved,w,h)
            assertTrue(found.size <= 1)
            for (l in found) {
                placed++
                assertTrue(l.text == name && l.segment == 0)
                assertTrue(l.box.left >= 2f && l.box.top >= 2f &&
                    l.box.right <= w-2f && l.box.bottom <= h-2f)
                assertTrue(reserved.none { it.overlaps(l.box) })
                assertFalse(NativeMapScale.crosses(pts[0],pts[1],l.box.expanded(3f)))
                assertTrue(abs((l.anchor.x-pts[0].x)*(pts[1].y-pts[0].y)-
                    (l.anchor.y-pts[0].y)*(pts[1].x-pts[0].x)) < 0.05f)
            }
        }
        assertTrue(placed > 300)
    }
}
