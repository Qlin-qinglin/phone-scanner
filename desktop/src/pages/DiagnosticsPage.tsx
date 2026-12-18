import { useState } from "react";
import { api, triggerDownload } from "../api";
import type { Dict } from "../i18n";
import type { BleFaultIncident, DiagnosticsSnapshot } from "../types";

interface Props {
  t: Dict;
  diag: DiagnosticsSnapshot | null;
  faultHistory: BleFaultIncident[];
  onRefresh: () => void;
}

export function DiagnosticsPage({ t, diag, faultHistory, onRefresh }: Props) {
  const [exportedJson, setExportedJson] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const handleExport = async () => {
    try {
      const json = await api.exportDiagnosticsRedacted();
      setExportedJson(json);
      try {
        await navigator.clipboard.writeText(json);
        setNotice("脱敏诊断日志已生成并复制到剪贴板，同时已在下方展开预览。");
      } catch {
        setNotice("脱敏诊断日志已生成，请在下方直接全选复制。");
      }
      triggerDownload(
        `phone-scanner-diagnostics-${Date.now()}.json`,
        json,
        "application/json;charset=utf-8"
      );
    } catch (e) {
      setNotice(`导出失败: ${String(e)}`);
    }
  };

  return (
    <>
      <div className="card">
        <div className="row">
          <h3 style={{ margin: 0 }}>
            {t.diagTitle} ({diag?.app_version ?? "-"})
          </h3>
          <span className="spacer" />
          <button className="btn" onClick={onRefresh}>
            {t.diagRefresh}
          </button>
          <button className="btn primary" onClick={handleExport}>
            {t.diagExportRedacted}
          </button>
        </div>
        <p style={{ margin: "10px 0 0", fontSize: 12, color: "var(--muted)" }}>
          {t.diagPrivacyNote}
        </p>
        {notice && (
          <div className="alert" style={{ marginTop: 10 }}>
            {notice}
          </div>
        )}
        {exportedJson && (
          <pre
            style={{
              marginTop: 10,
              padding: 10,
              borderRadius: 8,
              background: "var(--bg)",
              border: "1px solid var(--border)",
              fontSize: 12,
              maxHeight: 220,
              overflow: "auto",
              userSelect: "text",
            }}
          >
            {exportedJson}
          </pre>
        )}
      </div>

      {diag && (
        <div className="grid-3">
          <div className="card">
            <h3>{t.diagBleSection}</h3>
            <div className="kv-row">
              <span className="kv-label">{t.dashSecurityState}</span>
              <span className="kv-val">{diag.ble.security_status}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagReceived}</span>
              <span className="kv-val">{diag.ble.received_count}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagAcked}</span>
              <span className="kv-val">{diag.ble.ack_sent_count}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagDuplicates}</span>
              <span className="kv-val">{diag.ble.duplicate_count}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagCrcErrors}</span>
              <span className="kv-val">{diag.ble.crc_error_count}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagMicFailures}</span>
              <span className="kv-val">{diag.ble.mic_failure_count}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagRxRate}</span>
              <span className="kv-val">{diag.ble.rx_rate_per_min}/min</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagLastError}</span>
              <span className="kv-val">{diag.ble.last_error ?? "-"}</span>
            </div>
          </div>

          <div className="card">
            <h3>{t.diagInputSection}</h3>
            <div className="kv-row">
              <span className="kv-label">{t.diagQueueDepth}</span>
              <span className="kv-val">{diag.input_queue_depth}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagSubmitted}</span>
              <span className="kv-val">{diag.input_submitted_count}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagInputErrors}</span>
              <span className="kv-val">{diag.input_error_count}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.dashNeedsReview}</span>
              <span className="kv-val">{diag.storage.needs_review_jobs}</span>
            </div>
          </div>

          <div className="card">
            <h3>{t.diagStorageSection}</h3>
            <div className="kv-row">
              <span className="kv-label">{t.diagWalMode}</span>
              <span className="kv-val">{diag.storage.wal_mode}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">Total Events</span>
              <span className="kv-val">{diag.storage.total_events}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">Total Devices</span>
              <span className="kv-val">{diag.storage.total_devices}</span>
            </div>
            <div className="kv-row">
              <span className="kv-label">{t.diagDbPath}</span>
              <span className="kv-val mono">{diag.storage.db_path}</span>
            </div>
          </div>
        </div>
      )}

      <div className="card" style={{ marginTop: 12 }}>
        <h3>{t.faultHistoryTitle}</h3>
        {faultHistory.length === 0 ? (
          <p style={{ color: "var(--muted)", margin: 0 }}>{t.faultHistoryEmpty}</p>
        ) : (
          <table className="table">
            <thead>
              <tr>
                <th>{t.faultTimeLabel}</th>
                <th>{t.faultCodeLabel}</th>
                <th>{t.faultConfirmLabel}</th>
                <th>{t.faultSourceLabel}</th>
                <th>{t.faultPlatformLabel}</th>
                <th>Sync</th>
              </tr>
            </thead>
            <tbody>
              {faultHistory.map((inc) => (
                <tr key={inc.incident_id}>
                  <td>{new Date(inc.occurred_at).toLocaleString()}</td>
                  <td className="mono">{inc.fault_code}</td>
                  <td>
                    <span
                      className={`badge ${
                        inc.confirmation_level === "CONFIRMED" ? "danger" : "warn"
                      }`}
                    >
                      {inc.confirmation_level}
                    </span>
                  </td>
                  <td>{inc.fault_source}</td>
                  <td className="mono">
                    {inc.platform_status ?? "-"}
                    {inc.hci_status !== null && inc.hci_status !== undefined
                      ? ` / HCI 0x${inc.hci_status.toString(16).toUpperCase().padStart(2, "0")}`
                      : ""}
                  </td>
                  <td>
                    <span className={`badge ${inc.synced_to_peer ? "ok" : "warn"}`}>
                      {inc.synced_to_peer ? t.faultSyncedYes : t.faultSyncedNo}
                    </span>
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
