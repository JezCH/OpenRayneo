// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class A05ReadbackObservationTest {
    private val status = A05ReadbackKind.STATUS
    private val settings = A05ReadbackKind.SETTINGS
    private val recorder = A05ReadbackKind.RECORDER
    private val idle = JSONObject("""{"action":2,"state":3,"uuid":""}""")
    private val recording = JSONObject("""{"action":2,"state":1,"uuid":"fixture"}""")

    @Test fun exactSnapshotClassification() {
        assertEquals(settings, a05ReadbackKind(15,4,JSONObject("""{"generalSettings":{"privacyConfig":{"mic_switch":1}}}""")))
        assertEquals(settings, a05ReadbackKind(15,4,JSONObject("""{"generalSettings":{}}""")))
        for (state in 1..3) assertEquals(recorder,a05ReadbackKind(14,5,JSONObject().put("action",2).put("state",state)))
        assertEquals(status, a05ReadbackKind(15,1,JSONObject("""{"generalStatus":{"battery":70}}""")))
        assertEquals(RequestCorrelation.Key(15,1),status.key)
        assertEquals(RequestCorrelation.Key(15,4),settings.key)
        assertEquals(RequestCorrelation.Key(14,5),recorder.key)
    }

    @Test fun controlHintAndOtherProtocolDoNotBecomeSnapshots() {
        for (type in listOf(1,4,8,9,10,12,14)) assertNull(a05ReadbackKind(14,type,idle))
        assertNull(a05ReadbackKind(14,5,JSONObject("""{"action":1,"state":3}""")))
        assertNull(a05ReadbackKind(15,5,idle))
        assertNull(a05ReadbackKind(15,4,JSONObject("""{"cmd":"privacy_config","payload":{"data":{"mic_switch":1}}}""")))
        assertNull(a05ReadbackKind(15,4,JSONObject("""{"generalSettings":"{}"}""")))
        assertNull(a05ReadbackKind(15,6,JSONObject("""{"generalSettings":{}}""")))
        assertNull(a05ReadbackKind(15,3,JSONObject("""{"generalStatus":{"brightness":7}}""")))
        assertNull(a05ReadbackKind(15,1,JSONObject("""{"generalStatus":"{}"}""")))
    }

    @Test fun unknownOrCoercedRecorderStateCannotSettleReadback() {
        for (value in listOf(JSONObject.NULL,"3",0,4,2.5,true)) {
            assertNull(a05ReadbackKind(14,5,JSONObject().put("action",2).put("state",value)))
        }
        for (value in listOf(JSONObject.NULL,"2",1,3,2.5,true)) {
            assertNull(a05ReadbackKind(14,5,JSONObject().put("action",value).put("state",3)))
        }
    }

    private fun uncertain(kind:A05ReadbackKind) =
        when(kind) {
            settings -> A05ReadbackAction.INVALIDATE_MIC
            recorder -> A05ReadbackAction.INVALIDATE_RECORDER
            else -> A05ReadbackAction.IGNORE_STATUS
        }

    @Test fun independentObservationOnlyWithoutDebt() {
        for (kind in A05ReadbackKind.entries) {
            assertEquals(A05ReadbackAction.OBSERVE,kind.unmatched(false))
            assertEquals(uncertain(kind),kind.unmatched(true))
        }
    }

    @Test fun expiredDispatchedWindowSameKeyInvalidatesButOtherKeyDoesNot() {
        for (kind in A05ReadbackKind.entries) {
            for (key in listOf(null,settings.key,recorder.key,RequestCorrelation.Key(15,1))) {
                for (debt in listOf(false,true)) {
                    assertEquals(if(debt || key==kind.key) uncertain(kind) else A05ReadbackAction.OBSERVE,
                        kind.outsideWindow(debt,key))
                }
            }
        }
    }

    @Test fun currentConfirmedVersusHeldConflictedBothSnapshots() {
        for (kind in A05ReadbackKind.entries) for (decision in RequestCorrelation.Decision.entries) {
            val expected = if(decision in setOf(RequestCorrelation.Decision.CURRENT,RequestCorrelation.Decision.CONFIRMED))
                A05ReadbackAction.OBSERVE else uncertain(kind)
            assertEquals(expected,kind.matched(decision))
        }
    }

    @Test fun heldIdleThenConflictCannotOpenRecorderGate() {
        val correlation=RequestCorrelation()
        correlation.unanswered(recorder.key,0L)
        correlation.begin(recorder.key)
        val first=correlation.onReply(recorder.key,1L,a05CanonicalReplyValue(idle))
        val second=correlation.onReply(recorder.key,2L,a05CanonicalReplyValue(recording))
        assertEquals(RequestCorrelation.Decision.HELD,first)
        assertEquals(RequestCorrelation.Decision.CONFLICTED,second)
        assertEquals(A05ReadbackAction.INVALIDATE_RECORDER,recorder.matched(first))
        assertEquals(A05ReadbackAction.INVALIDATE_RECORDER,recorder.matched(second))
        assertEquals(A05ReadbackAction.OBSERVE,
            recorder.matched(correlation.onReply(recorder.key,3L,a05CanonicalReplyValue(recording))))
    }

    @Test fun sameRecorderSnapshotPublishesOnlyAfterAllDebtsAccountedFor() {
        val correlation=RequestCorrelation()
        correlation.unanswered(recorder.key,0L)
        correlation.unanswered(recorder.key,1L)
        correlation.begin(recorder.key)
        val value=a05CanonicalReplyValue(idle)
        assertEquals(A05ReadbackAction.INVALIDATE_RECORDER,recorder.matched(correlation.onReply(recorder.key,2L,value)))
        assertEquals(A05ReadbackAction.INVALIDATE_RECORDER,recorder.matched(correlation.onReply(recorder.key,3L,value)))
        assertEquals(A05ReadbackAction.OBSERVE,recorder.matched(correlation.onReply(recorder.key,4L,value)))
    }

    @Test fun settingsDebtDoesNotInvalidateRecorderOrStatusIndependentOfItsOwnDebt() {
        val c=RequestCorrelation()
        c.unanswered(settings.key,0L)
        c.begin(recorder.key)
        assertEquals(A05ReadbackAction.OBSERVE,recorder.matched(c.onReply(recorder.key,5L,a05CanonicalReplyValue(idle))))
        assertEquals(A05ReadbackAction.INVALIDATE_MIC,settings.unmatched(c.unansweredCount(settings.key,5L)>0))
        assertEquals(A05ReadbackAction.OBSERVE,recorder.unmatched(c.unansweredCount(recorder.key,5L)>0))
        assertEquals(A05ReadbackAction.OBSERVE,status.unmatched(c.unansweredCount(status.key,5L)>0))
    }

    @Test fun actualDispatchDoesNotPublishUnknownAndRecorderControlFencePrecedesState() {
        fun events(action:A05ReadbackAction?):List<String> {
            val calls=mutableListOf<String>()
            a05DeliverReadback(action,{calls.add("observe")},{calls.add("invalidateMic")},
                {calls.add("control")},{calls.add("state")})
            return calls
        }
        assertEquals(emptyList<String>(),events(null))
        assertEquals(listOf("observe"),events(A05ReadbackAction.OBSERVE))
        assertEquals(emptyList<String>(),events(A05ReadbackAction.IGNORE_STATUS))
        assertEquals(listOf("invalidateMic"),events(A05ReadbackAction.INVALIDATE_MIC))
        assertEquals(listOf("control","state"),events(A05ReadbackAction.INVALIDATE_RECORDER))
    }
}
