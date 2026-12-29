// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.junit.Assert.*
import org.junit.Test

class ProtobufWidthTest {
    private fun wire(value: Long): ByteArray {
        var n = value
        val out = mutableListOf<Byte>()
        do {
            val low = (n and 127).toInt()
            n = n ushr 7
            out += (low or if (n != 0L) 128 else 0).toByte()
        } while (n != 0L)
        return out.toByteArray()
    }
    private fun field(tag: Int, value: Long) = wire(tag.toLong()) + wire(value)
    private fun parsed(payload: ByteArray): ProtocolCodec.Message {
        val encoded = ProtocolCodec.frame(0x0d, 1, payload)
        return ProtocolCodec.StreamDecoder().append(encoded).single().decodedMessage
    }
    private fun rejects(payload: ByteArray) {
        assertTrue(runCatching { parsed(payload) }.isFailure)
    }
    @Test fun rejectsOverflowType() = rejects(field(8,1) + field(16,0x1_0000_0008L))
    @Test fun rejectsOverflowVersion() = rejects(field(8,0x1_0000_0001L) + field(16,1))
    @Test fun rejectsOverflowSequence() = rejects(field(40,0x1_0000_0001L))
    @Test fun rejectsOverflowMode() = rejects(field(48,0x1_0000_0001L))
    @Test fun rejectsOverflowTag() = rejects(wire(0x1_0000_0010L) + wire(1))
    @Test fun rejectsOverflowLength() = rejects(wire(26) + wire(0x1_0000_0002L) + "{}".toByteArray())
    @Test fun supportsFullUint32CorrelationValues() {
        for (v in listOf(0L,127L,128L,16384L,0x0fffffffL,0x10000000L,0x7fffffffL,0x80000000L,0xffffffffL)) {
            val message = parsed(field(8,1) + field(16,3) + field(40,v) + field(48,v))
            assertEquals(v,message.sequence)
            assertEquals(v,message.mode)
            assertEquals(3,message.type)
        }
    }
    @Test fun supportsOrdinaryJsonAndBinary() {
        val message = ProtocolCodec.StreamDecoder().append(
            ProtocolCodec.display(0x0d, 5, 3, "{}", byteArrayOf(1,2,3))
        ).single().decodedMessage
        assertEquals(1,message.version)
        assertEquals(3,message.type)
        assertEquals("{}",message.json)
        assertArrayEquals(byteArrayOf(1,2,3),message.audio)
    }
    @Test fun retainsUnknownUint32Extension() {
        assertEquals(2,parsed(field(99 shl 3,0xffffffffL)+field(16,2)).type)
    }
    @Test fun stillRejectsTruncatedExtendedVarint() {
        rejects(byteArrayOf(16,0x80.toByte()))
        rejects(field(16,0x1_0000_0000_00L))
    }
}
