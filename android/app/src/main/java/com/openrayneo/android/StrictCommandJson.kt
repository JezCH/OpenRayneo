// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import okio.BufferedSource

/**
 * Validate an untrusted command/RPC object before the platform JSON decoder can
 * normalize it. Android's JSONTokener is permissive and can overwrite duplicate
 * names. The JVM test decoder is not identical. Keep JSONObject as the value
 * representation, but enforce the same bounded, unambiguous wire grammar first.
 */
internal object StrictCommandJson {
    private const val MAX_DEPTH = 32

    /** Decode wire bytes before JSON validation. A replacement character
     * introduced by the decoder must never become a model ID or argument. */
    fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("응답 UTF-8 형식 오류")
    }

    data class WireLine(val text: String, val bytes: Long)

    /** A complete LF or CRLF line within the remaining *wire-byte* budget.
     * Search only inside the bound, and never decode a partial line. */
    fun readWireLine(source: BufferedSource, remaining: Long): WireLine {
        require(remaining > 0) { "응답 스트림 길이 초과" }
        val newline = source.indexOf('\n'.code.toByte(), 0L, remaining)
        require(newline >= 0) { "응답 스트림 줄 미완료 또는 길이 초과" }
        val text = decodeUtf8(source.readByteArray(newline)).removeSuffix("\r")
        source.skip(1L)
        return WireLine(text, newline + 1L)
    }

    fun objectValue(text: String, maxChars: Int): JSONObject {
        require(text.length in 1..maxChars) { "JSON 길이 초과 또는 빈 응답" }
        Scanner(text).checkObject()
        return JSONObject(text)
    }

    /** Validate the original array root before constructing any enclosing object.
     * A synthetic JSON prefix/suffix would accept trailing object members that
     * were never part of the supplied array. */
    fun arrayValue(text: String, maxChars: Int): JSONArray {
        require(text.length in 1..maxChars) { "JSON 길이 초과 또는 빈 응답" }
        Scanner(text).checkArray()
        return JSONArray(text)
    }

    private class Scanner(private val text: String) {
        private var i = 0
        private fun invalid(): Nothing = throw IllegalArgumentException("JSON 형식 또는 중복 키 오류")
        private fun peek(): Char? = text.getOrNull(i)
        private fun whitespace() {
            while (true) when (peek()) {
                ' ', '\t', '\r', '\n' -> i++
                else -> return
            }
        }
        private fun take(c: Char): Boolean {
            if (peek() != c) return false
            i++
            return true
        }
        private fun need(c: Char) { if (!take(c)) invalid() }
        fun checkObject() {
            whitespace()
            objectBody(1)
            whitespace()
            if (i != text.length) invalid()
        }
        fun checkArray() {
            whitespace()
            arrayBody(1)
            whitespace()
            if (i != text.length) invalid()
        }
        private fun objectBody(depth: Int) {
            if (depth > MAX_DEPTH) invalid()
            need('{'); whitespace()
            if (take('}')) return
            val names = HashSet<String>()
            while (true) {
                val name = string()
                if (!names.add(name)) invalid()
                whitespace(); need(':'); whitespace()
                value(depth); whitespace()
                if (take('}')) return
                need(','); whitespace()
            }
        }
        private fun arrayBody(depth: Int) {
            if (depth > MAX_DEPTH) invalid()
            need('['); whitespace()
            if (take(']')) return
            while (true) {
                value(depth); whitespace()
                if (take(']')) return
                need(','); whitespace()
            }
        }
        private fun value(depth: Int) {
            when (peek()) {
                '{' -> objectBody(depth + 1)
                '[' -> arrayBody(depth + 1)
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                '-' -> number()
                else -> if (peek()?.let { it in '0'..'9' } == true) number() else invalid()
            }
        }
        private fun literal(word: String) {
            if (!text.startsWith(word, i)) invalid()
            i += word.length
        }
        private fun string(): String {
            need('"')
            val result = StringBuilder()
            while (true) {
                val c = peek() ?: invalid()
                i++
                if (c == '"') {
                    // Reject unpaired UTF-16 surrogates rather than allow different
                    // decoders/UTF-8 encoders to reinterpret the same key or value.
                    var j = 0
                    while (j < result.length) {
                        val ch = result[j++]
                        if (ch.isHighSurrogate()) {
                            if (j == result.length || !result[j++].isLowSurrogate()) invalid()
                        } else if (ch.isLowSurrogate()) invalid()
                    }
                    return result.toString()
                }
                if (c < ' ') invalid()
                if (c != '\\') { result.append(c); continue }
                val escape = peek() ?: invalid()
                i++
                result.append(when (escape) {
                    '"', '\\', '/' -> escape
                    'b' -> '\b'
                    'f' -> '\u000c'
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    'u' -> {
                        var code = 0
                        repeat(4) {
                            val hex = peek() ?: invalid()
                            i++
                            code = code * 16 + when (hex) {
                                in '0'..'9' -> hex - '0'
                                in 'a'..'f' -> hex - 'a' + 10
                                in 'A'..'F' -> hex - 'A' + 10
                                else -> invalid()
                            }
                        }
                        code.toChar()
                    }
                    else -> invalid()
                })
            }
        }
        private fun digits() {
            val start = i
            while (peek()?.let { it in '0'..'9' } == true) i++
            if (i == start) invalid()
        }
        private fun number() {
            val start = i
            take('-')
            if (!take('0')) {
                if (peek()?.let { it in '1'..'9' } != true) invalid()
                digits()
            }
            if (take('.')) digits()
            if (take('e') || take('E')) {
                if (!take('+')) take('-')
                digits()
            }
            if (text.substring(start, i).toDoubleOrNull()?.isFinite() != true) invalid()
        }
    }
}
