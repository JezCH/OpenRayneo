// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

internal object NavigationVoicePolicy {
    enum class Decision { WAIT, FOLLOW, EXPIRED, UNAVAILABLE, AMBIGUOUS, BUSY }
    fun decide(now: Long, deadline: Long, available: Boolean, activeCount: Int,
               freshCandidateCount: Int, captureFree: Boolean): Decision = when {
        !available -> Decision.UNAVAILABLE
        activeCount > 1 || freshCandidateCount > 1 -> Decision.AMBIGUOUS
        now >= deadline -> if (activeCount == 1 && freshCandidateCount == 1 && !captureFree)
            Decision.BUSY else Decision.EXPIRED
        activeCount != 1 || freshCandidateCount != 1 || !captureFree -> Decision.WAIT
        else -> Decision.FOLLOW
    }
    // Route validity is independent of display or service readiness. The
    // recovery deadline bounds dormant/retrying routes, not healthy active guidance.
    enum class RecoveryDecision { CANCEL, WAIT, PREPARE }
    fun recoveryDecision(routeValid: Boolean, expired: Boolean, activeGuidance: Boolean,
                         retryRequired: Boolean, displayOrServiceBlocked: Boolean): RecoveryDecision = when {
        !routeValid || (expired && !activeGuidance) -> RecoveryDecision.CANCEL
        activeGuidance || retryRequired || displayOrServiceBlocked -> RecoveryDecision.WAIT
        else -> RecoveryDecision.PREPARE
    }

    // A terminal measured deviation may consume the journey's existing one-shot
    // reroute budget; missing GPS, expired settings or arrival never do.
    fun canRerouteDetached(confirmedDeviation: Boolean, arrived: Boolean,
                          remainingBudget: Int, originalDestinationKnown: Boolean,
                          settingsCurrent: Boolean): Boolean =
        confirmedDeviation && !arrived && remainingBudget > 0 &&
            originalDestinationKnown && settingsCurrent

    // Provider calculation ownership belongs to the accepted recovery ticket,
    // not the transient link epoch. Null or a different journey never owns it.
    fun ownsRecoveryCalculation(calculationOwner: Any?, currentOwner: Any?): Boolean =
        calculationOwner != null && calculationOwner === currentOwner

    fun freshRecoveryDisplay(now: Long, observed: Long, matchingSuccessfulWrite: Boolean,
                             currentMeasuredGuidance: Boolean): Boolean =
        matchingSuccessfulWrite && currentMeasuredGuidance && observed >= 0 &&
            now >= observed && now - observed < NativePhoneGuidance.VALID_FOR_MS

    // The selected route's status frame is safe even if the last direction is stale.
    // Never restore an old direction: the caller must refresh the snapshot.
    fun canRestore(linkReady: Boolean, ownDisplay: Boolean, idle: Boolean,
                   captureFree: Boolean, sameSelectedKey: Boolean, listenerConnected: Boolean,
                   activeSelected: Boolean, error: Boolean): Boolean =
        linkReady && ownDisplay && idle && captureFree && sameSelectedKey &&
            listenerConnected && activeSelected && !error
}
