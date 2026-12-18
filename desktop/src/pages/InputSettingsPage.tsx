import type { Dict } from "../i18n";
import type { AppSettings, DiagnosticsSnapshot, InputMode } from "../types";

interface Props {
  t: Dict;
  settings: AppSettings;
  diag: DiagnosticsSnapshot | null;
  onUpdateSettings: (s: AppSettings) => void;
}

export function InputSettingsPage({
  t,
  settings,
  diag,
  onUpdateSettings,
}: Props) {
  const modes: { id: InputMode; title: string; desc: string }[] = [
    {
      id: "RECEIVE_ONLY",
      title: t.setModeReceiveOnly,
      desc: t.setModeReceiveOnlyDesc,
    },
    {
      id: "PREVIEW_CONFIRM",
      title: t.setModePreview,
      desc: t.setModePreviewDesc,
    },
    {
      id: "AUTO_TYPE",
      title: t.setModeAuto,
      desc: t.setModeAutoDesc,
    },
  ];

  return (
    <>
      <div className="card">
        <h3>{t.setModeTitle}</h3>
        <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
          {modes.map((m) => (
            <label
              key={m.id}
              style={{
                display: "flex",
                alignItems: "flex-start",
                gap: 10,
                padding: 10,
                borderRadius: 8,
                border:
                  settings.input_mode === m.id
                    ? "1px solid var(--primary)"
                    : "1px solid var(--border)",
                cursor: "pointer",
              }}
            >
              <input
                type="radio"
                name="input_mode"
                checked={settings.input_mode === m.id}
                onChange={() =>
                  onUpdateSettings({ ...settings, input_mode: m.id })
                }
              />
              <div>
                <div style={{ fontWeight: 600 }}>{m.title}</div>
                <div style={{ fontSize: 12, color: "var(--muted)" }}>
                  {m.desc}
                </div>
              </div>
            </label>
          ))}
        </div>

        <div style={{ marginTop: 14, display: "flex", flexDirection: "column", gap: 10 }}>
          <label className="row" style={{ cursor: "pointer" }}>
            <input
              type="checkbox"
              checked={settings.input_enabled}
              onChange={(e) =>
                onUpdateSettings({
                  ...settings,
                  input_enabled: e.target.checked,
                })
              }
            />
            <strong>{t.setEnableAutoInput}</strong>
          </label>

          <label className="row" style={{ cursor: "pointer" }}>
            <input
              type="checkbox"
              checked={Boolean(settings.use_clipboard_paste)}
              onChange={(e) =>
                onUpdateSettings({
                  ...settings,
                  use_clipboard_paste: e.target.checked,
                })
              }
            />
            <span>{t.setClipboardPasteLabel}</span>
          </label>

          <label className="row" style={{ cursor: "pointer" }}>
            <input
              type="checkbox"
              checked={settings.input_paused}
              onChange={(e) =>
                onUpdateSettings({
                  ...settings,
                  input_paused: e.target.checked,
                })
              }
            />
            <span>{t.setPauseLabel}</span>
          </label>
        </div>
      </div>

      <div className="card">
        <h3>{t.dashTargetWindow}</h3>
        <div className="kv-row">
          <span className="kv-label">{t.dashTargetWindow}</span>
          <span className="kv-val">
            {diag?.foreground.process_name
              ? `${diag.foreground.process_name} — ${diag.foreground.title}`
              : diag?.foreground.title || "-"}
          </span>
        </div>
        {diag?.foreground.uipi_blocked_likely && (
          <div className="alert danger" style={{ marginTop: 10 }}>
            {t.dashUipiWarn}
          </div>
        )}
        <p style={{ fontSize: 12, color: "var(--muted)", marginBottom: 0 }}>
          {t.dashSubmitNote}
        </p>
      </div>

      <div className="card">
        <div className="grid-3">
          <div>
            <h3>{t.setLangTitle}</h3>
            <select
              value={settings.language}
              onChange={(e) =>
                onUpdateSettings({
                  ...settings,
                  language: e.target.value as AppSettings["language"],
                })
              }
            >
              <option value="system">{t.langSystem}</option>
              <option value="zh-CN">简体中文</option>
              <option value="en">English</option>
            </select>
          </div>
          <div>
            <h3>{t.setThemeTitle}</h3>
            <select
              value={settings.theme}
              onChange={(e) =>
                onUpdateSettings({
                  ...settings,
                  theme: e.target.value as AppSettings["theme"],
                })
              }
            >
              <option value="system">{t.themeSystem}</option>
              <option value="dark">{t.themeDark}</option>
              <option value="light">{t.themeLight}</option>
            </select>
          </div>
          <div>
            <h3>{t.setRetentionTitle}</h3>
            <input
              type="number"
              min={0}
              max={3650}
              value={settings.retention_days}
              onChange={(e) =>
                onUpdateSettings({
                  ...settings,
                  retention_days: Math.max(0, Number(e.target.value) || 0),
                })
              }
            />
          </div>
        </div>
      </div>
    </>
  );
}
