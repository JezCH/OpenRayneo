// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import java.util.concurrent.ConcurrentHashMap

/**
 * One in-process lock per encrypted settings namespace, not per AppSettings instance.
 * An edit reads the latest stored state and commits only after its local mutation succeeds.
 * Callbacks must not perform I/O other than the supplied storage functions, acquire external
 * service locks, or retain and later save the mutable value.
 */
internal class SettingsTransaction<T>(
    namespace: String,
    private val load: () -> T,
    private val store: (T) -> Unit,
    private val snapshot: (T) -> String
) {
    companion object {
        private val locks = ConcurrentHashMap<String, Any>()
    }

    private val lock = locks.computeIfAbsent(namespace) { Any() }

    fun read(): T = synchronized(lock) { load() }

    /** For a dedicated namespace whose caller intentionally owns its entire contents. */
    fun replace(value: T) = synchronized(lock) { store(value) }

    fun edit(change: (T) -> Unit): T = synchronized(lock) {
        val current = load()
        val before = snapshot(current)
        change(current)
        if (snapshot(current) != before) store(current)
        current
    }
}
