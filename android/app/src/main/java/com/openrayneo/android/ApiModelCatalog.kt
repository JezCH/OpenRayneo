// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.OkHttpClient
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Request
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit provider metadata read only; never probes inference or changes the selected model. */
internal object ApiModelCatalog {
    private const val MAX_BYTES = 2 * 1024 * 1024L
    private const val MAX_IDS = 2000
    private const val MAX_KEY_BYTES = 64 * 1024L

    fun endpoint(address: String, key: String): String =
        MobileModelEndpoint.resolve(address, key).removeSuffix("/chat/completions") + "/models"

    fun parse(raw: String): List<String> {
        val rows = StrictCommandJson.objectValue(raw, MAX_BYTES.toInt()).optJSONArray("data")
            ?: throw IllegalArgumentException("모델 목록 형식 오류")
        val ids = linkedSetOf<String>()
        for (i in 0 until rows.length()) {
            val id = rows.optJSONObject(i)?.opt("id") as? String ?: continue
            if (!AiModelSelection.validModelId(id)) continue
            ids.add(id)
            require(ids.size <= MAX_IDS) { "모델 목록 상한 초과" }
        }
        return ids.toList()
    }

    data class OpenRouterDaily(val used: Int, val limit: Int, val remaining: Int)
    data class OpenRouterKeyState(val freeTierHistory: Boolean?, val daily: OpenRouterDaily?) {
        fun summary(): String {
            val history = when (freeTierHistory) {
                true -> "충전 이력 없음"
                false -> "충전 이력 있음"
                null -> "충전 이력 미확인"
            }
            val allowance = daily?.let { "UTC 일일 무료 요청 잔여 ${it.remaining}/${it.limit} · 사용 ${it.used}" }
                ?: "일일 무료 요청 잔여량 미확인"
            return "$history · $allowance"
        }
    }

    fun openRouterKeyEndpoint(address: String, key: String): String? {
        if (key.length !in 1..4096 || key.any { it.code !in 33..126 }) return null
        val uri = runCatching { java.net.URI(MobileModelEndpoint.resolve(address, key)) }.getOrNull() ?: return null
        return if (uri.scheme.equals("https", ignoreCase = true) && uri.host.equals("openrouter.ai", ignoreCase = true) &&
            uri.port in setOf(-1, 443) && uri.rawPath == "/api/v1/chat/completions") "https://openrouter.ai/api/v1/key" else null
    }

    private fun count(value: Any?): Int? {
        val n = (value as? Number)?.toDouble() ?: return null
        return n.takeIf { it.isFinite() && it in 0.0..Int.MAX_VALUE.toDouble() && it % 1.0 == 0.0 }?.toInt()
    }

    fun parseOpenRouterKey(raw: String): OpenRouterKeyState {
        val data = StrictCommandJson.objectValue(raw, MAX_KEY_BYTES.toInt()).optJSONObject("data")
            ?: throw IllegalArgumentException("계정 응답 형식 오류")
        val daily = data.optJSONObject("free_model_daily_requests")?.let { row ->
            val used = count(row.opt("used"))
            val limit = count(row.opt("limit"))
            val remaining = count(row.opt("remaining"))
            if (used != null && limit != null && remaining != null && remaining <= limit)
                OpenRouterDaily(used, limit, remaining) else null
        }
        return OpenRouterKeyState(data.opt("is_free_tier") as? Boolean, daily)
    }

    /** Explicit, read-only account metadata. It neither reserves quota nor runs inference. */
    suspend fun openRouterKey(address: String, key: String): OpenRouterKeyState =
        get(checkNotNull(openRouterKeyEndpoint(address, key)), key, MAX_KEY_BYTES, ::parseOpenRouterKey)

    suspend fun list(address: String, key: String): List<String> {
        require(address.length in 1..2048 && key.length <= 4096 && key.all { it.code in 33..126 })
        return get(endpoint(address, key), key, MAX_BYTES, ::parse)
    }

    private suspend fun <T> get(url: String, key: String, maxBytes: Long, decode: (String) -> T): T {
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
                            require(!source.request(maxBytes + 1)) { "제공자 메타데이터 응답 크기 초과" }
                            decode(StrictCommandJson.decodeUtf8(source.readByteArray()))
                        }
                    }
                    close()
                    continuation.resumeWith(result)
                }
            })
        }
    }
}
