import { useState } from "react";
import { api } from "../api";
import type { Dict } from "../i18n";
import type {
  AppendEnterOverride,
  AppSettings,
  InputMode,
  InputProfile,
} from "../types";

interface Props {
  t: Dict;
  settings: AppSettings;
  profiles: InputProfile[];
  onRefreshProfiles: () => void;
  onUpdateSettings: (s: AppSettings) => void;
}

export function ProfilesPage({
  t,
  settings,
  profiles,
  onRefreshProfiles,
  onUpdateSettings,
}: Props) {
  const [editing, setEditing] = useState<InputProfile | null>(null);

  const startNew = () => {
    setEditing({
      profile_id: `custom-${Date.now()}`,
      name: "Custom",
      input_mode: "PREVIEW_CONFIRM",
      append_enter_override: "FOLLOW_DEVICE_HINT",
      batch_size: 16,
      batch_delay_ms: 5,
      newline_barrier_ms: 10,
      created_at: Date.now(),
    });
  };

  const saveEdit = async () => {
    if (!editing) return;
    await api.saveProfile(editing);
    setEditing(null);
    onRefreshProfiles();
  };

  return (
    <>
      <div className="card">
        <div className="row">
          <h3 style={{ margin: 0 }}>{t.profTitle}</h3>
          <span className="spacer" />
          <button className="btn primary" onClick={startNew}>
            {t.profNewBtn}
          </button>
        </div>
      </div>

      <div className="grid-3">
        {profiles.map((p) => {
          const active = settings.active_profile_id === p.profile_id;
          return (
            <div
              key={p.profile_id}
              className="card"
              style={{
                borderColor: active ? "var(--primary)" : undefined,
              }}
            >
              <div className="row" style={{ marginBottom: 8 }}>
                <strong>{p.name}</strong>
                <span className="spacer" />
                {active && <span className="badge ok">{t.profActive}</span>}
              </div>
              <div className="kv-row">
                <span className="kv-label">{t.dashCurrentMode}</span>
                <span className="kv-val">{p.input_mode}</span>
              </div>
              <div className="kv-row">
                <span className="kv-label">{t.profEnterOverride}</span>
                <span className="kv-val">{p.append_enter_override}</span>
              </div>
              <div className="kv-row">
                <span className="kv-label">Batch / Delay / Barrier</span>
                <span className="kv-val mono">
                  {p.batch_size} / {p.batch_delay_ms}ms / {p.newline_barrier_ms}ms
                </span>
              </div>
              <div className="row" style={{ marginTop: 12 }}>
                {!active && (
                  <button
                    className="btn primary"
                    onClick={() =>
                      onUpdateSettings({
                        ...settings,
                        active_profile_id: p.profile_id,
                        input_mode: p.input_mode,
                      })
                    }
                  >
                    {t.profUseBtn}
                  </button>
                )}
                <button className="btn" onClick={() => setEditing({ ...p })}>
                  Edit
                </button>
                {p.profile_id !== "default" && (
                  <button
                    className="btn danger"
                    onClick={async () => {
                      await api.deleteProfile(p.profile_id);
                      onRefreshProfiles();
                    }}
                  >
                    {t.btnDelete}
                  </button>
                )}
              </div>
            </div>
          );
        })}
      </div>

      {editing && (
        <div className="card">
          <h3>{editing.name}</h3>
          <div className="grid-3">
            <div>
              <div className="kv-label">{t.profName}</div>
              <input
                type="text"
                value={editing.name}
                onChange={(e) =>
                  setEditing({ ...editing, name: e.target.value })
                }
              />
            </div>
            <div>
              <div className="kv-label">{t.dashCurrentMode}</div>
              <select
                value={editing.input_mode}
                onChange={(e) =>
                  setEditing({
                    ...editing,
                    input_mode: e.target.value as InputMode,
                  })
                }
              >
                <option value="RECEIVE_ONLY">RECEIVE_ONLY</option>
                <option value="PREVIEW_CONFIRM">PREVIEW_CONFIRM</option>
                <option value="AUTO_TYPE">AUTO_TYPE</option>
              </select>
            </div>
            <div>
              <div className="kv-label">{t.profEnterOverride}</div>
              <select
                value={editing.append_enter_override}
                onChange={(e) =>
                  setEditing({
                    ...editing,
                    append_enter_override: e.target
                      .value as AppendEnterOverride,
                  })
                }
              >
                <option value="FOLLOW_DEVICE_HINT">{t.enterFollow}</option>
                <option value="FORCE_OFF">{t.enterOff}</option>
                <option value="FORCE_SMART">{t.enterSmart}</option>
                <option value="FORCE_ALWAYS">{t.enterAlways}</option>
              </select>
            </div>
            <div>
              <div className="kv-label">{t.profBatchSize}</div>
              <input
                type="number"
                min={4}
                max={32}
                value={editing.batch_size}
                onChange={(e) =>
                  setEditing({
                    ...editing,
                    batch_size: Math.min(32, Math.max(4, Number(e.target.value) || 16)),
                  })
                }
              />
            </div>
            <div>
              <div className="kv-label">{t.profBatchDelay}</div>
              <input
                type="number"
                min={0}
                max={50}
                value={editing.batch_delay_ms}
                onChange={(e) =>
                  setEditing({
                    ...editing,
                    batch_delay_ms: Math.min(50, Math.max(0, Number(e.target.value) || 0)),
                  })
                }
              />
            </div>
            <div>
              <div className="kv-label">{t.profNewlineBarrier}</div>
              <input
                type="number"
                min={0}
                max={50}
                value={editing.newline_barrier_ms}
                onChange={(e) =>
                  setEditing({
                    ...editing,
                    newline_barrier_ms: Math.min(50, Math.max(0, Number(e.target.value) || 0)),
                  })
                }
              />
            </div>
          </div>
          <div className="row" style={{ marginTop: 14 }}>
            <button className="btn primary" onClick={saveEdit}>
              {t.setSaveBtn}
            </button>
            <button className="btn" onClick={() => setEditing(null)}>
              {t.pairBtnCancel}
            </button>
          </div>
        </div>
      )}
    </>
  );
}
