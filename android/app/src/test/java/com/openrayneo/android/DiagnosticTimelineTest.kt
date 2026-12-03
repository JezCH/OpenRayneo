// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Test
import org.junit.Assert.*

class DiagnosticTimelineTest {
    @Test fun boundedDeduplicatedStateAndOrderedEvents() {
        val t = DiagnosticTimeline(limit = 3)
        assertTrue(t.add(1, "audio", "WAITING", true))
        assertFalse(t.add(2, "audio", "WAITING", true))
        assertTrue(t.add(3, "audio", "RECEIVING", true))
        t.add(4, "navigation", "START")
        t.add(5, "navigation", "READY")
        assertEquals(listOf("3 | audio | RECEIVING", "4 | navigation | START", "5 | navigation | READY"), t.entries())
        t.clear()
        assertTrue(t.entries().isEmpty())
        assertTrue(t.add(6, "audio", "RECEIVING", true))
    }
    @Test fun noisyCaptionCannotEvictQuietNavigation() {
        val t = DiagnosticTimeline(limit = 8, categoryLimit = 3)
        t.add(0, "navigation", "START")
        repeat(20) { t.add((it + 1).toLong(), "caption", "frame $it") }
        assertEquals(4, t.entries().size)
        assertEquals("0 | navigation | START", t.entries().first())
        assertEquals(17, t.droppedByCategory().getValue("caption"))
    }
    @Test fun manyChattyCategoriesCannotEvictNavigationBoundary() {
        // The per-category bound alone does not protect a quiet boundary: several
        // chatty categories together exceed the total bound long after it was written.
        val t = DiagnosticTimeline()
        t.add(1, "navigation-result", "terminal ready waiting hud")
        val categories = listOf("caption", "display", "audio", "ai", "recording", "service",
            "firmware", "connection", "host-capability", "display-wire", "voice-wire", "request-wire")
        var at = 2L
        categories.forEach { category -> repeat(45) { t.add(at++, category, "value $it") } }
        assertEquals(400, t.entries().size)
        assertTrue(t.entries().contains("1 | navigation-result | terminal ready waiting hud"))
        assertTrue(t.droppedTotal() > 0)
        assertFalse(t.droppedByCategory().containsKey("navigation-result"))
        assertTrue(t.windowSummary().contains("retained=400"))
        assertTrue(t.windowSummary().contains("dropped=" + t.droppedTotal()))
        assertTrue(t.windowSummary().contains("may have been dropped"))
    }
    @Test fun totalBoundDropsTheOldestLeastInformativeRow() {
        val t = DiagnosticTimeline(limit = 3, categoryLimit = 10)
        t.add(1, "link-phase", "to=FULL")
        t.add(2, "display", "phase=READY written=true")
        t.add(3, "audio", "phase=RECEIVING")
        t.add(4, "caption", "frame 0")
        assertEquals(listOf("1 | link-phase | to=FULL", "3 | audio | phase=RECEIVING", "4 | caption | frame 0"), t.entries())
        assertEquals(mapOf("display" to 1), t.droppedByCategory())
    }
    @Test fun windowSummaryStatesACompleteWindow() {
        val t = DiagnosticTimeline()
        t.add(1, "navigation", "START")
        t.add(2, "caption", "frame 0")
        val summary = t.windowSummary()
        assertTrue(summary.startsWith("[Diagnostic window] limit=400 perCategory=40 retained=2 oldest=1 dropped=0"))
        assertTrue(summary.endsWith("not never emitted"))
    }
    @Test fun restoredWindowKeepsItsLossRecord() {
        val restored = DiagnosticTimeline(listOf("5 | caption | frame 0"), dropped = mapOf("caption" to 7, "display" to 0))
        assertEquals(7, restored.droppedTotal())
        assertEquals(mapOf("caption" to 7), restored.droppedByCategory())
        assertTrue(restored.windowSummary().contains("dropped=7 (caption=7)"))
    }
    @Test fun repeatedUnchangedStateIsNotCountedAsLoss() {
        val t = DiagnosticTimeline(limit = 4, categoryLimit = 4)
        assertTrue(t.add(1, "audio", "WAITING", true))
        assertFalse(t.add(2, "audio", "WAITING", true))
        assertEquals(0, t.droppedTotal())
    }
    @Test fun capabilityShapeDistinguishesObjectAndPairWithoutLeakingValues() {
        fun shape(json: String) = DiagnosticCapabilityShape.describe(json.toByteArray())
        val obj = shape("""{"type":2,"ret":"OK","capabilities":[{"app.navigation.main":"1.0.0.0"}]}""")
        assertTrue(obj.contains("objects=1 pairs=0"))
        assertTrue(obj.contains("navVersion=1.0.0.0"))
        val pair = shape("""{"type":3,"capabilities":[["app.navigation.main","1.0.0.0"]]}""")
        assertTrue(pair.contains("objects=0 pairs=1"))
        val bad = shape("""{"type":2,"ret":"private-value","capabilities":[{"app.navigation.main":"private-value"}]}""")
        assertTrue(bad.contains("navVersion=invalid"))
        assertFalse(bad.contains("private-value"))
        assertEquals("json-invalid", shape("not-json"))
    }
}
