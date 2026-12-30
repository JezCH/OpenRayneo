// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.security.MessageDigest

/** A new post with the same visible text is not a duplicate of an older post.
 * Keep only bounded, process-local metadata and a digest of the consent-filtered preview. */
internal class NotificationDeliveryGate {
    data class Event(val key: String, val uid: Int, val id: Int, val channel: String?,
                     val postTime: Long, val previewDigest: String, val packageName: String? = null)

    private data class ActiveInstance(val packageName: String, val key: String, val uid: Int, val id: Int)
    private fun Event.stockInstance(): ActiveInstance? = packageName?.takeIf { it in STOCK_INSTANCE_PACKAGES }
        ?.let { ActiveInstance(it, key, uid, id) }

    private val recent = linkedMapOf<Event, Long>()
    private val stockInstances = linkedMapOf<ActiveInstance, Long>()
    private var lastSent: Long? = null

    fun reset(keepRecent: Boolean = false) {
        // Stock Android 1.0.30 retains ingress history across listener loss.
        // The downstream 1.1.0 active-instance lifetime remains unverified.
        if (!keepRecent) recent.clear()
        stockInstances.clear()
        lastSent = null
    }
    fun removed(key: String) {
        // Stock removes the active instance independently of its ingress cache.
        // Keep exact-event history until expiry; a new postTime is still eligible.
        stockInstances.keys.removeAll { it.key == key }
    }

    fun canAttempt(now: Long): Boolean = lastSent?.let { now >= it && now - it < MIN_INTERVAL_MS } != true

    fun deliverIfNew(event: Event, now: Long, send: () -> Boolean): Boolean {
        if (!canAttempt(now)) return false
        recent.entries.removeAll { now < it.value || now - it.value >= SAME_EVENT_WINDOW_MS }
        // The stock Flutter downstream policy has a separate 60-minute key+ID
        // rule for exactly three packages. Keep it scoped to an active instance
        // so a removal/repost is not mistaken for a still-active notification.
        stockInstances.entries.removeAll { now < it.value || now - it.value >= STOCK_INSTANCE_WINDOW_MS }
        val stockInstance = event.stockInstance()
        if (event in recent || (stockInstance != null && stockInstance in stockInstances) || !send()) return false
        // A rejected handoff must not consume the rate limit or mark the event delivered.
        // Acceptance is local submission only, not a peer display acknowledgement.
        lastSent = now
        recent[event] = now
        if (stockInstance != null) {
            stockInstances[stockInstance] = now
            while (stockInstances.size > MAX_ENTRIES) stockInstances.remove(stockInstances.keys.first())
        }
        while (recent.size > MAX_ENTRIES) recent.remove(recent.keys.first())
        return true
    }

    companion object {
        /** An explicitly current passive daily capture is not an interactive HUD owner. */
        fun captureAllows(running: Boolean, stopping: Boolean, passiveDaily: Boolean): Boolean =
            !stopping && (!running || passiveDaily)

        private const val MIN_INTERVAL_MS = 3_000L
        // Stock Android ingress suppresses identical posts for 5s; its downstream
        // window is not fully recovered. Retain our existing 60s protection for
        // the SAME event only, without suppressing a distinct post with equal text.
        private const val SAME_EVENT_WINDOW_MS = 60_000L
        private const val STOCK_INSTANCE_WINDOW_MS = 3_600_000L
        private val STOCK_INSTANCE_PACKAGES = setOf("com.mi.car.mobile", "com.android.providers.downloads", "com.xiaomi.market")
        private const val MAX_ENTRIES = 64
        fun digest(preview: String): String = MessageDigest.getInstance("SHA-256")
            .digest(preview.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
