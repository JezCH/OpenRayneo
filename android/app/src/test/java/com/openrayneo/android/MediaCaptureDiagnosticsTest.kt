// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android
import org.junit.Test
import org.junit.Assert.*

class MediaCaptureDiagnosticsTest {
    private fun capturing(samples: Long, dropped: Long, firstPcmMs: Long?, heard: Boolean) =
        MediaCaptionState(phase = MediaCapturePhase.CAPTURING, id = "attempt-b", samples = samples,
            dropped = dropped, firstPcmMs = firstPcmMs, heardNonzero = heard)

    @Test fun closedAttemptReportsItsOwnCountersThenClearsThem() {
        val state = capturing(samples = 96_000, dropped = 0, firstPcmMs = 312, heard = true)
        val (summary, cleared) = MediaCaptureDiagnostics.close(state, 1_796_312_467_916, final = 3, reason = null)
        assertEquals("epoch=1796312467916 end=user-stop samples=96000 dropped=0 accepted=96000" +
            " firstPcmMs=312 heard=true final=3", summary)
        assertNull(cleared.id)
        assertEquals(0L, cleared.samples)
        assertEquals(0L, cleared.dropped)
        assertNull(cleared.firstPcmMs)
        assertFalse(cleared.heardNonzero)
        assertEquals(MediaCapturePhase.IDLE, cleared.phase)
        assertEquals("미디어 자막 종료", cleared.detail)
        assertTrue(cleared.options == state.options)
    }

    @Test fun peerInterruptedIsNotUserStopOrBackendFailure() {
        val state = capturing(96_000, 0, 312, true).copy(peerInterruptedReason = 3)
        val (line, closed) = MediaCaptureDiagnostics.close(state, 7L, 4, null)
        assertTrue(line, line.contains("end=peer-interrupted peerReason=3"))
        assertEquals(MediaCapturePhase.IDLE, closed.phase)
        assertEquals(3, closed.peerInterruptedReason)
        assertTrue(closed.detail.contains("원인 미확인"))
        assertNull(closed.id)
        val (failure, errored) = MediaCaptureDiagnostics.close(state, 7L, 4, "내부 재생음 읽기 오류 (-3)")
        assertTrue(failure, failure.contains("end=error peerReason=3"))
        assertEquals(MediaCapturePhase.ERROR, errored.phase)
        assertNull(errored.peerInterruptedReason)
        assertEquals("내부 재생음 읽기 오류 (-3)", errored.detail)
    }
    @Test fun revokedBeforeFirstPcmAndStartTimeoutAreDistinguishable() {
        // Same counters for both cases: the end category is the only difference, so it
        // must be part of the row rather than implied by a silence of evidence.
        val revoked = MediaCaptureDiagnostics.close(capturing(0, 0, null, false), 1L, 0, "시스템에서 미디어 캡처를 종료했습니다. 다시 승인해야 합니다.").first
        val timeout = MediaCaptureDiagnostics.close(capturing(0, 0, null, false), 2L, 0,
            "15초 동안 내부 재생음 PCM을 받지 못했습니다. 캡처 승인·재생 앱·기기 호환성을 확인하세요.").first
        assertTrue(revoked, revoked.contains("end=system-revoke samples=0 dropped=0 accepted=0 firstPcmMs=-1 heard=false final=0"))
        assertTrue(timeout, timeout.contains("end=start-timeout"))
        assertNotEquals(revoked.substringAfter("end=").substringBefore(' '), timeout.substringAfter("end=").substringBefore(' '))
    }

    @Test fun pcmArrivedButAsrTookNoneIsVisibleInTheSameRow() {
        // WEAR-CHECK-01 B: the attempt's own row must show received > 0 and accepted = 0.
        val (summary, _) = MediaCaptureDiagnostics.close(capturing(48_000, 48_000, 120, true), 9L, 0,
            "15초 동안 내부 재생음 PCM 공급 중단 · 재생/캡처 연결 확인 후 다시 시작하세요.")
        assertTrue(summary, summary.contains("end=supply-stalled"))
        assertTrue(summary, summary.contains("samples=48000 dropped=48000 accepted=0 firstPcmMs=120 heard=true"))
    }

    @Test fun staleSuccessCannotReadAsTheNextAttempt() {
        // WEAR-CHECK-01 C: a successful attempt, then a new attempt that receives nothing.
        val (first, closed) = MediaCaptureDiagnostics.close(capturing(96_000, 0, 200, true), 100L, 4, null)
        assertTrue(first, first.contains("accepted=96000") && first.contains("final=4"))
        // The attempt that opens next owns a fresh ASR final count (reset when it opens),
        // so its snapshot starts from zero even though the service still holds the old total.
        val next = MediaCaptionState(phase = MediaCapturePhase.STARTING, id = "attempt-c")
        assertEquals("media=STARTING mediaSamples=0 mediaDropped=0 mediaAccepted=0 mediaFirstPcmMs=-1" +
            " mediaHeard=false mediaFinal=0", MediaCaptureDiagnostics.caption(next, final = 0))
        assertTrue(MediaCaptureDiagnostics.caption(closed, 4), MediaCaptureDiagnostics.caption(closed, 4).contains("mediaFirstPcmMs=-1"))
        assertTrue(MediaCaptureDiagnostics.caption(closed, 4).contains("mediaSamples=0"))
        // ...but the new attempt's own row still starts from zero.
        val (second, _) = MediaCaptureDiagnostics.close(capturing(0, 0, null, false), 200L, 0, "시스템에서 미디어 캡처를 종료했습니다.")
        assertTrue(second, second.contains("samples=0 dropped=0 accepted=0"))
    }

    @Test fun noOpenAttemptReportsNoFinalCount() {
        val idle = MediaCaptionState(phase = MediaCapturePhase.ERROR, id = null, detail = "종료")
        assertEquals("media=ERROR mediaSamples=0 mediaDropped=0 mediaAccepted=0 mediaFirstPcmMs=-1" +
            " mediaHeard=false mediaFinal=-1", MediaCaptureDiagnostics.caption(idle, final = 7))
        // A closed attempt must not be able to claim the previous ASR finals even when
        // some path cleared the id without touching the counters.
        val residue = MediaCaptionState(phase = MediaCapturePhase.ERROR, id = null, samples = 96_000,
            dropped = 0, firstPcmMs = 100, heardNonzero = true)
        val line = MediaCaptureDiagnostics.caption(residue, final = 4)
        assertTrue(line, line.contains("mediaSamples=0") && line.contains("mediaFinal=-1"))
    }

    @Test fun openAttemptReportsLiveCounters() {
        val line = MediaCaptureDiagnostics.caption(capturing(32_000, 1_600, 88, true), final = 2)
        assertEquals("media=CAPTURING mediaSamples=32000 mediaDropped=1600 mediaAccepted=30400" +
            " mediaFirstPcmMs=88 mediaHeard=true mediaFinal=2", line)
    }

    @Test fun endVocabularyIsClosedAndNeverClaimsSuccess() {
        assertEquals("user-stop", MediaCaptureDiagnostics.end(null))
        assertEquals("system-revoke", MediaCaptureDiagnostics.end("시스템에서 미디어 캡처를 종료했습니다. 다시 승인해야 합니다."))
        assertEquals("start-timeout", MediaCaptureDiagnostics.end("15초 동안 내부 재생음 PCM을 받지 못했습니다. 캡처 승인·재생 앱·기기 호환성을 확인하세요."))
        assertEquals("supply-stalled", MediaCaptureDiagnostics.end("15초 동안 내부 재생음 PCM 공급 중단 · 재생/캡처 연결 확인 후 다시 시작하세요."))
        assertEquals("teardown-timeout", MediaCaptureDiagnostics.end("미디어 서비스 종료 확인 시간 초과"))
        assertEquals("service-end", MediaCaptureDiagnostics.end("미디어 캡처 서비스 종료"))
        assertEquals("link-changed", MediaCaptureDiagnostics.end("안경 표시 또는 연결 변경으로 미디어 자막 종료: 연결 끊김"))
        assertEquals("link-service-end", MediaCaptureDiagnostics.end("안경 연결 서비스 종료"))
        assertEquals("link-service-end", MediaCaptureDiagnostics.end("안경 연결 서비스가 종료되었습니다."))
        assertEquals("start-cancelled", MediaCaptureDiagnostics.end("캡처 시작 요청이 취소되었거나 안경 상태가 변경되었습니다."))
        // Unknown producer text and real failures stay distinguishable from a success.
        assertEquals("error", MediaCaptureDiagnostics.end("내부 재생음 읽기 오류 (-3)"))
        assertEquals("error", MediaCaptureDiagnostics.end("ASR 연결이 끊어졌습니다"))
    }

    @Test fun acceptedNeverGoesNegative() {
        val attempt = MediaCaptureAttempt(1L, samples = 10, dropped = 25)
        assertEquals(0L, attempt.accepted)
        assertTrue(MediaCaptureDiagnostics.summary(attempt, 0, null).contains("accepted=0"))
    }

    @Test fun sessionRowSurvivesAStateSnapshotFlood() {
        // Rank-1 snapshots alone would push a quiet session row out of the 400-row window.
        val t = DiagnosticTimeline(limit = 120)
        t.add(1, "caption-session", "epoch=1 end=system-revoke samples=0")
        listOf("caption", "display", "audio", "ai", "recording", "service").forEach { category ->
            repeat(30) { t.add(2L + it, category, "value $it") }
        }
        assertTrue(t.entries().contains("1 | caption-session | epoch=1 end=system-revoke samples=0"))
        assertEquals(0, t.droppedByCategory()["caption-session"] ?: 0)
    }

    @Test fun sharedPlaybackCannotClaimDedicatedAsrFinalsOrNormalStopFailure() {
        val state = capturing(96_000, 0, 120, true)
        val idle = MediaCaptureDiagnostics.close(state, 90L, 7, "미디어 재생 대기", true, true).first
        assertTrue(idle, idle.contains("end=automatic-idle"))
        assertTrue(idle, idle.endsWith("final=-1 asrAttribution=shared"))
        assertTrue(MediaCaptureDiagnostics.caption(state, 7, true).endsWith("mediaFinal=-1 mediaAsrAttribution=shared"))
        assertTrue(MediaCaptureDiagnostics.close(state, 90L, 7, "미디어 재생 대기", true, false).first.contains("end=error"))
        assertTrue(MediaCaptureDiagnostics.close(state, 90L, 7, "미디어 재생 대기", false, true).first.contains("end=error"))
        assertTrue(MediaCaptureDiagnostics.close(state, 90L, 7, "내부 재생음 읽기 오류 (-3)", true, true).first.contains("end=error"))
        assertTrue(MediaCaptureDiagnostics.close(state, 90L, 7, "재생음 PCM 대기 시간 초과 · 주변 자막 유지", true).first.contains("end=start-timeout"))
        assertTrue(MediaCaptureDiagnostics.close(state, 90L, 7, "재생음 권한 또는 연결 종료", true).first.contains("end=automatic-source-unavailable"))
    }

    @Test fun sharedTerminalUnknownFinalSurvivesTimelineProjection() {
        val line = MediaCaptureDiagnostics.close(capturing(96_000, 0, 120, true), 90L, 7,
            "미디어 재생 대기", true, true).first
        val report = "[Diagnostic window] limit=400 perCategory=120 retained=1 oldest=1 dropped=0; a missing event may have been dropped by this bound, not never emitted\n" +
            "[Nexus retained problem observations v1]\n[Nexus retained problem observations end]\n" +
            "1 | caption-session | $line\n"
        val view = checkNotNull(NexusTimeline.read(report))
        assertEquals(0, view.malformed)
        assertEquals(1, view.events.size)
        assertTrue(view.events.single().facts.contains("end=automatic-idle"))
        assertTrue(view.events.single().facts.contains("final=unknown asrAttribution=shared"))
        assertNull(DiagnosticIncidentKind.classify("caption-session", line))
        val unavailable = MediaCaptureDiagnostics.close(capturing(0, 0, null, false), 90L, 0,
            "재생음 권한 또는 연결 종료", true).first
        assertEquals(DiagnosticIncidentKind.CAPTURE_ERROR, DiagnosticIncidentKind.classify("caption-session", unavailable))
        val unsupported = MediaCaptureDiagnostics.close(capturing(0, 0, null, false), 90L, 0,
            "자동 재생음 설정 미지원", true, true).first
        assertEquals(DiagnosticIncidentKind.CAPTURE_ERROR, DiagnosticIncidentKind.classify("caption-session", unsupported))
    }
}
