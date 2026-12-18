# ScanBridge Protocol (SBP) 1.0 Specification

- **Product**: Phone Scanner
- **Protocol Name**: SBP (ScanBridge Protocol)
- **Version**: `1.0`
- **Transport**: Bluetooth Low Energy (BLE) GATT
- **Roles**:
  - **Android Phone**: BLE Peripheral (`BluetoothGattServer`) + Advertiser
  - **Desktop Client (Windows 10/11)**: BLE Central (GATT Client)
- **Encoding**: UTF-8 JSON inside binary SBP-Chunk frames

---

## 1. GATT Service & Characteristics

Canonical definitions live in [`uuids.json`](./uuids.json).

| Name | 128-bit UUID | Properties | Direction | Purpose |
|---|---|---|---|---|
| `SBP_SERVICE` | `7e4a0001-8b2d-4c1f-9a3e-5f6c7d8e9a00` | Primary Service | — | Advertised service UUID |
| `SCAN_DATA` | `7e4a0002-8b2d-4c1f-9a3e-5f6c7d8e9a00` | `NOTIFY`, `INDICATE` | Phone → Desktop | Outbound framed messages (`HELLO_ACK`, `SCAN`, `PONG`, `NACK`) |
| `CONTROL` | `7e4a0003-8b2d-4c1f-9a3e-5f6c7d8e9a00` | `WRITE`, `WRITE_NO_RESPONSE` | Desktop → Phone | Inbound framed messages (`HELLO`, `ACK`, `NACK`, `PING`) |
| `STATUS` | `7e4a0004-8b2d-4c1f-9a3e-5f6c7d8e9a00` | `READ`, `NOTIFY` | Phone → Desktop | Live device status JSON |
| `DEVICE_INFO` | `7e4a0005-8b2d-4c1f-9a3e-5f6c7d8e9a00` | `READ` | Phone → Desktop | Device identity & protocol version JSON |
| `CCCD` | `00002902-0000-1000-8000-00805f9b34fb` | `READ`, `WRITE` | Both | Client Characteristic Configuration Descriptor |

---

## 2. MTU Negotiation & Chunk Framing

### 2.1 MTU Negotiation
1. Immediately after connecting, the Desktop Client negotiates the maximum supported ATT MTU (target: `247`–`517` bytes; BLE minimum is `23` bytes).
2. Effective ATT payload per GATT notification/write is `att_payload = max(20, negotiated_mtu - 3)`.
3. Maximum chunk data bytes per frame: `max_chunk_data = max(8, att_payload - 12)`.

### 2.2 Binary Frame Format (12-Byte Header, Big-Endian)

```text
 0      1      2      3      4      5      6      7      8      9     10     11    12...
+------+------+------+------+------+------+------+------+------+------+------+------+----------+
| 0x53 | 0x42 |   msg_id    |  chunk_idx  | chunk_total |       payload_crc32       |  data... |
+------+------+------+------+------+------+------+------+------+------+------+------+----------+
   "S"    "B"     uint16        uint16        uint16              uint32 (IEEE)       UTF-8 bytes
```

- `magic`: `0x53, 0x42` (`"SB"`). Frames without valid magic are rejected.
- `msg_id`: Wrapping `uint16` identifying one logical SBP JSON message.
- `chunk_idx`: Zero-based chunk index (`0 .. chunk_total - 1`).
- `chunk_total`: Total chunk count (`>= 1`).
- `payload_crc32`: Standard IEEE 802.3 CRC-32 computed over the **complete reassembled UTF-8 JSON bytes**.
- `data`: Slice of the UTF-8 JSON message.

### 2.3 Reassembly & Verification Rules
1. Receiver buffers chunks keyed by `msg_id`.
2. When all `chunk_total` unique indices `[0 .. chunk_total - 1]` arrive, concatenate in ascending `chunk_idx` order.
3. Compute IEEE CRC-32 over the concatenated bytes and compare with `payload_crc32`.
   - On mismatch: discard buffer and send `NACK` with `error_code = "CRC_MISMATCH"`.
4. Parse UTF-8 JSON. On invalid UTF-8 or JSON syntax error, send `NACK` with `error_code = "INVALID_JSON"`.
5. Incomplete reassembly buffers older than `5000 ms` are evicted to prevent memory leaks.

---

## 3. Message Types (UTF-8 JSON)

All messages include `"type"` and `"protocol_version": "1.0"`.

### 3.1 `HELLO` (Desktop → Phone via `CONTROL`)
```json
{
  "type": "HELLO",
  "protocol_version": "1.0",
  "client_id": "win-desktop-01",
  "client_name": "Phone Scanner Desktop",
  "requested_mtu": 247,
  "timestamp_ms": 1734250000000
}
```

### 3.2 `HELLO_ACK` (Phone → Desktop via `SCAN_DATA`)
```json
{
  "type": "HELLO_ACK",
  "protocol_version": "1.0",
  "device_id": "android-device-uuid",
  "device_name": "Xiaomi 13",
  "negotiated_mtu": 247,
  "accepted": true,
  "timestamp_ms": 1734250000050
}
```
> **Routing Rule (v0.3)**: BLE GATT is considered an active desktop receiver **only** after `HELLO` / `HELLO_ACK` succeeds. Mere BLE discovery or GATT link-up without SBP handshake does **not** suppress clipboard fallback.

### 3.3 `SCAN` (Phone → Desktop via `SCAN_DATA`)
```json
{
  "type": "SCAN",
  "protocol_version": "1.0",
  "event_id": "550e8400-e29b-41d4-a716-446655440000",
  "device_id": "android-device-uuid",
  "sequence": 42,
  "captured_at": 1734250001234,
  "symbology": "QR_CODE",
  "raw_text": "你好世界 🚀 Test-123",
  "raw_bytes": "5L2g5aW95LiW55WMIPCfmIAgVGVzdC0xMjM=",
  "append_enter": true
}
```
- `event_id`: Globally unique UUIDv4 string per scan event (used for idempotent deduplication).
- `sequence`: Monotonically increasing `uint64` per device session.
- `captured_at`: Unix epoch milliseconds when decoded.
- `symbology`: Normalized format string (`QR_CODE`, `EAN_13`, `EAN_8`, `UPC_A`, `UPC_E`, `CODE_128`, `CODE_39`, `CODE_93`, `DATA_MATRIX`, `PDF417`, `AZTEC`, `ITF`, `CODABAR`, `UNKNOWN`).
- `raw_text`: Exact unmodified UTF-8 text (preserves case, leading zeros, whitespace, Unicode, empty string).
- `raw_bytes`: Optional Base64-encoded raw byte payload.
- `append_enter`: Optional boolean output hint (Stage 1.2+, backwards-compatible). Indicates whether the desktop keyboard-injection stage should press Enter after typing `raw_text`, without mutating `raw_text` or `raw_bytes`. Clients that do not recognize this field MUST ignore it and persist `raw_text` verbatim.

### 3.4 `ACK` (Desktop → Phone via `CONTROL`)
Sent **only after** the desktop client validates CRC32 + JSON schema **and persists** the event to durable storage (SQLite).
```json
{
  "type": "ACK",
  "protocol_version": "1.0",
  "event_id": "550e8400-e29b-41d4-a716-446655440000",
  "sequence": 42,
  "persisted": true,
  "duplicate": false,
  "received_at": 1734250001260
}
```

### 3.5 `NACK` (Bidirectional)
```json
{
  "type": "NACK",
  "protocol_version": "1.0",
  "event_id": "550e8400-e29b-41d4-a716-446655440000",
  "sequence": 42,
  "error_code": "CRC_MISMATCH",
  "reason": "Expected 0x12345678 got 0x9abcdef0"
}
```

### 3.6 `PING` & `PONG`
```json
{ "type": "PING", "protocol_version": "1.0", "nonce": 101, "timestamp_ms": 1734250002000 }
{ "type": "PONG", "protocol_version": "1.0", "nonce": 101, "timestamp_ms": 1734250002015 }
```

### 3.7 `STATUS` (Bidirectional over `STATUS` or encrypted `CONTROL` after `HELLO_ACK`)
```json
{
  "type": "STATUS",
  "protocol_version": "1.0",
  "device_id": "android-device-uuid",
  "handshake_complete": true,
  "pending_queue_size": 0,
  "battery_pct": 85,
  "thermal_status": "NONE",
  "timestamp_ms": 1734250003000,
  "fault_incident": {
    "incident_id": "a1b2c3d4-...",
    "device_id": "android-device-uuid",
    "session_id": "win-gen-3",
    "fault_code": "MIC_FAILURE",
    "fault_source": "WINDOWS_DESKTOP",
    "occurred_at": 1734250002500,
    "platform_status": "HCI_0x3D",
    "hci_status": 61,
    "diagnostic_details": "HCI connection terminated due to MIC failure",
    "confirmation_level": "CONFIRMED",
    "synced_to_peer": false
  },
  "fault_ack_incident_id": "a1b2c3d4-..."
}
```
- `fault_incident`: Optional object (Stage 2.0.1+, backwards-compatible). Used **only after encrypted link recovery** (`HELLO_ACK`) to synchronize locally observed or confirmed BLE fault incidents by `incident_id` without ever downgrading to plaintext. Supported `fault_code` values: `MIC_FAILURE`, `AUTHENTICATION_FAILURE`, `ENCRYPTION_FAILURE`, `REMOTE_DISCONNECT`, `CONNECTION_TIMEOUT`, `ADAPTER_UNAVAILABLE`, `SERVICE_DISCOVERY_FAILURE`, `GATT_ERROR`, `UNKNOWN_DISCONNECT`, `USER_DISCONNECT`, `PROTOCOL_REJECTED`, `AUTHORIZATION_DENIED`. Old clients MUST ignore unknown optional fields.
- `fault_ack_incident_id`: Optional string (Stage 2.0.2+, backwards-compatible). Application-layer ACK sent **only after** the receiving peer has durably persisted the received `fault_incident` (SQLite on Desktop, Room on Android). The sender MUST NOT mark an incident as `synced_to_peer = true` until a matching `fault_ack_incident_id` is received, enabling safe idempotent retry across disconnects, restarts, and lost ACKs.

---

## 4. Reliability, Deduplication & Offline Queue

1. **In-Flight Tracking**: Phone assigns `event_id` + monotonic `sequence` and persists outgoing `SCAN` events in a local pending queue until a matching `ACK` (`persisted == true`) arrives.
2. **Retransmission**: If `ACK` is not received within `ACK_TIMEOUT_MS` (default `2000 ms`), the phone retransmits the **exact same `event_id` and `sequence`** up to `MAX_RETRIES` (default `5`) while connected.
3. **Deduplication (Desktop)**: Desktop SQLite table `scan_events` enforces `UNIQUE(event_id)`. If a retransmitted `SCAN` with an already-persisted `event_id` arrives, desktop does **not** insert a duplicate row and immediately replies with `ACK` (`persisted: true, duplicate: true`).
4. **Offline Buffering & Reconnect Replay**: While disconnected or faulted (including `MIC_FAILURE`), Android continues scanning and persists events strictly to local Room + BLE Outbox (NEVER auto-copying to phone clipboard). Pending events remain queued in ascending `sequence` order and replay automatically after encrypted reconnect + `HELLO_ACK`.
5. **Ordering**: Desktop records both `sequence` and `received_at`; phone sends events strictly in ascending `sequence` order (stop-and-wait or small sliding window with ordered replay).
6. **MTU & Chunk Bounds**: Both encoder and decoder enforce `MAX_MESSAGE_BYTES = 65536` and `MAX_CHUNKS_PER_MESSAGE = 512`. If a payload exceeds `512` chunks at the active ATT MTU (e.g., `> 4096` bytes at `MTU = 23`), the encoder MUST reject it immediately with `MESSAGE_TOO_LARGE_FOR_MTU` rather than endlessly retrying an unreceivable message.
