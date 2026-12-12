// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Bounded, lossless import into the existing local manuscript draft. */
internal object TeleprompterTextImport {
    // Match the existing smart-follow UTF-8 limit; allow UTF-16 input overhead.
    const val MAX_TEXT_BYTES = 100_000
    private const val MAX_INPUT_BYTES = MAX_TEXT_BYTES * 2 + 2

    fun read(input: InputStream): String {
        val data = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) {
                val next = input.read()
                if (next < 0) break
                require(data.size() < MAX_INPUT_BYTES) { "파일이 가져오기 한도를 초과했습니다." }
                data.write(next)
            } else {
                require(count <= MAX_INPUT_BYTES - data.size()) { "파일이 가져오기 한도를 초과했습니다." }
                data.write(buffer, 0, count)
            }
        }
        val bytes = data.toByteArray()
        fun prefix(vararg marker: Int) = bytes.size >= marker.size &&
            marker.indices.all { (bytes[it].toInt() and 255) == marker[it] }
        require(!prefix(0xff, 0xfe, 0x00, 0x00) && !prefix(0x00, 0x00, 0xfe, 0xff)) {
            "UTF-32는 지원하지 않습니다. UTF-8로 저장하세요."
        }
        val (charset, offset) = when {
            prefix(0xef, 0xbb, 0xbf) -> Charsets.UTF_8 to 3
            prefix(0xff, 0xfe) -> Charsets.UTF_16LE to 2
            prefix(0xfe, 0xff) -> Charsets.UTF_16BE to 2
            else -> Charsets.UTF_8 to 0
        }
        val text = try {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        } catch (error: CharacterCodingException) {
            throw IllegalArgumentException("텍스트 인코딩을 읽을 수 없습니다. UTF-8 또는 BOM이 있는 UTF-16으로 저장하세요.")
        }
        require(text.isNotBlank()) { "빈 텍스트 파일입니다." }
        require(text.none { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) {
            "지원하지 않는 제어 문자가 포함된 파일입니다."
        }
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_TEXT_BYTES) {
            "원고는 100,000 UTF-8 바이트 이하로 가져오세요."
        }
        return text
    }

    fun title(displayName: String?): String {
        val name = displayName.orEmpty().substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("(?i)\\.(txt|md|markdown)$"), "")
            .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim()
        val end = name.offsetByCodePoints(0, minOf(80, name.codePointCount(0, name.length)))
        return name.substring(0, end).trim().ifBlank { "가져온 원고" }
    }
}
