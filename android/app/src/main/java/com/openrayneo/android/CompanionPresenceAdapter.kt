// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Normalizes already-delivered Android CompanionDeviceService callbacks.
 * No service start, registration, pairing or connection is performed here.
 * The owner supplies a fresh, user-approved watch plus a current OS lookup.
 */
internal class CompanionPresenceAdapter(
    private val onOwnerThread: () -> Boolean,
    private val currentWatch: () -> Watch?,
    private val currentAssociation: (Watch) -> Association?,
    private val onReachable: (String, () -> Boolean) -> Unit,
) {
    internal data class Watch(val associationId: Int?, val address: String, val revision: Long)
    internal data class Association(val id: Int?, val address: String)
    internal enum class Event { APPEARED, DISAPPEARED, REMOVED, IGNORE }

    internal enum class Source { LEGACY, BLE, CLASSIC }
    private var validity = 0L
    private var activeWatch: Watch? = null
    private val present = mutableSetOf<Source>()

    // API 31–32: callbacks identify an already observed MAC address.
    fun onLegacyAddress(address: String, event: Event) = accept(null, address, event)

    // API 33–35: use AssociationInfo.id and its MAC when supplied.
    fun onAssociation(id: Int, address: String?, event: Event) = accept(id, address, event)

    // API 36+: the Android binding maps BLE/BT reachability only, then supplies the ID.
    fun onPresenceEvent(id: Int, event: Event, source: Source = Source.LEGACY) = accept(id, null, event, source)

    fun reset() { validity++; activeWatch = null; present.clear() }

    private fun selected() = runCatching(currentWatch).getOrNull()

    private fun valid(watch: Watch): Boolean {
        if (selected() != watch) return false
        val os = runCatching { currentAssociation(watch) }.getOrNull() ?: return false
        return os.id == watch.associationId && os.address.equals(watch.address, ignoreCase = true)
    }

    private fun accept(id: Int?, address: String?, event: Event, source: Source = Source.LEGACY) {
        if (!onOwnerThread() || event == Event.IGNORE) return
        // A terminal event can retire previously admitted evidence even
        // when the saved target is momentarily unreadable. Never admit a
        // new peer or a positive observation from the cached watch.
        val watch = selected() ?: when (event) {
            Event.DISAPPEARED, Event.REMOVED -> activeWatch
            else -> null
        } ?: return
        if (id == null && address == null) return
        if (id != null && id != watch.associationId) return
        if (address != null && !address.equals(watch.address, ignoreCase = true)) return
        if (activeWatch != watch) {
            validity++
            activeWatch = watch
            present.clear()
        }
        if (event == Event.REMOVED) {
            validity++
            present.clear()
            return
        }
        if (event == Event.DISAPPEARED) {
            present.remove(source)
            if (present.isEmpty()) validity++
            return
        }
        if (!valid(watch)) return
        present.add(source)
        val observed = validity
        onReachable(watch.address) {
            onOwnerThread() && observed == validity && present.isNotEmpty() && valid(watch)
        }
    }
}

/** ScanResult timestamps are elapsed-realtime observations, not callback delivery
 * times. A delayed callback must not turn historical presence into fresh evidence. */
internal fun recentRecoveryAdvertisement(nowMs: Long, observedMs: Long): Boolean =
    observedMs >= 0L && nowMs >= observedMs && nowMs - observedMs < 60_000L

/** Holds reachability evidence while the sole transport owner is busy. Replacing
 * one source never deletes another source's valid evidence. Validity belongs
 * to the source (including observation freshness) and consent generation. */
internal class RecoveryHintInbox<T>(
    private val source: (T) -> String,
    private val valid: (T) -> Boolean,
) {
    private val hints = linkedMapOf<String, T>()
    fun offer(hint: T) { if (valid(hint)) hints[source(hint)] = hint }
    fun remove(source: String) { hints.remove(source) }
    fun drain(): List<T> {
        val result = hints.values.filter(valid)
        hints.clear()
        return result
    }
    fun clear() = hints.clear()
}
