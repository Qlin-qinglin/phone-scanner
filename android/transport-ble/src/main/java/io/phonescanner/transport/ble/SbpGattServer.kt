package io.phonescanner.transport.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import io.phonescanner.core.model.BleFaultCode
import io.phonescanner.core.model.BleFaultIncident
import io.phonescanner.core.model.FaultConfirmationLevel
import io.phonescanner.core.model.ScanEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardened Stage 1.1.1 BLE GATT Server implementing SBP 1.0:
 * - P0-1 & P1-1: Atomic AckTracker eliminates ACK vs Disconnect concurrency races.
 * - P0-2 (Stage 1.1): Room-backed persistent BleOutboxStore (persist BEFORE send, reload on restart).
 * - P0-2 (Stage 1.1.1): User-managed BLE allowlist + system BOND_BONDED + encrypted GATT permissions;
 *   temporary/unauthorized connections NEVER occupy activeAuthorizedDevice or preempt authorized hosts.
 * - P1-2: ACK_TIMEOUT=2000ms, MAX_RETRIES=5 pause without data loss.
 * - P1-3: Full session state reset in stop() without deleting Room outbox events.
 */
@SuppressLint("MissingPermission")
class SbpGattServer(
    private val context: Context,
    private val appVersion: String = "1.0.3-stage2.0.2",
    private val outboxStore: BleOutboxStore? = null,
    private val faultStore: BleFaultStore? = null,
    private val authorizedAddressProvider: () -> Set<String> = { emptySet() },
    private val onEventAcknowledged: ((eventId: String, sequence: Long) -> Unit)? = null
) {
    data class OutboundScan(
        val eventId: String,
        val sequence: Long,
        val capturedAt: Long,
        val symbology: String,
        val rawText: String,
        val appendEnter: Boolean? = null,
        var targetPeerAddress: String? = null,
        var attempts: Int = 0
    )

    data class BleSnapshot(
        val advertising: Boolean = false,
        val connectedAddress: String? = null,
        val clientName: String? = null,
        val negotiatedMtu: Int = 23,
        val handshakeComplete: Boolean = false,
        val pendingQueue: Int = 0,
        val ackedCount: Int = 0,
        val retryCount: Int = 0,
        val deliveryPaused: Boolean = false,
        val lastCommMs: Long = 0L,
        val lastMessage: String = "",
        val activeFault: BleFaultIncident? = null,
        val lastFault: BleFaultIncident? = null,
        val faultHistory: List<BleFaultIncident> = emptyList(),
        val degradedQueueOnly: Boolean = false,
        val targetPeerAddress: String? = null,
        val outboxFrozenForPeer: String? = null,
        val outboxFrozenCount: Int = 0,
        val linkState: String = "IDLE",
        val userFaultBanner: String? = null,
        val userFaultBannerEn: String? = null
    )

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    val deviceId: String = "android-${Build.MODEL.replace(" ", "_")}"

    private val _state = MutableStateFlow(BleSnapshot())
    val state: StateFlow<BleSnapshot> = _state.asStateFlow()

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanDataChar: BluetoothGattCharacteristic? = null

    // Only holds a verified (BOND_BONDED + allowlisted) Central — temporary/unauthorized links NEVER occupy this slot
    @Volatile private var activeFault: BleFaultIncident? = null
    @Volatile private var lastFault: BleFaultIncident? = null
    @Volatile private var degradedQueueOnly: Boolean = false
    @Volatile private var targetPeerAddress: String? = null
    @Volatile private var outboxFrozenForPeer: String? = null
    @Volatile private var linkState: String = "IDLE"
    @Volatile private var userInitiatedStop: Boolean = false
    private val faultIncidents = java.util.concurrent.ConcurrentHashMap<String, BleFaultIncident>()
    private val faultSyncCoordinator = FaultSyncCoordinator(FAULT_SYNC_BATCH_SIZE, MAX_FAULT_SYNC_RETRIES)
    private val faultRetryScheduler = Executors.newSingleThreadScheduledExecutor()
    private val faultRetryFuture = AtomicReference<ScheduledFuture<*>?>(null)
    private val sessionSeq = AtomicLong(0L)

    @Volatile private var activeAuthorizedDevice: BluetoothDevice? = null
    @Volatile private var clientName: String? = null
    @Volatile private var negotiatedMtu: Int = 23
    @Volatile private var notificationsEnabled: Boolean = false
    @Volatile private var handshakeComplete: Boolean = false
    @Volatile private var advertising: Boolean = false
    @Volatile private var running: Boolean = false
    @Volatile private var deliveryPaused: Boolean = false
    @Volatile private var lastCommMs: Long = 0L

    private val sequenceGen = AtomicLong(1)
    private val msgIdGen = AtomicInteger(1)
    private val ackedCount = AtomicInteger(0)
    private val retryCount = AtomicInteger(0)

    private val pendingQueue = ConcurrentLinkedQueue<OutboundScan>()
    private val reassembler = SbpProtocol.FrameReassembler()
    private val controlExecutor = Executors.newSingleThreadExecutor()

    private val ackTracker = AckTracker(MAX_RETRIES)
    private val notifyLock = Any()
    private val activeNotifyFuture = AtomicReference<CompletableFuture<Int>?>(null)

    @Volatile private var outboxLoaded = false

    fun loadPersistedOutboxIfNeeded() {
        if (outboxLoaded) return
        synchronized(this) {
            if (outboxLoaded) return
            faultStore?.let { fs ->
                val recent = fs.getRecentIncidents(50)
                for (inc in recent) {
                    faultIncidents[inc.incidentId] = inc
                }
                lastFault = recent.firstOrNull()
                val persistedDegraded = fs.isDegradedQueueOnly()
                degradedQueueOnly = persistedDegraded
                targetPeerAddress = fs.getTargetPeerAddress()
                if (persistedDegraded) {
                    val activeId = fs.getActiveFaultId()
                    activeFault = activeId?.let { fs.getIncidentById(it) } ?: lastFault
                    linkState = "FAULT_DEGRADED"
                }
            }
            outboxStore?.let { store ->
                val maxSeq = store.getMaxSequence()
                if (maxSeq >= sequenceGen.get()) {
                    sequenceGen.set(maxSeq + 1)
                }
                val pending = store.loadPendingEvents()
                for (ev in pending) {
                    if (pendingQueue.none { it.eventId == ev.eventId }) {
                        pendingQueue.add(
                            OutboundScan(
                                eventId = ev.eventId,
                                sequence = ev.sequence,
                                capturedAt = ev.capturedAt,
                                symbology = ev.symbology,
                                rawText = ev.rawText,
                                appendEnter = ev.appendEnter,
                                targetPeerAddress = ev.targetPeerAddress
                            )
                        )
                    }
                }
                if (targetPeerAddress == null) {
                    targetPeerAddress = pending.firstOrNull { it.targetPeerAddress != null }?.targetPeerAddress
                }
                if (pending.isNotEmpty() || degradedQueueOnly) {
                    publish("Recovered ${pending.size} persisted BLE events (degradedQueueOnly=$degradedQueueOnly, nextSeq=${sequenceGen.get()})")
                }
            }
            outboxLoaded = true
        }
    }

    /**
     * Checks BOTH system bond AND user allowlist AND single active authorized Central lock.
     * If the device is authorized and no active Central is currently held, upgrades it to activeAuthorizedDevice.
     */
    @Synchronized
    private fun checkOrUpgradeAuthorized(device: BluetoothDevice): Boolean {
        val bonded = try {
            device.bondState == BluetoothDevice.BOND_BONDED
        } catch (_: SecurityException) {
            false
        }
        val allowed = BleAuthorizationPolicy.isAuthorized(
            deviceAddress = device.address,
            isBonded = bonded,
            allowlist = authorizedAddressProvider(),
            activeAuthorizedAddress = activeAuthorizedDevice?.address
        )
        if (!allowed) return false
        if (activeAuthorizedDevice == null) {
            activeAuthorizedDevice = device
            publish("Authorized Central promoted: ${device.address}")
        }
        return true
    }

    /**
     * Immediately revokes an active session if the user removes a device from the BLE allowlist.
     */
    @Synchronized
    fun revokeDeviceAuthorization(address: String) {
        val active = activeAuthorizedDevice ?: return
        if (active.address.equals(address, ignoreCase = true)) {
            Log.i(TAG, "Revoking active BLE authorization for $address")
            clearActiveSession()
            try {
                gattServer?.cancelConnection(active)
            } catch (_: Throwable) {
            }
            publish("Authorization revoked for $address")
        }
    }

    @Synchronized
    private fun clearActiveSession() {
        activeAuthorizedDevice = null
        clientName = null
        handshakeComplete = false
        notificationsEnabled = false
        negotiatedMtu = 23
        deliveryPaused = false
        reassembler.clear()
        ackTracker.onDisconnect()
        activeNotifyFuture.getAndSet(null)?.complete(GATT_STATUS_DISCONNECTED)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertising = true
            publish("BLE Advertising started")
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            publish("BLE Advertising failed (code=$errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val bonded = try { device.bondState == BluetoothDevice.BOND_BONDED } catch (_: SecurityException) { false }
                val inAllowlist = authorizedAddressProvider().any { it.equals(device.address, ignoreCase = true) }
                val existing = activeAuthorizedDevice
                if (existing != null && !existing.address.equals(device.address, ignoreCase = true)) {
                    // Never allow an unauthorized or second Central to preempt activeAuthorizedDevice
                    if (!bonded || !inAllowlist) {
                        Log.w(TAG, "Temporary/unauthorized BLE link ${device.address} (bonded=$bonded, allowed=$inAllowlist) — does NOT preempt active ${existing.address}")
                    } else {
                        Log.w(TAG, "Rejecting second authorized Central ${device.address} while ${existing.address} is active")
                        gattServer?.cancelConnection(device)
                    }
                    return
                }
                if (bonded && inAllowlist) {
                    activeAuthorizedDevice = device
                    handshakeComplete = false
                    notificationsEnabled = false
                    negotiatedMtu = 23
                    lastCommMs = System.currentTimeMillis()
                    publish("Authorized Central connected: ${device.address}")
                } else {
                    // Allow OS-level temporary connection for LE pairing, but NEVER occupy activeAuthorizedDevice
                    Log.i(TAG, "Temporary/unauthorized BLE link connected: ${device.address} (bonded=$bonded, allowed=$inAllowlist) — not promoted")
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (activeAuthorizedDevice?.address.equals(device.address, ignoreCase = true)) {
                    val peerAddr = device.address.uppercase()
                    val sessionId = "android-sess-${sessionSeq.incrementAndGet()}"
                    if (userInitiatedStop) {
                        // R1: Intentional user stop -> neutral DISCONNECTED, never a fault; pending preserved
                        activeFault = null
                        linkState = "DISCONNECTED"
                    } else {
                        // R1: ANY unexpected disconnect while an authorized BLE session was active
                        // (including clean status=0 with unknown cause) MUST atomically record the fault
                        // and enter persistent QUEUE_ONLY so scans never silently fall back to clipboard or HID.
                        val incident = classifyAndroidDisconnectFault(device.address, sessionId, status)
                            .copy(peerAddress = peerAddr)
                        val boundPeer = targetPeerAddress ?: peerAddr
                        targetPeerAddress = boundPeer
                        faultIncidents[incident.incidentId] = incident
                        activeFault = incident
                        lastFault = incident
                        degradedQueueOnly = true
                        linkState = "FAULT_DEGRADED"
                        faultStore?.recordFaultAndEnterQueueOnly(incident, boundPeer)
                    }
                    cancelFaultRetry()
                    faultSyncCoordinator.resetSession()
                    clearActiveSession()
                    publish("Authorized Central disconnected (status=$status, degraded=$degradedQueueOnly, pending=${pendingQueue.size})")
                } else {
                    Log.d(TAG, "Temporary/non-active BLE link disconnected: ${device.address}")
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            if (activeAuthorizedDevice?.address.equals(device.address, ignoreCase = true) ||
                checkOrUpgradeAuthorized(device)
            ) {
                negotiatedMtu = mtu.coerceAtLeast(23)
                publish("MTU=$negotiatedMtu")
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            activeNotifyFuture.getAndSet(null)?.complete(status)
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == SbpProtocol.STATUS_UUID && !checkOrUpgradeAuthorized(device)) {
                Log.w(TAG, "Rejected unauthorized STATUS read from ${device.address}")
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION, offset, null)
                return
            }
            val payload = when (characteristic.uuid) {
                SbpProtocol.DEVICE_INFO_UUID -> SbpProtocol.buildDeviceInfo("PhoneScanner-${Build.MODEL}", Build.MODEL, appVersion)
                SbpProtocol.STATUS_UUID -> SbpProtocol.buildStatus(deviceId, handshakeComplete, pendingQueue.size)
                else -> ByteArray(0)
            }
            val slice = if (offset < payload.size) payload.copyOfRange(offset, payload.size) else ByteArray(0)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (!checkOrUpgradeAuthorized(device)) {
                Log.w(TAG, "Rejected unauthorized CCCD write from ${device.address}")
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION, offset, null)
                }
                return
            }
            if (descriptor.uuid == SbpProtocol.CCCD_UUID) {
                notificationsEnabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ||
                    value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (!checkOrUpgradeAuthorized(device)) {
                Log.w(TAG, "Rejected unauthorized CONTROL write from ${device.address}")
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION, offset, null)
                }
                return
            }
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            if (characteristic.uuid == SbpProtocol.CONTROL_UUID) {
                reassembler.pushFrame(value).onSuccess { json ->
                    if (json != null) handleControlMessage(device, json)
                }.onFailure { err ->
                    val code = (err as? SbpProtocol.ProtocolException)?.errorCode ?: "PROTOCOL_ERROR"
                    val reason = err.message ?: "Malformed CONTROL frame"
                    Log.w(TAG, "CONTROL error [$code]: $reason")
                    controlExecutor.execute {
                        sendFramedNotification(device, SbpProtocol.buildNack(code, reason))
                    }
                }
            }
        }
    }

    private fun handleControlMessage(device: BluetoothDevice, json: org.json.JSONObject) {
        lastCommMs = System.currentTimeMillis()
        when (json.optString("type")) {
            "HELLO" -> {
                if (!checkOrUpgradeAuthorized(device)) {
                    Log.w(TAG, "Blocked HELLO from unauthorized device ${device.address}")
                    return
                }
                val name = json.optString("client_name").ifBlank { device.address }
                controlExecutor.execute {
                    val ackBytes = SbpProtocol.buildHelloAck(deviceId, "PhoneScanner-${Build.MODEL}", negotiatedMtu)
                    val sent = sendFramedNotification(device, ackBytes)
                    if (sent && activeAuthorizedDevice?.address.equals(device.address, ignoreCase = true)) {
                        val wasDegraded = degradedQueueOnly || activeFault != null
                        clientName = name
                        handshakeComplete = true
                        deliveryPaused = false
                        val peerAddr = device.address.uppercase()
                        val frozenItem = pendingQueue.firstOrNull {
                            isOutboxItemFrozenForPeer(it.targetPeerAddress, peerAddr)
                        }
                        if (frozenItem != null) {
                            // Task A.1 & R2: Freeze BOTH foreign-peer AND legacy target_peer_address=NULL items
                            // until explicit user confirmation! Never auto-guess target ownership.
                            outboxFrozenForPeer = frozenItem.targetPeerAddress ?: UNKNOWN_LEGACY_PEER
                        } else {
                            outboxFrozenForPeer = null
                            targetPeerAddress = peerAddr
                        }
                        // R1 & P2-BLE-02: Clear activeFault & degradedQueueOnly after encrypted SBP HELLO_ACK
                        activeFault = null
                        degradedQueueOnly = false
                        faultStore?.setDegradedQueueOnly(false, null, targetPeerAddress ?: peerAddr)
                        linkState = if (wasDegraded) "RECOVERED" else "CONNECTED"
                        publish("SBP Handshake complete ($name, MTU=$negotiatedMtu, recovered=$wasDegraded, frozenPeer=$outboxFrozenForPeer)")

                        // Task A.2 (R2 & R3): Paginated per-peer fault sync with scheduled bounded retries
                        cancelFaultRetry()
                        faultSyncCoordinator.resetSession()
                        dispatchNextFaultBatch(device, peerAddr)
                    } else {
                        handshakeComplete = false
                        publish("HELLO_ACK notification failed; handshake incomplete")
                    }
                }
            }
            "ACK" -> {
                val evtId = json.optString("event_id")
                val seq = json.optLong("sequence", -1L)
                val persisted = json.optBoolean("persisted", false)
                if (!ackTracker.onAckReceived(evtId, seq, persisted) && !ackTracker.isAlreadyConfirmed(evtId)) {
                    Log.w(TAG, "Ignored mismatched/late/unpersisted ACK event=$evtId seq=$seq persisted=$persisted")
                }
            }
            "NACK" -> {
                Log.w(TAG, "Received NACK: ${json.optString("error_code")} ${json.optString("reason")}")
                ackTracker.onNack()
            }
            "PING" -> {
                val nonce = json.optLong("nonce", 0L)
                controlExecutor.execute {
                    sendFramedNotification(device, SbpProtocol.buildPong(nonce))
                }
            }
            "STATUS" -> {
                val peerAddr = device.address.uppercase()
                val ackId = SbpProtocol.parseStatusFaultAckId(json)
                if (ackId != null) {
                    // R2 & A.2: Peer-scoped ACK — Peer B can NEVER confirm Peer A's fault incident
                    val fs = faultStore
                    val marked = if (fs != null) faultSyncCoordinator.onAckReceived(fs, ackId, peerAddr) else false
                    if (marked) {
                        faultIncidents[ackId]?.let { existing ->
                            if (existing.peerAddress.equals(peerAddr, ignoreCase = true)) {
                                faultIncidents[ackId] = existing.copy(syncedToPeer = true)
                            }
                        }
                        // R3 & A.2: Trigger next paginated batch once in-flight batch drains
                        if (faultSyncCoordinator.isBatchDrained()) {
                            cancelFaultRetry()
                            controlExecutor.execute { dispatchNextFaultBatch(device, peerAddr) }
                        }
                    }
                }
                val rawSynced = SbpProtocol.parseStatusFaultIncident(json)
                if (rawSynced != null) {
                    // R3: Validate peer-claimed CONFIRMED MIC_FAILURE evidence before accepting confirmation level
                    val validated = validatePeerFaultIncident(rawSynced).copy(peerAddress = peerAddr)
                    val saveOk = faultStore?.saveIncident(validated)?.isSuccess ?: true
                    if (saveOk) {
                        faultIncidents[validated.incidentId] = validated
                        lastFault = validated
                        if (!handshakeComplete) {
                            activeFault = validated
                        }
                        publish("Synced peer BLE fault: ${validated.faultCode} (${validated.confirmationLevel})")
                        // Send application-level Fault ACK ONLY after local Room persistence succeeded
                        controlExecutor.execute {
                            val ackPayload = SbpProtocol.buildStatus(
                                deviceId = deviceId,
                                handshakeComplete = handshakeComplete,
                                pendingQueueSize = pendingQueue.size,
                                faultAckIncidentId = validated.incidentId
                            )
                            sendFramedNotification(device, ackPayload)
                        }
                    }
                }
            }
        }
    }

    fun start(): Boolean {
        userInitiatedStop = false
        loadPersistedOutboxIfNeeded()
        if (advertising && gattServer != null) return true
        return try {
            startInternal()
        } catch (se: SecurityException) {
            publish("BLE permission missing: ${se.message}")
            false
        }
    }

    private fun startInternal(): Boolean {
        val adapter = btManager.adapter ?: run {
            publish("Bluetooth unavailable")
            return false
        }
        gattServer = btManager.openGattServer(context, gattCallback) ?: run {
            publish("openGattServer failed")
            return false
        }

        val service = BluetoothGattService(SbpProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        // P0-3 / P0-2: Encrypted GATT permissions MUST remain enabled
        val encryptedCccdPerms =
            BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED

        val scanChar = BluetoothGattCharacteristic(
            SbpProtocol.SCAN_DATA_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            0
        ).apply {
            addDescriptor(BluetoothGattDescriptor(SbpProtocol.CCCD_UUID, encryptedCccdPerms))
        }
        scanDataChar = scanChar

        val ctrlChar = BluetoothGattCharacteristic(
            SbpProtocol.CONTROL_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED
        )

        val statusChar = BluetoothGattCharacteristic(
            SbpProtocol.STATUS_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
        ).apply {
            addDescriptor(BluetoothGattDescriptor(SbpProtocol.CCCD_UUID, encryptedCccdPerms))
        }

        val infoChar = BluetoothGattCharacteristic(
            SbpProtocol.DEVICE_INFO_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )

        service.addCharacteristic(scanChar)
        service.addCharacteristic(ctrlChar)
        service.addCharacteristic(statusChar)
        service.addCharacteristic(infoChar)
        gattServer?.addService(service)

        advertiser = adapter.bluetoothLeAdvertiser ?: run {
            publish("BLE Advertiser unsupported")
            return false
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SbpProtocol.SERVICE_UUID))
            .build()
        val scanResp = AdvertiseData.Builder().setIncludeDeviceName(true).build()

        advertiser?.startAdvertising(settings, advData, scanResp, advertiseCallback)
        if (!running) {
            running = true
            startDeliveryWorker()
        }
        return true
    }

    fun enqueueScanEvent(event: ScanEvent): Result<Long> {
        loadPersistedOutboxIfNeeded()
        val seq = event.sequence ?: sequenceGen.getAndIncrement()
        val boundTarget = activeAuthorizedDevice?.address?.uppercase() ?: targetPeerAddress
        val persisted = PersistedBleEvent(
            eventId = event.eventId,
            sequence = seq,
            capturedAt = event.capturedAtMs,
            symbology = event.symbology.wireName,
            rawText = event.rawText,
            appendEnter = event.appendEnter,
            targetPeerAddress = boundTarget
        )
        outboxStore?.let { store ->
            val saveRes = store.persistPending(persisted)
            if (saveRes.isFailure) {
                return Result.failure(saveRes.exceptionOrNull() ?: IllegalStateException("OUTBOX_PERSIST_FAILED"))
            }
        }
        pendingQueue.add(
            OutboundScan(
                eventId = persisted.eventId,
                sequence = persisted.sequence,
                capturedAt = persisted.capturedAt,
                symbology = persisted.symbology,
                rawText = persisted.rawText,
                appendEnter = persisted.appendEnter,
                targetPeerAddress = boundTarget
            )
        )
        deliveryPaused = false
        publish("Persisted & queued seq=$seq pending=${pendingQueue.size}")
        return Result.success(seq)
    }

    fun enqueueStressTest(count: Int) {
        loadPersistedOutboxIfNeeded()
        val safeCount = count.coerceIn(1, 2000)
        val templates = listOf(
            "Hello Phone Scanner Stage 1.2 BLE",
            "0001234567890",
            "小米13 Stage 1.2 BLE 加密测试：标点，。！？【】",
            "日本語テスト：バーコードスキャナー 12345",
            "Special: !@#\$%^&*()_+-=[]{}|;':\",./<>?€£¥©®™",
            "Emoji & Surrogates: 🚀🔥✅📦📱😀👍 𠀀𠀁",
            "Line1\nLine2\r\n",
            "ABC ",
            "",
            "LONG_PAYLOAD_" + "中文_日本語_🚀_0123456789_ABCDEFGHIJKLMNOPQRSTUVWXYZ_".repeat(6) + "END"
        )
        for (i in 0 until safeCount) {
            val tpl = templates[i % templates.size]
            val text = if (tpl.isEmpty() || tpl == " ") tpl else "[#$i] $tpl"
            val seq = sequenceGen.getAndIncrement()
            val persisted = PersistedBleEvent(
                eventId = UUID.randomUUID().toString(),
                sequence = seq,
                capturedAt = System.currentTimeMillis(),
                symbology = if (i % 2 == 0) "QR_CODE" else "CODE_128",
                rawText = text
            )
            outboxStore?.persistPending(persisted)
            pendingQueue.add(
                OutboundScan(
                    eventId = persisted.eventId,
                    sequence = persisted.sequence,
                    capturedAt = persisted.capturedAt,
                    symbology = persisted.symbology,
                    rawText = persisted.rawText
                )
            )
        }
        deliveryPaused = false
        publish("Persisted & enqueued $safeCount regression messages (pending=${pendingQueue.size})")
    }

    fun resumeDelivery() {
        deliveryPaused = false
        pendingQueue.peek()?.attempts = 0
        publish("Delivery resumed (pending=${pendingQueue.size})")
    }

    private fun startDeliveryWorker() {
        Thread({
            while (running) {
                val dev = activeAuthorizedDevice
                val item = pendingQueue.peek()
                if (dev == null || !notificationsEnabled || !handshakeComplete || deliveryPaused || item == null) {
                    Thread.sleep(25)
                    continue
                }
                if (!checkOrUpgradeAuthorized(dev)) {
                    Thread.sleep(50)
                    continue
                }
                val connectedAddr = dev.address.uppercase()
                if (isOutboxItemFrozenForPeer(item.targetPeerAddress, connectedAddr)) {
                    // Task A.1 & R2: Strictly freeze outbox belonging to Peer A OR unknown legacy (NULL) peer
                    val frozenLabel = item.targetPeerAddress ?: UNKNOWN_LEGACY_PEER
                    if (outboxFrozenForPeer != frozenLabel) {
                        outboxFrozenForPeer = frozenLabel
                        publish("Outbox frozen: pending items belong to $frozenLabel, awaiting confirmation for $connectedAddr")
                    }
                    Thread.sleep(150)
                    continue
                }

                val payload = SbpProtocol.buildScan(
                    eventId = item.eventId,
                    deviceId = deviceId,
                    sequence = item.sequence,
                    capturedAt = item.capturedAt,
                    symbology = item.symbology,
                    rawText = item.rawText,
                    appendEnter = item.appendEnter
                )

                val ackFuture = ackTracker.beginAwait(item.eventId, item.sequence)
                item.attempts++

                val sentOk = sendFramedNotification(dev, payload)
                val outcome = if (!sentOk) {
                    if (activeAuthorizedDevice == null) {
                        ackTracker.onDisconnect()
                        AckOutcome.DISCONNECTED
                    } else {
                        ackTracker.onTimeout(ackFuture)
                        AckOutcome.TIMEOUT
                    }
                } else {
                    try {
                        ackFuture.get(ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    } catch (_: TimeoutException) {
                        ackTracker.onTimeout(ackFuture)
                        AckOutcome.TIMEOUT
                    } catch (_: InterruptedException) {
                        break
                    }
                }

                when (outcome) {
                    AckOutcome.ACKED -> {
                        pendingQueue.poll()
                        ackedCount.incrementAndGet()
                        outboxStore?.markAcknowledged(item.eventId, item.sequence)
                        onEventAcknowledged?.invoke(item.eventId, item.sequence)
                        if (ackedCount.get() <= 5 || ackedCount.get() % 100 == 0 || pendingQueue.isEmpty()) {
                            publish("ACK verified seq=${item.sequence} total=${ackedCount.get()} pending=${pendingQueue.size}")
                        }
                    }
                    AckOutcome.DISCONNECTED -> {
                        item.attempts = (item.attempts - 1).coerceAtLeast(0)
                        Log.w(TAG, "Disconnected before ACK seq=${item.sequence} event=${item.eventId} — RETAINED")
                        publish("Disconnected before ACK seq=${item.sequence} (retained pending=${pendingQueue.size})")
                    }
                    AckOutcome.TIMEOUT, AckOutcome.NACKED -> {
                        retryCount.incrementAndGet()
                        Log.w(TAG, "Delivery $outcome seq=${item.sequence} attempt=${item.attempts}/$MAX_RETRIES")
                        if (ackTracker.shouldPauseAfterFailure(item.attempts)) {
                            deliveryPaused = true
                            outboxStore?.markFailed(item.eventId, "BLE_ACK_MAX_RETRIES")
                            publish("Paused after $MAX_RETRIES retries seq=${item.sequence} (retained in outbox)")
                        } else {
                            Thread.sleep(150)
                        }
                    }
                }
            }
        }, "SbpStage111DeliveryWorker").start()
    }

    @Suppress("DEPRECATION")
    private fun sendFramedNotification(device: BluetoothDevice, payload: ByteArray): Boolean = synchronized(notifyLock) {
        val server = gattServer ?: return false
        val ch = scanDataChar ?: return false
        val frames = SbpProtocol.encodeFrames(msgIdGen.getAndIncrement() and 0xFFFF, payload, negotiatedMtu)
        for (frame in frames) {
            if (!activeAuthorizedDevice?.address.equals(device.address, ignoreCase = true)) return false
            val frameFuture = CompletableFuture<Int>()
            activeNotifyFuture.set(frameFuture)
            val started = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, ch, false, frame) == BluetoothGatt.GATT_SUCCESS
                } else {
                    ch.value = frame
                    server.notifyCharacteristicChanged(device, ch, false)
                }
            } catch (se: SecurityException) {
                activeNotifyFuture.compareAndSet(frameFuture, null)
                Log.e(TAG, "SecurityException sending notification", se)
                return false
            }
            if (!started) {
                activeNotifyFuture.compareAndSet(frameFuture, null)
                return false
            }
            val status = try {
                frameFuture.get(NOTIFY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                activeNotifyFuture.compareAndSet(frameFuture, null)
                Log.w(TAG, "Notification callback timeout")
                return false
            } catch (_: InterruptedException) {
                activeNotifyFuture.compareAndSet(frameFuture, null)
                return false
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Notification failed with GATT status=$status")
                return false
            }
        }
        true
    }

    /**
     * R1 & P1-3: Full session state reset in stop() normalizing linkState/activeFault
     * without deleting un-ACKed events in Room.
     */
    fun stop() {
        userInitiatedStop = true
        running = false
        advertising = false
        activeFault?.let { lastFault = it }
        activeFault = null
        linkState = "DISCONNECTED"
        cancelFaultRetry()
        faultSyncCoordinator.resetSession()
        clearActiveSession()
        try {
            advertiser?.stopAdvertising(advertiseCallback)
            gattServer?.close()
            gattServer = null
        } catch (_: Throwable) {
        }
        publish("BLE GATT Server stopped (outbox preserved: ${pendingQueue.size})")
    }

    /**
     * R1: Explicit user action to leave QUEUE_ONLY fault wait without discarding pending outbox events.
     */
    fun exitDegradedFaultMode() {
        activeFault?.let { lastFault = it }
        activeFault = null
        degradedQueueOnly = false
        linkState = if (handshakeComplete) "CONNECTED" else "DISCONNECTED"
        faultStore?.setDegradedQueueOnly(false, null, targetPeerAddress)
        publish("User exited BLE QUEUE_ONLY fault mode (outbox preserved: ${pendingQueue.size})")
    }

    /**
     * R2: Explicit user confirmation to reassign frozen pending outbox items to the currently connected PC.
     */
    fun confirmMigrateOutboxToConnectedPeer(): Boolean {
        val dev = activeAuthorizedDevice ?: return false
        val newPeer = dev.address.uppercase()
        val res = outboxStore?.reassignPendingTargetPeer(newPeer) ?: Result.success(Unit)
        if (res.isFailure) return false
        for (ev in pendingQueue) {
            ev.targetPeerAddress = newPeer
        }
        targetPeerAddress = newPeer
        outboxFrozenForPeer = null
        faultStore?.setDegradedQueueOnly(degradedQueueOnly, activeFault?.incidentId, newPeer)
        publish("User confirmed migrating ${pendingQueue.size} pending scans to $newPeer")
        return true
    }

    /**
     * Task A.2: Paginated per-peer fault sync with scheduled bounded retries (max 3 per incident per session).
     */
    private fun dispatchNextFaultBatch(device: BluetoothDevice, peerAddr: String) {
        val fs = faultStore ?: return
        if (!handshakeComplete || !activeAuthorizedDevice?.address.equals(peerAddr, ignoreCase = true)) return
        val needsRetry = faultSyncCoordinator.dispatchBatch(fs, peerAddr) { inc ->
            if (!handshakeComplete || !activeAuthorizedDevice?.address.equals(peerAddr, ignoreCase = true)) {
                false
            } else {
                val statusPayload = SbpProtocol.buildStatus(
                    deviceId = deviceId,
                    handshakeComplete = true,
                    pendingQueueSize = pendingQueue.size,
                    faultIncident = inc
                )
                sendFramedNotification(device, statusPayload)
            }
        }
        if (needsRetry) {
            scheduleFaultRetry(device, peerAddr)
        } else {
            cancelFaultRetry()
        }
    }

    private fun scheduleFaultRetry(device: BluetoothDevice, peerAddr: String) {
        cancelFaultRetry()
        val future = faultRetryScheduler.schedule({
            controlExecutor.execute {
                val fs = faultStore ?: return@execute
                if (!handshakeComplete || !activeAuthorizedDevice?.address.equals(peerAddr, ignoreCase = true)) return@execute
                val stillNeedsRetry = faultSyncCoordinator.onRetryTimeout(fs, peerAddr) { inc ->
                    if (!handshakeComplete || !activeAuthorizedDevice?.address.equals(peerAddr, ignoreCase = true)) {
                        false
                    } else {
                        val statusPayload = SbpProtocol.buildStatus(
                            deviceId = deviceId,
                            handshakeComplete = true,
                            pendingQueueSize = pendingQueue.size,
                            faultIncident = inc
                        )
                        sendFramedNotification(device, statusPayload)
                    }
                }
                if (stillNeedsRetry) {
                    scheduleFaultRetry(device, peerAddr)
                }
            }
        }, FAULT_RETRY_DELAY_MS, TimeUnit.MILLISECONDS)
        faultRetryFuture.set(future)
    }

    private fun cancelFaultRetry() {
        faultRetryFuture.getAndSet(null)?.cancel(false)
    }

    fun release() {
        stop()
        faultRetryScheduler.shutdownNow()
        controlExecutor.shutdownNow()
    }

    private fun publish(msg: String) {
        Log.i(TAG, msg)
        val fault = activeFault
        val history = faultIncidents.values.sortedByDescending { it.occurredAt }.take(50)
        _state.value = BleSnapshot(
            advertising = advertising,
            connectedAddress = activeAuthorizedDevice?.address,
            clientName = clientName,
            negotiatedMtu = negotiatedMtu,
            handshakeComplete = handshakeComplete,
            pendingQueue = pendingQueue.size,
            ackedCount = ackedCount.get(),
            retryCount = retryCount.get(),
            deliveryPaused = deliveryPaused,
            lastCommMs = lastCommMs,
            lastMessage = msg,
            activeFault = fault,
            lastFault = lastFault,
            faultHistory = history,
            degradedQueueOnly = degradedQueueOnly,
            targetPeerAddress = targetPeerAddress,
            outboxFrozenForPeer = outboxFrozenForPeer,
            outboxFrozenCount = activeAuthorizedDevice?.address?.uppercase()?.let { connAddr ->
                pendingQueue.count { isOutboxItemFrozenForPeer(it.targetPeerAddress, connAddr) }
            } ?: 0,
            linkState = linkState,
            userFaultBanner = formatUserFaultBanner(fault, linkState, degradedQueueOnly, isEnglish = false, lastFault = lastFault),
            userFaultBannerEn = formatUserFaultBanner(fault, linkState, degradedQueueOnly, isEnglish = true, lastFault = lastFault)
        )
    }

    companion object {
        private const val TAG = "PhoneScannerBLE"
        const val ACK_TIMEOUT_MS = 2_000L
        const val NOTIFY_TIMEOUT_MS = 1_500L
        const val MAX_RETRIES = 5
        const val FAULT_SYNC_BATCH_SIZE = 20
        const val MAX_FAULT_SYNC_RETRIES = 3
        const val FAULT_RETRY_DELAY_MS = 5_000L
        const val UNKNOWN_LEGACY_PEER = "UNKNOWN_LEGACY_PEER"
        private const val GATT_STATUS_DISCONNECTED = -1001

        /**
         * Task A.1: Both legacy unassigned records (target_peer_address == null) AND records bound
         * to another peer MUST be frozen until explicit user confirmation.
         */
        fun isOutboxItemFrozenForPeer(itemTargetPeer: String?, connectedPeer: String): Boolean {
            if (itemTargetPeer.isNullOrBlank()) return true
            return !itemTargetPeer.equals(connectedPeer, ignoreCase = true)
        }

        /**
         * R3: Validates peer-claimed CONFIRMED MIC_FAILURE evidence (requires HCI 0x3D and non-blank source);
         * downgrades unverified claims to INFERRED.
         */
        fun validatePeerFaultIncident(incident: BleFaultIncident): BleFaultIncident {
            if (incident.faultCode == BleFaultCode.MIC_FAILURE &&
                incident.confirmationLevel == FaultConfirmationLevel.CONFIRMED
            ) {
                val hasEvidence = incident.hciStatus == 0x3D && incident.faultSource.isNotBlank()
                if (!hasEvidence) {
                    return incident.copy(confirmationLevel = FaultConfirmationLevel.INFERRED)
                }
            }
            return incident
        }

        /**
         * Strictly classifies an Android BluetoothGattServerCallback disconnect status.
         * NEVER fabricates MIC_FAILURE unless the platform explicitly reports HCI 0x3D (61).
         */
        fun classifyAndroidDisconnectFault(
            deviceId: String,
            sessionId: String,
            gattStatus: Int
        ): BleFaultIncident {
            val (code, conf, hci) = when (gattStatus) {
                0x3D -> Triple(BleFaultCode.MIC_FAILURE, FaultConfirmationLevel.CONFIRMED, 0x3D)
                BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ->
                    Triple(BleFaultCode.AUTHENTICATION_FAILURE, FaultConfirmationLevel.CONFIRMED, null)
                BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION ->
                    Triple(BleFaultCode.ENCRYPTION_FAILURE, FaultConfirmationLevel.CONFIRMED, null)
                0x08 -> Triple(BleFaultCode.CONNECTION_TIMEOUT, FaultConfirmationLevel.CONFIRMED, 0x08)
                0x13, 0x14, 0x15 ->
                    Triple(BleFaultCode.REMOTE_DISCONNECT, FaultConfirmationLevel.CONFIRMED, gattStatus)
                133 -> Triple(BleFaultCode.GATT_ERROR, FaultConfirmationLevel.OBSERVED, null)
                else -> Triple(BleFaultCode.UNKNOWN_DISCONNECT, FaultConfirmationLevel.OBSERVED, null)
            }
            return BleFaultIncident(
                deviceId = deviceId,
                sessionId = sessionId,
                faultCode = code,
                faultSource = "ANDROID_PHONE",
                occurredAt = System.currentTimeMillis(),
                platformStatus = "GATT_STATUS_$gattStatus",
                hciStatus = hci,
                diagnosticDetails = "Android GATT disconnect status=$gattStatus",
                confirmationLevel = conf,
                syncedToPeer = false
            )
        }

        /**
         * Source-aware, localized ZH/EN user fault banner (Task B & P2-BLE-03).
         * Never hardcodes "电脑报告" when faultSource == ANDROID_PHONE; never claims MIC Failure on ordinary disconnect.
         */
        fun formatUserFaultBanner(
            incident: BleFaultIncident?,
            linkState: String = "IDLE",
            degradedQueueOnly: Boolean = false,
            isEnglish: Boolean = false,
            lastFault: BleFaultIncident? = null
        ): String? {
            if (linkState == "RECOVERED") {
                val causeHint = lastFault?.takeIf { it.faultCode != BleFaultCode.USER_DISCONNECT }?.let { lf ->
                    if (isEnglish) {
                        " (Last cause: ${lf.faultCode.name} / ${lf.confirmationLevel.name}, source: ${lf.faultSource})"
                    } else {
                        "（上次中断原因：${lf.faultCode.name} / ${lf.confirmationLevel.name}，来源：${lf.faultSource}）"
                    }
                } ?: ""
                return if (isEnglish) {
                    "Secure BLE connection restored; processing pending data.$causeHint"
                } else {
                    "BLE 安全连接已恢复，正在处理待发送数据。$causeHint"
                }
            }
            if (incident == null) {
                return if (degradedQueueOnly) {
                    if (isEnglish) {
                        "BLE connection interrupted; scans are saved in Outbox (QUEUE_ONLY) awaiting secure reconnect."
                    } else {
                        "BLE 连接已中断，具体原因待确认。扫码数据已保存在本地待发队列，不自动复制剪贴板。"
                    }
                } else {
                    null
                }
            }
            if (incident.faultCode == BleFaultCode.USER_DISCONNECT) return null
            if (incident.faultCode == BleFaultCode.MIC_FAILURE &&
                incident.confirmationLevel == FaultConfirmationLevel.CONFIRMED
            ) {
                val srcZh = if (incident.faultSource == "WINDOWS_DESKTOP") "电脑端" else "本机蓝牙栈"
                val srcEn = if (incident.faultSource == "WINDOWS_DESKTOP") "PC" else "Phone BLE stack"
                return if (isEnglish) {
                    "BLE Message Integrity Check failure (MIC Failure) detected ($srcEn). Scans remain safely queued locally."
                } else {
                    "检测到 BLE 消息完整性校验失败（MIC Failure，来源：$srcZh）。扫描数据仍安全保存在本机待发队列。"
                }
            }
            return if (isEnglish) {
                "BLE connection interrupted (${incident.faultCode.name}, ${incident.confirmationLevel.name}); root cause pending confirmation. Scans are queued locally."
            } else {
                "BLE 连接已中断，具体原因待确认（${incident.faultCode.name} / ${incident.confirmationLevel.name}）。扫码数据已保存，等待安全连接恢复后自动发送。"
            }
        }
    }
}
