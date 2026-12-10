// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/** One explicitly selected endpoint and one negotiated session. No retry or implicit fallback. */
internal class RemoteMcpClient(address: String, private val bearer: String) {
    companion object {
        private const val MAX_BYTES = 256 * 1024L
        private const val MAX_TOOLS = 64
        private const val VERSION = "2025-06-18"
        private val VERSIONS = setOf(VERSION, "2025-03-26", "2025-11-25")
        private val JSON = "application/json".toMediaType()
        fun endpoint(address: String): String {
            val text = address.trim()
            require(text.length in 1..2048 && text.none { it.isWhitespace() || it.isISOControl() }) { "MCP 주소를 확인하세요." }
            val uri = URI(text)
            require(uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null) { "전체 MCP 주소를 입력하세요. 주소에 토큰이나 쿼리를 넣지 마세요." }
            require(uri.scheme.equals("https", true) || (uri.scheme.equals("http", true) && uri.host.lowercase() in setOf("localhost", "127.0.0.1"))) {
                "원격 MCP는 HTTPS만 허용합니다. HTTP는 휴대폰 로컬 주소만 가능합니다."
            }
            return text.toHttpUrl().toString()
        }
        fun objectJson(text: String): JSONObject = StrictCommandJson.objectValue(text, 16_384)
    }
    data class Tool(val name: String, val description: String, val schema: String)
    val url = endpoint(address)
    private val pickleBridge = PickleBridgeProtocol.matches(url)
    init { require(bearer.length <= 4096 && bearer.all { it.code in 33..126 }) { "MCP 토큰 형식을 확인하세요." } }
    private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        // OkHttp can otherwise follow a 503 Retry-After: 0 even with connection retries disabled.
        // Every explicit RPC may perform at most one network exchange.
        .addNetworkInterceptor { chain ->
            val sent = checkNotNull(chain.request().tag(AtomicBoolean::class.java))
            if (!sent.compareAndSet(false, true)) throw IOException("MCP 자동 재호출 차단")
            chain.proceed(chain.request())
        }.build()
    @Volatile private var closed = false
    private var active: Call? = null
    private var protocol: String? = null
    private var session: String? = null
    private var catalog: Map<String, Tool> = emptyMap()

    @Synchronized fun close() {
        closed = true
        active?.cancel()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }

    @Synchronized private fun begin(request: Request): Call {
        check(!closed && active == null) { "MCP 연결이 종료되었거나 사용 중입니다." }
        return http.newCall(request).also { active = it }
    }
    @Synchronized private fun finished(call: Call) { if (active === call) active = null }

    /** Pickle bridge uses POST JSON rather than credentials in the URL. Follow only
     * the Google ContentService result redirect, with a fresh credential-free GET. */
    private fun pickleRpc(name: String, args: JSONObject): JSONObject {
        val payload = PickleBridgeProtocol.request(name, args, bearer)
        var request = Request.Builder().url(url).header("Accept", "application/json")
            .tag(AtomicBoolean::class.java, AtomicBoolean(false))
            .post(payload.toString().toRequestBody(JSON)).build()
        repeat(2) { index ->
            val call = begin(request)
            try {
                call.execute().use { response ->
                    if (response.code == 302 || response.code == 303) {
                        check(index == 0) { "피클 응답 리디렉션 반복" }
                        val location = response.header("Location") ?: error("피클 응답 위치 없음")
                        val target = response.request.url.resolve(location) ?: error("피클 응답 위치 오류")
                        check(PickleBridgeProtocol.resultRedirect(target)) { "피클 응답 위치 허용 범위 밖" }
                        request = Request.Builder().url(target).header("Accept", "application/json")
                            .tag(AtomicBoolean::class.java, AtomicBoolean(false)).get().build()
                    } else {
                        check(response.isSuccessful) { "피클 HTTP 오류 · 자동 재전송하지 않습니다." }
                        check(response.header("Content-Type").orEmpty().substringBefore(';').trim()
                            .equals("application/json", ignoreCase = true)) { "피클 JSON 응답 미확인" }
                        val source = checkNotNull(response.body).source()
                        check(!source.request(MAX_BYTES + 1)) { "피클 응답 길이 초과" }
                        return StrictCommandJson.objectValue(source.readUtf8(), MAX_BYTES.toInt())
                    }
                }
            } finally { finished(call) }
        }
        error("피클 응답 미확인 · 자동 재전송하지 않습니다.")
    }

    private fun rpc(method: String, params: JSONObject, notification: Boolean = false): JSONObject? {
        val id = UUID.randomUUID().toString()
        val body = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)
        if (!notification) body.put("id", id)
        val request = Request.Builder().url(url).header("Accept", "application/json, text/event-stream")
            .tag(AtomicBoolean::class.java, AtomicBoolean(false))
            .apply {
                if (bearer.isNotEmpty()) header("Authorization", "Bearer $bearer")
                protocol?.let { header("MCP-Protocol-Version", it) }
                session?.let { header("Mcp-Session-Id", it) }
            }.post(body.toString().toRequestBody(JSON)).build()
        val call = begin(request)
        try {
            call.execute().use { response ->
                check(response.isSuccessful) { "MCP HTTP ${response.code} · 자동 재호출하지 않습니다." }
                val returnedSession = response.header("Mcp-Session-Id")
                if (returnedSession != null) {
                    require(returnedSession.length in 1..256 && returnedSession.all { it.code in 33..126 }) { "MCP 세션 형식 오류" }
                    if (method == "initialize") session = returnedSession
                    else check(returnedSession == session) { "MCP 세션 변경 · 다시 연결하세요." }
                }
                if (notification) {
                    check(response.code == 202 || response.code == 204) { "MCP 초기화 알림 미확인" }
                    return null
                }
                val source = checkNotNull(response.body).source()
                val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                fun result(message: JSONObject): JSONObject? {
                    check(message.optString("jsonrpc") == "2.0") { "MCP 응답 형식 오류" }
                    if (!message.has("id") && message.optString("method").startsWith("notifications/")) return null
                    check(message.opt("id") == id) { "MCP 응답 ID 불일치" }
                    check(!message.has("error")) { "MCP 서버가 오류를 반환했습니다. 자동 재호출하지 않습니다." }
                    return message.optJSONObject("result") ?: error("MCP 결과 객체 없음")
                }
                if (type == "application/json") {
                    check(!source.request(MAX_BYTES + 1)) { "MCP 응답 길이 초과" }
                    return result(StrictCommandJson.objectValue(source.readUtf8(), MAX_BYTES.toInt())) ?: error("MCP 응답 없음")
                }
                check(type == "text/event-stream") { "지원되지 않는 MCP 응답 형식" }
                var remaining = MAX_BYTES
                val data = StringBuilder()
                while (!source.exhausted()) {
                    check(remaining > 0) { "MCP 스트림 길이 초과" }
                    val line = source.readUtf8LineStrict(remaining)
                    remaining -= line.toByteArray(Charsets.UTF_8).size + 2L
                    check(remaining >= 0) { "MCP 스트림 길이 초과" }
                    if (line.isEmpty()) {
                        if (data.isNotEmpty()) {
                            val message = StrictCommandJson.objectValue(data.toString(), MAX_BYTES.toInt())
                            data.setLength(0)
                            result(message)?.let { return it }
                        }
                    } else if (line.startsWith("data:")) {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.substring(5).removePrefix(" "))
                    }
                }
                error("MCP 스트림이 응답 전에 종료됨")
            }
        } finally { finished(call) }
    }

    /** Handshake then bounded pagination; reject a changed/ambiguous name rather than overwrite it. */
    fun discover(): List<Tool> {
        check(protocol == null)
        if (pickleBridge) {
            PickleBridgeProtocol.verifyPing(pickleRpc("ping", JSONObject()))
            return PickleBridgeProtocol.tools().also { catalog = it.associateBy { tool -> tool.name } }
        }
        val init = checkNotNull(rpc("initialize", JSONObject().put("protocolVersion", VERSION)
            .put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "EDITH").put("version", "1.0"))))
        val negotiated = init.getString("protocolVersion")
        check(negotiated in VERSIONS) { "지원하지 않는 MCP 버전입니다." }
        check(init.optJSONObject("capabilities")?.optJSONObject("tools") != null) { "서버가 MCP 도구 기능을 제공하지 않습니다." }
        protocol = negotiated
        rpc("notifications/initialized", JSONObject(), notification = true)
        val found = linkedMapOf<String, Tool>()
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        repeat(8) {
            val params = JSONObject().apply { cursor?.let { put("cursor", it) } }
            val response = checkNotNull(rpc("tools/list", params))
            val rows = response.getJSONArray("tools")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val name = row.getString("name")
                require(name.length in 1..128 && name.none { it.isWhitespace() || it.isISOControl() } && name !in found) { "MCP 도구 이름 중복 또는 형식 오류" }
                val schema = row.getJSONObject("inputSchema")
                require(schema.optString("type") == "object" && schema.toString().length <= 8192) { "지원하지 않는 MCP 도구 규격" }
                check(found.size < MAX_TOOLS) { "MCP 도구 목록 상한 초과" }
                found[name] = Tool(name, row.optString("description").take(1000), schema.toString())
            }
            cursor = if (response.has("nextCursor") && !response.isNull("nextCursor")) response.getString("nextCursor") else null
            if (cursor == null) {
                catalog = found.toMap()
                return found.values.toList()
            }
            check(cursor!!.length in 1..2048 && seen.add(cursor!!)) { "MCP 목록 페이지 반복 오류" }
        }
        error("MCP 목록 페이지 상한 초과")
    }

    /** Reject unknown fields and missing required fields for the reviewed schema. The server
     * still validates its full JSON Schema; no assertion that this is a general schema engine. */
    fun validate(tool: Tool, args: JSONObject) {
        if (pickleBridge) {
            PickleBridgeProtocol.validate(tool.name, args)
            PickleBridgeProtocol.validateEndpoint(tool.name, args, url)
            return
        }
        val schema = JSONObject(tool.schema)
        val properties = schema.optJSONObject("properties")
        val required = schema.optJSONArray("required") ?: JSONArray()
        require(args.toString().length <= 8192) { "인자 길이 초과" }
        require((0 until required.length()).all { args.has(required.getString(it)) }) { "필수 인자가 누락되었습니다." }
        require(args.keys().asSequence().all { properties?.has(it) == true }) { "도구 규격에 없는 인자가 있습니다." }
        for (key in args.keys().asSequence()) {
            val field = properties?.optJSONObject(key) ?: continue
            val value = args.opt(key)
            val valid = when (field.optString("type")) {
                "string" -> value is String
                "boolean" -> value is Boolean
                "integer" -> value is Number && value.toDouble().isFinite() && value.toDouble() % 1.0 == 0.0 &&
                    value.toDouble() in -9_007_199_254_740_991.0..9_007_199_254_740_991.0
                "number" -> value is Number && value.toDouble().isFinite()
                "object" -> value is JSONObject
                "array" -> value is JSONArray
                "null" -> value == JSONObject.NULL
                else -> true // Complex schema constraints are the remote server's responsibility.
            }
            require(valid) { "인자 형식이 도구 규격과 다릅니다." }
        }
    }
    fun call(tool: Tool, arguments: JSONObject): JSONObject {
        check(catalog[tool.name] == tool) { "MCP 도구 목록이 변경되었습니다." }
        validate(tool, arguments)
        if (pickleBridge) return PickleBridgeProtocol.result(tool.name, arguments, pickleRpc(tool.name, arguments))
        return checkNotNull(rpc("tools/call", JSONObject().put("name", tool.name).put("arguments", arguments)))
    }
}
