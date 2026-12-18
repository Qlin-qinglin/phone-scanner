//! Restricted, strongly-typed Tauri IPC Commands & Event emitters (Section 3.2 & Section 11).

use crate::core::{
    BleFaultIncident, DeviceRecord, DiscoveredDevice, ForegroundWindowInfo, InputJobStatus,
    InputMode, InputProfile, PairingStatus, SecurityStatus, TextInputBackend,
};
use crate::device::default_device_record;
use crate::input::{
    initial_job_status_for_mode, InputScheduler, PreviewConfirmQueue, PreviewConfirmRequest,
    QueuedInputTask,
};
#[cfg(windows)]
use crate::platform::windows::pairing::{PairingOutcome, WindowsPairingBackend};
use crate::settings::AppSettings;
use crate::storage::{HistoryItemView, HistoryQuery, SqliteStorage, StorageHealth};
use crate::transport::ble::{BleConnectionSnapshot, BleEventObserver, BleManager, ScanPersistOutcome};
use serde::{Deserialize, Serialize};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};
use tauri::{AppHandle, Emitter, State};

pub struct AppState {
    pub storage: Arc<SqliteStorage>,
    pub ble: Arc<BleManager>,
    pub scheduler: Arc<InputScheduler>,
    pub preview_queue: Arc<PreviewConfirmQueue>,
    pub input_backend: Arc<dyn TextInputBackend>,
    #[cfg(windows)]
    pub pairing: Arc<WindowsPairingBackend>,
    pub settings: Arc<Mutex<AppSettings>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiagnosticsSnapshot {
    pub app_version: String,
    pub ble: BleConnectionSnapshot,
    pub storage: StorageHealth,
    pub input_queue_depth: usize,
    pub input_submitted_count: u64,
    pub input_error_count: u64,
    pub foreground: ForegroundWindowInfo,
}

pub struct TauriBleObserver {
    pub app: AppHandle,
    pub storage: Arc<SqliteStorage>,
    pub scheduler: Arc<InputScheduler>,
    pub preview_queue: Arc<PreviewConfirmQueue>,
    pub input_backend: Arc<dyn TextInputBackend>,
    pub settings: Arc<Mutex<AppSettings>>,
}

impl BleEventObserver for TauriBleObserver {
    fn on_snapshot_changed(&self, snap: BleConnectionSnapshot) {
        if let (Some(dev_id), Some(addr)) = (&snap.device_id, &snap.ble_address) {
            let now = now_ms();
            let mut rec = default_device_record(
                dev_id.clone(),
                format!("ble:{}", addr),
                addr.clone(),
                snap.device_name.clone().unwrap_or_else(|| dev_id.clone()),
                now,
            );
            rec.pairing_status = snap.pairing_status;
            rec.security_status = snap.security_status;
            rec.authorization_status = if snap.handshake_complete {
                "AUTHORIZED".into()
            } else {
                "PENDING".into()
            };
            let _ = self.storage.upsert_device(&rec);
        }
        let _ = self.app.emit("ble-status-changed", &snap);
    }

    fn on_fault_incident(&self, incident: BleFaultIncident) -> Result<(), String> {
        self.storage.save_ble_fault_incident(&incident)?;
        let _ = self.app.emit("ble-fault-incident", &incident);
        Ok(())
    }

    fn list_unsynced_fault_incidents(&self) -> Vec<BleFaultIncident> {
        self.storage
            .list_unsynced_fault_incidents()
            .unwrap_or_default()
    }

    fn list_unsynced_fault_incidents_for_device(
        &self,
        device_id: &str,
        limit: usize,
    ) -> Vec<BleFaultIncident> {
        self.storage
            .list_unsynced_fault_incidents_for_device(device_id, limit)
            .unwrap_or_default()
    }

    fn mark_fault_incident_synced(&self, incident_id: &str) {
        let _ = self.storage.mark_ble_fault_synced(incident_id);
    }

    fn mark_fault_incident_synced_for_device(&self, incident_id: &str, device_id: &str) -> bool {
        self.storage
            .mark_ble_fault_synced_for_device(incident_id, device_id)
            .unwrap_or(false)
    }

    fn fault_incident_exists(&self, incident_id: &str) -> bool {
        self.storage
            .fault_incident_exists(incident_id)
            .unwrap_or(false)
    }

    fn on_scan_received(
        &self,
        event_id: String,
        device_id: String,
        sequence: u64,
        captured_at: i64,
        symbology: String,
        raw_text: String,
        raw_bytes: Option<String>,
        append_enter: Option<bool>,
    ) -> ScanPersistOutcome {
        let s = self
            .settings
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default();
        let initial_status =
            initial_job_status_for_mode(s.input_mode, s.input_enabled, s.input_paused);

        let (outcome, maybe_job) = self.storage.persist_scan_and_create_job(
            &event_id,
            &device_id,
            sequence,
            captured_at,
            &symbology,
            &raw_text,
            raw_bytes.as_deref(),
            append_enter,
            s.input_mode,
            initial_status,
        );

        if let (ScanPersistOutcome::Inserted { .. }, Some(job)) = (&outcome, maybe_job) {
            let _ = self.app.emit("scan-received", &event_id);
            let profile = self
                .storage
                .list_profiles()
                .ok()
                .and_then(|list| {
                    list.into_iter()
                        .find(|p| p.profile_id == s.active_profile_id)
                });
            let (ov, bs, bd, nb) = if let Some(p) = profile {
                (
                    p.append_enter_override,
                    p.batch_size as usize,
                    p.batch_delay_ms as u64,
                    p.newline_barrier_ms as u64,
                )
            } else {
                (Default::default(), 2, 8, 20)
            };

            if job.status == InputJobStatus::Pending && s.input_mode == InputMode::AutoType {
                self.scheduler.enqueue(QueuedInputTask {
                    job_id: job.job_id,
                    event_id,
                    raw_text,
                    device_append_enter: append_enter,
                    append_enter_override: ov,
                    batch_size: bs,
                    batch_delay_ms: bd,
                    newline_barrier_ms: nb,
                    expected_hwnd: None,
                    use_clipboard_paste: s.use_clipboard_paste,
                });
            } else if job.status == InputJobStatus::WaitingConfirmation
                && s.input_mode == InputMode::PreviewConfirm
                && !s.input_paused
            {
                let fg = self.input_backend.inspect_foreground();
                self.preview_queue.enqueue(PreviewConfirmRequest {
                    job_id: job.job_id,
                    event_id,
                    symbology,
                    raw_text,
                    device_append_enter: append_enter,
                    append_enter_override: ov,
                    batch_size: bs,
                    batch_delay_ms: bd,
                    newline_barrier_ms: nb,
                    target_hwnd: fg.hwnd,
                    target_title: fg.title,
                    target_process: fg.process_name,
                    language: s.language.clone(),
                    use_clipboard_paste: s.use_clipboard_paste,
                });
            }
        }

        outcome
    }
}

#[tauri::command]
pub fn get_app_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

#[tauri::command]
pub fn get_settings(state: State<'_, AppState>) -> Result<AppSettings, String> {
    state
        .settings
        .lock()
        .map(|g| g.clone())
        .map_err(|_| "settings lock poisoned".to_string())
}

#[tauri::command]
pub fn update_settings(
    app: AppHandle,
    state: State<'_, AppState>,
    new_settings: AppSettings,
) -> Result<AppSettings, String> {
    state.storage.save_settings(&new_settings)?;
    if new_settings.retention_days > 0 {
        let _ = state.storage.prune_expired_history(new_settings.retention_days);
    }
    state.ble.set_auto_reconnect(new_settings.auto_reconnect);
    state.scheduler.set_paused(new_settings.input_paused);
    if let Ok(mut g) = state.settings.lock() {
        *g = new_settings.clone();
    }
    let _ = app.emit("settings-changed", &new_settings);
    Ok(new_settings)
}

#[tauri::command]
pub fn toggle_input_pause(app: AppHandle, state: State<'_, AppState>) -> Result<AppSettings, String> {
    let updated = {
        let mut g = state
            .settings
            .lock()
            .map_err(|_| "settings lock poisoned".to_string())?;
        g.input_paused = !g.input_paused;
        g.clone()
    };
    state.scheduler.set_paused(updated.input_paused);
    state.storage.save_settings(&updated)?;
    let _ = app.emit("settings-changed", &updated);
    Ok(updated)
}

#[tauri::command]
pub async fn scan_ble_devices(
    state: State<'_, AppState>,
    duration_secs: Option<u64>,
) -> Result<Vec<DiscoveredDevice>, String> {
    state.ble.scan_devices(duration_secs.unwrap_or(5)).await
}

#[tauri::command]
pub async fn pair_ble_device(
    app: AppHandle,
    state: State<'_, AppState>,
    ble_address: String,
    device_name: String,
) -> Result<PairingOutcome, String> {
    #[cfg(windows)]
    {
        let pairing = Arc::clone(&state.pairing);
        let addr_for_task = ble_address.clone();
        let name_for_task = device_name.clone();
        let app_clone = app.clone();
        let outcome = tokio::task::spawn_blocking(move || {
            pairing.pair_device_blocking(&addr_for_task, &name_for_task, move |prompt| {
                let _ = app_clone.emit("ble-pairing-prompt", &prompt);
            })
        })
        .await
        .map_err(|e| format!("Pairing task panicked: {e}"))??;

        let now = now_ms();
        let mut rec = default_device_record(
            format!("ble:{}", ble_address),
            format!("ble:{}", ble_address),
            ble_address,
            device_name,
            now,
        );
        rec.pairing_status = if outcome.success {
            PairingStatus::Paired
        } else {
            PairingStatus::Failed
        };
        rec.security_status = if outcome.success {
            SecurityStatus::Unknown
        } else {
            SecurityStatus::AuthRequired
        };
        let _ = state.storage.upsert_device(&rec);
        Ok(outcome)
    }
    #[cfg(not(windows))]
    {
        let _ = (app, state, ble_address, device_name);
        Err("BLE pairing backend is only implemented on Windows in Stage 2.0".into())
    }
}

#[tauri::command]
pub fn respond_ble_pairing(state: State<'_, AppState>, accept: bool) -> Result<(), String> {
    #[cfg(windows)]
    {
        state.pairing.respond_pairing_confirmation(accept)
    }
    #[cfg(not(windows))]
    {
        let _ = (state, accept);
        Err("Not supported on this platform".into())
    }
}

#[tauri::command]
pub async fn connect_ble_device(
    app: AppHandle,
    state: State<'_, AppState>,
    ble_address: Option<String>,
) -> Result<(), String> {
    let auto_reconn = state
        .settings
        .lock()
        .map(|g| g.auto_reconnect)
        .unwrap_or(true);
    let observer = Arc::new(TauriBleObserver {
        app,
        storage: Arc::clone(&state.storage),
        scheduler: Arc::clone(&state.scheduler),
        preview_queue: Arc::clone(&state.preview_queue),
        input_backend: Arc::clone(&state.input_backend),
        settings: Arc::clone(&state.settings),
    });
    state
        .ble
        .start_connection_loop(ble_address, auto_reconn, observer)
        .await;
    Ok(())
}

#[tauri::command]
pub async fn disconnect_ble_device(
    app: AppHandle,
    state: State<'_, AppState>,
) -> Result<(), String> {
    state.ble.request_disconnect().await;
    let _ = app.emit("ble-status-changed", &state.ble.snapshot());
    Ok(())
}

#[tauri::command]
pub fn get_ble_status(state: State<'_, AppState>) -> BleConnectionSnapshot {
    state.ble.snapshot()
}

#[tauri::command]
pub fn list_ble_fault_incidents(
    state: State<'_, AppState>,
    limit: Option<usize>,
) -> Result<Vec<BleFaultIncident>, String> {
    state
        .storage
        .list_ble_fault_incidents(limit.unwrap_or(50))
}

#[tauri::command]
pub fn list_devices(state: State<'_, AppState>) -> Result<Vec<DeviceRecord>, String> {
    state.storage.list_devices()
}

#[tauri::command]
pub fn rename_device(
    state: State<'_, AppState>,
    device_id: String,
    alias: Option<String>,
) -> Result<(), String> {
    state.storage.rename_device(&device_id, alias.as_deref())
}

#[tauri::command]
pub fn delete_device(state: State<'_, AppState>, device_id: String) -> Result<(), String> {
    state.storage.delete_device(&device_id)
}

#[tauri::command]
pub fn query_scan_history(
    state: State<'_, AppState>,
    query: HistoryQuery,
) -> Result<Vec<HistoryItemView>, String> {
    state.storage.query_history(&query)
}

#[tauri::command]
pub fn delete_scan_event(state: State<'_, AppState>, event_id: String) -> Result<bool, String> {
    state.storage.delete_event(&event_id)
}

#[tauri::command]
pub fn clear_scan_history(state: State<'_, AppState>) -> Result<usize, String> {
    state.storage.clear_history()
}

#[tauri::command]
pub fn export_history_csv(state: State<'_, AppState>) -> Result<String, String> {
    state.storage.export_csv()
}

#[tauri::command]
pub fn export_history_json(state: State<'_, AppState>) -> Result<String, String> {
    state.storage.export_json()
}

/// Validates mode, pause state, and atomically claims the job in SQLite before enqueueing (Task D / P1-02).
pub fn validate_and_claim_manual_input(
    storage: &SqliteStorage,
    scheduler: &InputScheduler,
    settings: &AppSettings,
    job_id: &str,
    event_id: &str,
    explicit_retype: bool,
) -> Result<crate::core::ScanEventRecord, String> {
    if settings.input_mode == InputMode::ReceiveOnly {
        return Err("INPUT_DISABLED_IN_RECEIVE_ONLY".to_string());
    }
    if settings.input_paused || scheduler.is_paused() {
        return Err("INPUT_PAUSED".to_string());
    }
    let claimed = if explicit_retype {
        storage.request_explicit_retype(job_id, event_id)?
    } else {
        storage.claim_job_for_confirmation(job_id, event_id)?
    };
    if !claimed {
        return Err("JOB_ALREADY_CLAIMED_OR_MISMATCH".to_string());
    }
    storage
        .get_event_by_id(event_id)?
        .ok_or_else(|| "Scan event not found".to_string())
}

#[tauri::command]
pub fn confirm_and_type_job(
    state: State<'_, AppState>,
    job_id: String,
    event_id: String,
    delay_ms: Option<u64>,
) -> Result<(), String> {
    let s = state
        .settings
        .lock()
        .map(|g| g.clone())
        .unwrap_or_default();
    let ev = validate_and_claim_manual_input(
        &state.storage,
        &state.scheduler,
        &s,
        &job_id,
        &event_id,
        false,
    )?;
    let profile = state
        .storage
        .list_profiles()?
        .into_iter()
        .find(|p| p.profile_id == s.active_profile_id);
    let (ov, bs, bd, nb) = if let Some(p) = profile {
        (
            p.append_enter_override,
            p.batch_size as usize,
            p.batch_delay_ms as u64,
            p.newline_barrier_ms as u64,
        )
    } else {
        (Default::default(), 2, 12, 20)
    };

    let scheduler = Arc::clone(&state.scheduler);
    let wait = delay_ms.unwrap_or(0).min(10_000);
    if wait == 0 {
        scheduler.enqueue(QueuedInputTask {
            job_id,
            event_id: ev.event_id,
            raw_text: ev.raw_text,
            device_append_enter: ev.append_enter,
            append_enter_override: ov,
            batch_size: bs,
            batch_delay_ms: bd,
            newline_barrier_ms: nb,
            expected_hwnd: None,
            use_clipboard_paste: s.use_clipboard_paste,
        });
    } else {
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(wait));
            scheduler.enqueue(QueuedInputTask {
                job_id,
                event_id: ev.event_id,
                raw_text: ev.raw_text,
                device_append_enter: ev.append_enter,
                append_enter_override: ov,
                batch_size: bs,
                batch_delay_ms: bd,
                newline_barrier_ms: nb,
                expected_hwnd: None,
                use_clipboard_paste: s.use_clipboard_paste,
            });
        });
    }
    Ok(())
}

#[tauri::command]
pub fn retype_scan_event(
    state: State<'_, AppState>,
    job_id: String,
    event_id: String,
    delay_ms: Option<u64>,
) -> Result<(), String> {
    let s = state
        .settings
        .lock()
        .map(|g| g.clone())
        .unwrap_or_default();
    let ev = validate_and_claim_manual_input(
        &state.storage,
        &state.scheduler,
        &s,
        &job_id,
        &event_id,
        true,
    )?;
    let profile = state
        .storage
        .list_profiles()?
        .into_iter()
        .find(|p| p.profile_id == s.active_profile_id);
    let (ov, bs, bd, nb) = if let Some(p) = profile {
        (
            p.append_enter_override,
            p.batch_size as usize,
            p.batch_delay_ms as u64,
            p.newline_barrier_ms as u64,
        )
    } else {
        (Default::default(), 2, 12, 20)
    };

    let scheduler = Arc::clone(&state.scheduler);
    let wait = delay_ms.unwrap_or(0).min(10_000);
    if wait == 0 {
        scheduler.enqueue(QueuedInputTask {
            job_id,
            event_id: ev.event_id,
            raw_text: ev.raw_text,
            device_append_enter: ev.append_enter,
            append_enter_override: ov,
            batch_size: bs,
            batch_delay_ms: bd,
            newline_barrier_ms: nb,
            expected_hwnd: None,
            use_clipboard_paste: s.use_clipboard_paste,
        });
    } else {
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(wait));
            scheduler.enqueue(QueuedInputTask {
                job_id,
                event_id: ev.event_id,
                raw_text: ev.raw_text,
                device_append_enter: ev.append_enter,
                append_enter_override: ov,
                batch_size: bs,
                batch_delay_ms: bd,
                newline_barrier_ms: nb,
                expected_hwnd: None,
                use_clipboard_paste: s.use_clipboard_paste,
            });
        });
    }
    Ok(())
}

#[tauri::command]
pub fn list_profiles(state: State<'_, AppState>) -> Result<Vec<InputProfile>, String> {
    state.storage.list_profiles()
}

#[tauri::command]
pub fn save_profile(state: State<'_, AppState>, profile: InputProfile) -> Result<(), String> {
    state.storage.save_profile(&profile)
}

#[tauri::command]
pub fn delete_profile(state: State<'_, AppState>, profile_id: String) -> Result<(), String> {
    state.storage.delete_profile(&profile_id)
}

#[tauri::command]
pub fn inspect_foreground_window(state: State<'_, AppState>) -> ForegroundWindowInfo {
    state.input_backend.inspect_foreground()
}

#[tauri::command]
pub fn get_diagnostics(state: State<'_, AppState>) -> Result<DiagnosticsSnapshot, String> {
    Ok(DiagnosticsSnapshot {
        app_version: env!("CARGO_PKG_VERSION").to_string(),
        ble: state.ble.snapshot(),
        storage: state.storage.health()?,
        input_queue_depth: state.scheduler.queue_depth(),
        input_submitted_count: state.scheduler.submitted_count(),
        input_error_count: state.scheduler.error_count(),
        foreground: state.input_backend.inspect_foreground(),
    })
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RedactedDiagnostics {
    pub app_version: String,
    pub ble_connected: bool,
    pub ble_handshake_complete: bool,
    pub ble_protocol_version: Option<String>,
    pub ble_negotiated_mtu: u16,
    pub ble_pairing_status: PairingStatus,
    pub ble_security_status: SecurityStatus,
    pub ble_address_masked: Option<String>,
    pub ble_received_count: u64,
    pub ble_ack_sent_count: u64,
    pub ble_duplicate_count: u64,
    pub ble_crc_error_count: u64,
    pub ble_mic_failure_count: u64,
    pub ble_active_fault_code: Option<crate::core::BleFaultCode>,
    pub ble_active_fault_confirmation: Option<crate::core::FaultConfirmationLevel>,
    pub ble_reconnect_state: String,
    pub storage_wal_mode: String,
    pub storage_total_events: u64,
    pub storage_pending_jobs: u64,
    pub storage_needs_review_jobs: u64,
    pub input_queue_depth: usize,
    pub input_submitted_count: u64,
    pub input_error_count: u64,
    pub foreground_uipi_blocked_likely: bool,
    pub foreground_self_elevated: bool,
}

fn mask_ble_address(addr: &str) -> String {
    let parts: Vec<&str> = addr.split(':').collect();
    if parts.len() == 6 {
        format!("**:**:**:**:{}:{}", parts[4], parts[5])
    } else {
        "REDACTED".into()
    }
}

pub fn build_redacted_diagnostics(diag: &DiagnosticsSnapshot) -> RedactedDiagnostics {
    RedactedDiagnostics {
        app_version: diag.app_version.clone(),
        ble_connected: diag.ble.connected,
        ble_handshake_complete: diag.ble.handshake_complete,
        ble_protocol_version: diag.ble.protocol_version.clone(),
        ble_negotiated_mtu: diag.ble.negotiated_mtu,
        ble_pairing_status: diag.ble.pairing_status,
        ble_security_status: diag.ble.security_status,
        ble_address_masked: diag.ble.ble_address.as_deref().map(mask_ble_address),
        ble_received_count: diag.ble.received_count,
        ble_ack_sent_count: diag.ble.ack_sent_count,
        ble_duplicate_count: diag.ble.duplicate_count,
        ble_crc_error_count: diag.ble.crc_error_count,
        ble_mic_failure_count: diag.ble.mic_failure_count,
        ble_active_fault_code: diag.ble.active_fault.as_ref().map(|f| f.fault_code),
        ble_active_fault_confirmation: diag.ble.active_fault.as_ref().map(|f| f.confirmation_level),
        ble_reconnect_state: diag.ble.reconnect_state.clone(),
        storage_wal_mode: diag.storage.wal_mode.clone(),
        storage_total_events: diag.storage.total_events,
        storage_pending_jobs: diag.storage.pending_jobs,
        storage_needs_review_jobs: diag.storage.needs_review_jobs,
        input_queue_depth: diag.input_queue_depth,
        input_submitted_count: diag.input_submitted_count,
        input_error_count: diag.input_error_count,
        foreground_uipi_blocked_likely: diag.foreground.uipi_blocked_likely,
        foreground_self_elevated: diag.foreground.self_elevated,
    }
}

/// Exports strictly redacted diagnostics JSON (P2-02: strips user paths, window titles, full MAC, and raw text).
#[tauri::command]
pub fn export_diagnostics_redacted(state: State<'_, AppState>) -> Result<String, String> {
    let diag = get_diagnostics(state)?;
    let redacted = build_redacted_diagnostics(&diag);
    serde_json::to_string_pretty(&redacted).map_err(|e| e.to_string())
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::StorageHealth;
    use crate::transport::ble::BleConnectionSnapshot;

    #[test]
    fn p2_02_redacted_diagnostics_strips_paths_titles_and_full_mac() {
        let mut ble = BleConnectionSnapshot::default();
        ble.ble_address = Some("02:00:00:00:45:EA".into());
        ble.device_id = Some("android-test-device".into());
        ble.last_error = Some("secret error path /home/testuser/secret.txt".into());

        let snap = DiagnosticsSnapshot {
            app_version: "1.0.0-rc.2".into(),
            ble,
            storage: StorageHealth {
                db_path: "/home/testuser/.local/share/io.phonescanner.desktop/phone_scanner_desktop.db".into(),
                wal_mode: "wal".into(),
                total_events: 42,
                total_devices: 1,
                pending_jobs: 0,
                needs_review_jobs: 1,
            },
            input_queue_depth: 0,
            input_submitted_count: 41,
            input_error_count: 1,
            foreground: ForegroundWindowInfo {
                hwnd: 999,
                title: "Confidential Payroll 2026.xlsx - Excel".into(),
                process_name: "EXCEL.EXE".into(),
                pid: 777,
                self_elevated: false,
                target_elevated: Some(false),
                uipi_blocked_likely: false,
            },
        };

        let json = serde_json::to_string_pretty(&build_redacted_diagnostics(&snap)).unwrap();
        assert!(!json.contains("testuser"));
        assert!(!json.contains("Confidential Payroll"));
        assert!(!json.contains("02:00:00:00:45:EA"));
        assert!(json.contains("**:**:**:**:45:EA"));
        assert!(json.contains("\"storage_total_events\": 42"));
    }
}
