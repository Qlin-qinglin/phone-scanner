package io.phonescanner.core.camera

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log

class ThermalMonitor(private val context: Context) {
    @Volatile
    var currentThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
        private set

    @Volatile
    var throttleIntervalMs: Long = 0L
        private set

    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var listener: PowerManager.OnThermalStatusChangedListener? = null

    fun start(onThermalUpdate: (String, Float, Long) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            currentThermalStatus = powerManager.currentThermalStatus
            updateThrottle(currentThermalStatus)
            val l = PowerManager.OnThermalStatusChangedListener { status ->
                currentThermalStatus = status
                updateThrottle(status)
                val tempC = readBatteryTempC()
                Log.i(TAG, "Thermal status=${statusLabel(status)} temp=${tempC}C throttleMs=$throttleIntervalMs")
                onThermalUpdate(statusLabel(status), tempC, throttleIntervalMs)
            }
            listener = l
            powerManager.addThermalStatusListener(l)
        }
        onThermalUpdate(statusLabel(currentThermalStatus), readBatteryTempC(), throttleIntervalMs)
    }

    fun stop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            listener?.let { powerManager.removeThermalStatusListener(it) }
            listener = null
        }
    }

    fun readBatteryTempC(): Float {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        return tenths / 10.0f
    }

    fun statusLabel(status: Int = currentThermalStatus): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN"
    }

    private fun updateThrottle(status: Int) {
        throttleIntervalMs = when (status) {
            PowerManager.THERMAL_STATUS_NONE,
            PowerManager.THERMAL_STATUS_LIGHT -> 0L
            PowerManager.THERMAL_STATUS_MODERATE -> 60L
            PowerManager.THERMAL_STATUS_SEVERE -> 150L
            else -> 300L
        }
    }

    companion object {
        private const val TAG = "PhoneScannerThermal"
    }
}
