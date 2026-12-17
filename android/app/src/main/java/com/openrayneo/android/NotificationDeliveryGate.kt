// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.security.MessageDigest

/** A new post with the same visible text is not a duplicate of an older post.
 * Keep only bounded, process-local metadata and a digest of the consent-filtered preview. */
internal class NotificationDeliveryGate {
    data class Event(val key: String, val uid: Int, val id: Int, val channel: String?,
                     val postTime: Long, val previewDigest: String)

    private val recent = linkedMapOf<Event, Long>()
    private var lastSent: Long? = null

    fun reset(keepRecent: Boolean = false) {
        // Listener readiness and the ingress duplicate window have different lifetimes.
        // Explicit permission/policy resets still discard all retained metadata.
        if (!keepRecent) recent.clear()
        lastSent = null
    }
    fun removed(key: String) { recent.keys.removeAll { it.key == key } }

    fun canAttempt(now: Long): Boolean = lastSent?.let { now >= it && now - it < MIN_INTERVAL_MS } != true

    fun deliverIfNew(event: Event, now: Long, send: () -> Boolean): Boolean {
        if (!canAttempt(now)) return false
        recent.entries.removeAll { now < it.value || now - it.value >= SAME_EVENT_WINDOW_MS }
        if (event in recent || !send()) return false
        // A rejected handoff must not consume the rate limit or mark the event delivered.
        // Acceptance is local submission only, not a peer display acknowledgement.
        lastSent = now
        recent[event] = now
        while (recent.size > MAX_ENTRIES) recent.remove(recent.keys.first())
        return true
    }

    companion object {
        private const val MIN_INTERVAL_MS = 3_000L
        // Stock Android ingress suppresses identical posts for 5s; its downstream
        // window is not fully recovered. Retain our existing 60s protection for
        // the SAME event only, without suppressing a distinct post with equal text.
        private const val SAME_EVENT_WINDOW_MS = 60_000L
        private const val MAX_ENTRIES = 64
        fun digest(preview: String): String = MessageDigest.getInstance("SHA-256")
            .digest(preview.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
