// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class BleLauncherFrameBoundaryTest {
    private fun control(type:Int=4, cmd:String="request_general_settings", mode:Int=0) =
        ProtocolCodec.display(15,1,type,JSONObject().put("cmd",cmd).put("payload",
            JSONObject().put("mode",mode).put("value",0).put("data","")).toString())
    private fun valid(bytes:ByteArray) = ProtocolCodec.isBleLauncherControl(bytes,512)

    @Test fun leadingJunkIsNotAControlFrame() = assertFalse(valid(byteArrayOf(1,2,3)+control()))
    @Test fun trailingJunkIsNotAControlFrame() = assertFalse(valid(control()+byteArrayOf(1,2,3)))
    @Test fun incompleteTrailingMagicIsRejected() = assertFalse(valid(control()+byteArrayOf(0xaa.toByte(),0x55)))
    @Test fun incompleteTrailingHeaderIsRejected() = assertFalse(valid(control()+byteArrayOf(0xaa.toByte(),0x55,0,40)))
    @Test fun normalAllowedCommandsRemainValid() {
        assertTrue(valid(control(1,"request_general_status")))
        assertTrue(valid(control()))
        assertTrue(valid(control(16,"set_ai_state",1)))
        assertTrue(valid(control(16,"set_ai_voice_wakeup",1)))
    }
    @Test fun actualAttLimitStillApplies() {
        val bytes=control()
        assertTrue(ProtocolCodec.isBleLauncherControl(bytes,bytes.size))
        assertFalse(ProtocolCodec.isBleLauncherControl(bytes,bytes.size-1))
        assertFalse(ProtocolCodec.isBleLauncherControl(bytes,0))
    }
    @Test fun ordinaryWireValidationRemains() {
        val bytes=control()
        assertFalse(valid(bytes.copyOf(bytes.size-1)))
        assertFalse(valid(bytes.copyOf().apply { this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte() }))
        assertFalse(valid(bytes+bytes))
        assertFalse(valid(ProtocolCodec.frame(15,1,byteArrayOf(),acknowledgement=true)))
        assertFalse(valid(byteArrayOf()))
    }
    @Test fun commandAllowlistUnchanged() {
        assertFalse(valid(control(5,"display_config",0)))
        assertFalse(valid(control(16,"set_ai_state",0)))
        assertFalse(valid(control(4,"request_general_status")))
    }
    @Test fun streamResyncStillWorksForIncomingStream() {
        val bytes=control()
        val decoded=ProtocolCodec.StreamDecoder().append(byteArrayOf(1,2,3)+bytes)
        assertEquals(1,decoded.size)
        assertEquals(4,decoded.single().decodedMessage.type)
    }
}
