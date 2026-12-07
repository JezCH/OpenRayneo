// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Request
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit provider metadata read only; never probes inference or changes the selected model. */
internal object ApiModelCatalog {
    private const val MAX_BYTES = 2 * 1024 * 1024L
    private const val MAX_IDS = 2000

    fun endpoint(address: String, key: String): String =
        MobileModelEndpoint.resolve(address, key).removeSuffix("/chat/completions") + "/models"

    fun parse(raw: String): List<String> {
        val rows = StrictCommandJson.objectValue(raw, MAX_BYTES.toInt()).optJSONArray("data")
            ?: throw IllegalArgumentException("모델 목록 형식 오류")
        val ids = linkedSetOf<String>()
        for (i in 0 until rows.length()) {
            val id = rows.optJSONObject(i)?.opt("id") as? String ?: continue
            if (id.length !in 1..256 || id != id.trim() ||
                id.any { it.isWhitespace() || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } ||
                id != id.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)) continue
            ids.add(id)
            require(ids.size <= MAX_IDS) { "모델 목록 상한 초과" }
        }
        return ids.toList()
    }

    suspend fun list(address: String, key: String): List<String> {
        require(address.length in 1..2048 && key.length <= 4096 && key.all { it.code in 33..126 })
        val url = endpoint(address, key)
        val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val sent = checkNotNull(chain.request().tag(AtomicBoolean::class.java))
                check(sent.compareAndSet(false, true)) { "모델 목록 자동 재호출 차단" }
                chain.proceed(chain.request())
            }.build()
        val request = Request.Builder().url(url).get().header("Accept", "application/json")
            .tag(AtomicBoolean::class.java, AtomicBoolean(false))
            .apply { if (key.isNotEmpty()) header("Authorization", "Bearer $key") }.build()
        val call = http.newCall(request)
        fun close() {
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    close()
                    continuation.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            check(it.isSuccessful) { "모델 목록 HTTP 오류" }
                            val source = checkNotNull(it.body).source()
                            require(!source.request(MAX_BYTES + 1)) { "모델 목록 응답 크기 초과" }
                            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT)
                                .decode(ByteBuffer.wrap(source.readByteArray())).toString()
                            parse(text)
                        }
                    }
                    close()
                    continuation.resumeWith(result)
                }
            })
        }
    }
}
