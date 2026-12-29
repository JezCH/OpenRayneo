// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

/** Defensive parser contract. All values are synthetic, not real credentials. */
class PairingCriticalFieldTest {
    private fun parse(command:Int, fields:List<Pair<Int,ByteArray>>):Map<Int,ByteArray> {
        val wire=ProtocolCodec.pairing(7,command,fields)
        val frame=ProtocolCodec.StreamDecoder().append(wire).single()
        assertEquals(0x10,frame.protocol)
        return ProtocolCodec.pairingFields(frame.payload)
    }
    private fun rejectConflict(command:Int,tag:Int,first:ByteArray,second:ByteArray) {
        for((a,b) in listOf(first to second,second to first)) {
            assertThrows(IllegalArgumentException::class.java) { parse(command,listOf(tag to a,tag to b)) }
        }
    }
    @Test fun challengeFieldConflictingDuplicatesRejected()=rejectConflict(25,16,byteArrayOf(1,2,3,4),byteArrayOf(4,3,2,1))
    @Test fun proofFieldConflictingDuplicatesRejected()=rejectConflict(25,17,byteArrayOf(5),byteArrayOf(7))
    @Test fun bindingFieldConflictingDuplicatesRejected()=rejectConflict(17,25,byteArrayOf(3),byteArrayOf(4))
    @Test fun bindingPayloadConflictingDuplicatesRejected()=rejectConflict(17,26,byteArrayOf(9),byteArrayOf())
    @Test fun uniqueCriticalFieldsRemainUnchanged(){
        val fields=listOf(16 to byteArrayOf(1,2,3,4),17 to byteArrayOf(5,6),25 to byteArrayOf(8),26 to byteArrayOf(9))
        val result=parse(25,fields)
        assertEquals(fields.size,result.size)
        fields.forEach{(tag,bytes)->assertArrayEquals(bytes,result[tag])}
    }
    @Test fun identicalCriticalRepeatsDoNotRegressCompatibility(){
        for(tag in listOf(16,17,25,26)){
            val b=byteArrayOf(4,5)
            assertArrayEquals(b,parse(25,listOf(tag to b,tag to b.copyOf()))[tag])
        }
        assertArrayEquals(byteArrayOf(),parse(17,listOf(26 to byteArrayOf(),26 to byteArrayOf()))[26])
    }
    @Test fun unrelatedExtensionTagKeepsExistingLastValue(){
        assertArrayEquals(byteArrayOf(2),parse(17,listOf(200 to byteArrayOf(1),200 to byteArrayOf(2)))[200])
    }
    @Test fun lengthValidationStillRejectsTruncatedTlv(){
        assertThrows(IllegalArgumentException::class.java) {
            ProtocolCodec.pairingFields(byteArrayOf(25,0,4,16,0,2,1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProtocolCodec.pairingFields(byteArrayOf(25,0,2,16,0))
        }
    }
    @Test fun rawPairingStatusCommandsAreIndependent(){
        assertEquals(0,ProtocolCodec.pairingStatus(byteArrayOf(22,0,1,0)))
        assertEquals(true,ProtocolCodec.initialPairingAccepted(byteArrayOf(22,0,1,0)))
        assertEquals(false,ProtocolCodec.initialPairingAccepted(byteArrayOf(22,0,0)))
        assertEquals(listOf(2,0),ProtocolCodec.pairingStatusBytes(byteArrayOf(23,0,2,2,0)))
    }
    @Test fun unrelatedBusinessFrameAndCrcRemainUnchanged(){
        val frame=ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(15,9,1,"{}")).single()
        assertEquals(15,frame.protocol);assertEquals(9,frame.sequence)
        assertEquals(1,frame.decodedMessage.type);assertEquals("{}",frame.decodedMessage.json)
    }
}
