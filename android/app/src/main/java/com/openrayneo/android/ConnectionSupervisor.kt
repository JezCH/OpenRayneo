// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.annotation.SuppressLint
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler

/** Keep the address candidate bound to the exact reachability check that supplied it.
 * An independent valid CDM/ACL hint must not renew a stale BLE address. */
internal data class PendingCompanionWake(val check: () -> Boolean, val ble: String?)
internal data class CurrentCompanionWake(val current: Boolean, val ble: String?)
internal fun currentCompanionWake(hints: Collection<PendingCompanionWake>): CurrentCompanionWake {
    val valid = hints.filter { runCatching(it.check).getOrDefault(false) }
    return CurrentCompanionWake(valid.isNotEmpty(), valid.lastOrNull { it.ble != null }?.ble)
}

/** A previously authenticated pair gets one bounded direct reconnect after losing a live link,
 * then waits for a connectable advertisement. Two silent/failed scan windows permit
 * one bounded Android autoConnect probe, never parallel with the scan or a direct attempt.
 * If the filtered scan remains silent for ten complete windows after that probe,
 * a slow, bounded direct recheck prevents permanent scan-only starvation.
 * Explicit disconnect, scan or service stop cancels the in-memory recovery permission.
 *
 * The wait itself is bounded: one filtered scan registration is trusted for [watchWindowMs],
 * then replaced with a new registration and the window's observation is reported once. Android
 * can stop delivering scan callbacks without calling onScanFailed, so an unchanging
 * "자동 재연결 대기" must not mean "the scan is dead and nobody noticed".
 */
@SuppressLint("MissingPermission")
internal class ConnectionSupervisor(
    private val context: Context,
    private val main: Handler,
    private val changed: (LinkState) -> Unit,
    private val discovered: (RayneoConnection.Device) -> Unit,
    private val received: (ProtocolCodec.Frame, String) -> Unit,
    private val report: (String) -> Unit,
    private val hostCapabilities: (Int) -> Map<String, String> = { emptyMap() },
    private val bleHostCapabilityWritten: (Int, Map<String, String>) -> Unit = { _, _ -> },
    private val linkEvidenceEvent: (String, String) -> Unit = { _, _ -> },
    private val resumeInitialRestore: () -> Unit = {},
    private val nativeCapabilityReplyAllowed: () -> Boolean = { true },
) : RayneoConnection.Listener {
    val transport = RayneoConnection(context, this)
    var state = LinkState(); private set
    private var target: RayneoConnection.Device? = null
    private var waiting = false
    private var automatic = false
    private var bleOnly = false
    private var failures = 0
    private var closed = false
    private var watchScheduled = false
    private var watching = false
    /** Registration window policy: how long one presence scan is trusted before it is
     * replaced. Replacing costs one startScan and no connection attempt. */
    private val watchWindowMs = 60_000L
    private var watchDeadline: Runnable? = null
    private var lastPresenceOutcome: String? = null
    private var connectedAt = 0L
    private val scanFallback = RecoveryScanFallback()
    // Armed only by loss of a previously FULL link, not an initial restore,
    // absent-device scan, or subsequent connection failure. Consumed once.
    private var fastReconnectPending = false
    // One additional direct attempt per unstable recovery streak, backed by
    // a selected peer's actual ACL_CONNECTED broadcast, not scan silence.
    private var aclWakePending = false
    private var aclWakeUsed = false
    private val companionWakeChecks = linkedMapOf<String, PendingCompanionWake>()
    private data class DeferredWake(val address: String, val check: () -> Boolean, val ble: String?, val source: String, val epoch: Long)
    private val deferredWakes = RecoveryHintInbox<DeferredWake>({ it.source }, { runCatching(it.check).getOrDefault(false) })
    private var companionOrigin = false
    private val wakeEpochs = mutableMapOf<String, Long>()
    private var externalWakeAttempts = 0
    private var lastCompanionAttemptAt = 0L
    private var lastAutomaticAttemptAt = 0L
    private val aclWakeMinGapMs = 10_000L
    private val remembered = AppSettings(context, "last_authenticated_glasses")
    private var restoreAttempted = false
    private val history = ConnectionHealth(context)
    val health: String get() = history.summary()
    private val cooldowns = longArrayOf(1_000, 5_000, 15_000, 30_000, 60_000, 120_000, 300_000)
    private val retry = Runnable { watchScheduled = false; startWatch() }
    private val adapterChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (closed) return
            val action = intent.action ?: return
            if (action != BluetoothAdapter.ACTION_STATE_CHANGED) {
                if (action == BluetoothDevice.ACTION_BOND_STATE_CHANGED &&
                    (waiting || automatic || state.phase == LinkPhase.FULL) &&
                    intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR) == BluetoothDevice.BOND_NONE) {
                    val expected = target
                    val removed = runCatching {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                            ?.address?.equals(expected?.classicAddress, true) == true
                    }.getOrDefault(false)
                    if (removed && bondRemoved()) stopForRemovedBond()
                }
                if (action in setOf(BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED)) {
                    runCatching {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)?.let {
                            val linkTransport = intent.getIntExtra("android.bluetooth.device.extra.TRANSPORT", BluetoothDevice.TRANSPORT_AUTO)
                            transport.observeAcl(it, action, linkTransport)
                            if (linkTransport != BluetoothDevice.TRANSPORT_LE && it.address.equals(target?.classicAddress, true)) {
                                if (action == BluetoothDevice.ACTION_ACL_CONNECTED) onSelectedAclConnected(it)
                                else { aclWakePending = false; deferredWakes.remove("acl") }
                            }
                        }
                    }
                }
                return
            }
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    fastReconnectPending = false
                    aclWakePending = false
                    companionWakeChecks.clear(); deferredWakes.clear()
                    CompanionRecoveryAccess.adapterOff()
                    wakeEpochs.clear(); externalWakeAttempts = 0
                    clearWatchDeadline()
                    main.removeCallbacks(retry); watchScheduled = false; watching = false; transport.stopPresenceWatch()
                    // Android may turn the adapter off without delivering the final GATT/socket callback.
                    // Invalidate both transports here; onState retains a previously authenticated target.
                    if (state.phase in setOf(LinkPhase.FULL, LinkPhase.BLE_ONLY, LinkPhase.CONNECTING) || automatic) {
                        transport.abortConnection("휴대폰 블루투스 꺼짐")
                    } else if (waiting) publish(LinkState(LinkPhase.DISCONNECTED, "안경 미연결 · 블루투스 꺼짐", state.lastFailure, true))
                }
                BluetoothAdapter.STATE_ON -> {
                    CompanionRecoveryAccess.reconcile(context)
                    if (waiting && target != null && !automatic) {
                        // Adapter restart invalidates the old scan registrations and
                        // their silence premise, not the authenticated device identity.
                        scanFallback.reset()
                        failures = 0; scheduleWatch(1_000)
                    } else if (!restoreAttempted && !waiting && !automatic && target == null &&
                        state.phase == LinkPhase.DISCONNECTED && adapterEnabled()) {
                        // Opening the app with Bluetooth off leaves restoreLast
                        // unconsumed and without a target. The visible host alone
                        // may resume its ordinary authenticated restore entry.
                        resumeInitialRestore()
                    }
                }
            }
        }
    }
    init {
        context.registerReceiver(adapterChanges, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }, Context.RECEIVER_EXPORTED)
    }
    private fun publish(next: LinkState) {
        if (state != next) { state = next; changed(state) }
    }
    /** Restore only on an explicitly opened app, for the previously authenticated,
     * still-bonded device. Never restore a recording or create a new system bond. */
    fun restoreLast(companion: Boolean = false): Boolean {
        if (closed || (restoreAttempted && !companion) || state.phase != LinkPhase.DISCONNECTED || target != null || !recoveryPermissions()) return false
        val saved = runCatching { remembered.read() }.getOrElse { report("이전 연결 설정 읽기 실패"); return false }
        val classic = saved.optString("classic")
        val ble = saved.optString("ble")
        if (!BluetoothAdapter.checkBluetoothAddress(classic) || !BluetoothAdapter.checkBluetoothAddress(ble)) {
            restoreAttempted = true; return false
        }
        val adapter = runCatching { context.getSystemService(BluetoothManager::class.java).adapter }.getOrNull() ?: return false
        if (!adapterEnabled()) return false
        val bond = runCatching { adapter.getRemoteDevice(classic).bondState }.getOrNull() ?: return false
        // A transient adapter/permission/Binder failure is not a completed restore.
        // Keep the existing visible-host retry available without starting a scan.
        if (!adapterEnabled()) return false
        if (bond != BluetoothDevice.BOND_BONDED) {
            if (bond == BluetoothDevice.BOND_NONE) restoreAttempted = true
            return false
        }
        val device = runCatching {
            RayneoConnection.Device(saved.optString("name", "RayNeo iO"), adapter.getRemoteDevice(ble), classic)
        }.getOrNull() ?: return false
        if (!adapterEnabled()) return false
        restoreAttempted = true
        target = device; bleOnly = false; failures = 0; companionOrigin = companion
        scheduleWatch(1_000)
        return true
    }
    // Only the synchronous failure of the visible-host service start following
    // a successful restoreLast may return that unstarted attempt to the caller.
    // Do not revive an explicit cancellation/revocation, another owner or a live link.
    fun initialRestoreServiceStartFailed() {
        if (closed || !restoreAttempted || !waiting || automatic || companionOrigin ||
            target == null || state.phase != LinkPhase.DISCONNECTED || !state.reconnectWaiting) return
        cancelRetries()
        restoreAttempted = false
        val reason = "자동 연결 서비스 시작 실패"
        publish(LinkState(LinkPhase.DISCONNECTED, reason, reason))
    }

    private fun rememberAuthenticated(device: RayneoConnection.Device) {
        val classic = device.classicAddress ?: return
        runCatching {
            remembered.save(org.json.JSONObject().put("name", device.name).put("classic", classic).put("ble", device.bluetooth.address))
        }.onFailure { report("자동 연결 설정 저장 실패") }
    }
    fun forgetRecovery() {
        restoreAttempted = true
        runCatching { remembered.save(org.json.JSONObject()) }.onFailure { report("자동 연결 설정 해제 실패") }
        cancelRetries()
    }
    fun scan() { cancelRetries(); restoreAttempted = false; transport.scan() }
    fun connect(device: RayneoConnection.Device, diagnostic: Boolean) {
        cancelRetries(); restoreAttempted = false; bleOnly = diagnostic
        if (!diagnostic) target = device
        try { transport.connect(device, diagnostic) }
        catch (failure: Exception) { transport.abortConnection(failure.message ?: "초기 연결 실패") }
    }
    fun cancelRetries() {
        target = null; waiting = false; automatic = false; failures = 0; fastReconnectPending = false
        scanFallback.reset()
        aclWakePending = false; aclWakeUsed = false; lastAutomaticAttemptAt = 0L
        companionWakeChecks.clear(); deferredWakes.clear(); lastCompanionAttemptAt = 0L
        companionOrigin = false; wakeEpochs.clear(); externalWakeAttempts = 0
        clearWatchDeadline()
        main.removeCallbacks(retry); watchScheduled = false; watching = false; transport.stopPresenceWatch()
    }
    private fun companionRecoveryAllowed(): Boolean =
        !companionOrigin || (recoveryPermissions() &&
            runCatching { CompanionRecoveryAccess.configured(context) }.getOrDefault(false))

    // A missing runtime permission is not proof that the approved association
    // was removed. Retain only the waiting target; every actual attempt still
    // requires adapterEnabled() and automaticContinuationAllowed().
    private fun requireCompanionRecovery(): Boolean {
        if (!recoveryPermissions() || !companionOrigin) return true
        return when (CompanionRecoveryAccess.recoveryAdmission(context)) {
            CompanionRecoveryAccess.AssociationAdmission.CURRENT -> true
            CompanionRecoveryAccess.AssociationAdmission.REVOKED -> {
                cancelRetries()
                publish(LinkState(LinkPhase.DISCONNECTED, "자동 감지 해제됨"))
                false
            }
            CompanionRecoveryAccess.AssociationAdmission.UNKNOWN -> {
                // Keep the selected target, without a live scan or a connection
                // attempt. Reuse the one existing retry; do not treat this
                // interrupted watch as evidence of absent glasses.
                if (watching) reportPresenceWindow("association-unavailable")
                clearWatchDeadline()
                transport.stopPresenceWatch()
                watching = false; waiting = true; automatic = false
                publish(LinkState(LinkPhase.DISCONNECTED, "안경 미연결 · 시스템 등록 재확인 대기",
                    state.lastFailure, reconnectWaiting = true))
                if (!watchScheduled && observeRecoveryAvailable()) {
                    watchScheduled = true
                    main.postDelayed(retry, 30_000L)
                }
                false
            }
        }
    }
    fun cancelRecoveryForRevocation() {
        if (waiting || automatic) { cancelRetries(); transport.disconnect(); publish(LinkState(LinkPhase.DISCONNECTED, "자동 감지 해제됨")) }
    }
    fun disconnect() { cancelRetries(); transport.disconnect() }
    fun close() {
        closed = true; cancelRetries()
        runCatching { context.unregisterReceiver(adapterChanges) }
        transport.close()
        history.clearActive()
    }
    fun recoveryPermissions(): Boolean = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    private fun adapterEnabled(): Boolean = recoveryPermissions() && adapterOn()
    private fun adapterOn(): Boolean = runCatching { context.getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true }.getOrDefault(false)
    /** ACL only indicates reachability of a selected device, not app
     * ownership or RNLink authentication. No attempt during an active
     * connection, after explicit cancel, without a bond, or on another peer. */
    private fun onSelectedAclConnected(device: BluetoothDevice) =
        onSelectedReachable({ device.address }, null)

    // The OS adapter supplies a current association on this supervisor's main handler.
    fun onCompanionAppeared(address: String, associationStillCurrent: () -> Boolean, ble: String? = null, source: String = "cdm", epoch: Long = 0, fresh: Boolean = true) {
        if (android.os.Looper.myLooper() != main.looper) return
        val expected = target ?: return
        if (!address.equals(expected.classicAddress, true)) return
        if (!runCatching(associationStillCurrent).getOrDefault(false)) return
        if (state.phase == LinkPhase.CONNECTING && !bleOnly && automatic) {
            deferredWakes.offer(DeferredWake(address, associationStillCurrent, ble, source, epoch))
            return
        }
        if (source in setOf("ble", "cdm") && wakeEpochs[source] != epoch) {
            wakeEpochs[source] = epoch
            // Our own failed GATT/SPP attempt can itself generate a presence
            // callback. Replay that hint without replenishing the retry budget.
            if (fresh) externalWakeAttempts = 0
        }
        // A BLE address hint stays provisional until the existing retry admits it.
        onSelectedReachable({ address }, associationStillCurrent, source, ble)
    }

    private fun onSelectedReachable(addressForEvent: () -> String, associationStillCurrent: (() -> Boolean)?, source: String = "acl-live", ble: String? = null) {
        val expected = target ?: return
        if (closed || !waiting || automatic || bleOnly ||
            state.phase != LinkPhase.DISCONNECTED || !state.reconnectWaiting) return
        if (!observeRecoveryAvailable()) return
        val address = addressForEvent()
        if (!address.equals(expected.classicAddress, true) &&
            !address.equals(expected.bluetooth.address, true)) return
        if (!requireCompanionRecovery()) return
        val now = android.os.SystemClock.elapsedRealtime()
        // Fresh CDM presence shares the short transport gap, not the ACL-only
        // five-minute budget. Neither signal can start a parallel connection.
        if (!confirmedBond(expected)) return
        if (associationStillCurrent != null && !runCatching(associationStillCurrent).getOrDefault(false)) return
        val gap = if (associationStillCurrent == null && aclWakeUsed) 300_000L else aclWakeMinGapMs
        val since = now - maxOf(lastAutomaticAttemptAt, lastCompanionAttemptAt)
        if (associationStillCurrent == null) {
            if (aclWakePending) return
            aclWakeUsed = true
            aclWakePending = true
        } else {
            // Do not overwrite independent ACL or live-link-loss evidence.
            if (externalWakeAttempts >= 3) return // retain the existing filtered watch, not an extra direct loop
            val alreadyPending = companionWakeChecks.isNotEmpty()
            // Keep the rotating address attached to its own freshness check.
            // Do not change the remembered recovery target until dispatch.
            companionWakeChecks[source] = PendingCompanionWake(associationStillCurrent,
                ble?.takeIf { address.equals(expected.classicAddress, true) })
            if (alreadyPending) return
        }
        // Stop the old scan and its callback generation before scheduling the
        // existing single recovery owner. A shortened window is not silence.
        val wake = if (associationStillCurrent == null) "acl" else "companion"
        if (watching) reportPresenceWindow("$wake-wake")
        transport.stopPresenceWatch()
        linkEvidenceEvent("link-lifecycle", "event=selected-$wake-wake-reconnect transportAndOwnerUnknown=true")
        scheduleWatch(if (fastReconnectPending || maxOf(lastAutomaticAttemptAt, lastCompanionAttemptAt) == 0L) 1_000L else (gap - since).coerceAtLeast(1_000L))
    }
    private fun confirmedBond(expected: RayneoConnection.Device): Boolean = runCatching {
        context.getSystemService(BluetoothManager::class.java).adapter
            .getRemoteDevice(checkNotNull(expected.classicAddress)).bondState == BluetoothDevice.BOND_BONDED
    }.getOrDefault(false)
    private fun beginAutomaticAttempt() {
        lastAutomaticAttemptAt = android.os.SystemClock.elapsedRealtime()
        scanFallback.connectionAttempt()
    }
    private fun noteLiveLinkLoss() {
        val stableFor = android.os.SystemClock.elapsedRealtime() - connectedAt
        scanFallback.lost(stableFor)
        if (stableFor >= 120_000L) aclWakeUsed = false
    }
    private fun clearWatchDeadline() {
        watchDeadline?.let(main::removeCallbacks)
        watchDeadline = null
    }
    /** One evidence row per distinct outcome of a bounded window, so a report shows whether
     * the scan was registered at all, which code the OS gave, and what the advertisements
     * were rejected for. Repeats stay quiet except for a liveness pulse. */
    private fun reportPresenceWindow(event: String): PresenceWatchLedger.Window? {
        val window = transport.closePresenceWindow() ?: return null
        if (PresenceWatchLedger.reportable(window, lastPresenceOutcome)) {
            lastPresenceOutcome = window.outcome
            linkEvidenceEvent("link-presence", "event=$event ${window.summary}" +
                " permission=${if (recoveryPermissions()) "ok" else "missing"} adapter=${if (adapterOn()) "on" else "off"}")
        }
        return window
    }
    private fun onWatchWindowElapsed() {
        watchDeadline = null
        if (closed || !watching || automatic || !waiting || target == null) return
        scanFallback.observe(reportPresenceWindow("window"), completeWindow = true)
        // Replace the registration instead of trusting one that stopped delivering.
        transport.stopPresenceWatch()
        watching = false
        startWatch(rearm = true)
    }
    private fun scheduleWatch(delay: Long, reason: String? = state.lastFailure) {
        if (closed || target?.classicAddress == null || !requireCompanionRecovery()) return
        clearWatchDeadline()
        waiting = true; automatic = false
        val available = observeRecoveryAvailable()
        val detail = if (available) "안경 미연결 · 자동 재연결 대기" else "안경 미연결 · 블루투스 또는 근처 기기 권한 확인"
        publish(LinkState(LinkPhase.DISCONNECTED, detail, reason, reconnectWaiting = true))
        main.removeCallbacks(retry)
        watchScheduled = false; watching = false
        if (observeRecoveryAvailable()) { watchScheduled = true; main.postDelayed(retry, delay) }
    }
    // A revoked permission or unavailable adapter is not evidence of an unpaired device.
    private fun bondRemoved(): Boolean {
        val address = target?.classicAddress ?: return false
        if (!adapterEnabled()) return false
        return runCatching {
            context.getSystemService(BluetoothManager::class.java).adapter
                .getRemoteDevice(address).bondState == BluetoothDevice.BOND_NONE
        }.getOrDefault(false)
    }
    private fun stopForRemovedBond() {
        val reason = "기존 시스템 페어링이 해제됨 · 직접 연결 필요"
        linkEvidenceEvent("link-lifecycle", "event=recovery-stopped reason=bond-removed")
        history.event("자동 복구 종료", reason)
        if (CompanionRecoveryAccess.configured(context)) runCatching { CompanionRecoveryAccess.disable(context) }
        // A confirmed removal during automatic connection or a FULL link
        // must invalidate the transport generation, not only its retry target.
        val activeTransport = automatic || state.phase == LinkPhase.FULL
        cancelRetries()
        if (activeTransport) transport.abortConnection(reason)
        publish(LinkState(LinkPhase.DISCONNECTED, reason, reason))
        report(reason)
    }
    private fun retryWatch(reason: String) {
        if (closed || target == null || !requireCompanionRecovery()) return
        clearWatchDeadline()
        val failedWindow = reportPresenceWindow("failed")
        if (watching) scanFallback.observe(failedWindow)
        watching = false
        if (bondRemoved()) { stopForRemovedBond(); return }
        history.event("자동 복구 실패", reason)
        report(reason)
        failures = (failures + 1).coerceAtMost(cooldowns.lastIndex)
        scheduleWatch(if (fastReconnectPending || aclWakePending) 1_000L else cooldowns[failures], reason)
        deferredWakes.drain().forEach { onCompanionAppeared(it.address, it.check, it.ble, it.source, it.epoch, fresh = false) }
    }
    private fun retireUnavailableAclWake() {
        // Classic ACL reachability observed before an unavailable interval is
        // no longer proof of an active peer. Keep unrelated scan/CDM/live-loss
        // evidence and the existing consumed wake budget.
        aclWakePending = false
        companionWakeChecks.remove("acl")
        deferredWakes.remove("acl")
    }

    // Every observed unavailable interval retires ACL evidence, even when
    // the permission refresh/broadcast is coalesced before the delayed retry.
    private fun observeRecoveryAvailable(): Boolean {
        if (adapterEnabled()) return true
        retireUnavailableAclWake()
        CompanionRecoveryAccess.invalidateUnavailableScan(context)
        return false
    }

    private fun startWatch(rearm: Boolean = false) {
        val expected = target ?: return
        if (closed || !waiting || automatic) return
        if (!observeRecoveryAvailable()) return
        clearWatchDeadline()
        if (bondRemoved()) { stopForRemovedBond(); return }
        // Reuse the existing bounded watch cadence to recover an OS scan error.
        CompanionRecoveryAccess.reconcile(context)
        if (!requireCompanionRecovery()) return
        var rejectedCompanionWake = false
        if (fastReconnectPending || aclWakePending || companionWakeChecks.isNotEmpty()) {
            val independentWake = fastReconnectPending || aclWakePending
            val hadCompanionWake = companionWakeChecks.isNotEmpty()
            val wake = currentCompanionWake(companionWakeChecks.values.toList())
            val reason = when {
                aclWakePending -> "selected-acl-connected"
                fastReconnectPending -> "live-link-loss"
                hadCompanionWake -> "selected-companion-appeared"
                else -> "live-link-loss"
            }
            rejectedCompanionWake = !independentWake && hadCompanionWake && !wake.current
            companionWakeChecks.clear()
            fastReconnectPending = false; aclWakePending = false
            if (!rejectedCompanionWake && confirmedBond(expected)) {
                transport.stopPresenceWatch()
                watching = false; waiting = false; automatic = true
                if (!hadCompanionWake || independentWake) beginAutomaticAttempt()
                else {
                    externalWakeAttempts++
                    lastCompanionAttemptAt = android.os.SystemClock.elapsedRealtime()
                    scanFallback.connectionAttempt()
                }
                // Only a still-current hint may replace the existing BLE target.
                // A stale hint, an independent reachability signal, or an address
                // lookup failure keeps the previously authenticated target.
                val attemptTarget = wake.ble?.takeUnless { it.equals(expected.bluetooth.address, true) }?.let { address ->
                    runCatching { context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address) }
                        .getOrNull()?.let { expected.copy(bluetooth = it) }
                } ?: expected
                target = attemptTarget
                linkEvidenceEvent("link-lifecycle", "event=bounded-direct-reconnect after=$reason")
                runCatching { transport.connect(attemptTarget, automatic = true) }
                    .onFailure { transport.abortConnection(it.message ?: "직접 재연결 실패") }
                return
            }
        }
        // Only a remembered authenticated, still-bonded target reaches this point.
        // Android's passive GATT connect is an alternative to app scan callbacks,
        // not a second connection owner. Never retry it endlessly while absent.
        // A revoked CDM event only restores passive watching this turn.
        if (!rejectedCompanionWake && scanFallback.eligible) {
            if (confirmedBond(expected) && scanFallback.claim()) {
                transport.stopPresenceWatch()
                watching = false; waiting = false; automatic = true
                beginAutomaticAttempt()
                linkEvidenceEvent("link-lifecycle", "event=bounded-platform-autoconnect after=scan-unobserved")
                runCatching { transport.connect(expected, automatic = true, platformAutoConnect = true) }
                    .onFailure { transport.abortConnection(it.message ?: "시스템 자동 연결 실패") }
                return
            }
        }
        // A callback-blind filtered scan can stay silent forever even when
        // the remembered glasses return. Reuse the existing bounded direct
        // connection path at a slow cadence; no extra scan, timer or pairing.
        if (!rejectedCompanionWake && scanFallback.blindDirectEligible && confirmedBond(expected) && scanFallback.claimBlindDirect()) {
            transport.stopPresenceWatch()
            watching = false; waiting = false; automatic = true
            beginAutomaticAttempt()
            linkEvidenceEvent("link-lifecycle", "event=bounded-direct-reconnect after=prolonged-scan-silence")
            runCatching { transport.connect(expected, automatic = true) }
                .onFailure { transport.abortConnection(it.message ?: "장기 미감지 후 재연결 실패") }
            return
        }
        if (!rearm) lastPresenceOutcome = null // a new streak starts its own comparison
        watching = true
        // One start row per wait, not per window: a re-arm is counted in the window row.
        if (!rearm) linkEvidenceEvent("link-lifecycle", "event=presence-watch-start")
        runCatching {
            transport.watchPresence(expected, { device ->
                if (!closed && waiting && target === expected && !automatic) {
                    if (!requireCompanionRecovery()) return@watchPresence
                    if (!adapterEnabled()) {
                        // The matched scan was stopped already. No new attempt
                        // until the existing permission/adapter refresh re-arms it.
                        scheduleWatch(1_000L)
                        return@watchPresence
                    }
                    clearWatchDeadline()
                    // A real matching advertisement disproves the earlier
                    // silence even if the following connection attempt fails.
                    scanFallback.observe(reportPresenceWindow("match"))
                    watching = false; waiting = false; automatic = true
                    target = device // Preserve the latest observed BLE address for future recovery.
                    beginAutomaticAttempt()
                    runCatching { transport.connect(device, automatic = true) }
                        .onFailure { transport.abortConnection(it.message ?: "자동 연결 실패") }
                }
            }, ::retryWatch, newStreak = !rearm)
        }.onFailure { retryWatch(it.message ?: "자동 감지 실패") }
        // Only a registration that actually returned gets a deadline; a throw went to
        // retryWatch and already scheduled the next bounded wait.
        if (watching) {
            val deadline = Runnable { onWatchWindowElapsed() }
            watchDeadline = deadline
            main.postDelayed(deadline, watchWindowMs)
        }
    }
    /** Returning to the app can break Android's screen-off scan blind spot.
     * No repeated background probe, no parallel scan/GATT, no new pairing. */
    fun foregroundResumed() {
        val expected = target ?: return
        if (closed || !waiting || automatic || bleOnly || state.phase != LinkPhase.DISCONNECTED) return
        if (!observeRecoveryAvailable() || !confirmedBond(expected) || !requireCompanionRecovery()) return
        // A selected peer's current reachability or live-link-loss request owns
        // the existing retry; do not consume it on a foreground fallback.
        if (fastReconnectPending || aclWakePending || companionWakeChecks.isNotEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - maxOf(lastAutomaticAttemptAt, lastCompanionAttemptAt) < 300_000L) return
        // A partial window is not additional silence, but actual observed
        // advertisements invalidate the earlier silent-window premise.
        if (watching) {
            // Close the partial window *through* the evidence path: a foreground return
            // ends this window early, so it is still not another silent window, but the
            // rejections it already saw must reach the report instead of being dropped.
            val currentWindow = reportPresenceWindow("foreground-partial")
            if (currentWindow?.recoveryOutcome == "observed") {
                scanFallback.observedDuringWatch()
                return
            }
        }
        // The passive probe was already spent and fresh windows still saw
        // nothing. Use its existing foreground re-open budget for the direct
        // authenticated path instead of repeating a callback-blind autoConnect.
        if (!scanFallback.claimForegroundDirect()) return
        clearWatchDeadline()
        main.removeCallbacks(retry)
        watchScheduled = false
        transport.stopPresenceWatch()
        watching = false; waiting = false; automatic = true
        beginAutomaticAttempt()
        linkEvidenceEvent("link-lifecycle", "event=bounded-direct-reconnect after=foreground-passive-exhausted")
        runCatching { transport.connect(expected, automatic = true) }
            .onFailure { transport.abortConnection(it.message ?: "앱 복귀 후 직접 재연결 실패") }
    }
    fun permissionsChanged() {
        if (closed) return
        val available = observeRecoveryAvailable()
        if (!waiting || automatic || target == null) return
        if (!available) {
            clearWatchDeadline()
            main.removeCallbacks(retry); watchScheduled = false; watching = false; transport.stopPresenceWatch()
        } else if (!watchScheduled && !watching) scheduleWatch(1_000)
    }
    override fun onDevice(device: RayneoConnection.Device) = discovered(device)
    override fun onState(text: String, ready: Boolean, busy: Boolean) {
        val wasReady = state.phase == LinkPhase.FULL
        if (ready) {
            scanFallback.connected()
            val recovered = automatic
            waiting = false; automatic = false; failures = 0; fastReconnectPending = false; aclWakePending = false; main.removeCallbacks(retry)
            companionWakeChecks.clear(); deferredWakes.clear()
            externalWakeAttempts = 0; wakeEpochs.clear()
            watchScheduled = false; watching = false; clearWatchDeadline()
            if (!bleOnly && !wasReady) {
                connectedAt = android.os.SystemClock.elapsedRealtime()
                history.event(if (recovered) "자동 재연결 성공" else "연결 성공", active = true)
            }
            target = target?.copy(classicAddress = transport.resolvedClassicAddress ?: target?.classicAddress)
            if (!bleOnly) target?.let { rememberAuthenticated(it); it.classicAddress?.let { classic -> runCatching { CompanionRecoveryAccess.onAuthenticated(context, classic) } } }
            publish(LinkState(if (bleOnly) LinkPhase.BLE_ONLY else LinkPhase.FULL, text))
            return
        }
        // The transport may recover only the failed SPP socket while keeping
        // authenticated BLE. Treat this as a real data-link loss for session
        // cleanup and capture policy, with normal fallback on failure.
        if (busy && wasReady && target?.classicAddress != null) {
            noteLiveLinkLoss()
            history.event("연결 끊김", text, ((android.os.SystemClock.elapsedRealtime() - connectedAt).coerceAtLeast(0L) / 1000), active = false)
            automatic = true; failures = 0; fastReconnectPending = adapterEnabled()
            publish(LinkState(LinkPhase.CONNECTING, text, text, reconnectWaiting = true))
            return
        }
        if (!busy && target?.classicAddress != null && (wasReady || automatic)) {
            if (wasReady) {
                noteLiveLinkLoss()
                history.event("연결 끊김", text, ((android.os.SystemClock.elapsedRealtime() - connectedAt).coerceAtLeast(0L) / 1000), active = false)
                failures = 0; fastReconnectPending = adapterEnabled(); scheduleWatch(1_000, text)
            }
            else retryWatch(text)
            return
        }
        if (!busy && !bleOnly && target != null && CompanionRecoveryAccess.configured(context) &&
            runCatching { remembered.read().optString("classic").equals(target?.classicAddress, true) }.getOrDefault(false)) {
            scheduleWatch(1_000L, text)
            return
        }
        if (!busy && !waiting && !automatic && !bleOnly && target != null && CompanionRecoveryAccess.configured(context)) {
            // A failed manual probe must not prevent restoring the saved authenticated peer.
            target = null; restoreAttempted = false
        }
        if (wasReady && !busy) history.event("연결 종료", text, ((android.os.SystemClock.elapsedRealtime() - connectedAt).coerceAtLeast(0L) / 1000), active = false)
        if (waiting) return // Late callbacks cannot replace the retained failure.
        val phase = if (busy) {
            if (text.startsWith("스캔 중")) LinkPhase.SCANNING else LinkPhase.CONNECTING
        } else LinkPhase.DISCONNECTED
        val failure = when {
            busy -> state.lastFailure
            text == "연결 끊김" || text.startsWith("스캔 완료") -> null
            else -> text
        }
        publish(LinkState(phase, text, failure))
    }
    override fun onFrame(frame: ProtocolCodec.Frame, source: String) = received(frame, source)
    override fun onLog(text: String) = report(text)
    override fun hostCapabilities(generation: Int): Map<String, String> = hostCapabilities.invoke(generation)
    override fun automaticContinuationAllowed(): Boolean = companionRecoveryAllowed()
    override fun capabilityReplyAllowed(): Boolean = !closed && nativeCapabilityReplyAllowed()
    override fun onBleHostCapabilityWritten(generation: Int, capabilities: Map<String, String>) =
        bleHostCapabilityWritten(generation, capabilities)
    override fun onLinkEvidence(category: String, detail: String) = linkEvidenceEvent(category, detail)
}
