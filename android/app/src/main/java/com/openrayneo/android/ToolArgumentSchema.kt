// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** Shared subset of the tool argument contract, not a general JSON Schema engine.
 * Local app schemas use a closed type vocabulary. Remote schemas may have
 * additional constraints that the server still has to validate. */
internal object ToolArgumentSchema {
    fun localValue(value: Any?, schema: JSONObject): Boolean {
        val typed = when (schema.optString("type")) {
            "string" -> value is String && value.length <= 16_384
            "integer" -> value is Number && value.toDouble().isFinite() &&
                value.toDouble() % 1.0 == 0.0 && value.toDouble() in -9_007_199_254_740_991.0..9_007_199_254_740_991.0
            "boolean" -> value is Boolean
            "object" -> value is JSONObject && value.toString().length <= 16_384
            "array" -> value is JSONArray && value.length() <= 100 &&
                (0 until value.length()).all { localValue(value.opt(it), schema.getJSONObject("items")) }
            else -> false
        }
        return typed && declaredEnum(value, schema)
    }

    // An advertised choice is a constraint, not merely prompt guidance.
    // Keep JSON types distinct (e.g. true, 1 and "1"), object key order
    // irrelevant, and mathematically equal JSON numbers equivalent.
    fun declaredEnum(value: Any?, schema: JSONObject): Boolean {
        if (!schema.has("enum")) return true
        val choices = schema.optJSONArray("enum") ?: return false
        return (0 until choices.length()).any { equalJson(value, choices.opt(it)) }
    }

    private fun equalJson(a: Any?, b: Any?): Boolean = when {
        a === JSONObject.NULL || b === JSONObject.NULL -> a === JSONObject.NULL && b === JSONObject.NULL
        a is Number && b is Number -> runCatching {
            java.math.BigDecimal(a.toString()).compareTo(java.math.BigDecimal(b.toString())) == 0
        }.getOrDefault(false)
        a is JSONObject && b is JSONObject -> {
            val keys = a.keys().asSequence().toSet()
            keys == b.keys().asSequence().toSet() && keys.all { equalJson(a.opt(it), b.opt(it)) }
        }
        a is JSONArray && b is JSONArray -> a.length() == b.length() &&
            (0 until a.length()).all { equalJson(a.opt(it), b.opt(it)) }
        a is String && b is String -> a == b
        a is Boolean && b is Boolean -> a == b
        else -> false
    }
}
