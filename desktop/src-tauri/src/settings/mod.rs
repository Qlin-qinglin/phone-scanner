//! Desktop application settings model (Section 7.1 & Section 9.4).

use crate::core::InputMode;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppSettings {
    /// "system" | "zh-CN" | "en"
    pub language: String,
    /// "system" | "dark" | "light"
    pub theme: String,
    /// Master input enable flag (default false on first run; Preview & Confirm is default mode)
    pub input_enabled: bool,
    /// Global input pause flag toggled by button or RegisterHotKey
    pub input_paused: bool,
    /// Default safe mode is PreviewConfirm
    pub input_mode: InputMode,
    /// Active profile_id
    pub active_profile_id: String,
    /// Global pause hotkey descriptor (e.g. "Ctrl+Alt+P")
    pub pause_hotkey: String,
    /// Retention days: 0 means keep forever (default)
    pub retention_days: u32,
    /// Auto-reconnect to last paired device
    pub auto_reconnect: bool,
    /// Optional fast lossless clipboard paste mode (saves & restores clipboard around Ctrl+V)
    #[serde(default)]
    pub use_clipboard_paste: bool,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            language: "system".into(),
            theme: "system".into(),
            input_enabled: false,
            input_paused: false,
            input_mode: InputMode::PreviewConfirm,
            active_profile_id: "default".into(),
            pause_hotkey: "Ctrl+Alt+P".into(),
            retention_days: 0,
            auto_reconnect: true,
            use_clipboard_paste: false,
        }
    }
}
