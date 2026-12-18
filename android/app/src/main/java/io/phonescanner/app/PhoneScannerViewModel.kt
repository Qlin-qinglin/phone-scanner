package io.phonescanner.app

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.phonescanner.core.camera.ThermalMonitor
import io.phonescanner.core.clipboard.ClipboardService
import io.phonescanner.core.model.AppSettings
import io.phonescanner.core.model.AutoEnterPolicy
import io.phonescanner.core.model.BleFaultIncident
import io.phonescanner.core.model.DiagnosticMetrics
import io.phonescanner.core.model.OutputStatus
import io.phonescanner.core.model.ScanEvent
import io.phonescanner.core.model.TransportAvailability
import io.phonescanner.core.routing.OutputDispatchResult
import io.phonescanner.core.routing.OutputSink
import io.phonescanner.core.routing.SmartOutputRouter
import io.phonescanner.core.scanner.BarcodeAnalyzer
import io.phonescanner.core.settings.SettingsRepository
import io.phonescanner.core.storage.BleFaultIncidentEntity
import io.phonescanner.core.storage.BleFaultStateEntity
import io.phonescanner.core.storage.ScanEventEntity
import io.phonescanner.core.storage.ScanHistoryRepository
import io.phonescanner.transport.ble.BleFaultStore
import io.phonescanner.transport.ble.BleOutboxStore
import io.phonescanner.transport.ble.PersistedBleEvent
import io.phonescanner.transport.ble.SbpGattServer
import io.phonescanner.transport.hid.HidKeyboardController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

class PhoneScannerViewModel(application: Application) : AndroidViewModel(application) {

    val settingsRepo = SettingsRepository(application)
    val historyRepo = ScanHistoryRepository(application)
    val clipboardService = ClipboardService(application)
    val thermalMonitor = ThermalMonitor(application)
    val hidController = HidKeyboardController(application)
    private val roomOutboxStore = object : BleOutboxStore {
        override fun loadPendingEvents(): List<PersistedBleEvent> =
            historyRepo.dao.getPendingBleEventsSync().mapNotNull { e ->
                val seq = e.sequence ?: return@mapNotNull null
                PersistedBleEvent(
                    eventId = e.eventId,
                    sequence = seq,
                    capturedAt = e.capturedAt,
                    symbology = e.symbology,
                    rawText = e.rawText,
                    appendEnter = e.appendEnter,
                    targetPeerAddress = e.targetPeerAddress
                )
            }

        override fun getMaxSequence(): Long = historyRepo.dao.getMaxBleSequenceSync() ?: 0L

        override fun persistPending(event: PersistedBleEvent): Result<Unit> = runCatching {
            historyRepo.dao.upsertPreservingAckSync(
                ScanEventEntity(
                    eventId = event.eventId,
                    rawText = event.rawText,
                    rawBytes = null,
                    symbology = event.symbology,
                    capturedAt = event.capturedAt,
                    outputMode = "DATA_ONLY",
                    outputStatus = "PENDING",
                    deviceId = bleServer.deviceId,
                    sequence = event.sequence,
                    errorCode = null,
                    appendEnter = event.appendEnter,
                    targetPeerAddress = event.targetPeerAddress
                )
            )
        }

        override fun markAcknowledged(eventId: String, sequence: Long): Result<Unit> = runCatching {
            historyRepo.dao.markAcknowledgedSync(eventId)
        }

        override fun markFailed(eventId: String, errorCode: String): Result<Unit> = runCatching {
            historyRepo.dao.markFailedIfNotAcknowledgedSync(eventId, errorCode)
        }

        override fun reassignPendingTargetPeer(newPeerAddress: String): Result<Unit> = runCatching {
            historyRepo.dao.reassignPendingTargetPeerSync(newPeerAddress)
        }
    }

    private val bleFaultDao = historyRepo.bleFaultDao

    private val roomFaultStore = object : BleFaultStore {
        override fun saveIncident(incident: BleFaultIncident): Result<Unit> = runCatching {
            bleFaultDao.upsertIncident(BleFaultIncidentEntity.fromModel(incident))
        }

        override fun recordFaultAndEnterQueueOnly(
            incident: BleFaultIncident,
            targetPeerAddress: String?
        ): Result<Unit> = runCatching {
            bleFaultDao.recordFaultAndEnterQueueOnly(
                BleFaultIncidentEntity.fromModel(incident),
                BleFaultStateEntity(
                    id = 1,
                    degradedQueueOnly = true,
                    activeFaultId = incident.incidentId,
                    updatedAt = System.currentTimeMillis(),
                    targetPeerAddress = targetPeerAddress
                )
            )
        }

        override fun getUnsyncedIncidents(limit: Int): List<BleFaultIncident> =
            bleFaultDao.getUnsyncedIncidents(limit).map { it.toModel() }

        override fun getUnsyncedIncidentsForPeer(peerAddress: String, limit: Int): List<BleFaultIncident> =
            bleFaultDao.getUnsyncedIncidentsForPeer(peerAddress.uppercase(), limit).map { it.toModel() }

        override fun getRecentIncidents(limit: Int): List<BleFaultIncident> =
            bleFaultDao.getRecentIncidents(limit).map { it.toModel() }

        override fun getIncidentById(incidentId: String): BleFaultIncident? =
            bleFaultDao.getIncidentById(incidentId)?.toModel()

        override fun markSynced(incidentId: String) {
            bleFaultDao.markIncidentSynced(incidentId)
        }

        override fun markSyncedForPeer(incidentId: String, peerAddress: String): Boolean =
            bleFaultDao.markIncidentSyncedForPeer(incidentId, peerAddress.uppercase()) > 0

        override fun isDegradedQueueOnly(): Boolean =
            bleFaultDao.getFaultState()?.degradedQueueOnly == true

        override fun getActiveFaultId(): String? =
            bleFaultDao.getFaultState()?.activeFaultId

        override fun getTargetPeerAddress(): String? =
            bleFaultDao.getFaultState()?.targetPeerAddress

        override fun setDegradedQueueOnly(
            degraded: Boolean,
            activeFaultId: String?,
            targetPeerAddress: String?
        ) {
            bleFaultDao.upsertFaultState(
                BleFaultStateEntity(
                    id = 1,
                    degradedQueueOnly = degraded,
                    activeFaultId = activeFaultId,
                    updatedAt = System.currentTimeMillis(),
                    targetPeerAddress = targetPeerAddress
                )
            )
        }
    }

    val bleServer: SbpGattServer = SbpGattServer(
        context = application,
        appVersion = BuildConfig.VERSION_NAME,
        outboxStore = roomOutboxStore,
        faultStore = roomFaultStore,
        authorizedAddressProvider = { settings.value.authorizedBleAddresses },
        onEventAcknowledged = null
    )

    val settings: StateFlow<AppSettings> = settingsRepo.settings

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val history: StateFlow<List<ScanEvent>> = _searchQuery
        .flatMapLatest { q -> historyRepo.observeHistory(q) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // R1: Cold-start readiness barrier — guarantees Room outbox + QUEUE_ONLY state load
    // BEFORE any first scan can be routed to clipboard or HID.
    private val _storageReady = MutableStateFlow(false)
    private val storageReadyDeferred = CompletableDeferred<Unit>()

    val transportState: StateFlow<TransportAvailability> = combine(
        hidController.state,
        bleServer.state,
        _storageReady
    ) { hid, ble, ready ->
        TransportAvailability(
            bleStorageReady = ready,
            hidRegistered = hid.appRegistered,
            hidConnected = hid.connectedHostAddress != null,
            hidHostName = hid.connectedHostName,
            hidHostAddress = hid.connectedHostAddress,
            bleAdvertising = ble.advertising,
            gattConnected = ble.connectedAddress != null,
            gattHandshakeComplete = ble.handshakeComplete,
            gattDeviceName = ble.clientName ?: ble.connectedAddress,
            gattMtu = ble.negotiatedMtu,
            gattPendingQueue = ble.pendingQueue,
            gattAckedCount = ble.ackedCount,
            gattLastCommMs = ble.lastCommMs,
            bleFaultActive = ble.activeFault != null && !ble.handshakeComplete,
            bleDegradedQueueOnly = ble.degradedQueueOnly,
            bleOutboxFrozenForOtherPeer = ble.outboxFrozenForPeer != null,
            bleTargetPeerAddress = ble.targetPeerAddress,
            bleLinkState = ble.linkState,
            activeBleFault = ble.activeFault,
            lastBleFault = ble.lastFault
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, TransportAvailability(bleStorageReady = false))

    private val _lastScanEvent = MutableStateFlow<ScanEvent?>(null)
    val lastScanEvent: StateFlow<ScanEvent?> = _lastScanEvent.asStateFlow()

    private val _diagnostics = MutableStateFlow(DiagnosticMetrics())
    val diagnostics: StateFlow<DiagnosticMetrics> = _diagnostics.asStateFlow()

    private val _uiNotice = MutableStateFlow<String?>(null)
    val uiNotice: StateFlow<String?> = _uiNotice.asStateFlow()

    private val e2eSamples = ArrayDeque<Long>(100)

    private val outputSink = object : OutputSink {
        override fun sendHid(event: ScanEvent): OutputDispatchResult {
            val res = hidController.submitText(event.rawText, settings.value.autoEnterMode)
            return if (res.isSuccess) {
                OutputDispatchResult.Success(OutputStatus.SENT_HID)
            } else {
                val msg = res.exceptionOrNull()?.message ?: "HID_ERROR"
                val code = msg.substringBefore(":")
                OutputDispatchResult.Failure(code, msg)
            }
        }

        override fun sendGatt(event: ScanEvent): OutputDispatchResult {
            val st = bleServer.state.value
            val appendEnterHint = event.appendEnter ?: AutoEnterPolicy.shouldAppendEnter(
                event.rawText,
                settings.value.autoEnterMode
            )
            // Task B: Persist to Room + Outbox even when BLE is disconnected or faulted;
            // NEVER reject with GATT_NOT_READY or auto-copy to clipboard.
            val seqRes = bleServer.enqueueScanEvent(event.copy(appendEnter = appendEnterHint))
            return seqRes.fold(
                onSuccess = { seq ->
                    val status = if (st.handshakeComplete) OutputStatus.SENT_DATA else OutputStatus.PENDING
                    OutputDispatchResult.Success(status, seq)
                },
                onFailure = { err -> OutputDispatchResult.Failure("OUTBOX_PERSIST_FAILED", err.message ?: "DB persist failed") }
            )
        }

        override fun copyClipboard(rawText: String): OutputDispatchResult {
            val res = clipboardService.copyVerbatim(rawText)
            return if (res.isSuccess) {
                OutputDispatchResult.Success(OutputStatus.COPIED_TO_CLIPBOARD)
            } else {
                OutputDispatchResult.Failure("CLIPBOARD_ERROR", res.exceptionOrNull()?.message ?: "Clipboard error")
            }
        }

        override fun onOutputFeedback(vibrate: Boolean, sound: Boolean) {
            clipboardService.triggerFeedback(vibrate, sound)
        }
    }

    val router = SmartOutputRouter(
        sink = outputSink,
        clockMs = { SystemClock.elapsedRealtime() }
    )

    init {
        router.settings = settings.value
        router.transportState = transportState.value
        viewModelScope.launch(Dispatchers.IO) {
            try {
                bleServer.loadPersistedOutboxIfNeeded()
                val ble = bleServer.state.value
                val hid = hidController.state.value
                val hydrated = TransportAvailability(
                    bleStorageReady = true,
                    hidRegistered = hid.appRegistered,
                    hidConnected = hid.connectedHostAddress != null,
                    hidHostName = hid.connectedHostName,
                    hidHostAddress = hid.connectedHostAddress,
                    bleAdvertising = ble.advertising,
                    gattConnected = ble.connectedAddress != null,
                    gattHandshakeComplete = ble.handshakeComplete,
                    gattDeviceName = ble.clientName ?: ble.connectedAddress,
                    gattMtu = ble.negotiatedMtu,
                    gattPendingQueue = ble.pendingQueue,
                    gattAckedCount = ble.ackedCount,
                    gattLastCommMs = ble.lastCommMs,
                    bleFaultActive = ble.activeFault != null && !ble.handshakeComplete,
                    bleDegradedQueueOnly = ble.degradedQueueOnly,
                    bleOutboxFrozenForOtherPeer = ble.outboxFrozenForPeer != null,
                    bleTargetPeerAddress = ble.targetPeerAddress,
                    bleLinkState = ble.linkState,
                    activeBleFault = ble.activeFault,
                    lastBleFault = ble.lastFault
                )
                router.settings = settings.value
                router.transportState = hydrated
                _storageReady.value = true
            } catch (t: Throwable) {
                Log.e("PhoneScannerVM", "Failed to hydrate Room BLE state; staying conservative", t)
            } finally {
                storageReadyDeferred.complete(Unit)
            }
        }
        viewModelScope.launch {
            settings.collect { s -> router.settings = s }
        }
        viewModelScope.launch {
            transportState.collect { t -> router.transportState = t }
        }
        thermalMonitor.start { label, tempC, throttleMs ->
            _diagnostics.value = _diagnostics.value.copy(
                thermalStatusLabel = label,
                batteryTempC = tempC,
                throttleIntervalMs = throttleMs
            )
        }
    }

    fun updateSearchQuery(q: String) {
        _searchQuery.value = q
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        settingsRepo.update(transform)
    }

    fun handleDecodedEvents(
        events: List<ScanEvent>,
        metrics: BarcodeAnalyzer.AnalyzerMetrics,
        onEventRouted: (ScanEvent) -> Unit
    ) {
        _diagnostics.value = _diagnostics.value.copy(
            analysisFps = metrics.analysisFps,
            lastFrameMs = metrics.lastFrameMs,
            p50DecodeMs = metrics.p50DecodeMs,
            p95DecodeMs = metrics.p95DecodeMs
        )

        if (!_storageReady.value) {
            // R1: Wait for Room outbox & QUEUE_ONLY state hydration before routing first scan
            viewModelScope.launch(Dispatchers.IO) {
                storageReadyDeferred.await()
                router.settings = settings.value
                router.transportState = transportState.value
                dispatchEventsInternal(events, onEventRouted)
            }
            return
        }
        dispatchEventsInternal(events, onEventRouted)
    }

    private fun dispatchEventsInternal(
        events: List<ScanEvent>,
        onEventRouted: (ScanEvent) -> Unit
    ) {
        for (ev in events) {
            val enriched = ev.copy(deviceId = bleServer.deviceId)
            router.routeAsync(enriched) { completed ->
                if (completed.t0CaptureMs > 0L && completed.t4CompletedMs >= completed.t0CaptureMs) {
                    val e2e = completed.t4CompletedMs - completed.t0CaptureMs
                    synchronized(e2eSamples) {
                        e2eSamples.addLast(e2e)
                        while (e2eSamples.size > 100) e2eSamples.removeFirst()
                        val sorted = e2eSamples.sorted()
                        val p50 = sorted[sorted.size / 2]
                        val p95 = sorted[((sorted.size - 1) * 95) / 100]
                        _diagnostics.value = _diagnostics.value.copy(
                            p50EndToEndMs = p50,
                            p95EndToEndMs = p95
                        )
                    }
                    Log.i(
                        "PhoneScannerPerf",
                        "PERF_E2E mode=${completed.outputMode.name} status=${completed.outputStatus.name} " +
                            "t0_to_t2=${completed.t2DecodedMs - completed.t0CaptureMs}ms " +
                            "t0_to_t4=${e2e}ms"
                    )
                }
                _lastScanEvent.value = completed
                onEventRouted(completed)
                viewModelScope.launch(Dispatchers.IO) {
                    val saveRes = historyRepo.saveEvent(completed)
                    if (saveRes.isFailure) {
                        _uiNotice.value = "ERR_DB_WRITE"
                    }
                }
            }
        }
    }

    fun copyManual(text: String): Boolean = clipboardService.copyVerbatim(text).isSuccess

    fun exitBleFaultMode() {
        viewModelScope.launch(Dispatchers.IO) { bleServer.exitDegradedFaultMode() }
    }

    fun confirmMigrateOutboxToConnectedPeer() {
        viewModelScope.launch(Dispatchers.IO) { bleServer.confirmMigrateOutboxToConnectedPeer() }
    }

    fun deleteHistoryItem(eventId: String) {
        viewModelScope.launch(Dispatchers.IO) { historyRepo.deleteEvent(eventId) }
    }

    fun clearHistory() {
        viewModelScope.launch(Dispatchers.IO) { historyRepo.clearAll() }
    }

    fun exportCsv(onDone: (Result<File>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = historyRepo.exportCsv()
            onDone(res)
        }
    }

    fun registerHidWithKeepAlive(): Boolean {
        try {
            HidKeepAliveService.start(getApplication())
        } catch (_: Throwable) {
        }
        return hidController.initAndRegister()
    }

    fun connectHidHostWithKeepAlive(device: BluetoothDevice): Boolean {
        try {
            HidKeepAliveService.start(getApplication())
        } catch (_: Throwable) {
        }
        return hidController.connectHost(device)
    }

    fun unregisterHidAndStopKeepAlive() {
        hidController.unregisterHidApp()
        HidKeepAliveService.stop(getApplication())
    }

    fun getBondedBluetoothDevices(): List<BluetoothDevice> = hidController.getBondedDevices()

    fun setBleDeviceAuthorized(address: String, authorized: Boolean) {
        val norm = address.trim().uppercase()
        if (norm.isEmpty()) return
        settingsRepo.update { cur ->
            val next = if (authorized) cur.authorizedBleAddresses + norm else cur.authorizedBleAddresses - norm
            cur.copy(authorizedBleAddresses = next)
        }
        if (!authorized) {
            bleServer.revokeDeviceAuthorization(norm)
        }
    }

    fun refreshDiagnosticsSnapshot() {
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)
        val pssMb = memInfo.totalPss / 1024.0
        _diagnostics.value = _diagnostics.value.copy(
            thermalStatusLabel = thermalMonitor.statusLabel(),
            batteryTempC = thermalMonitor.readBatteryTempC(),
            throttleIntervalMs = thermalMonitor.throttleIntervalMs,
            pssMb = pssMb
        )
    }

    fun exportDiagnosticsReport(onDone: (Result<File>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            refreshDiagnosticsSnapshot()
            val d = _diagnostics.value
            val t = transportState.value
            val s = settings.value
            val res = runCatching {
                val ctx = getApplication<Application>()
                val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "diagnostics").apply { mkdirs() }
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val file = File(dir, "phone_scanner_diag_$ts.txt")
                file.writeText(
                    buildString {
                        appendLine("=== Phone Scanner Diagnostics ===")
                        appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                        appendLine("PerfMode: ${s.performanceMode.name} | OutputMode: ${s.outputMode.name} | DedupMs: ${s.dedupWindowMs}")
                        appendLine("AnalysisFPS: ${String.format("%.1f", d.analysisFps)} | LastFrameMs: ${d.lastFrameMs}")
                        appendLine("Decode T0->T2: P50=${d.p50DecodeMs}ms P95=${d.p95DecodeMs}ms")
                        appendLine("EndToEnd T0->T4: P50=${d.p50EndToEndMs}ms P95=${d.p95EndToEndMs}ms")
                        appendLine("Thermal: ${d.thermalStatusLabel} (${d.batteryTempC}C) | ThrottleMs: ${d.throttleIntervalMs} | PSS: ${String.format("%.1f", d.pssMb)}MB")
                        appendLine("BLE: adv=${t.bleAdvertising} conn=${t.gattConnected} hello=${t.gattHandshakeComplete} mtu=${t.gattMtu} pending=${t.gattPendingQueue} acked=${t.gattAckedCount}")
                        appendLine("HID: reg=${t.hidRegistered} conn=${t.hidConnected} host=${t.hidHostName}")
                    },
                    Charsets.UTF_8
                )
                file
            }
            onDone(res)
        }
    }

    fun triggerBleStressRegression(count: Int = 1000) {
        if (!BuildConfig.DEBUG) return
        val safeCount = count.coerceIn(1, MAX_DEBUG_REGRESSION_COUNT)
        viewModelScope.launch(Dispatchers.IO) {
            bleServer.start()
            bleServer.enqueueStressTest(safeCount)
        }
    }

    fun runDebugHidTest(hostAddr: String?, text: String?) {
        if (!BuildConfig.DEBUG) return
        viewModelScope.launch(Dispatchers.IO) {
            registerHidWithKeepAlive()
            // Wait up to 4s for HID app registration
            var waited = 0
            while (!hidController.state.value.appRegistered && waited < 4000) {
                kotlinx.coroutines.delay(150)
                waited += 150
            }
            if (!hostAddr.isNullOrBlank() && hidController.state.value.connectedHostAddress == null) {
                val target = hidController.getBondedDevices().firstOrNull {
                    it.address.equals(hostAddr, ignoreCase = true)
                }
                if (target != null) {
                    hidController.connectHost(target)
                    var cWait = 0
                    while (hidController.state.value.connectedHostAddress == null && cWait < 6000) {
                        kotlinx.coroutines.delay(200)
                        cWait += 200
                    }
                }
            }
            if (!text.isNullOrEmpty() && hidController.state.value.connectedHostAddress != null) {
                kotlinx.coroutines.delay(600)
                val res = hidController.submitText(text, settings.value.autoEnterMode)
                Log.i("PhoneScannerHID", "DEBUG_HID_TEST submitText='$text' res=$res")
            } else {
                Log.w("PhoneScannerHID", "DEBUG_HID_TEST skipped: reg=${hidController.state.value.appRegistered} conn=${hidController.state.value.connectedHostAddress}")
            }
        }
    }

    companion object {
        const val MAX_DEBUG_REGRESSION_COUNT = 2000
    }

    fun clearUiNotice() {
        _uiNotice.value = null
    }

    override fun onCleared() {
        super.onCleared()
        thermalMonitor.stop()
        router.shutdown()
        hidController.release()
        HidKeepAliveService.stop(getApplication())
        bleServer.release()
    }
}
