// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Fixed-vocabulary diagnostics must not interpolate arbitrary peer text. */
class NativeStartDiagnosticPrivacyTest {
    private fun frame(protocol: Int, body: JSONObject, audio: ByteArray? = null): ProtocolCodec.Frame =
        ProtocolCodec.StreamDecoder().append(ProtocolCodec.display(protocol, 1, 1, body.toString(), audio)).single()
    private fun body(settings: JSONObject, sid: Any = "fixture-sid") =
        JSONObject().put("sid",sid).put("code",1).put("force",true).put("settings",settings)
    private fun rejection(protocol: Int, body: JSONObject, audio: ByteArray? = null): String {
        val f = frame(protocol, body, audio)
        val error = if (protocol == 0x13) NativeSubtitleStart.parseResult(f).exceptionOrNull()
            else NativeHintStart.parseResult(f).exceptionOrNull()
        assertNotNull(error)
        return nativeStartRejection(f,error)
    }
    @Test fun unknownPeerStringsAreShapesForBothStartContracts() {
        val values = listOf("FixtureModeAlpha","FixtureSourceAlpha","FixtureTargetAlpha",
            "FixtureSrcAlpha","FixtureDstAlpha","FixtureDirectionAlpha")
        val fields = listOf("mode","source_language","target_language","src_lang","dst_lang","direction")
        for (protocol in listOf(0x13,0x17)) {
            val s = JSONObject()
            fields.zip(values).forEach { (field,value) -> s.put(field,value) }
            val line = rejection(protocol,body(s))
            values.forEach { assertFalse("Unexpected peer value in diagnostic",line.contains(it)) }
            fields.forEach { assertTrue(line.contains(it)) }
            assertTrue(line.contains("mode=string("))
        }
    }
    @Test fun unknownPeerKeysAreNeverPrinted() {
        val line = rejection(0x13,body(JSONObject().put("mode","title").put("FixtureSettingsKey","x"))
            .put("FixtureBodyKey","y"))
        assertFalse(line.contains("FixtureSettingsKey"))
        assertFalse(line.contains("FixtureBodyKey"))
        assertTrue(line.contains("other"))
    }
    @Test fun malformedNumericSidDoesNotExposeItsValue() {
        val line = rejection(0x13,body(JSONObject().put("mode","classic"),739))
        assertTrue(line.contains("sid=number"))
        assertFalse(line.contains("739"))
    }
    @Test fun malformedBooleanSidIsOnlyAType() {
        val line = rejection(0x17,body(JSONObject().put("mode","conversation"),false))
        assertTrue(line.contains("sid=boolean"))
        assertFalse(line.contains("sid=false"))
    }
    @Test fun knownProtocolModeLanguageDirectionRemainUseful() {
        for (mode in listOf("classic","bilingual","title","multi_transcript","multi_classic","multi_bilingual","conversation")) {
            val line = rejection(0x13,body(JSONObject().put("mode",mode).put("source_language","ko-KR")
                .put("target_language","en-US").put("src_lang","zh-CN").put("dst_lang","ja-JP")
                .put("direction","around").put("save_audio",false)))
            assertTrue(line.contains("mode=$mode,"))
            assertTrue(line.contains("source=ko-KR"))
            assertTrue(line.contains("target=en-US"))
            assertTrue(line.contains("src_lang=zh-CN"))
            assertTrue(line.contains("dst_lang=ja-JP"))
            assertTrue(line.contains("direction=around"))
            assertTrue(line.contains("code=1"))
            assertTrue(line.contains("force=true"))
            assertFalse(line.contains("fixture-sid"))
        }
    }
    @Test fun nestedArbitraryContentAndAudioAreNotDisplayed() {
        val s=JSONObject().put("mode",JSONObject().put("FixtureNested","FixtureSecret"))
        val line = rejection(0x13,body(s),byteArrayOf(10,20,30,40))
        assertTrue(line.contains("binary=4"))
        assertTrue(line.contains("mode=object"))
        assertFalse(line.contains("FixtureNested"))
        assertFalse(line.contains("FixtureSecret"))
    }
}
