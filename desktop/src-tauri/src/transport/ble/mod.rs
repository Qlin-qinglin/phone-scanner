//! Production BLE GATT Central transport reused from `ble-poc/windows-ble-client`.
//!
//! Enforces Stage 2.0 invariants:
//! - Strictly uses SBP 1.0 UUIDs (`7e4a0001..7e4a0005`).
//! - Never downgrades encrypted GATT to plaintext automatically.
//! - Calls caller-supplied `ScanPersistenceHandler` BEFORE sending SBP `ACK` (Section 5.4).
//! - Distinguishes `AuthRequired` (`0x80650005`), `MicFailure`, `EncryptedAuthenticated`, and disconnect.
//! - Supports auto-reconnect loop, active disconnect, and live diagnostic counters.

use crate::core::{
    BleFaultCode, BleFaultIncident, DiscoveredDevice, FaultConfirmationLevel, PairingStatus,
    SecurityStatus,
};
use crate::protocol::{
    encode_frames_checked, is_supported_protocol_version, FrameReassembler, SbpMessage,
    CONTROL_UUID, DEVICE_INFO_UUID, PROTOCOL_VERSION, SBP_SERVICE_UUID, SCAN_DATA_UUID,
};
use btleplug::api::{Central, Manager as _, Peripheral as _, ScanFilter, WriteType};
use btleplug::platform::{Adapter, Manager, Peripheral};
use futures::StreamExt;
use serde::{Deserialize, Serialize};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::watch;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BleConnectionSnapshot {
    pub connected: bool,
    pub handshake_complete: bool,
    pub auto_reconnect: bool,
    pub ble_address: Option<String>,
    pub device_id: Option<String>,
    pub device_name: Option<String>,
    pub protocol_version: Option<String>,
    pub negotiated_mtu: u16,
    pub pairing_status: PairingStatus,
    pub security_status: SecurityStatus,
    pub last_error: Option<String>,
    pub last_comm_ms: Option<i64>,
    pub received_count: u64,
    pub ack_sent_count: u64,
    pub duplicate_count: u64,
    pub crc_error_count: u64,
    pub mic_failure_count: u64,
    pub rx_rate_per_min: f64,
    #[serde(default)]
    pub active_fault: Option<BleFaultIncident>,
    #[serde(default)]
    pub last_fault: Option<BleFaultIncident>,
    #[serde(default)]
    pub link_state: String,
    #[serde(default)]
    pub reconnect_state: String,
}

impl Default for BleConnectionSnapshot {
    fn default() -> Self {
        Self {
            connected: false,
            handshake_complete: false,
            auto_reconnect: false,
            ble_address: None,
            device_id: None,
            device_name: None,
            protocol_version: None,
            negotiated_mtu: 23,
            pairing_status: PairingStatus::Unpaired,
            security_status: SecurityStatus::Unknown,
            last_error: None,
            last_comm_ms: None,
            received_count: 0,
            ack_sent_count: 0,
            duplicate_count: 0,
            crc_error_count: 0,
            mic_failure_count: 0,
            rx_rate_per_min: 0.0,
            active_fault: None,
            last_fault: None,
            link_state: "IDLE".into(),
            reconnect_state: "IDLE".into(),
        }
    }
}

/// Strictly evidence-based Windows BLE fault classifier (Task A 1.1 & 1.2).
/// - NEVER fabricates HCI 0x3D or classifies ordinary disconnects as MIC_FAILURE.
/// - Only emits CONFIRMED when explicit HRESULT or HCI status is present.
pub fn classify_windows_ble_fault(
    raw_error: &str,
    hci_status: Option<u16>,
    platform_hresult: Option<u32>,
    device_id: &str,
    session_id: &str,
) -> BleFaultIncident {
    let occurred_at = now_ms();
    let incident_id = uuid::Uuid::new_v4().to_string();

    // 1. Explicit HCI status takes highest precedence (never fabricated)
    if let Some(hci) = hci_status {
        let (code, conf) = match hci {
            0x3D => (BleFaultCode::MicFailure, FaultConfirmationLevel::Confirmed),
            0x05 | 0x06 => (BleFaultCode::AuthenticationFailure, FaultConfirmationLevel::Confirmed),
            0x08 => (BleFaultCode::ConnectionTimeout, FaultConfirmationLevel::Confirmed),
            0x13 | 0x14 | 0x15 => (BleFaultCode::RemoteDisconnect, FaultConfirmationLevel::Confirmed),
            0x22 | 0x3E => (BleFaultCode::ConnectionTimeout, FaultConfirmationLevel::Confirmed),
            _ => (BleFaultCode::UnknownDisconnect, FaultConfirmationLevel::Observed),
        };
        return BleFaultIncident {
            incident_id,
            device_id: device_id.to_string(),
            session_id: session_id.to_string(),
            fault_code: code,
            fault_source: "WINDOWS_DESKTOP".into(),
            occurred_at,
            platform_status: Some(format!("HCI_0x{:02X}", hci)),
            hci_status: Some(hci),
            diagnostic_details: raw_error.to_string(),
            confirmation_level: conf,
            synced_to_peer: false,
        };
    }

    // 2. Explicit WinRT HRESULT codes (e.g. 0x80650005 Insufficient Authentication, 0x8065000F Insufficient Encryption)
    let detected_hr = platform_hresult.or_else(|| {
        if raw_error.contains("0x80650005") {
            Some(0x8065_0005)
        } else if raw_error.contains("0x8065000F") || raw_error.contains("0x8065000f") {
            Some(0x8065_000F)
        } else if raw_error.contains("0x80070490") {
            Some(0x8007_0490)
        } else {
            None
        }
    });

    if let Some(hr) = detected_hr {
        let (code, conf) = match hr {
            0x8065_0005 => (BleFaultCode::AuthenticationFailure, FaultConfirmationLevel::Confirmed),
            0x8065_000F => (BleFaultCode::EncryptionFailure, FaultConfirmationLevel::Confirmed),
            0x8007_0490 => (BleFaultCode::AdapterUnavailable, FaultConfirmationLevel::Confirmed),
            _ => (BleFaultCode::GattError, FaultConfirmationLevel::Observed),
        };
        return BleFaultIncident {
            incident_id,
            device_id: device_id.to_string(),
            session_id: session_id.to_string(),
            fault_code: code,
            fault_source: "WINDOWS_DESKTOP".into(),
            occurred_at,
            platform_status: Some(format!("HRESULT(0x{:08X})", hr)),
            hci_status: None,
            diagnostic_details: raw_error.to_string(),
            confirmation_level: conf,
            synced_to_peer: false,
        };
    }

    // 3. Structured stage classification — distinguishes protocol/auth/config errors from link drops;
    // NEVER claims CONFIRMED MIC_FAILURE from string alone, and NEVER promotes HELLO timeout to CONFIRMED AuthorizationDenied.
    let lower = raw_error.to_ascii_lowercase();
    let (code, conf) = if lower.contains("unsupported sbp protocol") || lower.contains("protocol_version") {
        (BleFaultCode::ProtocolRejected, FaultConfirmationLevel::Confirmed)
    } else if lower.contains("rejected sbp hello") {
        (BleFaultCode::AuthorizationDenied, FaultConfirmationLevel::Confirmed)
    } else if lower.contains("user_disconnect") || lower.contains("cancelled") {
        (BleFaultCode::UserDisconnect, FaultConfirmationLevel::Confirmed)
    } else if lower.contains("timed out") || lower.contains("timeout") || lower.contains("not found in scan window") {
        (BleFaultCode::ConnectionTimeout, FaultConfirmationLevel::Observed)
    } else if lower.contains("no bluetooth adapter") || lower.contains("adapter") {
        (BleFaultCode::AdapterUnavailable, FaultConfirmationLevel::Observed)
    } else if lower.contains("scan_data")
        || lower.contains("control characteristic")
        || lower.contains("discover_services")
        || lower.contains("sbp gatt service")
        || lower.contains("step2")
        || lower.contains("step3")
    {
        (BleFaultCode::ServiceDiscoveryFailure, FaultConfirmationLevel::Observed)
    } else if lower.contains("gatt") {
        (BleFaultCode::GattError, FaultConfirmationLevel::Observed)
    } else {
        (BleFaultCode::UnknownDisconnect, FaultConfirmationLevel::Observed)
    };

    BleFaultIncident {
        incident_id,
        device_id: device_id.to_string(),
        session_id: session_id.to_string(),
        fault_code: code,
        fault_source: "WINDOWS_DESKTOP".into(),
        occurred_at,
        platform_status: None,
        hci_status: None,
        diagnostic_details: raw_error.to_string(),
        confirmation_level: conf,
        synced_to_peer: false,
    }
}

#[derive(Debug, Clone)]
pub enum ScanPersistOutcome {
    /// Newly persisted to SQLite; send ACK(persisted=true, duplicate=false) and dispatch to input scheduler.
    Inserted { received_at: i64 },
    /// Same event_id and identical payload already persisted; re-ACK(persisted=true, duplicate=true), do NOT re-input.
    Duplicate { received_at: i64 },
    /// Same event_id arrived with DIFFERENT raw_text -> protocol conflict; send NACK.
    Conflict { reason: String },
    /// Database error; do NOT ACK.
    Error { reason: String },
}

pub trait BleEventObserver: Send + Sync {
    fn on_snapshot_changed(&self, snap: BleConnectionSnapshot);
    fn on_fault_incident(&self, _incident: BleFaultIncident) -> Result<(), String> {
        Ok(())
    }
    fn list_unsynced_fault_incidents(&self) -> Vec<BleFaultIncident> {
        Vec::new()
    }
    fn list_unsynced_fault_incidents_for_device(
        &self,
        _device_id: &str,
        _limit: usize,
    ) -> Vec<BleFaultIncident> {
        Vec::new()
    }
    fn mark_fault_incident_synced(&self, _incident_id: &str) {}
    fn mark_fault_incident_synced_for_device(&self, _incident_id: &str, _device_id: &str) -> bool {
        false
    }
    fn fault_incident_exists(&self, _incident_id: &str) -> bool {
        false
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
    ) -> ScanPersistOutcome;
}

/// R3: Validates peer-claimed CONFIRMED MIC_FAILURE evidence (requires HCI 0x3D and non-empty source);
/// downgrades unverified claims to Inferred.
pub fn validate_peer_fault_incident(mut incident: BleFaultIncident) -> BleFaultIncident {
    if incident.fault_code == BleFaultCode::MicFailure
        && incident.confirmation_level == FaultConfirmationLevel::Confirmed
    {
        let has_evidence = incident.hci_status == Some(0x3D) && !incident.fault_source.trim().is_empty();
        if !has_evidence {
            incident.confirmation_level = FaultConfirmationLevel::Inferred;
        }
    }
    incident
}

/// Exponential backoff steps per Task B (2.3): 1s, 2s, 5s, 10s, 30s, 60s.
pub const RECONNECT_BACKOFF_SECS: [u64; 6] = [1, 2, 5, 10, 30, 60];
pub const MAX_CONSECUTIVE_RECONNECT_FAILURES: usize = 6;
pub const FAULT_SYNC_BATCH_SIZE: usize = 20;
pub const MAX_FAULT_SYNC_RETRIES: u8 = 3;

/// Computes exponential backoff duration with deterministic/pseudo-random jitter (±15%).
pub fn compute_reconnect_backoff(attempt_idx: usize, jitter_seed: u64) -> Duration {
    let base_secs = RECONNECT_BACKOFF_SECS
        .get(attempt_idx)
        .copied()
        .unwrap_or(60);
    let base_ms = base_secs * 1000;
    // Jitter in [-15%, +15%]
    let jitter_span = (base_ms * 15) / 100;
    let offset = if jitter_span > 0 {
        (jitter_seed % (jitter_span * 2 + 1)) as i64 - jitter_span as i64
    } else {
        0
    };
    Duration::from_millis((base_ms as i64 + offset).max(200) as u64)
}

struct ActiveBleSession {
    generation: u64,
    cancel_tx: watch::Sender<bool>,
    handle: tauri::async_runtime::JoinHandle<()>,
}

async fn wait_cancelled(rx: &mut watch::Receiver<bool>) {
    if *rx.borrow() {
        return;
    }
    let _ = rx.wait_for(|v| *v).await;
}

pub struct BleManager {
    snapshot: Arc<Mutex<BleConnectionSnapshot>>,
    auto_reconnect: Arc<AtomicBool>,
    generation: Arc<AtomicU64>,
    active_session: Arc<tokio::sync::Mutex<Option<ActiveBleSession>>>,
    cached_adapter: Arc<tokio::sync::Mutex<Option<Adapter>>>,
    msg_id: Arc<AtomicU16>,
    rx_timestamps: Arc<Mutex<Vec<Instant>>>,
}

impl Default for BleManager {
    fn default() -> Self {
        Self::new()
    }
}

impl BleManager {
    pub fn new() -> Self {
        Self {
            snapshot: Arc::new(Mutex::new(BleConnectionSnapshot::default())),
            auto_reconnect: Arc::new(AtomicBool::new(false)),
            generation: Arc::new(AtomicU64::new(0)),
            active_session: Arc::new(tokio::sync::Mutex::new(None)),
            cached_adapter: Arc::new(tokio::sync::Mutex::new(None)),
            msg_id: Arc::new(AtomicU16::new(1)),
            rx_timestamps: Arc::new(Mutex::new(Vec::new())),
        }
    }

    pub fn snapshot(&self) -> BleConnectionSnapshot {
        self.snapshot
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default()
    }

    pub fn set_auto_reconnect(&self, enabled: bool) {
        self.auto_reconnect.store(enabled, Ordering::SeqCst);
        if let Ok(mut g) = self.snapshot.lock() {
            g.auto_reconnect = enabled;
        }
    }

    /// Cancels any active BLE session and awaits its termination before returning (Task I / P1-07).
    pub async fn request_disconnect(&self) {
        self.auto_reconnect.store(false, Ordering::SeqCst);
        let prev = {
            let mut guard = self.active_session.lock().await;
            guard.take()
        };
        if let Some(sess) = prev {
            let _ = sess.cancel_tx.send(true);
            let mut handle = sess.handle;
            if tokio::time::timeout(Duration::from_millis(800), &mut handle)
                .await
                .is_err()
            {
                handle.abort();
                let _ = handle.await;
            }
        }
        if let Ok(mut g) = self.snapshot.lock() {
            g.connected = false;
            g.handshake_complete = false;
            g.active_fault = None;
            g.link_state = "DISCONNECTED".into();
            g.reconnect_state = "DISCONNECTED".into();
        }
        // Drop cached Adapter so the next connect never reuses a stale WinRT Peripheral handle
        let _ = self.cached_adapter.lock().await.take();
    }

    async fn get_adapter(&self) -> Result<Adapter, String> {
        let mut guard = self.cached_adapter.lock().await;
        if let Some(existing) = guard.clone() {
            return Ok(existing);
        }
        let manager = Manager::new()
            .await
            .map_err(|e| format!("BLE Manager init failed: {e}"))?;
        let adapters = manager
            .adapters()
            .await
            .map_err(|e| format!("BLE adapter enumeration failed: {e}"))?;
        let adapter = adapters
            .into_iter()
            .next()
            .ok_or_else(|| "No Bluetooth adapter found on this PC".to_string())?;
        *guard = Some(adapter.clone());
        Ok(adapter)
    }

    /// Scans nearby BLE devices for `duration_secs` and prioritizes Phone Scanner SBP peripherals.
    pub async fn scan_devices(&self, duration_secs: u64) -> Result<Vec<DiscoveredDevice>, String> {
        let adapter = self.get_adapter().await?;
        adapter
            .start_scan(ScanFilter {
                services: vec![SBP_SERVICE_UUID],
            })
            .await
            .map_err(|e| format!("BLE adapter start_scan failed: {e}"))?;

        tokio::time::sleep(Duration::from_secs(duration_secs.clamp(2, 20))).await;
        if let Err(e) = adapter.stop_scan().await {
            if let Ok(mut g) = self.snapshot.lock() {
                g.last_error = Some(format!("BLE stop_scan warning: {e}"));
            }
        }

        let peripherals = adapter
            .peripherals()
            .await
            .map_err(|e| format!("Failed to list peripherals: {e}"))?;

        let mut results = Vec::new();
        for p in peripherals {
            if let Ok(Some(props)) = p.properties().await {
                let has_sbp = props.services.contains(&SBP_SERVICE_UUID);
                let name = props
                    .local_name
                    .clone()
                    .unwrap_or_else(|| format!("BLE {}", props.address));
                let is_phone_scanner = has_sbp
                    || name.contains("PhoneScanner")
                    || name.contains("Phone Scanner");
                if is_phone_scanner {
                    let addr_str = props.address.to_string();
                    #[cfg(windows)]
                    let is_paired = {
                        use crate::core::DevicePairingBackend;
                        crate::platform::windows::pairing::WindowsPairingBackend::new()
                            .is_paired(&addr_str)
                            .unwrap_or(false)
                    };
                    #[cfg(not(windows))]
                    let is_paired = false;

                    results.push(DiscoveredDevice {
                        system_device_id: format!("ble:{}", addr_str),
                        ble_address: addr_str,
                        name,
                        rssi: props.rssi,
                        has_sbp_service: has_sbp,
                        is_paired,
                    });
                }
            }
        }
        Ok(results)
    }

    /// Connects to a Phone Scanner BLE peripheral by address (or first SBP peripheral if address is None),
    /// using an owned per-session cancellation token + generation ID and awaiting any prior loop to exit (Task I / P1-07).
    pub async fn start_connection_loop(
        self: &Arc<Self>,
        target_address: Option<String>,
        auto_reconnect: bool,
        observer: Arc<dyn BleEventObserver>,
    ) {
        // Cancel and await previous connection loop before spawning a new one so no duplicate loops survive.
        let mut active_guard = self.active_session.lock().await;
        if let Some(prev) = active_guard.take() {
            let _ = prev.cancel_tx.send(true);
            let mut prev_handle = prev.handle;
            if tokio::time::timeout(Duration::from_secs(4), &mut prev_handle)
                .await
                .is_err()
            {
                prev_handle.abort();
                let _ = prev_handle.await;
            }
        }

        self.auto_reconnect.store(auto_reconnect, Ordering::SeqCst);
        let gen_id = self.generation.fetch_add(1, Ordering::SeqCst) + 1;
        let (cancel_tx, mut cancel_rx) = watch::channel(false);
        if let Ok(mut g) = self.snapshot.lock() {
            g.last_error = None;
            g.reconnect_state = "SCANNING".into();
        }
        observer.on_snapshot_changed(self.snapshot());
        let mgr = Arc::clone(self);

        let handle = tauri::async_runtime::spawn(async move {
            let mut consecutive_failures: usize = 0;
            loop {
                if *cancel_rx.borrow() || mgr.generation.load(Ordering::SeqCst) != gen_id {
                    break;
                }

                let res = mgr
                    .run_single_session(target_address.as_deref(), &observer, &mut cancel_rx)
                    .await;

                if *cancel_rx.borrow() || mgr.generation.load(Ordering::SeqCst) != gen_id {
                    break;
                }

                match res {
                    Ok(had_healthy_session) => {
                        if had_healthy_session {
                            consecutive_failures = 0;
                        }
                        if let Ok(mut g) = mgr.snapshot.lock() {
                            g.connected = false;
                            g.handshake_complete = false;
                        }
                        observer.on_snapshot_changed(mgr.snapshot());
                    }
                    Err(err) => {
                        consecutive_failures += 1;
                        // Drop cached Adapter immediately so retries never loop on a stale WinRT Peripheral
                        let _ = mgr.cached_adapter.lock().await.take();
                        let dev_id = target_address
                            .clone()
                            .or_else(|| mgr.snapshot().ble_address)
                            .or_else(|| mgr.snapshot().device_id)
                            .unwrap_or_else(|| "unknown-ble-device".into())
                            .to_ascii_uppercase();
                        let session_id = format!("win-gen-{}", gen_id);
                        let incident =
                            classify_windows_ble_fault(&err, None, None, &dev_id, &session_id);
                        if incident.fault_code != BleFaultCode::UserDisconnect {
                            let _ = observer.on_fault_incident(incident.clone());
                        }
                        if let Ok(mut g) = mgr.snapshot.lock() {
                            g.connected = false;
                            g.handshake_complete = false;
                            g.last_error = Some(err.clone());
                            if incident.fault_code != BleFaultCode::UserDisconnect {
                                g.active_fault = Some(incident.clone());
                                g.last_fault = Some(incident.clone());
                                g.link_state = "FAULT_DEGRADED".into();
                            } else {
                                g.active_fault = None;
                                g.link_state = "DISCONNECTED".into();
                            }
                            g.reconnect_state = if consecutive_failures
                                >= MAX_CONSECUTIVE_RECONNECT_FAILURES
                            {
                                "WAITING_MANUAL_RETRY".into()
                            } else {
                                format!(
                                    "BACKOFF_RETRY_{}/{}",
                                    consecutive_failures, MAX_CONSECUTIVE_RECONNECT_FAILURES
                                )
                            };
                            match incident.fault_code {
                                BleFaultCode::MicFailure
                                    if incident.confirmation_level
                                        == FaultConfirmationLevel::Confirmed =>
                                {
                                    g.mic_failure_count += 1;
                                    g.security_status = SecurityStatus::MicFailure;
                                }
                                BleFaultCode::AuthenticationFailure
                                | BleFaultCode::EncryptionFailure => {
                                    g.security_status = SecurityStatus::AuthRequired;
                                }
                                _ => {}
                            }
                        }
                        observer.on_snapshot_changed(mgr.snapshot());
                    }
                }

                if *cancel_rx.borrow()
                    || mgr.generation.load(Ordering::SeqCst) != gen_id
                    || !mgr.auto_reconnect.load(Ordering::SeqCst)
                {
                    break;
                }

                if consecutive_failures >= MAX_CONSECUTIVE_RECONNECT_FAILURES {
                    if let Ok(mut g) = mgr.snapshot.lock() {
                        g.last_error = Some(format!(
                            "Auto-reconnect paused after {} consecutive failures; click Connect to retry manually",
                            consecutive_failures
                        ));
                    }
                    observer.on_snapshot_changed(mgr.snapshot());
                    break;
                }

                let backoff = compute_reconnect_backoff(
                    consecutive_failures.saturating_sub(1),
                    now_ms() as u64 ^ gen_id,
                );
                tokio::select! {
                    _ = tokio::time::sleep(backoff) => {},
                    _ = wait_cancelled(&mut cancel_rx) => break,
                }
            }
        });

        *active_guard = Some(ActiveBleSession {
            generation: gen_id,
            cancel_tx,
            handle,
        });
    }

    async fn find_peripheral(
        adapter: &Adapter,
        target_address: Option<&str>,
        cancel_rx: &mut watch::Receiver<bool>,
    ) -> Result<Peripheral, String> {
        // Fast path (0ms): check peripherals already cached by the shared Adapter before starting a new scan
        if let Ok(list) = adapter.peripherals().await {
            for p in list {
                if let Ok(Some(props)) = p.properties().await {
                    let addr = props.address.to_string();
                    if let Some(want) = target_address {
                        if addr.eq_ignore_ascii_case(want) {
                            return Ok(p);
                        }
                    } else if props.services.contains(&SBP_SERVICE_UUID) {
                        return Ok(p);
                    }
                }
            }
        }

        adapter
            .start_scan(ScanFilter {
                services: vec![SBP_SERVICE_UUID],
            })
            .await
            .map_err(|e| format!("BLE start_scan failed: {e}"))?;

        let started = Instant::now();
        let deadline = started + Duration::from_secs(12);
        let mut found = None;
        while Instant::now() < deadline {
            if *cancel_rx.borrow() {
                let _ = adapter.stop_scan().await;
                return Err("CANCELLED".into());
            }
            let allow_sbp_fallback = started.elapsed() >= Duration::from_secs(2);
            if let Ok(list) = adapter.peripherals().await {
                for p in list {
                    if let Ok(Some(props)) = p.properties().await {
                        let addr = props.address.to_string();
                        if let Some(want) = target_address {
                            if addr.eq_ignore_ascii_case(want) {
                                found = Some(p);
                                break;
                            }
                            // After BT toggle, Android BLE RPA may rotate; fall back to SBP service UUID match
                            if allow_sbp_fallback && props.services.contains(&SBP_SERVICE_UUID) {
                                found = Some(p);
                                break;
                            }
                        } else if props.services.contains(&SBP_SERVICE_UUID) {
                            found = Some(p);
                            break;
                        }
                    }
                }
            }
            if found.is_some() {
                break;
            }
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_millis(400)) => {},
                _ = wait_cancelled(cancel_rx) => {
                    let _ = adapter.stop_scan().await;
                    return Err("CANCELLED".into());
                }
            }
        }
        let _ = adapter.stop_scan().await;
        found.ok_or_else(|| "Phone Scanner BLE peripheral not found in scan window".to_string())
    }

    async fn run_single_session(
        &self,
        target_address: Option<&str>,
        observer: &Arc<dyn BleEventObserver>,
        cancel_rx: &mut watch::Receiver<bool>,
    ) -> Result<bool, String> {
        if *cancel_rx.borrow() {
            return Ok(false);
        }
        #[cfg(windows)]
        {
            return self
                .run_winrt_session(target_address, observer, cancel_rx)
                .await;
        }
        #[cfg(not(windows))]
        {
        let adapter = self.get_adapter().await?;
        let peripheral = Self::find_peripheral(&adapter, target_address, cancel_rx).await?;
        if *cancel_rx.borrow() {
            return Ok(false);
        }
        let addr_str = peripheral.address().to_string();

        if let Ok(mut g) = self.snapshot.lock() {
            g.reconnect_state = "CONNECTING_GATT".into();
        }
        observer.on_snapshot_changed(self.snapshot());

        tokio::select! {
            _ = wait_cancelled(cancel_rx) => return Ok(false),
            res = tokio::time::timeout(Duration::from_secs(8), peripheral.connect()) => {
                match res {
                    Ok(Ok(())) => {}
                    Ok(Err(e)) => return Err(format!("GATT connect failed: {e}")),
                    Err(_) => return Err("GATT connect timed out (8s)".into()),
                }
            }
        }
        if let Ok(mut g) = self.snapshot.lock() {
            g.reconnect_state = "DISCOVERING_SERVICES".into();
        }
        observer.on_snapshot_changed(self.snapshot());
        tokio::select! {
            _ = wait_cancelled(cancel_rx) => {
                let _ = peripheral.disconnect().await;
                return Ok(false);
            }
            res = tokio::time::timeout(Duration::from_secs(20), peripheral.discover_services()) => {
                match res {
                    Ok(Ok(())) => {}
                    Ok(Err(e)) => return Err(format!("GATT discover_services failed: {e}")),
                    Err(_) => return Err("GATT discover_services timed out (20s)".into()),
                }
            }
        }

        let mut chars = peripheral.characteristics();
        if !chars.iter().any(|c| c.uuid == SCAN_DATA_UUID) {
            // Release btleplug's WinRT handle first to avoid dual-handle GATT deadlock,
            // then refresh ONLY the SBP service UUID uncached with a 12s timeout, and reconnect.
            #[cfg(windows)]
            {
                let _ = peripheral.disconnect().await;
                tokio::time::sleep(Duration::from_millis(250)).await;
                let addr_refresh = addr_str.clone();
                let _ = tokio::time::timeout(
                    Duration::from_secs(12),
                    tokio::task::spawn_blocking(move || {
                        crate::platform::windows::pairing::WindowsPairingBackend::refresh_gatt_services_uncached(
                            &addr_refresh,
                        )
                    }),
                )
                .await;
                tokio::time::sleep(Duration::from_millis(250)).await;
                if *cancel_rx.borrow() {
                    return Ok(false);
                }
                let _ = tokio::time::timeout(Duration::from_secs(10), peripheral.connect()).await;
                let _ = tokio::time::timeout(Duration::from_secs(20), peripheral.discover_services()).await;
                chars = peripheral.characteristics();
            }
        }

        let scan_data_char = chars
            .iter()
            .find(|c| c.uuid == SCAN_DATA_UUID)
            .cloned()
            .ok_or_else(|| "SCAN_DATA characteristic not found (try toggling BLE Advertising on phone)".to_string())?;
        let control_char = chars
            .iter()
            .find(|c| c.uuid == CONTROL_UUID)
            .cloned()
            .ok_or_else(|| "CONTROL characteristic not found".to_string())?;
        let device_info_char = chars.iter().find(|c| c.uuid == DEVICE_INFO_UUID).cloned();

        let mut advertised_name = format!("PhoneScanner ({})", addr_str);
        if let Some(info_c) = device_info_char {
            if let Ok(val) = peripheral.read(&info_c).await {
                if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&val) {
                    if let Some(n) = v.get("device_name").and_then(|x| x.as_str()) {
                        advertised_name = n.to_string();
                    }
                }
            }
        }

        // Subscribe to encrypted SCAN_DATA CCCD — Android enforces PERMISSION_WRITE_ENCRYPTED
        peripheral
            .subscribe(&scan_data_char)
            .await
            .map_err(|e| format!("Failed to subscribe to encrypted SCAN_DATA: {e}"))?;

        #[cfg(windows)]
        let is_paired = {
            use crate::core::DevicePairingBackend;
            crate::platform::windows::pairing::WindowsPairingBackend::new()
                .is_paired(&addr_str)
                .unwrap_or(false)
        };
        #[cfg(not(windows))]
        let is_paired = false;

        if let Ok(mut g) = self.snapshot.lock() {
            g.connected = true;
            g.ble_address = Some(addr_str.clone());
            g.device_name = Some(advertised_name.clone());
            g.pairing_status = if is_paired {
                PairingStatus::Paired
            } else {
                PairingStatus::Unpaired
            };
            // P2-03: Report Encrypted (not overclaiming MITM) when paired + encrypted CCCD subscribe succeeded
            g.security_status = if is_paired {
                SecurityStatus::Encrypted
            } else {
                SecurityStatus::Unknown
            };
            g.reconnect_state = "CONNECTED".into();
            g.last_error = None;
            g.last_comm_ms = Some(now_ms());
        }
        observer.on_snapshot_changed(self.snapshot());

        let mut notif_stream = peripheral
            .notifications()
            .await
            .map_err(|e| format!("Failed to open notification stream: {e}"))?;

        let mut reassembler = FrameReassembler::new();
        let mut negotiated_mtu: usize = 23;

        // SBP 1.0 HELLO handshake (WriteWithResponse + 3 retries x 2.5s)
        if let Ok(mut g) = self.snapshot.lock() {
            g.reconnect_state = "HANDSHAKING_SBP".into();
        }
        observer.on_snapshot_changed(self.snapshot());
        let hello = SbpMessage::Hello {
            protocol_version: PROTOCOL_VERSION.into(),
            client_id: "win-desktop-stage2".into(),
            client_name: "Phone Scanner Desktop".into(),
            requested_mtu: 247,
            timestamp_ms: now_ms(),
        };
        let hello_bytes = serde_json::to_vec(&hello).map_err(|e| e.to_string())?;
        let mut handshake_ok = false;

        for attempt in 1..=3u32 {
            if *cancel_rx.borrow() {
                let _ = peripheral.disconnect().await;
                return Ok(false);
            }
            let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
            let frames = encode_frames_checked(mid, &hello_bytes, 23)?;
            for frame in &frames {
                if peripheral
                    .write(&control_char, frame, WriteType::WithResponse)
                    .await
                    .is_err()
                {
                    peripheral
                        .write(&control_char, frame, WriteType::WithoutResponse)
                        .await
                        .map_err(|e| format!("HELLO write failed: {e}"))?;
                }
            }

            let deadline = Instant::now() + Duration::from_millis(2500);
            while Instant::now() < deadline {
                let remain = deadline.saturating_duration_since(Instant::now());
                match tokio::time::timeout(remain, notif_stream.next()).await {
                    Ok(Some(n)) if n.uuid == SCAN_DATA_UUID => match reassembler.push_frame(&n.value) {
                        Ok(Some(SbpMessage::HelloAck {
                            protocol_version,
                            device_id,
                            device_name,
                            negotiated_mtu: mtu,
                            accepted,
                            ..
                        })) => {
                            if !is_supported_protocol_version(&protocol_version) {
                                let _ = peripheral.disconnect().await;
                                return Err(format!(
                                    "Unsupported SBP protocol version: {}",
                                    protocol_version
                                ));
                            }
                            if !accepted {
                                let _ = peripheral.disconnect().await;
                                return Err("Phone rejected SBP HELLO (check Android BLE allowlist)".into());
                            }
                            negotiated_mtu = (mtu as usize).max(23);
                            if let Ok(mut g) = self.snapshot.lock() {
                                g.handshake_complete = true;
                                g.device_id = Some(device_id);
                                g.device_name = Some(device_name);
                                g.protocol_version = Some(protocol_version);
                                g.negotiated_mtu = negotiated_mtu as u16;
                                g.last_comm_ms = Some(now_ms());
                            }
                            observer.on_snapshot_changed(self.snapshot());
                            handshake_ok = true;
                            break;
                        }
                        Ok(_) => {}
                        Err(e) => {
                            if let Ok(mut g) = self.snapshot.lock() {
                                g.crc_error_count = reassembler.crc_errors;
                                g.last_error = Some(e);
                            }
                        }
                    },
                    Ok(Some(_)) => {}
                    Ok(None) => return Err("BLE notification stream closed during HELLO".into()),
                    Err(_) => break,
                }
            }
            if handshake_ok {
                break;
            }
            if attempt == 3 {
                let _ = peripheral.disconnect().await;
                return Err(
                    "SBP HELLO_ACK timed out after 3 attempts (authorize this PC in Phone Scanner -> Devices)".into(),
                );
            }
        }

        // Task C: Transmit ALL unsynced Windows BLE fault incidents in chronological order;
        // NEVER mark synced until peer returns application-level fault_ack_incident_id after persistence.
        let unsynced_list = observer.list_unsynced_fault_incidents();
        for unsynced_fault in unsynced_list {
            let status_msg = SbpMessage::Status {
                protocol_version: PROTOCOL_VERSION.into(),
                device_id: self
                    .snapshot()
                    .device_id
                    .unwrap_or_else(|| "win-desktop".into()),
                handshake_complete: true,
                pending_queue_size: 0,
                battery_pct: -1,
                thermal_status: "NOMINAL".into(),
                timestamp_ms: now_ms(),
                fault_incident: Some(unsynced_fault),
                fault_ack_incident_id: None,
            };
            if let Ok(bytes) = serde_json::to_vec(&status_msg) {
                let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                if let Ok(frames) = encode_frames_checked(mid, &bytes, negotiated_mtu) {
                    for frame in frames {
                        let _ = peripheral
                            .write(&control_char, &frame, WriteType::WithoutResponse)
                            .await;
                    }
                }
            }
        }

        // Main receive loop
        loop {
            tokio::select! {
                _ = wait_cancelled(cancel_rx) => {
                    let _ = peripheral.disconnect().await;
                    return Ok(true);
                }
                maybe_notif = notif_stream.next() => {
                    let Some(notif) = maybe_notif else {
                        return Err("BLE link disconnected".into());
                    };
                    if notif.uuid != SCAN_DATA_UUID {
                        continue;
                    }
                    match reassembler.push_frame(&notif.value) {
                        Ok(Some(SbpMessage::Scan {
                            event_id,
                            device_id,
                            sequence,
                            captured_at,
                            symbology,
                            raw_text,
                            raw_bytes,
                            append_enter,
                            ..
                        })) => {
                            let outcome = observer.on_scan_received(
                                event_id.clone(),
                                device_id,
                                sequence,
                                captured_at,
                                symbology,
                                raw_text,
                                raw_bytes,
                                append_enter,
                            );

                            match outcome {
                                ScanPersistOutcome::Inserted { received_at } => {
                                    self.send_ack(&peripheral, &control_char, negotiated_mtu, &event_id, sequence, false, received_at).await?;
                                    self.record_rx(false);
                                }
                                ScanPersistOutcome::Duplicate { received_at } => {
                                    self.send_ack(&peripheral, &control_char, negotiated_mtu, &event_id, sequence, true, received_at).await?;
                                    self.record_rx(true);
                                }
                                ScanPersistOutcome::Conflict { reason } => {
                                    let _ = self.send_nack(&peripheral, &control_char, negotiated_mtu, &event_id, sequence, "EVENT_ID_CONFLICT", &reason).await;
                                    if let Ok(mut g) = self.snapshot.lock() {
                                        g.last_error = Some(reason);
                                    }
                                }
                                ScanPersistOutcome::Error { reason } => {
                                    // Section 5.4: Do NOT ACK when SQLite persistence fails
                                    let _ = self.send_nack(&peripheral, &control_char, negotiated_mtu, &event_id, sequence, "PERSIST_FAILED", &reason).await;
                                    if let Ok(mut g) = self.snapshot.lock() {
                                        g.last_error = Some(reason);
                                    }
                                }
                            }
                            observer.on_snapshot_changed(self.snapshot());
                        }
                        Ok(Some(SbpMessage::Ping { nonce, .. })) => {
                            let pong = SbpMessage::Pong {
                                protocol_version: PROTOCOL_VERSION.into(),
                                nonce,
                                timestamp_ms: now_ms(),
                            };
                            if let Ok(bytes) = serde_json::to_vec(&pong) {
                                let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                                if let Ok(frames) = encode_frames_checked(mid, &bytes, negotiated_mtu) {
                                    for frame in frames {
                                        let _ = peripheral.write(&control_char, &frame, WriteType::WithoutResponse).await;
                                    }
                                }
                            }
                        }
                        Ok(Some(SbpMessage::Status {
                            fault_incident,
                            fault_ack_incident_id,
                            ..
                        })) => {
                            if let Some(ack_id) = fault_ack_incident_id {
                                observer.mark_fault_incident_synced(&ack_id);
                            }
                            if let Some(mut inc) = fault_incident {
                                inc.synced_to_peer = true;
                                if observer.on_fault_incident(inc.clone()).is_ok() {
                                    let ack_msg = SbpMessage::Status {
                                        protocol_version: PROTOCOL_VERSION.into(),
                                        device_id: self.snapshot().device_id.unwrap_or_else(|| "win-desktop".into()),
                                        handshake_complete: true,
                                        pending_queue_size: 0,
                                        battery_pct: -1,
                                        thermal_status: "NOMINAL".into(),
                                        timestamp_ms: now_ms(),
                                        fault_incident: None,
                                        fault_ack_incident_id: Some(inc.incident_id),
                                    };
                                    if let Ok(bytes) = serde_json::to_vec(&ack_msg) {
                                        let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                                        if let Ok(frames) = encode_frames_checked(mid, &bytes, negotiated_mtu) {
                                            for f in frames {
                                                let _ = peripheral.write(&control_char, &f, WriteType::WithoutResponse).await;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Ok(_) => {}
                        Err(err) => {
                            if let Ok(mut g) = self.snapshot.lock() {
                                g.crc_error_count = reassembler.crc_errors;
                                g.last_error = Some(err.clone());
                            }
                            let _ = self.send_nack(&peripheral, &control_char, negotiated_mtu, "", 0, "FRAME_ERROR", &err).await;
                            observer.on_snapshot_changed(self.snapshot());
                        }
                    }
                }
            }
        }
        }
    }

    #[cfg(windows)]
    async fn run_winrt_session(
        &self,
        target_address: Option<&str>,
        observer: &Arc<dyn BleEventObserver>,
        cancel_rx: &mut watch::Receiver<bool>,
    ) -> Result<bool, String> {
        use crate::platform::windows::winrt_gatt::WinrtSbpSession;

        let addr_str = if let Some(addr) = target_address {
            addr.to_string()
        } else {
            if let Ok(mut g) = self.snapshot.lock() {
                g.reconnect_state = "SCANNING".into();
            }
            observer.on_snapshot_changed(self.snapshot());
            let adapter = self.get_adapter().await?;
            let peripheral = Self::find_peripheral(&adapter, None, cancel_rx).await?;
            peripheral.address().to_string()
        };

        if *cancel_rx.borrow() {
            return Ok(false);
        }

        if let Ok(mut g) = self.snapshot.lock() {
            g.reconnect_state = "CONNECTING_GATT".into();
        }
        observer.on_snapshot_changed(self.snapshot());

        let addr_connect = addr_str.clone();
        let mut session = tokio::select! {
            _ = wait_cancelled(cancel_rx) => return Ok(false),
            res = tokio::time::timeout(
                Duration::from_secs(12),
                tokio::task::spawn_blocking(move || WinrtSbpSession::connect_blocking(&addr_connect)),
            ) => {
                match res {
                    Ok(Ok(Ok(s))) => s,
                    Ok(Ok(Err(e))) => return Err(e),
                    Ok(Err(e)) => return Err(format!("WinRT connect task panicked: {e}")),
                    Err(_) => return Err("WinRT SBP GATT connect/discovery timed out (12s)".into()),
                }
            }
        };

        if let Ok(mut g) = self.snapshot.lock() {
            g.connected = true;
            g.ble_address = Some(addr_str.clone());
            g.device_name = Some(session.advertised_name.clone());
            g.pairing_status = if session.is_paired {
                PairingStatus::Paired
            } else {
                PairingStatus::Unpaired
            };
            g.security_status = if session.is_paired {
                SecurityStatus::Encrypted
            } else {
                SecurityStatus::Unknown
            };
            g.reconnect_state = "HANDSHAKING_SBP".into();
            g.last_error = None;
            g.last_comm_ms = Some(now_ms());
        }
        observer.on_snapshot_changed(self.snapshot());

        let mut reassembler = FrameReassembler::new();
        let mut negotiated_mtu: usize = 23;

        let hello = SbpMessage::Hello {
            protocol_version: PROTOCOL_VERSION.into(),
            client_id: "win-desktop-stage2".into(),
            client_name: "Phone Scanner Desktop".into(),
            requested_mtu: 247,
            timestamp_ms: now_ms(),
        };
        let hello_bytes = serde_json::to_vec(&hello).map_err(|e| e.to_string())?;
        let mut handshake_ok = false;

        for attempt in 1..=3u32 {
            if *cancel_rx.borrow() || *session.disconnected_rx.borrow() {
                session.close_cleanly();
                return Ok(false);
            }
            let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
            let frames = encode_frames_checked(mid, &hello_bytes, 23)?;
            for frame in &frames {
                if session.write_control_blocking(frame, true).is_err() {
                    session.write_control_blocking(frame, false)?;
                }
            }

            let deadline = Instant::now() + Duration::from_millis(2500);
            while Instant::now() < deadline {
                let remain = deadline.saturating_duration_since(Instant::now());
                tokio::select! {
                    _ = wait_cancelled(cancel_rx) => {
                        session.close_cleanly();
                        return Ok(false);
                    }
                    _ = wait_cancelled(&mut session.disconnected_rx) => {
                        return Err("BLE link disconnected during HELLO".into());
                    }
                    recv = tokio::time::timeout(remain, session.notifications_rx.recv()) => {
                        match recv {
                            Ok(Some(bytes)) => match reassembler.push_frame(&bytes) {
                                Ok(Some(SbpMessage::HelloAck {
                                    protocol_version,
                                    device_id,
                                    device_name,
                                    negotiated_mtu: mtu,
                                    accepted,
                                    ..
                                })) => {
                                    if !is_supported_protocol_version(&protocol_version) {
                                        session.close_cleanly();
                                        return Err(format!("Unsupported SBP protocol version: {}", protocol_version));
                                    }
                                    if !accepted {
                                        session.close_cleanly();
                                        return Err("Phone rejected SBP HELLO (check Android BLE allowlist)".into());
                                    }
                                    negotiated_mtu = (mtu as usize).max(23);
                                    if let Ok(mut g) = self.snapshot.lock() {
                                        let had_fault = g.active_fault.is_some();
                                        g.handshake_complete = true;
                                        g.device_id = Some(device_id);
                                        g.device_name = Some(device_name);
                                        g.protocol_version = Some(protocol_version);
                                        g.negotiated_mtu = negotiated_mtu as u16;
                                        g.active_fault = None;
                                        g.link_state = if had_fault {
                                            "RECOVERED".into()
                                        } else {
                                            "CONNECTED".into()
                                        };
                                        g.reconnect_state = "CONNECTED".into();
                                        g.last_comm_ms = Some(now_ms());
                                    }
                                    observer.on_snapshot_changed(self.snapshot());
                                    handshake_ok = true;
                                    break;
                                }
                                Ok(_) => {}
                                Err(e) => {
                                    if let Ok(mut g) = self.snapshot.lock() {
                                        g.crc_error_count = reassembler.crc_errors;
                                        g.last_error = Some(e);
                                    }
                                }
                            },
                            Ok(None) => return Err("BLE notification stream closed during HELLO".into()),
                            Err(_) => break,
                        }
                    }
                }
            }
            if handshake_ok {
                break;
            }
            if attempt == 3 {
                session.close_cleanly();
                return Err(
                    "SBP HELLO_ACK timed out after 3 attempts (authorize this PC in Phone Scanner -> Devices)".into(),
                );
            }
        }

        // Task A.2 (R2 & R3): Paginated per-peer fault sync with bounded retries (max 3 per incident per session);
        // Tracks BOTH in-flight ACKs AND initial send failures so a first-write failure is never missed by the retry tick.
        let peer_key = addr_str.to_ascii_uppercase();
        let mut fault_in_flight: std::collections::HashSet<String> = std::collections::HashSet::new();
        let mut fault_attempts: std::collections::HashMap<String, u8> = std::collections::HashMap::new();
        let mut fault_retry_needed = false;
        let dispatch_fault_batch = |in_flight: &mut std::collections::HashSet<String>,
                                    attempts: &mut std::collections::HashMap<String, u8>,
                                    retry_needed: &mut bool,
                                    session: &crate::platform::windows::winrt_gatt::WinrtSbpSession,
                                    mtu: usize| {
            let batch = observer.list_unsynced_fault_incidents_for_device(&peer_key, FAULT_SYNC_BATCH_SIZE);
            for unsynced_fault in batch {
                let cnt = attempts.get(&unsynced_fault.incident_id).copied().unwrap_or(0);
                if cnt >= MAX_FAULT_SYNC_RETRIES {
                    continue;
                }
                attempts.insert(unsynced_fault.incident_id.clone(), cnt + 1);
                in_flight.insert(unsynced_fault.incident_id.clone());
                let status_msg = SbpMessage::Status {
                    protocol_version: PROTOCOL_VERSION.into(),
                    device_id: self
                        .snapshot()
                        .device_id
                        .unwrap_or_else(|| "win-desktop".into()),
                    handshake_complete: true,
                    pending_queue_size: 0,
                    battery_pct: -1,
                    thermal_status: "NOMINAL".into(),
                    timestamp_ms: now_ms(),
                    fault_incident: Some(unsynced_fault.clone()),
                    fault_ack_incident_id: None,
                };
                if let Ok(bytes) = serde_json::to_vec(&status_msg) {
                    let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                    if let Ok(frames) = encode_frames_checked(mid, &bytes, mtu) {
                        for frame in frames {
                            if session.write_control_blocking(&frame, false).is_err() {
                                in_flight.remove(&unsynced_fault.incident_id);
                                if cnt + 1 < MAX_FAULT_SYNC_RETRIES {
                                    *retry_needed = true;
                                }
                                return;
                            }
                        }
                    }
                }
            }
        };
        dispatch_fault_batch(
            &mut fault_in_flight,
            &mut fault_attempts,
            &mut fault_retry_needed,
            &session,
            negotiated_mtu,
        );
        let mut fault_retry_tick = tokio::time::interval(Duration::from_secs(5));
        fault_retry_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        fault_retry_tick.tick().await; // consume immediate first tick

        // Main receive loop
        loop {
            tokio::select! {
                _ = wait_cancelled(cancel_rx) => {
                    session.close_cleanly();
                    return Ok(true);
                }
                _ = wait_cancelled(&mut session.disconnected_rx) => {
                    return Err("BLE link disconnected".into());
                }
                _ = fault_retry_tick.tick() => {
                    if !fault_in_flight.is_empty() || fault_retry_needed {
                        fault_in_flight.clear();
                        fault_retry_needed = false;
                        dispatch_fault_batch(
                            &mut fault_in_flight,
                            &mut fault_attempts,
                            &mut fault_retry_needed,
                            &session,
                            negotiated_mtu,
                        );
                    }
                }
                maybe_bytes = session.notifications_rx.recv() => {
                    let Some(bytes) = maybe_bytes else {
                        return Err("BLE link disconnected".into());
                    };
                    match reassembler.push_frame(&bytes) {
                        Ok(Some(SbpMessage::Scan {
                            event_id,
                            device_id,
                            sequence,
                            captured_at,
                            symbology,
                            raw_text,
                            raw_bytes,
                            append_enter,
                            ..
                        })) => {
                            let outcome = observer.on_scan_received(
                                event_id.clone(),
                                device_id,
                                sequence,
                                captured_at,
                                symbology,
                                raw_text,
                                raw_bytes,
                                append_enter,
                            );
                            match outcome {
                                ScanPersistOutcome::Inserted { received_at } => {
                                    let ack = SbpMessage::Ack {
                                        protocol_version: PROTOCOL_VERSION.into(),
                                        event_id,
                                        sequence,
                                        persisted: true,
                                        duplicate: false,
                                        received_at,
                                    };
                                    let abytes = serde_json::to_vec(&ack).map_err(|e| e.to_string())?;
                                    let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                                    for f in encode_frames_checked(mid, &abytes, negotiated_mtu)? {
                                        session.write_control_blocking(&f, false)?;
                                    }
                                    self.record_rx(false);
                                }
                                ScanPersistOutcome::Duplicate { received_at } => {
                                    let ack = SbpMessage::Ack {
                                        protocol_version: PROTOCOL_VERSION.into(),
                                        event_id,
                                        sequence,
                                        persisted: true,
                                        duplicate: true,
                                        received_at,
                                    };
                                    let abytes = serde_json::to_vec(&ack).map_err(|e| e.to_string())?;
                                    let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                                    for f in encode_frames_checked(mid, &abytes, negotiated_mtu)? {
                                        session.write_control_blocking(&f, false)?;
                                    }
                                    self.record_rx(true);
                                }
                                ScanPersistOutcome::Conflict { reason } => {
                                    let nack = SbpMessage::Nack {
                                        protocol_version: PROTOCOL_VERSION.into(),
                                        event_id,
                                        sequence,
                                        error_code: "EVENT_ID_CONFLICT".into(),
                                        reason: reason.clone(),
                                    };
                                    if let Ok(nbytes) = serde_json::to_vec(&nack) {
                                        let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                                        if let Ok(frames) = encode_frames_checked(mid, &nbytes, negotiated_mtu) {
                                            for f in frames {
                                                let _ = session.write_control_blocking(&f, false);
                                            }
                                        }
                                    }
                                    if let Ok(mut g) = self.snapshot.lock() {
                                        g.last_error = Some(reason);
                                    }
                                }
                                ScanPersistOutcome::Error { reason } => {
                                    let nack = SbpMessage::Nack {
                                        protocol_version: PROTOCOL_VERSION.into(),
                                        event_id,
                                        sequence,
                                        error_code: "PERSIST_FAILED".into(),
                                        reason: reason.clone(),
                                    };
                                    if let Ok(nbytes) = serde_json::to_vec(&nack) {
                                        let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                                        if let Ok(frames) = encode_frames_checked(mid, &nbytes, negotiated_mtu) {
                                            for f in frames {
                                                let _ = session.write_control_blocking(&f, false);
                                            }
                                        }
                                    }
                                    if let Ok(mut g) = self.snapshot.lock() {
                                        g.last_error = Some(reason);
                                    }
                                }
                            }
                            observer.on_snapshot_changed(self.snapshot());
                        }
                        Ok(Some(SbpMessage::Ping { nonce, .. })) => {
                            let pong = SbpMessage::Pong {
                                protocol_version: PROTOCOL_VERSION.into(),
                                nonce,
                                timestamp_ms: now_ms(),
                            };
                            if let Ok(pbytes) = serde_json::to_vec(&pong) {
                                let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                                if let Ok(frames) = encode_frames_checked(mid, &pbytes, negotiated_mtu) {
                                    for f in frames {
                                        let _ = session.write_control_blocking(&f, false);
                                    }
                                }
                            }
                        }
                        Ok(Some(SbpMessage::Status {
                            fault_incident,
                            fault_ack_incident_id,
                            ..
                        })) => {
                            if let Some(ack_id) = fault_ack_incident_id {
                                // R2: Peer-scoped ACK — Peer B can NEVER confirm Peer A's fault incident
                                if observer.mark_fault_incident_synced_for_device(&ack_id, &peer_key) {
                                    fault_in_flight.remove(&ack_id);
                                    fault_attempts.remove(&ack_id);
                                    if fault_in_flight.is_empty() {
                                        dispatch_fault_batch(
                                            &mut fault_in_flight,
                                            &mut fault_attempts,
                                            &mut fault_retry_needed,
                                            &session,
                                            negotiated_mtu,
                                        );
                                    }
                                }
                            }
                            if let Some(raw_inc) = fault_incident {
                                // R3: Validate peer-claimed CONFIRMED MIC evidence & deduplicate mic_failure_count by incident_id
                                let mut inc = validate_peer_fault_incident(raw_inc);
                                inc.device_id = peer_key.clone();
                                inc.synced_to_peer = true;
                                let already_seen = observer.fault_incident_exists(&inc.incident_id);
                                if observer.on_fault_incident(inc.clone()).is_ok() {
                                    if let Ok(mut g) = self.snapshot.lock() {
                                        g.last_fault = Some(inc.clone());
                                        if !already_seen
                                            && inc.fault_code == BleFaultCode::MicFailure
                                            && inc.confirmation_level == FaultConfirmationLevel::Confirmed
                                        {
                                            g.mic_failure_count += 1;
                                        }
                                    }
                                    observer.on_snapshot_changed(self.snapshot());
                                    let ack_msg = SbpMessage::Status {
                                        protocol_version: PROTOCOL_VERSION.into(),
                                        device_id: self.snapshot().device_id.unwrap_or_else(|| "win-desktop".into()),
                                        handshake_complete: true,
                                        pending_queue_size: 0,
                                        battery_pct: -1,
                                        thermal_status: "NOMINAL".into(),
                                        timestamp_ms: now_ms(),
                                        fault_incident: None,
                                        fault_ack_incident_id: Some(inc.incident_id),
                                    };
                                    if let Ok(bytes) = serde_json::to_vec(&ack_msg) {
                                        let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                                        if let Ok(frames) = encode_frames_checked(mid, &bytes, negotiated_mtu) {
                                            for f in frames {
                                                let _ = session.write_control_blocking(&f, false);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Ok(_) => {}
                        Err(err) => {
                            if let Ok(mut g) = self.snapshot.lock() {
                                g.crc_error_count = reassembler.crc_errors;
                                g.last_error = Some(err.clone());
                            }
                            let nack = SbpMessage::Nack {
                                protocol_version: PROTOCOL_VERSION.into(),
                                event_id: String::new(),
                                sequence: 0,
                                error_code: "FRAME_ERROR".into(),
                                reason: err,
                            };
                            if let Ok(nbytes) = serde_json::to_vec(&nack) {
                                let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
                                if let Ok(frames) = encode_frames_checked(mid, &nbytes, negotiated_mtu) {
                                    for f in frames {
                                        let _ = session.write_control_blocking(&f, false);
                                    }
                                }
                            }
                            observer.on_snapshot_changed(self.snapshot());
                        }
                    }
                }
            }
        }
    }

    async fn send_ack(
        &self,
        peripheral: &Peripheral,
        control_char: &btleplug::api::Characteristic,
        mtu: usize,
        event_id: &str,
        sequence: u64,
        duplicate: bool,
        received_at: i64,
    ) -> Result<(), String> {
        let ack = SbpMessage::Ack {
            protocol_version: PROTOCOL_VERSION.into(),
            event_id: event_id.to_string(),
            sequence,
            persisted: true,
            duplicate,
            received_at,
        };
        let bytes = serde_json::to_vec(&ack).map_err(|e| e.to_string())?;
        let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
        for frame in encode_frames_checked(mid, &bytes, mtu)? {
            peripheral
                .write(control_char, &frame, WriteType::WithoutResponse)
                .await
                .map_err(|e| format!("ACK write failed: {e}"))?;
        }
        Ok(())
    }

    async fn send_nack(
        &self,
        peripheral: &Peripheral,
        control_char: &btleplug::api::Characteristic,
        mtu: usize,
        event_id: &str,
        sequence: u64,
        error_code: &str,
        reason: &str,
    ) -> Result<(), String> {
        let nack = SbpMessage::Nack {
            protocol_version: PROTOCOL_VERSION.into(),
            event_id: event_id.to_string(),
            sequence,
            error_code: error_code.to_string(),
            reason: reason.to_string(),
        };
        let bytes = serde_json::to_vec(&nack).map_err(|e| e.to_string())?;
        let mid = self.msg_id.fetch_add(1, Ordering::Relaxed);
        for frame in encode_frames_checked(mid, &bytes, mtu)? {
            peripheral
                .write(control_char, &frame, WriteType::WithoutResponse)
                .await
                .map_err(|e| format!("NACK write failed: {e}"))?;
        }
        Ok(())
    }

    fn record_rx(&self, duplicate: bool) {
        let now = Instant::now();
        let rate = if let Ok(mut ts) = self.rx_timestamps.lock() {
            ts.push(now);
            ts.retain(|t| now.duration_since(*t) <= Duration::from_secs(60));
            ts.len() as f64
        } else {
            0.0
        };
        if let Ok(mut g) = self.snapshot.lock() {
            g.received_count += 1;
            g.ack_sent_count += 1;
            if duplicate {
                g.duplicate_count += 1;
            }
            g.last_comm_ms = Some(now_ms());
            g.rx_rate_per_min = rate;
        }
    }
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
    use std::sync::atomic::AtomicUsize;

    #[test]
    fn reconnect_backoff_follows_exponential_schedule_with_jitter() {
        let expected_base = [1000u64, 2000, 5000, 10000, 30000, 60000, 60000];
        for (idx, base) in expected_base.iter().enumerate() {
            let d = compute_reconnect_backoff(idx, 12345 + idx as u64);
            let ms = d.as_millis() as u64;
            let lo = (base * 85) / 100;
            let hi = (base * 115) / 100;
            assert!(
                ms >= lo && ms <= hi,
                "attempt {idx}: {ms}ms not within [{lo}, {hi}]"
            );
        }
    }

    #[tokio::test]
    async fn per_session_cancellation_prevents_overlapping_ble_loops() {
        let active: Arc<tokio::sync::Mutex<Option<(u64, watch::Sender<bool>, tokio::task::JoinHandle<()>)>>> =
            Arc::new(tokio::sync::Mutex::new(None));
        let generation = Arc::new(AtomicU64::new(0));
        let live_workers = Arc::new(AtomicUsize::new(0));
        let max_concurrent = Arc::new(AtomicUsize::new(0));

        // Simulate 6 rapid consecutive connect / switch-device clicks
        for _ in 0..6 {
            let mut guard = active.lock().await;
            if let Some((_old_gen, old_tx, old_handle)) = guard.take() {
                let _ = old_tx.send(true);
                let _ = old_handle.await;
            }
            let gen_id = generation.fetch_add(1, Ordering::SeqCst) + 1;
            let (tx, mut rx) = watch::channel(false);
            let live_c = Arc::clone(&live_workers);
            let max_c = Arc::clone(&max_concurrent);
            let handle = tokio::spawn(async move {
                let cur = live_c.fetch_add(1, Ordering::SeqCst) + 1;
                max_c.fetch_max(cur, Ordering::SeqCst);
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(30)) => {},
                    _ = wait_cancelled(&mut rx) => {},
                }
                live_c.fetch_sub(1, Ordering::SeqCst);
            });
            *guard = Some((gen_id, tx, handle));
            drop(guard);
            tokio::time::sleep(Duration::from_millis(5)).await;
        }

        // Disconnect final session
        let mut guard = active.lock().await;
        if let Some((_g, tx, h)) = guard.take() {
            let _ = tx.send(true);
            let _ = h.await;
        }
        assert_eq!(live_workers.load(Ordering::SeqCst), 0);
        assert_eq!(max_concurrent.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn fault_classifier_distinguishes_confirmed_mic_auth_and_ordinary_disconnect() {
        // 1. Ordinary disconnect MUST NOT be classified as MIC_FAILURE and MUST NOT fabricate hci_status
        let ord = classify_windows_ble_fault(
            "BLE link disconnected",
            None,
            None,
            "dev-xiaomi13",
            "sess-1",
        );
        assert_eq!(ord.fault_code, BleFaultCode::UnknownDisconnect);
        assert_eq!(ord.confirmation_level, FaultConfirmationLevel::Observed);
        assert_eq!(ord.hci_status, None);

        // 2. Explicit HCI 0x3D -> CONFIRMED MIC_FAILURE
        let mic = classify_windows_ble_fault(
            "HCI connection terminated due to MIC failure",
            Some(0x3D),
            None,
            "dev-xiaomi13",
            "sess-2",
        );
        assert_eq!(mic.fault_code, BleFaultCode::MicFailure);
        assert_eq!(mic.confirmation_level, FaultConfirmationLevel::Confirmed);
        assert_eq!(mic.hci_status, Some(0x3D));

        // 3. Explicit WinRT HRESULT 0x80650005 -> CONFIRMED AUTHENTICATION_FAILURE
        let auth = classify_windows_ble_fault(
            "Failed to subscribe: HRESULT(0x80650005)",
            None,
            None,
            "dev-xiaomi13",
            "sess-3",
        );
        assert_eq!(auth.fault_code, BleFaultCode::AuthenticationFailure);
        assert_eq!(auth.confirmation_level, FaultConfirmationLevel::Confirmed);
        assert_eq!(auth.hci_status, None);

        // 4. String mentioning "MIC" without actual HCI 0x3D -> NOT confirmed MIC_FAILURE
        let fake_mic = classify_windows_ble_fault(
            "generic error mentioning MIC word",
            None,
            None,
            "dev-xiaomi13",
            "sess-4",
        );
        assert_ne!(fake_mic.fault_code, BleFaultCode::MicFailure);
        assert_eq!(fake_mic.hci_status, None);

        // 5. Protocol rejection, authorization denied, and user disconnect are distinct codes
        let proto = classify_windows_ble_fault(
            "Unsupported SBP protocol version: 2.0",
            None,
            None,
            "dev-xiaomi15",
            "sess-5",
        );
        assert_eq!(proto.fault_code, BleFaultCode::ProtocolRejected);
        let authz = classify_windows_ble_fault(
            "Phone rejected SBP HELLO (check Android BLE allowlist)",
            None,
            None,
            "dev-xiaomi15",
            "sess-6",
        );
        assert_eq!(authz.fault_code, BleFaultCode::AuthorizationDenied);
        let user_disc = classify_windows_ble_fault(
            "CANCELLED",
            None,
            None,
            "dev-xiaomi15",
            "sess-7",
        );
        assert_eq!(user_disc.fault_code, BleFaultCode::UserDisconnect);
    }

    #[test]
    fn sqlite_fault_sync_preserves_multi_incident_order_and_requires_ack() {
        let db = crate::storage::SqliteStorage::open_in_memory().unwrap();
        for i in 1..=3i64 {
            db.save_ble_fault_incident(&BleFaultIncident {
                incident_id: format!("inc-{i}"),
                device_id: "dev-1".into(),
                session_id: format!("s-{i}"),
                fault_code: if i == 2 {
                    BleFaultCode::MicFailure
                } else {
                    BleFaultCode::UnknownDisconnect
                },
                fault_source: "WINDOWS_DESKTOP".into(),
                occurred_at: 1000 + i * 100,
                platform_status: None,
                hci_status: if i == 2 { Some(0x3D) } else { None },
                diagnostic_details: format!("fault {i}"),
                confirmation_level: if i == 2 {
                    FaultConfirmationLevel::Confirmed
                } else {
                    FaultConfirmationLevel::Observed
                },
                synced_to_peer: false,
            })
            .unwrap();
        }
        // All 3 unsynced incidents returned in ascending chronological order
        let unsynced = db.list_unsynced_fault_incidents().unwrap();
        assert_eq!(unsynced.len(), 3);
        assert_eq!(unsynced[0].incident_id, "inc-1");
        assert_eq!(unsynced[2].incident_id, "inc-3");

        // Only after explicit Fault ACK for inc-1 does inc-1 leave unsynced list; inc-2 & inc-3 remain for retry
        db.mark_ble_fault_synced("inc-1").unwrap();
        let remaining = db.list_unsynced_fault_incidents().unwrap();
        assert_eq!(remaining.len(), 2);
        assert_eq!(remaining[0].incident_id, "inc-2");

        // Idempotent upsert by incident_id never duplicates
        db.save_ble_fault_incident(&unsynced[1]).unwrap();
        assert_eq!(db.list_ble_fault_incidents(50).unwrap().len(), 3);
    }

    #[test]
    fn r2_peer_isolation_blocks_cross_device_sync_and_ack() {
        let db = crate::storage::SqliteStorage::open_in_memory().unwrap();
        db.save_ble_fault_incident(&BleFaultIncident {
            incident_id: "inc-peer-a".into(),
            device_id: "AA:BB:CC:DD:EE:01".into(),
            session_id: "s-a".into(),
            fault_code: BleFaultCode::UnknownDisconnect,
            fault_source: "WINDOWS_DESKTOP".into(),
            occurred_at: 1000,
            platform_status: None,
            hci_status: None,
            diagnostic_details: "peer A drop".into(),
            confirmation_level: FaultConfirmationLevel::Observed,
            synced_to_peer: false,
        })
        .unwrap();

        // Peer B MUST NOT see Peer A's unsynced faults
        let for_b = db
            .list_unsynced_fault_incidents_for_device("AA:BB:CC:DD:EE:02", 20)
            .unwrap();
        assert!(for_b.is_empty());

        // Peer B MUST NOT be able to ACK Peer A's fault
        let acked_by_b = db
            .mark_ble_fault_synced_for_device("inc-peer-a", "AA:BB:CC:DD:EE:02")
            .unwrap();
        assert!(!acked_by_b);

        // Peer A still sees its unsynced fault and CAN ACK it
        let for_a = db
            .list_unsynced_fault_incidents_for_device("aa:bb:cc:dd:ee:01", 20)
            .unwrap();
        assert_eq!(for_a.len(), 1);
        assert!(db
            .mark_ble_fault_synced_for_device("inc-peer-a", "AA:BB:CC:DD:EE:01")
            .unwrap());
        assert!(db
            .list_unsynced_fault_incidents_for_device("AA:BB:CC:DD:EE:01", 20)
            .unwrap()
            .is_empty());
    }

    #[test]
    fn r3_hello_timeout_is_not_confirmed_auth_denied_and_over_100_paginates() {
        // HELLO_ACK timeout mentioning "authorize this PC" must be ConnectionTimeout/Observed, NOT AuthorizationDenied
        let timeout_inc = classify_windows_ble_fault(
            "SBP HELLO_ACK timed out after 3 attempts (authorize this PC in Phone Scanner -> Devices)",
            None,
            None,
            "AA:BB:CC:DD:EE:01",
            "sess-t",
        );
        assert_eq!(timeout_inc.fault_code, BleFaultCode::ConnectionTimeout);
        assert_eq!(timeout_inc.confirmation_level, FaultConfirmationLevel::Observed);

        // Unverified peer CONFIRMED MIC_FAILURE (missing HCI 0x3D) downgrades to Inferred
        let bad_mic = validate_peer_fault_incident(BleFaultIncident {
            incident_id: "fake-mic".into(),
            device_id: "AA:BB:CC:DD:EE:01".into(),
            session_id: "s".into(),
            fault_code: BleFaultCode::MicFailure,
            fault_source: "ANDROID_PHONE".into(),
            occurred_at: 2000,
            platform_status: None,
            hci_status: None,
            diagnostic_details: "missing hci".into(),
            confirmation_level: FaultConfirmationLevel::Confirmed,
            synced_to_peer: false,
        });
        assert_eq!(bad_mic.confirmation_level, FaultConfirmationLevel::Inferred);

        // >100 incidents (125) drain cleanly across paginated batches of 20
        let db = crate::storage::SqliteStorage::open_in_memory().unwrap();
        for i in 0..125i64 {
            db.save_ble_fault_incident(&BleFaultIncident {
                incident_id: format!("page-inc-{i:03}"),
                device_id: "AA:BB:CC:DD:EE:01".into(),
                session_id: "s-page".into(),
                fault_code: BleFaultCode::UnknownDisconnect,
                fault_source: "WINDOWS_DESKTOP".into(),
                occurred_at: 10000 + i,
                platform_status: None,
                hci_status: None,
                diagnostic_details: "paged".into(),
                confirmation_level: FaultConfirmationLevel::Observed,
                synced_to_peer: false,
            })
            .unwrap();
        }
        assert!(db.fault_incident_exists("page-inc-000").unwrap());
        assert!(!db.fault_incident_exists("non-existent").unwrap());

        let mut total_acked = 0usize;
        loop {
            let batch = db
                .list_unsynced_fault_incidents_for_device("AA:BB:CC:DD:EE:01", FAULT_SYNC_BATCH_SIZE)
                .unwrap();
            if batch.is_empty() {
                break;
            }
            assert!(batch.len() <= FAULT_SYNC_BATCH_SIZE);
            for inc in batch {
                assert!(db
                    .mark_ble_fault_synced_for_device(&inc.incident_id, "AA:BB:CC:DD:EE:01")
                    .unwrap());
                total_acked += 1;
            }
        }
        assert_eq!(total_acked, 125);
    }
}
