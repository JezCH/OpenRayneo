// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Permanent JVM coverage for the production reply policy used by GlassesRequests.
 * Regression targets #898 and #906; actual transport still belongs to its owner. */
class A05ReplyPolicyTest {
    private fun key(protocol: Int, type: Int, command: Any?) =
        RequestCorrelation.Key(protocol,type,a05LauncherCorrelationCommand(protocol,type,JSONObject().put("cmd",command)))
    private fun decision(a:String,b:String):RequestCorrelation.Decision {
        val ledger=RequestCorrelation()
        val k=key(15,4,null)
        ledger.unanswered(k,0)
        ledger.begin(k)
        assertEquals(RequestCorrelation.Decision.HELD,ledger.onReply(k,100,a05CanonicalReplyValue(JSONObject(a))))
        return ledger.onReply(k,200,a05CanonicalReplyValue(JSONObject(b)))
    }
    @Test fun exactSettingCommandsRemainDistinct() {
        val known=listOf("display_config","auto_lock_time","wakeup_config","head_gestures",
            "crown_config","language_change","privacy_config","system_unints_config")
        assertEquals(known,known.map { key(15,5,it).command })
        assertEquals(known.size,known.map { key(15,5,it) }.toSet().size)
    }
    @Test fun unrelatedSettingDoesNotInheritDebt() {
        val ledger=RequestCorrelation()
        val first=key(15,5,"display_config")
        val next=key(15,5,"auto_lock_time")
        ledger.unanswered(first,0)
        ledger.begin(next)
        assertEquals(RequestCorrelation.Decision.CURRENT,ledger.onReply(next,100,"fresh"))
        assertEquals(1,ledger.unansweredCount(first,100))
    }
    @Test fun sameSettingAndUnknownCommandsStillShareAppropriateDebt() {
        assertEquals(key(15,5,"display_config"),key(15,5,"display_config"))
        assertEquals(key(15,5,"unknown_a"),key(15,5,"unknown_b"))
        assertEquals(key(15,16,"set_ai_state"),key(15,16,"set_ai_voice_wakeup"))
        assertNull(key(15,5,"unknown_a").command)
        assertNull(key(15,5,1).command)
        assertNull(key(15,5,"").command)
        assertNull(key(15,5,null).command)
        assertNull(key(0x0e,5,"display_config").command)
        assertEquals("weather_update",key(15,18,"weather_update").command)
    }
    @Test fun objectKeyOrderIsNotAConflict() {
        val a="""{"Aa":1,"BB":2}"""
        val b="""{"BB":2,"Aa":1}"""
        assertEquals(RequestCorrelation.Decision.CONFIRMED,decision(a,b))
        assertEquals(RequestCorrelation.Decision.CONFIRMED,decision("""{"p":$a}""","""{"p":$b}"""))
        assertEquals(RequestCorrelation.Decision.CONFIRMED,decision("""{"p":[$a,null]}""","""{"p":[$b,null]}"""))
    }
    @Test fun realValueAndStructureChangesStillConflict() {
        listOf(
            """{"Aa":1,"BB":2}""" to """{"BB":3,"Aa":1}""",
            """{"p":[1,2]}""" to """{"p":[2,1]}""",
            """{"p":"1"}""" to """{"p":1}""",
            """{"p":null}""" to """{}""",
            """{"p":"[1,2]"}""" to """{"p":[1,2]}""",
            """{"p":true}""" to """{"p":"true"}"""
        ).forEach { (a,b) -> assertEquals(RequestCorrelation.Decision.CONFLICTED,decision(a,b)) }
    }
    @Test fun keyOrderDoesNotReduceRequiredReplyCount() {
        val ledger=RequestCorrelation()
        val k=key(15,4,null)
        ledger.unanswered(k,0); ledger.unanswered(k,1); ledger.begin(k)
        val a=a05CanonicalReplyValue(JSONObject("""{"Aa":1,"BB":2}"""))
        val b=a05CanonicalReplyValue(JSONObject("""{"BB":2,"Aa":1}"""))
        assertEquals(RequestCorrelation.Decision.HELD,ledger.onReply(k,100,a))
        assertEquals(RequestCorrelation.Decision.HELD,ledger.onReply(k,200,b))
        assertEquals(RequestCorrelation.Decision.CONFIRMED,ledger.onReply(k,300,a))
    }
}
