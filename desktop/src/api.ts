import { invoke } from "@tauri-apps/api/core";
import { listen, UnlistenFn } from "@tauri-apps/api/event";
import type {
  AppSettings,
  BleConnectionSnapshot,
  BleFaultIncident,
  DeviceRecord,
  DiagnosticsSnapshot,
  DiscoveredDevice,
  ForegroundWindowInfo,
  HistoryItemView,
  HistoryQuery,
  InputProfile,
  PairingOutcome,
  PairingPromptEvent,
} from "./types";

export const api = {
  getAppVersion: () => invoke<string>("get_app_version"),
  getSettings: () => invoke<AppSettings>("get_settings"),
  updateSettings: (newSettings: AppSettings) =>
    invoke<AppSettings>("update_settings", { newSettings }),
  toggleInputPause: () => invoke<AppSettings>("toggle_input_pause"),

  scanBleDevices: (durationSecs = 5) =>
    invoke<DiscoveredDevice[]>("scan_ble_devices", { durationSecs }),
  pairBleDevice: (bleAddress: string, deviceName: string) =>
    invoke<PairingOutcome>("pair_ble_device", { bleAddress, deviceName }),
  respondBlePairing: (accept: boolean) =>
    invoke<void>("respond_ble_pairing", { accept }),
  connectBleDevice: (bleAddress: string | null) =>
    invoke<void>("connect_ble_device", { bleAddress }),
  disconnectBleDevice: () => invoke<void>("disconnect_ble_device"),
  getBleStatus: () => invoke<BleConnectionSnapshot>("get_ble_status"),

  listDevices: () => invoke<DeviceRecord[]>("list_devices"),
  renameDevice: (deviceId: string, alias: string | null) =>
    invoke<void>("rename_device", { deviceId, alias }),
  deleteDevice: (deviceId: string) =>
    invoke<void>("delete_device", { deviceId }),

  queryScanHistory: (query: HistoryQuery) =>
    invoke<HistoryItemView[]>("query_scan_history", { query }),
  deleteScanEvent: (eventId: string) =>
    invoke<boolean>("delete_scan_event", { eventId }),
  clearScanHistory: () => invoke<number>("clear_scan_history"),
  exportHistoryCsv: () => invoke<string>("export_history_csv"),
  exportHistoryJson: () => invoke<string>("export_history_json"),

  confirmAndTypeJob: (jobId: string, eventId: string, delayMs = 3000) =>
    invoke<void>("confirm_and_type_job", { jobId, eventId, delayMs }),

  listProfiles: () => invoke<InputProfile[]>("list_profiles"),
  saveProfile: (profile: InputProfile) =>
    invoke<void>("save_profile", { profile }),
  deleteProfile: (profileId: string) =>
    invoke<void>("delete_profile", { profileId }),

  inspectForegroundWindow: () =>
    invoke<ForegroundWindowInfo>("inspect_foreground_window"),
  getDiagnostics: () => invoke<DiagnosticsSnapshot>("get_diagnostics"),
  exportDiagnosticsRedacted: () =>
    invoke<string>("export_diagnostics_redacted"),
  listBleFaultIncidents: (limit = 50) =>
    invoke<BleFaultIncident[]>("list_ble_fault_incidents", { limit }),

  onBleStatusChanged: (
    cb: (snap: BleConnectionSnapshot) => void
  ): Promise<UnlistenFn> =>
    listen<BleConnectionSnapshot>("ble-status-changed", (e) => cb(e.payload)),
  onBleFaultIncident: (
    cb: (incident: BleFaultIncident) => void
  ): Promise<UnlistenFn> =>
    listen<BleFaultIncident>("ble-fault-incident", (e) => cb(e.payload)),
  onScanReceived: (cb: (eventId: string) => void): Promise<UnlistenFn> =>
    listen<string>("scan-received", (e) => cb(e.payload)),
  onSettingsChanged: (cb: (s: AppSettings) => void): Promise<UnlistenFn> =>
    listen<AppSettings>("settings-changed", (e) => cb(e.payload)),
  onInputJobUpdated: (cb: () => void): Promise<UnlistenFn> =>
    listen("input-job-updated", () => cb()),
  onPairingPrompt: (
    cb: (prompt: PairingPromptEvent) => void
  ): Promise<UnlistenFn> =>
    listen<PairingPromptEvent>("ble-pairing-prompt", (e) => cb(e.payload)),
};

export function triggerDownload(filename: string, content: string, mime: string) {
  const blob = new Blob([content], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = filename;
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
