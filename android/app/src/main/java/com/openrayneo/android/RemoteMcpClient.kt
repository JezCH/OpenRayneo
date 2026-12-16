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
internal class RemoteMcpClient(address: String, private val bearer: String, private val webhook: Tool? = null) {
    companion object {
        private const val MAX_BYTES = 256 * 1024L
        private const val MAX_TOOLS = 64
        private const val VERSION = "2025-06-18"
        private val VERSIONS = setOf(VERSION, "2025-03-26", "2025-11-25")
        private val JSON = "application/json".toMediaType()
        fun endpoint(address: String): String {
            val text = address.trim()
            require(text.length in 1..2048 && text.none { it.isWhitespace() || it.isISOControl() }) { "MCP 주소를 확인하세요." }
            val uri = try { URI(text) } catch (_: Exception) { throw IllegalArgumentException("MCP 주소 형식을 확인하세요.") }
            require(uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null) { "전체 MCP 주소를 입력하세요. 주소에 토큰이나 쿼리를 넣지 마세요." }
            require(uri.scheme.equals("https", true) || (uri.scheme.equals("http", true) && uri.host.lowercase() in setOf("localhost", "127.0.0.1"))) {
                "원격 MCP는 HTTPS만 허용합니다. HTTP는 휴대폰 로컬 주소만 가능합니다."
            }
            return try { text.toHttpUrl().toString() } catch (_: Exception) { throw IllegalArgumentException("MCP 주소 형식을 확인하세요.") }
        }
        fun objectJson(text: String): JSONObject = StrictCommandJson.objectValue(text, 16_384)

        const val TAVILY_KEYLESS_URL = "https://mcp.tavily.com/mcp/"
        private const val TAVILY_KEYLESS_HEADER = "X-Tavily-Access-Mode"
        private val TAVILY_KEYLESS_TOOLS = setOf("tavily-search", "tavily-extract")

        const val MAX_IMPORT_CHARS = 32_768
        // Imported definitions are RAM-only connection drafts, not grants or executable skills.
        // Never include credentials or a raw parse exception in a displayed error.
        fun importServers(raw: String): List<ImportedServer> {
            require(raw.length in 1..MAX_IMPORT_CHARS) { "MCP 설정 길이를 확인하세요." }
            val root = try {
                val trimmed = raw.trim()
                if (trimmed.startsWith("[")) JSONObject().put("servers", StrictCommandJson.arrayValue(trimmed, MAX_IMPORT_CHARS))
                else StrictCommandJson.objectValue(trimmed, MAX_IMPORT_CHARS)
            } catch (_: Exception) { throw IllegalArgumentException("MCP 설정 JSON 형식 또는 중복 키 오류") }
            val rows = mutableListOf<Pair<String, JSONObject>>()
            if (raw.trimStart().startsWith("[")) {
                val items = root.getJSONArray("servers")
                require(items.length() in 1..16) { "MCP 서버 설정은 1~16개만 지원합니다." }
                for (i in 0 until items.length()) {
                    val row = items.optJSONObject(i) ?: error("MCP 서버 설정은 객체여야 합니다.")
                    rows += "mcp${i + 1}" to row
                }
            } else {
                val map = if (root.has("mcpServers")) {
                    require(root.length() == 1) { "mcpServers 이외의 최상위 설정은 지원하지 않습니다." }
                    root.optJSONObject("mcpServers") ?: error("mcpServers 형식을 확인하세요.")
                } else root
                require(map.length() in 1..16) { "MCP 서버 설정은 1~16개만 지원합니다." }
                for (name in map.keys().asSequence().sorted()) {
                    rows += name to (map.optJSONObject(name) ?: error("MCP 서버 설정은 객체여야 합니다."))
                }
            }
            val names = mutableSetOf<String>()
            return rows.mapIndexedNotNull { index, (defaultName, row) ->
                try {
                    fun field(key: String): String? = if (!row.has(key)) null else
                        (row.opt(key) as? String ?: error("문자열 설정 필요"))
                    fun flag(key: String): Boolean? = if (!row.has(key)) null else
                        (row.opt(key) as? Boolean ?: error("참/거짓 설정 필요"))
                    val enabled = flag("enabled") ?: true
                    val disabled = flag("disabled") ?: false
                    if (!enabled || disabled) return@mapIndexedNotNull null
                    require(row.keys().asSequence().all { it in setOf("name", "url", "serverUrl", "enabled",
                        "disabled", "token", "apiKey", "headers", "type", "transport") })
                    val name = java.text.Normalizer.normalize(field("name") ?: defaultName, java.text.Normalizer.Form.NFC)
                    require(name.length in 1..64 && name.isNotBlank() && name == name.trim() &&
                        name.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
                    require(names.add(name.lowercase(java.util.Locale.ROOT)))
                    require(listOfNotNull(field("type"), field("transport")).all { it in setOf("http", "streamable-http", "streamable_http") })
                    val addresses = listOfNotNull(field("url"), field("serverUrl"))
                    require(addresses.size == 1)
                    val url = endpoint(addresses.single())
                    val credentials = mutableListOf<String>()
                    listOfNotNull(field("token"), field("apiKey")).filter { it.isNotEmpty() }.forEach {
                        val credential = it.removePrefix("Bearer ")
                        require(credential.isNotEmpty())
                        credentials += credential
                    }
                    var keylessHeader = false
                    if (row.has("headers")) {
                        val headers = row.optJSONObject("headers") ?: error("헤더 형식 오류")
                        for (key in headers.keys()) {
                            val value = headers.opt(key) as? String ?: error("인증 형식 오류")
                            if (key.equals(TAVILY_KEYLESS_HEADER, ignoreCase = true)) {
                                require(!keylessHeader && url == TAVILY_KEYLESS_URL && value == "keyless")
                                keylessHeader = true
                            } else {
                                require(key.equals("Authorization", ignoreCase = true))
                                require(value.startsWith("Bearer ") && value.length > 7)
                                credentials += value.removePrefix("Bearer ")
                            }
                        }
                    }
                    require(credentials.size <= 1 && (!keylessHeader || credentials.isEmpty()))
                    val token = credentials.singleOrNull().orEmpty()
                    validateBearer(token)
                    require(!token.contains("$"+"{") && !token.contains("{{"))
                    ImportedServer(name, url, token)
                } catch (_: Exception) {
                    throw IllegalArgumentException("MCP 설정 ${index + 1}번: 지원하는 HTTP 주소·Bearer 인증 또는 Tavily 무료 모드·이름 형식을 확인하세요. 임의 헤더, 명령 실행, 중복 설정은 지원하지 않습니다.")
                }
            }.also { require(it.isNotEmpty()) { "사용 가능한 활성 MCP 서버가 없습니다." } }
        }

        /** One reviewed POST skill. No automatic probe, invocation or prompt injection.
         * Support only a closed, flat argument schema; do not pretend to validate arbitrary JSON Schema. */
        fun importWebhook(raw: String): WebhookDraft {
            require(raw.length in 1..MAX_IMPORT_CHARS) { "웹훅 설정 길이를 확인하세요." }
            try {
                val clean = raw.trim()
                val root = if (clean.startsWith("[")) JSONObject().put("skills", StrictCommandJson.arrayValue(clean, MAX_IMPORT_CHARS))
                    else StrictCommandJson.objectValue(clean, MAX_IMPORT_CHARS)
                val row = if (root.has("skills")) {
                    require(root.length() == 1)
                    val rows = root.getJSONArray("skills")
                    require(rows.length() == 1)
                    rows.getJSONObject(0)
                } else root
                require(row.keys().asSequence().all { it in setOf("name", "description", "webhookUrl", "url",
                    "method", "headers", "parameters", "inputSchema", "enabled") })
                require(!row.has("enabled") || row.opt("enabled") == true)
                fun field(key: String): String? = if (!row.has(key)) null else
                    (row.opt(key) as? String ?: error("문자열 설정 필요"))
                val name = field("name") ?: error("스킬 이름 필요")
                require(name.length in 1..64 && name.none { it.isWhitespace() || it.isISOControl() ||
                    Character.getType(it) == Character.FORMAT.toInt() })
                val description = field("description").orEmpty()
                require(description.length <= 500)
                require((field("method") ?: "POST").equals("POST", ignoreCase = true))
                val addresses = listOfNotNull(field("webhookUrl"), field("url"))
                require(addresses.size == 1)
                val url = endpoint(addresses.single())
                val headers = if (row.has("headers")) row.getJSONObject("headers") else JSONObject()
                require(headers.length() <= 1)
                val token = headers.keys().asSequence().singleOrNull()?.let { key ->
                    require(key.equals("Authorization", ignoreCase = true))
                    val value = headers.opt(key) as? String ?: error("인증 형식 오류")
                    require(value.startsWith("Bearer ") && value.length > 7)
                    value.removePrefix("Bearer ")
                }.orEmpty()
                validateBearer(token)
                require(!token.contains("$"+"{") && !token.contains("{{"))
                val schemaKeys = listOf("parameters", "inputSchema").filter { row.has(it) }
                require(schemaKeys.size == 1)
                val schema = row.getJSONObject(schemaKeys.single())
                require(schema.toString().length <= 8192 && schema.opt("type") == "object" &&
                    schema.keys().asSequence().all { it in setOf("type", "properties", "required", "additionalProperties", "description") })
                require(!schema.has("additionalProperties") || schema.opt("additionalProperties") == false)
                require(!schema.has("description") || schema.opt("description") is String)
                val properties = schema.getJSONObject("properties")
                require(properties.length() <= 32)
                for (key in properties.keys()) {
                    require(key.length in 1..128 && key.none { it.isISOControl() })
                    val field = properties.getJSONObject(key)
                    require(field.keys().asSequence().all { it in setOf("type", "description") })
                    require(field.opt("type") in setOf("string", "integer", "number", "boolean"))
                    require(!field.has("description") || field.opt("description") is String)
                }
                val required = if (schema.has("required")) schema.getJSONArray("required") else JSONArray()
                val names = (0 until required.length()).map { required.opt(it) as? String ?: error("필수 인자 오류") }
                require(names.distinct().size == names.size && names.all { properties.has(it) })
                schema.put("additionalProperties", false)
                return WebhookDraft(url, token, Tool(name, description, schema.toString()))
            } catch (_: Exception) {
                throw IllegalArgumentException("웹훅 설정 오류 · 활성 POST 스킬 1개, HTTPS/로컬 HTTP, Bearer 인증 및 단순 객체 입력 규격만 지원합니다.")
            }
        }

        private fun validateBearer(value: String) {
            require(value.length <= 4096 && value.all { it.code in 33..126 }) { "MCP 토큰 형식을 확인하세요." }
        }
    }
    class ImportedServer(val name: String, val url: String, val token: String) {
        override fun toString(): String = "Imported MCP connection draft"
    }
    class WebhookDraft(val url: String, val token: String, val tool: Tool) {
        override fun toString(): String = "Reviewed webhook draft"
    }
    data class Tool(val name: String, val description: String, val schema: String)
    val isWebhook: Boolean get() = webhook != null
    val url = endpoint(address)
    private val pickleBridge = !isWebhook && PickleBridgeProtocol.matches(url)
    // Keyless is confined to the exact documented endpoint; never combine with account credentials.
    private val tavilyKeyless = !isWebhook && url == TAVILY_KEYLESS_URL && bearer.isEmpty()
    init { validateBearer(bearer) }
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
    private var catalog: Map<String, Tool> = webhook?.let { mapOf(it.name to it) } ?: emptyMap()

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
                        return StrictCommandJson.objectValue(StrictCommandJson.decodeUtf8(source.readByteArray()), MAX_BYTES.toInt())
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
                if (tavilyKeyless) header(TAVILY_KEYLESS_HEADER, "keyless")
                else if (bearer.isNotEmpty()) header("Authorization", "Bearer $bearer")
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
                    return result(StrictCommandJson.objectValue(StrictCommandJson.decodeUtf8(source.readByteArray()), MAX_BYTES.toInt())) ?: error("MCP 응답 없음")
                }
                check(type == "text/event-stream") { "지원되지 않는 MCP 응답 형식" }
                var remaining = MAX_BYTES
                val data = StringBuilder()
                while (!source.exhausted()) {
                    check(remaining > 0) { "MCP 스트림 길이 초과" }
                    val wire = StrictCommandJson.readWireLine(source, remaining)
                    remaining -= wire.bytes
                    val line = wire.text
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
        check(protocol == null && !closed && !isWebhook)
        if (pickleBridge) return refreshCatalog()
        val init = checkNotNull(rpc("initialize", JSONObject().put("protocolVersion", VERSION)
            .put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "EDITH").put("version", "1.0"))))
        val negotiated = init.getString("protocolVersion")
        check(negotiated in VERSIONS) { "지원하지 않는 MCP 버전입니다." }
        check(init.optJSONObject("capabilities")?.optJSONObject("tools") != null) { "서버가 MCP 도구 기능을 제공하지 않습니다." }
        protocol = negotiated
        rpc("notifications/initialized", JSONObject(), notification = true)
        return refreshCatalog()
    }

    /** Explicit refresh of the negotiated session. Discard the old catalog
     * before I/O; publish only the complete validated replacement. */
    fun refreshCatalog(): List<Tool> {
        check((protocol != null || pickleBridge) && !closed && !isWebhook) { "MCP 연결을 먼저 확인하세요." }
        catalog = emptyMap()
        if (pickleBridge) {
            PickleBridgeProtocol.verifyPing(pickleRpc("ping", JSONObject()))
            return PickleBridgeProtocol.tools().also { catalog = it.associateBy { tool -> tool.name } }
        }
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
                if (tavilyKeyless && name !in TAVILY_KEYLESS_TOOLS) continue
                val schema = row.getJSONObject("inputSchema")
                require(schema.optString("type") == "object" && schema.toString().length <= 8192) { "지원하지 않는 MCP 도구 규격" }
                check(found.size < MAX_TOOLS) { "MCP 도구 목록 상한 초과" }
                found[name] = Tool(name, row.optString("description").take(1000), schema.toString())
            }
            cursor = if (response.has("nextCursor") && !response.isNull("nextCursor")) response.getString("nextCursor") else null
            if (cursor == null) {
                check(!tavilyKeyless || found.isNotEmpty()) { "Tavily 무료 검색 도구 미확인" }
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
        require(ToolArgumentSchema.declaredEnum(args, schema)) { "허용된 도구 인자 조합이 아닙니다." }
        for (key in args.keys().asSequence()) {
            val definition = properties?.opt(key)
            // Boolean schemas are valid JSON Schema; false cannot admit a value.
            if (definition == true) continue
            val field = definition as? JSONObject ?: error("지원하지 않는 MCP 인자 규격")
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
            require(valid && ToolArgumentSchema.declaredEnum(value, field)) { "인자 형식 또는 허용 값이 도구 규격과 다릅니다." }
        }
    }
    fun call(tool: Tool, arguments: JSONObject, watchAllowed: (() -> Boolean)? = null,
             watchCheckpoint: ((JSONObject) -> Unit)? = null): JSONObject {
        check(catalog[tool.name] == tool) { "MCP 도구 목록이 변경되었습니다." }
        validate(tool, arguments)
        if (pickleBridge && tool.name == PickleBridgeProtocol.WATCH) {
            val allowed = checkNotNull(watchAllowed) { "추적 실행 권한이 없습니다." }
            val checkpoint = checkNotNull(watchCheckpoint) { "추적 관측 저장 경로가 없습니다." }
            return PickleBridgeProtocol.watch(arguments, url, allowed, { statusArgs ->
                PickleBridgeProtocol.result("pickle_status", statusArgs, pickleRpc("pickle_status", statusArgs))
            }, checkpoint)
        }
        if (pickleBridge) return PickleBridgeProtocol.result(tool.name, arguments, pickleRpc(tool.name, arguments))
        return if (isWebhook) callWebhook(arguments)
            else checkNotNull(rpc("tools/call", JSONObject().put("name", tool.name).put("arguments", arguments)))
    }

    private fun callWebhook(arguments: JSONObject): JSONObject {
        val request = Request.Builder().url(url)
            .tag(AtomicBoolean::class.java, AtomicBoolean(false))
            .apply { if (bearer.isNotEmpty()) header("Authorization", "Bearer $bearer") }
            .post(arguments.toString().toRequestBody(JSON)).build()
        val call = begin(request)
        try {
            call.execute().use { response ->
                val result = JSONObject().put("httpStatus", response.code).put("isError", !response.isSuccessful)
                val body = response.body
                val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                if (body != null && (type.startsWith("text/") || type == "application/json" || type.endsWith("+json"))) {
                    val source = body.source()
                    if (source.request(16_385)) result.put("bodyOmitted", "응답 크기 제한")
                    else {
                        val decoded = runCatching { StrictCommandJson.decodeUtf8(source.readByteArray()) }.getOrNull()
                        if (decoded == null) result.put("bodyOmitted", "UTF-8 형식 미확인")
                        else {
                            val redacted = if (bearer.isEmpty()) decoded else decoded.replace(bearer, "[인증 정보 제외]")
                            val preview = redacted.take(4096).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
                            result.put("body", preview).put("bodyTruncated", redacted.length > preview.length)
                        }
                    }
                } else result.put("bodyOmitted", "지원되지 않는 응답 형식 또는 본문 없음")
                // HTTP status and body are remote reports, not independent effect evidence.
                return JSONObject().put("isError", !response.isSuccessful).put("structuredContent", result)
            }
        } finally { finished(call) }
    }
}

