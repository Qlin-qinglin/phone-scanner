//! ScanBridge Protocol (SBP 1.0) codec reused from `ble-poc/windows-ble-client/src/sbp.rs`.
//! Extended for Stage 2.0 with:
//! - Optional `append_enter` output hint on `SCAN` (backwards-compatible, never mutates `raw_text`)
//! - Strict major protocol version negotiation (`1.x` accepted, unsupported major rejected)
//! - Max chunk count (`512`) and max payload size (`64 KB`) DoS guards

use crate::core::BleFaultIncident;
use crc32fast::Hasher;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::time::{Duration, Instant};
use uuid::Uuid;

pub const SBP_SERVICE_UUID: Uuid = Uuid::from_u128(0x7e4a0001_8b2d_4c1f_9a3e_5f6c7d8e9a00);
pub const SCAN_DATA_UUID: Uuid = Uuid::from_u128(0x7e4a0002_8b2d_4c1f_9a3e_5f6c7d8e9a00);
pub const CONTROL_UUID: Uuid = Uuid::from_u128(0x7e4a0003_8b2d_4c1f_9a3e_5f6c7d8e9a00);
pub const STATUS_UUID: Uuid = Uuid::from_u128(0x7e4a0004_8b2d_4c1f_9a3e_5f6c7d8e9a00);
pub const DEVICE_INFO_UUID: Uuid = Uuid::from_u128(0x7e4a0005_8b2d_4c1f_9a3e_5f6c7d8e9a00);

pub const PROTOCOL_VERSION: &str = "1.0";
pub const FRAME_MAGIC: [u8; 2] = [0x53, 0x42]; // "SB"
pub const FRAME_HEADER_LEN: usize = 12;
pub const MAX_MESSAGE_BYTES: usize = 65_536;
pub const MAX_CHUNKS_PER_MESSAGE: usize = 512;
pub const MAX_IN_FLIGHT_MESSAGES: usize = 16;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type")]
pub enum SbpMessage {
    #[serde(rename = "HELLO")]
    Hello {
        protocol_version: String,
        client_id: String,
        client_name: String,
        requested_mtu: u16,
        timestamp_ms: i64,
    },
    #[serde(rename = "HELLO_ACK")]
    HelloAck {
        protocol_version: String,
        device_id: String,
        device_name: String,
        negotiated_mtu: u16,
        accepted: bool,
        timestamp_ms: i64,
    },
    #[serde(rename = "SCAN")]
    Scan {
        protocol_version: String,
        event_id: String,
        device_id: String,
        sequence: u64,
        captured_at: i64,
        symbology: String,
        raw_text: String,
        #[serde(default)]
        raw_bytes: Option<String>,
        #[serde(default)]
        append_enter: Option<bool>,
    },
    #[serde(rename = "ACK")]
    Ack {
        protocol_version: String,
        event_id: String,
        sequence: u64,
        persisted: bool,
        duplicate: bool,
        received_at: i64,
    },
    #[serde(rename = "NACK")]
    Nack {
        protocol_version: String,
        #[serde(default)]
        event_id: String,
        #[serde(default)]
        sequence: u64,
        error_code: String,
        reason: String,
    },
    #[serde(rename = "PING")]
    Ping {
        protocol_version: String,
        nonce: u64,
        timestamp_ms: i64,
    },
    #[serde(rename = "PONG")]
    Pong {
        protocol_version: String,
        nonce: u64,
        timestamp_ms: i64,
    },
    #[serde(rename = "STATUS")]
    Status {
        protocol_version: String,
        device_id: String,
        handshake_complete: bool,
        pending_queue_size: u32,
        battery_pct: i32,
        thermal_status: String,
        timestamp_ms: i64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        fault_incident: Option<BleFaultIncident>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        fault_ack_incident_id: Option<String>,
    },
}

/// Validates that the negotiated protocol major version is `1`.
pub fn is_supported_protocol_version(version: &str) -> bool {
    let major = version.split('.').next().unwrap_or("");
    major == "1"
}

pub fn crc32_ieee(data: &[u8]) -> u32 {
    let mut h = Hasher::new();
    h.update(data);
    h.finalize()
}

/// Splits a UTF-8 JSON payload into 12-byte-header SBP binary frames for the given ATT MTU,
/// enforcing MAX_MESSAGE_BYTES (64 KB) and MAX_CHUNKS_PER_MESSAGE (512) before transmission (P2-05).
pub fn encode_frames_checked(
    msg_id: u16,
    payload: &[u8],
    att_mtu: usize,
) -> Result<Vec<Vec<u8>>, String> {
    if payload.len() > MAX_MESSAGE_BYTES {
        return Err(format!(
            "MESSAGE_TOO_LARGE_FOR_MTU: payload {} bytes exceeds {} bytes",
            payload.len(),
            MAX_MESSAGE_BYTES
        ));
    }
    let att_payload = att_mtu.saturating_sub(3).max(20);
    let max_chunk = att_payload.saturating_sub(FRAME_HEADER_LEN).max(8);
    let chunks: Vec<&[u8]> = if payload.is_empty() {
        vec![&[]]
    } else {
        payload.chunks(max_chunk).collect()
    };
    if chunks.len() > MAX_CHUNKS_PER_MESSAGE {
        return Err(format!(
            "MESSAGE_TOO_LARGE_FOR_MTU: {} chunks at MTU={} exceeds MAX_CHUNKS_PER_MESSAGE={}",
            chunks.len(),
            att_mtu,
            MAX_CHUNKS_PER_MESSAGE
        ));
    }
    let crc = crc32_ieee(payload);
    let total = chunks.len() as u16;

    Ok(chunks
        .into_iter()
        .enumerate()
        .map(|(idx, data)| {
            let mut frame = Vec::with_capacity(FRAME_HEADER_LEN + data.len());
            frame.extend_from_slice(&FRAME_MAGIC);
            frame.extend_from_slice(&msg_id.to_be_bytes());
            frame.extend_from_slice(&(idx as u16).to_be_bytes());
            frame.extend_from_slice(&total.to_be_bytes());
            frame.extend_from_slice(&crc.to_be_bytes());
            frame.extend_from_slice(data);
            frame
        })
        .collect())
}

/// Splits a UTF-8 JSON payload into 12-byte-header SBP binary frames for the given ATT MTU.
pub fn encode_frames(msg_id: u16, payload: &[u8], att_mtu: usize) -> Vec<Vec<u8>> {
    encode_frames_checked(msg_id, payload, att_mtu).unwrap_or_default()
}

#[derive(Debug)]
struct PartialMessage {
    total: u16,
    expected_crc: u32,
    created: Instant,
    accumulated_bytes: usize,
    chunks: HashMap<u16, Vec<u8>>,
}

#[derive(Debug)]
pub struct FrameReassembler {
    in_flight: HashMap<u16, PartialMessage>,
    pub crc_errors: u64,
}

impl Default for FrameReassembler {
    fn default() -> Self {
        Self::new()
    }
}

impl FrameReassembler {
    pub fn new() -> Self {
        Self {
            in_flight: HashMap::new(),
            crc_errors: 0,
        }
    }

    pub fn clear(&mut self) {
        self.in_flight.clear();
    }

    pub fn push_frame(&mut self, frame: &[u8]) -> Result<Option<SbpMessage>, String> {
        let now = Instant::now();
        self.in_flight
            .retain(|_, p| now.duration_since(p.created) < Duration::from_secs(5));

        if frame.len() < FRAME_HEADER_LEN || frame[0..2] != FRAME_MAGIC {
            return Err("BAD_HEADER: Invalid SBP frame magic or length".into());
        }

        let msg_id = u16::from_be_bytes([frame[2], frame[3]]);
        let chunk_idx = u16::from_be_bytes([frame[4], frame[5]]);
        let chunk_total = u16::from_be_bytes([frame[6], frame[7]]);
        let expected_crc = u32::from_be_bytes([frame[8], frame[9], frame[10], frame[11]]);

        if chunk_total == 0 || chunk_idx >= chunk_total {
            return Err(format!(
                "BAD_CHUNK_INDEX: idx={} total={}",
                chunk_idx, chunk_total
            ));
        }
        if (chunk_total as usize) > MAX_CHUNKS_PER_MESSAGE {
            return Err(format!(
                "TOO_MANY_CHUNKS: total={} exceeds {}",
                chunk_total, MAX_CHUNKS_PER_MESSAGE
            ));
        }

        let payload = &frame[FRAME_HEADER_LEN..];

        if !self.in_flight.contains_key(&msg_id) {
            if self.in_flight.len() >= MAX_IN_FLIGHT_MESSAGES {
                return Err("TOO_MANY_IN_FLIGHT: Reassembler in-flight limit exceeded".into());
            }
            self.in_flight.insert(
                msg_id,
                PartialMessage {
                    total: chunk_total,
                    expected_crc,
                    created: now,
                    accumulated_bytes: 0,
                    chunks: HashMap::new(),
                },
            );
        }

        let partial = self.in_flight.get_mut(&msg_id).unwrap();
        if partial.total != chunk_total || partial.expected_crc != expected_crc {
            self.in_flight.remove(&msg_id);
            return Err("CHUNK_META_MISMATCH: Inconsistent total or CRC".into());
        }

        let prev_len = partial.chunks.get(&chunk_idx).map(|c| c.len()).unwrap_or(0);
        let next_bytes = partial.accumulated_bytes - prev_len + payload.len();
        if next_bytes > MAX_MESSAGE_BYTES {
            self.in_flight.remove(&msg_id);
            return Err(format!(
                "MESSAGE_TOO_LARGE: {} bytes exceeds {}",
                next_bytes, MAX_MESSAGE_BYTES
            ));
        }
        partial.chunks.insert(chunk_idx, payload.to_vec());
        partial.accumulated_bytes = next_bytes;

        if partial.chunks.len() < partial.total as usize {
            return Ok(None);
        }

        let completed = self.in_flight.remove(&msg_id).unwrap();
        let mut assembled = Vec::with_capacity(completed.accumulated_bytes);
        for i in 0..completed.total {
            match completed.chunks.get(&i) {
                Some(part) => assembled.extend_from_slice(part),
                None => return Err(format!("MISSING_CHUNK: chunk {} missing", i)),
            }
        }

        let actual_crc = crc32_ieee(&assembled);
        if actual_crc != completed.expected_crc {
            self.crc_errors += 1;
            return Err(format!(
                "CRC_MISMATCH: expected=0x{:08x} actual=0x{:08x}",
                completed.expected_crc, actual_crc
            ));
        }

        let text = std::str::from_utf8(&assembled)
            .map_err(|e| format!("INVALID_UTF8: {}", e))?;
        let msg: SbpMessage = serde_json::from_str(text)
            .map_err(|e| format!("INVALID_JSON: {}", e))?;

        let version = match &msg {
            SbpMessage::Hello { protocol_version, .. }
            | SbpMessage::HelloAck { protocol_version, .. }
            | SbpMessage::Scan { protocol_version, .. }
            | SbpMessage::Ack { protocol_version, .. }
            | SbpMessage::Nack { protocol_version, .. }
            | SbpMessage::Ping { protocol_version, .. }
            | SbpMessage::Pong { protocol_version, .. }
            | SbpMessage::Status { protocol_version, .. } => protocol_version.as_str(),
        };
        if !is_supported_protocol_version(version) {
            return Err(format!("UNSUPPORTED_PROTOCOL_VERSION: {}", version));
        }

        Ok(Some(msg))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_scan_with_append_enter_and_unicode_at_mtu_23() {
        let msg = SbpMessage::Scan {
            protocol_version: "1.0".into(),
            event_id: "ev-stage2-1".into(),
            device_id: "android-2211133C".into(),
            sequence: 7,
            captured_at: 1734250000000,
            symbology: "QR_CODE".into(),
            raw_text: "00123 中文 日本語 🚀🔥 𠀀𠀁\nLine2 ".into(),
            raw_bytes: None,
            append_enter: Some(true),
        };
        let bytes = serde_json::to_vec(&msg).unwrap();
        let frames = encode_frames(11, &bytes, 23);
        assert!(frames.len() > 10);

        let mut reassembler = FrameReassembler::new();
        let mut out = None;
        for f in frames {
            if let Some(m) = reassembler.push_frame(&f).unwrap() {
                out = Some(m);
            }
        }
        match out.unwrap() {
            SbpMessage::Scan {
                raw_text,
                append_enter,
                ..
            } => {
                assert_eq!(raw_text, "00123 中文 日本語 🚀🔥 𠀀𠀁\nLine2 ");
                assert_eq!(append_enter, Some(true));
            }
            other => panic!("unexpected: {:?}", other),
        }
    }

    #[test]
    fn rejects_unsupported_major_protocol_version() {
        let bad = br#"{"type":"PING","protocol_version":"2.0","nonce":1,"timestamp_ms":0}"#;
        let frames = encode_frames(1, bad, 247);
        let mut r = FrameReassembler::new();
        let err = r.push_frame(&frames[0]).unwrap_err();
        assert!(err.contains("UNSUPPORTED_PROTOCOL_VERSION"));
    }

    #[test]
    fn rejects_corrupt_crc() {
        let good = br#"{"type":"PING","protocol_version":"1.0","nonce":1,"timestamp_ms":0}"#;
        let mut frames = encode_frames(2, good, 247);
        let last = frames[0].len() - 1;
        frames[0][last] ^= 0xFF;
        let mut r = FrameReassembler::new();
        let err = r.push_frame(&frames[0]).unwrap_err();
        assert!(err.contains("CRC_MISMATCH"));
        assert_eq!(r.crc_errors, 1);
    }

    #[test]
    fn encoder_rejects_message_exceeding_max_chunks_at_mtu_23() {
        let big_payload = vec![b'A'; 5000];
        let err = encode_frames_checked(1, &big_payload, 23).unwrap_err();
        assert!(err.contains("MESSAGE_TOO_LARGE_FOR_MTU"));

        let frames = encode_frames_checked(2, &big_payload, 247).unwrap();
        assert!(frames.len() < MAX_CHUNKS_PER_MESSAGE);
    }

    #[test]
    fn status_message_with_fault_incident_roundtrips_and_stays_backwards_compatible() {
        use crate::core::{BleFaultCode, FaultConfirmationLevel};
        let legacy = r#"{"type":"STATUS","protocol_version":"1.0","device_id":"d1","handshake_complete":true,"pending_queue_size":0,"battery_pct":90,"thermal_status":"NOMINAL","timestamp_ms":1000}"#;
        let parsed: SbpMessage = serde_json::from_str(legacy).unwrap();
        match parsed {
            SbpMessage::Status { fault_incident, .. } => assert!(fault_incident.is_none()),
            _ => panic!("expected Status"),
        }

        let inc = BleFaultIncident {
            incident_id: "inc-1".into(),
            device_id: "d1".into(),
            session_id: "s1".into(),
            fault_code: BleFaultCode::MicFailure,
            fault_source: "WINDOWS_DESKTOP".into(),
            occurred_at: 123456,
            platform_status: Some("HCI_0x3D".into()),
            hci_status: Some(0x3D),
            diagnostic_details: "MIC failure".into(),
            confirmation_level: FaultConfirmationLevel::Confirmed,
            synced_to_peer: false,
        };
        let msg = SbpMessage::Status {
            protocol_version: "1.0".into(),
            device_id: "d1".into(),
            handshake_complete: true,
            pending_queue_size: 2,
            battery_pct: -1,
            thermal_status: "NOMINAL".into(),
            timestamp_ms: 123456,
            fault_incident: Some(inc),
            fault_ack_incident_id: Some("inc-ack-99".into()),
        };
        let bytes = serde_json::to_vec(&msg).unwrap();
        let frames = encode_frames_checked(7, &bytes, 247).unwrap();
        let mut r = FrameReassembler::new();
        let mut decoded = None;
        for f in frames {
            if let Some(m) = r.push_frame(&f).unwrap() {
                decoded = Some(m);
            }
        }
        match decoded.unwrap() {
            SbpMessage::Status {
                fault_incident,
                fault_ack_incident_id,
                ..
            } => {
                assert_eq!(fault_incident.unwrap().hci_status, Some(0x3D));
                assert_eq!(fault_ack_incident_id.as_deref(), Some("inc-ack-99"));
            }
            _ => panic!("expected Status"),
        }
    }
}
