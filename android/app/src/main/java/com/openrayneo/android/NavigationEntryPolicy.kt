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
    data class CaptionPromptRelease(val pageId: Long, val snapshot: Snapshot)

    /** An explicit stop-and-save action applies to the exact local realtime
     * capture, not an independent daily/meeting/always-on or native record. */
    fun captionPromptRelease(state: GlassesState, snapshot: Snapshot,
                             ownsRealtimeCapture: Boolean): CaptionPromptRelease? {
        if (snapshot.reconnectPending || (snapshot.recording && !ownsRealtimeCapture)) return null
        val page = state.session ?: return null
        return if (canReleasePassivePrompt(state, captureBusy = false))
            CaptionPromptRelease(page.id, snapshot) else null
    }

    /** An explicit route request may release an app-owned passive AI prompt,
     * but never a recording, caption, native voice page or unknown external page.
     * The caller still has to wait for the matching peer close and all START gates. */
    fun canReleasePassivePrompt(state: GlassesState, captureBusy: Boolean): Boolean {
        val page = state.session ?: return false
        if (captureBusy || state.ownership != DisplayOwnership.APP || state.error != null ||
            state.link.phase != LinkPhase.FULL || state.disconnecting || state.nativeNavigationClosePending ||
            state.navigation.enabled || page.mode != PageMode.PROMPT || page.nativeSubtitle != null ||
            page.phase == PagePhase.CLOSING) return false
        return when (val intent = state.intent) {
            DisplayIntent.PromptStandby, DisplayIntent.BlankPrompt -> true
            is DisplayIntent.Answer -> intent.returnTo != ReturnTarget.NAVIGATION
            else -> false
        }
    }

    fun canReleaseNativeReply(state: GlassesState, ownsCompletedReply: Boolean,
                              ownedNativeCapture: Boolean): Boolean =
        ownsCompletedReply && ownedNativeCapture && state.link.phase == LinkPhase.FULL &&
            !state.disconnecting && state.ownership == DisplayOwnership.APP && state.error == null &&
            state.intent == DisplayIntent.Idle && state.session == null &&
            !state.nativeNavigationClosePending && !state.navigation.enabled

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
