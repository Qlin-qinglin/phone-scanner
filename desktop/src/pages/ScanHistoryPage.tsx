import { useEffect, useState } from "react";
import { api, triggerDownload } from "../api";
import type { Dict } from "../i18n";
import type { HistoryItemView } from "../types";

interface Props {
  t: Dict;
  refreshTick: number;
  onConfirmType: (jobId: string, eventId: string) => void;
  onCopyRaw: (text: string) => void;
}

export function ScanHistoryPage({
  t,
  refreshTick,
  onConfirmType,
  onCopyRaw,
}: Props) {
  const [search, setSearch] = useState("");
  const [symbology, setSymbology] = useState("");
  const [status, setStatus] = useState("");
  const [items, setItems] = useState<HistoryItemView[]>([]);
  const [selected, setSelected] = useState<HistoryItemView | null>(null);

  const load = async () => {
    const res = await api.queryScanHistory({
      search: search || undefined,
      symbology: symbology || undefined,
      status: status || undefined,
      limit: 300,
    });
    setItems(res);
  };

  useEffect(() => {
    void load();
  }, [search, symbology, status, refreshTick]);

  const handleExportCsv = async () => {
    const csv = await api.exportHistoryCsv();
    triggerDownload(
      `phone-scanner-history-${Date.now()}.csv`,
      csv,
      "text/csv;charset=utf-8"
    );
  };

  const handleExportJson = async () => {
    const json = await api.exportHistoryJson();
    triggerDownload(
      `phone-scanner-history-${Date.now()}.json`,
      json,
      "application/json;charset=utf-8"
    );
  };

  const handleClear = async () => {
    if (!window.confirm(t.histClearConfirm)) return;
    await api.clearScanHistory();
    setSelected(null);
    await load();
  };

  return (
    <>
      <div className="card">
        <div className="row">
          <input
            type="text"
            style={{ flex: 1, minWidth: 200 }}
            placeholder={t.histSearchPlaceholder}
            value={search}
            onChange={(e) => setSearch(e.target.value)}
          />
          <select
            value={symbology}
            onChange={(e) => setSymbology(e.target.value)}
          >
            <option value="">{t.histAllFormats}</option>
            {[
              "QR_CODE",
              "EAN_13",
              "EAN_8",
              "UPC_A",
              "CODE_128",
              "CODE_39",
              "DATA_MATRIX",
              "PDF417",
              "AZTEC",
            ].map((f) => (
              <option key={f} value={f}>
                {f}
              </option>
            ))}
          </select>
          <select value={status} onChange={(e) => setStatus(e.target.value)}>
            <option value="">{t.histAllStatuses}</option>
            {[
              "PENDING",
              "WAITING_CONFIRMATION",
              "DISPATCHING",
              "SUBMITTED",
              "FAILED",
              "NEEDS_REVIEW",
            ].map((s) => (
              <option key={s} value={s}>
                {s}
              </option>
            ))}
          </select>
          <button className="btn" onClick={handleExportCsv}>
            {t.histExportCsv}
          </button>
          <button className="btn" onClick={handleExportJson}>
            {t.histExportJson}
          </button>
          <button className="btn danger" onClick={handleClear}>
            {t.histClearAll}
          </button>
        </div>
      </div>

      <div className="card">
        {items.length === 0 ? (
          <p style={{ color: "var(--muted)", margin: 0 }}>{t.histEmpty}</p>
        ) : (
          <table className="table">
            <thead>
              <tr>
                <th>{t.histReceivedAt}</th>
                <th>{t.histSymbology}</th>
                <th>{t.histRawText}</th>
                <th>{t.histInputStatus}</th>
                <th></th>
              </tr>
            </thead>
            <tbody>
              {items.map((item) => (
                <tr
                  key={item.event.event_id}
                  style={{ cursor: "pointer" }}
                  onClick={() => setSelected(item)}
                >
                  <td>{new Date(item.event.received_at).toLocaleString()}</td>
                  <td>{item.event.symbology}</td>
                  <td className="mono">{item.event.raw_text}</td>
                  <td>
                    <span className="badge">{item.job?.status ?? "-"}</span>
                  </td>
                  <td onClick={(e) => e.stopPropagation()}>
                    <div className="row">
                      <button
                        className="btn"
                        onClick={() => onCopyRaw(item.event.raw_text)}
                      >
                        {t.btnCopyRaw}
                      </button>
                      <button
                        className="btn danger"
                        onClick={async () => {
                          await api.deleteScanEvent(item.event.event_id);
                          if (selected?.event.event_id === item.event.event_id) {
                            setSelected(null);
                          }
                          await load();
                        }}
                      >
                        {t.btnDelete}
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>

      {selected && (
        <div className="card">
          <h3>{t.histDetailTitle}</h3>
          <div className="kv-row">
            <span className="kv-label">Event ID</span>
            <span className="kv-val mono">{selected.event.event_id}</span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.histRawText}</span>
            <span className="kv-val mono">{selected.event.raw_text}</span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.histSymbology}</span>
            <span className="kv-val">{selected.event.symbology}</span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.histDevice}</span>
            <span className="kv-val">{selected.event.device_id}</span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.histCapturedAt}</span>
            <span className="kv-val">
              {new Date(selected.event.captured_at).toLocaleString()}
            </span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.histReceivedAt}</span>
            <span className="kv-val">
              {new Date(selected.event.received_at).toLocaleString()}
            </span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.histAppendEnter}</span>
            <span className="kv-val">
              {selected.event.append_enter === null
                ? "null"
                : String(selected.event.append_enter)}
            </span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.histInputStatus}</span>
            <span className="kv-val">{selected.job?.status ?? "-"}</span>
          </div>
          {selected.job?.error_code && (
            <div className="kv-row">
              <span className="kv-label">{t.histErrorCode}</span>
              <span className="kv-val" style={{ color: "var(--danger)" }}>
                {selected.job.error_code}
              </span>
            </div>
          )}
          <div className="row" style={{ marginTop: 12 }}>
            {selected.job && (
              <button
                className="btn primary"
                onClick={() =>
                  onConfirmType(selected.job!.job_id, selected.event.event_id)
                }
              >
                {t.btnConfirmType3s}
              </button>
            )}
            <button
              className="btn"
              onClick={() => onCopyRaw(selected.event.raw_text)}
            >
              {t.btnCopyRaw}
            </button>
          </div>
        </div>
      )}
    </>
  );
}
