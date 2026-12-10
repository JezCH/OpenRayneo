// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Which side of the link a companion tool works on, and what a lost link may stop.
 *
 * There is one EDITH, running on the phone; the glasses are one of its outputs. Until now a link
 * change or a manual disconnect called `cancelOutstanding`, which ended every live tool task —
 * including work that never touches the glasses (a phone question's weather, a record lookup, an
 * external Agent's memory search). Those rows then reported "결과 미확인 · 재조회하세요" for work
 * the glasses had nothing to do with, and an Agent's request died with a link it never used.
 *
 * This table is the contract the cancellation path asks. A tool is link-bound unless it is one of
 * the phone-local tools below. The list is an explicit allowlist, so a tool this app does not know
 * fails closed: an unclassified tool is stopped by the same event that would have broken it,
 * instead of being left running against a device that is gone.
 *
 * Only the *scope* of a stop is decided here. Whether an ended task is reported as not executed or
 * as an unknown outcome (it may already have changed something, so it is never re-run) stays with
 * [LocalAgentServer.end] and the task's durable receipt.
 */
internal object AgentTaskScope {
    /** Why live work is being stopped. Only a link event is answered per tool. */
    enum class Cause {
        /** The glasses link changed or was released; the phone and its AI keep running. */
        LINK_LOSS,

        /** The Agent endpoint itself is going away (token change, service stop): nothing survives. */
        ENDPOINT_CLOSED,
    }

    /**
     * Tools whose whole effect is the phone or a service the phone calls itself. `weather_push`,
     * every device/HUD/navigation/todo/schedule/dashboard/teleprompter tool and `navigation_status`
     * are deliberately absent: each one reaches the glasses over the link and ends with it.
     */
    private val PHONE_ONLY: Set<String> = setOf(
        // Phone sensors and network the phone calls directly.
        "location_current",
        "weather_current", "weather_search_cities", "weather_get",
        // The phone's own records, memory and personalization.
        "record_query", "record_annotate", "about_you_read", "memory_search", "memory_reference",
    )

    /** The phone-local tools, so a catalog change can be checked against this policy instead of silently skipping it. */
    val phoneOnly: Set<String> get() = PHONE_ONLY

    /** The device column the AI work list shows for this tool's row. */
    fun label(tool: String): String = when {
        tool == RemoteMcpWorkspace.TASK -> "외부 MCP"
        tool == PcDelegation.TASK -> "PC 실행기"
        tool in PHONE_ONLY -> "휴대폰 도구"
        else -> "기기 도구"
    }

    /** True when this stop ends the task: the endpoint is closing, or the tool needs the glasses. */
    fun cancels(cause: Cause, tool: String): Boolean =
        cause == Cause.ENDPOINT_CLOSED || (tool !in PHONE_ONLY && tool !in setOf(RemoteMcpWorkspace.TASK, PcDelegation.TASK))
}
