import { useEffect, useState } from "react";
import { api } from "./api";
import { getDict, resolveLang } from "./i18n";
import { DashboardPage } from "./pages/DashboardPage";
import { DevicesPage } from "./pages/DevicesPage";
import { DiagnosticsPage } from "./pages/DiagnosticsPage";
import { InputSettingsPage } from "./pages/InputSettingsPage";
import { ProfilesPage } from "./pages/ProfilesPage";
import { ScanHistoryPage } from "./pages/ScanHistoryPage";
import type {
  AppSettings,
  BleConnectionSnapshot,
  BleFaultIncident,
  DeviceRecord,
  DiagnosticsSnapshot,
  HistoryItemView,
  InputProfile,
  PairingPromptEvent,
} from "./types";

type TabId =
  | "dashboard"
  | "devices"
  | "history"
  | "settings"
  | "profiles"
  | "diagnostics";

const DEFAULT_SETTINGS: AppSettings = {
  language: "system",
  theme: "system",
  input_enabled: false,
  input_paused: false,
  input_mode: "PREVIEW_CONFIRM",
  active_profile_id: "default",
  pause_hotkey: "Ctrl+Alt+P",
  retention_days: 0,
  auto_reconnect: true,
};

const DEFAULT_BLE: BleConnectionSnapshot = {
  connected: false,
  handshake_complete: false,
  auto_reconnect: true,
  ble_address: null,
  device_id: null,
  device_name: null,
  protocol_version: null,
  negotiated_mtu: 23,
  pairing_status: "UNPAIRED",
  security_status: "UNKNOWN",
  last_error: null,
  last_comm_ms: null,
  received_count: 0,
  ack_sent_count: 0,
  duplicate_count: 0,
  crc_error_count: 0,
  mic_failure_count: 0,
  rx_rate_per_min: 0,
};

export default function App() {
  const [tab, setTab] = useState<TabId>("dashboard");
  const [settings, setSettings] = useState<AppSettings>(DEFAULT_SETTINGS);
  const [ble, setBle] = useState<BleConnectionSnapshot>(DEFAULT_BLE);
  const [diag, setDiag] = useState<DiagnosticsSnapshot | null>(null);
  const [recent, setRecent] = useState<HistoryItemView[]>([]);
  const [devices, setDevices] = useState<DeviceRecord[]>([]);
  const [profiles, setProfiles] = useState<InputProfile[]>([]);
  const [faultHistory, setFaultHistory] = useState<BleFaultIncident[]>([]);
  const [pairingPrompt, setPairingPrompt] = useState<PairingPromptEvent | null>(
    null
  );
  const [refreshTick, setRefreshTick] = useState(0);

  const lang = resolveLang(settings.language);
  const t = getDict(lang);

  useEffect(() => {
    const prefersDark = window.matchMedia(
      "(prefers-color-scheme: dark)"
    ).matches;
    const actualTheme =
      settings.theme === "system"
        ? prefersDark
          ? "dark"
          : "light"
        : settings.theme;
    document.documentElement.setAttribute("data-theme", actualTheme);
  }, [settings.theme]);

  const refreshAll = async () => {
    try {
      const [s, b, d, r, devs, profs, faults] = await Promise.all([
        api.getSettings(),
        api.getBleStatus(),
        api.getDiagnostics(),
        api.queryScanHistory({ limit: 30 }),
        api.listDevices(),
        api.listProfiles(),
        api.listBleFaultIncidents(50),
      ]);
      setSettings(s);
      setBle(b);
      setDiag(d);
      setRecent(r);
      setDevices(devs);
      setProfiles(profs);
      setFaultHistory(faults);
    } catch {
      // Running in pure browser preview without Tauri backend
    }
  };

  useEffect(() => {
    void refreshAll();
    const unsubs: Array<() => void> = [];
    void (async () => {
      try {
        unsubs.push(await api.onBleStatusChanged((snap) => setBle(snap)));
        unsubs.push(
          await api.onBleFaultIncident((inc) => {
            setFaultHistory((prev) => [
              inc,
              ...prev.filter((x) => x.incident_id !== inc.incident_id),
            ].slice(0, 50));
          })
        );
        unsubs.push(await api.onSettingsChanged((s) => setSettings(s)));
        unsubs.push(
          await api.onScanReceived(() => {
            setRefreshTick((n) => n + 1);
            void refreshAll();
          })
        );
        unsubs.push(
          await api.onInputJobUpdated(() => {
            setRefreshTick((n) => n + 1);
            void refreshAll();
          })
        );
        unsubs.push(
          await api.onPairingPrompt((prompt) => setPairingPrompt(prompt))
        );
      } catch {
        // Ignore outside Tauri runtime
      }
    })();

    const timer = window.setInterval(() => {
      void api
        .getDiagnostics()
        .then((d) => setDiag(d))
        .catch(() => {});
    }, 3000);

    return () => {
      window.clearInterval(timer);
      unsubs.forEach((u) => u());
    };
  }, []);

  const handleUpdateSettings = async (next: AppSettings) => {
    setSettings(next);
    try {
      const saved = await api.updateSettings(next);
      setSettings(saved);
    } catch {
      // Ignore outside Tauri
    }
  };

  const handleConfirmType = async (jobId: string, eventId: string) => {
    await api.confirmAndTypeJob(jobId, eventId, 3000);
    setRefreshTick((n) => n + 1);
  };

  const handleCopyRaw = (text: string) => {
    void navigator.clipboard.writeText(text);
  };

  const navItems: { id: TabId; label: string }[] = [
    { id: "dashboard", label: t.navDashboard },
    { id: "devices", label: t.navDevices },
    { id: "history", label: t.navHistory },
    { id: "settings", label: t.navInputSettings },
    { id: "profiles", label: t.navProfiles },
    { id: "diagnostics", label: t.navDiagnostics },
  ];

  const isAutoInputLive =
    settings.input_mode === "AUTO_TYPE" &&
    settings.input_enabled &&
    !settings.input_paused;

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="brand">{t.appTitle}</div>
        {navItems.map((n) => (
          <button
            key={n.id}
            className={`nav-btn ${tab === n.id ? "active" : ""}`}
            onClick={() => setTab(n.id)}
          >
            {n.label}
          </button>
        ))}
      </aside>

      <div className="main-col">
        <header className="topbar">
          <div className="topbar-badges">
            <span className={`badge ${ble.connected ? "ok" : ""}`}>
              {ble.connected ? t.statusBleConnected : t.statusBleDisconnected}
            </span>
            {ble.connected && (
              <span
                className={`badge ${ble.handshake_complete ? "ok" : "warn"}`}
              >
                {ble.handshake_complete
                  ? t.statusHandshakeOk
                  : t.statusHandshakeWait}
              </span>
            )}
            <span
              className={`badge ${
                settings.input_paused
                  ? "danger"
                  : isAutoInputLive
                  ? "ok"
                  : "warn"
              }`}
            >
              {settings.input_paused
                ? t.statusInputPaused
                : isAutoInputLive
                ? t.statusInputActive
                : t.statusInputStandby}
            </span>
          </div>

          <button
            className={`btn ${settings.input_paused ? "primary" : "danger"}`}
            onClick={() => void api.toggleInputPause().then(setSettings)}
          >
            {settings.input_paused ? t.btnResumeInput : t.btnPauseInput}
          </button>
        </header>

        <main className="content">
          {tab === "dashboard" && (
            <DashboardPage
              t={t}
              ble={ble}
              settings={settings}
              diag={diag}
              recent={recent}
              onConfirmType={handleConfirmType}
              onCopyRaw={handleCopyRaw}
            />
          )}
          {tab === "devices" && (
            <DevicesPage
              t={t}
              ble={ble}
              settings={settings}
              savedDevices={devices}
              onRefreshDevices={() => void refreshAll()}
              onUpdateSettings={handleUpdateSettings}
            />
          )}
          {tab === "history" && (
            <ScanHistoryPage
              t={t}
              refreshTick={refreshTick}
              onConfirmType={handleConfirmType}
              onCopyRaw={handleCopyRaw}
            />
          )}
          {tab === "settings" && (
            <InputSettingsPage
              t={t}
              settings={settings}
              diag={diag}
              onUpdateSettings={handleUpdateSettings}
            />
          )}
          {tab === "profiles" && (
            <ProfilesPage
              t={t}
              settings={settings}
              profiles={profiles}
              onRefreshProfiles={() => void refreshAll()}
              onUpdateSettings={handleUpdateSettings}
            />
          )}
          {tab === "diagnostics" && (
            <DiagnosticsPage
              t={t}
              diag={diag}
              faultHistory={faultHistory}
              onRefresh={() => void refreshAll()}
            />
          )}
        </main>
      </div>

      {pairingPrompt && (
        <div className="modal-backdrop">
          <div className="modal-card">
            <h3 style={{ marginTop: 0 }}>{t.pairModalTitle}</h3>
            <p style={{ margin: "6px 0" }}>
              {pairingPrompt.device_name} (
              <span className="mono">{pairingPrompt.ble_address}</span>)
            </p>
            <p style={{ color: "var(--muted)", fontSize: 13 }}>
              {t.pairModalDesc}
            </p>
            {pairingPrompt.pin && (
              <div className="pin-box">{pairingPrompt.pin}</div>
            )}
            <p style={{ fontSize: 13 }}>{t.pairModalWait}</p>
            <div className="row" style={{ justifyContent: "flex-end" }}>
              <button
                className="btn"
                onClick={async () => {
                  await api.respondBlePairing(false);
                  setPairingPrompt(null);
                }}
              >
                {t.pairBtnCancel}
              </button>
              <button
                className="btn primary"
                onClick={async () => {
                  await api.respondBlePairing(true);
                  setPairingPrompt(null);
                }}
              >
                {t.pairBtnConfirm}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
