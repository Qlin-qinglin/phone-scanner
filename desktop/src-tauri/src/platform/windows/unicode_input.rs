//! Windows Win32 SendInput(KEYEVENTF_UNICODE) engine with WinUI 3 Notepad throttling,
//! atomic UTF-16 surrogate pairs, newline flush barriers, foreground-window focus guard,
//! and UIPI elevation inspection (Section 8).

use crate::core::{
    AppendEnterOverride, ForegroundWindowInfo, TextInjectionOptions, TextInjectionReport,
    TextInputBackend,
};
use std::mem::{size_of, zeroed};
use std::thread;
use std::time::{Duration, Instant};
use windows::Win32::Foundation::{CloseHandle, HANDLE, HWND};
use windows::Win32::Security::{
    GetTokenInformation, TokenElevation, TOKEN_ELEVATION, TOKEN_QUERY,
};
use windows::Win32::System::Threading::{
    GetCurrentProcess, OpenProcess, OpenProcessToken, QueryFullProcessImageNameW,
    PROCESS_NAME_WIN32, PROCESS_QUERY_LIMITED_INFORMATION,
};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE,
    VIRTUAL_KEY, VK_CONTROL, VK_RETURN, VK_TAB, VK_V,
};
use windows::core::PCWSTR;
use windows::Win32::UI::WindowsAndMessaging::{
    GetForegroundWindow, GetWindowTextLengthW, GetWindowTextW, GetWindowThreadProcessId,
    MessageBoxW, SetForegroundWindow, IDYES, MB_DEFBUTTON2, MB_ICONQUESTION, MB_SETFOREGROUND,
    MB_TOPMOST, MB_YESNO,
};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LogicalAtom {
    Enter,
    Tab,
    /// One BMP UTF-16 unit (2 INPUT events) or one surrogate pair (4 INPUT events, kept atomic)
    UnicodeUnits(Vec<u16>),
}

/// Resolves whether a trailing Enter should be appended based on profile override,
/// Android SBP `append_enter` hint, and raw text tail (Section 8.5).
/// Never modifies `raw_text`. Empty text never appends Enter.
pub fn resolve_should_append_enter(
    raw_text: &str,
    device_hint: Option<bool>,
    profile_override: AppendEnterOverride,
) -> bool {
    if raw_text.is_empty() {
        return false;
    }
    let ends_with_eol = raw_text.ends_with('\n') || raw_text.ends_with('\r');
    match profile_override {
        AppendEnterOverride::ForceOff => false,
        AppendEnterOverride::ForceSmart => !ends_with_eol,
        AppendEnterOverride::ForceAlways => true,
        AppendEnterOverride::FollowDeviceHint => match device_hint {
            Some(true) => !ends_with_eol,
            Some(false) | None => false,
        },
    }
}

/// Converts raw UTF-8 text into atomic logical input units:
/// - Collapses `\r\n` into a single `LogicalAtom::Enter`
/// - Keeps UTF-16 surrogate pairs together in a single `LogicalAtom::UnicodeUnits` so batching NEVER splits them
/// - Preserves leading zeros, spaces, tabs, case, internal line breaks, CJK, Emoji, and CJK Ext-B surrogates
pub fn tokenize_logical_atoms(raw_text: &str, append_enter: bool) -> Vec<LogicalAtom> {
    let mut atoms = Vec::with_capacity(raw_text.len() + 1);
    let mut chars = raw_text.chars().peekable();
    while let Some(ch) = chars.next() {
        match ch {
            '\r' => {
                if chars.peek() == Some(&'\n') {
                    chars.next();
                }
                atoms.push(LogicalAtom::Enter);
            }
            '\n' => atoms.push(LogicalAtom::Enter),
            '\t' => atoms.push(LogicalAtom::Tab),
            other => {
                let mut buf = [0u16; 2];
                let slice = other.encode_utf16(&mut buf);
                atoms.push(LogicalAtom::UnicodeUnits(slice.to_vec()));
            }
        }
    }
    if append_enter && !raw_text.is_empty() {
        atoms.push(LogicalAtom::Enter);
    }
    atoms
}

fn make_vk_inputs(vk: VIRTUAL_KEY) -> [INPUT; 2] {
    let mut down: INPUT = unsafe { zeroed() };
    down.r#type = INPUT_KEYBOARD;
    down.Anonymous = INPUT_0 {
        ki: KEYBDINPUT {
            wVk: vk,
            wScan: 0,
            dwFlags: Default::default(),
            time: 0,
            dwExtraInfo: 0,
        },
    };
    let mut up = down;
    up.Anonymous.ki.dwFlags = KEYEVENTF_KEYUP;
    [down, up]
}

fn make_unicode_inputs(unit: u16) -> [INPUT; 2] {
    let mut down: INPUT = unsafe { zeroed() };
    down.r#type = INPUT_KEYBOARD;
    down.Anonymous = INPUT_0 {
        ki: KEYBDINPUT {
            wVk: VIRTUAL_KEY(0),
            wScan: unit,
            dwFlags: KEYEVENTF_UNICODE,
            time: 0,
            dwExtraInfo: 0,
        },
    };
    let mut up = down;
    up.Anonymous.ki.dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP;
    [down, up]
}

fn is_process_elevated(proc_handle: HANDLE) -> Option<bool> {
    unsafe {
        let mut token = HANDLE::default();
        if OpenProcessToken(proc_handle, TOKEN_QUERY, &mut token).is_err() {
            return None;
        }
        let mut elev: TOKEN_ELEVATION = zeroed();
        let mut ret_len: u32 = 0;
        let ok = GetTokenInformation(
            token,
            TokenElevation,
            Some(&mut elev as *mut _ as *mut _),
            size_of::<TOKEN_ELEVATION>() as u32,
            &mut ret_len,
        )
        .is_ok();
        let _ = CloseHandle(token);
        if ok {
            Some(elev.TokenIsElevated != 0)
        } else {
            None
        }
    }
}

fn query_process_name(pid: u32) -> String {
    unsafe {
        let Ok(hproc) = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) else {
            return String::new();
        };
        let mut buf = [0u16; 260];
        let mut len = buf.len() as u32;
        let name = if QueryFullProcessImageNameW(
            hproc,
            PROCESS_NAME_WIN32,
            windows::core::PWSTR(buf.as_mut_ptr()),
            &mut len,
        )
        .is_ok()
        {
            let full = String::from_utf16_lossy(&buf[..len as usize]);
            full.rsplit('\\').next().unwrap_or(&full).to_string()
        } else {
            String::new()
        };
        let _ = CloseHandle(hproc);
        name
    }
}

pub struct WindowsUnicodeInputBackend;

impl Default for WindowsUnicodeInputBackend {
    fn default() -> Self {
        Self::new()
    }
}

impl WindowsUnicodeInputBackend {
    pub fn new() -> Self {
        Self
    }

    pub fn foreground_window_info() -> ForegroundWindowInfo {
        unsafe {
            let hwnd: HWND = GetForegroundWindow();
            let raw_hwnd = hwnd.0 as isize;
            let mut pid: u32 = 0;
            let _ = GetWindowThreadProcessId(hwnd, Some(&mut pid));

            let title = if !hwnd.0.is_null() {
                let len = GetWindowTextLengthW(hwnd);
                if len > 0 {
                    let mut buf = vec![0u16; (len + 1) as usize];
                    let got = GetWindowTextW(hwnd, &mut buf);
                    String::from_utf16_lossy(&buf[..got as usize])
                } else {
                    String::new()
                }
            } else {
                String::new()
            };

            let process_name = if pid != 0 {
                query_process_name(pid)
            } else {
                String::new()
            };

            let self_elevated = is_process_elevated(GetCurrentProcess()).unwrap_or(false);
            let target_elevated = if pid != 0 {
                match OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) {
                    Ok(h) => {
                        let e = is_process_elevated(h);
                        let _ = CloseHandle(h);
                        e
                    }
                    Err(_) => Some(true), // Access denied usually indicates higher integrity/elevated process
                }
            } else {
                None
            };

            let uipi_blocked_likely = !self_elevated && target_elevated == Some(true);

            ForegroundWindowInfo {
                hwnd: raw_hwnd,
                title,
                process_name,
                pid,
                self_elevated,
                target_elevated,
                uipi_blocked_likely,
            }
        }
    }
}

pub trait SendInputSink {
    fn foreground_hwnd(&self) -> isize;
    fn send_inputs(&self, inputs: &[INPUT]) -> usize;
    fn sleep(&self, dur: Duration);
}

struct Win32SendInputSink;

impl SendInputSink for Win32SendInputSink {
    fn foreground_hwnd(&self) -> isize {
        unsafe { GetForegroundWindow().0 as isize }
    }
    fn send_inputs(&self, inputs: &[INPUT]) -> usize {
        unsafe { SendInput(inputs, size_of::<INPUT>() as i32) as usize }
    }
    fn sleep(&self, dur: Duration) {
        if !dur.is_zero() {
            thread::sleep(dur);
        }
    }
}

/// Emits matching KEYUP cleanup events for any KeyDown in `sent_prefix` that did not get its KeyUp sent.
fn cleanup_unpaired_keydowns(sink: &dyn SendInputSink, sent_prefix: &[INPUT]) {
    let mut cleanup: Vec<INPUT> = Vec::new();
    // Walk sent events in reverse so modifier keys (e.g. VK_CONTROL) are released last
    let mut i = 0usize;
    while i < sent_prefix.len() {
        let inp = sent_prefix[i];
        let is_up = unsafe { (inp.Anonymous.ki.dwFlags.0 & KEYEVENTF_KEYUP.0) != 0 };
        if !is_up {
            // Check if a matching KEYUP for the same (wVk, wScan) exists later in sent_prefix
            let vk = unsafe { inp.Anonymous.ki.wVk };
            let scan = unsafe { inp.Anonymous.ki.wScan };
            let has_up = sent_prefix[(i + 1)..].iter().any(|later| unsafe {
                (later.Anonymous.ki.dwFlags.0 & KEYEVENTF_KEYUP.0) != 0
                    && later.Anonymous.ki.wVk == vk
                    && later.Anonymous.ki.wScan == scan
            });
            if !has_up {
                let mut up = inp;
                unsafe {
                    up.Anonymous.ki.dwFlags |= KEYEVENTF_KEYUP;
                }
                cleanup.push(up);
            }
        }
        i += 1;
    }
    cleanup.reverse();
    if !cleanup.is_empty() {
        let _ = sink.send_inputs(&cleanup);
    }
}

pub fn inject_atoms_with_sink(
    raw_text: &str,
    target_hwnd: isize,
    opts: &TextInjectionOptions,
    sink: &dyn SendInputSink,
    should_pause: &dyn Fn() -> bool,
    started: Instant,
) -> Result<TextInjectionReport, String> {
    let atoms = tokenize_logical_atoms(raw_text, opts.append_enter);
    // Send strictly ONE logical character (1 BMP char = 2 INPUTs, or 1 atomic surrogate pair = 4 INPUTs)
    // per SendInput() call with inter-character pacing.
    let char_delay = Duration::from_millis(opts.batch_delay_ms.max(8));
    let colon_settle = Duration::from_millis(18);
    let newline_barrier = Duration::from_millis(opts.newline_barrier_ms.max(15));

    let mut pending_batch: Vec<INPUT> = Vec::with_capacity(4);
    let mut events_sent: usize = 0;
    let mut events_expected: usize = 0;
    let mut utf16_units: usize = 0;

    enum FlushStatus {
        Ok,
        FocusChanged,
        Paused,
        PartialUncertain(String),
        ZeroSent(String),
    }

    let flush_atom = |batch: &mut Vec<INPUT>,
                      sent_acc: &mut usize,
                      expected_acc: &mut usize,
                      delay_after: Duration|
     -> FlushStatus {
        if batch.is_empty() {
            return FlushStatus::Ok;
        }
        if should_pause() {
            batch.clear();
            return FlushStatus::Paused;
        }
        if sink.foreground_hwnd() != target_hwnd {
            batch.clear();
            return FlushStatus::FocusChanged;
        }
        let n = batch.len();
        *expected_acc += n;
        let sent = sink.send_inputs(batch);
        if sent != n {
            if sent > 0 {
                cleanup_unpaired_keydowns(sink, &batch[..sent.min(n)]);
            }
            *sent_acc += sent;
            batch.clear();
            if *sent_acc == 0 {
                return FlushStatus::ZeroSent(format!("SENDINPUT_ZERO_SENT: sent 0/{}", n));
            }
            return FlushStatus::PartialUncertain(format!(
                "SENDINPUT_PARTIAL_CHAR: sent {}/{} (total {}/{})",
                sent, n, *sent_acc, *expected_acc
            ));
        }
        *sent_acc += sent;
        batch.clear();
        sink.sleep(delay_after);
        FlushStatus::Ok
    };

    for atom in atoms {
        if should_pause() {
            return Ok(TextInjectionReport {
                utf16_units,
                events_sent,
                events_expected,
                elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
                focus_changed_mid_input: false,
                uipi_blocked_likely: false,
                partial_input_uncertain: events_sent > 0,
                paused_mid_input: true,
                detail_error: Some("PAUSED_MID_INPUT".into()),
            });
        }
        let status = match atom {
            LogicalAtom::Enter => {
                sink.sleep(newline_barrier);
                pending_batch.extend_from_slice(&make_vk_inputs(VK_RETURN));
                utf16_units += 1;
                flush_atom(
                    &mut pending_batch,
                    &mut events_sent,
                    &mut events_expected,
                    newline_barrier,
                )
            }
            LogicalAtom::Tab => {
                pending_batch.extend_from_slice(&make_vk_inputs(VK_TAB));
                utf16_units += 1;
                flush_atom(
                    &mut pending_batch,
                    &mut events_sent,
                    &mut events_expected,
                    char_delay,
                )
            }
            LogicalAtom::UnicodeUnits(units) => {
                let is_colon = units.len() == 1 && units[0] == (':' as u16);
                for u in units {
                    pending_batch.extend_from_slice(&make_unicode_inputs(u));
                    utf16_units += 1;
                }
                let delay = if is_colon {
                    char_delay + colon_settle
                } else {
                    char_delay
                };
                flush_atom(
                    &mut pending_batch,
                    &mut events_sent,
                    &mut events_expected,
                    delay,
                )
            }
        };

        match status {
            FlushStatus::Ok => {}
            FlushStatus::FocusChanged => {
                return Ok(TextInjectionReport {
                    utf16_units,
                    events_sent,
                    events_expected,
                    elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
                    focus_changed_mid_input: true,
                    uipi_blocked_likely: false,
                    partial_input_uncertain: events_sent > 0,
                    paused_mid_input: false,
                    detail_error: Some("FOCUS_CHANGED_MID_INPUT".into()),
                });
            }
            FlushStatus::Paused => {
                return Ok(TextInjectionReport {
                    utf16_units,
                    events_sent,
                    events_expected,
                    elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
                    focus_changed_mid_input: false,
                    uipi_blocked_likely: false,
                    partial_input_uncertain: events_sent > 0,
                    paused_mid_input: true,
                    detail_error: Some("PAUSED_MID_INPUT".into()),
                });
            }
            FlushStatus::PartialUncertain(msg) => {
                return Ok(TextInjectionReport {
                    utf16_units,
                    events_sent,
                    events_expected,
                    elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
                    focus_changed_mid_input: false,
                    uipi_blocked_likely: false,
                    partial_input_uncertain: true,
                    paused_mid_input: false,
                    detail_error: Some(msg),
                });
            }
            FlushStatus::ZeroSent(msg) => return Err(msg),
        }
    }

    Ok(TextInjectionReport {
        utf16_units,
        events_sent,
        events_expected,
        elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
        focus_changed_mid_input: false,
        uipi_blocked_likely: false,
        partial_input_uncertain: false,
        paused_mid_input: false,
        detail_error: None,
    })
}

pub fn inject_clipboard_paste_with_sink(
    raw_text: &str,
    target_hwnd: isize,
    opts: &TextInjectionOptions,
    sink: &dyn SendInputSink,
    should_pause: &dyn Fn() -> bool,
    started: Instant,
) -> Result<TextInjectionReport, String> {
    let utf16_units = raw_text.encode_utf16().count();
    if should_pause() {
        return Ok(TextInjectionReport {
            utf16_units,
            events_sent: 0,
            events_expected: 0,
            elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
            focus_changed_mid_input: false,
            uipi_blocked_likely: false,
            partial_input_uncertain: false,
            paused_mid_input: true,
            detail_error: Some("PAUSED_MID_INPUT".into()),
        });
    }
    if sink.foreground_hwnd() != target_hwnd {
        return Ok(TextInjectionReport {
            utf16_units,
            events_sent: 0,
            events_expected: 0,
            elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
            focus_changed_mid_input: true,
            uipi_blocked_likely: false,
            partial_input_uncertain: false,
            paused_mid_input: false,
            detail_error: Some("FOCUS_CHANGED_MID_INPUT".into()),
        });
    }

    let paste_events = [
        make_vk_single(VK_CONTROL, false),
        make_vk_single(VK_V, false),
        make_vk_single(VK_V, true),
        make_vk_single(VK_CONTROL, true),
    ];
    let mut events_expected = paste_events.len();
    let mut events_sent = sink.send_inputs(&paste_events);
    if events_sent != paste_events.len() {
        if events_sent > 0 {
            cleanup_unpaired_keydowns(sink, &paste_events[..events_sent.min(paste_events.len())]);
            return Ok(TextInjectionReport {
                utf16_units,
                events_sent,
                events_expected,
                elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
                focus_changed_mid_input: false,
                uipi_blocked_likely: false,
                partial_input_uncertain: true,
                paused_mid_input: false,
                detail_error: Some(format!(
                    "SENDINPUT_PASTE_PARTIAL: sent {}/{}",
                    events_sent,
                    paste_events.len()
                )),
            });
        }
        return Err("SENDINPUT_PASTE_ZERO_SENT: sent 0/4".into());
    }

    // Wait for target app to complete Ctrl+V paste before optional Enter
    sink.sleep(Duration::from_millis(65));

    if opts.append_enter && !raw_text.is_empty() {
        if should_pause() {
            return Ok(TextInjectionReport {
                utf16_units,
                events_sent,
                events_expected,
                elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
                focus_changed_mid_input: false,
                uipi_blocked_likely: false,
                partial_input_uncertain: true,
                paused_mid_input: true,
                detail_error: Some("PAUSED_BEFORE_ENTER".into()),
            });
        }
        if sink.foreground_hwnd() != target_hwnd {
            return Ok(TextInjectionReport {
                utf16_units,
                events_sent,
                events_expected,
                elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
                focus_changed_mid_input: true,
                uipi_blocked_likely: false,
                partial_input_uncertain: true,
                paused_mid_input: false,
                detail_error: Some("FOCUS_CHANGED_BEFORE_ENTER".into()),
            });
        }
        let enter_events = make_vk_inputs(VK_RETURN);
        events_expected += enter_events.len();
        let enter_sent = sink.send_inputs(&enter_events);
        events_sent += enter_sent;
        if enter_sent != enter_events.len() {
            if enter_sent > 0 {
                cleanup_unpaired_keydowns(sink, &enter_events[..enter_sent.min(enter_events.len())]);
            }
            return Ok(TextInjectionReport {
                utf16_units,
                events_sent,
                events_expected,
                elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
                focus_changed_mid_input: false,
                uipi_blocked_likely: false,
                partial_input_uncertain: true,
                paused_mid_input: false,
                detail_error: Some(format!(
                    "SENDINPUT_ENTER_PARTIAL: sent {}/{}",
                    enter_sent,
                    enter_events.len()
                )),
            });
        }
        sink.sleep(Duration::from_millis(opts.newline_barrier_ms.max(20)));
    }

    Ok(TextInjectionReport {
        utf16_units,
        events_sent,
        events_expected,
        elapsed_ms: started.elapsed().as_secs_f64() * 1000.0,
        focus_changed_mid_input: false,
        uipi_blocked_likely: false,
        partial_input_uncertain: false,
        paused_mid_input: false,
        detail_error: None,
    })
}

impl TextInputBackend for WindowsUnicodeInputBackend {
    fn inspect_foreground(&self) -> ForegroundWindowInfo {
        Self::foreground_window_info()
    }

    fn inject_unicode_text(
        &self,
        raw_text: &str,
        opts: &TextInjectionOptions,
    ) -> Result<TextInjectionReport, String> {
        self.inject_unicode_text_interruptible(raw_text, opts, &|| false)
    }

    fn inject_unicode_text_interruptible(
        &self,
        raw_text: &str,
        opts: &TextInjectionOptions,
        should_pause: &dyn Fn() -> bool,
    ) -> Result<TextInjectionReport, String> {
        let started = Instant::now();
        let fg = Self::foreground_window_info();
        if fg.hwnd == 0 {
            return Err("NO_FOREGROUND_WINDOW".into());
        }
        if fg.uipi_blocked_likely {
            return Err("UIPI_ELEVATED_TARGET".into());
        }

        let target_hwnd = opts.expected_hwnd.unwrap_or(fg.hwnd);
        let sink = Win32SendInputSink;
        if opts.use_clipboard_paste {
            let previous = read_clipboard_text().ok();
            write_clipboard_text(raw_text)?;
            let res = inject_clipboard_paste_with_sink(
                raw_text,
                target_hwnd,
                opts,
                &sink,
                should_pause,
                started,
            );
            if let Some(prev) = previous {
                let _ = write_clipboard_text(&prev);
            }
            return res;
        }
        inject_atoms_with_sink(raw_text, target_hwnd, opts, &sink, should_pause, started)
    }
}

/// Shows a native Windows topmost Yes/No confirmation dialog right over the user's active app
/// (similar to Windows Terminal's multi-line paste confirmation popup).
pub fn show_preview_confirm_dialog(title: &str, message: &str) -> bool {
    let mut title_w: Vec<u16> = title.encode_utf16().collect();
    title_w.push(0);
    let mut msg_w: Vec<u16> = message.encode_utf16().collect();
    msg_w.push(0);
    let res = unsafe {
        MessageBoxW(
            None,
            PCWSTR(msg_w.as_ptr()),
            PCWSTR(title_w.as_ptr()),
            MB_YESNO | MB_ICONQUESTION | MB_TOPMOST | MB_SETFOREGROUND | MB_DEFBUTTON2,
        )
    };
    res == IDYES
}

/// Restores keyboard focus back to the original target window after closing the confirmation dialog.
pub fn restore_foreground_window(hwnd: isize) {
    if hwnd != 0 {
        unsafe {
            let _ = SetForegroundWindow(HWND(hwnd as *mut core::ffi::c_void));
        }
    }
}

const CF_UNICODETEXT: u32 = 13;
const GMEM_MOVEABLE: u32 = 0x0002;

#[link(name = "user32")]
extern "system" {
    fn OpenClipboard(h_wnd_new_owner: *mut core::ffi::c_void) -> i32;
    fn CloseClipboard() -> i32;
    fn EmptyClipboard() -> i32;
    fn SetClipboardData(u_format: u32, h_mem: *mut core::ffi::c_void) -> *mut core::ffi::c_void;
    fn GetClipboardData(u_format: u32) -> *mut core::ffi::c_void;
}

#[link(name = "kernel32")]
extern "system" {
    fn GlobalAlloc(u_flags: u32, dw_bytes: usize) -> *mut core::ffi::c_void;
    fn GlobalLock(h_mem: *mut core::ffi::c_void) -> *mut core::ffi::c_void;
    fn GlobalUnlock(h_mem: *mut core::ffi::c_void) -> i32;
    fn GlobalFree(h_mem: *mut core::ffi::c_void) -> *mut core::ffi::c_void;
    fn GlobalSize(h_mem: *mut core::ffi::c_void) -> usize;
}

pub const MAX_CLIPBOARD_UTF16_UNITS: usize = 65_536;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ClipboardReadError {
    ClipboardBusy,
    NoUnicodeData,
    InvalidHandle,
    EmptyAllocation,
    MissingNulTerminator,
    ExceedsMaxLength,
    InvalidUtf16,
}

struct ClipboardGuard;
impl Drop for ClipboardGuard {
    fn drop(&mut self) {
        unsafe {
            CloseClipboard();
        }
    }
}

struct GlobalLockGuard(*mut core::ffi::c_void);
impl Drop for GlobalLockGuard {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe {
                GlobalUnlock(self.0);
            }
        }
    }
}

/// Strictly bounded UTF-16 clipboard parser: never scans past `units.len()`,
/// rejects missing NUL terminators, oversized text, and invalid UTF-16 surrogates.
pub fn parse_bounded_utf16_clipboard(
    units: &[u16],
    max_units: usize,
) -> Result<String, ClipboardReadError> {
    if units.is_empty() {
        return Err(ClipboardReadError::EmptyAllocation);
    }
    let scan_limit = units.len().min(max_units.saturating_add(1));
    let nul_pos = units[..scan_limit].iter().position(|&u| u == 0);
    match nul_pos {
        Some(pos) if pos <= max_units => {
            String::from_utf16(&units[..pos]).map_err(|_| ClipboardReadError::InvalidUtf16)
        }
        Some(_) => Err(ClipboardReadError::ExceedsMaxLength),
        None => {
            if units.len() > max_units {
                Err(ClipboardReadError::ExceedsMaxLength)
            } else {
                Err(ClipboardReadError::MissingNulTerminator)
            }
        }
    }
}

fn read_clipboard_from_hglobal(h_data: *mut core::ffi::c_void) -> Result<String, ClipboardReadError> {
    if h_data.is_null() {
        return Err(ClipboardReadError::InvalidHandle);
    }
    let byte_size = unsafe { GlobalSize(h_data) };
    if byte_size < size_of::<u16>() {
        return Err(ClipboardReadError::EmptyAllocation);
    }
    let ptr = unsafe { GlobalLock(h_data) } as *const u16;
    if ptr.is_null() {
        return Err(ClipboardReadError::InvalidHandle);
    }
    let _lock_guard = GlobalLockGuard(h_data);
    let max_alloc_units = byte_size / size_of::<u16>();
    let capped_units = max_alloc_units.min(MAX_CLIPBOARD_UTF16_UNITS + 1);
    let slice = unsafe { std::slice::from_raw_parts(ptr, capped_units) };
    parse_bounded_utf16_clipboard(slice, MAX_CLIPBOARD_UTF16_UNITS)
}

fn open_clipboard_with_retry() -> bool {
    for _ in 0..5 {
        if unsafe { OpenClipboard(std::ptr::null_mut()) } != 0 {
            return true;
        }
        thread::sleep(Duration::from_millis(12));
    }
    false
}

fn read_clipboard_text() -> Result<String, ClipboardReadError> {
    if !open_clipboard_with_retry() {
        return Err(ClipboardReadError::ClipboardBusy);
    }
    let _clip_guard = ClipboardGuard;
    let h_data = unsafe { GetClipboardData(CF_UNICODETEXT) };
    if h_data.is_null() {
        return Err(ClipboardReadError::NoUnicodeData);
    }
    read_clipboard_from_hglobal(h_data)
}

fn write_clipboard_text(text: &str) -> Result<(), String> {
    let mut utf16: Vec<u16> = text.encode_utf16().collect();
    utf16.push(0);
    let byte_len = utf16.len() * size_of::<u16>();

    if !open_clipboard_with_retry() {
        return Err("CLIPBOARD_BUSY".into());
    }
    unsafe {
        EmptyClipboard();
        let h_mem = GlobalAlloc(GMEM_MOVEABLE, byte_len);
        if h_mem.is_null() {
            CloseClipboard();
            return Err("CLIPBOARD_ALLOC_FAILED".into());
        }
        let dst = GlobalLock(h_mem) as *mut u16;
        if dst.is_null() {
            GlobalFree(h_mem);
            CloseClipboard();
            return Err("CLIPBOARD_LOCK_FAILED".into());
        }
        std::ptr::copy_nonoverlapping(utf16.as_ptr(), dst, utf16.len());
        GlobalUnlock(h_mem);
        if SetClipboardData(CF_UNICODETEXT, h_mem).is_null() {
            GlobalFree(h_mem);
            CloseClipboard();
            return Err("CLIPBOARD_SET_FAILED".into());
        }
        CloseClipboard();
        Ok(())
    }
}

fn make_vk_single(vk: VIRTUAL_KEY, key_up: bool) -> INPUT {
    let mut inp: INPUT = unsafe { zeroed() };
    inp.r#type = INPUT_KEYBOARD;
    inp.Anonymous = INPUT_0 {
        ki: KEYBDINPUT {
            wVk: vk,
            wScan: 0,
            dwFlags: if key_up {
                KEYEVENTF_KEYUP
            } else {
                Default::default()
            },
            time: 0,
            dwExtraInfo: 0,
        },
    };
    inp
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn surrogate_pairs_stay_atomic_and_crlf_collapses() {
        let sample = "00123 中文 日本語 한국어 🚀🔥✅📦📱😀👍 𠀀𠀁𡃁𪚥\r\nLine2\tCol2 ";
        let atoms = tokenize_logical_atoms(sample, true);
        // Must preserve surrogate pairs as 2-unit atomic entries
        let surrogates: Vec<&Vec<u16>> = atoms
            .iter()
            .filter_map(|a| match a {
                LogicalAtom::UnicodeUnits(u) if u.len() == 2 => Some(u),
                _ => None,
            })
            .collect();
        // 🚀 🔥 📦 📱 😀 👍 (6 surrogate emojis; ✅ is BMP U+2705) + 𠀀 𠀁 𡃁 𪚥 (4 CJK Ext-B) = 10 surrogate pairs
        assert_eq!(surrogates.len(), 10);
        // One Enter from \r\n + one trailing Enter from append_enter=true
        assert_eq!(atoms.iter().filter(|a| **a == LogicalAtom::Enter).count(), 2);
        assert_eq!(atoms.iter().filter(|a| **a == LogicalAtom::Tab).count(), 1);
    }

    #[test]
    fn append_enter_policy_respects_all_modes_and_empty_guard() {
        assert!(!resolve_should_append_enter("", Some(true), AppendEnterOverride::ForceAlways));
        assert!(resolve_should_append_enter("ABC123", Some(true), AppendEnterOverride::FollowDeviceHint));
        assert!(!resolve_should_append_enter("ABC123\n", Some(true), AppendEnterOverride::FollowDeviceHint));
        assert!(!resolve_should_append_enter("ABC123\r\n", Some(true), AppendEnterOverride::ForceSmart));
        assert!(resolve_should_append_enter("ABC123\r\n", Some(false), AppendEnterOverride::ForceAlways));
        assert!(!resolve_should_append_enter("ABC123", Some(true), AppendEnterOverride::ForceOff));
        assert!(!resolve_should_append_enter("ABC123", None, AppendEnterOverride::FollowDeviceHint));
    }

    #[test]
    fn clipboard_parser_enforces_bounds_nul_utf16_and_invalid_handle() {
        // Normal clipboard text (ASCII + CJK + Emoji)
        let mut normal: Vec<u16> = "Hello 中文 🚀".encode_utf16().collect();
        normal.push(0);
        assert_eq!(
            parse_bounded_utf16_clipboard(&normal, MAX_CLIPBOARD_UTF16_UNITS).unwrap(),
            "Hello 中文 🚀"
        );

        // Empty string with NUL terminator
        assert_eq!(
            parse_bounded_utf16_clipboard(&[0u16], MAX_CLIPBOARD_UTF16_UNITS).unwrap(),
            ""
        );

        // Empty allocation (0 bytes)
        assert_eq!(
            parse_bounded_utf16_clipboard(&[], MAX_CLIPBOARD_UTF16_UNITS),
            Err(ClipboardReadError::EmptyAllocation)
        );

        // Missing NUL terminator within allocated buffer -> rejected, never reads OOB
        let no_nul: Vec<u16> = "ABC".encode_utf16().collect();
        assert_eq!(
            parse_bounded_utf16_clipboard(&no_nul, MAX_CLIPBOARD_UTF16_UNITS),
            Err(ClipboardReadError::MissingNulTerminator)
        );

        // Oversized text (> max_units)
        let mut huge = vec!['A' as u16; 32];
        huge.push(0);
        assert_eq!(
            parse_bounded_utf16_clipboard(&huge, 16),
            Err(ClipboardReadError::ExceedsMaxLength)
        );

        // Malformed UTF-16 (lone high surrogate)
        let bad_utf16 = [0xD800u16, 0x0041u16, 0u16];
        assert_eq!(
            parse_bounded_utf16_clipboard(&bad_utf16, MAX_CLIPBOARD_UTF16_UNITS),
            Err(ClipboardReadError::InvalidUtf16)
        );

        // Invalid null HGLOBAL handle
        assert_eq!(
            read_clipboard_from_hglobal(std::ptr::null_mut()),
            Err(ClipboardReadError::InvalidHandle)
        );
    }

    struct MockSendInputSink {
        hwnd: isize,
        returns: std::sync::Mutex<std::collections::VecDeque<usize>>,
        recorded: std::sync::Mutex<Vec<Vec<(u16, u16, u32)>>>,
    }

    impl MockSendInputSink {
        fn new(hwnd: isize, returns: Vec<usize>) -> Self {
            Self {
                hwnd,
                returns: std::sync::Mutex::new(returns.into()),
                recorded: std::sync::Mutex::new(Vec::new()),
            }
        }
        fn calls(&self) -> Vec<Vec<(u16, u16, u32)>> {
            self.recorded.lock().unwrap().clone()
        }
    }

    impl SendInputSink for MockSendInputSink {
        fn foreground_hwnd(&self) -> isize {
            self.hwnd
        }
        fn send_inputs(&self, inputs: &[INPUT]) -> usize {
            let snap: Vec<(u16, u16, u32)> = inputs
                .iter()
                .map(|i| unsafe {
                    (
                        i.Anonymous.ki.wVk.0,
                        i.Anonymous.ki.wScan,
                        i.Anonymous.ki.dwFlags.0,
                    )
                })
                .collect();
            self.recorded.lock().unwrap().push(snap);
            self.returns
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or(inputs.len())
        }
        fn sleep(&self, _dur: Duration) {}
    }

    #[test]
    fn sendinput_zero_partial_full_keydown_cleanup_and_paste_enter_failure() {
        let opts = TextInjectionOptions {
            append_enter: false,
            ..Default::default()
        };

        // 1. 0 events succeeded on first char -> Err(SENDINPUT_ZERO_SENT)
        let sink_zero = MockSendInputSink::new(100, vec![0]);
        let res_zero = inject_atoms_with_sink("AB", 100, &opts, &sink_zero, &|| false, Instant::now());
        assert!(res_zero.is_err());

        // 2. Full events succeeded -> clean report
        let sink_full = MockSendInputSink::new(100, vec![2, 2]);
        let res_full = inject_atoms_with_sink("AB", 100, &opts, &sink_full, &|| false, Instant::now()).unwrap();
        assert!(!res_full.partial_input_uncertain);
        assert_eq!(res_full.events_sent, 4);
        assert_eq!(res_full.events_expected, 4);

        // 3. KeyDown succeeded, KeyUp failed on first char (sent=1 of 2) -> cleanup KeyUp emitted + partial_input_uncertain=true
        let sink_kd = MockSendInputSink::new(100, vec![1, 1]);
        let res_kd = inject_atoms_with_sink("AB", 100, &opts, &sink_kd, &|| false, Instant::now()).unwrap();
        assert!(res_kd.partial_input_uncertain);
        assert!(res_kd.detail_error.as_deref().unwrap_or("").contains("SENDINPUT_PARTIAL_CHAR"));
        let calls = sink_kd.calls();
        assert_eq!(calls.len(), 2); // 1st call: [down, up]; 2nd call: cleanup [up]
        assert_eq!(calls[1].len(), 1);
        assert_ne!(calls[1][0].2 & KEYEVENTF_KEYUP.0, 0);

        // 4. Partial on 2nd char (1st char 2/2, 2nd char 0/2) -> partial_input_uncertain=true
        let sink_part = MockSendInputSink::new(100, vec![2, 0]);
        let res_part = inject_atoms_with_sink("AB", 100, &opts, &sink_part, &|| false, Instant::now()).unwrap();
        assert!(res_part.partial_input_uncertain);
        assert_eq!(res_part.events_sent, 2);

        // 5. Clipboard paste text succeeded (4/4), Enter failed (1/2) -> cleanup VK_RETURN KeyUp + partial_input_uncertain=true
        let paste_opts = TextInjectionOptions {
            append_enter: true,
            use_clipboard_paste: true,
            ..Default::default()
        };
        let sink_paste = MockSendInputSink::new(100, vec![4, 1, 1]);
        let res_paste = inject_clipboard_paste_with_sink(
            "HELLO",
            100,
            &paste_opts,
            &sink_paste,
            &|| false,
            Instant::now(),
        )
        .unwrap();
        assert!(res_paste.partial_input_uncertain);
        assert!(res_paste.detail_error.as_deref().unwrap_or("").contains("SENDINPUT_ENTER_PARTIAL"));
        let pcalls = sink_paste.calls();
        assert_eq!(pcalls.len(), 3); // Ctrl+V (4), Enter (2, sent 1), cleanup VK_RETURN up (1)
        assert_eq!(pcalls[2][0].0, VK_RETURN.0);
        assert_ne!(pcalls[2][0].2 & KEYEVENTF_KEYUP.0, 0);
    }
}
