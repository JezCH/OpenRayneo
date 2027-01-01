// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Classification only after the existing BUSY retry branch has been exhausted.
 * ORDINARY preserves the transport's original success / failure handling. */
internal enum class BleBusyDisposition { ORDINARY, DROP_OPTIONAL_INITIAL_PROBE, FAIL_FULL_CONTROL }

internal fun bleBusyExhaustionDisposition(
    explicitBusy: Boolean,
    authenticated: Boolean,
    bleOnly: Boolean,
    ready: Boolean,
    optionalInitialProbe: Boolean,
    guarded: Boolean,
    tracksNonSubmission: Boolean,
    hasCompletion: Boolean,
): BleBusyDisposition {
    if (!explicitBusy || !authenticated || bleOnly || !guarded || !tracksNonSubmission)
        return BleBusyDisposition.ORDINARY
    return when {
        !ready && optionalInitialProbe && !hasCompletion -> BleBusyDisposition.DROP_OPTIONAL_INITIAL_PROBE
        ready && !optionalInitialProbe && hasCompletion -> BleBusyDisposition.FAIL_FULL_CONTROL
        else -> BleBusyDisposition.ORDINARY
    }
}
