//! Windows WinRT BLE LE Custom Pairing backend (Section 4.3 & Section 6).
//!
//! Uses `DeviceInformationCustomPairing::PairWithProtectionLevelAsync(ConfirmPinMatch | ConfirmOnly, EncryptionAndAuthentication)`.
//! Never auto-accepts pairing requests: forwards the 6-digit PIN to the Desktop UI via callback
//! and blocks inside a WinRT deferral until the user explicitly confirms or cancels in the GUI.

use crate::core::DevicePairingBackend;
use serde::{Deserialize, Serialize};
use std::sync::{Arc, Mutex};
use tokio::sync::oneshot;
use windows::Devices::Bluetooth::{BluetoothCacheMode, BluetoothLEDevice};
use windows::Devices::Enumeration::{
    DeviceInformationCustomPairing, DevicePairingKinds, DevicePairingProtectionLevel,
    DevicePairingRequestedEventArgs, DevicePairingResultStatus,
};
use windows::Foundation::TypedEventHandler;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingPromptEvent {
    pub ble_address: String,
    pub device_name: String,
    pub pairing_kind: String,
    pub pin: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingOutcome {
    pub success: bool,
    pub status_code: i32,
    pub status_label: String,
    pub message: String,
}

pub struct WindowsPairingBackend {
    pending_confirm: Arc<Mutex<Option<oneshot::Sender<bool>>>>,
}

impl Default for WindowsPairingBackend {
    fn default() -> Self {
        Self::new()
    }
}

impl WindowsPairingBackend {
    pub fn new() -> Self {
        Self {
            pending_confirm: Arc::new(Mutex::new(None)),
        }
    }

    pub fn respond_pairing_confirmation(&self, accept: bool) -> Result<(), String> {
        let mut guard = self.pending_confirm.lock().map_err(|_| "lock poisoned")?;
        if let Some(tx) = guard.take() {
            tx.send(accept)
                .map_err(|_| "pairing waiter already closed".to_string())
        } else {
            Err("No active pairing confirmation pending".to_string())
        }
    }

    pub fn parse_ble_address(addr: &str) -> Result<u64, String> {
        let cleaned: String = addr.chars().filter(|c| c.is_ascii_hexdigit()).collect();
        if cleaned.len() != 12 {
            return Err(format!("Invalid BLE address: {}", addr));
        }
        u64::from_str_radix(&cleaned, 16).map_err(|e| format!("Invalid BLE hex address: {}", e))
    }

    /// Forces Windows WinRT to bypass its stale paired-device GATT cache (`BluetoothCacheMode::Uncached`)
    /// so dynamically added Android GATT Server services (SBP `7e4a0001-...`) and their characteristics
    /// become visible immediately without requiring unpair/re-pair.
    pub fn refresh_gatt_services_uncached(ble_address: &str) -> Result<usize, String> {
        let addr_u64 = Self::parse_ble_address(ble_address)?;
        let dev = BluetoothLEDevice::FromBluetoothAddressAsync(addr_u64)
            .map_err(|e| format!("FromBluetoothAddressAsync failed: {e}"))?
            .get()
            .map_err(|e| format!("FromBluetoothAddressAsync.get failed: {e}"))?;

        let sbp_guid = windows::core::GUID::from_u128(0x7e4a0001_8b2d_4c1f_9a3e_5f6c7d8e9a00);
        let svc_res = dev
            .GetGattServicesForUuidWithCacheModeAsync(sbp_guid, BluetoothCacheMode::Uncached)
            .map_err(|e| format!("GetGattServicesForUuidWithCacheModeAsync failed: {e}"))?
            .get()
            .map_err(|e| format!("GetGattServicesForUuidWithCacheModeAsync.get failed: {e}"))?;

        let services = svc_res
            .Services()
            .map_err(|e| format!("Services() failed: {e}"))?;
        let count = services.Size().unwrap_or(0) as usize;
        for i in 0..count {
            if let Ok(svc) = services.GetAt(i as u32) {
                let _ = svc
                    .GetCharacteristicsWithCacheModeAsync(BluetoothCacheMode::Uncached)
                    .and_then(|op| op.get());
            }
        }
        Ok(count)
    }

    /// Initiates WinRT BLE LE pairing on a blocking worker thread, emitting a `PairingPromptEvent`
    /// to the UI whenever Windows asks for PIN verification or confirmation.
    pub fn pair_device_blocking<F>(
        &self,
        ble_address: &str,
        device_name: &str,
        on_prompt: F,
    ) -> Result<PairingOutcome, String>
    where
        F: Fn(PairingPromptEvent) + Send + Sync + 'static,
    {
        let addr_u64 = Self::parse_ble_address(ble_address)?;
        let dev = BluetoothLEDevice::FromBluetoothAddressAsync(addr_u64)
            .map_err(|e| format!("FromBluetoothAddressAsync failed: {e}"))?
            .get()
            .map_err(|e| format!("FromBluetoothAddressAsync.get failed: {e}"))?;

        let info = dev
            .DeviceInformation()
            .map_err(|e| format!("DeviceInformation failed: {e}"))?;
        let pairing = info
            .Pairing()
            .map_err(|e| format!("Pairing failed: {e}"))?;

        if pairing.IsPaired().unwrap_or(false) {
            return Ok(PairingOutcome {
                success: true,
                status_code: DevicePairingResultStatus::AlreadyPaired.0,
                status_label: "AlreadyPaired".into(),
                message: "Device is already LE-paired in Windows.".into(),
            });
        }

        let custom = pairing
            .Custom()
            .map_err(|e| format!("Pairing.Custom() failed: {e}"))?;

        let confirm_slot = Arc::clone(&self.pending_confirm);
        let on_prompt = Arc::new(on_prompt);
        let addr_owned = ble_address.to_string();
        let name_owned = device_name.to_string();

        let handler = TypedEventHandler::<
            DeviceInformationCustomPairing,
            DevicePairingRequestedEventArgs,
        >::new(move |_sender, args_opt| {
            if let Some(args) = args_opt.as_ref() {
                let deferral = args.GetDeferral().ok();
                let kind = args.PairingKind().unwrap_or(DevicePairingKinds::None);
                let (kind_str, pin) = match kind {
                    DevicePairingKinds::ConfirmPinMatch => (
                        "ConfirmPinMatch".to_string(),
                        args.Pin().ok().map(|s| s.to_string()),
                    ),
                    DevicePairingKinds::ConfirmOnly => ("ConfirmOnly".to_string(), None),
                    other => (format!("{:?}", other), None),
                };

                let (tx, rx) = oneshot::channel::<bool>();
                if let Ok(mut guard) = confirm_slot.lock() {
                    *guard = Some(tx);
                }

                on_prompt(PairingPromptEvent {
                    ble_address: addr_owned.clone(),
                    device_name: name_owned.clone(),
                    pairing_kind: kind_str,
                    pin,
                });

                // Block inside WinRT deferral thread until user clicks Confirm or Cancel in Desktop GUI
                let accepted = rx.blocking_recv().unwrap_or(false);
                if accepted {
                    let _ = args.Accept();
                }

                if let Some(d) = deferral {
                    let _ = d.Complete();
                }
            }
            Ok(())
        });

        let token = custom
            .PairingRequested(&handler)
            .map_err(|e| format!("Register PairingRequested failed: {e}"))?;

        let kinds = DevicePairingKinds::ConfirmPinMatch | DevicePairingKinds::ConfirmOnly;
        let res = custom
            .PairWithProtectionLevelAsync(
                kinds,
                DevicePairingProtectionLevel::EncryptionAndAuthentication,
            )
            .map_err(|e| format!("PairWithProtectionLevelAsync failed: {e}"))?
            .get()
            .map_err(|e| format!("PairWithProtectionLevelAsync.get failed: {e}"))?;

        let _ = custom.RemovePairingRequested(token);
        if let Ok(mut guard) = self.pending_confirm.lock() {
            *guard = None;
        }

        let status = res
            .Status()
            .map_err(|e| format!("Pairing status failed: {e}"))?;
        let success = status == DevicePairingResultStatus::Paired
            || status == DevicePairingResultStatus::AlreadyPaired;

        Ok(PairingOutcome {
            success,
            status_code: status.0,
            status_label: format!("{:?}", status),
            message: if success {
                "Windows BLE LE pairing succeeded. Please also authorize this PC in Phone Scanner Android -> Devices.".into()
            } else {
                format!("BLE LE pairing failed with WinRT status {:?}", status)
            },
        })
    }
}

impl DevicePairingBackend for WindowsPairingBackend {
    fn is_paired(&self, ble_address: &str) -> Result<bool, String> {
        let addr_u64 = Self::parse_ble_address(ble_address)?;
        let dev = BluetoothLEDevice::FromBluetoothAddressAsync(addr_u64)
            .map_err(|e| format!("FromBluetoothAddressAsync failed: {e}"))?
            .get()
            .map_err(|e| format!("FromBluetoothAddressAsync.get failed: {e}"))?;
        let info = dev
            .DeviceInformation()
            .map_err(|e| format!("DeviceInformation failed: {e}"))?;
        let pairing = info
            .Pairing()
            .map_err(|e| format!("Pairing failed: {e}"))?;
        Ok(pairing.IsPaired().unwrap_or(false))
    }
}
