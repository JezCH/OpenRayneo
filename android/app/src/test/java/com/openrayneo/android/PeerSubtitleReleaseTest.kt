// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Exercises the actual wire decoder and reducer, not a separate ownership model. */
class PeerSubtitleReleaseTest {
    private class Fixture(media: Boolean = false, accepted: Boolean = true) {
        val request = NativeSubtitleStart("subtitle-one", "classic", "ko-KR", "", "ahead")
        var state = GlassesCoordinator.reduce(
            GlassesState(link = LinkState(LinkPhase.FULL)),
            GlassesEvent.StartNativeSubtitle(request, media)
        ).state
        val pageId = checkNotNull(state.session).id
        var writes = 0
        val signals = mutableListOf<PageSignal>()
        val effects = mutableListOf<GlassesEffect>()
        val display = GlassesDisplay(
            write = { _, allowed, done -> if (allowed()) { writes++; if (accepted) done(Result.success(Unit)) } },
            schedule = { _, _ -> }, cancel = {}, report = {},
            signal = { id, event ->
                signals += event
                apply(GlassesEvent.SessionSignal(id, event))
            },
            onAudio = { _, _ -> }, externalPage = { apply(GlassesEvent.ExternalPage(it)) }
        )
        init { display.start(checkNotNull(state.session)) }
        fun apply(event: GlassesEvent) {
            val transition = GlassesCoordinator.reduce(state, event)
            state = transition.state
            effects += transition.effects
        }
        fun control(reason: Int, sid: String = request.sid, protocol: Int = 0x13) {
            val bytes = ProtocolCodec.display(protocol, 1, 3,
                JSONObject().put("sid", sid).put("reason_code", reason).toString())
            display.receive(ProtocolCodec.Frame(protocol, 1, bytes.copyOfRange(8, bytes.size - 2)), "SPP")
        }
    }

    @Test fun matchingAcceptedSubtitleCloseReleasesWithoutNewWireWrites() {
        for (media in listOf(false, true)) {
            val f = Fixture(media)
            val before = f.writes
            f.effects.clear()
            f.control(1)
            assertEquals(PageSignal.PeerSubtitleClosed, f.signals.last())
            assertEquals(DisplayIntent.Idle, f.state.intent)
            assertEquals(DisplayOwnership.APP, f.state.ownership)
            assertNull(f.state.error)
            assertNull(f.state.session)
            assertFalse(f.state.mediaCaptionMode)
            assertFalse(f.state.captionMode)
            assertEquals(AudioPhase.STOPPED, f.state.audio.phase)
            assertEquals(before, f.writes)
            assertFalse(f.effects.any { it is GlassesEffect.StartPage })
            f.apply(GlassesEvent.ReserveNativeNavigation)
            assertEquals(DisplayIntent.NativeNavigation, f.state.intent)
        }
    }

    @Test fun staleAndForeignTerminalNeverReleaseCurrentPage() {
        val f = Fixture()
        val before = f.state
        f.control(1, sid = "other")
        f.control(1, protocol = 0x17)
        f.apply(GlassesEvent.SessionSignal(f.pageId + 1, PageSignal.PeerSubtitleClosed))
        assertEquals(before, f.state)
        f.control(17)
        assertEquals(before, f.state)
        f.control(8)
        assertTrue(checkNotNull(f.state.session).nativePaused)
        assertEquals(DisplayOwnership.APP, f.state.ownership)
    }

    @Test fun otherReasonOrUnacceptedStartRemainsConservative() {
        val other = Fixture()
        other.control(2)
        assertTrue(other.signals.last() is PageSignal.Ended)
        assertEquals(DisplayOwnership.YIELDED, other.state.ownership)
        val unaccepted = Fixture(accepted = false)
        unaccepted.control(1)
        assertTrue(unaccepted.signals.last() is PageSignal.Ended)
        assertEquals(DisplayOwnership.YIELDED, unaccepted.state.ownership)
    }

    @Test fun genuineExternalClaimStillPreventsReservation() {
        val f = Fixture()
        f.control(1)
        f.apply(GlassesEvent.ExternalPage("peer activity"))
        f.apply(GlassesEvent.ReserveNativeNavigation)
        assertEquals(DisplayOwnership.YIELDED, f.state.ownership)
        assertEquals(DisplayIntent.Idle, f.state.intent)
    }

    @Test fun localCloseStillRequiresMatchingPeerTerminal() {
        val f = Fixture()
        f.apply(GlassesEvent.PauseDisplay)
        f.display.stop(f.pageId)
        assertEquals(PagePhase.CLOSING, f.state.session?.phase)
        f.control(1, sid = "old")
        assertEquals(PagePhase.CLOSING, f.state.session?.phase)
        f.control(1)
        assertTrue(f.signals.last() is PageSignal.Closed)
        assertNull(f.state.session)
        assertNull(f.state.error)
    }
}
