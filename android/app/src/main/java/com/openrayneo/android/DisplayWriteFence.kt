// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Main thread owns all transitions; the SPP worker only checks a captured ticket.
 * A volatile immutable snapshot publishes both epochs together. Invalidation
 * rejects unsent frames, not bytes whose socket write has already begun.
 */
internal class DisplayWriteFence {
    private data class Epoch(val session: Int, val content: Int)
    @Volatile private var epoch = Epoch(0, 0)
    val generation: Int get() = epoch.session

    fun invalidateSession() {
        epoch = Epoch(epoch.session + 1, 0)
    }

    fun invalidateContent() {
        epoch = epoch.copy(content = epoch.content + 1)
    }

    fun ticket(content: Boolean): () -> Boolean {
        val captured = epoch
        return {
            val current = epoch
            current.session == captured.session && (!content || current.content == captured.content)
        }
    }
}
