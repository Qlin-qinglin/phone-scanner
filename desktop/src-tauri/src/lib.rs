pub mod commands;
pub mod core;
pub mod device;
pub mod input;
pub mod platform;
pub mod protocol;
pub mod settings;
pub mod storage;
pub mod transport;

use crate::commands::AppState;
use crate::core::TextInputBackend;
use crate::input::{InputScheduler, PreviewConfirmQueue};
use crate::storage::SqliteStorage;
use crate::transport::ble::BleManager;
use std::sync::{Arc, Mutex};
use tauri::{Emitter, Manager};

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            let data_dir = app
                .path()
                .app_data_dir()
                .unwrap_or_else(|_| std::env::temp_dir().join("phone-scanner-desktop"));
            let db_path = data_dir.join("phone_scanner_desktop.db");
            let storage = Arc::new(
                SqliteStorage::open(&db_path).expect("failed to initialize SQLite storage"),
            );
            let initial_settings = storage.load_settings().unwrap_or_default();
            if initial_settings.retention_days > 0 {
                let _ = storage.prune_expired_history(initial_settings.retention_days);
            }
            let settings_arc = Arc::new(Mutex::new(initial_settings.clone()));

            let ble = Arc::new(BleManager::new());
            ble.set_auto_reconnect(initial_settings.auto_reconnect);

            #[cfg(windows)]
            let input_backend: Arc<dyn TextInputBackend> =
                Arc::new(platform::windows::unicode_input::WindowsUnicodeInputBackend::new());

            let app_handle_for_jobs = app.handle().clone();
            let scheduler = Arc::new(InputScheduler::start(
                Arc::clone(&storage),
                Arc::clone(&input_backend),
                move |update| {
                    let _ = app_handle_for_jobs.emit("input-job-updated", &update);
                },
            ));
            scheduler.set_paused(initial_settings.input_paused);

            let app_handle_for_preview = app.handle().clone();
            let preview_queue = Arc::new(PreviewConfirmQueue::start(
                Arc::clone(&storage),
                Arc::clone(&scheduler),
                move |update| {
                    let _ = app_handle_for_preview.emit("input-job-updated", &update);
                },
            ));

            #[cfg(windows)]
            {
                let settings_hk = Arc::clone(&settings_arc);
                let storage_hk = Arc::clone(&storage);
                let scheduler_hk = Arc::clone(&scheduler);
                let app_hk = app.handle().clone();
                let _ = platform::windows::hotkey::spawn_pause_hotkey_listener(move || {
                    if let Ok(mut g) = settings_hk.lock() {
                        g.input_paused = !g.input_paused;
                        let snap = g.clone();
                        scheduler_hk.set_paused(snap.input_paused);
                        let _ = storage_hk.save_settings(&snap);
                        let _ = app_hk.emit("settings-changed", &snap);
                    }
                });
            }

            app.manage(AppState {
                storage,
                ble,
                scheduler,
                preview_queue,
                input_backend,
                #[cfg(windows)]
                pairing: Arc::new(platform::windows::pairing::WindowsPairingBackend::new()),
                settings: settings_arc,
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            commands::get_app_version,
            commands::get_settings,
            commands::update_settings,
            commands::toggle_input_pause,
            commands::scan_ble_devices,
            commands::pair_ble_device,
            commands::respond_ble_pairing,
            commands::connect_ble_device,
            commands::disconnect_ble_device,
            commands::get_ble_status,
            commands::list_ble_fault_incidents,
            commands::list_devices,
            commands::rename_device,
            commands::delete_device,
            commands::query_scan_history,
            commands::delete_scan_event,
            commands::clear_scan_history,
            commands::export_history_csv,
            commands::export_history_json,
            commands::confirm_and_type_job,
            commands::retype_scan_event,
            commands::list_profiles,
            commands::save_profile,
            commands::delete_profile,
            commands::inspect_foreground_window,
            commands::get_diagnostics,
            commands::export_diagnostics_redacted,
        ])
        .run(tauri::generate_context!())
        .expect("error while running Phone Scanner Desktop");
}
