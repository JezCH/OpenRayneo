// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject

/** Historical observations only. Reuse the existing allowlisted journal;
 * do not reinterpret observations as current failures, causes or recovery. */
internal object NexusSelfStatus {
    fun current(issues: List<NexusIssue>?): JSONObject {
        val result = JSONObject().put("scope", "shared-service-conditions-only")
            .put("uiOnlyConditions", "not-read").put("physicalHud", "unknown")
        if (issues == null) return result.put("availability", "unavailable")
        return result.put("availability", "available").put("count", issues.size)
            .put("errors", issues.count { it.kind == NexusKind.ERROR })
            .put("checks", issues.count { it.kind in setOf(NexusKind.ACTION_REQUIRED, NexusKind.RESTRICTION) })
            .put("gaps", issues.count { it.kind == NexusKind.OBSERVATION_GAP })
            .put("issues", JSONArray().also { rows ->
                issues.sortedBy { it.kind.ordinal }.forEach { issue ->
                    rows.put(JSONObject().put("id", issue.id).put("node", issue.nodeId)
                        .put("kind", issue.kind.name).put("reason", issue.reason)
                        .put("label", issue.label).put("facts", issue.facts))
                }
            })
    }

    fun currentAnswer(current: JSONObject): String {
        if (current.optString("availability") != "available") return "공통 서비스 문제: 현재 읽기 미확인"
        val rows = current.getJSONArray("issues")
        val labels = (0 until minOf(3, rows.length())).map { rows.getJSONObject(it).getString("label") }
        return buildString {
            append("공통 서비스 문제: 오류 ").append(current.getInt("errors"))
            append(" · 확인·제한 ").append(current.getInt("checks"))
            append(" · 관측 공백 ").append(current.getInt("gaps"))
            if (labels.isNotEmpty()) append(" · ").append(labels.joinToString(", "))
            append(" · 앱 전용 상태는 별도")
        }
    }

    fun history(view: DiagnosticIncidentJournal.View?): JSONObject {
        val result = JSONObject().put("scope", "retained-allowlisted-observations")
            .put("recovery", "unknown").put("currentIssues", "not-inferred")
        if (view == null) return result.put("availability", "unavailable-or-invalid")
        return result.put("availability", "available")
            .put("serviceSince", view.since).put("servicePriorLoss", view.priorLoss)
            .put("appSince", view.appSince ?: JSONObject.NULL)
            .put("appPriorLoss", if (view.appSince == null) JSONObject.NULL else view.appPriorLoss)
            .put("supportedTypes", DiagnosticIncidentKind.entries.size)
            .put("observedTypes", view.rows.size)
            .put("observations", JSONArray().also { array ->
                view.rows.forEach { r ->
                    array.put(JSONObject().put("kind", r.kind.name).put("node", r.kind.node)
                        .put("first", r.first).put("last", r.last).put("count", r.count)
                        .put("firstBuild", r.firstBuild).put("lastBuild", r.lastBuild)
                        .put("countMode", r.kind.countMode))
                }
            })
    }
    /** A short local answer, not the full tool result or an automatic upload.
     * Fixed enum labels only. The time sort is a retained wall-clock order. */
    fun answer(history: JSONObject): String {
        if (history.optString("availability") != "available") return "누적 문제 관측: 읽기 미확인"
        val count = history.getInt("observedTypes")
        val rows = history.getJSONArray("observations")
        val labels = (0 until minOf(3, rows.length())).mapNotNull { index ->
            val row = rows.getJSONObject(index)
            DiagnosticIncidentKind.entries.firstOrNull { it.name == row.getString("kind") }?.label
        }
        return buildString {
            append("누적 문제 관측: ").append(count).append("종")
            if (labels.isNotEmpty()) append(" · 보존 시각 상위: ").append(labels.joinToString(", "))
            if (history.optBoolean("servicePriorLoss") || history.optBoolean("appPriorLoss"))
                append(" · 이력 유실 가능")
            if (history.isNull("appSince")) append(" · 앱 자체 이력 범위 미확인")
            append(" · 현재 장애·복구 여부는 별도")
        }
    }
}
