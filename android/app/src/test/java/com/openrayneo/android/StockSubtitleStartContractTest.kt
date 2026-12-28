// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Replay the bounded phone-side 0x13 START admission and initial response.
 * These are synthetic CRC-framed fixtures, not captured 609 device payloads.
 * Type 10/12 runtime, actual PCM, HUD, and physical peer agreement are separate.
 */
@RunWith(Parameterized::class)
class StockSubtitleStartContractTest(private val label: String, private val check: () -> Unit) {
    @Test fun contract() = check()

    companion object {
        private fun request(mode: Any = "classic", direction: Any = "ahead",
                            source: Any = "en-US", target: Any = "",
                            code: Any = 1, force: Boolean = false, sid: Any = "fixture-a",
                            protocol: Int = 0x13, type: Int = 1, binary: ByteArray? = null,
                            settings: Boolean = true, acknowledgement: Boolean = false): ProtocolCodec.Frame {
            val data = JSONObject().put("sid", sid).put("code", code).put("force", force)
            if (settings) data.put("settings", JSONObject()
                .put("mode", mode).put("source_language", source)
                .put("target_language", target).put("direction", direction)
                .put("save_audio", true))
            val decoded = ProtocolCodec.StreamDecoder().append(
                ProtocolCodec.display(protocol, 1, type, data.toString(), binary)).single()
            return if (acknowledgement) decoded.copy(acknowledgement = true) else decoded
        }

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): Collection<Array<Any>> {
            val items = mutableListOf<Array<Any>>()
            fun test(title: String, body: () -> Unit) { items.add(arrayOf(title, body)) }
            val modes = listOf(
                Triple("classic", false, "classic"), Triple("bilingual", true, "bilingual"),
                Triple("title", false, "title"), Triple("multi_transcript", false, "title"),
                Triple("multi_classic", true, "classic"), Triple("multi_bilingual", true, "bilingual"))
            for ((mode, translates, expectedReply) in modes) {
                for (direction in listOf("ahead", "around")) {
                    for (code in listOf(0, 1)) {
                        test("accept-$mode-$direction-code$code") {
                            val frame = request(mode, direction, target = if (translates) "ko-KR" else "", code = code)
                            val parsed = NativeSubtitleStart.parseResult(frame).getOrThrow()
                            assertEquals(if (translates) "bilingual" else "classic", parsed.mode)
                            assertEquals(!translates, parsed.captions)
                            assertEquals(direction, parsed.direction)
                            assertEquals("fixture-a", parsed.sid)
                            val reply = parsed.reply()
                            assertEquals("fixture-a", reply.getString("sid"))
                            assertEquals(1, reply.getInt("code"))
                            val final = reply.getJSONObject("final_settings")
                            assertEquals(expectedReply, final.getString("mode"))
                            assertEquals(direction, final.getString("direction"))
                            assertEquals("en-US", final.getString("source_language"))
                            assertEquals(if (translates) "ko-KR" else "", final.getString("target_language"))
                            assertFalse(final.getBoolean("save_audio"))
                            assertFalse(final.has("mode_revision"))
                            val partial = parsed.displayResult("ORIGINAL", "TRANSLATED", false)
                            assertEquals(if (translates) 1 else 3, partial.getInt("mode"))
                            assertEquals(0, partial.getInt("status"))
                            val content = partial.getJSONObject("content")
                            assertEquals("ORIGINAL", content.getString("source_transcript"))
                            assertEquals(translates, content.has("target_translation"))
                            if (translates) assertEquals("TRANSLATED", content.getString("target_translation"))
                            assertEquals(1, parsed.displayResult("ORIGINAL", "TRANSLATED", true).getInt("status"))
                        }
                    }
                }
            }
            fun reject(title: String, field: String, frame: () -> ProtocolCodec.Frame) {
                test("reject-$title") {
                    val error = NativeSubtitleStart.parseResult(frame()).exceptionOrNull()
                    assertNotNull(error)
                    assertEquals(field, nativeStartRejectedField(error))
                }
            }
            reject("unknown-mode", "subtitle mode") { request(mode = "fixture_unknown") }
            reject("empty-mode", "subtitle mode") { request(mode = "") }
            reject("mode-type", "mode type") { request(mode = 42) }
            reject("direction-unknown", "subtitle direction") { request(direction = "rear") }
            reject("direction-type", "direction type") { request(direction = true) }
            reject("source-type", "source_language type") { request(source = 42) }
            reject("target-type", "target_language type") { request(target = 42) }
            reject("source-unknown", "subtitle source language") { request(source = "unknown") }
            reject("classic-target-unknown", "subtitle target language") { request(target = "unknown") }
            // These checks use legacy bilingual so all older implementations exercise the same boundary.
            reject("same-language", "bilingual language pair") { request("bilingual", target = "en") }
            reject("unsupported-pair", "bilingual language pair") { request("bilingual", target = "ja-JP") }
            reject("missing-target", "bilingual language pair") { request("bilingual") }
            reject("bad-code", "code") { request(code = 2) }
            reject("force", "force") { request(force = true) }
            reject("sid-type", "sid type") { request(sid = 1) }
            reject("sid-syntax", "sid syntax") { request(sid = "bad sid") }
            reject("settings-absent", "settings object") { request(settings = false) }
            reject("wrong-protocol", "envelope size/protocol") { request(protocol = 0x17) }
            reject("wrong-type", "type/binary") { request(type = 2) }
            reject("binary", "type/binary") { request(binary = byteArrayOf(1,2)) }
            reject("ack", "envelope size/protocol") { request(acknowledgement = true) }

            test("legacy-phone-start-remains-legacy") {
                val start = NativeSubtitleStart.phone("ko-KR")
                assertEquals("classic", start.phoneStart().getJSONObject("settings").getString("mode"))
                assertEquals("ahead", start.direction)
                assertFalse(start.reply().getJSONObject("final_settings").getBoolean("save_audio"))
                val bilingual = NativeSubtitleStart.phone("en-US", "ko-KR")
                assertEquals("bilingual", bilingual.phoneStart().getJSONObject("settings").getString("mode"))
            }
            test("verified-segment-gate-firmware-unknown") {
                assertFalse(NativeCaptionLayout.supportsVerifiedSegments(null, null))
            }
            test("verified-segment-gate-peer-denial") {
                assertFalse(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", emptyMap()))
            }
            test("verified-segment-gate-peer-error") {
                assertFalse(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", null, true))
            }
            test("verified-segment-gate-invalid-capability") {
                assertFalse(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", mapOf("small.aisubtitle.segment" to "9999.0.0.0")))
            }
            test("verified-segment-gate-accepted-capability") {
                assertTrue(NativeCaptionLayout.supportsVerifiedSegments("1.0.7.15", mapOf("small.aisubtitle.segment" to "1.3.0.0")))
            }
            test("nonsegmented-layout-selection") {
                assertEquals(NativeCaptionLayout.TRANSCRIPT, NativeCaptionLayout.choose(true, false))
                assertEquals(NativeCaptionLayout.TRANSLATION, NativeCaptionLayout.choose(false, false, true))
            }
            return items
        }
    }
}
