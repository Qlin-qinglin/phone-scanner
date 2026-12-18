package io.phonescanner.app.feature.settings

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import io.phonescanner.app.PhoneScannerViewModel
import io.phonescanner.app.R
import io.phonescanner.app.ui.localizedLabel
import io.phonescanner.core.model.AutoEnterMode
import io.phonescanner.core.model.BarcodeSymbology
import io.phonescanner.core.model.LanguagePreference
import io.phonescanner.core.model.OutputMode
import io.phonescanner.core.model.PerformanceMode
import io.phonescanner.core.model.ScanTriggerMode
import io.phonescanner.core.model.ThemePreference
import io.phonescanner.core.model.TransportPriority
import io.phonescanner.core.model.TriggerButtonSide

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(vm: PhoneScannerViewModel) {
    val context = LocalContext.current
    val s by vm.settings.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Section 1: Smart Output Routing
        Text(stringResource(R.string.settings_section_routing), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.settings_output_mode), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutputMode.values().forEach { mode ->
                FilterChip(
                    selected = s.outputMode == mode,
                    onClick = { vm.updateSettings { it.copy(outputMode = mode) } },
                    label = { Text(mode.localizedLabel(context)) }
                )
            }
        }

        Text(stringResource(R.string.settings_priority), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TransportPriority.values().forEach { prio ->
                FilterChip(
                    selected = s.transportPriority == prio,
                    onClick = { vm.updateSettings { it.copy(transportPriority = prio) } },
                    label = { Text(prio.localizedLabel(context)) }
                )
            }
        }

        SettingSwitchRow(
            label = stringResource(R.string.settings_auto_clip),
            checked = s.autoClipboardWhenDisconnected,
            onCheckedChange = { v -> vm.updateSettings { it.copy(autoClipboardWhenDisconnected = v) } }
        )

        Text(stringResource(R.string.settings_auto_enter), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                AutoEnterMode.OFF to R.string.auto_enter_off,
                AutoEnterMode.SMART to R.string.auto_enter_smart,
                AutoEnterMode.ALWAYS to R.string.auto_enter_always
            ).forEach { (mode, resId) ->
                FilterChip(
                    selected = s.autoEnterMode == mode,
                    onClick = { vm.updateSettings { it.copy(autoEnterMode = mode) } },
                    label = { Text(stringResource(resId)) }
                )
            }
        }
        Text(
            text = stringResource(R.string.settings_auto_enter_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        HorizontalDivider()

        // Section 2: Scanner & Deduplication
        Text(stringResource(R.string.settings_section_scan), style = MaterialTheme.typography.titleMedium)

        Text(stringResource(R.string.settings_trigger_mode), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                ScanTriggerMode.HOLD_TO_SCAN to R.string.trigger_mode_hold,
                ScanTriggerMode.TAP_TO_SCAN to R.string.trigger_mode_tap,
                ScanTriggerMode.CONTINUOUS to R.string.trigger_mode_continuous
            ).forEach { (mode, resId) ->
                FilterChip(
                    selected = s.scanTriggerMode == mode,
                    onClick = { vm.updateSettings { it.copy(scanTriggerMode = mode) } },
                    label = { Text(stringResource(resId)) }
                )
            }
        }

        if (s.scanTriggerMode != ScanTriggerMode.CONTINUOUS) {
            Text(stringResource(R.string.settings_trigger_side), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = s.triggerButtonSide == TriggerButtonSide.RIGHT,
                    onClick = { vm.updateSettings { it.copy(triggerButtonSide = TriggerButtonSide.RIGHT) } },
                    label = { Text(stringResource(R.string.trigger_side_right)) }
                )
                FilterChip(
                    selected = s.triggerButtonSide == TriggerButtonSide.LEFT,
                    onClick = { vm.updateSettings { it.copy(triggerButtonSide = TriggerButtonSide.LEFT) } },
                    label = { Text(stringResource(R.string.trigger_side_left)) }
                )
            }
        }

        Text(stringResource(R.string.settings_perf_mode), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = s.performanceMode == PerformanceMode.FAST_720P,
                onClick = { vm.updateSettings { it.copy(performanceMode = PerformanceMode.FAST_720P) } },
                label = { Text(stringResource(R.string.scan_mode_fast)) }
            )
            FilterChip(
                selected = s.performanceMode == PerformanceMode.ENHANCED_1080P,
                onClick = { vm.updateSettings { it.copy(performanceMode = PerformanceMode.ENHANCED_1080P) } },
                label = { Text(stringResource(R.string.scan_mode_enhanced)) }
            )
        }

        Text(stringResource(R.string.settings_dedup_window), style = MaterialTheme.typography.labelLarge)
        val dedupOptions = listOf(0L, 500L, 1000L, 1500L, 3000L, 5000L)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            dedupOptions.forEach { ms ->
                val label = if (ms == 0L) stringResource(R.string.settings_dedup_off) else "${ms / 1000.0}s"
                FilterChip(
                    selected = s.dedupWindowMs == ms,
                    onClick = { vm.updateSettings { it.copy(dedupWindowMs = ms) } },
                    label = { Text(label) }
                )
            }
        }

        Text(stringResource(R.string.settings_formats), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BarcodeSymbology.ALL_SELECTABLE.forEach { fmt ->
                val selected = fmt in s.enabledFormats
                FilterChip(
                    selected = selected,
                    onClick = {
                        vm.updateSettings { cur ->
                            val next = if (selected && cur.enabledFormats.size > 1) {
                                cur.enabledFormats - fmt
                            } else {
                                cur.enabledFormats + fmt
                            }
                            cur.copy(enabledFormats = next)
                        }
                    },
                    label = { Text(fmt.wireName) }
                )
            }
        }

        HorizontalDivider()

        // Section 3: Feedback & Display
        Text(stringResource(R.string.settings_section_behavior), style = MaterialTheme.typography.titleMedium)
        SettingSwitchRow(
            label = stringResource(R.string.settings_torch_default),
            checked = s.torchDefaultOn,
            onCheckedChange = { v -> vm.updateSettings { it.copy(torchDefaultOn = v) } }
        )
        SettingSwitchRow(
            label = stringResource(R.string.settings_keep_screen_on),
            checked = s.keepScreenOn,
            onCheckedChange = { v -> vm.updateSettings { it.copy(keepScreenOn = v) } }
        )
        SettingSwitchRow(
            label = stringResource(R.string.settings_vibrate),
            checked = s.vibrateOnOutput,
            onCheckedChange = { v -> vm.updateSettings { it.copy(vibrateOnOutput = v) } }
        )
        SettingSwitchRow(
            label = stringResource(R.string.settings_sound),
            checked = s.soundOnOutput,
            onCheckedChange = { v -> vm.updateSettings { it.copy(soundOnOutput = v) } }
        )

        HorizontalDivider()

        // Section 4: Language & Theme
        Text(stringResource(R.string.settings_section_appearance), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.settings_language), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                LanguagePreference.SYSTEM to R.string.lang_system,
                LanguagePreference.ZH_CN to R.string.lang_zh,
                LanguagePreference.EN to R.string.lang_en
            ).forEach { (pref, resId) ->
                FilterChip(
                    selected = s.language == pref,
                    onClick = {
                        vm.updateSettings { it.copy(language = pref) }
                        val locales = if (pref.languageTag.isEmpty()) {
                            LocaleListCompat.getEmptyLocaleList()
                        } else {
                            LocaleListCompat.forLanguageTags(pref.languageTag)
                        }
                        AppCompatDelegate.setApplicationLocales(locales)
                    },
                    label = { Text(stringResource(resId)) }
                )
            }
        }

        Text(stringResource(R.string.settings_theme), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                ThemePreference.SYSTEM to R.string.theme_system,
                ThemePreference.DARK to R.string.theme_dark,
                ThemePreference.LIGHT to R.string.theme_light
            ).forEach { (pref, resId) ->
                FilterChip(
                    selected = s.theme == pref,
                    onClick = { vm.updateSettings { it.copy(theme = pref) } },
                    label = { Text(stringResource(resId)) }
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SettingSwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
