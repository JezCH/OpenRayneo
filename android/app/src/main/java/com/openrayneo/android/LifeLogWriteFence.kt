// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** LifeLog switch ownership and the narrower peer round ownership are distinct.
 * Preserve a queued stop on the current transport, even when a new capture starts.
 * A superseded stop result must not fail that new capture. */
internal class LifeLogWriteFence {
    private val fence = DisplayWriteFence()
    data class Ticket(val beforeWrite: () -> Boolean, val current: () -> Boolean)
    fun captureChanged() = fence.invalidateSession()
    fun roundChanged() = fence.invalidateContent()
    fun switch(start: Boolean): Ticket {
        val current = fence.ticket(content = false)
        return Ticket(if (start) current else { { true } }, current)
    }
    fun round(): Ticket {
        val current = fence.ticket(content = true)
        return Ticket(current, current)
    }
}
