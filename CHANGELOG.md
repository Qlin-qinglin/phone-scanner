# Changelog

All notable changes to **Phone Scanner** are documented in this file.

## [1.0.0-rc.2] — 2026-12-18 (Release Candidate 2)

### Fixed & Hardened
- **Legacy Pending Outbox Peer Isolation (A.1)**: Legacy pre-v4 or unassigned pending BLE scan records (`target_peer_address = NULL`) are now strictly frozen alongside foreign-peer records until the user explicitly confirms the target PC and pending count in **Devices**.
- **Scheduled Android Fault ACK Timeout Retry (A.2)**: Added `FaultSyncCoordinator` and bounded scheduled retry timers (up to 3 attempts per incident per session, 20 incidents per page, cancelled cleanly on disconnect/`stop()`/`release()`).
- **Windows Initial Send-Failure Retry (A.2)**: Fixed Windows BLE fault sync loop to arm retry ticks even when the very first `CONTROL` write fails.
- **Public Repository & CI Preparation**: Added `CHANGELOG.md`, `CONTRIBUTING.md`, `SECURITY.md`, `docs/faq.md`, `docs/android-signing-guide.md`, GitHub issue/PR templates, and Android/Windows GitHub Actions CI workflows (local only, `PENDING_REMOTE_CI`).

## [1.0.0-rc.1] — 2026-12-18 (Release Candidate 1)

### Added & Hardened
- **Cold-Start Barrier & Atomic `QUEUE_ONLY` (R1)**: Added Room hydration barrier before first scan routing, single-transaction Room persistence for fault + `QUEUE_ONLY` state (DB v4 `MIGRATION_3_4`), strict `AUTO` precedence preventing silent fallback to HID or clipboard during BLE faults, normalized `stop()`, and explicit user exit from fault wait.
- **Strict Peer Isolation (R2)**: Scoped fault synchronization and Fault ACKs to authenticated OS Bluetooth peer addresses on both Android and Windows; froze foreign-peer pending outbox with explicit user migration confirmation.
- **Paginated Fault Sync & Recovery UI (R3)**: Implemented 20-item paginated fault sync, evidence validation for peer-claimed `MIC_FAILURE`, `incident_id` deduplication for MIC counters, accurate `ConnectionTimeout / Observed` classification on `HELLO_ACK` timeout, and recovery banners displaying last fault cause/source.
- **Unified Versioning & Licensing**: Aligned Android (`versionCode=5`) and Desktop versions and completed third-party license disclosures.

## [Stage 2.0.0 – 2.0.2] — 2026-12-17
- Native Windows Desktop client (`Tauri 2 + Rust + React 18 + TypeScript + SQLite WAL`).
- Native WinRT `Cached-First` SBP 1.0 BLE GATT client verified on Android 14 (MIUI 14) and Android 16 (HyperOS 3 RPA).
- Safe first-run defaults (`Preview & Confirm`, `input_enabled = false`), global pause (`Ctrl+Alt+P`), atomic `SendInput(KEYEVENTF_UNICODE)`, optional lossless clipboard paste, and 12-code BLE fault model with dual-side non-modal UI.

## [Stage 1.0 – 1.2] — 2026-12-16
- Official Android Jetpack Compose app (`io.phonescanner.app`) integrating CameraX + ML Kit bundled scanner, 3 trigger modes (Hold-to-Scan, Tap-to-Scan, Continuous), configurable Auto-Enter (Off / Smart / Always), Bluetooth HID Keyboard, Encrypted BLE GATT SBP 1.0 Peripheral, Room scan history, CSV formula-safe export, and ZH/EN localization.
