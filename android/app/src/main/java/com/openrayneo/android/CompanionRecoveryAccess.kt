// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.companion.ObservingDevicePresenceRequest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/** In-memory evidence for the one independently observed Classic ACL peer.
 * A terminal broadcast for that peer can retire the evidence even if the
 * encrypted saved target is temporarily unreadable. Never admits a new peer. */
internal class RecoveryAclHintState {
    private var address: String? = null
    private var epoch = 0L

    fun observeConnected(verifiedAddress: String): Long {
        if (!matches(verifiedAddress)) epoch++
        address = verifiedAddress
        return epoch
    }

    fun matches(peer: String): Boolean = peer.equals(address, true)
    fun current(ticketEpoch: Long): Boolean = address != null && epoch == ticketEpoch
    fun clear(forceNewEpoch: Boolean = false) {
        if (forceNewEpoch || address != null) epoch++
        address = null
    }
}

/** CDM and a narrowly filtered OS scan supply hints only. The supervisor owns
 * every connection; a hint is never RNLink authentication or FULL. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal object CompanionRecoveryAccess {
    const val ACTION_WAKE = "com.openrayneo.android.COMPANION_RECOVERY"
    const val ACTION_REARM = "com.openrayneo.android.COMPANION_RECOVERY_REARM"
    const val ACTION_SCAN = "com.openrayneo.android.COMPANION_PRESENCE_SCAN"
    private fun prefs(c: Context) = c.getSharedPreferences("companion_link_recovery", Context.MODE_PRIVATE)
    private fun manager(c: Context) = checkNotNull(c.getSystemService(CompanionDeviceManager::class.java))
    private fun bluetooth(c: Context) = c.getSystemService(BluetoothManager::class.java).adapter
    private fun onMain() = Looper.myLooper() == Looper.getMainLooper()
    private fun log(message: String) { Log.i("EDITH-Recovery", message) }
    private var blocked = false
    private var manualPaused = false
    const val MANUAL_PAUSE_MS = 30_000L
    private val pending = RecoveryHintInbox<Reachability>({ it.source }, { it.valid() })
    private val aclPresence = RecoveryAclHintState()
    private var lastAdvertisementAt = -30_000L
    private var lastAdvertisementAddress: String? = null
    private var advertisementEpoch = 0L
    private var lastAdvertisementOffer = -30_000L
    private var lastCdmCheck: (() -> Boolean)? = null
    private var cdmEpoch = 0L
    private var lastWake = -30_000L
    private var armed: CompanionPresenceAdapter.Watch? = null
    private var scanArmed = false
    private var scanTarget: Target? = null
    // A cold PendingIntent error may be the only callback that wakes us.
    // One recovery registration per unsuccessful episode, never a scan loop.
    private var scanErrorRetryFor: Pair<CompanionPresenceAdapter.Watch, Target>? = null
    private var lastScanErrorRetryAt = -60_000L
    // Bound only while BridgeService is alive; true means it owns or declines this hint.
    var live: ((Reachability) -> Boolean)? = null
    internal data class Target(val classic: String, val ble: String)
    internal data class Reachability(val address: String, val ble: String?, val source: String, val epoch: Long, val check: () -> Boolean) {
        fun valid(): Boolean = runCatching(check).getOrDefault(false)
    }

    fun supported(c: Context) = c.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)
    private fun readRemembered(c: Context): Target? {
        val saved = AppSettings(c, "last_authenticated_glasses").read()
        val classic = saved.optString("classic")
        val ble = saved.optString("ble")
        return if (!BluetoothAdapter.checkBluetoothAddress(classic) || !BluetoothAdapter.checkBluetoothAddress(ble)) null
        else Target(classic, ble)
    }
    private fun remembered(c: Context): Target? = runCatching { readRemembered(c) }.getOrNull()
    fun target(c: Context): Target? = runCatching {
        if (c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ||
            c.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) return@runCatching null
        val t = remembered(c) ?: return@runCatching null
        val bt = bluetooth(c) ?: return@runCatching null
        if (!bt.isEnabled || bt.getRemoteDevice(t.classic).bondState != BluetoothDevice.BOND_BONDED) null else t
    }.getOrNull()
    fun matching(c: Context, target: Target): List<AssociationInfo> = runCatching {
        manager(c).myAssociations.filter { !it.isSelfManaged && it.deviceMacAddress?.toString().equals(target.classic, true) }
    }.getOrDefault(emptyList())
    private fun watch(c: Context, readTarget: (Context) -> Target? = ::remembered): CompanionPresenceAdapter.Watch? {
        if (blocked || !supported(c)) return null
        val saved = prefs(c)
        val id = saved.getInt("id", -1)
        val address = saved.getString("address", null) ?: return null
        // An explicitly absent saved consent is decisive even if the encrypted
        // authenticated target cannot be read. Check it before decryption.
        if (id < 0) return null
        val t = readTarget(c) ?: return null
        if (!saved.getString("classic", null).equals(t.classic, true)) return null
        return CompanionPresenceAdapter.Watch(id, address, saved.getLong("revision", 0))
    }
    private fun readAssociation(c: Context, watch: CompanionPresenceAdapter.Watch): CompanionPresenceAdapter.Association? {
        val info = manager(c).myAssociations.singleOrNull { it.id == watch.associationId && !it.isSelfManaged } ?: return null
        val address = info.deviceMacAddress?.toString() ?: return null
        return if (!address.equals(watch.address, true)) null else CompanionPresenceAdapter.Association(info.id, address)
    }
    private fun association(c: Context, watch: CompanionPresenceAdapter.Watch): CompanionPresenceAdapter.Association? =
        runCatching { readAssociation(c, watch) }.getOrNull()
    fun configured(c: Context) = watch(c)?.let { association(c, it) != null } == true

    internal enum class AssociationAdmission { CURRENT, REVOKED, UNKNOWN }

    // Preserve failures from reading the encrypted authenticated target as
    // well as from CDM. The normal configured()/allowed() path stays fail-closed.
    fun recoveryAdmission(c: Context): AssociationAdmission =
        recoveryAdmission({ watch(c, ::readRemembered) }, { readAssociation(c, it) })

    internal fun recoveryAdmission(
        selected: () -> CompanionPresenceAdapter.Watch?,
        association: (CompanionPresenceAdapter.Watch) -> CompanionPresenceAdapter.Association?,
    ): AssociationAdmission = runCatching {
        val current = selected() ?: return@runCatching AssociationAdmission.REVOKED
        if (association(current) == null) AssociationAdmission.REVOKED else AssociationAdmission.CURRENT
    }.getOrDefault(AssociationAdmission.UNKNOWN)
    fun canRearm(c: Context): Boolean = runCatching {
        configured(c) && c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
            c.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            (bluetooth(c)?.isEnabled == false || target(c) != null)
    }.getOrDefault(false)
    private fun allowed(c: Context, w: CompanionPresenceAdapter.Watch): Boolean =
        !manualPaused && watch(c) == w && association(c, w) != null && target(c) != null

    private fun observe(c: Context, id: Int, address: String, start: Boolean) {
        val m = manager(c)
        if (Build.VERSION.SDK_INT >= 36) {
            val request = ObservingDevicePresenceRequest.Builder().setAssociationId(id).build()
            if (start) m.startObservingDevicePresence(request) else m.stopObservingDevicePresence(request)
        } else {
            if (start) m.startObservingDevicePresence(address) else m.stopObservingDevicePresence(address)
        }
    }

    private fun scanIntent(c: Context) = PendingIntent.getBroadcast(c, 774,
        Intent(c, CompanionRecoveryReceiver::class.java).setAction(ACTION_SCAN),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)

    // The existing RayneoConnection presence watch uses this exact manufacturer
    // identity. The last BLE address is only an additional hint; RNLink must
    // still verify the saved Classic identity before any FULL state.
    private fun identityBytes(classic: String) =
        byteArrayOf(6) + classic.split(':').map { it.toInt(16).toByte() }.toByteArray()

    private fun armScan(c: Context, t: Target) {
        if (scanArmed && scanTarget == t) return
        // A prior process may have left the same PendingIntent registered.
        // Replace it once rather than accepting ALREADY_STARTED for stale filters.
        stopScan(c)
        val scanner = bluetooth(c)?.bluetoothLeScanner ?: return
        val filters = listOf(
            ScanFilter.Builder().setManufacturerData(0x5716, identityBytes(t.classic)).build(),
            ScanFilter.Builder().setDeviceAddress(t.ble).build()
        )
        val code = scanner.startScan(filters,
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setReportDelay(0).build(), scanIntent(c))
        scanArmed = code == 0
        scanTarget = t.takeIf { scanArmed }
        log("filtered-os-scan result=$code")
    }
    private fun stopScan(c: Context) {
        runCatching { bluetooth(c)?.bluetoothLeScanner?.stopScan(scanIntent(c)) }
        scanArmed = false; scanTarget = null
    }

    // A scan registration can no longer be trusted across an observed
    // permission/adapter/target gap. Stopping may itself fail without
    // permission; stopScan still clears the local registration cache.
    fun invalidateUnavailableScan(c: Context) {
        // A Classic ACL observation made before an unavailable interval is no
        // longer proof that the peer is still reachable after permission returns.
        clearAclPresence()
        if (scanArmed || scanTarget != null) stopScan(c)
    }

    /** Reconcile on process entry, boot after unlock, and adapter restart.
     * Never create a new association or a system bond here. */
    fun reconcile(c: Context) {
        val w = watch(c)
        if (w == null) {
            if (scanArmed || prefs(c).getInt("id", -1) >= 0) stopScan(c)
            pending.clear()
            return
        }
        val checkedAssociation = runCatching { readAssociation(c, w) }
        if (checkedAssociation.getOrNull() == null) {
            log(if (checkedAssociation.isFailure) "association-query-failed; no recovery admitted"
                else "association-missing; no recovery admitted")
            pending.clear()
            stopScan(c)
            return
        }
        if (armed != w) {
            runCatching { observe(c, checkNotNull(w.associationId), w.address, true) }
                .onSuccess { armed = w }
                .onFailure { log("observe-failed type=" + it.javaClass.simpleName) }
        }
        val t = target(c)
        if (t == null) invalidateUnavailableScan(c)
        else runCatching { armScan(c, t) }.onFailure { e -> log("scan-arm-failed type=" + e.javaClass.simpleName) }
    }
    fun adapterOff() { aclPresence.clear(forceNewEpoch = true); pending.clear(); scanArmed = false; scanTarget = null; scanErrorRetryFor = null; armed = null; lastAdvertisementAddress = null; lastAdvertisementAt = -30_000L; lastAdvertisementOffer = -30_000L; advertisementEpoch++; lastCdmCheck = null }
    fun pauseManual() { manualPaused = true; pending.clear() }
    fun resumeManual() { manualPaused = false }
    fun onAuthenticated(c: Context, classic: String) {
        val old = prefs(c).getString("classic", null)
        if (old != null && !old.equals(classic, true)) disable(c)
        else reconcile(c)
    }

    /** The UI selects the exact previously RNLink-authenticated and still bonded
     * Classic device, including while connected BLE advertisements are absent. */
    fun enable(c: Context, expected: Target, info: AssociationInfo, owned: Boolean = false) {
        check(onMain() && supported(c))
        check(target(c) == expected && matching(c, expected).any { it.id == info.id }) {
            "현재 인증된 안경의 시스템 등록을 확인하지 못했습니다."
        }
        val saved = prefs(c)
        val keepOwned = owned || (saved.getInt("id", -1) == info.id && saved.getBoolean("owned", false))
        check(saved.edit().putInt("id", info.id).putString("address", expected.classic)
            .putString("classic", expected.classic).putBoolean("owned", keepOwned)
            .putLong("revision", saved.getLong("revision", 0) + 1).commit()) { "자동 재연결 설정 저장 실패" }
        blocked = false; resumeManual(); pending.clear()
        try {
            observe(c, info.id, expected.classic, true)
            armed = watch(c)
            armScan(c, expected)
            // The already-running bridge was initially started before consent.
            // Refresh its START_STICKY policy without starting any feature.
            runCatching { c.startForegroundService(Intent(c, BridgeService::class.java).setAction(ACTION_REARM)) }
                .onFailure { log("consent-rearm-start-failed type=" + it.javaClass.simpleName) }
        } catch (failure: Exception) {
            runCatching { disable(c) }
            throw failure
        }
    }
    fun discardNewAssociation(c: Context, id: Int) {
        if (prefs(c).getInt("id", -1) != id) runCatching { manager(c).disassociate(id) }
    }
    fun disable(c: Context) {
        check(onMain())
        blocked = true; pending.clear(); armed = null; aclPresence.clear(forceNewEpoch = true)
        val saved = prefs(c)
        val id = saved.getInt("id", -1)
        val address = saved.getString("address", null)
        val owned = saved.getBoolean("owned", false)
        check(saved.edit().remove("id").remove("address").remove("classic").remove("owned")
            .putLong("revision", saved.getLong("revision", 0) + 1).commit()) { "자동 재연결 설정 해제 실패" }
        stopScan(c)
        if (id >= 0 && address != null) {
            runCatching { observe(c, id, address, false) }
            if (owned) discardNewAssociation(c, id)
        }
    }

    private fun offer(c: Context, w: CompanionPresenceAdapter.Watch, ble: String?, source: String, epoch: Long = 0, current: () -> Boolean) {
        val classic = remembered(c)?.classic ?: return
        val ticket = Reachability(classic, ble, source, epoch) { allowed(c, w) && current() }
        if (!ticket.valid()) return
        if (live?.invoke(ticket) == true) return
        // Retain independent current evidence; BLE freshness is based on the
        // actual scan observation rather than a blanket 10s cold-start timeout.
        pending.offer(ticket)
        val now = SystemClock.elapsedRealtime()
        if (now - lastWake < 5_000L) return
        lastWake = now
        runCatching { c.startForegroundService(Intent(c, BridgeService::class.java).setAction(ACTION_WAKE)) }
            .onFailure { log("foreground-start-failed type=" + it.javaClass.simpleName) }
    }
    fun adapter(c: Context): CompanionPresenceAdapter = CompanionPresenceAdapter(
        onOwnerThread = ::onMain,
        currentWatch = { watch(c) },
        currentAssociation = { association(c, it) },
        onReachable = { _, current ->
            if (lastCdmCheck?.let { runCatching(it).getOrDefault(false) } != true) cdmEpoch++
            lastCdmCheck = current
            watch(c)?.let { w -> offer(c, w, null, "cdm", cdmEpoch, current) }
        })
    fun onScan(c: Context, intent: Intent) {
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (error != 0) {
            scanArmed = false
            log("filtered-os-scan-error code=$error")
            // A live supervisor already reconciles registrations. With no live
            // owner, an error-only cold wake otherwise leaves the scan absent.
            // Re-arm once on registration/internal failures, never infer
            // reachability, start a service, connect, or retry a rate limit.
            if (live != null || error !in setOf(ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED,
                    ScanCallback.SCAN_FAILED_INTERNAL_ERROR)) return
            val w = watch(c) ?: return
            val t = target(c) ?: run { invalidateUnavailableScan(c); return }
            if (!allowed(c, w)) return
            val now = SystemClock.elapsedRealtime()
            val key = w to t
            if (scanErrorRetryFor == key || now - lastScanErrorRetryAt < 60_000L) return
            scanErrorRetryFor = key
            lastScanErrorRetryAt = now
            runCatching { armScan(c, t) }.onFailure { log("scan-error-rearm-failed type=" + it.javaClass.simpleName) }
            return
        }
        val w = watch(c) ?: return
        val t = target(c) ?: run { invalidateUnavailableScan(c); return }
        if (!allowed(c, w)) return
        val results = intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java) ?: return
        val expected = identityBytes(t.classic)
        val now = SystemClock.elapsedRealtime()
        val result = results.asSequence().filter { r ->
            val data = r.scanRecord?.getManufacturerSpecificData(0x5716)
            recentRecoveryAdvertisement(now, r.timestampNanos / 1_000_000L) &&
                r.isConnectable && if (data != null) {
                    data.size >= expected.size && data.copyOfRange(0, expected.size).contentEquals(expected)
                } else r.device.address.equals(t.ble, true)
        }.maxByOrNull { it.timestampNanos } ?: return
        val ble = result.device.address
        if (!BluetoothAdapter.checkBluetoothAddress(ble)) return
        val observed = result.timestampNanos / 1_000_000L
        val previous = lastAdvertisementAt
        if (observed <= previous) return // delayed/duplicate observations cannot renew an epoch
        // An actually matched fresh advertisement, not registration success,
        // ends the failed episode. The retry cooldown still applies.
        scanErrorRetryFor = null
        val changed = !ble.equals(lastAdvertisementAddress, true)
        if (changed || observed - previous >= 60_000L) advertisementEpoch++
        lastAdvertisementAt = observed
        lastAdvertisementAddress = ble
        // Log an actual identity match on arrival/address change, not every packet.
        if (changed || observed - previous >= 60_000L) log("advertisement manufacturerIdentity=${result.scanRecord?.getManufacturerSpecificData(0x5716) != null} addressChanged=${!ble.equals(t.ble, true)} bonded=true connectable=true")
        if (!changed && now - lastAdvertisementOffer < 2_000L) return
        lastAdvertisementOffer = now
        val epoch = advertisementEpoch
        offer(c, w, ble, "ble", epoch) {
            advertisementEpoch == epoch && recentRecoveryAdvertisement(SystemClock.elapsedRealtime(), lastAdvertisementAt)
        }
    }
    private fun clearAclPresence() {
        aclPresence.clear()
        pending.remove("acl")
    }

    fun onAcl(c: Context, intent: Intent) {
        val d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
        val transport = intent.getIntExtra("android.bluetooth.device.extra.TRANSPORT", BluetoothDevice.TRANSPORT_AUTO)
        if (transport == BluetoothDevice.TRANSPORT_LE) return
        if (intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED ||
            intent.action == BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED) {
            // Negative evidence does not require reading the encrypted target.
            // The currently observed peer was already matched at admission.
            // Retire its old hint even if that store is temporarily unreadable;
            // unrelated or LE events must not retire it.
            if (!aclPresence.matches(d.address) && !d.address.equals(remembered(c)?.classic, true)) return
            clearAclPresence()
            log("acl-disconnected classicAddressMatch=true transport=$transport")
            return
        }
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        if (!d.address.equals(remembered(c)?.classic, true)) return
        val w = watch(c) ?: return
        val t = target(c) ?: run { invalidateUnavailableScan(c); return }
        if (!d.address.equals(t.classic, true)) return
        val epoch = aclPresence.observeConnected(d.address)
        log("acl-connected classicAddressMatch=true bonded=true transport=$transport")
        reconcile(c)
        offer(c, w, null, "acl", epoch) { aclPresence.current(epoch) }
    }
    fun takeWake(): List<Reachability> {
        check(onMain())
        return pending.drain()
    }
    fun onBoot(c: Context) {
        reconcile(c)
        // Boot/update must re-establish the single supervisor even if a scan
        // registered successfully: registration is not proof of callbacks, and
        // the process must be able to observe subsequent adapter state changes.
        if (canRearm(c)) runCatching {
            c.startForegroundService(Intent(c, BridgeService::class.java).setAction(ACTION_REARM))
        }.onFailure { log("boot-rearm-start-failed type=" + it.javaClass.simpleName) }
    }
}

/** No transport, audio, or model owner. */
@Suppress("DEPRECATION")
class CompanionRecoveryService : CompanionDeviceService() {
    private val adapter by lazy { CompanionRecoveryAccess.adapter(applicationContext) }
    override fun onDestroy() {
        adapter.reset()
        super.onDestroy()
    }
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        Log.i("EDITH-Recovery", "cdm-legacy-appeared")
        adapter.onAssociation(associationInfo.id, associationInfo.deviceMacAddress?.toString(), CompanionPresenceAdapter.Event.APPEARED)
    }
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        Log.i("EDITH-Recovery", "cdm-legacy-disappeared")
        adapter.onAssociation(associationInfo.id, associationInfo.deviceMacAddress?.toString(), CompanionPresenceAdapter.Event.DISAPPEARED)
    }
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (Build.VERSION.SDK_INT < 36) return
        val source = when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED, DevicePresenceEvent.EVENT_BLE_DISAPPEARED -> CompanionPresenceAdapter.Source.BLE
            DevicePresenceEvent.EVENT_BT_CONNECTED, DevicePresenceEvent.EVENT_BT_DISCONNECTED -> CompanionPresenceAdapter.Source.CLASSIC
            else -> CompanionPresenceAdapter.Source.LEGACY
        }
        val kind = when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED, DevicePresenceEvent.EVENT_BT_CONNECTED -> CompanionPresenceAdapter.Event.APPEARED
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED, DevicePresenceEvent.EVENT_BT_DISCONNECTED -> CompanionPresenceAdapter.Event.DISAPPEARED
            6 -> CompanionPresenceAdapter.Event.REMOVED
            else -> CompanionPresenceAdapter.Event.IGNORE
        }
        Log.i("EDITH-Recovery", "cdm event=${event.event} source=$source")
        adapter.onPresenceEvent(event.associationId, kind, source)
    }
}

/** OS scan PendingIntent and protected boot/ACL broadcasts. All hints are revalidated. */
class CompanionRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            CompanionRecoveryAccess.ACTION_SCAN -> CompanionRecoveryAccess.onScan(context, intent)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> CompanionRecoveryAccess.onBoot(context)
        }
    }
}

/** Bluetooth is a privileged process, not necessarily the system UID. Only the
 * protected ACL broadcast is accepted by this exported receiver. */
class CompanionRecoveryAclReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED,
                BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED)) CompanionRecoveryAccess.onAcl(context, intent)
    }
}
