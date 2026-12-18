//! Unified FIFO Input Scheduler (Section 8.3, 8.6, 8.7).
//!
//! Guarantees:
//! - Single sequential worker thread drains jobs in strict FIFO order (no interleaved keystrokes).
//! - Marks job `DISPATCHING` in SQLite before calling OS backend so crash recovery can mark `NEEDS_REVIEW`.
//! - If foreground window changes mid-input, halts immediately and marks `NEEDS_REVIEW`.
//! - Never auto-types when `input_paused == true` or `input_enabled == false` or mode != `AUTO_TYPE`.

use crate::core::{
    AppendEnterOverride, InputJobStatus, InputMode, TextInjectionOptions, TextInputBackend,
};
use crate::storage::SqliteStorage;
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};

#[derive(Debug, Clone)]
pub struct QueuedInputTask {
    pub job_id: String,
    pub event_id: String,
    pub raw_text: String,
    pub device_append_enter: Option<bool>,
    pub append_enter_override: AppendEnterOverride,
    pub batch_size: usize,
    pub batch_delay_ms: u64,
    pub newline_barrier_ms: u64,
    pub expected_hwnd: Option<isize>,
    pub use_clipboard_paste: bool,
}

#[derive(Debug, Clone)]
pub struct PreviewConfirmRequest {
    pub job_id: String,
    pub event_id: String,
    pub symbology: String,
    pub raw_text: String,
    pub device_append_enter: Option<bool>,
    pub append_enter_override: AppendEnterOverride,
    pub batch_size: usize,
    pub batch_delay_ms: u64,
    pub newline_barrier_ms: u64,
    pub target_hwnd: isize,
    pub target_title: String,
    pub target_process: String,
    pub language: String,
    pub use_clipboard_paste: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct InputJobUpdateEvent {
    pub job_id: String,
    pub event_id: String,
    pub status: InputJobStatus,
    pub error_code: Option<String>,
    pub elapsed_ms: Option<f64>,
}

pub struct InputScheduler {
    queue: Arc<(Mutex<VecDeque<QueuedInputTask>>, Condvar)>,
    paused: Arc<AtomicBool>,
    error_count: Arc<AtomicU64>,
    submitted_count: Arc<AtomicU64>,
}

impl InputScheduler {
    pub fn start<F>(
        storage: Arc<SqliteStorage>,
        backend: Arc<dyn TextInputBackend>,
        on_update: F,
    ) -> Self
    where
        F: Fn(InputJobUpdateEvent) + Send + Sync + 'static,
    {
        Self::start_with_cooldown(storage, backend, 40, on_update)
    }

    pub fn start_with_cooldown<F>(
        storage: Arc<SqliteStorage>,
        backend: Arc<dyn TextInputBackend>,
        inter_job_cooldown_ms: u64,
        on_update: F,
    ) -> Self
    where
        F: Fn(InputJobUpdateEvent) + Send + Sync + 'static,
    {
        let queue = Arc::new((Mutex::new(VecDeque::<QueuedInputTask>::new()), Condvar::new()));
        let paused = Arc::new(AtomicBool::new(false));
        let error_count = Arc::new(AtomicU64::new(0));
        let submitted_count = Arc::new(AtomicU64::new(0));

        let q_worker = Arc::clone(&queue);
        let paused_worker = Arc::clone(&paused);
        let err_worker = Arc::clone(&error_count);
        let sub_worker = Arc::clone(&submitted_count);

        std::thread::spawn(move || loop {
            let task = {
                let (lock, cvar) = &*q_worker;
                let mut guard = match lock.lock() {
                    Ok(g) => g,
                    Err(_) => break,
                };
                while guard.is_empty() || paused_worker.load(Ordering::SeqCst) {
                    guard = match cvar.wait(guard) {
                        Ok(g) => g,
                        Err(_) => return,
                    };
                }
                guard.pop_front().unwrap()
            };

            // Double-check pause right after dequeue so a concurrent pause preserves the task
            if paused_worker.load(Ordering::SeqCst) {
                let (lock, _) = &*q_worker;
                if let Ok(mut guard) = lock.lock() {
                    guard.push_front(task);
                }
                continue;
            }

            // Task E (P1-03): Strict SQLite write gate — MUST persist DISPATCHING before touching OS input
            match storage.transition_job_to_dispatching(&task.job_id, &task.event_id) {
                Ok(true) => {}
                Ok(false) => {
                    // Already dispatched/submitted/mismatched — skip without typing
                    continue;
                }
                Err(db_err) => {
                    err_worker.fetch_add(1, Ordering::Relaxed);
                    on_update(InputJobUpdateEvent {
                        job_id: task.job_id,
                        event_id: task.event_id,
                        status: InputJobStatus::Pending,
                        error_code: Some(format!("SQLITE_DISPATCHING_WRITE_FAILED: {db_err}")),
                        elapsed_ms: None,
                    });
                    continue;
                }
            }

            on_update(InputJobUpdateEvent {
                job_id: task.job_id.clone(),
                event_id: task.event_id.clone(),
                status: InputJobStatus::Dispatching,
                error_code: None,
                elapsed_ms: None,
            });

            #[cfg(windows)]
            let append_enter = crate::platform::windows::unicode_input::resolve_should_append_enter(
                &task.raw_text,
                task.device_append_enter,
                task.append_enter_override,
            );
            #[cfg(not(windows))]
            let append_enter = task.device_append_enter.unwrap_or(false);

            let target_hwnd = match task.expected_hwnd {
                Some(h) if h != 0 => h,
                _ => backend.inspect_foreground().hwnd,
            };
            let opts = TextInjectionOptions {
                append_enter,
                batch_size: task.batch_size,
                batch_delay_ms: task.batch_delay_ms,
                newline_barrier_ms: task.newline_barrier_ms,
                expected_hwnd: Some(target_hwnd),
                use_clipboard_paste: task.use_clipboard_paste,
            };

            let pause_check = || paused_worker.load(Ordering::SeqCst);
            match backend.inject_unicode_text_interruptible(&task.raw_text, &opts, &pause_check) {
                Ok(report) => {
                    if report.focus_changed_mid_input
                        || report.partial_input_uncertain
                        || report.paused_mid_input
                    {
                        err_worker.fetch_add(1, Ordering::Relaxed);
                        let reason = report.detail_error.clone().unwrap_or_else(|| {
                            if report.paused_mid_input {
                                "PAUSED_MID_INPUT".into()
                            } else if report.focus_changed_mid_input {
                                "FOCUS_CHANGED_MID_INPUT".into()
                            } else {
                                "SENDINPUT_PARTIAL_UNCERTAIN".into()
                            }
                        });
                        let _ = storage.update_job_status(
                            &task.job_id,
                            InputJobStatus::NeedsReview,
                            Some(&reason),
                        );
                        on_update(InputJobUpdateEvent {
                            job_id: task.job_id,
                            event_id: task.event_id,
                            status: InputJobStatus::NeedsReview,
                            error_code: Some(reason),
                            elapsed_ms: Some(report.elapsed_ms),
                        });
                    } else {
                        sub_worker.fetch_add(1, Ordering::Relaxed);
                        let _ =
                            storage.update_job_status(&task.job_id, InputJobStatus::Submitted, None);
                        on_update(InputJobUpdateEvent {
                            job_id: task.job_id,
                            event_id: task.event_id,
                            status: InputJobStatus::Submitted,
                            error_code: None,
                            elapsed_ms: Some(report.elapsed_ms),
                        });
                    }
                }
                Err(err) => {
                    err_worker.fetch_add(1, Ordering::Relaxed);
                    let _ = storage.update_job_status(
                        &task.job_id,
                        InputJobStatus::Failed,
                        Some(&err),
                    );
                    on_update(InputJobUpdateEvent {
                        job_id: task.job_id,
                        event_id: task.event_id,
                        status: InputJobStatus::Failed,
                        error_code: Some(err),
                        elapsed_ms: None,
                    });
                }
            }
            if inter_job_cooldown_ms > 0 {
                std::thread::sleep(std::time::Duration::from_millis(inter_job_cooldown_ms));
            }
        });

        Self {
            queue,
            paused,
            error_count,
            submitted_count,
        }
    }

    pub fn set_paused(&self, is_paused: bool) {
        self.paused.store(is_paused, Ordering::SeqCst);
        let (_, cvar) = &*self.queue;
        cvar.notify_all();
    }

    pub fn is_paused(&self) -> bool {
        self.paused.load(Ordering::SeqCst)
    }

    pub fn enqueue(&self, task: QueuedInputTask) {
        let (lock, cvar) = &*self.queue;
        if let Ok(mut guard) = lock.lock() {
            guard.push_back(task);
            cvar.notify_one();
        }
    }

    pub fn queue_depth(&self) -> usize {
        let (lock, _) = &*self.queue;
        lock.lock().map(|g| g.len()).unwrap_or(0)
    }

    pub fn error_count(&self) -> u64 {
        self.error_count.load(Ordering::Relaxed)
    }

    pub fn submitted_count(&self) -> u64 {
        self.submitted_count.load(Ordering::Relaxed)
    }
}

/// Single-threaded queue for native Windows Preview & Confirm system popups.
/// Ensures popups appear one at a time over the active window without ever blocking BLE ACK.
pub struct PreviewConfirmQueue {
    queue: Arc<(Mutex<VecDeque<PreviewConfirmRequest>>, Condvar)>,
}

impl PreviewConfirmQueue {
    pub fn start<F>(
        storage: Arc<SqliteStorage>,
        scheduler: Arc<InputScheduler>,
        on_update: F,
    ) -> Self
    where
        F: Fn(InputJobUpdateEvent) + Send + Sync + 'static,
    {
        let queue = Arc::new((
            Mutex::new(VecDeque::<PreviewConfirmRequest>::new()),
            Condvar::new(),
        ));
        let q_worker = Arc::clone(&queue);

        std::thread::spawn(move || loop {
            let req = {
                let (lock, cvar) = &*q_worker;
                let mut guard = match lock.lock() {
                    Ok(g) => g,
                    Err(_) => break,
                };
                while guard.is_empty() {
                    guard = match cvar.wait(guard) {
                        Ok(g) => g,
                        Err(_) => return,
                    };
                }
                guard.pop_front().unwrap()
            };

            let char_count = req.raw_text.chars().count();
            let preview_body = if char_count > 400 {
                let head: String = req.raw_text.chars().take(400).collect();
                format!("{}...\n(共 {} 字符 / {} chars total)", head, char_count, char_count)
            } else {
                req.raw_text.clone()
            };

            #[cfg(windows)]
            let will_enter = crate::platform::windows::unicode_input::resolve_should_append_enter(
                &req.raw_text,
                req.device_append_enter,
                req.append_enter_override,
            );
            #[cfg(not(windows))]
            let will_enter = req.device_append_enter.unwrap_or(false);

            let is_en = req.language.eq_ignore_ascii_case("en");
            let target_desc = if req.target_title.is_empty() && req.target_process.is_empty() {
                if is_en { "(Current Window)".to_string() } else { "(当前活动窗口)".to_string() }
            } else if req.target_process.is_empty() {
                req.target_title.clone()
            } else {
                format!("{} ({})", req.target_title, req.target_process)
            };

            let (title, msg) = if is_en {
                (
                    "Phone Scanner — Confirm Input",
                    format!(
                        "Type this scanned content into the active window?\n\nTarget: {}\nFormat: {}  |  Length: {} chars  |  Enter: {}\n\n──────── Preview ────────\n{}\n─────────────────────────\n\nClick Yes to type immediately, or No to cancel (kept in History).",
                        target_desc,
                        req.symbology,
                        char_count,
                        if will_enter { "Yes" } else { "No" },
                        preview_body
                    ),
                )
            } else {
                (
                    "Phone Scanner — 确认输入内容",
                    format!(
                        "是否将以下扫码内容输入到原活动窗口？\n\n目标窗口：{}\n条码格式：{}  |  长度：{} 字符  |  回车：{}\n\n──────── 预览内容 ────────\n{}\n─────────────────────────\n\n点击「是(Y)」立即输入，点击「否(N)」取消（仍保留在扫描历史中）。",
                        target_desc,
                        req.symbology,
                        char_count,
                        if will_enter { "自动回车" } else { "不回车" },
                        preview_body
                    ),
                )
            };

            #[cfg(windows)]
            let confirmed = crate::platform::windows::unicode_input::show_preview_confirm_dialog(
                title, &msg,
            );
            #[cfg(not(windows))]
            let confirmed = false;

            if confirmed {
                if scheduler.is_paused() {
                    let _ = storage.update_job_status(
                        &req.job_id,
                        InputJobStatus::WaitingConfirmation,
                        Some("INPUT_PAUSED"),
                    );
                    on_update(InputJobUpdateEvent {
                        job_id: req.job_id,
                        event_id: req.event_id,
                        status: InputJobStatus::WaitingConfirmation,
                        error_code: Some("INPUT_PAUSED".into()),
                        elapsed_ms: None,
                    });
                    continue;
                }
                if !storage
                    .claim_job_for_confirmation(&req.job_id, &req.event_id)
                    .unwrap_or(false)
                {
                    continue;
                }
                #[cfg(windows)]
                {
                    crate::platform::windows::unicode_input::restore_foreground_window(
                        req.target_hwnd,
                    );
                    std::thread::sleep(std::time::Duration::from_millis(120));
                }
                scheduler.enqueue(QueuedInputTask {
                    job_id: req.job_id,
                    event_id: req.event_id,
                    raw_text: req.raw_text,
                    device_append_enter: req.device_append_enter,
                    append_enter_override: req.append_enter_override,
                    batch_size: req.batch_size,
                    batch_delay_ms: req.batch_delay_ms,
                    newline_barrier_ms: req.newline_barrier_ms,
                    expected_hwnd: Some(req.target_hwnd),
                    use_clipboard_paste: req.use_clipboard_paste,
                });
            } else {
                let _ = storage.update_job_status(
                    &req.job_id,
                    InputJobStatus::WaitingConfirmation,
                    Some("USER_CANCELLED_PREVIEW"),
                );
                on_update(InputJobUpdateEvent {
                    job_id: req.job_id,
                    event_id: req.event_id,
                    status: InputJobStatus::WaitingConfirmation,
                    error_code: Some("USER_CANCELLED_PREVIEW".into()),
                    elapsed_ms: None,
                });
                #[cfg(windows)]
                crate::platform::windows::unicode_input::restore_foreground_window(req.target_hwnd);
            }
        });

        Self { queue }
    }

    pub fn enqueue(&self, req: PreviewConfirmRequest) {
        let (lock, cvar) = &*self.queue;
        if let Ok(mut guard) = lock.lock() {
            guard.push_back(req);
            cvar.notify_one();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::commands::validate_and_claim_manual_input;
    use crate::core::{ForegroundWindowInfo, TextInjectionReport};
    use crate::settings::AppSettings;
    use crate::storage::HistoryQuery;
    use std::sync::atomic::AtomicUsize;

    struct MockTextBackend {
        injected: Arc<Mutex<Vec<String>>>,
        call_count: Arc<AtomicUsize>,
        per_char_delay_ms: u64,
    }

    impl MockTextBackend {
        fn new(per_char_delay_ms: u64) -> Self {
            Self {
                injected: Arc::new(Mutex::new(Vec::new())),
                call_count: Arc::new(AtomicUsize::new(0)),
                per_char_delay_ms,
            }
        }
    }

    impl TextInputBackend for MockTextBackend {
        fn inspect_foreground(&self) -> ForegroundWindowInfo {
            ForegroundWindowInfo {
                hwnd: 12345,
                title: "MockNotepad".into(),
                process_name: "notepad.exe".into(),
                pid: 42,
                self_elevated: false,
                target_elevated: Some(false),
                uipi_blocked_likely: false,
            }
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
            _opts: &TextInjectionOptions,
            should_pause: &dyn Fn() -> bool,
        ) -> Result<TextInjectionReport, String> {
            self.call_count.fetch_add(1, Ordering::SeqCst);
            let mut written = String::new();
            let mut sent = 0usize;
            for ch in raw_text.chars() {
                if should_pause() {
                    self.injected.lock().unwrap().push(written);
                    return Ok(TextInjectionReport {
                        utf16_units: sent / 2,
                        events_sent: sent,
                        events_expected: raw_text.encode_utf16().count() * 2,
                        elapsed_ms: 1.0,
                        focus_changed_mid_input: false,
                        uipi_blocked_likely: false,
                        partial_input_uncertain: sent > 0,
                        paused_mid_input: true,
                        detail_error: Some("PAUSED_MID_INPUT".into()),
                    });
                }
                written.push(ch);
                sent += ch.len_utf16() * 2;
                if self.per_char_delay_ms > 0 {
                    std::thread::sleep(std::time::Duration::from_millis(self.per_char_delay_ms));
                }
            }
            self.injected.lock().unwrap().push(written);
            Ok(TextInjectionReport {
                utf16_units: sent / 2,
                events_sent: sent,
                events_expected: sent,
                elapsed_ms: 1.0,
                focus_changed_mid_input: false,
                uipi_blocked_likely: false,
                partial_input_uncertain: false,
                paused_mid_input: false,
                detail_error: None,
            })
        }
    }

    fn make_task(job_id: &str, event_id: &str, raw_text: &str) -> QueuedInputTask {
        QueuedInputTask {
            job_id: job_id.into(),
            event_id: event_id.into(),
            raw_text: raw_text.into(),
            device_append_enter: Some(false),
            append_enter_override: AppendEnterOverride::ForceOff,
            batch_size: 2,
            batch_delay_ms: 0,
            newline_barrier_ms: 0,
            expected_hwnd: Some(12345),
            use_clipboard_paste: false,
        }
    }

    #[test]
    fn task_c_pause_stops_10_queued_jobs_and_resumes_remaining_without_duplicates() {
        let storage = Arc::new(SqliteStorage::open_in_memory().unwrap());
        let backend = Arc::new(MockTextBackend::new(0));
        let scheduler = InputScheduler::start_with_cooldown(
            Arc::clone(&storage),
            Arc::clone(&backend) as Arc<dyn TextInputBackend>,
            0,
            |_| {},
        );
        scheduler.set_paused(true);

        for i in 1..=10 {
            let ev_id = format!("ev-q-{i}");
            let (_, job) = storage.persist_scan_and_create_job(
                &ev_id,
                "dev-1",
                i,
                1000 + i as i64,
                "QR_CODE",
                &format!("ITEM-{i}"),
                None,
                Some(false),
                InputMode::AutoType,
                InputJobStatus::Pending,
            );
            let job = job.unwrap();
            scheduler.enqueue(make_task(&job.job_id, &ev_id, &format!("ITEM-{i}")));
        }

        std::thread::sleep(std::time::Duration::from_millis(60));
        assert_eq!(backend.call_count.load(Ordering::SeqCst), 0);
        assert_eq!(scheduler.queue_depth(), 10);

        // Resume -> all 10 queued jobs drain cleanly once each
        scheduler.set_paused(false);
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(2);
        while scheduler.submitted_count() < 10 && std::time::Instant::now() < deadline {
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
        assert_eq!(scheduler.submitted_count(), 10);
        assert_eq!(backend.injected.lock().unwrap().len(), 10);
    }

    #[test]
    fn task_c_pause_mid_long_text_marks_needs_review_at_atomic_boundary() {
        let storage = Arc::new(SqliteStorage::open_in_memory().unwrap());
        let backend = Arc::new(MockTextBackend::new(15));
        let updates = Arc::new(Mutex::new(Vec::<InputJobUpdateEvent>::new()));
        let updates_c = Arc::clone(&updates);
        let scheduler = InputScheduler::start_with_cooldown(
            Arc::clone(&storage),
            Arc::clone(&backend) as Arc<dyn TextInputBackend>,
            0,
            move |u| {
                updates_c.lock().unwrap().push(u);
            },
        );

        let long_text = "ABCDEFGHIJ🚀🔥1234567890";
        let (_, job) = storage.persist_scan_and_create_job(
            "ev-long",
            "dev-1",
            1,
            1000,
            "QR_CODE",
            long_text,
            None,
            Some(false),
            InputMode::AutoType,
            InputJobStatus::Pending,
        );
        let job = job.unwrap();
        scheduler.enqueue(make_task(&job.job_id, "ev-long", long_text));

        std::thread::sleep(std::time::Duration::from_millis(45));
        scheduler.set_paused(true);

        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(2);
        while std::time::Instant::now() < deadline {
            if updates
                .lock()
                .unwrap()
                .iter()
                .any(|u| u.status == InputJobStatus::NeedsReview)
            {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }

        let got_nr = updates
            .lock()
            .unwrap()
            .iter()
            .any(|u| u.status == InputJobStatus::NeedsReview && u.error_code.as_deref() == Some("PAUSED_MID_INPUT"));
        assert!(got_nr, "Expected NEEDS_REVIEW(PAUSED_MID_INPUT)");
        let partial = backend.injected.lock().unwrap()[0].clone();
        assert!(partial.len() < long_text.len());
    }

    #[test]
    fn task_d_manual_confirm_enforces_idempotency_ownership_mode_and_pause() {
        let storage = Arc::new(SqliteStorage::open_in_memory().unwrap());
        let backend = Arc::new(MockTextBackend::new(0));
        let scheduler = InputScheduler::start_with_cooldown(
            Arc::clone(&storage),
            Arc::clone(&backend) as Arc<dyn TextInputBackend>,
            0,
            |_| {},
        );

        let (_, job) = storage.persist_scan_and_create_job(
            "ev-d1",
            "dev-1",
            1,
            1000,
            "QR_CODE",
            "PAYLOAD-1",
            None,
            Some(false),
            InputMode::PreviewConfirm,
            InputJobStatus::WaitingConfirmation,
        );
        let job = job.unwrap();

        // 1. RECEIVE_ONLY rejects manual confirm
        let mut s_recv = AppSettings::default();
        s_recv.input_mode = InputMode::ReceiveOnly;
        assert_eq!(
            validate_and_claim_manual_input(&storage, &scheduler, &s_recv, &job.job_id, "ev-d1", false)
                .unwrap_err(),
            "INPUT_DISABLED_IN_RECEIVE_ONLY"
        );

        // 2. Paused rejects manual confirm
        let mut s_paused = AppSettings::default();
        s_paused.input_mode = InputMode::PreviewConfirm;
        s_paused.input_paused = true;
        assert_eq!(
            validate_and_claim_manual_input(&storage, &scheduler, &s_paused, &job.job_id, "ev-d1", false)
                .unwrap_err(),
            "INPUT_PAUSED"
        );

        // 3. job_id / event_id mismatch rejected
        let mut s_ok = AppSettings::default();
        s_ok.input_mode = InputMode::PreviewConfirm;
        s_ok.input_paused = false;
        assert_eq!(
            validate_and_claim_manual_input(&storage, &scheduler, &s_ok, &job.job_id, "wrong-ev", false)
                .unwrap_err(),
            "JOB_ALREADY_CLAIMED_OR_MISMATCH"
        );

        // 4. First valid confirm succeeds; second duplicate confirm is rejected atomically
        assert!(validate_and_claim_manual_input(&storage, &scheduler, &s_ok, &job.job_id, "ev-d1", false).is_ok());
        assert_eq!(
            validate_and_claim_manual_input(&storage, &scheduler, &s_ok, &job.job_id, "ev-d1", false)
                .unwrap_err(),
            "JOB_ALREADY_CLAIMED_OR_MISMATCH"
        );

        // 5. Explicit retype on SUBMITTED succeeds and logs audit record
        storage
            .update_job_status(&job.job_id, InputJobStatus::Submitted, None)
            .unwrap();
        assert!(validate_and_claim_manual_input(&storage, &scheduler, &s_ok, &job.job_id, "ev-d1", false).is_err());
        assert!(validate_and_claim_manual_input(&storage, &scheduler, &s_ok, &job.job_id, "ev-d1", true).is_ok());
    }

    #[test]
    fn task_e_sqlite_dispatching_write_failure_blocks_sendinput() {
        let storage = Arc::new(SqliteStorage::open_in_memory().unwrap());
        let backend = Arc::new(MockTextBackend::new(0));
        let updates = Arc::new(Mutex::new(Vec::<InputJobUpdateEvent>::new()));
        let updates_c = Arc::clone(&updates);

        let (_, job) = storage.persist_scan_and_create_job(
            "ev-ro",
            "dev-1",
            1,
            1000,
            "QR_CODE",
            "MUST_NOT_TYPE",
            None,
            Some(false),
            InputMode::AutoType,
            InputJobStatus::Pending,
        );
        let job = job.unwrap();

        // Simulate read-only / locked / unwritable SQLite DB
        storage.set_query_only_for_test(true).unwrap();

        let scheduler = InputScheduler::start_with_cooldown(
            Arc::clone(&storage),
            Arc::clone(&backend) as Arc<dyn TextInputBackend>,
            0,
            move |u| {
                updates_c.lock().unwrap().push(u);
            },
        );
        scheduler.enqueue(make_task(&job.job_id, "ev-ro", "MUST_NOT_TYPE"));

        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(2);
        while updates.lock().unwrap().is_empty() && std::time::Instant::now() < deadline {
            std::thread::sleep(std::time::Duration::from_millis(10));
        }

        // SendInput backend MUST NOT have been called at all!
        assert_eq!(backend.call_count.load(Ordering::SeqCst), 0);
        assert!(updates.lock().unwrap()[0]
            .error_code
            .as_deref()
            .unwrap_or("")
            .contains("SQLITE_DISPATCHING_WRITE_FAILED"));
        // Original scan event still preserved in SQLite
        let rows = storage.query_history(&HistoryQuery::default()).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].event.raw_text, "MUST_NOT_TYPE");
    }
}

pub fn initial_job_status_for_mode(
    mode: InputMode,
    input_enabled: bool,
    input_paused: bool,
) -> InputJobStatus {
    match mode {
        InputMode::ReceiveOnly => InputJobStatus::Submitted,
        InputMode::PreviewConfirm => InputJobStatus::WaitingConfirmation,
        InputMode::AutoType => {
            if input_enabled && !input_paused {
                InputJobStatus::Pending
            } else {
                InputJobStatus::WaitingConfirmation
            }
        }
    }
}
