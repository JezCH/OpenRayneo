// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** A recording-stop confirmation belongs to the exact service, link and capture
 * observed when the user chose a navigation source. Never persist or replay it. */
internal object NavigationEntryPolicy {
    data class Snapshot(
        val serviceIdentity: Any,
        val linkScope: String,
        val recordGeneration: Int,
        val recording: Boolean,
        val reconnectPending: Boolean,
    ) {
        val needsConsent get() = recording || reconnectPending
    }

    data class Consent(val key: String, val title: String, val snapshot: Snapshot)

    fun matches(consent: Consent, current: Snapshot): Boolean {
        val previous = consent.snapshot
        return previous.needsConsent && current.needsConsent &&
            previous.serviceIdentity === current.serviceIdentity &&
            previous.linkScope == current.linkScope &&
            previous.recordGeneration == current.recordGeneration &&
            previous.recording == current.recording &&
            previous.reconnectPending == current.reconnectPending
    }
}
