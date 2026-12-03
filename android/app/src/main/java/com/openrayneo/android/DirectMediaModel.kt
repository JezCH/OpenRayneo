// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Context
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Explicit model preparation; no audio or transcript is sent to the network. */
internal object DirectMediaModel {
    private const val REVISION = "4c4370b31f13ccac4ac71133e3a0967c88cc792c"
    private const val BYTES = 1348432160L
    private const val SHA256 = "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942"
    private const val NAME = "Hy-MT3-1.8B-Q4_K_M.gguf"
    private val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).build()

    @Volatile private var activeCall: okhttp3.Call? = null
    fun cancelDownload() { activeCall?.cancel() }

    private fun verified(file: File, cancelled: () -> Boolean): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                check(!cancelled()) { "번역 모델 검증 취소" }
                val count = input.read(buffer)
                if (count < 0) break
                bytes += count
                if (bytes > BYTES) return false
                digest.update(buffer, 0, count)
            }
        }
        check(!cancelled()) { "번역 모델 검증 취소" }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return bytes == BYTES && file.length() == BYTES && hash == SHA256
    }

    fun prepare(context: Context, cancelled: () -> Boolean,
                progress: (LocalMediaTranslationPhase, Long, Long) -> Unit): String {
        check(BuildConfig.DIRECT_MT_ENABLED) { "직접 번역 네이티브 빌드가 필요합니다" }
        val folder = File(context.noBackupFilesDir, "direct-mt/$REVISION")
        check(folder.isDirectory || folder.mkdirs()) { "번역 모델 폴더 생성 실패" }
        val target = File(folder, NAME)
        // Size alone is not an integrity check: a damaged same-length cache
        // must never enter the native runtime. Keep the old file until a new
        // complete, verified private cache is ready for atomic replacement.
        if (target.isFile && target.length() == BYTES && verified(target, cancelled))
            return target.absolutePath
        check(!cancelled()) { "번역 모델 준비 취소" }
        if (folder.usableSpace < BYTES + 64L * 1024 * 1024) throw IOException("번역 모델 저장공간 부족")
        val partial = File(folder, "$NAME.part")
        val url = "https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/resolve/$REVISION/$NAME"
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        var reported = 0L
        progress(LocalMediaTranslationPhase.DOWNLOADING, 0, BYTES)
        val call = client.newCall(Request.Builder().url(url).build())
        activeCall = call
        try {
            if (cancelled()) call.cancel()
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("번역 모델 HTTP " + response.code)
                checkNotNull(response.body).byteStream().use { input ->
                    partial.outputStream().buffered().use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            check(!cancelled()) { "번역 모델 준비 취소" }
                            val count = input.read(buffer)
                            if (count < 0) break
                            received += count
                            if (received > BYTES) throw IOException("번역 모델 크기 불일치")
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            if (received - reported >= 4L * 1024 * 1024) {
                                reported = received
                                progress(LocalMediaTranslationPhase.DOWNLOADING, received, BYTES)
                            }
                        }
                    }
                }
            }
            check(!cancelled()) { "번역 모델 준비 취소" }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (received != BYTES || hash != SHA256) throw IOException("번역 모델 무결성 불일치")
            if (!partial.renameTo(target)) throw IOException("번역 모델 저장 실패")
            progress(LocalMediaTranslationPhase.DOWNLOADING, BYTES, BYTES)
            return target.absolutePath
        } finally {
            activeCall = null
            partial.delete()
        }
    }
}
