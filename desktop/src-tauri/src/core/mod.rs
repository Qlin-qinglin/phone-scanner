//! Cross-platform domain models and backend trait abstractions (Section 3.3).
//! Business logic depends ONLY on these traits — Windows WinRT/Win32 implementations live in `platform::windows`.

use serde::{Deserialize, Serialize};
use std::future::Future;
use std::pin::Pin;

pub type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum InputMode {
    ReceiveOnly,
    PreviewConfirm,
    AutoType,
}

impl Default for InputMode {
    fn default() -> Self {
        Self::PreviewConfirm
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum InputJobStatus {
    Pending,
    WaitingConfirmation,
    Dispatching,
    Submitted,
    Failed,
    NeedsReview,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum AppendEnterOverride {
    FollowDeviceHint,
    ForceOff,
    ForceSmart,
    ForceAlways,
}

impl Default for AppendEnterOverride {
    fn default() -> Self {
        Self::FollowDeviceHint
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum PairingStatus {
    Unpaired,
    Pairing,
    Paired,
    Failed,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum SecurityStatus {
    Unknown,
    UnencryptedExperimental,
    /// Link is paired and encrypted GATT access succeeded (without explicit MITM assertion)
    Encrypted,
    /// Link is both encrypted and MITM-authenticated
    EncryptedAuthenticated,
    MicFailure,
    AuthRequired,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum BleFaultCode {
    MicFailure,
    AuthenticationFailure,
    EncryptionFailure,
    RemoteDisconnect,
    ConnectionTimeout,
    AdapterUnavailable,
    ServiceDiscoveryFailure,
    GattError,
    UnknownDisconnect,
    UserDisconnect,
    ProtocolRejected,
    AuthorizationDenied,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum FaultConfirmationLevel {
    Confirmed,
    Observed,
    Inferred,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct BleFaultIncident {
    pub incident_id: String,
    pub device_id: String,
    pub session_id: String,
    pub fault_code: BleFaultCode,
    pub fault_source: String,
    pub occurred_at: i64,
    #[serde(default)]
    pub platform_status: Option<String>,
    #[serde(default)]
    pub hci_status: Option<u16>,
    pub diagnostic_details: String,
    pub confirmation_level: FaultConfirmationLevel,
    #[serde(default)]
    pub synced_to_peer: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveredDevice {
    pub system_device_id: String,
    pub ble_address: String,
    pub name: String,
    pub rssi: Option<i16>,
    pub has_sbp_service: bool,
    pub is_paired: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceRecord {
    pub device_id: String,
    pub system_device_id: String,
    pub ble_address: String,
    pub display_name: String,
    pub alias: Option<String>,
    pub first_seen: i64,
    pub last_seen: i64,
    pub pairing_status: PairingStatus,
    pub authorization_status: String,
    pub security_status: SecurityStatus,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ScanEventRecord {
    pub event_id: String,
    pub device_id: String,
    pub sequence: u64,
    pub captured_at: i64,
    pub received_at: i64,
    pub symbology: String,
    pub raw_text: String,
    pub raw_bytes: Option<String>,
    pub append_enter: Option<bool>,
    pub receive_status: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct InputJobRecord {
    pub job_id: String,
    pub event_id: String,
    pub input_mode: InputMode,
    pub status: InputJobStatus,
    pub created_at: i64,
    pub started_at: Option<i64>,
    pub completed_at: Option<i64>,
    pub error_code: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct InputProfile {
    pub profile_id: String,
    pub name: String,
    pub input_mode: InputMode,
    pub append_enter_override: AppendEnterOverride,
    pub batch_size: u32,
    pub batch_delay_ms: u32,
    pub newline_barrier_ms: u32,
    pub created_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ForegroundWindowInfo {
    pub hwnd: isize,
    pub title: String,
    pub process_name: String,
    pub pid: u32,
    pub self_elevated: bool,
    pub target_elevated: Option<bool>,
    pub uipi_blocked_likely: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TextInjectionOptions {
    pub append_enter: bool,
    pub batch_size: usize,
    pub batch_delay_ms: u64,
    pub newline_barrier_ms: u64,
    pub expected_hwnd: Option<isize>,
    #[serde(default)]
    pub use_clipboard_paste: bool,
}

impl Default for TextInjectionOptions {
    fn default() -> Self {
        Self {
            append_enter: false,
            batch_size: 2,
            batch_delay_ms: 12,
            newline_barrier_ms: 20,
            expected_hwnd: None,
            use_clipboard_paste: false,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TextInjectionReport {
    pub utf16_units: usize,
    pub events_sent: usize,
    pub events_expected: usize,
    pub elapsed_ms: f64,
    pub focus_changed_mid_input: bool,
    pub uipi_blocked_likely: bool,
    #[serde(default)]
    pub partial_input_uncertain: bool,
    #[serde(default)]
    pub paused_mid_input: bool,
    #[serde(default)]
    pub detail_error: Option<String>,
}

/// Platform-agnostic BLE Central transport interface.
pub trait BleCentralTransport: Send + Sync {
    fn scan_devices(&self, duration_secs: u64) -> BoxFuture<'_, Result<Vec<DiscoveredDevice>, String>>;
    fn disconnect(&self) -> BoxFuture<'_, Result<(), String>>;
}

/// Platform-agnostic OS Unicode text input backend.
pub trait TextInputBackend: Send + Sync {
    fn inspect_foreground(&self) -> ForegroundWindowInfo;
    fn inject_unicode_text(
        &self,
        raw_text: &str,
        opts: &TextInjectionOptions,
    ) -> Result<TextInjectionReport, String>;
    fn inject_unicode_text_interruptible(
        &self,
        raw_text: &str,
        opts: &TextInjectionOptions,
        should_pause: &dyn Fn() -> bool,
    ) -> Result<TextInjectionReport, String> {
        let _ = should_pause;
        self.inject_unicode_text(raw_text, opts)
    }
}

/// Platform-agnostic OS Bluetooth pairing backend.
pub trait DevicePairingBackend: Send + Sync {
    fn is_paired(&self, ble_address: &str) -> Result<bool, String>;
}

/// Platform-agnostic durable storage repository contract.
pub trait StorageRepository: Send + Sync {
    fn ping(&self) -> Result<(), String>;
}
