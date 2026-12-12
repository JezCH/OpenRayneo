// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * Stateless, JSON-only MCP transport for the already authenticated local Agent.
 * No new listener, provider, or authority. The existing task book owns execution.
 * A tool submission returns its receipt, not a claim that the requested effect happened.
 */
internal object LocalMcpTools {
    private val versions = setOf("2025-03-26", "2025-06-18")
    private const val latest = "2025-06-18"
    private const val taskStatus = "edith_task_status"
    data class Reply(val status: Int, val body: JSONObject? = null)

    private fun rpc(id: Any) = JSONObject().put("jsonrpc", "2.0").put("id", id)
    private fun error(id: Any, code: Int, message: String, http: Int = 200) =
        Reply(http, rpc(id).put("error", JSONObject().put("code", code).put("message", message)))

    private fun definitions(): Map<String, JSONObject> {
        val result = linkedMapOf<String, JSONObject>()
        val all = CompanionTools.definitions()
        for (i in 0 until all.length()) {
            val fn = all.getJSONObject(i).getJSONObject("function")
            val name = fn.getString("name")
            val schema = JSONObject(fn.getJSONObject("parameters").toString())
            if (CompanionTools.mutates(name)) schema.getJSONArray("required").put("request_id")
            result[name] = JSONObject().put("name", name)
                .put("description", fn.getString("description") +
                    " Returns an EDITH task receipt, not verified execution. Read state, phase and result using edith_task_status; never blindly retry.")
                .put("inputSchema", schema)
        }
        result[taskStatus] = JSONObject().put("name", taskStatus)
            .put("description", "Read the existing EDITH task receipt by returned id. Does not execute or retry. Running/approval required is not success; readBack and actual display are separate.")
            .put("inputSchema", JSONObject().put("type", "object").put("additionalProperties", false)
                .put("required", JSONArray(listOf("id")))
                .put("properties", JSONObject().put("id", JSONObject().put("type", "string"))))
        return result
    }

    private fun valid(value: Any?, schema: JSONObject): Boolean = when (schema.optString("type")) {
        "string" -> value is String && value.length <= 16_384
        "boolean" -> value is Boolean
        "integer" -> value is Number && value.toDouble().isFinite() &&
            value.toDouble() % 1.0 == 0.0 && value.toDouble() in -9_007_199_254_740_991.0..9_007_199_254_740_991.0
        "object" -> value is JSONObject && value.toString().length <= 16_384
        "array" -> value is JSONArray && value.length() <= 100 &&
            (0 until value.length()).all { valid(value.opt(it), schema.getJSONObject("items")) }
        else -> false
    }
    private fun validate(args: JSONObject, schema: JSONObject) {
        require(args.toString().length <= 16_384) { "Arguments too large" }
        val required = schema.getJSONArray("required")
        require((0 until required.length()).all { args.has(required.getString(it)) }) { "Missing required argument" }
        val props = schema.getJSONObject("properties")
        require(args.keys().asSequence().all { props.has(it) && valid(args.opt(it), props.getJSONObject(it)) }) { "Arguments do not match schema" }
        if (args.has("request_id")) require(args.getString("request_id").isNotBlank() && args.getString("request_id").length <= 128) { "Invalid request_id" }
    }

    private fun toolResult(value: JSONObject, failed: Boolean): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", value.toString())))
        .put("isError", failed)

    fun handle(httpMethod: String, version: String?, body: JSONObject,
               submit: (String, JSONObject) -> JSONObject, lookup: (String) -> JSONObject): Reply {
        if (httpMethod != "POST") return Reply(405, JSONObject().put("error", "Only JSON POST is supported"))
        if (version != null && version !in versions) return error(JSONObject.NULL, -32600, "Unsupported protocol version", 400)
        val id = body.opt("id") ?: JSONObject.NULL
        val method = body.opt("method") as? String
        if (body.optString("jsonrpc") != "2.0" || method.isNullOrBlank() ||
            body.has("id") && id !is String && (id !is Number || !id.toDouble().isFinite() || id.toDouble() % 1.0 != 0.0))
            return error(JSONObject.NULL, -32600, "Invalid JSON-RPC request", 400)
        // Notifications cannot execute a tool: no request id means no reply.
        if (!body.has("id")) return if (method == "notifications/initialized" || method == "notifications/cancelled")
            Reply(202) else Reply(400, JSONObject().put("error", "Unsupported notification"))
        val params = if (!body.has("params")) JSONObject() else body.optJSONObject("params")
            ?: return error(id, -32602, "Expected object params")
        val result = when (method) {
            "initialize" -> {
                val requested = params.opt("protocolVersion") as? String
                    ?: return error(id, -32602, "protocolVersion required")
                JSONObject().put("protocolVersion", if (requested in versions) requested else latest)
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    .put("serverInfo", JSONObject().put("name", "EDITH local Agent").put("version", "1.0"))
                    .put("instructions", "Use only explicitly requested tools. Results are task receipts; poll edith_task_status for actual results. Phone approval and device verification remain required. No automatic retry.")
            }
            "ping" -> JSONObject()
            "tools/list" -> {
                if (params.has("cursor")) return error(id, -32602, "No further page")
                JSONObject().put("tools", JSONArray(definitions().values.toList()))
            }
            "tools/call" -> {
                val name = params.opt("name") as? String ?: return error(id, -32602, "Tool name required")
                val schema = definitions()[name]?.getJSONObject("inputSchema")
                    ?: return error(id, -32602, "Unknown tool")
                val args = if (params.has("arguments")) params.optJSONObject("arguments")
                    ?: return error(id, -32602, "Arguments must be an object") else JSONObject()
                try {
                    validate(args, schema)
                    val value = if (name == taskStatus) {
                        val taskId = args.getString("id")
                        require(taskId.isNotBlank() && taskId.length <= 256) { "Invalid task id" }
                        lookup(taskId)
                    } else submit(name, args)
                    toolResult(value, value.optString("state") in setOf("failed", "cancelled", "outcome_unknown") ||
                        value.optString("phase") in setOf("not_executed", "outcome_unknown", "failed"))
                } catch (failure: Exception) {
                    // Do not echo untrusted arguments or internal exception messages.
                    toolResult(JSONObject().put("error", "Tool rejected or result unconfirmed. Check EDITH task queue; do not blindly retry."), true)
                }
            }
            else -> return error(id, -32601, "Method not found")
        }
        return Reply(200, rpc(id).put("result", result))
    }
}
