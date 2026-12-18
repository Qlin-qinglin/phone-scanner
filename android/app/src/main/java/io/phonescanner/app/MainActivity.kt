package io.phonescanner.app

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.phonescanner.app.feature.devices.DevicesScreen
import io.phonescanner.app.feature.diagnostics.DiagnosticsScreen
import io.phonescanner.app.feature.history.HistoryScreen
import io.phonescanner.app.feature.scan.ScanScreen
import io.phonescanner.app.feature.settings.SettingsScreen
import io.phonescanner.app.ui.localizedErrorExplanation
import io.phonescanner.core.model.ThemePreference

class MainActivity : AppCompatActivity() {

    private val vm: PhoneScannerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleRegressionIntent(intent)

        setContent {
            val settings by vm.settings.collectAsState()
            val notice by vm.uiNotice.collectAsState()

            LaunchedEffect(settings.keepScreenOn) {
                if (settings.keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            LaunchedEffect(notice) {
                if (notice != null) {
                    Toast.makeText(this@MainActivity, localizedErrorExplanation(this@MainActivity, notice), Toast.LENGTH_LONG).show()
                    vm.clearUiNotice()
                }
            }

            val darkTheme = when (settings.theme) {
                ThemePreference.DARK -> true
                ThemePreference.LIGHT -> false
                ThemePreference.SYSTEM -> isSystemInDarkTheme()
            }

            MaterialTheme(colorScheme = if (darkTheme) darkColorScheme() else lightColorScheme()) {
                var selectedTab by rememberSaveable { mutableIntStateOf(0) }
                val tabs = listOf(
                    Triple(0, R.string.nav_scan, Icons.Filled.QrCodeScanner),
                    Triple(1, R.string.nav_history, Icons.Filled.History),
                    Triple(2, R.string.nav_devices, Icons.Filled.Bluetooth),
                    Triple(3, R.string.nav_settings, Icons.Filled.Settings),
                    Triple(4, R.string.nav_diagnostics, Icons.Filled.Build)
                )

                Scaffold(
                    bottomBar = {
                        NavigationBar {
                            tabs.forEach { (idx, labelRes, icon) ->
                                NavigationBarItem(
                                    selected = selectedTab == idx,
                                    onClick = { selectedTab = idx },
                                    icon = { Icon(icon, contentDescription = stringResource(labelRes)) },
                                    label = { Text(stringResource(labelRes), maxLines = 1) }
                                )
                            }
                        }
                    }
                ) { innerPadding ->
                    Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                        when (selectedTab) {
                            0 -> ScanScreen(vm)
                            1 -> HistoryScreen(vm)
                            2 -> DevicesScreen(vm)
                            3 -> SettingsScreen(vm)
                            4 -> DiagnosticsScreen(vm)
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleRegressionIntent(intent)
    }

    private fun handleRegressionIntent(intent: Intent?) {
        // P0-4: External debug/regression intents are strictly disabled in Release builds.
        if (!shouldAllowDebugIntent(BuildConfig.DEBUG, intent?.action)) return
        when (intent?.action) {
            ACTION_START_BLE -> vm.bleServer.start()
            ACTION_BLE_REGRESSION -> {
                val count = intent.getIntExtra(EXTRA_COUNT, 1000)
                    .coerceIn(1, PhoneScannerViewModel.MAX_DEBUG_REGRESSION_COUNT)
                vm.triggerBleStressRegression(count)
            }
            ACTION_HID_TEST -> {
                val hostAddr = intent.getStringExtra(EXTRA_HOST_ADDR)
                val text = intent.getStringExtra(EXTRA_TEXT)
                vm.runDebugHidTest(hostAddr, text)
            }
        }
    }

    companion object {
        const val ACTION_START_BLE = "io.phonescanner.app.ACTION_START_BLE"
        const val ACTION_BLE_REGRESSION = "io.phonescanner.app.ACTION_BLE_REGRESSION"
        const val ACTION_HID_TEST = "io.phonescanner.app.ACTION_HID_TEST"
        const val EXTRA_COUNT = "count"
        const val EXTRA_HOST_ADDR = "host_addr"
        const val EXTRA_TEXT = "text"

        internal fun shouldAllowDebugIntent(isDebugBuild: Boolean, action: String?): Boolean {
            if (!isDebugBuild) return false
            return action == ACTION_START_BLE || action == ACTION_BLE_REGRESSION || action == ACTION_HID_TEST
        }
    }
}
