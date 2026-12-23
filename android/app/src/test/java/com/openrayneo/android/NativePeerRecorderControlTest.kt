// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NativePeerRecorderControlTest {
    private fun parse(
        type: Int, action: Any? = 1, uuid: Any? = "u-1", sid: Any? = null,
        mode: Any? = null, code: Any? = null, startType: Any? = null,
    ) = NativePeerRecorderControl.parse(type, action, uuid, sid, mode, code, startType)

    @Test fun identifiersAreValidatedStrictly() {
        assertTrue(NativePeerRecorderControl.validUuid("A-z-09"))
        assertFalse(NativePeerRecorderControl.validUuid(""))
        assertFalse(NativePeerRecorderControl.validUuid("a".repeat(81)))
        assertFalse(NativePeerRecorderControl.validUuid("a b"))
        assertTrue(NativePeerRecorderControl.validSid("0123"))
        assertFalse(NativePeerRecorderControl.validSid("12a"))
        assertFalse(NativePeerRecorderControl.validSid("1".repeat(21)))
    }

    @Test fun onlyAction1AndKnownTypesAreRequests() {
        assertNull(parse(1, action = 2, mode = 1))
        assertNull(parse(1, action = null, mode = 1))
        for (t in listOf(0, 2, 3, 5, 6, 7, 11)) assertNull(parse(t, mode = 1))
        for (t in listOf(4, 8, 9)) assertNotNull(parse(t))
    }

    @Test fun startRequestNeedsModeAndUuid() {
        val r = parse(1, mode = 2, sid = "42", startType = 1)!!
        assertEquals(1, r.type); assertEquals("u-1", r.uuid); assertEquals("42", r.sid); assertEquals(2, r.mode)
        assertNull(parse(1))                       // no mode
        assertNull(parse(1, mode = 3))             // mode out of range
        assertNull(parse(1, mode = "1"))           // wrong mode type
        assertNull(parse(1, mode = 1, uuid = null)) // start without uuid
        assertNull(parse(1, mode = 1, startType = 2))
        assertNull(parse(1, mode = 1, code = 2))
    }

    @Test fun unattendedAdmissionRequiresExplicitStockNormalCode() {
        assertTrue(parse(1, mode = 1, sid = "42", startType = 1, code = 1)!!.normalAutomaticStart)
        assertTrue(parse(1, mode = 2, code = 1)!!.normalAutomaticStart)
        assertFalse(parse(1, mode = 1)!!.normalAutomaticStart)
        for (code in listOf(2, 3, 6, 17, 18, 22, 23, 24, 25, 26, 99))
            assertNull(parse(1, mode = 1, code = code))
        assertFalse(parse(4, code = 1)!!.normalAutomaticStart)
        assertNull(parse(1, mode = 1, code = "1"))
        assertNull(parse(1, mode = 1, code = 1, action = 2))
    }

    @Test fun malformedIdentifiersRejectWholeRequest() {
        assertNull(parse(8, uuid = "bad id"))
        assertNull(parse(8, uuid = 5))
        assertNull(parse(1, mode = 1, sid = "x1"))
        assertNull(parse(1, mode = 1, sid = 7))
        // empty sid is treated as absent
        assertNull(parse(1, mode = 1, sid = "")!!.sid)
    }

    @Test fun occupiedQueryMayOmitUuidOnlyForType4() {
        val q = parse(4, uuid = null, code = 2)!!
        assertNull(q.uuid)
        assertNull(parse(4, uuid = "")!!.uuid)
        assertNull(parse(8, uuid = null))
        assertNull(parse(9, uuid = ""))
        assertNull(parse(4, code = 3))
        assertNull(parse(8, code = 2))
        assertNull(parse(9, code = 2))
    }

    @Test fun markerAndModeSwitchRules() {
        assertNotNull(parse(9, code = 1))
        assertNull(parse(10))                      // mode required
        assertEquals(2, parse(10, mode = 2)!!.mode)
        assertNull(parse(10, mode = 1, code = 2))
    }

    @Test fun ownershipMatchesUuidOrAnonymousOccupiedQuery() {
        val own = parse(8)!!
        assertTrue(own.owns("u-1", knownOccupied = false))
        assertFalse(own.owns("other", knownOccupied = true))
        val anon = parse(4, uuid = null)!!
        assertTrue(anon.owns("any", knownOccupied = true))
        assertFalse(anon.owns("any", knownOccupied = false))
        assertTrue(parse(4, uuid = "other")!!.owns("other", false))
    }

    @Test fun onlyExplicitMatchingStopWithdrawsPendingPeerStart() {
        assertTrue(parse(4, code = 1)!!.withdrawsPendingStart("u-1", true))
        assertTrue(parse(4, code = 2)!!.withdrawsPendingStart("u-1", true))
        assertFalse(parse(4, code = 1)!!.withdrawsPendingStart("u-1", false))
        assertFalse(parse(4, code = 1, uuid = "other")!!.withdrawsPendingStart("u-1", true))
        assertFalse(parse(4, code = 1, uuid = null)!!.withdrawsPendingStart("u-1", true))
        assertFalse(parse(4)!!.withdrawsPendingStart("u-1", true))
        assertFalse(parse(8, code = 1)!!.withdrawsPendingStart("u-1", true))
        assertFalse(parse(9, code = 1)!!.withdrawsPendingStart("u-1", true))
        assertNull(parse(4, action = 2, code = 1))
        assertNull(parse(4, uuid = "bad id", code = 1))
    }

    @Test fun peerStartClaimDoesNotAuthorizeAudioAndSuccessDrainsInOrder() {
        val receipt = NativePeerRecorderControl.StartReceipt<String>()
        assertFalse(receipt.offer("before claim", 10))
        receipt.claim()
        assertTrue(receipt.awaiting)
        assertFalse(receipt.acknowledged)
        assertTrue(receipt.offer("first", 10))
        assertTrue(receipt.offer("second", 10))
        assertEquals(listOf("first", "second"), receipt.settle(true))
        assertTrue(receipt.acknowledged)
        assertFalse(receipt.awaiting)
        assertFalse(receipt.offer("late", 10))
        assertTrue(receipt.settle(true).isEmpty())
    }

    @Test fun peerStartFailureOrRevocationDiscardsAndCannotReopen() {
        val receipt = NativePeerRecorderControl.StartReceipt<String>()
        receipt.claim()
        assertTrue(receipt.offer("early", 10))
        assertTrue(receipt.settle(false).isEmpty())
        receipt.claim()
        assertTrue(receipt.settle(true).isEmpty())
        assertFalse(receipt.acknowledged)
        assertFalse(receipt.offer("late", 10))
        val beforeClaim = NativePeerRecorderControl.StartReceipt<String>()
        beforeClaim.settle(false)
        beforeClaim.claim()
        assertFalse(beforeClaim.awaiting)
        assertFalse(beforeClaim.acknowledged)
    }

    @Test fun matchingStopAfterClaimBeforeWriteSuccessWithdrawsAdmission() {
        val receipt = NativePeerRecorderControl.StartReceipt<String>()
        val stop = parse(4, code = 1)!!
        receipt.claim()
        assertTrue(receipt.offer("early", 10))
        assertTrue(stop.withdrawsPendingStart("u-1", !receipt.acknowledged))
        assertFalse(parse(4, uuid = "other", code = 1)!!.withdrawsPendingStart("u-1", !receipt.acknowledged))
        assertTrue(receipt.settle(false).isEmpty())
        assertTrue(receipt.settle(true).isEmpty())
        assertFalse(receipt.acknowledged)
        val completed = NativePeerRecorderControl.StartReceipt<String>()
        completed.claim()
        completed.settle(true)
        assertFalse(stop.withdrawsPendingStart("u-1", !completed.acknowledged))
    }

    @Test fun peerStartBufferIsBoundedByBytesAndFrameCount() {
        val bytes = NativePeerRecorderControl.StartReceipt<String>()
        bytes.claim()
        assertTrue(bytes.offer("limit", 2 * 1024 * 1024))
        assertFalse(bytes.offer("overflow", 1))
        assertTrue(bytes.settle(false).isEmpty())
        val count = NativePeerRecorderControl.StartReceipt<Int>()
        count.claim()
        repeat(512) { assertTrue(count.offer(it, 1)) }
        assertFalse(count.offer(512, 1))
        assertEquals((0 until 512).toList(), count.settle(true))
    }

    @Test fun responsesCarryBusinessCodeNotTransportAck() {
        val start = parse(1, mode = 2, sid = "9")!!.response("act")
        assertEquals(mapOf("action" to 2, "uuid" to "act", "type" to 1, "mode" to 2, "code" to 1, "sid" to "9"), start)
        assertEquals(mapOf("action" to 2, "uuid" to "act", "type" to 1, "mode" to 1, "code" to 1),
            parse(1, mode = 1)!!.response("act"))
        // occupied query has no uuid in the reply and defaults code to 1
        assertEquals(mapOf("action" to 2, "code" to 1), parse(4, uuid = null)!!.response("act"))
        assertEquals(mapOf("action" to 2, "code" to 2), parse(4, uuid = null, code = 2)!!.response("act"))
        assertEquals(mapOf("action" to 2, "uuid" to "act", "code" to 1), parse(8)!!.response("act"))
        assertEquals(mapOf("action" to 2, "uuid" to "act"), parse(9)!!.response("act"))
        assertEquals(mapOf("action" to 2, "uuid" to "act", "mode" to 2), parse(10, mode = 2)!!.response("act"))
    }

    @Test fun unsupportedRequestTypeCannotBeAnswered() {
        try {
            NativePeerRecorderControl.Request(7, "u", null, null, null).response("a")
            fail("expected error")
        } catch (_: IllegalStateException) {}
    }
}
