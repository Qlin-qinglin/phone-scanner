package io.phonescanner.app.feature.devices

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.phonescanner.app.PhoneScannerViewModel
import io.phonescanner.app.R

@SuppressLint("MissingPermission")
@Composable
fun DevicesScreen(vm: PhoneScannerViewModel) {
    val context = LocalContext.current
    val ble by vm.bleServer.state.collectAsState()
    val hid by vm.hidController.state.collectAsState()
    val settings by vm.settings.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }
    val bonded = remember(refreshTick, hid.appRegistered) { vm.getBondedBluetoothDevices() }

    val btPerms = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            arrayOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
        }
    }
    var pendingActionAfterPerm by remember { androidx.compose.runtime.mutableStateOf<(() -> Unit)?>(null) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        refreshTick++
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            results[Manifest.permission.BLUETOOTH_CONNECT] == true ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val next = pendingActionAfterPerm
        pendingActionAfterPerm = null
        if (granted && next != null) {
            next()
        }
    }

    fun runWithBtPermission(action: () -> Unit) {
        val hasBt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        if (hasBt) {
            action()
        } else {
            pendingActionAfterPerm = action
            permLauncher.launch(btPerms)
        }
    }

    val yesStr = stringResource(R.string.yes_str)
    val noStr = stringResource(R.string.no_str)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            onClick = { permLauncher.launch(btPerms) }
        ) {
            Text(stringResource(R.string.devices_bt_perm_btn))
        }

        // BLE GATT Server Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.devices_ble_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(
                        R.string.devices_ble_status,
                        if (ble.advertising) yesStr else noStr,
                        if (ble.handshakeComplete) yesStr else noStr,
                        ble.negotiatedMtu
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(
                        R.string.devices_ble_counts,
                        ble.clientName ?: ble.connectedAddress ?: "-",
                        ble.pendingQueue,
                        ble.ackedCount
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                val isEnglish = context.resources.configuration.locales[0]?.language == "en"
                Text(
                    text = if (isEnglish) {
                        "Link: ${ble.linkState}" + if (ble.degradedQueueOnly) " | Mode: QUEUE_ONLY (No Clipboard)" else ""
                    } else {
                        "链路状态：${ble.linkState}" + if (ble.degradedQueueOnly) " | 降级策略：仅本地排队（不复制剪贴板）" else ""
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ble.degradedQueueOnly) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
                val faultBanner = if (isEnglish) ble.userFaultBannerEn else ble.userFaultBanner
                if (faultBanner != null) {
                    Text(
                        text = faultBanner,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ble.linkState == "RECOVERED") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                }
                if (ble.degradedQueueOnly) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { vm.exitBleFaultMode() }
                    ) {
                        Text(
                            if (isEnglish) "Exit Fault Wait (Keep Pending Queue)"
                            else "退出故障等待（保留待发队列）"
                        )
                    }
                }
                val frozenPeer = ble.outboxFrozenForPeer
                if (frozenPeer != null && ble.connectedAddress != null) {
                    val isLegacy = frozenPeer == io.phonescanner.transport.ble.SbpGattServer.UNKNOWN_LEGACY_PEER
                    val targetLabel = ble.clientName?.let { "$it (${ble.connectedAddress})" } ?: ble.connectedAddress!!
                    val count = ble.outboxFrozenCount.coerceAtLeast(ble.pendingQueue)
                    Text(
                        text = if (isEnglish) {
                            if (isLegacy) {
                                "$count legacy/unassigned pending scan(s) have no bound target PC and are frozen for safety. Confirm to send them to $targetLabel."
                            } else {
                                "$count pending scan(s) belong to $frozenPeer and are frozen for safety. Confirm to migrate & send to $targetLabel."
                            }
                        } else {
                            if (isLegacy) {
                                "共有 $count 条旧版/未绑定目标电脑的积压扫码记录，已冻结等待确认。请核对目标电脑「$targetLabel」后再确认发送："
                            } else {
                                "共有 $count 条待发扫码记录归属旧设备 $frozenPeer，已冻结防串发。如需迁移至当前电脑「$targetLabel」，请手动确认："
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    FilledTonalButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { vm.confirmMigrateOutboxToConnectedPeer() }
                    ) {
                        Text(
                            if (isEnglish) "Confirm Send $count Pending Scan(s) to $targetLabel"
                            else "确认将 $count 条积压记录发送至 $targetLabel"
                        )
                    }
                }
                if (ble.faultHistory.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (isEnglish) "BLE Fault Diagnostics (Recent)" else "BLE 故障诊断记录（近期）",
                        style = MaterialTheme.typography.labelLarge
                    )
                    ble.faultHistory.take(5).forEach { inc ->
                        val hciPart = inc.hciStatus?.let { " HCI=0x${it.toString(16).uppercase()}" } ?: ""
                        val syncPart = if (inc.syncedToPeer) {
                            if (isEnglish) "Synced" else "已同步"
                        } else {
                            if (isEnglish) "Pending" else "待同步"
                        }
                        Text(
                            text = "${inc.faultCode.name} [${inc.confirmationLevel.name}] (${inc.faultSource})$hciPart · $syncPart",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(modifier = Modifier.weight(1f), onClick = {
                        runWithBtPermission { vm.bleServer.start() }
                    }) {
                        Text(stringResource(R.string.devices_ble_start))
                    }
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = { vm.bleServer.stop() }) {
                        Text(stringResource(R.string.devices_ble_stop))
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.devices_ble_allowlist_title), style = MaterialTheme.typography.labelLarge)
                if (bonded.isEmpty()) {
                    Text(stringResource(R.string.devices_bonded_empty), style = MaterialTheme.typography.bodySmall)
                } else {
                    bonded.forEach { dev ->
                        val addr = dev.address.uppercase()
                        val isAuth = addr in settings.authorizedBleAddresses
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${dev.name ?: "Unknown"} ($addr)",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall
                            )
                            if (isAuth) {
                                OutlinedButton(onClick = { vm.setBleDeviceAuthorized(addr, false) }) {
                                    Text(stringResource(R.string.devices_ble_revoke))
                                }
                            } else {
                                FilledTonalButton(onClick = { vm.setBleDeviceAuthorized(addr, true) }) {
                                    Text(stringResource(R.string.devices_ble_authorize))
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bluetooth HID Keyboard Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.devices_hid_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(
                        R.string.devices_hid_status,
                        if (hid.appRegistered) yesStr else noStr,
                        hid.connectedHostName ?: hid.connectedHostAddress ?: "-"
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(R.string.devices_hid_counts, hid.apiReportsSubmitted, hid.apiReportsFailed),
                    style = MaterialTheme.typography.bodySmall
                )
                if (hid.lastMessage.isNotBlank()) {
                    Text(
                        stringResource(R.string.devices_hid_last_msg, hid.lastMessage),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                val pluggedAddr = hid.pluggedHostAddress
                if (pluggedAddr != null && pluggedAddr != hid.connectedHostAddress) {
                    Text(
                        stringResource(
                            R.string.devices_hid_plugged_note,
                            hid.pluggedHostName ?: pluggedAddr
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(modifier = Modifier.weight(1f), onClick = {
                        runWithBtPermission {
                            vm.registerHidWithKeepAlive()
                            refreshTick++
                        }
                    }) {
                        Text(stringResource(R.string.devices_hid_register))
                    }
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = { vm.unregisterHidAndStopKeepAlive() }) {
                        Text(stringResource(R.string.devices_hid_unregister))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(modifier = Modifier.weight(1f), onClick = {
                        runWithBtPermission {
                            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                                putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                            }
                            context.startActivity(intent)
                        }
                    }) {
                        Text(stringResource(R.string.devices_hid_discoverable))
                    }
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = { vm.hidController.disconnectHost() }) {
                        Text(stringResource(R.string.devices_hid_disconnect))
                    }
                }

                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.devices_bonded_title), style = MaterialTheme.typography.labelLarge)
                if (bonded.isEmpty()) {
                    Text(stringResource(R.string.devices_bonded_empty), style = MaterialTheme.typography.bodySmall)
                } else {
                    bonded.forEach { dev ->
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                runWithBtPermission {
                                    vm.connectHidHostWithKeepAlive(dev)
                                }
                            }
                        ) {
                            Text("${dev.name ?: "Unknown"} (${dev.address})")
                        }
                    }
                }
            }
        }
    }
}
