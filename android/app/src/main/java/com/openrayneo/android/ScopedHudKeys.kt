// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Only explicit, focused physical keys may request a local HUD action.
 * The UI and service still own the actual page/session permission. */
internal object ScopedHudKeys {
    enum class Command { PREVIOUS, NEXT, SHOW, HIDE, DISARM }
    enum class Result { IGNORE, CONSUME, PREVIOUS, NEXT, SHOW, HIDE, DISARM }
    data class Scope(
        val armed: Boolean, val focused: Boolean, val windowFocused: Boolean,
        val busy: Boolean, val canSend: Boolean, val hasPrevious: Boolean, val hasNext: Boolean, val canHide: Boolean = false,
    )
    fun decide(command: Command?, scope: Scope, physical: Boolean, unmodified: Boolean,
               down: Boolean, repeated: Boolean, cancelled: Boolean): Result {
        if (command == null || !scope.armed || !scope.focused || !scope.windowFocused ||
            !physical || !unmodified) return Result.IGNORE
        // Consume releases and repeats without issuing another command.
        if (!down || repeated || cancelled) return Result.CONSUME
        if (command == Command.DISARM) return Result.DISARM
        if (scope.busy) return Result.CONSUME
        return when (command) {
            Command.PREVIOUS -> if (scope.hasPrevious) Result.PREVIOUS else Result.CONSUME
            Command.NEXT -> if (scope.hasNext) Result.NEXT else Result.CONSUME
            Command.SHOW -> if (scope.canSend) Result.SHOW else Result.CONSUME
            Command.HIDE -> if (scope.canHide) Result.HIDE else Result.CONSUME
            Command.DISARM -> Result.DISARM
        }
    }
}
