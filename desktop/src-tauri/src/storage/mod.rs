//! Durable SQLite storage repository (Section 7).
//!
//! Configured with:
//! - `PRAGMA journal_mode = WAL;`
//! - `PRAGMA foreign_keys = ON;`
//! - `PRAGMA busy_timeout = 5000;`
//! - `PRAGMA synchronous = FULL;`
//!
//! Tables: `devices`, `scan_events`, `input_jobs`, `profiles`, `app_settings`.

use crate::core::{
    BleFaultCode, BleFaultIncident, DeviceRecord, FaultConfirmationLevel, InputJobRecord,
    InputJobStatus, InputMode, InputProfile, PairingStatus, ScanEventRecord, SecurityStatus,
    StorageRepository,
};
use crate::settings::AppSettings;
use crate::transport::ble::ScanPersistOutcome;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};
use uuid::Uuid;

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct HistoryQuery {
    pub search: Option<String>,
    pub symbology: Option<String>,
    pub device_id: Option<String>,
    pub status: Option<String>,
    pub limit: Option<u32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HistoryItemView {
    pub event: ScanEventRecord,
    pub job: Option<InputJobRecord>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StorageHealth {
    pub db_path: String,
    pub wal_mode: String,
    pub total_events: u64,
    pub total_devices: u64,
    pub pending_jobs: u64,
    pub needs_review_jobs: u64,
}

pub struct SqliteStorage {
    db_path: PathBuf,
    conn: Mutex<Connection>,
}

impl SqliteStorage {
    #[cfg(test)]
    pub fn open_in_memory() -> Result<Self, String> {
        let conn = Connection::open_in_memory().map_err(|e| format!("open_in_memory failed: {e}"))?;
        conn.execute_batch("PRAGMA foreign_keys=ON; PRAGMA busy_timeout=5000;")
            .map_err(|e| format!("PRAGMA setup failed: {e}"))?;
        let storage = Self {
            conn: Mutex::new(conn),
            db_path: PathBuf::from(":memory:"),
        };
        storage.init_schema()?;
        Ok(storage)
    }

    pub fn open<P: AsRef<Path>>(path: P) -> Result<Self, String> {
        let pb = path.as_ref().to_path_buf();
        if let Some(parent) = pb.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create DB directory: {e}"))?;
        }
        let conn = Connection::open(&pb).map_err(|e| format!("SQLite open failed: {e}"))?;
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA foreign_keys = ON;
             PRAGMA busy_timeout = 5000;
             PRAGMA synchronous = FULL;",
        )
        .map_err(|e| format!("SQLite PRAGMA init failed: {e}"))?;

        let storage = Self {
            db_path: pb,
            conn: Mutex::new(conn),
        };
        storage.init_schema()?;
        storage.recover_crashed_dispatching_jobs()?;
        Ok(storage)
    }

    fn init_schema(&self) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                system_device_id TEXT NOT NULL,
                ble_address TEXT NOT NULL,
                display_name TEXT NOT NULL,
                alias TEXT,
                first_seen INTEGER NOT NULL,
                last_seen INTEGER NOT NULL,
                pairing_status TEXT NOT NULL,
                authorization_status TEXT NOT NULL,
                security_status TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS scan_events (
                event_id TEXT PRIMARY KEY,
                device_id TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                captured_at INTEGER NOT NULL,
                received_at INTEGER NOT NULL,
                symbology TEXT NOT NULL,
                raw_text TEXT NOT NULL,
                raw_bytes TEXT,
                append_enter INTEGER,
                receive_status TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_scan_events_received ON scan_events(received_at DESC);
            CREATE INDEX IF NOT EXISTS idx_scan_events_device ON scan_events(device_id);

            CREATE TABLE IF NOT EXISTS input_jobs (
                job_id TEXT PRIMARY KEY,
                event_id TEXT NOT NULL UNIQUE,
                input_mode TEXT NOT NULL,
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                started_at INTEGER,
                completed_at INTEGER,
                error_code TEXT,
                FOREIGN KEY (event_id) REFERENCES scan_events(event_id) ON DELETE CASCADE
            );
            CREATE INDEX IF NOT EXISTS idx_input_jobs_status ON input_jobs(status);

            CREATE TABLE IF NOT EXISTS profiles (
                profile_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                input_mode TEXT NOT NULL,
                append_enter_override TEXT NOT NULL,
                batch_size INTEGER NOT NULL,
                batch_delay_ms INTEGER NOT NULL,
                newline_barrier_ms INTEGER NOT NULL,
                created_at INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS app_settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS input_audit_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                job_id TEXT NOT NULL,
                event_id TEXT NOT NULL,
                action TEXT NOT NULL,
                created_at INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS ble_fault_incidents (
                incident_id TEXT PRIMARY KEY,
                device_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                fault_code TEXT NOT NULL,
                fault_source TEXT NOT NULL,
                occurred_at INTEGER NOT NULL,
                platform_status TEXT,
                hci_status INTEGER,
                diagnostic_details TEXT NOT NULL,
                confirmation_level TEXT NOT NULL,
                synced_to_peer INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS idx_ble_faults_occurred ON ble_fault_incidents(occurred_at DESC);",
        )
        .map_err(|e| format!("Schema init failed: {e}"))?;

        let now = now_ms();
        let default_profiles = [
            ("default", "Default", "PREVIEW_CONFIRM", "FOLLOW_DEVICE_HINT", 2, 12, 20),
            ("inventory", "Inventory", "AUTO_TYPE", "FORCE_SMART", 2, 12, 20),
            ("excel", "Excel", "AUTO_TYPE", "FORCE_SMART", 2, 12, 25),
            ("terminal", "Terminal", "AUTO_TYPE", "FORCE_SMART", 2, 10, 15),
        ];
        for (id, name, mode, enter_ov, bs, bd, nb) in default_profiles {
            conn.execute(
                "INSERT OR IGNORE INTO profiles
                 (profile_id, name, input_mode, append_enter_override, batch_size, batch_delay_ms, newline_barrier_ms, created_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
                params![id, name, mode, enter_ov, bs, bd, nb, now],
            )
            .map_err(|e| format!("Seed profile failed: {e}"))?;
        }

        // Formal PRAGMA user_version transactional migration tracking (P2-09)
        let current_ver: i32 = conn
            .query_row("PRAGMA user_version;", [], |r| r.get(0))
            .unwrap_or(0);
        if current_ver < 2 {
            let tx = conn
                .transaction()
                .map_err(|e| format!("Schema migration tx begin failed: {e}"))?;
            let _ = tx.execute(
                "UPDATE profiles
                 SET batch_size = 2,
                     batch_delay_ms = CASE WHEN batch_delay_ms < 12 THEN 12 ELSE batch_delay_ms END,
                     newline_barrier_ms = CASE WHEN newline_barrier_ms < 20 THEN 20 ELSE newline_barrier_ms END
                 WHERE profile_id IN ('default', 'inventory', 'excel', 'terminal')",
                [],
            );
            tx.execute_batch("PRAGMA user_version = 2;")
                .map_err(|e| format!("Set PRAGMA user_version=2 failed: {e}"))?;
            tx.commit()
                .map_err(|e| format!("Schema migration tx commit failed: {e}"))?;
        }
        Ok(())
    }

    pub fn schema_version(&self) -> Result<i32, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        conn.query_row("PRAGMA user_version;", [], |r| r.get(0))
            .map_err(|e| format!("schema_version query failed: {e}"))
    }

    /// Prunes scan_events older than `retention_days` (P2-04). `0` means keep forever.
    pub fn prune_expired_history(&self, retention_days: u32) -> Result<usize, String> {
        if retention_days == 0 {
            return Ok(0);
        }
        let cutoff = now_ms().saturating_sub((retention_days as i64) * 86_400_000);
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let n = conn
            .execute(
                "DELETE FROM scan_events WHERE received_at < ?1",
                params![cutoff],
            )
            .map_err(|e| format!("prune_expired_history failed: {e}"))?;
        Ok(n)
    }

    /// Section 7.2: On startup, any job left in `DISPATCHING` from a previous crash MUST become
    /// `NEEDS_REVIEW` rather than auto-replaying, preventing duplicate keystroke injection.
    pub fn recover_crashed_dispatching_jobs(&self) -> Result<usize, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let changed = conn
            .execute(
                "UPDATE input_jobs
                 SET status = 'NEEDS_REVIEW', error_code = 'CRASHED_MID_DISPATCH'
                 WHERE status = 'DISPATCHING'",
                [],
            )
            .map_err(|e| format!("Crash recovery update failed: {e}"))?;
        Ok(changed)
    }

    /// Atomically persists a received SBP SCAN event + its corresponding InputJob inside a single
    /// SQLite transaction BEFORE ACK is sent (Section 5.4 & 5.5).
    /// - Identical existing `event_id` + `raw_text` -> `Duplicate` (no second insert, no second job).
    /// - Existing `event_id` with DIFFERENT `raw_text` -> `Conflict` (protocol error).
    pub fn persist_scan_and_create_job(
        &self,
        event_id: &str,
        device_id: &str,
        sequence: u64,
        captured_at: i64,
        symbology: &str,
        raw_text: &str,
        raw_bytes: Option<&str>,
        append_enter: Option<bool>,
        input_mode: InputMode,
        initial_job_status: InputJobStatus,
    ) -> (ScanPersistOutcome, Option<InputJobRecord>) {
        let mut conn = match self.conn.lock() {
            Ok(c) => c,
            Err(_) => {
                return (
                    ScanPersistOutcome::Error {
                        reason: "DB lock poisoned".into(),
                    },
                    None,
                )
            }
        };

        let tx = match conn.transaction() {
            Ok(t) => t,
            Err(e) => {
                return (
                    ScanPersistOutcome::Error {
                        reason: format!("Transaction begin failed: {e}"),
                    },
                    None,
                )
            }
        };

        let existing: Option<(String, i64)> = match tx
            .query_row(
                "SELECT raw_text, received_at FROM scan_events WHERE event_id = ?1",
                params![event_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
        {
            Ok(v) => v,
            Err(e) => {
                return (
                    ScanPersistOutcome::Error {
                        reason: format!("Lookup failed: {e}"),
                    },
                    None,
                )
            }
        };

        if let Some((existing_text, received_at)) = existing {
            if existing_text == raw_text {
                return (ScanPersistOutcome::Duplicate { received_at }, None);
            } else {
                return (
                    ScanPersistOutcome::Conflict {
                        reason: format!(
                            "event_id={} already persisted with different payload",
                            event_id
                        ),
                    },
                    None,
                );
            }
        }

        let received_at = now_ms();
        let append_enter_int: Option<i64> = append_enter.map(|b| if b { 1 } else { 0 });
        if let Err(e) = tx.execute(
            "INSERT INTO scan_events
             (event_id, device_id, sequence, captured_at, received_at, symbology, raw_text, raw_bytes, append_enter, receive_status)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, 'PERSISTED')",
            params![
                event_id,
                device_id,
                sequence as i64,
                captured_at,
                received_at,
                symbology,
                raw_text,
                raw_bytes,
                append_enter_int
            ],
        ) {
            return (
                ScanPersistOutcome::Error {
                    reason: format!("Insert scan_events failed: {e}"),
                },
                None,
            );
        }

        let job = InputJobRecord {
            job_id: Uuid::new_v4().to_string(),
            event_id: event_id.to_string(),
            input_mode,
            status: initial_job_status,
            created_at: received_at,
            started_at: None,
            completed_at: None,
            error_code: None,
        };

        if let Err(e) = tx.execute(
            "INSERT INTO input_jobs
             (job_id, event_id, input_mode, status, created_at, started_at, completed_at, error_code)
             VALUES (?1, ?2, ?3, ?4, ?5, NULL, NULL, NULL)",
            params![
                job.job_id,
                job.event_id,
                enum_to_str(&job.input_mode),
                enum_to_str(&job.status),
                job.created_at
            ],
        ) {
            return (
                ScanPersistOutcome::Error {
                    reason: format!("Insert input_jobs failed: {e}"),
                },
                None,
            );
        }

        if let Err(e) = tx.commit() {
            return (
                ScanPersistOutcome::Error {
                    reason: format!("Transaction commit failed: {e}"),
                },
                None,
            );
        }

        (ScanPersistOutcome::Inserted { received_at }, Some(job))
    }

    /// Atomically transitions a job to DISPATCHING only if job_id belongs to event_id
    /// and its current status is PENDING or WAITING_CONFIRMATION (Task E / P1-03).
    pub fn transition_job_to_dispatching(
        &self,
        job_id: &str,
        event_id: &str,
    ) -> Result<bool, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let now = now_ms();
        let rows = conn
            .execute(
                "UPDATE input_jobs
                 SET status = 'DISPATCHING', started_at = ?1, error_code = NULL
                 WHERE job_id = ?2 AND event_id = ?3 AND status IN ('PENDING', 'WAITING_CONFIRMATION')",
                params![now, job_id, event_id],
            )
            .map_err(|e| format!("transition_job_to_dispatching failed: {e}"))?;
        Ok(rows == 1)
    }

    /// Atomically claims a job for manual confirmation (Task D / P1-02).
    /// Prevents double-click duplicate typing and rejects job_id/event_id mismatch or already submitted/dispatching jobs.
    pub fn claim_job_for_confirmation(
        &self,
        job_id: &str,
        event_id: &str,
    ) -> Result<bool, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let rows = conn
            .execute(
                "UPDATE input_jobs
                 SET status = 'PENDING', error_code = NULL
                 WHERE job_id = ?1 AND event_id = ?2 AND status IN ('WAITING_CONFIRMATION', 'FAILED')",
                params![job_id, event_id],
            )
            .map_err(|e| format!("claim_job_for_confirmation failed: {e}"))?;
        Ok(rows == 1)
    }

    /// Explicit user-initiated re-type for an already SUBMITTED / NEEDS_REVIEW / FAILED job.
    /// Atomically transitions to PENDING and writes an audit record in `input_audit_log`.
    pub fn request_explicit_retype(&self, job_id: &str, event_id: &str) -> Result<bool, String> {
        let mut conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let now = now_ms();
        let tx = conn
            .transaction()
            .map_err(|e| format!("retype tx begin failed: {e}"))?;
        let rows = tx
            .execute(
                "UPDATE input_jobs
                 SET status = 'PENDING', error_code = 'EXPLICIT_RETYPE'
                 WHERE job_id = ?1 AND event_id = ?2
                   AND status IN ('SUBMITTED', 'NEEDS_REVIEW', 'FAILED', 'WAITING_CONFIRMATION')",
                params![job_id, event_id],
            )
            .map_err(|e| format!("retype update failed: {e}"))?;
        if rows == 1 {
            tx.execute(
                "INSERT INTO input_audit_log (job_id, event_id, action, created_at)
                 VALUES (?1, ?2, 'EXPLICIT_RETYPE', ?3)",
                params![job_id, event_id, now],
            )
            .map_err(|e| format!("retype audit insert failed: {e}"))?;
        }
        tx.commit()
            .map_err(|e| format!("retype tx commit failed: {e}"))?;
        Ok(rows == 1)
    }

    #[cfg(test)]
    pub fn set_query_only_for_test(&self, enabled: bool) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let val = if enabled { "ON" } else { "OFF" };
        conn.execute_batch(&format!("PRAGMA query_only = {val};"))
            .map_err(|e| format!("set_query_only_for_test failed: {e}"))
    }

    pub fn update_job_status(
        &self,
        job_id: &str,
        status: InputJobStatus,
        error_code: Option<&str>,
    ) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let now = now_ms();
        let status_str = enum_to_str(&status);
        match status {
            InputJobStatus::Dispatching => {
                conn.execute(
                    "UPDATE input_jobs SET status = ?1, started_at = ?2, error_code = NULL WHERE job_id = ?3",
                    params![status_str, now, job_id],
                )
            }
            InputJobStatus::Submitted | InputJobStatus::Failed | InputJobStatus::NeedsReview => {
                conn.execute(
                    "UPDATE input_jobs SET status = ?1, completed_at = ?2, error_code = ?3 WHERE job_id = ?4",
                    params![status_str, now, error_code, job_id],
                )
            }
            _ => conn.execute(
                "UPDATE input_jobs SET status = ?1, error_code = ?2 WHERE job_id = ?3",
                params![status_str, error_code, job_id],
            ),
        }
        .map_err(|e| format!("update_job_status failed: {e}"))?;
        Ok(())
    }

    pub fn get_event_by_id(&self, event_id: &str) -> Result<Option<ScanEventRecord>, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        conn.query_row(
            "SELECT event_id, device_id, sequence, captured_at, received_at, symbology, raw_text, raw_bytes, append_enter, receive_status
             FROM scan_events WHERE event_id = ?1",
            params![event_id],
            row_to_scan_event,
        )
        .optional()
        .map_err(|e| format!("get_event_by_id failed: {e}"))
    }

    pub fn query_history(&self, q: &HistoryQuery) -> Result<Vec<HistoryItemView>, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let limit = q.limit.unwrap_or(200).min(1000) as i64;
        let search = q.search.as_deref().unwrap_or("").trim().to_string();
        let symbology = q.symbology.as_deref().unwrap_or("").trim().to_string();
        let device_id = q.device_id.as_deref().unwrap_or("").trim().to_string();
        let status = q.status.as_deref().unwrap_or("").trim().to_string();

        let mut stmt = conn
            .prepare(
                "SELECT e.event_id, e.device_id, e.sequence, e.captured_at, e.received_at,
                        e.symbology, e.raw_text, e.raw_bytes, e.append_enter, e.receive_status,
                        j.job_id, j.input_mode, j.status, j.created_at, j.started_at, j.completed_at, j.error_code
                 FROM scan_events e
                 LEFT JOIN input_jobs j ON e.event_id = j.event_id
                 WHERE (?1 = '' OR e.raw_text LIKE '%' || ?1 || '%' OR e.symbology LIKE '%' || ?1 || '%')
                   AND (?2 = '' OR e.symbology = ?2)
                   AND (?3 = '' OR e.device_id = ?3)
                   AND (?4 = '' OR j.status = ?4)
                 ORDER BY e.received_at DESC
                 LIMIT ?5",
            )
            .map_err(|e| format!("Prepare query_history failed: {e}"))?;

        let rows = stmt
            .query_map(params![search, symbology, device_id, status, limit], |r| {
                let event = row_to_scan_event(r)?;
                let job_id: Option<String> = r.get(10)?;
                let job = if let Some(jid) = job_id {
                    let mode_s: String = r.get(11)?;
                    let st_s: String = r.get(12)?;
                    Some(InputJobRecord {
                        job_id: jid,
                        event_id: event.event_id.clone(),
                        input_mode: str_to_enum(&mode_s).unwrap_or_default(),
                        status: str_to_enum(&st_s).unwrap_or(InputJobStatus::Pending),
                        created_at: r.get(13)?,
                        started_at: r.get(14)?,
                        completed_at: r.get(15)?,
                        error_code: r.get(16)?,
                    })
                } else {
                    None
                };
                Ok(HistoryItemView { event, job })
            })
            .map_err(|e| format!("Execute query_history failed: {e}"))?;

        let mut out = Vec::new();
        for item in rows {
            out.push(item.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn delete_event(&self, event_id: &str) -> Result<bool, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let n = conn
            .execute("DELETE FROM scan_events WHERE event_id = ?1", params![event_id])
            .map_err(|e| format!("delete_event failed: {e}"))?;
        Ok(n > 0)
    }

    pub fn clear_history(&self) -> Result<usize, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let n = conn
            .execute("DELETE FROM scan_events", [])
            .map_err(|e| format!("clear_history failed: {e}"))?;
        Ok(n)
    }

    /// Queries ALL scan history rows without artificial 1000-row truncation (P2-08).
    pub fn query_all_history_for_export(&self) -> Result<Vec<HistoryItemView>, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let mut stmt = conn
            .prepare(
                "SELECT e.event_id, e.device_id, e.sequence, e.captured_at, e.received_at,
                        e.symbology, e.raw_text, e.raw_bytes, e.append_enter, e.receive_status,
                        j.job_id, j.input_mode, j.status, j.created_at, j.started_at, j.completed_at, j.error_code
                 FROM scan_events e
                 LEFT JOIN input_jobs j ON j.event_id = e.event_id
                 ORDER BY e.received_at DESC",
            )
            .map_err(|e| format!("query_all_history_for_export prepare failed: {e}"))?;

        let rows = stmt
            .query_map([], |r| {
                let ev = row_to_scan_event(r)?;
                let job_id: Option<String> = r.get(10)?;
                let job = if let Some(jid) = job_id {
                    let mode_s: String = r.get(11)?;
                    let status_s: String = r.get(12)?;
                    Some(InputJobRecord {
                        job_id: jid,
                        event_id: ev.event_id.clone(),
                        input_mode: str_to_enum(&mode_s).unwrap_or(InputMode::PreviewConfirm),
                        status: str_to_enum(&status_s).unwrap_or(InputJobStatus::Pending),
                        created_at: r.get(13)?,
                        started_at: r.get(14)?,
                        completed_at: r.get(15)?,
                        error_code: r.get(16)?,
                    })
                } else {
                    None
                };
                Ok(HistoryItemView { event: ev, job })
            })
            .map_err(|e| format!("query_all_history_for_export map failed: {e}"))?;

        let mut out = Vec::new();
        for item in rows {
            out.push(item.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    /// Exports ALL scan history to CSV with spreadsheet formula-injection neutralization (=, +, -, @, \t, \r).
    pub fn export_csv(&self) -> Result<String, String> {
        let items = self.query_all_history_for_export()?;
        let mut out = String::from(
            "event_id,device_id,sequence,captured_at,received_at,symbology,raw_text,append_enter,input_status,error_code\n",
        );
        for item in items {
            let e = &item.event;
            let status = item
                .job
                .as_ref()
                .map(|j| enum_to_str(&j.status))
                .unwrap_or_default();
            let err = item
                .job
                .as_ref()
                .and_then(|j| j.error_code.clone())
                .unwrap_or_default();
            let ae = e.append_enter.map(|b| b.to_string()).unwrap_or_default();
            out.push_str(&format!(
                "{},{},{},{},{},{},{},{},{},{}\n",
                csv_escape(&e.event_id),
                csv_escape(&e.device_id),
                e.sequence,
                e.captured_at,
                e.received_at,
                csv_escape(&e.symbology),
                csv_escape(&e.raw_text),
                ae,
                csv_escape(&status),
                csv_escape(&err)
            ));
        }
        Ok(out)
    }

    pub fn export_json(&self) -> Result<String, String> {
        let items = self.query_all_history_for_export()?;
        serde_json::to_string_pretty(&items).map_err(|e| format!("JSON export failed: {e}"))
    }

    pub fn save_ble_fault_incident(&self, incident: &BleFaultIncident) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        conn.execute(
            "INSERT INTO ble_fault_incidents
             (incident_id, device_id, session_id, fault_code, fault_source, occurred_at, platform_status, hci_status, diagnostic_details, confirmation_level, synced_to_peer)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
             ON CONFLICT(incident_id) DO UPDATE SET
                fault_code = excluded.fault_code,
                confirmation_level = excluded.confirmation_level,
                platform_status = COALESCE(excluded.platform_status, ble_fault_incidents.platform_status),
                hci_status = COALESCE(excluded.hci_status, ble_fault_incidents.hci_status),
                diagnostic_details = excluded.diagnostic_details,
                synced_to_peer = MAX(ble_fault_incidents.synced_to_peer, excluded.synced_to_peer)",
            params![
                incident.incident_id,
                incident.device_id,
                incident.session_id,
                enum_to_str(&incident.fault_code),
                incident.fault_source,
                incident.occurred_at,
                incident.platform_status,
                incident.hci_status.map(|v| v as i64),
                incident.diagnostic_details,
                enum_to_str(&incident.confirmation_level),
                if incident.synced_to_peer { 1i64 } else { 0i64 },
            ],
        )
        .map_err(|e| format!("save_ble_fault_incident failed: {e}"))?;
        Ok(())
    }

    pub fn list_ble_fault_incidents(&self, limit: usize) -> Result<Vec<BleFaultIncident>, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let mut stmt = conn
            .prepare(
                "SELECT incident_id, device_id, session_id, fault_code, fault_source, occurred_at,
                        platform_status, hci_status, diagnostic_details, confirmation_level, synced_to_peer
                 FROM ble_fault_incidents
                 ORDER BY occurred_at DESC
                 LIMIT ?1",
            )
            .map_err(|e| format!("list_ble_fault_incidents prepare failed: {e}"))?;
        let rows = stmt
            .query_map(params![limit.clamp(1, 500) as i64], |r| {
                let code_s: String = r.get(3)?;
                let conf_s: String = r.get(9)?;
                let hci_opt: Option<i64> = r.get(7)?;
                let synced: i64 = r.get(10)?;
                Ok(BleFaultIncident {
                    incident_id: r.get(0)?,
                    device_id: r.get(1)?,
                    session_id: r.get(2)?,
                    fault_code: str_to_enum(&code_s).unwrap_or(BleFaultCode::UnknownDisconnect),
                    fault_source: r.get(4)?,
                    occurred_at: r.get(5)?,
                    platform_status: r.get(6)?,
                    hci_status: hci_opt.map(|v| v as u16),
                    diagnostic_details: r.get(8)?,
                    confirmation_level: str_to_enum(&conf_s).unwrap_or(FaultConfirmationLevel::Observed),
                    synced_to_peer: synced != 0,
                })
            })
            .map_err(|e| format!("list_ble_fault_incidents query failed: {e}"))?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    /// Returns unsynced BLE fault incidents in ascending chronological order (paginated).
    pub fn list_unsynced_fault_incidents(&self) -> Result<Vec<BleFaultIncident>, String> {
        self.list_unsynced_fault_incidents_limited(100)
    }

    pub fn list_unsynced_fault_incidents_limited(
        &self,
        limit: usize,
    ) -> Result<Vec<BleFaultIncident>, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let mut stmt = conn
            .prepare(
                "SELECT incident_id, device_id, session_id, fault_code, fault_source, occurred_at,
                        platform_status, hci_status, diagnostic_details, confirmation_level, synced_to_peer
                 FROM ble_fault_incidents
                 WHERE synced_to_peer = 0
                 ORDER BY occurred_at ASC
                 LIMIT ?1",
            )
            .map_err(|e| format!("list_unsynced_fault_incidents prepare failed: {e}"))?;
        let rows = stmt
            .query_map(params![limit as i64], |r| {
                let code_s: String = r.get(3)?;
                let conf_s: String = r.get(9)?;
                let hci_opt: Option<i64> = r.get(7)?;
                let synced: i64 = r.get(10)?;
                Ok(BleFaultIncident {
                    incident_id: r.get(0)?,
                    device_id: r.get(1)?,
                    session_id: r.get(2)?,
                    fault_code: str_to_enum(&code_s).unwrap_or(BleFaultCode::UnknownDisconnect),
                    fault_source: r.get(4)?,
                    occurred_at: r.get(5)?,
                    platform_status: r.get(6)?,
                    hci_status: hci_opt.map(|v| v as u16),
                    diagnostic_details: r.get(8)?,
                    confirmation_level: str_to_enum(&conf_s).unwrap_or(FaultConfirmationLevel::Observed),
                    synced_to_peer: synced != 0,
                })
            })
            .map_err(|e| format!("list_unsynced_fault_incidents query failed: {e}"))?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    /// R2 & R3: Peer-scoped paginated unsynced fault query. Peer B NEVER sees Peer A's faults.
    pub fn list_unsynced_fault_incidents_for_device(
        &self,
        device_id: &str,
        limit: usize,
    ) -> Result<Vec<BleFaultIncident>, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let mut stmt = conn
            .prepare(
                "SELECT incident_id, device_id, session_id, fault_code, fault_source, occurred_at,
                        platform_status, hci_status, diagnostic_details, confirmation_level, synced_to_peer
                 FROM ble_fault_incidents
                 WHERE synced_to_peer = 0 AND UPPER(device_id) = UPPER(?1)
                 ORDER BY occurred_at ASC
                 LIMIT ?2",
            )
            .map_err(|e| format!("list_unsynced_fault_incidents_for_device prepare failed: {e}"))?;
        let rows = stmt
            .query_map(params![device_id, limit as i64], |r| {
                let code_s: String = r.get(3)?;
                let conf_s: String = r.get(9)?;
                let hci_opt: Option<i64> = r.get(7)?;
                let synced: i64 = r.get(10)?;
                Ok(BleFaultIncident {
                    incident_id: r.get(0)?,
                    device_id: r.get(1)?,
                    session_id: r.get(2)?,
                    fault_code: str_to_enum(&code_s).unwrap_or(BleFaultCode::UnknownDisconnect),
                    fault_source: r.get(4)?,
                    occurred_at: r.get(5)?,
                    platform_status: r.get(6)?,
                    hci_status: hci_opt.map(|v| v as u16),
                    diagnostic_details: r.get(8)?,
                    confirmation_level: str_to_enum(&conf_s).unwrap_or(FaultConfirmationLevel::Observed),
                    synced_to_peer: synced != 0,
                })
            })
            .map_err(|e| format!("list_unsynced_fault_incidents_for_device query failed: {e}"))?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn get_latest_unsynced_fault_incident(&self) -> Result<Option<BleFaultIncident>, String> {
        Ok(self.list_unsynced_fault_incidents()?.into_iter().next())
    }

    pub fn mark_ble_fault_synced(&self, incident_id: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        conn.execute(
            "UPDATE ble_fault_incidents SET synced_to_peer = 1 WHERE incident_id = ?1",
            params![incident_id],
        )
        .map_err(|e| format!("mark_ble_fault_synced failed: {e}"))?;
        Ok(())
    }

    /// R2: Peer-scoped Fault ACK — Peer B CANNOT confirm Peer A's fault incident.
    pub fn mark_ble_fault_synced_for_device(
        &self,
        incident_id: &str,
        device_id: &str,
    ) -> Result<bool, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let affected = conn
            .execute(
                "UPDATE ble_fault_incidents SET synced_to_peer = 1
                 WHERE incident_id = ?1 AND UPPER(device_id) = UPPER(?2)",
                params![incident_id, device_id],
            )
            .map_err(|e| format!("mark_ble_fault_synced_for_device failed: {e}"))?;
        Ok(affected > 0)
    }

    /// R3: Used to prevent duplicate MIC failure counter increments on retransmitted incidents.
    pub fn fault_incident_exists(&self, incident_id: &str) -> Result<bool, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let count: i64 = conn
            .query_row(
                "SELECT COUNT(1) FROM ble_fault_incidents WHERE incident_id = ?1",
                params![incident_id],
                |r| r.get(0),
            )
            .map_err(|e| format!("fault_incident_exists failed: {e}"))?;
        Ok(count > 0)
    }

    pub fn upsert_device(&self, dev: &DeviceRecord) -> Result<(), String> {
        let mut conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let tx = conn
            .transaction()
            .map_err(|e| format!("upsert_device tx begin failed: {e}"))?;

        // P2-07: If pairing previously created a temporary `ble:<address>` record and we now have
        // a real SBP device_id, merge alias & first_seen and remove the temporary duplicate row.
        let mut merged_alias = dev.alias.clone();
        let mut merged_first_seen = dev.first_seen;
        if !dev.device_id.starts_with("ble:") && !dev.ble_address.is_empty() {
            let temp_id = format!("ble:{}", dev.ble_address);
            if let Ok(Some((old_alias, old_first))) = tx
                .query_row(
                    "SELECT alias, first_seen FROM devices WHERE device_id = ?1 OR (ble_address = ?2 AND device_id LIKE 'ble:%')",
                    params![temp_id, dev.ble_address],
                    |r| Ok((r.get::<_, Option<String>>(0)?, r.get::<_, i64>(1)?)),
                )
                .optional()
            {
                if merged_alias.is_none() {
                    merged_alias = old_alias;
                }
                merged_first_seen = merged_first_seen.min(old_first);
                let _ = tx.execute(
                    "DELETE FROM devices WHERE device_id = ?1 OR (ble_address = ?2 AND device_id LIKE 'ble:%')",
                    params![temp_id, dev.ble_address],
                );
            }
        }

        tx.execute(
            "INSERT INTO devices
             (device_id, system_device_id, ble_address, display_name, alias, first_seen, last_seen, pairing_status, authorization_status, security_status)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)
             ON CONFLICT(device_id) DO UPDATE SET
               system_device_id = excluded.system_device_id,
               ble_address = excluded.ble_address,
               display_name = excluded.display_name,
               alias = COALESCE(devices.alias, excluded.alias),
               last_seen = excluded.last_seen,
               pairing_status = excluded.pairing_status,
               authorization_status = excluded.authorization_status,
               security_status = excluded.security_status",
            params![
                dev.device_id,
                dev.system_device_id,
                dev.ble_address,
                dev.display_name,
                merged_alias,
                merged_first_seen,
                dev.last_seen,
                enum_to_str(&dev.pairing_status),
                dev.authorization_status,
                enum_to_str(&dev.security_status)
            ],
        )
        .map_err(|e| format!("upsert_device failed: {e}"))?;
        tx.commit()
            .map_err(|e| format!("upsert_device tx commit failed: {e}"))?;
        Ok(())
    }

    pub fn list_devices(&self) -> Result<Vec<DeviceRecord>, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let mut stmt = conn
            .prepare(
                "SELECT device_id, system_device_id, ble_address, display_name, alias, first_seen, last_seen, pairing_status, authorization_status, security_status
                 FROM devices ORDER BY last_seen DESC",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| {
                let ps: String = r.get(7)?;
                let ss: String = r.get(9)?;
                Ok(DeviceRecord {
                    device_id: r.get(0)?,
                    system_device_id: r.get(1)?,
                    ble_address: r.get(2)?,
                    display_name: r.get(3)?,
                    alias: r.get(4)?,
                    first_seen: r.get(5)?,
                    last_seen: r.get(6)?,
                    pairing_status: str_to_enum(&ps).unwrap_or(PairingStatus::Unpaired),
                    authorization_status: r.get(8)?,
                    security_status: str_to_enum(&ss).unwrap_or(SecurityStatus::Unknown),
                })
            })
            .map_err(|e| e.to_string())?;
        let mut out = Vec::new();
        for item in rows {
            out.push(item.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn rename_device(&self, device_id: &str, alias: Option<&str>) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        conn.execute(
            "UPDATE devices SET alias = ?1 WHERE device_id = ?2",
            params![alias, device_id],
        )
        .map_err(|e| format!("rename_device failed: {e}"))?;
        Ok(())
    }

    pub fn delete_device(&self, device_id: &str) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        conn.execute("DELETE FROM devices WHERE device_id = ?1", params![device_id])
            .map_err(|e| format!("delete_device failed: {e}"))?;
        Ok(())
    }

    pub fn list_profiles(&self) -> Result<Vec<InputProfile>, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let mut stmt = conn
            .prepare(
                "SELECT profile_id, name, input_mode, append_enter_override, batch_size, batch_delay_ms, newline_barrier_ms, created_at
                 FROM profiles ORDER BY created_at ASC",
            )
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| {
                let im: String = r.get(2)?;
                let ae: String = r.get(3)?;
                Ok(InputProfile {
                    profile_id: r.get(0)?,
                    name: r.get(1)?,
                    input_mode: str_to_enum(&im).unwrap_or_default(),
                    append_enter_override: str_to_enum(&ae).unwrap_or_default(),
                    batch_size: r.get::<_, i64>(4)? as u32,
                    batch_delay_ms: r.get::<_, i64>(5)? as u32,
                    newline_barrier_ms: r.get::<_, i64>(6)? as u32,
                    created_at: r.get(7)?,
                })
            })
            .map_err(|e| e.to_string())?;
        let mut out = Vec::new();
        for item in rows {
            out.push(item.map_err(|e| e.to_string())?);
        }
        Ok(out)
    }

    pub fn save_profile(&self, p: &InputProfile) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        conn.execute(
            "INSERT INTO profiles
             (profile_id, name, input_mode, append_enter_override, batch_size, batch_delay_ms, newline_barrier_ms, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(profile_id) DO UPDATE SET
               name = excluded.name,
               input_mode = excluded.input_mode,
               append_enter_override = excluded.append_enter_override,
               batch_size = excluded.batch_size,
               batch_delay_ms = excluded.batch_delay_ms,
               newline_barrier_ms = excluded.newline_barrier_ms",
            params![
                p.profile_id,
                p.name,
                enum_to_str(&p.input_mode),
                enum_to_str(&p.append_enter_override),
                p.batch_size as i64,
                p.batch_delay_ms as i64,
                p.newline_barrier_ms as i64,
                p.created_at
            ],
        )
        .map_err(|e| format!("save_profile failed: {e}"))?;
        Ok(())
    }

    pub fn delete_profile(&self, profile_id: &str) -> Result<(), String> {
        if profile_id == "default" {
            return Err("Cannot delete the built-in Default profile".into());
        }
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        conn.execute("DELETE FROM profiles WHERE profile_id = ?1", params![profile_id])
            .map_err(|e| format!("delete_profile failed: {e}"))?;
        Ok(())
    }

    pub fn load_settings(&self) -> Result<AppSettings, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let raw: Option<String> = conn
            .query_row(
                "SELECT value FROM app_settings WHERE key = 'settings_json'",
                [],
                |r| r.get(0),
            )
            .optional()
            .map_err(|e| format!("load_settings failed: {e}"))?;
        if let Some(json) = raw {
            Ok(serde_json::from_str(&json).unwrap_or_default())
        } else {
            Ok(AppSettings::default())
        }
    }

    pub fn save_settings(&self, s: &AppSettings) -> Result<(), String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let json = serde_json::to_string(s).map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO app_settings (key, value) VALUES ('settings_json', ?1)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![json],
        )
        .map_err(|e| format!("save_settings failed: {e}"))?;
        Ok(())
    }

    pub fn health(&self) -> Result<StorageHealth, String> {
        let conn = self.conn.lock().map_err(|_| "DB lock poisoned")?;
        let wal: String = conn
            .query_row("PRAGMA journal_mode", [], |r| r.get(0))
            .unwrap_or_else(|_| "unknown".into());
        let total_events: i64 = conn
            .query_row("SELECT COUNT(*) FROM scan_events", [], |r| r.get(0))
            .unwrap_or(0);
        let total_devices: i64 = conn
            .query_row("SELECT COUNT(*) FROM devices", [], |r| r.get(0))
            .unwrap_or(0);
        let pending_jobs: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM input_jobs WHERE status IN ('PENDING','WAITING_CONFIRMATION')",
                [],
                |r| r.get(0),
            )
            .unwrap_or(0);
        let needs_review_jobs: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM input_jobs WHERE status = 'NEEDS_REVIEW'",
                [],
                |r| r.get(0),
            )
            .unwrap_or(0);
        Ok(StorageHealth {
            db_path: self.db_path.display().to_string(),
            wal_mode: wal,
            total_events: total_events as u64,
            total_devices: total_devices as u64,
            pending_jobs: pending_jobs as u64,
            needs_review_jobs: needs_review_jobs as u64,
        })
    }
}

impl StorageRepository for SqliteStorage {
    fn ping(&self) -> Result<(), String> {
        self.health().map(|_| ())
    }
}

fn row_to_scan_event(r: &rusqlite::Row<'_>) -> rusqlite::Result<ScanEventRecord> {
    let ae: Option<i64> = r.get(8)?;
    Ok(ScanEventRecord {
        event_id: r.get(0)?,
        device_id: r.get(1)?,
        sequence: r.get::<_, i64>(2)? as u64,
        captured_at: r.get(3)?,
        received_at: r.get(4)?,
        symbology: r.get(5)?,
        raw_text: r.get(6)?,
        raw_bytes: r.get(7)?,
        append_enter: ae.map(|v| v != 0),
        receive_status: r.get(9)?,
    })
}

fn enum_to_str<T: Serialize>(v: &T) -> String {
    serde_json::to_string(v)
        .unwrap_or_default()
        .trim_matches('"')
        .to_string()
}

fn str_to_enum<T: for<'de> Deserialize<'de>>(s: &str) -> Option<T> {
    serde_json::from_str(&format!("\"{}\"", s)).ok()
}

pub fn csv_escape(raw: &str) -> String {
    let trimmed_start = raw.trim_start_matches([' ', '\t']);
    let dangerous = trimmed_start.starts_with(['=', '+', '-', '@'])
        || raw.starts_with(['\t', '\r']);
    let safe = if dangerous {
        format!("'{}", raw)
    } else {
        raw.to_string()
    };
    let escaped = safe.replace('"', "\"\"");
    format!("\"{}\"", escaped)
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_db(name: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!("ps_stage2_{}_{}.db", name, Uuid::new_v4()));
        let _ = std::fs::remove_file(&p);
        p
    }

    #[test]
    fn persists_idempotently_and_detects_event_id_conflict() {
        let p = temp_db("idemp");
        let db = SqliteStorage::open(&p).unwrap();

        let (o1, j1) = db.persist_scan_and_create_job(
            "ev-1",
            "android-1",
            1,
            1000,
            "QR_CODE",
            "00123 中文 🚀",
            None,
            Some(true),
            InputMode::PreviewConfirm,
            InputJobStatus::WaitingConfirmation,
        );
        assert!(matches!(o1, ScanPersistOutcome::Inserted { .. }));
        assert!(j1.is_some());

        // Same event_id + identical raw_text -> Duplicate, no second job
        let (o2, j2) = db.persist_scan_and_create_job(
            "ev-1",
            "android-1",
            1,
            1000,
            "QR_CODE",
            "00123 中文 🚀",
            None,
            Some(true),
            InputMode::PreviewConfirm,
            InputJobStatus::WaitingConfirmation,
        );
        assert!(matches!(o2, ScanPersistOutcome::Duplicate { .. }));
        assert!(j2.is_none());

        // Same event_id + DIFFERENT raw_text -> Conflict
        let (o3, j3) = db.persist_scan_and_create_job(
            "ev-1",
            "android-1",
            1,
            1000,
            "QR_CODE",
            "TAMPERED",
            None,
            Some(true),
            InputMode::PreviewConfirm,
            InputJobStatus::WaitingConfirmation,
        );
        assert!(matches!(o3, ScanPersistOutcome::Conflict { .. }));
        assert!(j3.is_none());

        let h = db.health().unwrap();
        assert_eq!(h.total_events, 1);
        assert_eq!(h.wal_mode.to_lowercase(), "wal");
        drop(db);
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn startup_recovers_dispatching_jobs_to_needs_review_without_replaying() {
        let p = temp_db("crash_recovery");
        {
            let db = SqliteStorage::open(&p).unwrap();
            let (_, j) = db.persist_scan_and_create_job(
                "ev-crash",
                "android-1",
                1,
                1000,
                "CODE_128",
                "SKU-999",
                None,
                Some(false),
                InputMode::AutoType,
                InputJobStatus::Pending,
            );
            let job = j.unwrap();
            db.update_job_status(&job.job_id, InputJobStatus::Dispatching, None)
                .unwrap();
            // Simulate abrupt process crash while job is DISPATCHING
        }

        let db_reopened = SqliteStorage::open(&p).unwrap();
        let items = db_reopened
            .query_history(&HistoryQuery {
                search: None,
                symbology: None,
                device_id: None,
                status: Some("NEEDS_REVIEW".into()),
                limit: Some(10),
            })
            .unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(
            items[0].job.as_ref().unwrap().error_code.as_deref(),
            Some("CRASHED_MID_DISPATCH")
        );
        drop(db_reopened);
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn csv_export_neutralizes_formula_injection_without_mutating_db() {
        let p = temp_db("csv");
        let db = SqliteStorage::open(&p).unwrap();
        db.persist_scan_and_create_job(
            "ev-csv",
            "android-1",
            1,
            1000,
            "QR_CODE",
            "=SUM(A1:A2)",
            None,
            None,
            InputMode::ReceiveOnly,
            InputJobStatus::Submitted,
        );
        let csv = db.export_csv().unwrap();
        assert!(csv.contains("\"'=SUM(A1:A2)\""));
        let ev = db.get_event_by_id("ev-csv").unwrap().unwrap();
        assert_eq!(ev.raw_text, "=SUM(A1:A2)");
        drop(db);
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn p2_07_08_09_device_merge_full_export_over_1000_and_schema_version() {
        let db = SqliteStorage::open_in_memory().unwrap();
        // P2-09: PRAGMA user_version upgraded to 2
        assert_eq!(db.schema_version().unwrap(), 2);

        // P2-07: Pairing record (ble:<addr>) merges cleanly when real SBP device_id connects
        let paired = DeviceRecord {
            device_id: "ble:02:00:00:00:45:EA".into(),
            system_device_id: "ble:02:00:00:00:45:EA".into(),
            ble_address: "02:00:00:00:45:EA".into(),
            display_name: "Test Phone".into(),
            alias: Some("My Phone".into()),
            first_seen: 1000,
            last_seen: 1000,
            pairing_status: PairingStatus::Paired,
            authorization_status: "PENDING".into(),
            security_status: SecurityStatus::Unknown,
        };
        db.upsert_device(&paired).unwrap();
        let connected = DeviceRecord {
            device_id: "android-test-device".into(),
            system_device_id: "ble:02:00:00:00:45:EA".into(),
            ble_address: "02:00:00:00:45:EA".into(),
            display_name: "PhoneScanner-Test".into(),
            alias: None,
            first_seen: 2000,
            last_seen: 2000,
            pairing_status: PairingStatus::Paired,
            authorization_status: "AUTHORIZED".into(),
            security_status: SecurityStatus::Encrypted,
        };
        db.upsert_device(&connected).unwrap();
        let devices = db.list_devices().unwrap();
        assert_eq!(devices.len(), 1);
        assert_eq!(devices[0].device_id, "android-test-device");
        assert_eq!(devices[0].alias.as_deref(), Some("My Phone"));
        assert_eq!(devices[0].first_seen, 1000);

        // P2-08: Export > 1000 rows MUST NOT silently truncate at 1000
        for i in 1..=1050u64 {
            db.persist_scan_and_create_job(
                &format!("ev-bulk-{i}"),
                "android-2211133C",
                i,
                1000 + i as i64,
                "QR_CODE",
                &format!("VAL-{i}"),
                None,
                None,
                InputMode::ReceiveOnly,
                InputJobStatus::Submitted,
            );
        }
        let csv = db.export_csv().unwrap();
        // 1 header line + 1050 data lines = 1051 lines
        assert_eq!(csv.lines().count(), 1051);
        let json = db.export_json().unwrap();
        let parsed: Vec<HistoryItemView> = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed.len(), 1050);
    }
}
