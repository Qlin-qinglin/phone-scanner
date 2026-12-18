package io.phonescanner.app.feature.history

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.phonescanner.app.PhoneScannerViewModel
import io.phonescanner.app.R
import io.phonescanner.app.ui.localizedErrorExplanation
import io.phonescanner.app.ui.localizedLabel
import io.phonescanner.core.storage.OutboxProtection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(vm: PhoneScannerViewModel) {
    val context = LocalContext.current
    val query by vm.searchQuery.collectAsState()
    val items by vm.history.collectAsState()
    var showClearDialog by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { vm.updateSearchQuery(it) },
            placeholder = { Text(stringResource(R.string.history_search_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    vm.exportCsv { res ->
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            res.onSuccess { f ->
                                Toast.makeText(context, context.getString(R.string.history_exported_toast, f.name), Toast.LENGTH_LONG).show()
                            }.onFailure { err ->
                                Toast.makeText(context, err.message ?: "Export failed", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            ) {
                Text(stringResource(R.string.history_export_csv))
            }
            OutlinedButton(
                modifier = Modifier.weight(1f),
                onClick = { showClearDialog = true }
            ) {
                Text(stringResource(R.string.history_clear_all))
            }
        }
        Spacer(Modifier.height(10.dp))

        if (items.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.history_empty), style = MaterialTheme.typography.bodyLarge)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(items, key = { it.eventId }) { ev ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    "${ev.symbology.wireName} • ${ev.outputStatus.localizedLabel(context)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    fmt.format(Date(ev.capturedAtMs)),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(ev.rawText, style = MaterialTheme.typography.bodyMedium)
                            if (ev.errorCode != null) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    localizedErrorExplanation(context, ev.errorCode),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = {
                                    if (vm.copyManual(ev.rawText)) {
                                        Toast.makeText(context, context.getString(R.string.history_copied_toast), Toast.LENGTH_SHORT).show()
                                    }
                                }) {
                                    Text(stringResource(R.string.btn_copy))
                                }
                                if (!OutboxProtection.isProtectedUnackedBleEvent(ev)) {
                                    TextButton(onClick = { vm.deleteHistoryItem(ev.eventId) }) {
                                        Text(stringResource(R.string.btn_delete))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text(stringResource(R.string.history_clear_confirm_title)) },
            text = { Text(stringResource(R.string.history_clear_confirm_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.clearHistory()
                    showClearDialog = false
                }) { Text(stringResource(R.string.btn_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text(stringResource(R.string.btn_cancel)) }
            }
        )
    }
}
