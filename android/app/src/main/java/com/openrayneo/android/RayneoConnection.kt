// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@SuppressLint("MissingPermission") // Activity grants SCAN and CONNECT before invoking this controller.
internal class RayneoConnection(private val context: Context, private val listener: Listener) {
    data class Device(val name: String, val bluetooth: BluetoothDevice, val classicAddress: String?)
    interface Listener {
        fun onDevice(device: Device)
        fun onState(text: String, ready: Boolean, busy: Boolean)
        fun onLog(text: String)
        fun onFrame(frame: ProtocolCodec.Frame, source: String) {}
        // The owner supplies the same truthful feature registry as SPP.
        fun automaticContinuationAllowed(): Boolean = true
        fun hostCapabilities(generation: Int): Map<String, String> = emptyMap()
        // A valid empty registry is different from a connection that is closing.
        fun capabilityReplyAllowed(): Boolean = true
        fun onBleHostCapabilityWritten(generation: Int, capabilities: Map<String, String>) {}
        fun onLinkEvidence(category: String, detail: String) {}
    }

    private val adapter = context.getSystemService(BluetoothManager::class.java).adapter
    private val main = Handler(Looper.getMainLooper())
    private val io = SppIoQueue()
    private var gatt: BluetoothGatt? = null
    @Volatile private var socket: BluetoothSocket? = null
    private var activeScan: ScanCallback? = null
    private var scanTimeout: Runnable? = null
    private var presenceScan: ScanCallback? = null
    private val presence = PresenceWatchLedger()
    private var automaticConnection = false
    private var platformAutoConnectWaiting = false
    private var ready = false
    // A failed initial connect and a lost established data link are separate
    // recovery phases. The initial retry must not spend the live-link budget.
    private val sppRecovery = SppRecoveryBudget()
    private var sppReadyAt = 0L
    private var sppConnectDeadline: Runnable? = null
    private var expectedAddress: String? = null
    val resolvedClassicAddress: String? get() = expectedAddress
    private var classicAddress = byteArrayOf()
    private var identity = byteArrayOf()
    private var send: BluetoothGattCharacteristic? = null
    private var pairInfo: BluetoothGattCharacteristic? = null
    private var receiveCharacteristic: BluetoothGattCharacteristic? = null
    private val identityGate = BleIdentityGate()
    private var pairingSequence = 0
    private var notificationSequence = 0
    private var bleDecoder = ProtocolCodec.StreamDecoder()
    private var authenticationHandled = false
    private var pairingStarted = false
    private var connectionPairValue: Byte = 1
    // Keep a bounded request until this connection's authentication succeeds.
    private var pendingCapability: ProtocolCodec.Frame? = null
    private var pendingCapabilityAt = 0L
    // Local ingress revision, not a protocol correlation ID. A delayed
    // unsent-write callback must not resurrect a query superseded on BLE.
    private var capabilityRequestRevision = 0L
    private var earlyCapabilitySequence = 0x6a00
    private var earlyCapabilityStatus = "미수신"
    private var initialLauncherStatus = "미조회"
    private var initialLauncherWait: Runnable? = null
    private val initialLauncherProbe = InitialLauncherProbe()
    private var peerConnectionStatus = "미수신"
    private var peerRegistrationStatus = "미수신"
    val linkEvidence: String get() =
        "BLE 인증=${if (authenticationHandled) "통과" else "미확인"} · SPP 소켓=${if (ready && !bleOnly) "연결" else "미확인"}\n" +
        "기기 연결 상태(cmd22)=$peerConnectionStatus · 등록 상태(cmd23)=$peerRegistrationStatus\n" +
        "BLE 기능 협상=$earlyCapabilityStatus · 초기 BLE 상태 조회=$initialLauncherStatus · 펌웨어 서비스 준비는 별도 검증"
    private var bleOnly = false
    private var blePayloadSize = 20
    private data class BleWrite(val bytes: ByteArray, val completion: String?, val callback: ((Result<Unit>) -> Unit)? = null,
                                val beforeWrite: (() -> Boolean)? = null,
                                val onBusyNotSubmitted: (() -> Unit)? = null,
                                val optionalInitialLauncherProbe: Boolean = false)
    private val bleWrites = ArrayDeque<BleWrite>()
    private var bleWriting = false
    private var bleBusyRetries = 0
    private var bleRetry: Runnable? = null
    private var bleWriteTimeout: Runnable? = null
    private val busyDelays = longArrayOf(80, 160, 320, 640)
    @Volatile private var generation = 0
    val connectionGeneration: Int get() = generation
    val authenticatedBleGeneration: Int? get() = generation.takeIf { authenticationHandled && gatt != null && !bleOnly }
    private var bondReceiver: BroadcastReceiver? = null
    private var connectionStage = "연결 대기 중"
    private val timeout = Runnable { fail("연결 시간 초과: $connectionStage", "connection-timeout") }
    private var sppAttempt = 0
    private var bleRxBytes = 0L
    private var bleRxFrames = 0L
    private var bleRxAcks = 0L
    private data class SppRxSnapshot(val bytes: Long = 0, val frames: Long = 0, val acks: Long = 0, val pending: Int = 0, val lastRead: Long = -1)
    private class SppRxEvidence(val session: Int, val attempt: Int) {
        @Volatile var snapshot = SppRxSnapshot()
        val maxAckQueueMs = AtomicLong(0)
        val ackBatches = AtomicLong(0)
        val writeFence = SppSocketWriteFence()
    }
    private var sppRxEvidence: SppRxEvidence? = null
    private fun sppWriteAvailable(): Boolean =
        ready && !bleOnly && socket != null && sppRxEvidence?.writeFence?.open == true
    val diagnosticScope: String get() = "g=$generation spp=$sppAttempt auth=$authenticationHandled ready=$ready"
    fun recordDiagnosticEnvironment() {
        environmentEvidence("user-marker")
        evidence("link-decoder", "event=snapshot source=BLE bytes=$bleRxBytes frames=$bleRxFrames acks=$bleRxAcks ${bleDecoder.diagnosticState}")
        val spp = sppRxEvidence?.takeIf { it.session == generation && it.attempt == sppAttempt }?.snapshot
        if (spp != null) {
            val age = if (spp.lastRead < 0L) -1L else android.os.SystemClock.elapsedRealtime() - spp.lastRead
            evidence("link-decoder", "event=snapshot source=SPP bytes=${spp.bytes} frames=${spp.frames} acks=${spp.acks} pending=${spp.pending} lastReadAgeMs=$age ackQueueMaxMs=${sppRxEvidence?.maxAckQueueMs?.get() ?: 0} ackBatches=${sppRxEvidence?.ackBatches?.get() ?: 0}")
        } else evidence("link-decoder", "event=snapshot source=SPP reader=absent")
    }

    // Only fixed labels, counts and booleans. No identities, raw packet data,
    // error messages or conversation content enter the persistent timeline.
    private fun evidence(category: String, detail: String) {
        runCatching {
            listener.onLinkEvidence(category, "g=$generation spp=$sppAttempt mono=${android.os.SystemClock.elapsedRealtime()} auth=$authenticationHandled gattObject=${gatt != null} socketObject=${socket != null} ready=$ready $detail")
        }
    }
    private fun environmentEvidence(event: String) {
        fun permission(pkg: String): String = runCatching {
            context.packageManager.getApplicationInfo(pkg, 0)
            if (context.packageManager.checkPermission(android.Manifest.permission.BLUETOOTH_CONNECT, pkg) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED) "allowed" else "denied"
        }.getOrDefault("not-visible")
        evidence("link-environment", "event=$event globalPermission=${permission("com.rayneo.venus.pub")} chinaPermission=${permission("com.rayneo.venus")} permissionNotConnection=true")
    }
    fun observeAcl(device: BluetoothDevice, action: String, linkTransport: Int = BluetoothDevice.TRANSPORT_AUTO) {
        val matches = runCatching {
            device.address.equals(expectedAddress, true) || device.address.equals(gatt?.device?.address, true)
        }.getOrDefault(false)
        if (!matches) return
        val event = when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> "connected"
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> "disconnected"
            BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED -> "disconnect-requested"
            else -> return
        }
        evidence("link-acl", "event=$event transport=$linkTransport initiatorUnknown=true")
        android.util.Log.i("EDITH-Recovery", "acl event=$event transport=$linkTransport classicMatch=${device.address.equals(expectedAddress, true)}")
    }

    fun showBonded() {
        check(adapter.isEnabled) { "먼저 휴대폰 블루투스를 켜세요" }
        adapter.bondedDevices.filter { it.name?.contains("RayNeo", true) == true }.forEach {
            listener.onDevice(Device(it.name ?: "RayNeo iO", it, it.address))
        }
    }

    fun scan() {
        check(adapter.isEnabled) { "먼저 휴대폰 블루투스를 켜세요" }
        check(gatt == null) { "먼저 현재 연결을 끊으세요" }
        stopScan()
        val scanner = checkNotNull(adapter.bluetoothLeScanner) { "블루투스 검색을 사용할 수 없습니다" }
        val callback = newScanCallback()
        activeScan = callback
        state("스캔 중: 안경 찾는 중…", busy = true)
        try {
            scanner.startScan(null,
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            val expiry = Runnable {
                if (activeScan === callback) {
                    stopScan(); state("스캔 완료, 연결할 안경을 선택하세요")
                }
            }
            scanTimeout = expiry
            main.postDelayed(expiry, 12_000)
        } catch (error: Exception) {
            stopScan()
            state("BLE 스캔 시작 실패: ${error.message ?: error.javaClass.simpleName}")
            throw error
        }
    }

    /** A filtered, low-power presence watch for a previously authenticated device.
     * No connection attempt, bonding, scan timeout or public scan-state events while absent.
     * The service must remain running; a stopped scan cannot deliver a valid match.
     *
     *  The owner decides how long one registration is trusted ([PresenceWatchLedger]);
     * [newStreak] `false` re-registers the same wait after a bounded window ended with no
     * decision, so a scan whose callbacks stopped silently is replaced instead of waited on
     * forever. Every attempt is counted, and nothing about a peer (address, advertisement
     * payload, name) leaves this class.
     */
    fun watchPresence(device: Device, found: (Device) -> Unit, failed: (String) -> Unit, newStreak: Boolean = true) {
        check(adapter.isEnabled) { "블루투스 꺼짐" }
        if (gatt != null || socket != null) {
            evidence("link-presence", "event=watch-blocked reason=previous-link watch=${presence.watch}")
            throw IllegalStateException("기존 연결 정리 대기")
        }
        stopScan()
        if (newStreak) presence.begin()?.let { evidence("link-presence", "event=abandoned ${it.summary}") }
        val scanner = checkNotNull(adapter.bluetoothLeScanner)
        val classic = checkNotNull(device.classicAddress)
        val addressBytes = classic.split(':').map { it.toInt(16).toByte() }.toByteArray()
        check(addressBytes.size == 6)
        val filters = listOf(
            ScanFilter.Builder().setDeviceAddress(device.bluetooth.address).build(),
            ScanFilter.Builder().setManufacturerData(0x5716, byteArrayOf(6) + addressBytes).build()
        )
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                main.post {
                    if (presenceScan !== this || activeScan !== this) return@post
                    // Match the cold OS-scan admission rule: delivery time is
                    // not observation time. Stale results cannot prove return
                    // or consume the fresh scan's recovery evidence.
                    if (!recentRecoveryAdvertisement(android.os.SystemClock.elapsedRealtime(),
                            result.timestampNanos / 1_000_000L)) return@post
                    presence.advertisement(result.isConnectable)
                    android.util.Log.d("EDITH-Recovery", "watch-advertisement connectable=${result.isConnectable} addressChanged=${!result.device.address.equals(device.bluetooth.address, true)}")
                    if (!result.isConnectable) return@post
                    val data = result.scanRecord?.getManufacturerSpecificData(0x5716)
                    val advertised = data?.takeIf { it.size >= 7 && it[0] == 6.toByte() }?.copyOfRange(1, 7)?.let(::addressString)
                    if (advertised != null && !advertised.equals(classic, true)) {
                        presence.reject(PresenceWatchLedger.Reject.IDENTITY_MISMATCH); return@post
                    }
                    if (!result.device.address.equals(device.bluetooth.address, true) && !classic.equals(advertised, true)) {
                        presence.reject(PresenceWatchLedger.Reject.IDENTITY_UNCONFIRMED); return@post
                    }
                    // Automatic recovery must never recreate a removed system bond.
                    val bonded = runCatching { adapter.getRemoteDevice(classic).bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
                    if (!bonded) {
                        presence.reject(PresenceWatchLedger.Reject.BOND_NOT_CONFIRMED)
                        stopScan(); failed("기존 페어링을 확인해야 합니다"); return@post
                    }
                    presence.match()
                    android.util.Log.i("EDITH-Recovery", "watch-match manufacturerIdentity=${classic.equals(advertised, true)} bonded=true")
                    stopScan()
                    found(Device(device.name, result.device, classic))
                }
            }
            override fun onScanFailed(errorCode: Int) {
                main.post {
                    if (presenceScan !== this) return@post
                    presence.scanFailed(errorCode)
                    stopScan(); failed("자동 감지 일시 중단: $errorCode")
                }
            }
        }
        activeScan = callback; presenceScan = callback
        try {
            scanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setReportDelay(0L).build(), callback)
            presence.arm(true)
            // One registration per window; re-arming the same wait is counted but not logged,
            // so a long absence leaves a bounded number of rows (see PresenceWatchLedger).
            if (newStreak) evidence("link-presence", "event=watch-armed watch=${presence.watch} windows=${presence.windows} filters=${filters.size} mode=low-power")
        } catch (error: Exception) {
            presence.arm(false)
            evidence("link-presence", "event=watch-arm-failed watch=${presence.watch} windows=${presence.windows}")
            stopScan(); throw error
        }
    }

    /** Closes the bounded window that is open now. `null` means this streak never armed, so
     * there is nothing to report; the caller keeps its previous reported outcome. */
    fun closePresenceWindow(): PresenceWatchLedger.Window? = presence.close()
    fun stopPresenceWatch() { if (presenceScan != null) stopScan() }

    // A stopped scan can still have callbacks queued on Android's main thread.
    private fun newScanCallback() = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            main.post {
                if (activeScan !== this) return@post
                val record = result.scanRecord
                val name = record?.deviceName ?: result.device.name ?: ""
                val manufacturer = record?.getManufacturerSpecificData(0x5716)
                val matches = name.contains("RayNeo iO", true) ||
                    record?.serviceUuids?.any { it.uuid == SERVICE } == true ||
                    (manufacturer != null && manufacturer.size >= 7 && manufacturer[0] == 6.toByte())
                if (!matches) return@post
                val address = manufacturer?.takeIf { it.size >= 7 && it[0] == 6.toByte() }
                    ?.copyOfRange(1, 7)?.let(::addressString)
                listener.onDevice(Device(name.ifEmpty { "RayNeo iO" }, result.device, address))
            }
        }
        override fun onScanFailed(errorCode: Int) {
            main.post {
                if (activeScan !== this) return@post
                stopScan(); state("BLE 스캔 실패: $errorCode")
            }
        }
    }

    fun connect(device: Device, bleOnly: Boolean = false, automatic: Boolean = false, platformAutoConnect: Boolean = false) {
        check(!platformAutoConnect || (automatic && !bleOnly && device.classicAddress != null)) { "기존 자동 복구 대상만 시스템 연결 허용" }
        // Internal cleanup must not publish a second, false disconnect during a connection attempt.
        resetConnection("new-attempt")
        automaticConnection = automatic
        this.bleOnly = bleOnly
        expectedAddress = device.classicAddress
        pairingSequence = 0
        bleDecoder = ProtocolCodec.StreamDecoder().also { decoder ->
            decoder.diagnostic = { detail -> evidence("link-decoder", "event=issue source=BLE $detail") }
        }
        evidence("link-lifecycle", "event=attempt automatic=$automatic bleOnly=$bleOnly")
        environmentEvidence("attempt")
        // The official SDK and upstream Mac register over BLE before a new
        // system bond. For an existing bond do not create or remove it.
        // openRfcomm verifies/creates the permitted bond after BLE authentication.
        if (automatic && device.classicAddress != null) {
            check(adapter.getRemoteDevice(device.classicAddress).bondState == BluetoothDevice.BOND_BONDED) {
                "기존 페어링이 없어 자동 연결하지 않음"
            }
        }
        startBle(device, platformAutoConnect)
    }

    private fun startBle(device: Device, platformAutoConnect: Boolean) {
        main.removeCallbacks(timeout)
        platformAutoConnectWaiting = platformAutoConnect
        state(if (platformAutoConnect) "안경 시스템 자동 연결 대기 · 최대 60초" else "연결 중: BLE…", busy = true)
        main.postDelayed(timeout, if (platformAutoConnect) 60_000L else 25_000L)
        gatt = device.bluetooth.connectGatt(context, platformAutoConnect, callback, BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK, main)
        check(gatt != null) { "GATT 연결을 만들 수 없음" }
    }

    private fun ensureBond(target: BluetoothDevice, session: Int, continuation: () -> Unit) {
        if (!canStartRfcomm(target, session)) return
        if (target.bondState == BluetoothDevice.BOND_BONDED) {
            log("클래식 블루투스 페어링됨")
            continuation()
            return
        }
        check(!automaticConnection) { "기존 페어링이 없어 자동 연결하지 않음" }
        state("휴대폰에서 시스템 블루투스 페어링을 완료하세요…", busy = true)
        if (!canStartRfcomm(target, session)) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (bondReceiver !== this || !canStartRfcomm(target, session) ||
                    intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                if (device?.address != target.address) return
                val bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                log("클래식 블루투스 페어링 상태=$bond")
                if (bondReceiver !== this || !canStartRfcomm(target, session)) return
                when (bond) {
                    BluetoothDevice.BOND_BONDED -> {
                        stopObservingBond()
                        main.removeCallbacks(timeout)
                        guarded(continuation)
                    }
                    BluetoothDevice.BOND_NONE -> fail("클래식 블루투스 페어링이 완료되지 않았습니다. 안경을 페어링 가능 상태로 두고 다시 연결하세요")
                }
            }
        }
        bondReceiver = receiver
        // Bluetooth broadcasts can originate from the privileged Bluetooth process.
        context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 45_000)
        if (target.bondState == BluetoothDevice.BOND_BONDED) {
            stopObservingBond()
            main.removeCallbacks(timeout)
            continuation()
        } else if (target.bondState == BluetoothDevice.BOND_NONE) {
            if (!target.createBond()) fail("시스템이 클래식 블루투스 페어링 요청을 받아들이지 않음")
        }
    }

    private fun stopObservingBond() {
        val receiver = bondReceiver ?: return
        bondReceiver = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    // An OS association or bond can disappear after automatic BLE connect
    // is requested, before the existing SPP admission check is reached.
    // Fail the pending link before processing or submitting protocol traffic;
    // do not tear down an already established FULL link on association removal.
    private fun checkAutomaticBleContinuation() {
        if (!automaticConnection || ready) return
        check(runCatching(listener::automaticContinuationAllowed).getOrDefault(false)) {
            "자동 감지 권한 변경 · BLE 초기화 중단"
        }
        val address = expectedAddress
        check(address != null && runCatching {
            adapter.getRemoteDevice(address).bondState == BluetoothDevice.BOND_BONDED
        }.getOrDefault(false)) { "기존 페어링을 확인할 수 없어 BLE 초기화 중단" }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) {
            if (connection !== gatt) return
            evidence("link-gatt", "event=state status=$status newState=$newState")
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                fail("BLE 연결 종료: status=$status, state=$newState", "gatt-state")
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && identityGate.connectionReady()) guarded {
                if (platformAutoConnectWaiting) {
                    platformAutoConnectWaiting = false
                    main.removeCallbacks(timeout)
                    main.postDelayed(timeout, 25_000L)
                }
                state("BLE 연결됨, 서비스 탐색 중…", busy = true)
                check(connection.discoverServices()) { "서비스 탐색을 시작할 수 없음" }
            }
        }

        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) {
            if (connection !== gatt || !identityGate.servicesReady()) return
            evidence("link-gatt", "event=services status=$status")
            guarded {
                check(status == BluetoothGatt.GATT_SUCCESS) { "서비스 탐색 실패: $status" }
                val service = checkNotNull(connection.getService(SERVICE)) { "기기에 B81D 서비스가 없음" }
                send = checkNotNull(service.getCharacteristic(SEND)) { "송신 특성이 없음" }
                receiveCharacteristic = checkNotNull(service.getCharacteristic(RECEIVE)) { "수신 특성이 없음" }
                pairInfo = checkNotNull(service.getCharacteristic(PAIR_INFO)) { "신원 특성이 없음" }
                state("B81D 발견, 협상 중: BLE MTU…", busy = true)
                check(connection.requestMtu(512)) { "MTU 협상을 시작할 수 없음" }
            }
        }

        override fun onMtuChanged(connection: BluetoothGatt, mtu: Int, status: Int) {
            if (connection !== gatt || !identityGate.mtuReady()) return
            evidence("link-gatt", "event=mtu status=$status size=$mtu")
            guarded {
                check(status == BluetoothGatt.GATT_SUCCESS && mtu >= 160) {
                    "BLE MTU  부족: mtu=$mtu, status=$status"
                }
                log("BLE MTU=$mtu")
                blePayloadSize = mtu - 3
                state("안경 신원 읽는 중…", busy = true)
                val characteristic = checkNotNull(pairInfo) { "안경 신원 서비스를 찾을 수 없습니다. 연결만 해제한 뒤 다시 시도하세요." }
                check(connection.readCharacteristic(characteristic)) {
                    "신원 특성을 읽을 수 없음"
                }
            }
        }

        override fun onCharacteristicRead(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
                                          value: ByteArray, status: Int) {
            if (connection !== gatt || characteristic.uuid != PAIR_INFO || !identityGate.identityReady()) return
            evidence("link-gatt", "event=pair-info status=$status bytes=${value.size}")
            guarded {
                check(status == BluetoothGatt.GATT_SUCCESS && value.size >= 13) { "안경 신원 읽기 실패: $status" }
                classicAddress = value.copyOfRange(0, 6)
                val address = addressString(classicAddress)
                check(expectedAddress == null || expectedAddress.equals(address, true)) { "BLE 가 선택한 클래식 블루투스 기기와 일치하지 않음" }
                expectedAddress = address
                val bound = value.copyOfRange(7, 13)
                val hasBinding = bound.any { it != 0.toByte() }
                val systemBonded = adapter.getRemoteDevice(address).bondState == BluetoothDevice.BOND_BONDED
                // Keep existing binding; do not replace credentials or remove a bond.
                identity = if (hasBinding) bound else androidIdentity()
                connectionPairValue = ProtocolCodec.pairingIntentForLink(automaticConnection, systemBonded)
                evidence("link-peer", "event=identity state=${value[6].toInt() and 255} hasBinding=$hasBinding systemBonded=$systemBonded pairingMode=$connectionPairValue")
                log("신원 읽음; 상태=${value[6].toInt() and 255}; 신원 출처=${if (hasBinding) "안경 바인딩" else "이 앱의 Android ID"}; 시스템 페어링=$systemBonded; 연결 모드=$connectionPairValue")
                val receive = checkNotNull(receiveCharacteristic) { "안경 수신 서비스를 찾을 수 없음" }
                check(connection.setCharacteristicNotification(receive, true)) { "BLE 알림을 켤 수 없음" }
                val descriptor = checkNotNull(receive.getDescriptor(CCCD)) { "누락: CCCD" }
                state("BLE 알림 구독 중…", busy = true)
                check(connection.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS) {
                    "쓰기 불가: CCCD"
                }
            }
        }

        override fun onDescriptorWrite(connection: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (connection !== gatt || descriptor.uuid != CCCD ||
                descriptor.characteristic?.uuid != RECEIVE || !identityGate.subscriptionReady()) return
            evidence("link-gatt", "event=cccd status=$status")
            guarded {
                check(status == BluetoothGatt.GATT_SUCCESS) { "BLE 알림 구독 실패: $status" }
                state("기기 정보 교환 중…", busy = true)
                pairingStarted = true
                writePairing(17, listOf(
                    16 to byteArrayOf(1), 17 to identity,
                    18 to (adapter.name ?: "OpenRayneo Android").toByteArray(),
                    19 to byteArrayOf(2), 22 to Build.MANUFACTURER.toByteArray(),
                    // Existing manual and automatic reconnections use the same
                    // documented reconnect intent; new registration is separate.
                    23 to Build.MODEL.toByteArray(), 27 to byteArrayOf(connectionPairValue)
                ))
            }
        }

        override fun onCharacteristicWrite(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (connection !== gatt || characteristic.uuid != SEND) return
            guarded {
                if (!bleWriting) return@guarded
                checkAutomaticBleContinuation()
                bleWriteTimeout?.let(main::removeCallbacks); bleWriteTimeout = null
                check(status == BluetoothGatt.GATT_SUCCESS) { "BLE 쓰기 콜백 실패: status=$status" }
                bleWriting = false
                bleBusyRetries = 0
                val completed = bleWrites.removeFirstOrNull()
                completed?.completion?.let(::log)
                completed?.callback?.invoke(Result.success(Unit))
                // A bounded pending capability query must not wait for RFCOMM when
                // the authenticated BLE queue has become available again.
                if (connection === gatt) replyBleCapability()
                if (connection === gatt) writeNextBleChunk()
            }
        }

        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (connection !== gatt || characteristic.uuid != RECEIVE) return
            guarded {
                checkAutomaticBleContinuation()
                if (bleRxBytes == 0L && value.isNotEmpty()) evidence("link-gatt", "event=first-notify bytes=${value.size}")
                bleRxBytes += value.size
                val frames = bleDecoder.append(value)
                if (bleRxFrames == 0L && frames.isNotEmpty()) evidence("link-gatt", "event=first-decoded frames=${frames.size}")
                bleRxFrames += frames.size
                bleRxAcks += frames.count { it.acknowledgement }
                frames.forEach { frame ->
                    if (connection !== gatt) return@forEach
                    if (frame.acknowledgement) {
                        if (bleOnly) log("BLE 전송 확인 수신: seq=${frame.sequence}")
                    } else {
                        if (frame.requiresAcknowledgement) {
                            val ack = ProtocolCodec.acknowledgement(frame)
                            // Stock Android SDK x0.b chooses an available SPP path
                            // for automatic transport responses, otherwise BLE.
                            // Before authenticated SPP readiness (or while repairing
                            // it), preserve the BLE path. Never replay an ambiguous ACK.
                            if (authenticationHandled && sppWriteAvailable()) {
                                sendFrameInternal(ack, { true }, acknowledgement = true) { result ->
                                    result.onFailure { log("자동 확인 응답 SPP 전송 실패: ${it.javaClass.simpleName}") }
                                }
                            } else {
                                enqueueBleFrame(ack, null)
                            }
                        }
                        if (frame.protocol == 0x10) processPairing(frame)
                        else if (frame.protocol == 0x06 && !bleOnly &&
                            ProtocolCodec.isCapabilityRequest(frame)) {
                            val replaced = pendingCapability != null
                            capabilityRequestRevision++
                            pendingCapability = frame
                            pendingCapabilityAt = android.os.SystemClock.elapsedRealtime()
                            // This ingress is consumed here, not by BridgeService's wire trace.
                            evidence("link-peer", "event=capability-query source=BLE type=1 replaced=$replaced")
                            earlyCapabilityStatus = if (authenticationHandled) "BLE 요청 수신" else "요청 수신 · 인증 확인 대기"
                            log("BLE 기능 협상 요청 수신")
                            if (authenticationHandled) replyBleCapability()
                        } else if (authenticationHandled) {
                            if (frame.protocol == 0x0f) observeInitialLauncher(frame)
                            if (connection === gatt) listener.onFrame(frame, "BLE")
                        } else if (frame.protocol in setOf(0x0d, 0x0f, 0x13, 0x17, 0x20)) {
                            // No unauthenticated business frame is replayed. Log only message shape;
                            // the authenticated launcher read obtains current state independently.
                            val type = runCatching { ProtocolCodec.message(frame.payload).type }.getOrNull()
                            evidence("link-ingress", "event=preauth-drop source=BLE protocol=${frame.protocol} type=$type bytes=${frame.payload.size}")
                        }
                    }
                }
            }
        }
    }

    /** Reply to an actual request on its authenticated BLE ingress, including
     * after SPP is connected. Keep at most one pending query, retry on queue
     * drain and retain the existing SPP fallback when BLE cannot enqueue.
     * The owner determines support independently of transport readiness;
     * never advertise a feature merely because BLE authentication succeeded. */
    /** Called by the owner once its FULL state is published, before it
     * enqueues optional SPP startup traffic. A queued request is consumed
     * only by the existing BLE reply/fallback path. */
    fun drainInitialCapabilityRequest() {
        if (ready && !bleOnly && pendingCapability != null) guarded { replyBleCapability() }
    }

    private fun replyBleCapability() {
        if (!authenticationHandled || bleOnly || gatt == null || pendingCapability == null) return
        if (!listener.capabilityReplyAllowed()) {
            pendingCapability = null
            earlyCapabilityStatus = "BLE 기능 응답 취소 · 연결 종료 중"
            evidence("link-peer", "event=capability-reply-cancelled source=BLE reason=link-admission")
            return
        }
        val requestAge = android.os.SystemClock.elapsedRealtime() - pendingCapabilityAt
        if (requestAge >= 5_000L) {
            pendingCapability = null
            evidence("link-peer", "event=capability-query-expired source=BLE ageMs=$requestAge")
            earlyCapabilityStatus = "BLE 요청 5초 경과 · 새 요청 대기"
            log("BLE 기능 협상: $earlyCapabilityStatus")
            return
        }
        val session = generation
        // A failed snapshot computation is not a successful empty reply.
        val capabilities = runCatching { listener.hostCapabilities(session).toMap() }.getOrElse {
            // The host can still be settling during authenticated pre-FULL
            // initialization. Keep the actual peer query until the existing
            // queue drain/FULL transition, with its original five-second age.
            // Never send an empty list or retry a submitted write.
            earlyCapabilityStatus = if (!ready) "BLE 지원 목록 준비 대기"
                else "BLE 지원 목록 준비 실패 · 새 요청 대기"
            if (ready) pendingCapability = null
            log("BLE 기능 협상: $earlyCapabilityStatus")
            return
        }
        val bytes = ProtocolCodec.hostCapabilities(earlyCapabilitySequence and 65535,
            reply = true, capabilities = capabilities)
        if (bleWrites.size >= 32 || bytes.size > blePayloadSize) {
            earlyCapabilityStatus = if (bleWrites.size >= 32) "BLE 혼잡 · 대기열 배출 대기" else "BLE 크기 제한"
            // Preserve the prior known SPP path, only if the socket is already
            // available. A queued write is never sent again via another route.
            if (sppWriteAvailable()) {
                val request = pendingCapability ?: return
                pendingCapability = null
                earlyCapabilityStatus = "BLE 전송 불가 · SPP 경유 응답"
                evidence("link-peer", "event=capability-fallback source=BLE target=SPP ageMs=$requestAge bytes=${bytes.size} mtuPayload=$blePayloadSize")
                listener.onFrame(request, "BLE")
            }
            return
        }
        earlyCapabilitySequence++
        val originalRequest = pendingCapability ?: return
        pendingCapability = null
        earlyCapabilityStatus = "BLE 응답 전송 중"
        val requestReceivedAt = pendingCapabilityAt
        val requestRevision = capabilityRequestRevision
        evidence("link-peer", "event=capability-reply-queued source=BLE count=${capabilities.size} ageMs=$requestAge bytes=${bytes.size}")
        runCatching {
            val decoded = ProtocolCodec.StreamDecoder().append(bytes).single()
            listener.onLog("BLE 기능 송신 규격: " + DiagnosticCapabilityShape.describe(decoded.payload))
        }
        // A capability reply is one complete GATT chunk (checked above). Reuse
        // the existing cancellable BLE queue, including its busy-backoff retry.
        var staleBeforeSubmission = false
        enqueueBleFrame(bytes, "BLE 기능 협상 응답 전송", beforeWrite = {
            staleBeforeSubmission = false
            val admitted = session == generation && authenticationHandled && !bleOnly && listener.capabilityReplyAllowed() &&
                android.os.SystemClock.elapsedRealtime() - requestReceivedAt < 5_000L
            if (admitted) {
                staleBeforeSubmission = runCatching { listener.hostCapabilities(session).toMap() }
                    .getOrNull() != capabilities
            }
            admitted && !staleBeforeSubmission
        }) { result ->
            if (session == generation) {
                if (result.isFailure && staleBeforeSubmission && authenticationHandled && !bleOnly &&
                    listener.capabilityReplyAllowed() &&
                    android.os.SystemClock.elapsedRealtime() - requestReceivedAt < 5_000L) {
                    // Only an unsent frame is replaceable. Keep original age,
                    // and never resurrect an older request after a newer query
                    // was observed, even if the newer one already left pending.
                    if (pendingCapability == null && capabilityRequestRevision == requestRevision) {
                        pendingCapability = originalRequest
                        pendingCapabilityAt = requestReceivedAt
                    }
                    guarded { replyBleCapability() }
                    return@enqueueBleFrame
                }
                earlyCapabilityStatus = if (result.isSuccess) {
                    if (capabilities.isNotEmpty()) "BLE 지원 목록 응답 전송 · 기기 적용 미확인"
                    else "BLE 빈 지원 응답 전송 · 기기 적용 미확인"
                } else "BLE 응답 전송 실패"
                val elapsed = android.os.SystemClock.elapsedRealtime() - requestReceivedAt
                evidence("link-peer", "event=capability-reply-result source=BLE count=${capabilities.size} success=${result.isSuccess} ageMs=$elapsed")
                if (result.isSuccess) listener.onBleHostCapabilityWritten(session, capabilities)
                log("BLE 기능 협상: $earlyCapabilityStatus")
            }
        }
    }

    /** Status events may arrive over either transport. Never interpret the
     * raw state value as proof that RNLink or any service is ready. */
    private fun observePairingStatus(frame: ProtocolCodec.Frame, source: String) {
        when (frame.payload.firstOrNull()?.toInt()?.and(255)) {
            22 -> {
                val status = ProtocolCodec.pairingStatusBytes(frame.payload)
                val accepted = ProtocolCodec.initialPairingAccepted(frame.payload)
                val outcome = when (accepted) { true -> "accepted"; false -> "rejected"; null -> "unknown" }
                peerConnectionStatus = "$source [${status?.joinToString(",") ?: if (accepted == false) "empty" else "unparsed"}] $outcome"
                evidence("link-peer", "event=cmd22 source=$source bytes=${frame.payload.size} status=${status?.joinToString(",") ?: "unparsed"} outcome=$outcome")
                log("안경 연결 상태 cmd22=$peerConnectionStatus")
                if (ProtocolCodec.shouldRejectInitialPairing(accepted, source == "BLE", pairingStarted, ready)) {
                    fail("안경이 연결 인증 결과를 거부했습니다 (cmd22)", "peer-pair-rejected")
                }
            }
            23 -> {
                peerRegistrationStatus = ProtocolCodec.pairingStatusBytes(frame.payload)?.joinToString(",")?.let { "$source [$it]" } ?: "$source 형식 미확인"
                evidence("link-peer", "event=cmd23 source=$source bytes=${frame.payload.size} status=${ProtocolCodec.pairingStatusBytes(frame.payload)?.joinToString(",") ?: "unparsed"}")
                log("안경 등록 상태 cmd23=$peerRegistrationStatus")
            }
            30 -> { evidence("link-peer", "event=cmd30 source=$source bytes=${frame.payload.size}"); log("안경 SPP 연결 요청 cmd30 수신 ($source)") }
        }
    }

    private fun processPairing(frame: ProtocolCodec.Frame) {
        check(frame.payload.size >= 3) { "인증 응답이 불완전함" }
        val command = frame.payload[0].toInt() and 255
        evidence("link-peer", "event=pair-rx command=$command bytes=${frame.payload.size}")
        log("BLE 명령 수신 $command")
        when (command) {
            17 -> {
                val fields = ProtocolCodec.pairingFields(frame.payload)
                evidence("link-peer", "event=pair-mode accountBindingRequired=${25 in fields || fields[26]?.isNotEmpty() == true}")
                check(25 !in fields && fields[26]?.isNotEmpty() != true) {
                    "안경이 계정 바인딩 인증을 요구하지만 현재 검증 버전은 지원하지 않음"
                }
                val random = ByteArray(4).also { SecureRandom().nextBytes(it) }
                state("앱 인증 진행 중…", busy = true)
                writePairing(24, listOf(16 to random, 17 to authentication(random)))
            }
            25 -> {
                val fields = ProtocolCodec.pairingFields(frame.payload)
                val random = checkNotNull(fields[16]) { "인증 응답에 챌린지 값이 없음" }
                check(random.size == 4) { "인증 챌린지 값 길이 오류" }
                val verified = fields[17]?.contentEquals(authentication(random)) == true
                evidence("link-peer", "event=cmd25-check matched=$verified")
                check(verified) { "앱 인증이 거부됨" }
                if (!authenticationHandled) {
                    authenticationHandled = true
                    evidence("link-peer", "event=cmd25-verified peerRnlinkUnknown=true")
                    log("BLE  앱 인증 통과")
                    if (bleOnly) {
                        main.removeCallbacks(timeout)
                        ready = true
                        pairingStarted = false
                        state("BLE  인증됨, 알림 시도 가능 (완전한 페어링은 미검증)", ready = true)
                    } else {
                        replyBleCapability()
                        beginInitialLauncherRead()
                    }
                }
            }
            22, 23, 30 -> observePairingStatus(frame, "BLE")
        }
    }

    private fun writePairing(command: Int, fields: List<Pair<Int, ByteArray>>) {
        val bytes = ProtocolCodec.pairing(pairingSequence++, command, fields)
        val session = generation
        evidence("link-peer", "event=pair-tx-queued command=$command bytes=${bytes.size}")
        enqueueBleFrame(bytes, "BLE 명령 전송 $command (${bytes.size}바이트)") { result ->
            if (session == generation) evidence("link-peer", "event=pair-tx-result command=$command success=${result.isSuccess}")
        }
    }

    private fun enqueueBleFrame(bytes: ByteArray, completion: String?, beforeWrite: (() -> Boolean)? = null,
                                onBusyNotSubmitted: (() -> Unit)? = null,
                                optionalInitialLauncherProbe: Boolean = false,
                                callback: ((Result<Unit>) -> Unit)? = null) {
        // A cancellable control frame is always one complete GATT chunk.
        // Do not abandon a partially transmitted multi-chunk protocol frame.
        require(beforeWrite == null || bytes.size <= blePayloadSize)
        require(onBusyNotSubmitted == null || beforeWrite != null)
        // Only the one optional initial read uses this marker; it must be
        // a complete guarded frame with explicit non-submission bookkeeping.
        require(!optionalInitialLauncherProbe || (beforeWrite != null && onBusyNotSubmitted != null && callback == null))
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + blePayloadSize, bytes.size)
            bleWrites.addLast(BleWrite(bytes.copyOfRange(offset, end), if (end == bytes.size) completion else null,
                if (end == bytes.size) callback else null, beforeWrite, onBusyNotSubmitted, optionalInitialLauncherProbe))
            offset = end
        }
        writeNextBleChunk()
    }

    private fun writeNextBleChunk() {
        if (bleWriting || bleRetry != null) return
        // Check at each submission, including after GATT busy backoff.
        // Discard only an unsent complete control frame; keep pairing/ACK traffic.
        var discarded = false
        while (bleWrites.isNotEmpty()) {
            val next = bleWrites.first()
            val guard = next.beforeWrite
            if (guard == null || runCatching { guard() }.getOrDefault(false)) break
            bleWrites.removeFirst()
            discarded = true
            bleBusyRetries = 0
            next.callback?.let { cb ->
                main.post { cb(Result.failure(IllegalStateException("BLE 제어 요청이 만료되거나 취소되어 전송하지 않음"))) }
            }
        }
        if (bleWrites.isEmpty()) {
            // There will be no write-completion callback after dropping the
            // last unsent chunk. Give a newer pending query the same drain
            // opportunity it would receive after a successful write.
            if (discarded) replyBleCapability()
            return
        }
        checkAutomaticBleContinuation()
        val connection = checkNotNull(gatt)
        val session = generation
        val result = connection.writeCharacteristic(checkNotNull(send), bleWrites.first().bytes,
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
        if (result == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY)
            bleWrites.first().onBusyNotSubmitted?.invoke()
        if (result == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY && bleBusyRetries < busyDelays.size) {
            val delay = busyDelays[bleBusyRetries++]
            log("BLE 전송 일시 혼잡 · 재시도 $bleBusyRetries/${busyDelays.size}")
            val task = Runnable {
                bleRetry = null
                if (generation == session && gatt === connection) guarded { writeNextBleChunk() }
            }
            bleRetry = task
            main.postDelayed(task, delay)
            return
        }
        // Explicit BUSY means no submission; isolate an ordinary FULL-link
        // control, or the explicitly marked optional initial Launcher read.
        // The latter must not abort the independently progressing RFCOMM setup.
        val next = bleWrites.first()
        val disposition = bleBusyExhaustionDisposition(
            explicitBusy = result == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY,
            authenticated = authenticationHandled,
            bleOnly = bleOnly,
            ready = ready,
            optionalInitialProbe = next.optionalInitialLauncherProbe,
            guarded = next.beforeWrite != null,
            tracksNonSubmission = next.onBusyNotSubmitted != null,
            hasCompletion = next.callback != null,
        )
        val optionalProbe = disposition == BleBusyDisposition.DROP_OPTIONAL_INITIAL_PROBE
        if (disposition != BleBusyDisposition.ORDINARY) {
            val rejected = bleWrites.removeFirst()
            evidence("link-peer", "event=${if (optionalProbe) "initial-launcher-busy-exhausted" else "ble-control-busy-exhausted"} notSubmitted=true retries=$bleBusyRetries")
            bleBusyRetries = 0
            if (optionalProbe) {
                initialLauncherStatus = "초기 BLE 상태 조회 혼잡 · 미전송, SPP 초기화 계속"
                finishInitialLauncherRead(replied = false)
            } else {
                val completion = checkNotNull(rejected.callback)
                main.post {
                    completion(Result.failure(IllegalStateException("BLE 제어 요청 재시도 소진 · 전송하지 않음")))
                }
            }
            // No callback will arrive for this unsent frame; resume the existing
            // drain on the same authenticated generation, like successful writes.
            main.post {
                if (session == generation && gatt === connection) guarded {
                    replyBleCapability()
                    if (session == generation && gatt === connection) writeNextBleChunk()
                }
            }
            return
        }
        check(result == BluetoothStatusCodes.SUCCESS) { "BLE 전송 요청 실패: code=$result" }
        bleWriting = true
        // The submitted chunk is never replayed if its result is ambiguous.
        val deadline = Runnable {
            if (generation == session && gatt === connection && bleWriting) fail("BLE 쓰기 응답 시간 초과")
        }
        bleWriteTimeout = deadline
        main.postDelayed(deadline, 5_000)
    }

    private fun authentication(random: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(random + identity + classicAddress + AUTH_CONSTANT)

    private fun androidIdentity(): ByteArray {
        val id = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        check(!id.isNullOrEmpty() && id.length >= 12) { "이 앱의 Android ID를 사용할 수 없음" }
        return id.takeLast(12).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    /** Keep the AIX IO authenticated BLE readback as an independent probe.
     * Stock Android SDK j0.b -> o0.n conditionally starts HIGH_SPP after
     * authentication; a Launcher business reply is not a prerequisite in
     * that path. Never hold the existing bonded SPP connection on this read. */
    private fun beginInitialLauncherRead() {
        val session = generation
        // AIX readback is for an established bond. Do not delay first registration.
        if (adapter.getRemoteDevice(checkNotNull(expectedAddress)).bondState != BluetoothDevice.BOND_BONDED) {
            initialLauncherStatus = "최초 페어링 · 기존 등록 절차 유지"
            openRfcomm()
            return
        }
        val body = JSONObject().put("cmd", "request_general_status")
            .put("payload", JSONObject().put("value", 0).put("mode", 0).put("data", ""))
        val bytes = ProtocolCodec.display(0x0f, earlyCapabilitySequence++ and 65535, 1, body.toString())
        if (!ProtocolCodec.isBleLauncherControl(bytes, blePayloadSize) || bleWrites.size >= 32) {
            initialLauncherStatus = "BLE 조회 생략 · SPP 초기화 계속"
            openRfcomm()
            return
        }
        val deadline = Runnable {
            if (session == generation && initialLauncherWait != null) {
                initialLauncherStatus = "초기 BLE 상태 회신 미확인"
                finishInitialLauncherRead(replied = false)
            }
        }
        initialLauncherWait = deadline
        initialLauncherStatus = "인증 후 BLE 상태 조회 중"
        initialLauncherProbe.start(android.os.SystemClock.elapsedRealtime())
        main.postDelayed(deadline, 1_500)
        // Single-chunk read only: skip an unsent probe after its deadline or
        // FULL. Retain an attempted write as ambiguous, never replay it.
        enqueueBleFrame(bytes, "초기 BLE 기기 상태 조회 전송", beforeWrite = {
            !ready && initialLauncherProbe.claim(android.os.SystemClock.elapsedRealtime())
        }, onBusyNotSubmitted = initialLauncherProbe::onBusyNotSubmitted, optionalInitialLauncherProbe = true)
        // Keep the known read-only probe, but let RFCOMM setup proceed while
        // its reply is outstanding. This is not an additional auth exchange.
        openRfcomm()
    }

    private fun observeInitialLauncher(frame: ProtocolCodec.Frame) {
        val message = runCatching { ProtocolCodec.message(frame.payload) }.getOrNull() ?: return
        if (message.type != 1) return
        val status = runCatching { JSONObject(message.json ?: return).optJSONObject("generalStatus") }.getOrNull() ?: return
        if (status.length() == 0 ||
            !initialLauncherProbe.observeBeforeHandoff(android.os.SystemClock.elapsedRealtime())) return
        initialLauncherStatus = "초기 BLE 기기 상태 보고 수신"
        if (initialLauncherWait != null) finishInitialLauncherRead(replied = true)
        else log(initialLauncherStatus)
    }

    /** Transfer only reply uncertainty, not transport ownership, to the
     * common request ledger before FULL-link business operations begin. */
    fun handoffInitialLauncherProbe(): Long? {
        val debt = initialLauncherProbe.handoff(android.os.SystemClock.elapsedRealtime())
        if (initialLauncherWait != null) {
            initialLauncherStatus = if (debt != null) "초기 BLE 상태 조회 미확정 · 공통 요청으로 이관"
                else "초기 BLE 조회 미전송 · SPP 초기화 계속"
            finishInitialLauncherRead(replied = false)
        } else if (debt != null) initialLauncherStatus = "초기 BLE 상태 조회 미확정 · 공통 요청으로 이관"
        return debt
    }

    private fun finishInitialLauncherRead(replied: Boolean) {
        val deadline = initialLauncherWait ?: return
        initialLauncherWait = null
        main.removeCallbacks(deadline)
        evidence("link-peer", "event=initial-launcher-finished replied=$replied")
        log(initialLauncherStatus)
        // Observation only: no socket creation, retry, or state transition.
    }

    // Keep the originating authenticated BLE generation through bond and
    // socket setup, including synchronous state/log observer callbacks.
    private fun canStartRfcomm(target: BluetoothDevice, session: Int): Boolean =
        session == generation && authenticationHandled && gatt != null && !bleOnly &&
            !ready && socket == null && expectedAddress.equals(target.address, ignoreCase = true)

    private fun openRfcomm() {
        val session = generation
        val address = expectedAddress ?: return
        val target = adapter.getRemoteDevice(address)
        if (!canStartRfcomm(target, session)) return
        ensureBond(target, session) { connectRfcomm(target, session) }
    }

    /** Keep authenticated BLE on one failed SPP attempt per unstable interval,
     * including the first reconnect on an existing bond. Never
     * retry a new registration through this path or replay business traffic. */
    private fun sppFailed(connection: BluetoothSocket?, session: Int, reason: String, origin: String, metrics: String = "") {
        if (session != generation || socket !== connection) return
        sppRxEvidence?.writeFence?.invalidate()
        evidence("link-spp", "event=failure origin=$origin $metrics")
        environmentEvidence("spp-failure")
        val peer = runCatching { expectedAddress?.let(adapter::getRemoteDevice) }.getOrNull()
        val wasReady = ready
        val existingReconnect = connectionPairValue == 2.toByte()
        val stableFor = if (wasReady && sppReadyAt > 0L) android.os.SystemClock.elapsedRealtime() - sppReadyAt else 0L
        sppReadyAt = 0L
        val bonded = peer != null && runCatching { peer.bondState }.getOrNull() == BluetoothDevice.BOND_BONDED
        // A failed initial RFCOMM connect must not immediately remove the only
        // authenticated transport on an existing registered connection.
        if (bleOnly || !authenticationHandled || gatt == null || peer == null || !bonded ||
            !sppRecovery.take(wasReady, existingReconnect, stableFor)) {
            evidence("link-lifecycle", "event=spp-fallback-decision previouslyReady=$wasReady existingReconnect=$existingReconnect initialRecoveryUsed=${sppRecovery.initialUsed} liveRecoveryUsed=${sppRecovery.liveUsed} bleOnly=$bleOnly bonded=$bonded stableForMs=$stableFor")
            fail(reason, "spp-fallback")
            return
        }
        evidence("link-lifecycle", "event=spp-only-recovery previouslyReady=$wasReady stableForMs=$stableFor")
        sppConnectDeadline?.let(main::removeCallbacks); sppConnectDeadline = null
        ready = false
        socket = null
        runCatching { connection?.close() }
        main.removeCallbacks(timeout)
        log(reason)
        // Publish loss before opening the replacement so every higher-level
        // session and outstanding command is invalidated, not replayed.
        state(if (wasReady) "SPP 연결 끊김 · 인증된 BLE 유지 후 데이터 연결 복구 중"
            else "SPP 최초 연결 실패 · 인증된 BLE 유지 후 한 번 재시도", busy = true)
        main.postDelayed({
            if (session == generation && gatt != null && authenticationHandled && socket == null) {
                guarded {
                    check(peer.bondState == BluetoothDevice.BOND_BONDED) { "기존 페어링이 없어 데이터 연결 복구 중단" }
                    connectRfcomm(peer, session, recovering = true)
                }
            }
        }, 750L)
    }

    private fun requireSppContinuation(target: BluetoothDevice, session: Int, existingBondOnly: Boolean): Boolean {
        if (session != generation) return false
        if (automaticConnection && !runCatching(listener::automaticContinuationAllowed).getOrDefault(false)) {
            fail("자동 감지 권한 변경 · 데이터 연결 중단", "automatic-consent")
            return false
        }
        // A bond-removal broadcast can arrive after the SPP completion callback.
        // Re-read the actual system bond before allocating a socket or publishing FULL.
        if (!existingBondOnly || runCatching { target.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)) return true
        fail("기존 페어링을 확인할 수 없어 자동 데이터 연결 중단", "automatic-bond")
        return false
    }

    private fun connectRfcomm(target: BluetoothDevice, session: Int, recovering: Boolean = false) {
        // SPP-only recovery is automatic even if the original BLE link was
        // opened manually. It must retain the old bond, never start pairing.
        val existingBondOnly = automaticConnection || recovering
        if (!canStartRfcomm(target, session) || !requireSppContinuation(target, session, existingBondOnly)) return
        state("BLE  인증됨, 연결 중: SPP…", busy = true)
        if (!canStartRfcomm(target, session)) return
        log("클래식 블루투스 페어링 상태=${target.bondState}; RFCOMM 서비스 UUID=$SPP")
        if (!canStartRfcomm(target, session)) return
        sppAttempt++
        evidence("link-spp", "event=connect-start bond=${target.bondState}")
        if (!canStartRfcomm(target, session) || !requireSppContinuation(target, session, existingBondOnly)) return
        // Socket creation can fail before a socket exists. Route only IO failures
        // through the same bounded recovery as connect(), retaining authenticated BLE
        // for an existing registration. Permission and other exceptions keep the
        // existing guarded failure path; no new pairing or business replay.
        val pending = try {
            target.createRfcommSocketToServiceRecord(SPP)
        } catch (error: java.io.IOException) {
            sppFailed(null, session, "SPP 소켓 생성 실패: ${error.message}", "socket-create", "error=${error.javaClass.simpleName}")
            return
        }
        if (!canStartRfcomm(target, session)) {
            runCatching { pending.close() }
            return
        }
        socket = pending
        main.removeCallbacks(timeout)
        val deadline = Runnable {
            if (session == generation && socket === pending && !ready) {
                sppFailed(pending, session, "SPP 연결 시간 초과", "connect-timeout")
            }
        }
        sppConnectDeadline?.let(main::removeCallbacks)
        sppConnectDeadline = deadline
        main.postDelayed(deadline, 20_000)
        io.execute {
            // The connection may have been cancelled while this attempt was queued.
            if (session != generation || socket !== pending) return@execute
            try {
                adapter.cancelDiscovery()
                // Do not ask Android to connect a now-unbonded peer while the
                // main-thread bond-removal notification is still queued.
                if (existingBondOnly) check(target.bondState == BluetoothDevice.BOND_BONDED) {
                    "기존 페어링을 확인할 수 없어 자동 데이터 연결 중단"
                }
                if (session != generation || socket !== pending) return@execute
                pending.connect()
                main.post {
                    if (session != generation || socket !== pending || !requireSppContinuation(target, session, existingBondOnly)) return@post
                    sppConnectDeadline?.let(main::removeCallbacks); sppConnectDeadline = null
                    ready = true
                    pairingStarted = false
                    sppReadyAt = android.os.SystemClock.elapsedRealtime()
                    sppRecovery.connected()
                    evidence("link-spp", "event=connect-success")
                    startReader(pending, session)
                    // The owner drains any held capability query after FULL
                    // is actually installed, before its startup writes.
                    state("연결됨: BLE 인증과 RFCOMM 모두 정상", ready = true)
                }
            } catch (error: Exception) {
                main.post {
                    if (session == generation && socket === pending) {
                        sppFailed(pending, session, "SPP 연결 실패: ${error.message}", "connect-exception", "error=${error.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    private fun startReader(connection: BluetoothSocket, session: Int) {
        val readerEvidence = SppRxEvidence(session, sppAttempt)
        sppRxEvidence = readerEvidence
        Thread({
            val decoder = ProtocolCodec.StreamDecoder().also { decoder ->
                decoder.diagnostic = { detail -> main.post {
                    if (session == generation && socket === connection) evidence("link-decoder", "event=issue source=SPP $detail")
                } }
            }
            val buffer = ByteArray(4096)
            var readBytes = 0L
            var parsedFrames = 0L
            var ackFrames = 0L
            var lastRead = -1L
            var eof = false
            try {
                while (socket === connection) {
                    val count = connection.inputStream.read(buffer)
                    eof = count < 0
                    check(!eof) { "안경이 데이터 스트림을 닫음" }
                    if (count > 0) {
                        val first = readBytes == 0L
                        readBytes += count
                        lastRead = android.os.SystemClock.elapsedRealtime()
                        if (first) main.post { if (session == generation && socket === connection) evidence("link-spp", "event=first-read bytes=$count") }
                    }
                    val frames = decoder.append(buffer.copyOf(count))
                    parsedFrames += frames.size
                    ackFrames += frames.count { it.acknowledgement }
                    readerEvidence.snapshot = SppRxSnapshot(readBytes, parsedFrames, ackFrames, decoder.pendingBytes, lastRead)
                    // Match upstream transport semantics: reply on the same SPP stream
                    // to frames requesting receipts. ACK frames themselves never get ACKed.
                    val acks = ProtocolCodec.transportAcknowledgements(frames)
                    val ackQueuedAt = android.os.SystemClock.elapsedRealtime()
                    if (acks.isNotEmpty()) io.execute(acknowledgement = true) {
                        if (session != generation || socket !== connection || !readerEvidence.writeFence.open) return@execute
                        recordAckQueueDelay(readerEvidence, connection, session, ackQueuedAt)
                        try {
                            readerEvidence.writeFence.writeIfOpen {
                                writeSppWithDeadline(connection, session, "ack-write-timeout") {
                                    writeSppReceiptBatch(acks,
                                        { session == generation && socket === connection && readerEvidence.writeFence.open },
                                        { connection.outputStream.write(it) },
                                        { connection.outputStream.flush() })
                                }
                            }
                        } catch (error: Exception) {
                            main.post {
                                sppFailed(connection, session, "SPP 확인 응답 전송 실패: ${error.message}", "ack-write", "error=${error.javaClass.simpleName}")
                            }
                        }
                    }
                    main.post {
                        frames.forEach {
                            if (session != generation || socket !== connection || !authenticationHandled || it.acknowledgement) return@forEach
                            if (it.protocol == 0x10) observePairingStatus(it, "SPP")
                            else listener.onFrame(it, "SPP")
                        }
                    }
                }
            } catch (error: Exception) {
                // The reader may observe a dead socket while the main owner
                // is still busy. Preserve received frames, but fence new writes.
                readerEvidence.writeFence.invalidate()
                val origin = if (eof) "read-eof" else "read-exception"
                val age = if (lastRead < 0L) -1L else android.os.SystemClock.elapsedRealtime() - lastRead
                val metrics = "error=${error.javaClass.simpleName} bytes=$readBytes frames=$parsedFrames acks=$ackFrames lastReadAgeMs=$age ackQueueMaxMs=${readerEvidence.maxAckQueueMs.get()} ackBatches=${readerEvidence.ackBatches.get()} ${decoder.diagnosticState}"
                main.post { sppFailed(connection, session, "데이터 연결 종료: ${error.message}", origin, metrics) }
            }
        }, "rayneo-reader").start()
    }

    /**
     * Diagnostic: three notifications 2 s apart — English only, the original Chinese text, and Korean —
     * to tell whether the glasses firmware drops messages containing glyphs its font lacks.
     */
    fun sendTestNotification() {
        sendNotification("Test 1 (EN)", "Hello RayNeo glasses. English only.")
        main.postDelayed({ if (ready) sendNotification("测试 2 (中文)", "安卓直连验证：你好，雷鸟眼镜。") }, 2_000)
        main.postDelayed({ if (ready) sendNotification("Test 3 (KO)", "한국어 테스트: 안녕하세요, RayNeo 안경.") }, 4_000)
    }

    fun sendNotification(title: String, body: String, completion: ((Result<Unit>) -> Unit)? = null) =
        sendNotification(title, body, null, null, completion)

    // Phone notifications carry the selected source and original post time.
    // Locally generated EDITH notifications retain the existing bridge identity.
    fun sendNotification(title: String, body: String, sourceAppId: String?, sourcePostedAt: Long?,
                         completion: ((Result<Unit>) -> Unit)? = null) {
        check(ready) { "먼저 안경을 연결하세요" }
        val timestamp = System.currentTimeMillis().toString()
        val payload = JSONObject().apply {
            put("notificationUID", timestamp)
            put("appId", sourceAppId ?: "com.openrayneo.bridge")
            put("appName", if (sourceAppId == null) "OpenRayneo Android" else title)
            put("title", title)
            put("subtitle", JSONObject.NULL)
            put("content", body)
            put("timestamp", sourcePostedAt?.takeIf { it > 0 }?.toString() ?: timestamp)
            put("category", 0)
            put("reply", false)
            put("type", 1)
        }
        val frame = ProtocolCodec.notification(notificationSequence++, payload.toString())
        if (bleOnly) {
            enqueueBleFrame(frame, "BLE 알림을 전송했습니다. 안경에서 표시를 확인하세요", callback = completion)
            return
        }
        sendFrame(frame) { result ->
            result.onSuccess { log("알림을 전송했습니다. 안경에서 표시를 확인하세요") }.onFailure { log("알림 전송 실패: ${it.message}") }
            completion?.invoke(result)
        }
    }

    /** Explicit control-path test; do not move large audio or other business writes
     * to BLE implicitly. GATT write callback is not a device business response. */
    fun sendBleControl(frame: ByteArray, completion: (Result<Unit>) -> Unit) =
        sendBleControl(frame, { true }, completion)

    fun sendBleControl(frame: ByteArray, beforeWrite: () -> Boolean, completion: (Result<Unit>) -> Unit) {
        check(ready && authenticationHandled && !bleOnly && gatt != null) { "완전한 연결의 인증된 BLE가 필요합니다" }
        check(ProtocolCodec.isBleLauncherControl(frame, blePayloadSize)) { "BLE 진단 허용 명령 또는 단일 프레임 크기를 벗어났습니다" }
        check(bleWrites.size < 32) { "BLE 전송 대기열이 혼잡합니다" }
        try {
            enqueueBleFrame(frame, "BLE 음성 제어 전송 완료 · 기기 회신 별도", beforeWrite,
                onBusyNotSubmitted = (beforeWrite as? BleTransportClaim)?.onBusyNotSubmitted, callback = completion)
        } catch (error: Exception) {
            fail("BLE 제어 전송 실패: ${error.message}")
        }
    }

    // All actual stream writes use the same deadline. The serial worker
    // may be blocked inside OutputStream; only the main-loop owner can
    // close its exact socket and enter the existing recovery path.
    private fun writeSppWithDeadline(connection: BluetoothSocket, session: Int, origin: String, write: () -> Unit) {
        SppWriteDeadline.run(
            { task, delay -> check(main.postDelayed(task, delay)) { "SPP 종료 감시를 예약할 수 없음" } },
            { task -> main.removeCallbacks(task) },
            { session == generation && socket === connection },
            { sppFailed(connection, session, "SPP 전송 제한 시간 초과 · 이전 명령 재전송 안 함", origin,
                "limitMs=${SppWriteDeadline.LIMIT_MS}") },
            write
        )
    }

    internal class WriteNotSubmitted : IllegalStateException("SPP 요청이 만료되거나 권한이 변경되어 전송하지 않음")

    fun sendFrame(frame: ByteArray, completion: (Result<Unit>) -> Unit) =
        sendFrame(frame, { true }, completion)

    private fun recordAckQueueDelay(readerEvidence: SppRxEvidence, connection: BluetoothSocket,
                                    session: Int, queuedAt: Long) {
        val waitMs = (android.os.SystemClock.elapsedRealtime() - queuedAt).coerceAtLeast(0)
        readerEvidence.ackBatches.incrementAndGet()
        val previousMax = readerEvidence.maxAckQueueMs.getAndUpdate { old -> maxOf(old, waitMs) }
        if (waitMs >= 1_000L && previousMax < 1_000L) main.post {
            if (session == generation && socket === connection)
                evidence("link-spp", "event=ack-queue-delay waitMs=$waitMs")
        }
    }

    fun sendFrame(frame: ByteArray, beforeWrite: () -> Boolean, completion: (Result<Unit>) -> Unit) =
        sendFrameInternal(frame, beforeWrite, acknowledgement = false, completion = completion)

    /** Construct a registry frame at the head of the existing business-write
     * queue, using its main-thread owner. Ordinary writes and ACKs are unchanged.
     * A failed preparation is explicitly unsent, not an RFCOMM failure. */
    fun sendCapabilityFrame(sequence: Int, reply: Boolean, beforeWrite: () -> Boolean,
                            onPrepared: (ByteArray) -> Unit,
                            completion: (Result<Map<String, String>>) -> Unit) {
        val session = generation
        var submitted: Map<String, String>? = null
        sendFrameInternal(null, beforeWrite, acknowledgement = false, prepareFrame = {
            val task = FutureTask {
                check(session == generation && beforeWrite())
                val snapshot = listener.hostCapabilities(session).toMap()
                val bytes = ProtocolCodec.hostCapabilities(sequence, reply, snapshot)
                onPrepared(bytes)
                snapshot to bytes
            }
            if (!main.post(task)) throw WriteNotSubmitted()
            val prepared = try {
                // Never wait indefinitely on the main owner or starve the ACK lane.
                task.get(250, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                task.cancel(false)
                Thread.currentThread().interrupt()
                throw WriteNotSubmitted()
            } catch (_: Exception) {
                task.cancel(false)
                throw WriteNotSubmitted()
            }
            submitted = prepared.first
            prepared.second
        }) { result ->
            completion(result.mapCatching { checkNotNull(submitted) })
        }
    }

    // ACKs routed from BLE by the verified SDK selection rule share the same
    // priority lane as ACKs generated by the SPP reader.
    private fun sendFrameInternal(frame: ByteArray?, beforeWrite: () -> Boolean,
                                  acknowledgement: Boolean, prepareFrame: (() -> ByteArray)? = null,
                                  completion: (Result<Unit>) -> Unit) {
        check(ready && !bleOnly) { "이 기능은 완전한 RFCOMM 연결이 필요합니다. BLE-only 모드를 끄세요" }
        val session = generation
        val connection = checkNotNull(socket)
        val readerEvidence = checkNotNull(sppRxEvidence)
        val queuedAt = android.os.SystemClock.elapsedRealtime()
        io.execute(acknowledgement = acknowledgement) {
            // Cancellation is not an I/O failure: it must not trigger SPP recovery.
            if (session != generation || socket !== connection || !readerEvidence.writeFence.open) {
                main.post { completion(Result.failure(IllegalStateException("SPP 연결이 변경되거나 실패하여 전송하지 않음"))) }
                return@execute
            }
            // Capability preparation has its own pure admission predicate.
            // Ordinary requests may claim reply debt in beforeWrite, so defer
            // that claim until the exact socket's write is actually admissible.
            if (prepareFrame != null && !runCatching { beforeWrite() }.getOrDefault(false)) {
                main.post { completion(Result.failure(WriteNotSubmitted())) }
                return@execute
            }
            val bytes = if (prepareFrame == null) checkNotNull(frame) else {
                val prepared = runCatching { prepareFrame() }.getOrElse {
                    main.post { completion(Result.failure(WriteNotSubmitted())) }
                    return@execute
                }
                if (session != generation || socket !== connection || !readerEvidence.writeFence.open) {
                    main.post { completion(Result.failure(WriteNotSubmitted())) }
                    return@execute
                }
                prepared
            }
            if (acknowledgement)
                recordAckQueueDelay(readerEvidence, connection, session, queuedAt)
            try {
                var submitted = false
                val written = readerEvidence.writeFence.writeIfOpen {
                    writeSppWithDeadline(connection, session, if (acknowledgement) "ack-write-timeout" else "business-write-timeout") {
                        // The deadline is armed and the exact socket still owns
                        // this work before a request may claim its transport.
                        // If the reader invalidates during the claim, keep the
                        // conservative uncertainty but never write to that socket.
                        if (!sppSubmissionAllowed(
                                { session == generation && socket === connection && readerEvidence.writeFence.open },
                                beforeWrite)) return@writeSppWithDeadline
                        submitted = true
                        connection.outputStream.write(bytes)
                        connection.outputStream.flush()
                    }
                }
                if (!written) {
                    main.post { completion(Result.failure(IllegalStateException("SPP 연결 실패로 전송하지 않음"))) }
                    return@execute
                }
                if (!submitted) {
                    main.post { completion(Result.failure(WriteNotSubmitted())) }
                    return@execute
                }
                main.post { completion(if (session == generation && socket === connection && ready) Result.success(Unit) else Result.failure(IllegalStateException("연결이 변경됨"))) }
            } catch (error: Exception) {
                main.post {
                    // Invalidate the dead socket before completing the old write;
                    // its callback must not see a healthy link or abort a new one.
                    sppFailed(connection, session, "데이터 전송 실패: ${error.message}",
                        if (acknowledgement) "ack-write" else "business-write", "error=${error.javaClass.simpleName}")
                    completion(Result.failure(error))
                }
            }
        }
    }

    private fun stopScan() {
        scanTimeout?.let(main::removeCallbacks)
        scanTimeout = null
        val callback = activeScan ?: return
        activeScan = null; presenceScan = null
        // Invalidate the callback even if Bluetooth was turned off or permission revoked.
        runCatching { adapter.bluetoothLeScanner?.stopScan(callback) }
            .onFailure { log("BLE 스캔 정리 실패: ${it.message ?: it.javaClass.simpleName}") }
    }

    fun disconnect() { resetConnection("explicit-disconnect"); state("연결 끊김") }

    private fun resetConnection(origin: String) {
        if (gatt != null || socket != null || authenticationHandled) evidence("link-lifecycle", "event=reset-before-close origin=$origin bleBytes=$bleRxBytes bleFrames=$bleRxFrames bleAcks=$bleRxAcks ${bleDecoder.diagnosticState}")
        generation++
        sppAttempt = 0
        bleRxBytes = 0L; bleRxFrames = 0L; bleRxAcks = 0L
        sppRxEvidence?.writeFence?.invalidate()
        sppRxEvidence = null
        main.removeCallbacks(timeout)
        stopObservingBond()
        stopScan()
        ready = false
        sppRecovery.reset()
        sppReadyAt = 0L
        sppConnectDeadline?.let(main::removeCallbacks); sppConnectDeadline = null
        authenticationHandled = false
        platformAutoConnectWaiting = false
        pairingStarted = false
        connectionPairValue = 1
        pendingCapability = null
        pendingCapabilityAt = 0L
        capabilityRequestRevision = 0L
        initialLauncherWait?.let(main::removeCallbacks); initialLauncherWait = null
        initialLauncherProbe.clear()
        initialLauncherStatus = "미조회"
        earlyCapabilityStatus = "미수신"
        peerConnectionStatus = "미수신"
        peerRegistrationStatus = "미수신"
        bleRetry?.let(main::removeCallbacks); bleRetry = null
        bleWriteTimeout?.let(main::removeCallbacks); bleWriteTimeout = null
        bleBusyRetries = 0
        val cancelled = bleWrites.mapNotNull { it.callback }
        bleWrites.clear()
        // Complete cancelled operations after teardown, not reentrantly in reset.
        cancelled.forEach { cb -> main.post { cb(Result.failure(IllegalStateException("BLE 연결이 변경됨"))) } }
        bleWriting = false
        blePayloadSize = 20
        val oldGatt = gatt
        gatt = null
        runCatching { oldGatt?.disconnect() }
        runCatching { oldGatt?.close() }
        val oldSocket = socket
        socket = null
        runCatching { oldSocket?.close() }
        send = null
        pairInfo = null
        receiveCharacteristic = null
        identityGate.reset()
    }

    fun close() { disconnect(); io.shutdownNow() }

    // Publish the actual failure once, atomically with teardown, so the supervisor can retain it.
    fun abortConnection(message: String) = fail(message, "supervisor-abort")
    private fun fail(message: String, origin: String = "other") {
        evidence("link-lifecycle", "event=fail origin=$origin")
        environmentEvidence("fail")
        resetConnection(origin)
        state(message)
    }
    private fun guarded(action: () -> Unit) {
        try { action() } catch (error: Exception) { evidence("link-lifecycle", "event=guard-failure error=${error.javaClass.simpleName}"); fail(error.message ?: error.javaClass.simpleName, "guard") }
    }
    private fun state(text: String, ready: Boolean = false, busy: Boolean = false) {
        if (busy) connectionStage = text
        listener.onState(text, ready, busy)
        log(text)
    }
    private fun log(text: String) {
        Log.i("OpenRayneo", text)
        listener.onLog(text)
    }

    companion object {
        private val SERVICE = UUID.fromString("0000B81D-0000-1000-8000-00805F9B34FB")
        private val SEND = UUID.fromString("EA8B70D5-2BD3-49AB-9C31-9C38B2C3C4F9")
        private val RECEIVE = UUID.fromString("7DB3E235-3608-41F3-A03C-955FCBD2EA4B")
        private val PAIR_INFO = UUID.fromString("EA8B60C5-2BD3-49AB-9C31-9D38B1C5C5F9")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
        // RayNeo business service (APK V3/p); standard SPP is used by RNLink log capture.
        private val SPP = UUID.fromString("99999999-9999-9999-9999-999999999999")
        private val AUTH_CONSTANT = intArrayOf(7, 18, 200, 173, 39, 116, 65, 149, 222, 95, 161, 234, 109, 2, 95, 184)
            .map { it.toByte() }.toByteArray()
        private fun addressString(bytes: ByteArray) = bytes.joinToString(":") { "%02X".format(it.toInt() and 255) }
    }
}


/** Bounded in-place repair on the current authenticated BLE generation.
 * One initial retry for an existing registration, one established-link
 * recovery per unstable interval. A failed recovery connect is terminal;
 * no loop through the initial budget and no business-frame replay. */
internal class SppRecoveryBudget {
    var initialUsed = false
        private set
    var liveUsed = false
        private set
    private var everReady = false

    fun connected() { everReady = true }

    fun take(wasReady: Boolean, existingReconnect: Boolean, stableForMs: Long): Boolean {
        if (wasReady) {
            if (!everReady) return false
            if (stableForMs >= 60_000L) liveUsed = false
            if (liveUsed) return false
            liveUsed = true
            return true
        }
        if (everReady || !existingReconnect || initialUsed) return false
        initialUsed = true
        return true
    }

    fun reset() {
        initialUsed = false
        liveUsed = false
        everReady = false
    }
}
