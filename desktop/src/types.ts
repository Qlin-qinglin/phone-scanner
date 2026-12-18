export type InputMode = "RECEIVE_ONLY" | "PREVIEW_CONFIRM" | "AUTO_TYPE";
export type InputJobStatus =
  | "PENDING"
  | "WAITING_CONFIRMATION"
  | "DISPATCHING"
  | "SUBMITTED"
  | "FAILED"
  | "NEEDS_REVIEW";

export type AppendEnterOverride =
  | "FOLLOW_DEVICE_HINT"
  | "FORCE_OFF"
  | "FORCE_SMART"
  | "FORCE_ALWAYS";

export type PairingStatus = "UNPAIRED" | "PAIRING" | "PAIRED" | "FAILED";
export type SecurityStatus =
  | "UNKNOWN"
  | "UNENCRYPTED_EXPERIMENTAL"
  | "ENCRYPTED"
  | "ENCRYPTED_AUTHENTICATED"
  | "MIC_FAILURE"
  | "AUTH_REQUIRED";

export type BleFaultCode =
  | "MIC_FAILURE"
  | "AUTHENTICATION_FAILURE"
  | "ENCRYPTION_FAILURE"
  | "REMOTE_DISCONNECT"
  | "CONNECTION_TIMEOUT"
  | "ADAPTER_UNAVAILABLE"
  | "SERVICE_DISCOVERY_FAILURE"
  | "GATT_ERROR"
  | "UNKNOWN_DISCONNECT"
  | "USER_DISCONNECT"
  | "PROTOCOL_REJECTED"
  | "AUTHORIZATION_DENIED";

export type FaultConfirmationLevel = "CONFIRMED" | "OBSERVED" | "INFERRED";

export interface BleFaultIncident {
  incident_id: string;
  device_id: string;
  session_id: string;
  fault_code: BleFaultCode;
  fault_source: string;
  occurred_at: number;
  platform_status: string | null;
  hci_status: number | null;
  diagnostic_details: string;
  confirmation_level: FaultConfirmationLevel;
  synced_to_peer: boolean;
}

export interface AppSettings {
  language: "system" | "zh-CN" | "en";
  theme: "system" | "dark" | "light";
  input_enabled: boolean;
  input_paused: boolean;
  input_mode: InputMode;
  active_profile_id: string;
  pause_hotkey: string;
  retention_days: number;
  auto_reconnect: boolean;
  use_clipboard_paste?: boolean;
}

export interface DiscoveredDevice {
  system_device_id: string;
  ble_address: string;
  name: string;
  rssi: number | null;
  has_sbp_service: boolean;
  is_paired: boolean;
}

export interface DeviceRecord {
  device_id: string;
  system_device_id: string;
  ble_address: string;
  display_name: string;
  alias: string | null;
  first_seen: number;
  last_seen: number;
  pairing_status: PairingStatus;
  authorization_status: string;
  security_status: SecurityStatus;
}

export interface ScanEventRecord {
  event_id: string;
  device_id: string;
  sequence: number;
  captured_at: number;
  received_at: number;
  symbology: string;
  raw_text: string;
  raw_bytes: string | null;
  append_enter: boolean | null;
  receive_status: string;
}

export interface InputJobRecord {
  job_id: string;
  event_id: string;
  input_mode: InputMode;
  status: InputJobStatus;
  created_at: number;
  started_at: number | null;
  completed_at: number | null;
  error_code: string | null;
}

export interface HistoryItemView {
  event: ScanEventRecord;
  job: InputJobRecord | null;
}

export interface HistoryQuery {
  search?: string;
  symbology?: string;
  device_id?: string;
  status?: string;
  limit?: number;
}

export interface InputProfile {
  profile_id: string;
  name: string;
  input_mode: InputMode;
  append_enter_override: AppendEnterOverride;
  batch_size: number;
  batch_delay_ms: number;
  newline_barrier_ms: number;
  created_at: number;
}

export interface ForegroundWindowInfo {
  hwnd: number;
  title: string;
  process_name: string;
  pid: number;
  self_elevated: boolean;
  target_elevated: boolean | null;
  uipi_blocked_likely: boolean;
}

export interface BleConnectionSnapshot {
  connected: boolean;
  handshake_complete: boolean;
  auto_reconnect: boolean;
  ble_address: string | null;
  device_id: string | null;
  device_name: string | null;
  protocol_version: string | null;
  negotiated_mtu: number;
  pairing_status: PairingStatus;
  security_status: SecurityStatus;
  last_error: string | null;
  last_comm_ms: number | null;
  received_count: number;
  ack_sent_count: number;
  duplicate_count: number;
  crc_error_count: number;
  mic_failure_count: number;
  rx_rate_per_min: number;
  reconnect_state?: string;
  link_state?: string;
  active_fault?: BleFaultIncident | null;
  last_fault?: BleFaultIncident | null;
}

export interface StorageHealth {
  db_path: string;
  wal_mode: string;
  total_events: number;
  total_devices: number;
  pending_jobs: number;
  needs_review_jobs: number;
}

export interface DiagnosticsSnapshot {
  app_version: string;
  ble: BleConnectionSnapshot;
  storage: StorageHealth;
  input_queue_depth: number;
  input_submitted_count: number;
  input_error_count: number;
  foreground: ForegroundWindowInfo;
}

export interface PairingPromptEvent {
  ble_address: string;
  device_name: string;
  pairing_kind: string;
  pin: string | null;
}

export interface PairingOutcome {
  success: boolean;
  status_code: number;
  status_label: string;
  message: string;
}
