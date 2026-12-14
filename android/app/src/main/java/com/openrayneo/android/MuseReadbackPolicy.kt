// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.net.URI
import java.util.UUID

/** Route only a received Muse ticket to an already registered sibling readback.
 * No network action, retry, external claim of success, or credential transfer. */
internal object MuseReadbackPolicy {
    data class Route(val endpoint: String, val tool: String, val ticketField: String, val label: String)
    private val ticketShape = Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")

    fun route(endpoint: String, tool: String): Route? {
        val uri = runCatching { URI(endpoint) }.getOrNull() ?: return null
        if (uri.host == null || uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            !(uri.scheme == "https" || (uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1")))) return null
        val source = when (tool) {
            "muse_delegate" -> "/muse/delegate"
            "muse_delegate_report" -> "/muse/delegate-report"
            else -> return null
        }
        if (!uri.rawPath.orEmpty().endsWith(source) || !endpoint.endsWith(source)) return null
        val base = endpoint.removeSuffix(source)
        return if (tool == "muse_delegate") Route(base + "/muse/history", "muse_history", "history_ticket", "Muse 답변 조회 승인 요청")
        else Route(base + "/muse/report", "muse_report", "report_ticket", "Muse 보고서 조회 승인 요청")
    }

    // Reuse the same endpoint contract for a user-requested second read only.
    fun repeatRoute(endpoint: String, tool: String): Route? {
        val (suffix, delegate) = when (tool) {
            "muse_history" -> "/muse/history" to "muse_delegate"
            "muse_report" -> "/muse/report" to "muse_delegate_report"
            else -> return null
        }
        if (!endpoint.endsWith(suffix)) return null
        val source = if (delegate == "muse_delegate") "/muse/delegate" else "/muse/delegate-report"
        return route(endpoint.removeSuffix(suffix) + source, delegate)?.takeIf { it.endpoint == endpoint }
            ?.copy(label = if (tool == "muse_history") "Muse 답변 다시 조회 승인 요청" else "Muse 보고서 다시 조회 승인 요청")
    }

    fun acceptsRepeat(route: Route, status: Int?, state: String, session: String, effectVerified: Any?,
                      approvedTicket: String, originalConnection: String, currentConnection: String): Boolean {
        val expectedState = when (route.tool) {
            "muse_history" -> state == "history_unconfirmed"
            "muse_report" -> state == "report_not_found" || state == "report_empty"
            else -> return false
        }
        return status == 200 && expectedState && effectVerified == false &&
            approvedTicket.length in 3..1200 && ticketShape.matches(approvedTicket) &&
            originalConnection.isNotEmpty() && originalConnection == currentConnection &&
            runCatching { UUID.fromString(session).toString() }.getOrNull() == session
    }

    fun accepts(route: Route, status: Int?, state: String, session: String, effectVerified: Any?,
                ticket: String, reportPath: String?): Boolean {
        val accepted = when (status) {
            200 -> state == "reply_received"
            202 -> state in setOf("accepted_no_reply", "partial_reply")
            else -> false
        }
        if (!accepted || effectVerified != false || ticket.length !in 3..1200 || !ticketShape.matches(ticket)) return false
        if (runCatching { UUID.fromString(session).toString() }.getOrNull() != session) return false
        return route.tool != "muse_report" || reportPath == "gadget-data/edith/$session/report.md"
    }
}
