//! Direct Windows WinRT BLE GATT client for SBP 1.0 (`7e4a0001-8b2d-4c1f-9a3e-5f6c7d8e9a00`).
//!
//! Queries ONLY the single SBP Service UUID via `GetGattServicesForUuidWithCacheModeAsync(..., Uncached)`,
//! completely bypassing `btleplug`'s full-phone GATT enumeration that hangs on Android 15 / HyperOS 2
//! system services (e.g. Xiaomi 15) and eliminating stale paired-device GATT cache issues.

use crate::platform::windows::pairing::WindowsPairingBackend;
use tokio::sync::{mpsc, watch};
use windows::core::GUID;
use windows::Devices::Bluetooth::GenericAttributeProfile::{
    GattCharacteristic, GattClientCharacteristicConfigurationDescriptorValue,
    GattCommunicationStatus, GattDeviceService, GattValueChangedEventArgs, GattWriteOption,
};
use windows::Devices::Bluetooth::{
    BluetoothCacheMode, BluetoothConnectionStatus, BluetoothLEDevice,
};
use windows::Foundation::TypedEventHandler;
use windows::Storage::Streams::{DataReader, DataWriter, IBuffer};

const SBP_SERVICE_GUID: GUID = GUID::from_u128(0x7e4a0001_8b2d_4c1f_9a3e_5f6c7d8e9a00);
const SCAN_DATA_GUID: GUID = GUID::from_u128(0x7e4a0002_8b2d_4c1f_9a3e_5f6c7d8e9a00);
const CONTROL_GUID: GUID = GUID::from_u128(0x7e4a0003_8b2d_4c1f_9a3e_5f6c7d8e9a00);
const DEVICE_INFO_GUID: GUID = GUID::from_u128(0x7e4a0005_8b2d_4c1f_9a3e_5f6c7d8e9a00);

fn buffer_to_vec(buf: &IBuffer) -> Result<Vec<u8>, String> {
    let len = buf.Length().map_err(|e| format!("IBuffer.Length failed: {e}"))? as usize;
    if len == 0 {
        return Ok(Vec::new());
    }
    let reader =
        DataReader::FromBuffer(buf).map_err(|e| format!("DataReader::FromBuffer failed: {e}"))?;
    let mut out = vec![0u8; len];
    reader
        .ReadBytes(&mut out)
        .map_err(|e| format!("DataReader::ReadBytes failed: {e}"))?;
    Ok(out)
}

fn vec_to_buffer(data: &[u8]) -> Result<IBuffer, String> {
    let writer = DataWriter::new().map_err(|e| format!("DataWriter::new failed: {e}"))?;
    writer
        .WriteBytes(data)
        .map_err(|e| format!("DataWriter::WriteBytes failed: {e}"))?;
    writer
        .DetachBuffer()
        .map_err(|e| format!("DataWriter::DetachBuffer failed: {e}"))
}

pub struct WinrtSbpSession {
    device: BluetoothLEDevice,
    service: GattDeviceService,
    scan_data_char: GattCharacteristic,
    control_char: GattCharacteristic,
    value_token: i64,
    conn_token: i64,
    pub advertised_name: String,
    pub is_paired: bool,
    pub notifications_rx: mpsc::UnboundedReceiver<Vec<u8>>,
    pub disconnected_rx: watch::Receiver<bool>,
}

// WinRT COM pointers are agile / MTA-safe for cross-thread handoff into tokio blocking tasks.
unsafe impl Send for WinrtSbpSession {}

impl WinrtSbpSession {
    /// Connects directly to `ble_address` via WinRT, queries ONLY the SBP Service UUID uncached,
    /// reads optional DEVICE_INFO, and subscribes to encrypted SCAN_DATA notifications.
    pub fn connect_blocking(ble_address: &str) -> Result<Self, String> {
        let addr_u64 = WindowsPairingBackend::parse_ble_address(ble_address)?;
        let device = BluetoothLEDevice::FromBluetoothAddressAsync(addr_u64)
            .map_err(|e| format!("WinRT FromBluetoothAddressAsync failed: {e}"))?
            .get()
            .map_err(|e| format!("WinRT FromBluetoothAddressAsync.get failed: {e}"))?;

        let is_paired = device
            .DeviceInformation()
            .and_then(|di| di.Pairing())
            .and_then(|p| p.IsPaired())
            .unwrap_or(false);

        // Step 2: Query SBP Service UUID with Cached FIRST (~50-100ms).
        // On Windows 11 Build 26200/26300 + Android 15/16 (HyperOS 3), calling Uncached directly
        // before Cached can stall in MS_BTHLE during PHY update. Only fall back to Uncached when
        // Cached returns 0 services (e.g. phone was previously paired for HID before SBP started).
        let t_svc = std::time::Instant::now();
        let mut svc_res = device
            .GetGattServicesForUuidWithCacheModeAsync(SBP_SERVICE_GUID, BluetoothCacheMode::Cached)
            .map_err(|e| format!("Step2(Cached) GetGattServicesForUuid failed: {e}"))?
            .get()
            .map_err(|e| format!("Step2(Cached) GetGattServicesForUuid.get failed: {e}"))?;

        let cached_count = svc_res
            .Services()
            .ok()
            .and_then(|s| s.Size().ok())
            .unwrap_or(0);
        if svc_res.Status().ok() != Some(GattCommunicationStatus::Success) || cached_count == 0 {
            svc_res = device
                .GetGattServicesForUuidWithCacheModeAsync(
                    SBP_SERVICE_GUID,
                    BluetoothCacheMode::Uncached,
                )
                .map_err(|e| format!("Step2(Uncached) GetGattServicesForUuid failed: {e}"))?
                .get()
                .map_err(|e| format!("Step2(Uncached) GetGattServicesForUuid.get failed: {e}"))?;
        }

        let svc_status = svc_res
            .Status()
            .map_err(|e| format!("Step2 GattServicesResult.Status failed: {e}"))?;
        if svc_status != GattCommunicationStatus::Success {
            let proto_err = svc_res.ProtocolError().ok().and_then(|r| r.Value().ok());
            return Err(format!(
                "Step2 SBP service discovery failed ({}ms): status={:?} protocol_error={:?}",
                t_svc.elapsed().as_millis(),
                svc_status,
                proto_err
            ));
        }

        let services = svc_res
            .Services()
            .map_err(|e| format!("Step2 Services failed: {e}"))?;
        if services.Size().unwrap_or(0) == 0 {
            return Err(
                "Step2 SBP GATT service (7e4a0001-...) not found on phone (ensure BLE Advertising is ON)"
                    .into(),
            );
        }
        let service = services
            .GetAt(0)
            .map_err(|e| format!("Step2 Services.GetAt(0) failed: {e}"))?;

        // Step 3: Query SBP Characteristics with Cached FIRST, falling back to Uncached if empty
        let mut chars_res = service
            .GetCharacteristicsWithCacheModeAsync(BluetoothCacheMode::Cached)
            .map_err(|e| format!("Step3(Cached) GetCharacteristics failed: {e}"))?
            .get()
            .map_err(|e| format!("Step3(Cached) GetCharacteristics.get failed: {e}"))?;
        let cached_char_count = chars_res
            .Characteristics()
            .ok()
            .and_then(|c| c.Size().ok())
            .unwrap_or(0);
        if chars_res.Status().ok() != Some(GattCommunicationStatus::Success) || cached_char_count < 2
        {
            chars_res = service
                .GetCharacteristicsWithCacheModeAsync(BluetoothCacheMode::Uncached)
                .map_err(|e| format!("Step3(Uncached) GetCharacteristics failed: {e}"))?
                .get()
                .map_err(|e| format!("Step3(Uncached) GetCharacteristics.get failed: {e}"))?;
        }

        let chars_status = chars_res
            .Status()
            .map_err(|e| format!("GetCharacteristics.Status failed: {e}"))?;
        if chars_status != GattCommunicationStatus::Success {
            let proto_err = chars_res.ProtocolError().ok().and_then(|r| r.Value().ok());
            return Err(format!(
                "WinRT SBP characteristics failed: status={:?} protocol_error={:?}",
                chars_status, proto_err
            ));
        }

        let chars = chars_res
            .Characteristics()
            .map_err(|e| format!("GetCharacteristics.Characteristics failed: {e}"))?;
        let count = chars.Size().unwrap_or(0);

        let mut scan_data_char: Option<GattCharacteristic> = None;
        let mut control_char: Option<GattCharacteristic> = None;
        let mut device_info_char: Option<GattCharacteristic> = None;

        for i in 0..count {
            if let Ok(c) = chars.GetAt(i) {
                if let Ok(uuid) = c.Uuid() {
                    if uuid == SCAN_DATA_GUID {
                        scan_data_char = Some(c);
                    } else if uuid == CONTROL_GUID {
                        control_char = Some(c);
                    } else if uuid == DEVICE_INFO_GUID {
                        device_info_char = Some(c);
                    }
                }
            }
        }

        let scan_data_char = scan_data_char
            .ok_or_else(|| "SCAN_DATA characteristic not found in SBP service".to_string())?;
        let control_char = control_char
            .ok_or_else(|| "CONTROL characteristic not found in SBP service".to_string())?;

        // Read optional DEVICE_INFO using Cached mode so it never stalls the connection
        let mut advertised_name = format!("PhoneScanner ({})", ble_address);
        if let Some(info_c) = device_info_char {
            if let Ok(read_res) = info_c
                .ReadValueWithCacheModeAsync(BluetoothCacheMode::Cached)
                .and_then(|op| op.get())
            {
                if read_res.Status().ok() == Some(GattCommunicationStatus::Success) {
                    if let Ok(buf) = read_res.Value() {
                        if let Ok(bytes) = buffer_to_vec(&buf) {
                            if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&bytes) {
                                if let Some(n) = v.get("device_name").and_then(|x| x.as_str()) {
                                    advertised_name = n.to_string();
                                }
                            }
                        }
                    }
                }
            }
        }

        // Attach ValueChanged notification stream BEFORE writing CCCD
        let (notif_tx, notifications_rx) = mpsc::unbounded_channel::<Vec<u8>>();
        let value_handler = TypedEventHandler::<GattCharacteristic, GattValueChangedEventArgs>::new(
            move |_sender, args_opt| {
                if let Some(args) = args_opt.as_ref() {
                    if let Ok(buf) = args.CharacteristicValue() {
                        if let Ok(bytes) = buffer_to_vec(&buf) {
                            let _ = notif_tx.send(bytes);
                        }
                    }
                }
                Ok(())
            },
        );
        let value_token = scan_data_char
            .ValueChanged(&value_handler)
            .map_err(|e| format!("Register ValueChanged failed: {e}"))?;

        // Subscribe to encrypted SCAN_DATA CCCD — Android enforces PERMISSION_WRITE_ENCRYPTED
        let cccd_res = scan_data_char
            .WriteClientCharacteristicConfigurationDescriptorWithResultAsync(
                GattClientCharacteristicConfigurationDescriptorValue::Notify,
            )
            .map_err(|e| format!("Failed to subscribe to encrypted SCAN_DATA: {e}"))?
            .get()
            .map_err(|e| format!("Failed to subscribe to encrypted SCAN_DATA: {e}"))?;

        let cccd_status = cccd_res
            .Status()
            .map_err(|e| format!("CCCD write status failed: {e}"))?;
        if cccd_status != GattCommunicationStatus::Success {
            let _ = scan_data_char.RemoveValueChanged(value_token);
            let proto_err = cccd_res.ProtocolError().ok().and_then(|r| r.Value().ok());
            // ATT 0x05 = Insufficient Authentication -> map to 0x80650005 for unified fault classifier
            let hr_hint = if proto_err == Some(0x05) {
                " HRESULT(0x80650005) Insufficient Authentication"
            } else if proto_err == Some(0x0F) {
                " HRESULT(0x8065000F) Insufficient Encryption"
            } else {
                ""
            };
            return Err(format!(
                "Failed to subscribe to encrypted SCAN_DATA: status={:?} att_err={:?}{}",
                cccd_status, proto_err, hr_hint
            ));
        }

        // Monitor link disconnect events
        let (disc_tx, disconnected_rx) = watch::channel(false);
        let conn_handler =
            TypedEventHandler::<BluetoothLEDevice, windows::core::IInspectable>::new(
                move |sender_opt, _args| {
                    if let Some(dev) = sender_opt.as_ref() {
                        if dev.ConnectionStatus().ok()
                            == Some(BluetoothConnectionStatus::Disconnected)
                        {
                            let _ = disc_tx.send(true);
                        }
                    }
                    Ok(())
                },
            );
        let conn_token = device
            .ConnectionStatusChanged(&conn_handler)
            .map_err(|e| format!("Register ConnectionStatusChanged failed: {e}"))?;

        Ok(Self {
            device,
            service,
            scan_data_char,
            control_char,
            value_token,
            conn_token,
            advertised_name,
            is_paired,
            notifications_rx,
            disconnected_rx,
        })
    }

    pub fn write_control_blocking(&self, data: &[u8], with_response: bool) -> Result<(), String> {
        let buf = vec_to_buffer(data)?;
        let opt = if with_response {
            GattWriteOption::WriteWithResponse
        } else {
            GattWriteOption::WriteWithoutResponse
        };
        let status = self
            .control_char
            .WriteValueWithOptionAsync(&buf, opt)
            .map_err(|e| format!("WinRT CONTROL write failed: {e}"))?
            .get()
            .map_err(|e| format!("WinRT CONTROL write.get failed: {e}"))?;
        if status != GattCommunicationStatus::Success {
            return Err(format!("WinRT CONTROL write status={:?}", status));
        }
        Ok(())
    }

    pub fn close_cleanly(&self) {
        let _ = self.scan_data_char.RemoveValueChanged(self.value_token);
        let _ = self.device.RemoveConnectionStatusChanged(self.conn_token);
        let _ = self.service.Close();
        let _ = self.device.Close();
    }
}

impl Drop for WinrtSbpSession {
    fn drop(&mut self) {
        self.close_cleanly();
    }
}
