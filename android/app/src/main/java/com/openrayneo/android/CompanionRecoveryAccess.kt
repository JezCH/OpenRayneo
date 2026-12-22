// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock

/** One explicit, local-only recovery consent, separate from map-launch consent.
 * An association or positive presence signal is NOT authentication or FULL. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal object CompanionRecoveryAccess {
    const val ACTION_WAKE = "com.openrayneo.android.COMPANION_RECOVERY"
    private fun prefs(c: Context) = c.getSharedPreferences("companion_link_recovery", Context.MODE_PRIVATE)
    private fun manager(c: Context) = checkNotNull(c.getSystemService(CompanionDeviceManager::class.java))
    private fun onMain() = Looper.myLooper() == Looper.getMainLooper()
    private var blocked = false
    private var pending: Reachability? = null
    internal data class Target(val classic: String, val ble: String)
    internal data class Reachability(val address: String, val until: Long, val check: () -> Boolean) {
        fun valid(): Boolean = SystemClock.elapsedRealtime() <= until && runCatching(check).getOrDefault(false)
    }

    fun supported(c: Context) = c.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)
    fun configured(c: Context) = !blocked && prefs(c).getInt("id", -1) >= 0
    fun target(c: Context): Target? = runCatching {
        if (c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ||
            c.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) return@runCatching null
        val saved = AppSettings(c, "last_authenticated_glasses").read()
        val classic = saved.optString("classic")
        val ble = saved.optString("ble")
        if (!BluetoothAdapter.checkBluetoothAddress(classic) || !BluetoothAdapter.checkBluetoothAddress(ble)) return@runCatching null
        val bluetooth = c.getSystemService(BluetoothManager::class.java).adapter ?: return@runCatching null
        if (!bluetooth.isEnabled || bluetooth.getRemoteDevice(classic).bondState != BluetoothDevice.BOND_BONDED) return@runCatching null
        Target(classic, ble)
    }.getOrNull()

    fun matching(c: Context, target: Target): List<AssociationInfo> = runCatching {
        manager(c).myAssociations.filter { !it.isSelfManaged && it.deviceMacAddress?.toString().equals(target.ble, true) }
    }.getOrDefault(emptyList())

    private fun watch(c: Context): CompanionPresenceAdapter.Watch? {
        if (!configured(c)) return null
        val saved = prefs(c)
        val target = target(c) ?: return null
        val address = saved.getString("address", null) ?: return null
        if (!address.equals(target.ble, true) || !saved.getString("classic", null).equals(target.classic, true)) return null
        return CompanionPresenceAdapter.Watch(saved.getInt("id", -1), address, saved.getLong("revision", 0))
    }

    private fun association(c: Context, watch: CompanionPresenceAdapter.Watch): CompanionPresenceAdapter.Association? {
        val info = manager(c).myAssociations.singleOrNull { it.id == watch.associationId && !it.isSelfManaged } ?: return null
        val address = info.deviceMacAddress?.toString() ?: return null
        return CompanionPresenceAdapter.Association(info.id, address)
    }

    private fun observe(c: Context, id: Int, address: String, start: Boolean) {
        val m = manager(c)
        if (Build.VERSION.SDK_INT >= 36) {
            val request = ObservingDevicePresenceRequest.Builder().setAssociationId(id).build()
            if (start) m.startObservingDevicePresence(request) else m.stopObservingDevicePresence(request)
        } else {
            if (start) m.startObservingDevicePresence(address) else m.stopObservingDevicePresence(address)
        }
    }

    /** Called only from the explicit phone UI, while the same glasses are FULL. */
    fun enable(c: Context, expected: Target, info: AssociationInfo) {
        check(onMain() && supported(c))
        check(target(c) == expected && matching(c, expected).any { it.id == info.id }) { "현재 안경의 BLE 부속 기기 등록을 확인하지 못했습니다." }
        disable(c)
        val saved = prefs(c)
        check(saved.edit().putInt("id", info.id).putString("address", expected.ble)
            .putString("classic", expected.classic).putLong("revision", saved.getLong("revision", 0) + 1).commit()) {
            "자동 재연결 설정 저장 실패"
        }
        blocked = false
        try {
            observe(c, info.id, expected.ble, true)
        } catch (failure: Exception) {
            runCatching { disable(c) }
            throw failure
        }
    }

    /** Clear the local authorization BEFORE asking Android to stop observation.
     * Never remove the system bond or a potentially shared association. */
    fun disable(c: Context) {
        check(onMain())
        blocked = true
        pending = null
        val saved = prefs(c)
        val id = saved.getInt("id", -1)
        val address = saved.getString("address", null)
        check(saved.edit().remove("id").remove("address").remove("classic")
            .putLong("revision", saved.getLong("revision", 0) + 1).commit()) { "자동 재연결 설정 해제 실패" }
        if (id >= 0 && address != null) runCatching { observe(c, id, address, false) }
    }

    fun adapter(c: Context): CompanionPresenceAdapter = CompanionPresenceAdapter(
        onOwnerThread = ::onMain,
        currentWatch = { watch(c) },
        currentAssociation = { association(c, it) },
        onReachable = { address, current ->
            if (pending?.valid() != true) {
                val ticket = Reachability(address, SystemClock.elapsedRealtime() + 10_000L, current)
                if (ticket.valid()) {
                    pending = ticket
                    runCatching { c.startForegroundService(Intent(c, BridgeService::class.java).setAction(ACTION_WAKE)) }
                        .onFailure { if (pending === ticket) pending = null }
                }
            }
        }
    )

    fun takeWake(): Reachability? {
        check(onMain())
        val result = pending
        pending = null
        return result?.takeIf { it.valid() }
    }
}

/** System-bound only. The platform service has no transport, capture or model owner. */
@Suppress("DEPRECATION")
class CompanionRecoveryService : CompanionDeviceService() {
    private val adapter by lazy { CompanionRecoveryAccess.adapter(applicationContext) }

    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        adapter.onAssociation(associationInfo.id, associationInfo.deviceMacAddress?.toString(), CompanionPresenceAdapter.Event.APPEARED)
    }
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        adapter.onAssociation(associationInfo.id, associationInfo.deviceMacAddress?.toString(), CompanionPresenceAdapter.Event.DISAPPEARED)
    }
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (Build.VERSION.SDK_INT < 36) return
        val kind = when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED, DevicePresenceEvent.EVENT_BT_CONNECTED -> CompanionPresenceAdapter.Event.APPEARED
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED, DevicePresenceEvent.EVENT_BT_DISCONNECTED -> CompanionPresenceAdapter.Event.DISAPPEARED
            // DevicePresenceEvent.EVENT_ASSOCIATION_REMOVED (value 6) was added in API 36.1; compileSdk is 36.
            6 -> CompanionPresenceAdapter.Event.REMOVED
            else -> CompanionPresenceAdapter.Event.IGNORE
        }
        adapter.onPresenceEvent(event.associationId, kind)
    }
}
