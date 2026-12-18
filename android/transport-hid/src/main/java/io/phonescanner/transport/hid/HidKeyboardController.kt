package io.phonescanner.transport.hid

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.util.Log
import io.phonescanner.core.model.AutoEnterMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

@SuppressLint("MissingPermission")
class HidKeyboardController(private val context: Context) {

    data class HidSnapshot(
        val proxyReady: Boolean = false,
        val appRegistered: Boolean = false,
        val connectedHostName: String? = null,
        val connectedHostAddress: String? = null,
        val pluggedHostName: String? = null,
        val pluggedHostAddress: String? = null,
        val queueDepth: Int = 0,
        val apiReportsSubmitted: Int = 0,
        val apiReportsFailed: Int = 0,
        val lastMessage: String = ""
    )

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    val bluetoothAdapter: BluetoothAdapter? get() = btManager.adapter

    private val _state = MutableStateFlow(HidSnapshot())
    val state: StateFlow<HidSnapshot> = _state.asStateFlow()

    private var hidDevice: BluetoothHidDevice? = null
    @Volatile private var connectedHost: BluetoothDevice? = null
    @Volatile private var pluggedHost: BluetoothDevice? = null
    @Volatile private var pendingConnectHost: BluetoothDevice? = null
    @Volatile private var appRegistered: Boolean = false

    private val callbackExecutor = Executors.newSingleThreadExecutor()
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val queueLock = Any()
    private val pendingQueue = LinkedBlockingQueue<HidKeyMap.KeyStroke>()
    private val submittedCount = AtomicInteger(0)
    private val failedCount = AtomicInteger(0)
    @Volatile private var running = true

    init {
        startSenderLoop()
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hidDevice = proxy as BluetoothHidDevice
                publish("HID Proxy connected")
                registerHidApp()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hidDevice = null
                appRegistered = false
                connectedHost = null
                publish("HID Proxy disconnected")
            }
        }
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            appRegistered = registered
            pluggedHost = if (registered) pluggedDevice else null
            Log.i(TAG, "onAppStatusChanged registered=$registered plugged=${pluggedDevice?.address}")
            publish(if (registered) "HID registered" else "HID unregistered")
            val pending = pendingConnectHost
            if (registered && pending != null) {
                pendingConnectHost = null
                connectHost(pending)
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            Log.i(TAG, "onConnectionStateChanged device=${device?.address} state=$state")
            if (state == BluetoothProfile.STATE_CONNECTED) {
                connectedHost = device
                publish("HID connected: ${device?.name ?: device?.address}")
            } else if (state == BluetoothProfile.STATE_DISCONNECTED && device?.address == connectedHost?.address) {
                connectedHost = null
                publish("HID disconnected")
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            Log.i(TAG, "onGetReport device=${device?.address} type=$type id=$id buf=$bufferSize")
            if (device != null && type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                val ok = hidDevice?.replyReport(device, type, id, HidKeyboardDescriptor.RELEASE_REPORT) ?: false
                Log.i(TAG, "replyReport ok=$ok")
            } else if (device != null) {
                hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
            }
        }

        override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
            Log.i(TAG, "onSetReport device=${device?.address} type=$type id=$id len=${data?.size ?: 0}")
            if (device != null) {
                hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
            }
        }

        override fun onSetProtocol(device: BluetoothDevice?, protocol: Byte) {
            Log.i(TAG, "onSetProtocol device=${device?.address} protocol=$protocol")
        }

        override fun onInterruptData(device: BluetoothDevice?, reportId: Byte, data: ByteArray?) {
            Log.i(TAG, "onInterruptData device=${device?.address} reportId=$reportId len=${data?.size ?: 0}")
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice?) {
            Log.i(TAG, "onVirtualCableUnplug device=${device?.address}")
            if (device?.address == connectedHost?.address) {
                connectedHost = null
                publish("HID virtual cable unplugged")
            }
        }
    }

    fun initAndRegister(): Boolean {
        val adapter = bluetoothAdapter ?: run {
            publish("Bluetooth unavailable")
            return false
        }
        return try {
            if (hidDevice != null) {
                registerHidApp()
            } else {
                adapter.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
            }
        } catch (se: SecurityException) {
            publish("Bluetooth permission missing")
            false
        }
    }

    fun registerHidApp(): Boolean {
        val hid = hidDevice ?: return false
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Phone Scanner",
            "Phone Scanner Wireless Barcode Keyboard",
            "PhoneScanner",
            BluetoothHidDevice.SUBCLASS1_KEYBOARD,
            HidKeyboardDescriptor.KEYBOARD_REPORT_MAP
        )
        var ok = hid.registerApp(sdp, null, null, callbackExecutor, hidCallback)
        if (!ok) {
            hid.unregisterApp()
            ok = hid.registerApp(sdp, null, null, callbackExecutor, hidCallback)
        }
        publish("registerApp=$ok")
        return ok
    }

    fun unregisterHidApp() {
        hidDevice?.unregisterApp()
        appRegistered = false
        connectedHost = null
        publish("HID unregistered")
    }

    fun getBondedDevices(): List<BluetoothDevice> =
        try { bluetoothAdapter?.bondedDevices?.toList() ?: emptyList() } catch (_: SecurityException) { emptyList() }

    fun connectHost(device: BluetoothDevice): Boolean {
        val hid = hidDevice
        if (hid == null || !appRegistered) {
            pendingConnectHost = device
            publish("Registering HID before connecting ${device.name ?: device.address}...")
            initAndRegister()
            return true
        }
        val cur = connectedHost
        if (cur != null && !cur.address.equals(device.address, ignoreCase = true)) {
            Log.i(TAG, "Disconnecting previous HID host ${cur.address} before switching to ${device.address}")
            hid.disconnect(cur)
        }
        val plugged = pluggedHost
        if (plugged != null && !plugged.address.equals(device.address, ignoreCase = true)) {
            Log.i(TAG, "Releasing previous virtual-cable host ${plugged.address} before connecting ${device.address}")
            try {
                hid.disconnect(plugged)
            } catch (_: Throwable) {
            }
        }
        val ok = hid.connect(device)
        publish("connect(${device.name ?: device.address})=$ok")
        return ok
    }

    fun disconnectHost(): Boolean {
        val hid = hidDevice ?: return false
        val host = connectedHost ?: return false
        val ok = hid.disconnect(host)
        publish("disconnect=$ok")
        return ok
    }

    /**
     * Submits text for HID keyboard output using Stage 1.2 AutoEnterMode (OFF / SMART / ALWAYS).
     * - Refuses to emit any keys (including Enter) for empty text.
     * - Refuses to silently drop unsupported Unicode characters or append Enter on failure.
     * - Enqueues all strokes of one scan event atomically under queueLock so events never interleave.
     */
    fun submitText(text: String, autoEnterMode: AutoEnterMode = AutoEnterMode.SMART): Result<Int> {
        if (hidDevice == null || connectedHost == null) {
            return Result.failure(IllegalStateException("HID_NOT_CONNECTED"))
        }
        if (text.isEmpty()) {
            return Result.success(0)
        }
        val encoded = HidKeyMap.encodeWithAutoEnter(text, autoEnterMode)
        if (encoded.hasUnsupported) {
            val sample = encoded.unsupported.take(4).joinToString(",") { it.codePointHex }
            return Result.failure(IllegalArgumentException("HID_UNSUPPORTED_CHARS:$sample"))
        }
        synchronized(queueLock) {
            pendingQueue.addAll(encoded.strokes)
        }
        publish("Queued ${encoded.strokes.size} keys (${autoEnterMode.name})")
        return Result.success(encoded.strokes.size)
    }

    private fun startSenderLoop() {
        sendExecutor.execute {
            while (running) {
                try {
                    val stroke = pendingQueue.take()
                    val hid = hidDevice
                    val host = connectedHost
                    if (hid == null || host == null) {
                        failedCount.incrementAndGet()
                        continue
                    }
                    val pOk = hid.sendReport(host, HidKeyboardDescriptor.REPORT_ID, stroke.toPressReport())
                    Thread.sleep(10)
                    val rOk = hid.sendReport(host, HidKeyboardDescriptor.REPORT_ID, HidKeyboardDescriptor.RELEASE_REPORT)
                    Thread.sleep(10)
                    if (pOk && rOk) submittedCount.incrementAndGet() else failedCount.incrementAndGet()
                    if (pendingQueue.isEmpty()) publish("Submitted=${submittedCount.get()} Failed=${failedCount.get()}")
                } catch (_: InterruptedException) {
                    break
                } catch (t: Throwable) {
                    failedCount.incrementAndGet()
                    Log.e(TAG, "HID send error", t)
                }
            }
        }
    }

    fun release() {
        running = false
        try {
            unregisterHidApp()
            hidDevice?.let { bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
        } catch (_: Throwable) {
        }
        sendExecutor.shutdownNow()
        callbackExecutor.shutdownNow()
    }

    private fun publish(msg: String) {
        Log.i(TAG, msg)
        _state.value = HidSnapshot(
            proxyReady = hidDevice != null,
            appRegistered = appRegistered,
            connectedHostName = connectedHost?.name,
            connectedHostAddress = connectedHost?.address,
            pluggedHostName = pluggedHost?.name,
            pluggedHostAddress = pluggedHost?.address,
            queueDepth = pendingQueue.size,
            apiReportsSubmitted = submittedCount.get(),
            apiReportsFailed = failedCount.get(),
            lastMessage = msg
        )
    }

    companion object {
        private const val TAG = "PhoneScannerHID"
    }
}
