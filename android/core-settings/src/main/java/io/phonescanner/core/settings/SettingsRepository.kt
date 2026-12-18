package io.phonescanner.core.settings

import android.content.Context
import io.phonescanner.core.model.AppSettings
import io.phonescanner.core.model.AutoEnterMode
import io.phonescanner.core.model.BarcodeSymbology
import io.phonescanner.core.model.LanguagePreference
import io.phonescanner.core.model.OutputMode
import io.phonescanner.core.model.PerformanceMode
import io.phonescanner.core.model.ScanTriggerMode
import io.phonescanner.core.model.ThemePreference
import io.phonescanner.core.model.TransportPriority
import io.phonescanner.core.model.TriggerButtonSide
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SettingsRepository(context: Context) {
    private val prefs = context.getSharedPreferences("phone_scanner_settings_v1", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        save(next)
        _settings.value = next
    }

    private fun load(): AppSettings {
        val perf = runCatching {
            PerformanceMode.valueOf(prefs.getString("perf_mode", PerformanceMode.FAST_720P.name)!!)
        }.getOrDefault(PerformanceMode.FAST_720P)

        val fmtNames = prefs.getStringSet("enabled_formats", null)
        val formats = if (fmtNames.isNullOrEmpty()) {
            BarcodeSymbology.DEFAULT_FAST
        } else {
            fmtNames.mapNotNull { runCatching { BarcodeSymbology.valueOf(it) }.getOrNull() }
                .filter { it != BarcodeSymbology.UNKNOWN }
                .toSet()
                .ifEmpty { BarcodeSymbology.DEFAULT_FAST }
        }

        val outMode = runCatching {
            OutputMode.valueOf(prefs.getString("output_mode", OutputMode.AUTO.name)!!)
        }.getOrDefault(OutputMode.AUTO)

        val prio = runCatching {
            TransportPriority.valueOf(prefs.getString("priority", TransportPriority.GATT_FIRST.name)!!)
        }.getOrDefault(TransportPriority.GATT_FIRST)

        val theme = runCatching {
            ThemePreference.valueOf(prefs.getString("theme", ThemePreference.SYSTEM.name)!!)
        }.getOrDefault(ThemePreference.SYSTEM)

        val lang = runCatching {
            LanguagePreference.valueOf(prefs.getString("lang", LanguagePreference.SYSTEM.name)!!)
        }.getOrDefault(LanguagePreference.SYSTEM)

        val authAddrs = (prefs.getStringSet("authorized_ble_addresses", emptySet()) ?: emptySet())
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .toSet()

        val triggerMode = runCatching {
            ScanTriggerMode.valueOf(prefs.getString("scan_trigger_mode", ScanTriggerMode.HOLD_TO_SCAN.name)!!)
        }.getOrDefault(ScanTriggerMode.HOLD_TO_SCAN)

        val triggerSide = runCatching {
            TriggerButtonSide.valueOf(prefs.getString("trigger_button_side", TriggerButtonSide.RIGHT.name)!!)
        }.getOrDefault(TriggerButtonSide.RIGHT)

        val autoEnter = runCatching {
            AutoEnterMode.valueOf(prefs.getString("auto_enter_mode", AutoEnterMode.SMART.name)!!)
        }.getOrDefault(AutoEnterMode.SMART)

        return AppSettings(
            performanceMode = perf,
            enabledFormats = formats,
            outputMode = outMode,
            transportPriority = prio,
            autoClipboardWhenDisconnected = prefs.getBoolean("auto_clipboard", true),
            dedupWindowMs = prefs.getLong("dedup_ms", 1500L),
            vibrateOnOutput = prefs.getBoolean("vibrate", true),
            soundOnOutput = prefs.getBoolean("sound", false),
            keepScreenOn = prefs.getBoolean("keep_screen_on", true),
            torchDefaultOn = prefs.getBoolean("torch_default_on", true),
            theme = theme,
            language = lang,
            authorizedBleAddresses = authAddrs,
            scanTriggerMode = triggerMode,
            triggerButtonSide = triggerSide,
            autoEnterMode = autoEnter
        )
    }

    private fun save(s: AppSettings) {
        prefs.edit()
            .putString("perf_mode", s.performanceMode.name)
            .putStringSet("enabled_formats", s.enabledFormats.map { it.name }.toSet())
            .putString("output_mode", s.outputMode.name)
            .putString("priority", s.transportPriority.name)
            .putBoolean("auto_clipboard", s.autoClipboardWhenDisconnected)
            .putLong("dedup_ms", s.dedupWindowMs)
            .putBoolean("vibrate", s.vibrateOnOutput)
            .putBoolean("sound", s.soundOnOutput)
            .putBoolean("keep_screen_on", s.keepScreenOn)
            .putBoolean("torch_default_on", s.torchDefaultOn)
            .putString("theme", s.theme.name)
            .putString("lang", s.language.name)
            .putStringSet("authorized_ble_addresses", s.authorizedBleAddresses.map { it.uppercase() }.toSet())
            .putString("scan_trigger_mode", s.scanTriggerMode.name)
            .putString("trigger_button_side", s.triggerButtonSide.name)
            .putString("auto_enter_mode", s.autoEnterMode.name)
            .apply()
    }
}
