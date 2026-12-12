// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** Translate instruction-only external skill definitions into local editable drafts.
 * Import never writes a rule, grants sharing, or registers an executable tool. */
internal object ScopedRuleImport {
    const val MAX_CHARS = 32_768
    data class Draft(val name: String, val description: String, val instruction: String)
    data class Preview(val drafts: List<Draft>, val skipped: Int)

    fun parse(raw: String): Preview {
        require(raw.length in 1..MAX_CHARS) { "스킬 설정 길이를 확인하세요." }
        try {
            val clean = raw.trim()
            // The existing strict object scanner also validates nested array grammar.
            val wrapped = clean.startsWith("[")
            val root = StrictCommandJson.objectValue(if (wrapped) "{\"skills\":$clean}" else clean, MAX_CHARS + 12)
            val rows = if (wrapped || root.has("skills")) {
                require(root.keys().asSequence().toSet() == setOf("skills"))
                root.getJSONArray("skills")
            } else JSONArray().put(root)
            require(rows.length() in 1..ScopedRulePolicy.MAX_RULES)
            val drafts = mutableListOf<Draft>()
            var skipped = 0
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                require(!row.has("enabled") || row.opt("enabled") is Boolean)
                // Never reinterpret a callable configuration as an instruction-only rule.
                if (row.opt("enabled") == false || listOf("webhookUrl", "url", "method",
                        "headers", "parameters", "inputSchema", "command", "args", "env").any { row.has(it) }) {
                    skipped++
                    continue
                }
                require(row.keys().asSequence().all { it in setOf("name", "description", "instructions", "prompt", "enabled") })
                fun field(key: String): String? = if (!row.has(key)) null else
                    (row.opt(key) as? String ?: error("문자열 설정 필요")).trim()
                val name = field("name") ?: "스킬 ${i + 1}"
                require(name.length in 1..128 && name.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
                val description = field("description").orEmpty()
                require(description.length <= 500 && description.none { it.isISOControl() && it != '\n' })
                val keys = listOf("instructions", "prompt").filter { row.has(it) }
                require(keys.size == 1)
                val instruction = checkNotNull(field(keys.single()))
                require(instruction.length in 1..ScopedRulePolicy.MAX_INSTRUCTION &&
                    instruction.none { it.isISOControl() && it !in setOf('\n', '\r', '\t') })
                drafts += Draft(name, description, instruction)
            }
            require(drafts.isNotEmpty())
            return Preview(drafts.toList(), skipped)
        } catch (_: Exception) {
            throw IllegalArgumentException("스킬 설정 오류 · 지침형 스킬 1~32개, 지침 250자 이하만 지원합니다. 웹훅·명령 실행은 가져오지 않습니다.")
        }
    }
}
