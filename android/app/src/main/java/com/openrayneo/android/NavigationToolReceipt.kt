// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject

/** A matched executor result, not a model proposal or reusable user consent. */
internal data class NavigationToolReceipt(val destination: String, val status: String) {
    companion object {
        fun read(value: JSONObject): NavigationToolReceipt? {
            if (value.opt("pending") != true && value.opt("started") != true) return null
            val destination = (value.opt("trackedDestination") as? String)?.trim() ?: return null
            val status = (value.opt("status") as? String)?.takeIf { it.isNotBlank() } ?: return null
            if (destination.length !in 1..120 || destination.any(Char::isISOControl)) return null
            return NavigationToolReceipt(destination, status)
        }
    }
}

/** An asynchronous local result may update only the exact current turn.
 * A repeated question, a cancelled turn or a non-local answer grants nothing. */
internal object LocalAnswerOwnership {
    fun matches(owner: Int?, current: Int, localResult: Boolean): Boolean =
        owner != null && owner == current && localResult
    fun candidate(turn: Int, currentTurn: Int?, token: String, currentToken: String): Boolean =
        currentTurn == turn && token.isNotBlank() && token == currentToken
}
