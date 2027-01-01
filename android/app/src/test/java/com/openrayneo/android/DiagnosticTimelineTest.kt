// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Test
import org.junit.Assert.*

class DiagnosticTimelineTest {
    @Test fun gattTerminalStatusSurvivesStructuralTimelineFlood() {
        val t = DiagnosticTimeline()
        var at = 1L
        val high = listOf("link-lifecycle", "link-ingress", "link-peer", "link-phase",
            "link-presence", "native-gate", "hint-result", "voice-delivery",
            "recording-failure", "route-provider", "navigation-result")
        high.forEach { category -> repeat(40) { t.add(at++, category, "event=progress") } }
        val statuses = listOf(19, 147, 133, 8, 0, 62, 257) // illustrative, not inferred for missing device rows
        val expected = statuses.mapIndexed { index, status ->
            val detail = "g=${53 + 2 * index} spp=0 auth=false ready=false event=state status=$status newState=0"
            val stamp = at++
            t.add(stamp, "link-gatt", detail)
            t.add(at++, "link-lifecycle", "event=fail origin=gatt-state")
            "$stamp | link-gatt | $detail"
        }
        repeat(50) { t.add(at++, "link-gatt", "event=state status=0 newState=2") }
        t.add(at++, "link-gatt", "event=state status=error newState=0")
        t.add(at++, "link-gatt", "event=services status=0")
        assertEquals(400, t.entries().size)
        assertTrue(expected.all { it in t.entries() })
        assertFalse(t.entries().any { "event=state status=0 newState=2" in it })
        assertFalse(t.entries().any { "status=error" in it })
        assertTrue(t.droppedByCategory().getValue("link-gatt") >= 52)
    }

    @Test fun gattTerminalStatusSurvivesItsOwnCategoryLimit() {
        val t = DiagnosticTimeline(limit = 12, categoryLimit = 3)
        t.add(1, "link-gatt", "event=state status=0 newState=0")
        t.add(2, "link-gatt", "event=state status=147 newState=0")
        repeat(6) { t.add(3L + it, "link-gatt", "event=state status=0 newState=2") }
        assertEquals(listOf(
            "1 | link-gatt | event=state status=0 newState=0",
            "2 | link-gatt | event=state status=147 newState=0",
            "8 | link-gatt | event=state status=0 newState=2"), t.entries())
        assertEquals(5, t.droppedByCategory().getValue("link-gatt"))
    }

    @Test fun labelledTrialRetainsGattFailureStatusUnderStructuralFlood() {
        val trial = LinkTrialJournal()
        trial.begin("own-only", 1, "test")
        val scope = "serviceEpoch=1 g=53 spp=0 auth=false ready=false"
        repeat(180) { trial.add(2L + it, "link-lifecycle", "event=progress", scope, false) }
        trial.add(200, "link-gatt", "event=state status=147 newState=0", scope, false)
        trial.add(201, "link-gatt", "event=state status=0 newState=0", scope, false)
        trial.add(202, "link-gatt", "event=state status=0 newState=2", scope, false)
        trial.end(203)
        val report = trial.export()
        assertTrue("event=state status=147 newState=0" in report)
        assertTrue("event=state status=0 newState=0" in report)
        assertFalse("event=state status=0 newState=2" in report)
        assertTrue("omitted=3" in report)
    }

    @Test fun newerNativeCaptureBoundariesSurviveOlderNavigationAndStructuralFlood() {
        val t = DiagnosticTimeline(limit = 48, categoryLimit = 10)
        repeat(6) { t.add(it.toLong(), "navigation-start-wire", "startup settled; write and peer ready confirmed") }
        repeat(6) { t.add(6L + it, "link-peer", "event=progress") }
        val boundaries = listOf(
            "wire-0x13" to "rx=SPP type=1 mode=0 version=1 code=1",
            "native-menu-13" to "세션 시작",
            "display-wire" to "write 0x13 type=2 success=true",
            "display-wire" to "first matching audio packet source=SPP bytes=240",
            "audio" to "phase=RECEIVING firstPacket=true firstPCM=true",
            "caption" to "active=true partial=true final=true asrStarted=true media=IDLE mediaSamples=0",
            "wire-0x13" to "rx=SPP type=3 mode=0 version=1 reason_code=1",
            "wire-0x17" to "rx=SPP type=1 mode=0 version=1 code=1",
            "native-menu-17" to "세션 시작",
            "native-recorder-start" to "stage=response-write result=success admission=true",
            "recording" to "running=true firstFinalMs=350",
            "caption-session" to "epoch=1 end=peer-closed samples=10"
        )
        boundaries.forEachIndexed { index, (category, detail) -> t.add(20L + index, category, detail) }
        val flood = listOf("link-lifecycle", "link-peer", "navigation-reply", "navigation-schema", "navigation-wire")
        flood.forEachIndexed { n, category -> repeat(20) { t.add(100L + n * 20 + it, category, "event=progress") } }
        assertEquals(48, t.entries().size)
        boundaries.forEachIndexed { index, (category, detail) ->
            assertTrue(t.entries().contains("${20L + index} | $category | $detail"))
        }
        assertTrue(t.droppedTotal() > 0)
    }
    @Test fun retainedWindowCannotBeEntirelyNonStateEventsAfterCurrentSamples() {
        val t = DiagnosticTimeline()
        val lanes = NexusTimeline.Lane.entries.filter { it != NexusTimeline.Lane.MEDIA_END }.map { it.category }
        var at = 1L
        // Fill the original journal with structural events. A state sample
        // arriving after this flood previously evicted itself immediately.
        val high = listOf("link-lifecycle", "link-ingress", "link-peer", "link-phase",
            "link-presence", "native-gate", "hint-result", "voice-delivery",
            "recording-failure", "route-provider", "navigation-result",
            "navigation-handoff", "navigation-wire", "navigation-reply", "navigation-schema")
        high.forEach { category -> repeat(40) { t.add(at++, category, "progress $it") } }
        val expected = mutableListOf<String>()
        for (lane in lanes) {
            repeat(3) { sample ->
                val stamp = at++
                val detail = "sample=$sample"
                t.add(stamp, lane, detail, snapshot = true)
                if (sample > 0) expected.add("$stamp | $lane | $detail")
            }
        }
        high.forEach { category -> repeat(40) { t.add(at++, category, "later $it") } }
        assertEquals(400, t.entries().size)
        assertTrue(expected.all { it in t.entries() })
        assertTrue(t.droppedTotal() > 0)
        assertEquals(lanes.size * 2, expected.size)
    }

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
    @Test fun navigationAndVoiceTerminalEvidenceSurvivesSameCategoryProgress() {
        val t = DiagnosticTimeline(limit = 12, categoryLimit = 3)
        t.add(1, "wire-0x20", "rx=SPP type=2 mode=0 version=1 code=0")
        t.add(2, "wire-0x20", "rx=SPP type=4 mode=0 version=1 ")
        t.add(3, "wire-0x20", "rx=SPP type=3 mode=0 version=1 reason_code=1")
        t.add(4, "voice-wire", "rx 0x0d type=8 rc=1")
        repeat(20) {
            t.add(5L + it * 2, "wire-0x20", "rx=SPP type=54 mode=0 version=1 code=$it")
            t.add(6L + it * 2, "voice-wire", "write 0xd type=5 success=true tick=$it")
        }
        val rows = t.entries()
        assertTrue(rows.contains("1 | wire-0x20 | rx=SPP type=2 mode=0 version=1 code=0"))
        assertTrue(rows.any { "type=4 " in it && "wire-0x20" in it })
        assertTrue(rows.any { "type=3 " in it && "reason_code=1" in it })
        assertTrue(rows.any { "rx 0x0d type=8 " in it })
        assertEquals(20, t.droppedByCategory().getValue("wire-0x20"))
        assertEquals(18, t.droppedByCategory().getValue("voice-wire"))
        assertEquals(6, rows.size)
    }

    @Test fun closeAndWakeEvidenceSurvivesUnrelatedStructuralFlood() {
        val t = DiagnosticTimeline(limit = 5, categoryLimit = 3)
        t.add(1, "navigation-start-wire", "startup settled; write and peer ready confirmed")
        t.add(2, "navigation-action", "close pending; written=true peerEnded=false")
        t.add(3, "native-gate", "wake=1 state=deferred outcome=none reason=page-in-use age=0ms")
        t.add(4, "native-gate", "wake=1 state=closed outcome=expired reason=waited-too-long age=4000ms")
        t.add(5, "voice-wire", "rx 0x0d type=8 rc=1")
        repeat(20) { t.add(6L + it, "link-peer", "progress $it") }
        assertEquals(5, t.entries().size)
        assertTrue(t.entries().any { "close pending;" in it })
        assertTrue(t.entries().any { "state=deferred" in it })
        assertTrue(t.entries().any { "state=closed" in it })
        assertTrue(t.entries().any { "type=8 " in it })
        assertTrue(t.entries().any { "startup settled;" in it })
        assertEquals(20, t.droppedByCategory().getValue("link-peer"))
    }

    @Test fun labelledTrialRetainsNavigationAndVoiceBoundariesUnderProgressFlood() {
        val trial = LinkTrialJournal()
        val scope = "serviceEpoch=1 g=1 spp=1 phase=FULL"
        trial.begin("standalone", 1, scope)
        repeat(65) { trial.add(2L + it, "wire-0x20", "rx=SPP type=54 tick=$it", scope, false) }
        trial.add(70, "wire-0x20", "rx=SPP type=10 nonterminal", scope, false)
        trial.add(71, "voice-wire", "rx 0x0d type=80 nonterminal", scope, false)
        assertTrue(trial.add(72, "navigation-start-wire", "startup settled; write and peer ready confirmed", scope, false))
        assertTrue(trial.add(73, "navigation-action", "close pending; written=true peerEnded=false", scope, false))
        assertTrue(trial.add(74, "navigation-action", "late correlated native END after close timeout", scope, false))
        trial.add(75, "wire-0x20", "rx=SPP type=4", scope, false)
        trial.add(76, "voice-wire", "rx 0x0d type=8 rc=1", scope, false)
        repeat(250) { trial.add(77L + it, "wire-0x20", "rx=SPP type=54 tick=${65 + it}", scope, false) }
        val report = trial.export()
        assertTrue(report.contains("startup settled; write and peer ready confirmed"))
        assertTrue(report.contains("close pending; written=true peerEnded=false"))
        assertTrue(report.contains("late correlated native END after close timeout"))
        assertTrue(report.contains("rx=SPP type=4\n"))
        assertTrue(report.contains("rx 0x0d type=8 rc=1"))
        assertFalse(report.contains("type=10 nonterminal"))
        assertFalse(report.contains("type=80 nonterminal"))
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
    @Test fun incidentJournalRetainsObservationsOutsideRawWindowAndRestores() {
        val timeline = DiagnosticTimeline(limit = 2, categoryLimit = 2)
        val journal = DiagnosticIncidentJournal()
        fun event(at: Long, category: String, detail: String, build: Int) {
            if (timeline.add(at, category, detail)) journal.observe(at, category, detail, build)
        }
        event(1, "link-spp", "g=1 event=failure origin=private-provider-text", 100)
        repeat(5) { event((it + 2).toLong(), "link-spp", "event=connect-success", 100) }
        assertFalse(timeline.entries().any { "event=failure" in it })
        event(9, "link-spp", "event=failure origin=another-private-text", 101)
        val restored = DiagnosticIncidentJournal(journal.json())
        val report = restored.export()
        val view = checkNotNull(DiagnosticIncidentJournal.readReport(report))
        assertEquals(1L, view.since)
        assertFalse(view.priorLoss)
        assertEquals(listOf(DiagnosticIncidentCount(DiagnosticIncidentKind.SPP_FAILURE, 1, 9, 2, 100, 101)), view.rows)
        assertFalse(report.contains("private"))
        assertFalse(report.contains("connect-success"))
        assertNull(DiagnosticIncidentJournal.readReport(report.substringBefore(DiagnosticIncidentJournal.END)))
        assertTrue(checkNotNull(DiagnosticIncidentJournal.readReport(DiagnosticIncidentJournal("invalid").export())).priorLoss)
        restored.clear()
        assertTrue(checkNotNull(DiagnosticIncidentJournal.readReport(restored.export())).rows.isEmpty())
    }

    @Test fun incidentClassificationUsesProducerVocabularyAndDoesNotTreatNormalStopsAsFailures() {
        val j = DiagnosticIncidentJournal()
        j.observe(1, "caption-session", "epoch=1 end=user-stop samples=200", 1)
        j.observe(2, "caption-session", "epoch=2 end=peer-closed samples=200", 1)
        j.observe(3, "display-wire", "write 0x13 type=2 superseded", 1)
        j.observe(4, "hint-result", "success=true nonempty=false", 1)
        j.observe(5, "route-provider", "request=kakao", 1)
        j.observe(6, "caption-session", "epoch=6 end=supply-stalled samples=200", 1)
        j.observe(7, "display-wire", "write 0x13 type=2 success=false", 1)
        j.observe(8, "native-gate", "protocol=0x13 blockedAt=parse", 1)
        j.observe(9, "ai-tool", "failure=PrivateExceptionType", 1)
        val view = checkNotNull(DiagnosticIncidentJournal.readReport(j.export()))
        assertEquals(setOf(DiagnosticIncidentKind.CAPTURE_STALLED, DiagnosticIncidentKind.HUD_WRITE_FAILED,
            DiagnosticIncidentKind.CAPTION_GATE, DiagnosticIncidentKind.AI_TOOL_EXCEPTION), view.rows.map { it.kind }.toSet())
        assertFalse(j.export().contains("PrivateExceptionType"))
    }

    @Test fun snapshotCountsAbnormalStateEntriesInsteadOfRepeatedChangingCounters() {
        val j = DiagnosticIncidentJournal()
        j.observe(1, "audio", "phase=STALLED dropped=false dropCount=0", 1, true)
        j.observe(2, "audio", "phase=STALLED dropped=true dropCount=1", 1, true)
        j.observe(3, "audio", "phase=STALLED dropped=true dropCount=2", 1, true)
        j.observe(4, "audio", "phase=unknown", 1, true)
        j.observe(5, "audio", "phase=STALLED dropped=true dropCount=3", 1, true)
        j.observe(6, "audio", "phase=RECEIVING dropped=true dropCount=3", 1, true)
        j.observe(7, "audio", "phase=STALLED dropped=true dropCount=4", 1, true)
        j.observe(8, "caption", "active=true retries=1", 1, true)
        j.observe(9, "caption", "active=true retries=2", 1, true)
        j.observe(10, "caption", "active=false retries=2", 1, true)
        val view = checkNotNull(DiagnosticIncidentJournal.readReport(j.export()))
        val rows = view.rows.associateBy { it.kind }
        assertEquals(2L, rows.getValue(DiagnosticIncidentKind.PCM_STALL_STATE).count)
        assertEquals(1L, rows.getValue(DiagnosticIncidentKind.AUDIO_DROP_STATE).count)
        assertEquals(1L, rows.getValue(DiagnosticIncidentKind.CAPTION_RETRY_STATE).count)
        assertTrue(view.block.contains("countMode=state-entry"))
    }
    @Test fun realReadbackStatesSeparateRepeatedFailureFromNewObservation() {
        val j = DiagnosticIncidentJournal()
        j.observe(1, "connection", "readback=FAILED", 1, true)
        j.observe(2, "connection", "readback=FAILED foreground=true", 1, true)
        j.observe(3, "connection", "readback=PENDING", 1, true)
        j.observe(4, "connection", "readback=FAILED", 1, true)
        j.observe(5, "connection", "readback=STATUS_ONLY", 1, true)
        j.observe(6, "connection", "readback=FAILED", 1, true)
        val rows = checkNotNull(DiagnosticIncidentJournal.readReport(j.export())).rows
        assertEquals(3L, rows.single().count)
        assertEquals(DiagnosticIncidentKind.READBACK_FAILED_STATE, rows.single().kind)
    }

    @Test fun agentFailureUsesSafeCategoryAndDoesNotCallCancellationProviderFailure() {
        val j = DiagnosticIncidentJournal()
        j.observe(1, "agent-request", "createdAt=1 direct-failure=http-429 class=PrivateClass", 1)
        j.observe(2, "agent-request", "createdAt=2 direct-failure=expired-or-cancelled class=PrivateClass", 1)
        j.observe(3, "agent-request", "createdAt=3 kind=ask state=unknown direct=false delivered=false", 1)
        j.observe(4, "agent-request", "outbox-delivery-save-failed", 1)
        val view = checkNotNull(DiagnosticIncidentJournal.readReport(j.export()))
        assertEquals(setOf(DiagnosticIncidentKind.AI_RATE_LIMIT, DiagnosticIncidentKind.AI_OUTCOME_UNKNOWN,
            DiagnosticIncidentKind.AI_OUTBOX_SAVE_FAILED), view.rows.map { it.kind }.toSet())
        assertFalse(view.block.contains("PrivateClass"))
    }

    @Test fun endpointAndTransferStatesAreIndependentAndIgnoreMalformedSnapshots() {
        val j = DiagnosticIncidentJournal()
        j.observe(1, "record-sync", "failure=LAN_BIND_FAILED exchangeFailed=true audioFailed=false", 1, true)
        j.observe(2, "record-sync", "failure=LAN_BIND_FAILED exchangeFailed=true audioFailed=true", 1, true)
        j.observe(3, "record-sync", "failure=NONE exchangeFailed=unknown audioFailed=false", 1, true)
        j.observe(4, "record-sync", "failure=LAN_BIND_FAILED exchangeFailed=true audioFailed=true", 1, true)
        j.observe(5, "record-sync", "failure=NONE exchangeFailed=false audioFailed=true", 1, true)
        j.observe(6, "record-sync", "failure=NONE exchangeFailed=true audioFailed=true", 1, true)
        j.observe(7, "agent-endpoint", "failure=LISTENER_FAILED", 1, true)
        j.observe(8, "record-migration", "previewFailed=false transferFailed=true", 1, true)
        val rows = checkNotNull(DiagnosticIncidentJournal.readReport(j.export())).rows.associateBy { it.kind }
        assertEquals(5, rows.size)
        assertEquals(1L, rows.getValue(DiagnosticIncidentKind.SYNC_LAN_BIND_FAILED_STATE).count)
        assertEquals(2L, rows.getValue(DiagnosticIncidentKind.SYNC_EXCHANGE_FAILED_STATE).count)
        assertEquals(1L, rows.getValue(DiagnosticIncidentKind.SYNC_AUDIO_FAILED_STATE).count)
        assertEquals(1L, rows.getValue(DiagnosticIncidentKind.AGENT_LISTENER_FAILED_STATE).count)
        assertEquals(1L, rows.getValue(DiagnosticIncidentKind.MIGRATION_TRANSFER_FAILED_STATE).count)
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
