package io.phonescanner.app.feature.diagnostics

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.phonescanner.app.BuildConfig
import io.phonescanner.app.PhoneScannerViewModel
import io.phonescanner.app.R

@Composable
fun DiagnosticsScreen(vm: PhoneScannerViewModel) {
    val context = LocalContext.current
    val diag by vm.diagnostics.collectAsState()
    val transport by vm.transportState.collectAsState()

    LaunchedEffect(Unit) {
        vm.refreshDiagnosticsSnapshot()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(stringResource(R.string.diag_title), style = MaterialTheme.typography.titleLarge)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(
                        R.string.diag_camera_metrics,
                        diag.analysisFps,
                        diag.lastFrameMs,
                        diag.p50DecodeMs,
                        diag.p95DecodeMs,
                        diag.p50EndToEndMs,
                        diag.p95EndToEndMs
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(
                        R.string.diag_thermal_metrics,
                        diag.thermalStatusLabel,
                        diag.batteryTempC,
                        diag.throttleIntervalMs,
                        diag.pssMb
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val yesStr = stringResource(R.string.yes_str)
                val noStr = stringResource(R.string.no_str)
                Text(
                    stringResource(
                        R.string.devices_ble_status,
                        if (transport.bleAdvertising) yesStr else noStr,
                        if (transport.gattHandshakeComplete) yesStr else noStr,
                        transport.gattMtu
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(
                        R.string.devices_ble_counts,
                        transport.gattDeviceName ?: "-",
                        transport.gattPendingQueue,
                        transport.gattAckedCount
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(
                        R.string.devices_hid_status,
                        if (transport.hidRegistered) yesStr else noStr,
                        transport.hidHostName ?: "-"
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        Button(modifier = Modifier.fillMaxWidth(), onClick = { vm.refreshDiagnosticsSnapshot() }) {
            Text(stringResource(R.string.diag_refresh))
        }

        FilledTonalButton(modifier = Modifier.fillMaxWidth(), onClick = {
            vm.exportDiagnosticsReport { res ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    res.onSuccess { f ->
                        Toast.makeText(context, context.getString(R.string.diag_exported_toast, f.name), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }) {
            Text(stringResource(R.string.diag_export))
        }

        if (BuildConfig.DEBUG) {
            OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                vm.triggerBleStressRegression(1000)
                Toast.makeText(context, context.getString(R.string.diag_ble_started_toast), Toast.LENGTH_SHORT).show()
            }) {
                Text(stringResource(R.string.diag_ble_1000))
            }
        }

        Text(
            stringResource(R.string.diag_version_info, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
            style = MaterialTheme.typography.labelSmall
        )
    }
}
