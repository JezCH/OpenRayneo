// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/** Worker-only model file checks. A matching length is not proof of matching bytes. */
internal object ModelFileIntegrity {
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun matches(file: File, size: Long, hash: String): Boolean =
        file.isFile && size > 0 && file.length() == size && sha256(file) == hash

    data class Expected(val size: Long, val hash: String)

    fun describe(file: File): Expected {
        check(file.isFile && file.length() > 0) { "모델 원본이 없습니다: ${file.name}" }
        return Expected(file.length(), sha256(file))
    }

    fun matches(file: File, expected: Expected) = matches(file, expected.size, expected.hash)

    /** Keep existing backup bytes if they differ. Only publish a newly verified copy. */
    fun copyBackup(source: File, target: File, expected: Expected, copied: (Int) -> Unit) {
        if (target.exists()) {
            check(matches(target, expected)) { "공용 폴더의 기존 모델이 원본과 다릅니다: ${target.name} · 두 파일 모두 보존" }
            return
        }
        val part = File.createTempFile("model-", ".part", target.parentFile)
        try {
            source.inputStream().use { input -> part.outputStream().use { output ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    copied(count)
                }
            } }
            check(matches(part, expected)) { "모델 복사 무결성 오류: ${source.name}" }
            // No REPLACE_EXISTING: an independently created backup must not be overwritten.
            Files.move(part.toPath(), target.toPath())
        } finally { part.delete() }
    }
}
