// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

/**
 * A08: where the record sync listener can be reached from.
 *
 * The sync surface hands out conversations, transcripts and original audio over plain HTTP with a
 * bearer token. [LOOPBACK] keeps that surface on the phone itself, so the computer reaches it over
 * USB forwarding (`adb forward tcp:8767 tcp:8767`), exactly like the local Agent endpoint. Only a
 * grant the user makes in this app session opens [LAN], and that grant never survives a restart.
 */
internal enum class RecordSyncExposure { LOOPBACK, LAN }

internal object RecordSyncExposurePolicy {
    const val LOOPBACK_HOST = "127.0.0.1"
    const val LAN_HOST = "0.0.0.0"
    /** A LAN grant closes itself after this long unless the user opens it again. */
    const val LAN_LEASE_MS = 30L * 60L * 1000L

    fun bindHost(exposure: RecordSyncExposure): String = when (exposure) {
        RecordSyncExposure.LOOPBACK -> LOOPBACK_HOST
        RecordSyncExposure.LAN -> LAN_HOST
    }

    /**
     * A persisted `recordSyncEnabled` only restores the listener on loopback. The plaintext LAN
     * listener must be requested again in the running app, so a saved setting can never reopen it.
     */
    fun restoredExposure(): RecordSyncExposure = RecordSyncExposure.LOOPBACK

    /** The credential is replaced whenever the exposure changes, so a LAN window leaves nothing valid behind. */
    fun rotatesCredential(previous: RecordSyncExposure?, next: RecordSyncExposure): Boolean =
        previous != null && previous != next

    /**
     * The exposure an open window comes back as after its credential is reset. An open window keeps
     * running until its original deadline — issuing a token is not a reason to hold the plaintext
     * listener open longer — and a window that already ran out comes back on loopback only.
     */
    fun exposureAfterRotation(previous: RecordSyncExposure, remainingLanMs: Long): RecordSyncExposure =
        if (previous == RecordSyncExposure.LAN && remainingLanMs > 0L) RecordSyncExposure.LAN else RecordSyncExposure.LOOPBACK

    fun notice(exposure: RecordSyncExposure, port: Int, expiresAt: String? = null): String = when (exposure) {
        RecordSyncExposure.LOOPBACK ->
            "기록 동기화 대기 중 · USB·로컬 전용 (127.0.0.1:$port) · LAN에 열려 있지 않음"
        RecordSyncExposure.LAN ->
            "기록 동기화 대기 중 · LAN 평문 노출 · ${expiresAt ?: "곧"} 자동 종료 · 필요하면 다시 열어야 함"
    }
}

/**
 * Session-scoped permission to bind the plaintext listener to the LAN. Nothing here is persisted:
 * the grant starts inactive, ends at [RecordSyncExposurePolicy.LAN_LEASE_MS], and [revoke] clears it.
 */
internal class RecordSyncLanGrant(private val leaseMs: Long = RecordSyncExposurePolicy.LAN_LEASE_MS) {
    private var expiresAt: Long? = null

    fun grant(now: Long) { expiresAt = now + leaseMs }

    /**
     * Carries the rest of an already open window over a credential reset. Nothing is added to the
     * deadline, and an exhausted window stays closed instead of being reopened.
     */
    fun grantRemaining(now: Long, remainingMs: Long) {
        expiresAt = if (remainingMs <= 0L) null else now + minOf(remainingMs, leaseMs)
    }

    fun revoke() { expiresAt = null }

    fun remainingMs(now: Long): Long = expiresAt?.let { end -> (end - now).coerceAtLeast(0) } ?: 0

    fun active(now: Long): Boolean = remainingMs(now) > 0

    fun expiresAt(now: Long): Long? = expiresAt
}
