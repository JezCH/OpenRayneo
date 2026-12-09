// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * Who keeps a selected-model tool call alive (EDITH single-AI structure, 4th step: an approved
 * work item and the voice session's permission are separate; `04. 개발 로드맵` 2026-12-06).
 *
 * A tool call is proposed inside one turn — a glasses wake, a Korean wake or a phone question —
 * and that turn's own gate (`toolPermission`) says whether the turn may still use tools: the
 * wake and its generation, the record being captured, the link being fully up, the speech window
 * (60 s after the last speech), the phone's question still running. That gate is about the answer.
 * It closes while an operating tool is still on its way to the device, so reusing it as the work's
 * permission ended calls the user had already authorized and left them recorded as "결과 미확인"
 * that nothing re-runs ([LocalAgentServer.end]).
 *
 * So the gate decides only as long as the call is still a proposal — the user has not answered the
 * review. There the review window (40 s) and the turn both bound it, and when either ends nothing
 * runs. Once the user approved the call, or the utterance itself authorized the effect, the work
 * stands on its own permission: its own stop, its own deadline, a link-scoped stop or the endpoint
 * stop ends it, and the turn ending may take away the answer, never the work.
 */
internal object SelectedWorkAuthority {
    /**
     * A turn owns at most one HTTP call or tool-answer wait at a time.
     * Retire the exact resource even if cancellation races its registration.
     * A tool's cancel closure withdraws its proposal/answer wait, never the
     * already approved work (LocalAgentServer.selectedTool).
     * Invoke callbacks outside this monitor: they may post back to the main thread.
     */
    class TurnResources {
        class Slot internal constructor(internal val cancel: () -> Unit)
        @Volatile var cancelled = false; private set
        private var active: Slot? = null

        fun attach(cancel: () -> Unit): Slot {
            val slot = Slot(cancel)
            val retired = synchronized(this) {
                if (cancelled) true else {
                    check(active == null) { "이전 요청 자원이 아직 연결되어 있습니다" }
                    active = slot
                    false
                }
            }
            if (retired) slot.cancel()
            return slot
        }

        fun release(slot: Slot, withdraw: Boolean = false) {
            val owned = synchronized(this) {
                if (active !== slot) false else { active = null; true }
            }
            if (owned && withdraw) slot.cancel()
        }

        fun retire() {
            val slot = synchronized(this) {
                cancelled = true
                active.also { active = null }
            }
            slot?.cancel?.invoke()
        }
    }

    /** The phase in which a submitted call is still only a proposal awaiting the user's answer. */
    const val AWAITING_APPROVAL = "awaiting_approval"

    /** True while the call's only permission is the turn that proposed it: nothing has run yet. */
    fun proposedByTurn(phase: String): Boolean = phase == AWAITING_APPROVAL

    /**
     * The proposing turn no longer holds the call. A proposal is withdrawn without running;
     * approved work keeps its own permission and reports its own result.
     */
    fun withdrawnWithTurn(phase: String, ownerHolds: Boolean): Boolean =
        proposedByTurn(phase) && !ownerHolds

    /**
     * May this call keep running right now? Its own stop and deadline always decide; the
     * proposing turn decides only while the call is still a proposal.
     */
    fun keepsRunning(phase: String, ownerHolds: Boolean, stopped: Boolean, ageMs: Long, taskMs: Long): Boolean =
        !stopped && ageMs < taskMs && !withdrawnWithTurn(phase, ownerHolds)
}
