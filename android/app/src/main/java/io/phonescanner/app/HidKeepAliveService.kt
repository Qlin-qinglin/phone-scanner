package io.phonescanner.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Lightweight on-demand ForegroundService (connectedDevice) that runs ONLY while Bluetooth HID
 * Keyboard is explicitly registered by the user.
 *
 * Root cause on Android 14 / MIUI 14:
 * AOSP HidDeviceService automatically unregisters any BluetoothHidDevice app as soon as its UID
 * drops below IMPORTANCE_FOREGROUND_SERVICE (including when the system "Allow Discoverable" or
 * Bluetooth pairing confirmation dialog takes focus, or when switching apps).
 */
class HidKeepAliveService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!hasConnectedDevicePermission(this)) {
            Log.w(TAG, "Skipping HidKeepAliveService: missing BLUETOOTH_CONNECT/ADVERTISE/SCAN permission")
            stopSelf()
            return START_NOT_STICKY
        }

        val channelId = "phone_scanner_hid_active"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    getString(R.string.devices_hid_title),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }

        val notification = Notification.Builder(this, channelId)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.devices_hid_title))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()

        return try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
            START_STICKY
        } catch (se: SecurityException) {
            Log.e(TAG, "Failed to start connectedDevice FGS: ${se.message}")
            stopSelf()
            START_NOT_STICKY
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected error starting HidKeepAliveService: ${t.message}")
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "HidKeepAliveService"
        private const val NOTIF_ID = 2001
        private const val ACTION_START = "io.phonescanner.app.HID_KEEP_ALIVE_START"
        private const val ACTION_STOP = "io.phonescanner.app.HID_KEEP_ALIVE_STOP"

        fun hasConnectedDevicePermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        }

        fun start(context: Context): Boolean {
            if (!hasConnectedDevicePermission(context)) {
                Log.w(TAG, "Not starting HidKeepAliveService: Bluetooth runtime permission not granted")
                return false
            }
            val intent = Intent(context, HidKeepAliveService::class.java).apply {
                action = ACTION_START
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (t: Throwable) {
                Log.e(TAG, "startForegroundService failed: ${t.message}")
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, HidKeepAliveService::class.java))
        }
    }
}
