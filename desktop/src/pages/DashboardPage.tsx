import { BleFaultBanner } from "../components/BleFaultBanner";
import type { Dict } from "../i18n";
import type {
  AppSettings,
  BleConnectionSnapshot,
  DiagnosticsSnapshot,
  HistoryItemView,
} from "../types";

interface Props {
  t: Dict;
  ble: BleConnectionSnapshot;
  settings: AppSettings;
  diag: DiagnosticsSnapshot | null;
  recent: HistoryItemView[];
  onConfirmType: (jobId: string, eventId: string) => void;
  onCopyRaw: (text: string) => void;
}

export function DashboardPage({
  t,
  ble,
  settings,
  diag,
  recent,
  onConfirmType,
  onCopyRaw,
}: Props) {
  const waitingItems = recent.filter(
    (x) =>
      x.job &&
      (x.job.status === "WAITING_CONFIRMATION" ||
        x.job.status === "NEEDS_REVIEW")
  );

  return (
    <>
      <BleFaultBanner t={t} ble={ble} />
      {diag?.foreground.uipi_blocked_likely && (
        <div className="alert danger">{t.dashUipiWarn}</div>
      )}

      <div className="grid-3">
        <div className="card">
          <h3>{t.dashDeviceCard}</h3>
          <div className="kv-row">
            <span className="kv-label">{t.dashDeviceName}</span>
            <span className="kv-val">{ble.device_name ?? "-"}</span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.dashPairingState}</span>
            <span className="kv-val">{ble.pairing_status}</span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.dashSecurityState}</span>
            <span className="kv-val">{ble.security_status}</span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.dashProtocolVer}</span>
            <span className="kv-val">
              {ble.protocol_version ? `SBP ${ble.protocol_version} (MTU ${ble.negotiated_mtu})` : "-"}
            </span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.dashLastComm}</span>
            <span className="kv-val">
              {ble.last_comm_ms ? new Date(ble.last_comm_ms).toLocaleTimeString() : "-"}
            </span>
          </div>
        </div>

        <div className="card">
          <h3>{t.dashInputCard}</h3>
          <div className="kv-row">
            <span className="kv-label">{t.dashCurrentMode}</span>
            <span className="kv-val">{settings.input_mode}</span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.dashTargetWindow}</span>
            <span className="kv-val">
              {diag?.foreground.process_name
                ? `${diag.foreground.process_name} — ${diag.foreground.title}`
                : diag?.foreground.title || "-"}
            </span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.dashPendingCount}</span>
            <span className="kv-val">
              {(diag?.storage.pending_jobs ?? 0) + (diag?.input_queue_depth ?? 0)}
            </span>
          </div>
          <div className="kv-row">
            <span className="kv-label">{t.dashNeedsReview}</span>
            <span className="kv-val">{diag?.storage.needs_review_jobs ?? 0}</span>
          </div>
          <p style={{ margin: "10px 0 0", fontSize: 12, color: "var(--muted)" }}>
            {t.dashSubmitNote}
          </p>
        </div>

        <div className="card">
          <h3>{t.dashGuideTitle}</h3>
          <div style={{ fontSize: 13, lineHeight: 1.65, color: "var(--muted)" }}>
            <div>{t.dashGuideStep1}</div>
            <div>{t.dashGuideStep2}</div>
            <div>{t.dashGuideStep3}</div>
            <div>{t.dashGuideStep4}</div>
          </div>
        </div>
      </div>

      {waitingItems.length > 0 && (
        <div className="card">
          <h3>
            {t.dashQueueCard} ({waitingItems.length})
          </h3>
          <table className="table">
            <thead>
              <tr>
                <th>{t.histSymbology}</th>
                <th>{t.histRawText}</th>
                <th>{t.histInputStatus}</th>
                <th></th>
              </tr>
            </thead>
            <tbody>
              {waitingItems.slice(0, 8).map((item) => (
                <tr key={item.event.event_id}>
                  <td>{item.event.symbology}</td>
                  <td className="mono">{item.event.raw_text}</td>
                  <td>
                    <span className="badge warn">{item.job?.status}</span>
                  </td>
                  <td>
                    <div className="row">
                      {item.job && (
                        <button
                          className="btn primary"
                          onClick={() =>
                            onConfirmType(item.job!.job_id, item.event.event_id)
                          }
                        >
                          {t.btnConfirmType3s}
                        </button>
                      )}
                      <button
                        className="btn"
                        onClick={() => onCopyRaw(item.event.raw_text)}
                      >
                        {t.btnCopyRaw}
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      <div className="card">
        <h3>{t.dashRecentCard}</h3>
        {recent.length === 0 ? (
          <p style={{ color: "var(--muted)", margin: 0 }}>{t.histEmpty}</p>
        ) : (
          <table className="table">
            <thead>
              <tr>
                <th>{t.histReceivedAt}</th>
                <th>{t.histSymbology}</th>
                <th>{t.histRawText}</th>
                <th>{t.histInputStatus}</th>
              </tr>
            </thead>
            <tbody>
              {recent.slice(0, 10).map((item) => (
                <tr key={item.event.event_id}>
                  <td>{new Date(item.event.received_at).toLocaleTimeString()}</td>
                  <td>{item.event.symbology}</td>
                  <td className="mono">{item.event.raw_text}</td>
                  <td>
                    <span className="badge">{item.job?.status ?? "-"}</span>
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
