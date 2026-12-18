import type { Dict } from "../i18n";
import type { BleConnectionSnapshot } from "../types";

interface Props {
  t: Dict;
  ble: BleConnectionSnapshot;
}

/**
 * Persistent, non-modal structured BLE fault status banner (Stage 2.0.2 Task B).
 * Strictly distinguishes:
 * - active_fault (MIC_FAILURE/CONFIRMED vs ordinary disconnect)
 * - link_state === "RECOVERED"
 * Never displays historical last_fault as an active fault.
 */
export function BleFaultBanner({ t, ble }: Props) {
  const linkState = ble.link_state ?? "IDLE";
  const active = ble.active_fault ?? null;

  if (linkState === "RECOVERED" && !active) {
    const lf = ble.last_fault ?? null;
    const lfHci =
      lf && lf.hci_status !== null && lf.hci_status !== undefined
        ? ` / HCI 0x${lf.hci_status.toString(16).toUpperCase().padStart(2, "0")}`
        : "";
    return (
      <div className="alert" style={{ borderColor: "var(--ok, #16a34a)", marginBottom: 12 }}>
        <strong>{t.faultBannerRecovered}</strong>
        <div style={{ fontSize: 12, marginTop: 4, opacity: 0.9 }}>
          {t.faultLinkStateLabel}: {linkState} | {t.faultReconnectLabel}:{" "}
          {ble.reconnect_state ?? "CONNECTED"}
        </div>
        {lf && lf.fault_code !== "USER_DISCONNECT" && (
          <div style={{ fontSize: 12, marginTop: 4, opacity: 0.85 }}>
            {t.faultCodeLabel}: <code>{lf.fault_code}</code> ({lf.confirmation_level}) ·{" "}
            {t.faultSourceLabel}: <code>{lf.fault_source}</code>
            {lf.platform_status ? ` · ${lf.platform_status}${lfHci}` : lfHci}
          </div>
        )}
      </div>
    );
  }

  if (!active || active.fault_code === "USER_DISCONNECT") {
    return null;
  }

  const isConfirmedMic =
    active.fault_code === "MIC_FAILURE" &&
    active.confirmation_level === "CONFIRMED";

  const headline = isConfirmedMic ? t.faultBannerMic : t.faultBannerUnknown;
  const hciText =
    active.hci_status !== null && active.hci_status !== undefined
      ? `HCI 0x${active.hci_status.toString(16).toUpperCase().padStart(2, "0")}`
      : "N/A";
  const platformText = active.platform_status ?? "-";

  return (
    <div className="alert danger" style={{ marginBottom: 12 }}>
      <div style={{ fontWeight: 600 }}>{headline}</div>
      <div
        style={{
          fontSize: 12,
          marginTop: 6,
          display: "flex",
          flexWrap: "wrap",
          gap: "8px 16px",
        }}
      >
        <span>
          {t.faultCodeLabel}: <code>{active.fault_code}</code>
        </span>
        <span>
          {t.faultConfirmLabel}: <code>{active.confirmation_level}</code>
        </span>
        <span>
          {t.faultSourceLabel}: <code>{active.fault_source}</code>
        </span>
        <span>
          {t.faultPlatformLabel}: <code>{platformText} / {hciText}</code>
        </span>
        <span>
          {t.faultTimeLabel}:{" "}
          {new Date(active.occurred_at).toLocaleTimeString()}
        </span>
        <span>
          {t.faultReconnectLabel}: <code>{ble.reconnect_state ?? "IDLE"}</code>
        </span>
      </div>
      {active.diagnostic_details && (
        <div style={{ fontSize: 12, marginTop: 4, opacity: 0.85 }}>
          {active.diagnostic_details}
        </div>
      )}
    </div>
  );
}
