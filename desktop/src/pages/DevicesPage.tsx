import { useState } from "react";
import { api } from "../api";
import { BleFaultBanner } from "../components/BleFaultBanner";
import type { Dict } from "../i18n";
import type {
  AppSettings,
  BleConnectionSnapshot,
  DeviceRecord,
  DiscoveredDevice,
} from "../types";

interface Props {
  t: Dict;
  ble: BleConnectionSnapshot;
  settings: AppSettings;
  savedDevices: DeviceRecord[];
  onRefreshDevices: () => void;
  onUpdateSettings: (s: AppSettings) => void;
}

export function DevicesPage({
  t,
  ble,
  settings,
  savedDevices,
  onRefreshDevices,
  onUpdateSettings,
}: Props) {
  const [scanning, setScanning] = useState(false);
  const [connecting, setConnecting] = useState(false);
  const [discovered, setDiscovered] = useState<DiscoveredDevice[]>([]);
  const [message, setMessage] = useState<string | null>(null);

  const stage = ble.reconnect_state ?? "IDLE";
  const isBusyConnecting =
    connecting ||
    (!ble.connected &&
      stage !== "IDLE" &&
      stage !== "DISCONNECTED" &&
      stage !== "WAITING_MANUAL_RETRY");

  const handleScan = async () => {
    setScanning(true);
    setMessage(null);
    try {
      const list = await api.scanBleDevices(5);
      setDiscovered(list);
    } catch (e) {
      setMessage(String(e));
    } finally {
      setScanning(false);
    }
  };

  const handlePair = async (dev: DiscoveredDevice) => {
    setMessage(null);
    try {
      const res = await api.pairBleDevice(dev.ble_address, dev.name);
      setMessage(res.message);
      onRefreshDevices();
    } catch (e) {
      setMessage(String(e));
    }
  };

  const handleConnect = async (addr: string | null) => {
    setConnecting(true);
    setMessage(null);
    try {
      await api.connectBleDevice(addr);
    } catch (e) {
      setMessage(String(e));
    } finally {
      setConnecting(false);
    }
  };

  const handleDisconnect = async () => {
    setMessage(null);
    try {
      await api.disconnectBleDevice();
    } catch (e) {
      setMessage(String(e));
    } finally {
      setConnecting(false);
    }
  };

  const handleRename = async (dev: DeviceRecord) => {
    const val = window.prompt(t.devAliasPrompt, dev.alias ?? "");
    if (val === null) return;
    await api.renameDevice(dev.device_id, val.trim() ? val.trim() : null);
    onRefreshDevices();
  };

  return (
    <>
      <BleFaultBanner t={t} ble={ble} />
      <div className="card">
        <div className="row">
          <button
            className="btn primary"
            disabled={scanning}
            onClick={handleScan}
          >
            {scanning ? t.devScanning : t.devScanBtn}
          </button>
          <button
            className="btn"
            disabled={isBusyConnecting}
            onClick={() => handleConnect(null)}
          >
            {isBusyConnecting ? `⏳ ${stage}...` : t.devConnectFirst}
          </button>
          <button
            className="btn danger"
            disabled={!ble.connected && !isBusyConnecting}
            onClick={handleDisconnect}
          >
            {isBusyConnecting && !ble.connected ? "取消连接" : t.devDisconnect}
          </button>
          <span className="spacer" />
          <label className="row" style={{ cursor: "pointer" }}>
            <input
              type="checkbox"
              checked={settings.auto_reconnect}
              onChange={(e) =>
                onUpdateSettings({
                  ...settings,
                  auto_reconnect: e.target.checked,
                })
              }
            />
            {t.devAutoReconnect}
          </label>
        </div>
        {isBusyConnecting && !ble.connected && (
          <div className="alert" style={{ marginTop: 10 }}>
            ⏳ 正在连接手机 BLE（当前阶段：{stage}），可随时点击「取消连接」中止。
          </div>
        )}
        {message && (
          <div className="alert" style={{ marginTop: 12 }}>
            {message}
          </div>
        )}
        {ble.last_error && (
          <div className="alert danger" style={{ marginTop: 10 }}>
            {t.diagLastError}: {ble.last_error}
          </div>
        )}
      </div>

      <div className="card">
        <h3>{t.devDiscoveredTitle}</h3>
        {discovered.length === 0 ? (
          <p style={{ color: "var(--muted)", margin: 0 }}>
            {t.devEmptyDiscovered}
          </p>
        ) : (
          <table className="table">
            <thead>
              <tr>
                <th>{t.dashDeviceName}</th>
                <th>BLE Address</th>
                <th>RSSI</th>
                <th>{t.dashPairingState}</th>
                <th></th>
              </tr>
            </thead>
            <tbody>
              {discovered.map((d) => (
                <tr key={d.ble_address}>
                  <td>{d.name}</td>
                  <td className="mono">{d.ble_address}</td>
                  <td>{d.rssi ?? "-"} dBm</td>
                  <td>
                    <span className={`badge ${d.is_paired ? "ok" : "warn"}`}>
                      {d.is_paired ? t.devPairedYes : t.devPairedNo}
                    </span>
                  </td>
                  <td>
                    <div className="row">
                      <button className="btn" onClick={() => handlePair(d)}>
                        {t.devBtnPair}
                      </button>
                      <button
                        className="btn primary"
                        onClick={() => handleConnect(d.ble_address)}
                      >
                        {t.devBtnConnect}
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>

      <div className="card">
        <h3>{t.devSavedTitle}</h3>
        {savedDevices.length === 0 ? (
          <p style={{ color: "var(--muted)", margin: 0 }}>{t.devEmptySaved}</p>
        ) : (
          <table className="table">
            <thead>
              <tr>
                <th>{t.dashDeviceName}</th>
                <th>ID</th>
                <th>{t.dashPairingState}</th>
                <th>{t.devAuthLabel}</th>
                <th>{t.devSecurityLabel}</th>
                <th></th>
              </tr>
            </thead>
            <tbody>
              {savedDevices.map((d) => (
                <tr key={d.device_id}>
                  <td>{d.alias || d.display_name}</td>
                  <td className="mono">{d.device_id}</td>
                  <td>{d.pairing_status}</td>
                  <td>{d.authorization_status}</td>
                  <td>{d.security_status}</td>
                  <td>
                    <div className="row">
                      <button
                        className="btn primary"
                        onClick={() => handleConnect(d.ble_address)}
                      >
                        {t.devBtnConnect}
                      </button>
                      <button className="btn" onClick={() => handleRename(d)}>
                        {t.devBtnRename}
                      </button>
                      <button
                        className="btn danger"
                        onClick={async () => {
                          await api.deleteDevice(d.device_id);
                          onRefreshDevices();
                        }}
                      >
                        {t.devBtnDelete}
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
    </>
  );
}
