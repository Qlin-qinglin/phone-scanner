//! Windows global pause hotkey via Win32 `RegisterHotKey` (Section 8.7).
//! Never uses global keyboard hooks (`SetWindowsHookEx`) and never monitors user keystrokes.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use windows::Win32::UI::Input::KeyboardAndMouse::{
    RegisterHotKey, UnregisterHotKey, HOT_KEY_MODIFIERS, MOD_ALT, MOD_CONTROL, MOD_NOREPEAT,
};
use windows::Win32::UI::WindowsAndMessaging::{GetMessageW, MSG, WM_HOTKEY};

const HOTKEY_ID_PAUSE: i32 = 0x5053; // "PS"

/// Spawns a dedicated Win32 message-loop thread that registers `Ctrl+Alt+P` via `RegisterHotKey`
/// and invokes `on_toggle` whenever pressed.
pub fn spawn_pause_hotkey_listener<F>(on_toggle: F) -> Arc<AtomicBool>
where
    F: Fn() + Send + Sync + 'static,
{
    let active = Arc::new(AtomicBool::new(true));
    let active_clone = Arc::clone(&active);

    thread::spawn(move || unsafe {
        let mods: HOT_KEY_MODIFIERS = MOD_CONTROL | MOD_ALT | MOD_NOREPEAT;
        // 'P' = 0x50
        if RegisterHotKey(None, HOTKEY_ID_PAUSE, mods, 0x50).is_err() {
            return;
        }
        let mut msg: MSG = std::mem::zeroed();
        while active_clone.load(Ordering::Relaxed) && GetMessageW(&mut msg, None, 0, 0).0 > 0 {
            if msg.message == WM_HOTKEY && msg.wParam.0 as i32 == HOTKEY_ID_PAUSE {
                on_toggle();
            }
        }
        let _ = UnregisterHotKey(None, HOTKEY_ID_PAUSE);
    });

    active
}
