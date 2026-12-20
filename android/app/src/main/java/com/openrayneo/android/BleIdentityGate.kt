// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/** Consume each initialization callback once, in order, for the current GATT.
 * The caller checks GATT and characteristic identity before advancing. */
internal class BleIdentityGate {
    private enum class Stage { CONNECTION, SERVICES, MTU, IDENTITY, SUBSCRIPTION, COMPLETE }
    private var stage = Stage.CONNECTION

    private fun advance(expected: Stage, next: Stage): Boolean {
        if (stage != expected) return false
        stage = next
        return true
    }

    fun connectionReady(): Boolean = advance(Stage.CONNECTION, Stage.SERVICES)
    fun servicesReady(): Boolean = advance(Stage.SERVICES, Stage.MTU)
    fun mtuReady(): Boolean = advance(Stage.MTU, Stage.IDENTITY)
    fun identityReady(): Boolean = advance(Stage.IDENTITY, Stage.SUBSCRIPTION)
    fun subscriptionReady(): Boolean = advance(Stage.SUBSCRIPTION, Stage.COMPLETE)

    fun reset() { stage = Stage.CONNECTION }
}
