// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LifeLogMetadataLossTest {
    private class H {
        val losses = mutableListOf<String>()
        val failures = mutableListOf<String>()
        val audio = mutableListOf<ByteArray>()
        val activities = mutableListOf<List<Boolean?>>()
        var task = ""
        var began = 0
        var ended = 0
        val transport = GlassesVoiceTransport({ bytes, claim, done ->
            val msg = ProtocolCodec.StreamDecoder().append(bytes).single().decodedMessage
            if (claim()) {
                if (msg.type == 162) task = JSONObject(msg.json!!).getString("taskId")
                done(Result.success(Unit))
            }
        }, {}, { began++ }, { ended++ }, { audio.add(it) }, { activities.add(it) },
            { failures.add(it) }, inputLoss = { losses.add(it) })
        fun frame(type:Int, json:String, binary:ByteArray?=null) =
            transport.receive(ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(0x0d, 1, type, json, binary)).single())
        fun start() { transport.start(ConversationSource.ALWAYS_ON); frame(161,"{}"); assertTrue(task.isNotEmpty()) }
        fun assertLoss() { assertEquals(1, losses.size); assertTrue(audio.isEmpty()); assertTrue(activities.isEmpty()); assertTrue(failures.isEmpty()) }
    }
    @Test fun malformedOwnedAudioReportsInputLossNotParsingException() {
        for (json in listOf("{", "[]", "not-json", "{\"taskId\":")) {
            val h=H(); h.start()
            h.frame(163,json, ByteArray(240))
            h.assertLoss()
            assertEquals(1,h.began); assertEquals(0,h.ended)
        }
    }
    @Test fun malformedAudioWhenNoRoundDoesNotFailAnyCapture() {
        val h=H(); h.transport.start(ConversationSource.ALWAYS_ON)
        h.frame(163,"{",ByteArray(240))
        assertTrue(h.losses.isEmpty()); assertTrue(h.audio.isEmpty()); assertEquals(0,h.began)
    }
    @Test fun malformedAudioAfterRoundEndDoesNotFailRetiredCapture() {
        val h=H(); h.start(); h.frame(165,JSONObject().put("taskId",h.task).toString())
        h.frame(163,"{",ByteArray(240)); assertTrue(h.losses.isEmpty()); assertEquals(1,h.ended)
    }
    @Test fun malformedAudioWithNoCaptureCannotAffectAnotherFeature() {
        val h=H(); h.frame(163,"{",ByteArray(240)); assertTrue(h.losses.isEmpty())
    }
    @Test fun validForeignTaskDoesNotAttributeLossOrAudio() {
        val h=H(); h.start(); h.frame(163,"{\"taskId\":\"old\"}",ByteArray(7))
        assertTrue(h.losses.isEmpty()); assertTrue(h.audio.isEmpty())
    }
    // libopus encoded 960 silent samples at 48 kHz (f8 ff fe),
    // then opus_packet_pad to exactly 240 bytes. This is a 20 ms frame,
    // unlike the original all-zero packet (10 ms).
    private fun opus20ms() = ByteArray(240).apply {
        this[0] = 0xfb.toByte(); this[1] = 0x41; this[2] = 0xeb.toByte()
        this[3] = 0xff.toByte(); this[4] = 0xfe.toByte()
    }
    @Test fun validLegacyAndBatchKeepAudioAndActivity() {
        val h=H(); h.start()
        val packet = opus20ms()
        assertEquals(20_000L, opusPacketDurationUs(packet, 0, packet.size))
        h.frame(163,"{}",packet)
        h.frame(163,JSONObject().put("taskId",h.task).put("frameCount",2).put("vpuMask",1).put("vadMask",2).toString(),packet + packet)
        assertEquals(3,h.audio.size)
        assertEquals(listOf(listOf(null), listOf(true,true)), h.activities)
        assertTrue(h.audio.all { it.contentEquals(packet) })
        assertTrue(h.losses.isEmpty())
    }
    @Test fun non20msAudioStillReachesRecorderWithoutMisalignedFlags() {
        val h=H(); h.start()
        val packet = ByteArray(240)
        assertEquals(10_000L, opusPacketDurationUs(packet, 0, packet.size))
        h.frame(163,"{}",packet)
        h.frame(163,JSONObject().put("taskId",h.task).put("frameCount",2).put("vpuMask",1).put("vadMask",2).toString(),opus20ms() + packet)
        assertEquals(3,h.audio.size)
        assertEquals(listOf(emptyList<Boolean?>(), emptyList<Boolean?>()), h.activities)
        assertTrue(h.losses.isEmpty())
    }
    @Test fun malformedMetadataDoesNotInventControlOrExposePayload() {
        val h=H(); h.start()
        h.frame(163,"{\"private-text\":",ByteArray(240))
        h.assertLoss(); assertFalse(h.losses.single().contains("private-text"))
    }
    @Test fun absentOptionalMetadataRetainsExistingLegacyAudio() {
        val h=H(); h.start()
        // Unset protobuf string field is distinct from a malformed field.
        val payload=byteArrayOf(8,1,16,0xa3.toByte(),1,34,0xf0.toByte(),1)+ByteArray(240)
        h.transport.receive(ProtocolCodec.StreamDecoder().append(ProtocolCodec.frame(0x0d,1,payload)).single())
        assertEquals(1,h.audio.size); assertTrue(h.losses.isEmpty())
    }
    @Test fun malformedLifeLogAudioCannotFailNativeAssistant() {
        val h=H(); h.frame(1,"{\"rc\":1}"); h.transport.start(ConversationSource.NATIVE)
        h.frame(163,"{",ByteArray(240)); assertTrue(h.losses.isEmpty()); assertTrue(h.transport.nativeActive)
    }
    @Test fun validOwnedMissingAudioUsesExistingLossPath() {
        val h=H(); h.start(); h.frame(163,JSONObject().put("taskId",h.task).toString()); h.assertLoss()
    }
}
