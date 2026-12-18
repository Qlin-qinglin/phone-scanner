//! Device identity & authorization tracking (Section 4.4).
//! Combines Windows Device ID, BLE address, advertised name, SBP device_id, and user alias.

use crate::core::{DeviceRecord, PairingStatus, SecurityStatus};

pub fn resolve_display_label(rec: &DeviceRecord) -> String {
    if let Some(ref alias) = rec.alias {
        let trimmed = alias.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    if !rec.display_name.trim().is_empty() {
        return rec.display_name.clone();
    }
    rec.device_id.clone()
}

pub fn default_device_record(
    device_id: String,
    system_device_id: String,
    ble_address: String,
    display_name: String,
    now_ms: i64,
) -> DeviceRecord {
    DeviceRecord {
        device_id,
        system_device_id,
        ble_address,
        display_name,
        alias: None,
        first_seen: now_ms,
        last_seen: now_ms,
        pairing_status: PairingStatus::Unpaired,
        authorization_status: "UNKNOWN".into(),
        security_status: SecurityStatus::Unknown,
    }
}
