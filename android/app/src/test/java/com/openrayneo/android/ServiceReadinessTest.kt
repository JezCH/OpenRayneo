// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

/**
 * A01: one authenticated connection reports several independent facts (settings, recorder state,
 * general status, firmware version). Each surface must open its own gate on its own facts, and one
 * slow, missing or failed read must never hold the others back or read as readiness.
 */
class ServiceReadinessTest {
    private fun ledger(vararg reported: InitializationFact) = InitializationLedger().apply {
        beginAll()
        reported.forEach { settle(it, FactOutcome.REPORTED) }
    }

    @Test fun capabilityWritesDistinguishEmptyListFromUnsentAndDoNotOpenServices() {
        val ledger = InitializationLedger()
        val nav = mapOf("app.navigation.main" to "1.0.0.0")
        assertTrue(ledger.beginCapabilityGeneration(7))
        assertNull(ledger.capabilityEvidence().bleHostCapabilities)
        assertNull(ledger.capabilityEvidence().sppHostCapabilities)
        assertTrue(ledger.hostCapabilityWritten(7, ble = true, capabilities = emptyMap()))
        assertEquals(emptyMap<String, String>(), ledger.capabilityEvidence().bleHostCapabilities)
        assertNull(ledger.capabilityEvidence().sppHostCapabilities)
        assertTrue(ledger.hostCapabilityWritten(7, ble = false, capabilities = nav))
        assertEquals(nav, ledger.capabilityEvidence().sppHostCapabilities)
        assertFalse(ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).ready)
        assertFalse(ledger.readiness(ServiceSurface.EARLY_MENU_START).ready)
    }

    @Test fun notificationCannotStandInForReplyAndEarlyEvidenceSurvivesReadStart() {
        val ledger = InitializationLedger()
        ledger.beginCapabilityGeneration(7)
        val change = PeerCapabilityObservation(null, mapOf("small.navigation.main" to "1.0.0.2"), "BLE")
        assertFalse(ledger.observePeerCapability(7, 3, change))
        assertNull(ledger.capabilityEvidence().peerReply)
        ledger.beginAll()
        assertEquals(change, ledger.capabilityEvidence().peerChange)
        assertEquals(change.capabilities, ledger.capabilityEvidence().peerCapabilities)
        val reply = PeerCapabilityObservation("OK", mapOf("small.navigation.main" to "1.0.0.1"), "SPP")
        assertTrue(ledger.observePeerCapability(7, 2, reply))
        assertEquals(reply, ledger.capabilityEvidence().peerReply)
        assertEquals(change, ledger.capabilityEvidence().peerChange)
        assertTrue(ledger.capabilityEvidence().peerOrderingAmbiguous)
        assertNull(ledger.capabilityEvidence().peerCapabilities)
        assertEquals(reply, ledger.capabilityEvidence().latestPeer)
        val error = PeerCapabilityObservation("TEMP_UNAVAILABLE", emptyMap(), "SPP")
        assertTrue(ledger.observePeerCapability(7, 2, error))
        assertNull(ledger.capabilityEvidence().peerCapabilities)
        assertFalse(ledger.observePeerCapability(7, 3, PeerCapabilityObservation(null, emptyMap(), "BLE")))
        assertEquals(emptyMap<String, String>(), ledger.capabilityEvidence().peerCapabilities)
    }

    @Test fun crossTransportConflictIsUncertainInEitherArrivalOrderAndCanConverge() {
        val old = mapOf("small.aisubtitle.segment" to "1.0.0.0")
        val current = emptyMap<String, String>()
        val reply = PeerCapabilityObservation("OK", old, "SPP")
        val change = PeerCapabilityObservation(null, current, "BLE")
        for (replyFirst in listOf(true, false)) {
            val ledger = InitializationLedger()
            ledger.beginCapabilityGeneration(7)
            if (replyFirst) {
                ledger.observePeerCapability(7, 2, reply)
                ledger.observePeerCapability(7, 3, change)
            } else {
                ledger.observePeerCapability(7, 3, change)
                ledger.observePeerCapability(7, 2, reply)
            }
            assertTrue(ledger.capabilityEvidence().peerOrderingAmbiguous)
            assertNull(ledger.capabilityEvidence().peerCapabilities)
            assertEquals(reply, ledger.capabilityEvidence().peerReply)
            assertEquals(change, ledger.capabilityEvidence().peerChange)
            ledger.observePeerCapability(7, 2, PeerCapabilityObservation("OK", current, "SPP"))
            assertFalse(ledger.capabilityEvidence().peerOrderingAmbiguous)
            assertEquals(current, ledger.capabilityEvidence().peerCapabilities)
            ledger.beginCapabilityGeneration(8)
            assertFalse(ledger.capabilityEvidence().peerOrderingAmbiguous)
        }
    }

    @Test fun capabilityEvidenceCannotCarryIntoNewLink() {
        val ledger = InitializationLedger()
        val nav = mapOf("app.navigation.main" to "1.0.0.0")
        ledger.beginCapabilityGeneration(7)
        ledger.hostCapabilityWritten(7, ble = true, capabilities = emptyMap())
        ledger.hostCapabilityWritten(7, ble = false, capabilities = nav)
        ledger.observePeerCapability(7, 2, PeerCapabilityObservation("OK", nav, "BLE"))
        ledger.observePeerCapability(7, 3, PeerCapabilityObservation(null, nav, "SPP"))
        ledger.reset()
        assertEquals(LinkCapabilityEvidence(), ledger.capabilityEvidence())
        assertFalse(ledger.hostCapabilityWritten(7, ble = false, capabilities = nav))
        assertTrue(ledger.beginCapabilityGeneration(8))
        assertFalse(ledger.hostCapabilityWritten(7, ble = true, capabilities = nav))
        assertFalse(ledger.observePeerCapability(7, 2, PeerCapabilityObservation("OK", nav, "BLE")))
        assertFalse(ledger.beginCapabilityGeneration(7))
        assertEquals(LinkCapabilityEvidence(generation = 8), ledger.capabilityEvidence())
    }

    @Test fun firstAuthenticatedPreFullVersionsSurviveLaterRepliesAndNotifications() {
        val ledger = InitializationLedger()
        ledger.beginCapabilityGeneration(7)
        val versions = mutableMapOf("small.navigation.main" to "1.0.0.1")
        val earlyReply = PeerCapabilityObservation("OK", versions, "BLE")
        val earlyChange = PeerCapabilityObservation(null, mapOf("small.navigation.main" to "1.0.0.2"), "BLE")
        assertTrue(ledger.observePeerCapability(7, 2, earlyReply, preFull = true))
        assertFalse(ledger.observePeerCapability(7, 3, earlyChange, preFull = true))
        versions["small.navigation.main"] = "1.0.0.9"
        ledger.beginAll()
        val latestReply = PeerCapabilityObservation("OK", emptyMap(), "SPP")
        val latestChange = PeerCapabilityObservation(null, emptyMap(), "SPP")
        ledger.observePeerCapability(7, 2, latestReply)
        ledger.observePeerCapability(7, 3, latestChange)
        assertEquals(mapOf("small.navigation.main" to "1.0.0.1"), ledger.capabilityEvidence().firstPreFullReply?.capabilities)
        assertEquals(earlyChange, ledger.capabilityEvidence().firstPreFullChange)
        assertEquals(latestReply, ledger.capabilityEvidence().peerReply)
        assertEquals(latestChange, ledger.capabilityEvidence().peerChange)
        assertEquals(emptyMap<String, String>(), ledger.capabilityEvidence().peerCapabilities)
        ledger.observePeerCapability(7, 2, earlyChange, preFull = true)
        assertEquals("1.0.0.1", ledger.capabilityEvidence().firstPreFullReply?.capabilities?.get("small.navigation.main"))
        assertFalse(ledger.readiness(ServiceSurface.EARLY_MENU_START).ready)
        ledger.reset()
        assertEquals(LinkCapabilityEvidence(), ledger.capabilityEvidence())
    }

    @Test fun firstEvidenceCannotCrossGenerationOrBeInventedByNonEarlyFrames() {
        val ledger = InitializationLedger()
        ledger.beginCapabilityGeneration(7)
        val ble = PeerCapabilityObservation("OK", emptyMap(), "BLE")
        val spp = PeerCapabilityObservation(null, emptyMap(), "SPP")
        ledger.observePeerCapability(7, 2, ble)
        ledger.observePeerCapability(7, 3, spp, preFull = true)
        assertNull(ledger.capabilityEvidence().firstPreFullReply)
        assertNull(ledger.capabilityEvidence().firstPreFullChange)
        ledger.observePeerCapability(7, 2, ble, preFull = true)
        ledger.beginCapabilityGeneration(8)
        assertFalse(ledger.observePeerCapability(7, 2, ble, preFull = true))
        assertEquals(LinkCapabilityEvidence(generation = 8), ledger.capabilityEvidence())
    }

    @Test fun nothingIsReadyBeforeAReadSettles() {
        val ledger = InitializationLedger()
        assertFalse(ledger.readiness(ServiceSurface.EARLY_MENU_START).ready)
        assertFalse(ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).ready)
        assertFalse(ledger.readiness(ServiceSurface.DEVICE_SETUP).ready)
        // Unrequested is not the same as reported, and no reason may claim a fact.
        ServiceSurface.entries.forEach { surface ->
            assertEquals(ReadinessState.WAITING, ledger.readiness(surface).state)
        }
    }

    @Test fun aStartedReadIsInFlightNotSettled() {
        val ledger = InitializationLedger()
        ledger.beginAll()
        InitializationFact.ALL.forEach {
            assertEquals(FactOutcome.PENDING, ledger.outcome(it))
            assertFalse(ledger.isSettled(it))
        }
        assertEquals(ReadinessState.WAITING, ledger.readiness(ServiceSurface.EARLY_MENU_START).state)
    }

    @Test fun theMenuSurfaceOpensOnTheMicrophoneFactAlone() {
        // The failure this contract exists for: the microphone flag arrived with the first
        // settings reply, and the menu must not wait for status, recorder or firmware reads.
        val ledger = ledger(InitializationFact.MICROPHONE)
        assertTrue(ledger.readiness(ServiceSurface.EARLY_MENU_START).ready)
        assertFalse(ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).ready)
        assertFalse(ledger.readiness(ServiceSurface.DEVICE_SETUP).ready)
    }

    @Test fun partialSettingsDoNotRetireAnEarlyMenuWhileMicrophoneFallbackIsPending() {
        for (protocol in listOf(0x13, 0x17)) {
            val ledger = ledger(InitializationFact.SETTINGS, InitializationFact.RECORDER)
            val queue = EarlyNativeMenuQueue()
            val request = EarlyMenuRequest(protocol, "early", "BLE", 1L, 0L)
            queue.linkChanged(1L)
            queue.offer(request)
            assertTrue(ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).ready)
            assertFalse(ledger.isSettled(InitializationFact.MICROPHONE))
            assertEquals(ReadinessState.WAITING, ledger.readiness(ServiceSurface.EARLY_MENU_START).state)
            assertTrue(queue.step(EarlyMenuFacts(1L, true, true, null,
                ledger.isSettled(InitializationFact.MICROPHONE), false, 2_000L)) is EarlyMenuStep.Hold)
            assertNull(queue.refusalFor(request))
            ledger.settle(InitializationFact.MICROPHONE, FactOutcome.REPORTED)
            assertTrue(queue.step(EarlyMenuFacts(1L, true, true, true,
                ledger.isSettled(InitializationFact.MICROPHONE), false, 8_000L)) is EarlyMenuStep.Admit)
            assertTrue(queue.step(EarlyMenuFacts(1L, true, true, true, true, false, 8_001L)) is EarlyMenuStep.Idle)
        }
    }

    @Test fun completedMicrophoneReadWithoutAFlagStillRefuses() {
        val ledger = ledger(InitializationFact.SETTINGS)
        val queue = EarlyNativeMenuQueue()
        queue.linkChanged(1L)
        queue.offer(EarlyMenuRequest(0x13, "missing", "SPP", 1L, 0L))
        ledger.settle(InitializationFact.MICROPHONE, FactOutcome.ABSENT)
        val step = queue.step(EarlyMenuFacts(1L, true, true, null,
            ledger.isSettled(InitializationFact.MICROPHONE), false, 12_000L))
        assertEquals(EarlyMenuRefusal.MIC_UNREPORTED, (step as EarlyMenuStep.Refuse).reason)
    }

    @Test fun freshMenuAfterMissingMicrophoneCanWaitForOneExplicitRead() {
        for (failed in listOf(FactOutcome.ABSENT, FactOutcome.FAILED)) {
            val ledger = ledger(InitializationFact.SETTINGS)
            ledger.settle(InitializationFact.MICROPHONE, failed)
            val queue = EarlyNativeMenuQueue()
            queue.linkChanged(1L)
            val old = EarlyMenuRequest(0x13, "old", "SPP", 1L, 0L)
            queue.offer(old)
            assertTrue(queue.step(EarlyMenuFacts(1L, true, true, null, true, false, 1L)) is EarlyMenuStep.Refuse)
            assertEquals(EarlyMenuRefusal.MIC_UNREPORTED, queue.refusalFor(old))
            val fresh = old.copy(sid = "fresh", receivedAt = 2L)
            assertTrue(queue.offer(fresh) is EarlyMenuStep.Hold)
            assertTrue(ledger.retryMissing(InitializationFact.MICROPHONE))
            assertFalse(ledger.retryMissing(InitializationFact.MICROPHONE))
            assertFalse(ledger.readiness(ServiceSurface.EARLY_MENU_START).ready)
            assertTrue(queue.step(EarlyMenuFacts(1L, true, true, null,
                ledger.isSettled(InitializationFact.MICROPHONE), false, 3L)) is EarlyMenuStep.Hold)
            ledger.settle(InitializationFact.MICROPHONE, FactOutcome.REPORTED)
            assertFalse(ledger.retryMissing(InitializationFact.MICROPHONE))
            // A reported OFF is still an explicit denial, not a missing fact.
            assertEquals(EarlyMenuRefusal.MIC_DISABLED, (queue.step(EarlyMenuFacts(1L, true, true,
                false, true, false, 4L)) as EarlyMenuStep.Refuse).reason)
            assertEquals(EarlyMenuRefusal.MIC_UNREPORTED, queue.refusalFor(old))
        }
    }

    @Test fun navigationOpensOnSettingsAndRecorderWithoutStatusOrFirmware() {
        val ledger = ledger(InitializationFact.SETTINGS, InitializationFact.RECORDER)
        assertTrue(ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).ready)
        // The remaining optional reads are still in flight; they are still named as waiting.
        assertEquals(ReadinessState.WAITING, ledger.readiness(ServiceSurface.DEVICE_SETUP).state)
        assertEquals(listOf(InitializationFact.STATUS, InitializationFact.FIRMWARE),
            ledger.readiness(ServiceSurface.DEVICE_SETUP).waitingFor)
    }

    @Test fun aMissingFirmwareReplyDoesNotCloseNavigationOrTheMenu() {
        val ledger = ledger(InitializationFact.SETTINGS, InitializationFact.MICROPHONE, InitializationFact.RECORDER, InitializationFact.STATUS)
        ledger.settle(InitializationFact.FIRMWARE, FactOutcome.ABSENT)
        val setup = ledger.readiness(ServiceSurface.DEVICE_SETUP)
        assertEquals(ReadinessState.BLOCKED, setup.state)
        assertEquals(InitializationFact.FIRMWARE.missing, setup.reason)
        assertTrue(ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).ready)
        assertTrue(ledger.readiness(ServiceSurface.EARLY_MENU_START).ready)
    }

    @Test fun aMissingRecorderReportBlocksOnlyNavigation() {
        val ledger = ledger(InitializationFact.SETTINGS, InitializationFact.MICROPHONE, InitializationFact.STATUS, InitializationFact.FIRMWARE)
        ledger.settle(InitializationFact.RECORDER, FactOutcome.ABSENT)
        val navigation = ledger.readiness(ServiceSurface.NATIVE_NAVIGATION)
        assertEquals(ReadinessState.BLOCKED, navigation.state)
        assertEquals(InitializationFact.RECORDER.missing, navigation.reason)
        assertTrue(navigation.waitingFor.isEmpty())
        // A surface that never needed the recorder state is unaffected.
        assertTrue(ledger.readiness(ServiceSurface.EARLY_MENU_START).ready)
        assertTrue(ledger.readiness(ServiceSurface.DEVICE_SETUP).ready)
    }

    @Test fun aSettledSettingsAbsenceBlocksEverySurfaceThatNeedsIt() {
        val ledger = InitializationLedger().apply {
            beginAll()
            settle(InitializationFact.SETTINGS, FactOutcome.ABSENT)
            settle(InitializationFact.MICROPHONE, FactOutcome.ABSENT)
            settle(InitializationFact.RECORDER, FactOutcome.REPORTED)
        }
        assertEquals(InitializationFact.MICROPHONE.missing, ledger.readiness(ServiceSurface.EARLY_MENU_START).reason)
        assertEquals(InitializationFact.SETTINGS.missing, ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).reason)
        // Still in flight for the other facts, and still reported as such.
        assertEquals(listOf(InitializationFact.STATUS, InitializationFact.FIRMWARE),
            ledger.readiness(ServiceSurface.DEVICE_SETUP).waitingFor)
    }

    @Test fun aBlockedFactWinsOverAFactStillInFlight() {
        val ledger = InitializationLedger().apply {
            beginAll()
            settle(InitializationFact.SETTINGS, FactOutcome.FAILED)
        }
        val navigation = ledger.readiness(ServiceSurface.NATIVE_NAVIGATION)
        assertEquals(ReadinessState.BLOCKED, navigation.state)
        assertEquals(InitializationFact.SETTINGS.missing, navigation.reason)
        assertEquals(listOf(InitializationFact.RECORDER), navigation.waitingFor)
    }

    @Test fun aFactReportedBeforeTheReadIsNotDowngradedToInFlight() {
        // observeRecorder may report the recorder state before the initialization read asks.
        val ledger = InitializationLedger()
        ledger.settle(InitializationFact.RECORDER, FactOutcome.REPORTED)
        assertTrue(ledger.isSettled(InitializationFact.RECORDER))
        ledger.beginAll()
        assertEquals(FactOutcome.REPORTED, ledger.outcome(InitializationFact.RECORDER))
        ledger.settle(InitializationFact.SETTINGS, FactOutcome.REPORTED)
        assertTrue(ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).ready)
    }

    @Test fun anAbandonedReadIsSettledAsFailedNotSilentlyPending() {
        val ledger = InitializationLedger()
        ledger.beginAll()
        ledger.settle(InitializationFact.SETTINGS, FactOutcome.REPORTED)
        ledger.abandon()
        assertEquals(FactOutcome.REPORTED, ledger.outcome(InitializationFact.SETTINGS))
        assertEquals(FactOutcome.FAILED, ledger.outcome(InitializationFact.RECORDER))
        assertTrue(ledger.isSettled(InitializationFact.RECORDER))
        assertEquals(InitializationFact.RECORDER.missing, ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).reason)
    }

    @Test fun aNewConnectionStartsWithNoFacts() {
        val ledger = ledger(*InitializationFact.ALL.toTypedArray())
        assertTrue(ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).ready)
        ledger.reset()
        InitializationFact.ALL.forEach {
            assertEquals(FactOutcome.UNREQUESTED, ledger.outcome(it))
        }
        // Fail closed: the previous connection's facts never authorize this one.
        ServiceSurface.entries.forEach { assertEquals(ReadinessState.WAITING, ledger.readiness(it).state) }
    }

    @Test fun onlySettledOutcomesCanBeRecorded() {
        val ledger = InitializationLedger()
        listOf(FactOutcome.PENDING, FactOutcome.UNREQUESTED).forEach { outcome ->
            val failure = runCatching { ledger.settle(InitializationFact.SETTINGS, outcome) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        }
        assertEquals(FactOutcome.UNREQUESTED, ledger.outcome(InitializationFact.SETTINGS))
    }

    @Test fun eachSurfaceRequiresOnlyItsOwnMinimalFacts() {
        assertEquals(listOf(InitializationFact.MICROPHONE), ServiceSurface.required(ServiceSurface.EARLY_MENU_START))
        assertEquals(listOf(InitializationFact.SETTINGS, InitializationFact.RECORDER),
            ServiceSurface.required(ServiceSurface.NATIVE_NAVIGATION))
        assertEquals(listOf(InitializationFact.SETTINGS, InitializationFact.STATUS, InitializationFact.FIRMWARE),
            ServiceSurface.required(ServiceSurface.DEVICE_SETUP))
        // Every fact is required by at least one surface, so none is dead bookkeeping.
        val required = ServiceSurface.entries.flatMap { ServiceSurface.required(it) }.toSet()
        assertEquals(InitializationFact.ALL.toSet(), required)
    }

    @Test fun aWaitingReasonNamesTheFirstFactStillInFlight() {
        val ledger = InitializationLedger()
        ledger.beginAll()
        assertEquals(InitializationFact.MICROPHONE.awaiting, ledger.readiness(ServiceSurface.EARLY_MENU_START).reason)
        ledger.settle(InitializationFact.SETTINGS, FactOutcome.REPORTED)
        assertEquals(InitializationFact.RECORDER.awaiting, ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).reason)
    }

    @Test fun aReadyReasonDoesNotClaimUnreadFacts() {
        val ledger = ledger(InitializationFact.SETTINGS, InitializationFact.RECORDER)
        assertEquals(ServiceSurface.NATIVE_NAVIGATION.ready, ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).reason)
        // The recorder label is a fact only after a report.
        assertTrue(ledger.readiness(ServiceSurface.NATIVE_NAVIGATION).waitingFor.isEmpty())
    }

    @Test fun summaryNamesEveryFactOnce() {
        val ledger = InitializationLedger()
        ledger.settle(InitializationFact.SETTINGS, FactOutcome.REPORTED)
        ledger.begin(InitializationFact.RECORDER)
        ledger.settle(InitializationFact.FIRMWARE, FactOutcome.ABSENT)
        val summary = ledger.summary()
        val parts = summary.split(" · ")
        assertEquals(InitializationFact.ALL.size, parts.size)
        InitializationFact.ALL.forEachIndexed { index, fact ->
            assertTrue(summary, parts[index].startsWith(fact.title + "="))
        }
        assertTrue(summary, summary.contains("설정=확인"))
        assertTrue(summary, summary.contains("녹음 상태=대기"))
        assertTrue(summary, summary.contains("펌웨어=회신없음"))
        assertTrue(summary, summary.contains("상태=미요청"))
    }

    @Test fun readinessIsIdempotentAndDoesNotMutateTheLedger() {
        val ledger = InitializationLedger()
        ledger.settle(InitializationFact.MICROPHONE, FactOutcome.REPORTED)
        val first = ledger.readiness(ServiceSurface.EARLY_MENU_START)
        val second = ledger.readiness(ServiceSurface.EARLY_MENU_START)
        assertEquals(first, second)
        assertTrue(first.ready)
        // Reading a surface never starts or settles a read of its own.
        assertEquals(FactOutcome.UNREQUESTED, ledger.outcome(InitializationFact.RECORDER))
    }
}
