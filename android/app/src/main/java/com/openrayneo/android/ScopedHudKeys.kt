// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Only explicit, focused physical keys may request a local HUD action.
 * The UI and service still own the actual page/session permission. */
internal object ScopedHudKeys {
    enum class Command { PREVIOUS, NEXT, SHOW, HIDE, DISARM, EXIT }
    enum class Result { IGNORE, CONSUME, PREVIOUS, NEXT, SHOW, HIDE, DISARM, HIDE_AND_DISARM }
    data class Scope(
        val armed: Boolean, val focused: Boolean, val windowFocused: Boolean,
        val busy: Boolean, val canSend: Boolean, val hasPrevious: Boolean, val hasNext: Boolean, val canHide: Boolean = false,
    )
    /** A key-down consumed by this focused surface owns its matching continuations,
     * even if that action disarms the scope or changes its reviewed content. */
    class Presses {
        private val held = mutableMapOf<Pair<Int, Int>, Long>()
        fun continuation(device: Int, code: Int, time: Long, down: Boolean, repeated: Boolean, cancelled: Boolean): Boolean {
            val key = device to code
            if (held[key] == time) {
                if (!down || cancelled) held.remove(key)
                return true
            }
            if (down && !repeated) held.remove(key)
            return false
        }
        fun capture(device: Int, code: Int, time: Long) { held[device to code] = time }
        fun clear() { held.clear() }
    }
    /** A display request commits only on the matching uncancelled release.
     * The caller discards this object when the reviewed target or readiness changes. */
    class ShowPress {
        private data class Token(val device: Int, val code: Int, val time: Long)
        private var pending: Token? = null
        fun begin(device: Int, code: Int, time: Long) { pending = Token(device, code, time) }
        fun finish(device: Int, code: Int, time: Long, allowed: Boolean): Boolean {
            if (pending != Token(device, code, time)) return false
            pending = null
            return allowed
        }
        fun clear() { pending = null }
    }
    fun decide(command: Command?, scope: Scope, physical: Boolean, unmodified: Boolean,
               down: Boolean, repeated: Boolean, cancelled: Boolean): Result {
        if (command == null || !scope.armed || !scope.focused || !scope.windowFocused ||
            !physical || !unmodified) return Result.IGNORE
        // Consume releases and repeats without issuing another command.
        if (!down || repeated || cancelled) return Result.CONSUME
        if (command == Command.DISARM) return Result.DISARM
        if (command == Command.EXIT) return if (scope.canHide && !scope.busy) Result.HIDE_AND_DISARM else Result.DISARM
        if (scope.busy) return Result.CONSUME
        return when (command) {
            Command.PREVIOUS -> if (scope.hasPrevious) Result.PREVIOUS else Result.CONSUME
            Command.NEXT -> if (scope.hasNext) Result.NEXT else Result.CONSUME
            Command.SHOW -> if (scope.canSend) Result.SHOW else Result.CONSUME
            Command.HIDE -> if (scope.canHide) Result.HIDE else Result.CONSUME
            Command.DISARM, Command.EXIT -> Result.DISARM
        }
    }
}
