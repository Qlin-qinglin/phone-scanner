# Third-Party Dependencies & Licenses

- **Project License**: Apache License 2.0 ([LICENSE](./LICENSE))
- **Dependency & License Review Date**: `2026-12-18`
- **Vulnerability Check Note**: This release candidate was built and verified in an offline local environment (`cargo test --offline`, `gradlew --offline`); automated online CVE registry scans (`cargo audit` / `npm audit`) were **not** executed in this offline environment and should be run by the maintainer on an internet-connected CI runner prior to public release.
- **No Cloud Telemetry**: Zero analytics, crash-reporting, or cloud-sync SDKs are included.

---

## 1. Windows Desktop Production Client (`desktop/` — `1.0.0-rc.1`)

### Frontend (Node.js / TypeScript / React)
| Package | Version | Purpose | License |
|---|---|---|---|
| `@tauri-apps/api` | `^2.2.0` | Tauri 2 IPC & Event bridge | Apache-2.0 OR MIT |
| `@tauri-apps/cli` (build-time) | `^2.2.7` | Tauri 2 bundler (NSIS) | Apache-2.0 OR MIT |
| `react` / `react-dom` | `^18.3.1` | Desktop UI rendering | MIT |
| `typescript` (build-time) | `^5.6.3` | Static type checking | Apache-2.0 |
| `vite` / `@vitejs/plugin-react` (build-time) | `^6.0.7` / `^4.3.4` | Frontend bundler | MIT |

### Backend (Rust / Tauri 2 / WinRT / Win32)
| Crate | Version | Purpose | License |
|---|---|---|---|
| `tauri` / `tauri-build` | `2.x` | Native desktop shell & WebView2 host | Apache-2.0 OR MIT |
| `windows` | `0.61.3` | Native WinRT BLE GATT, CustomPairing & Win32 `SendInput` / `MessageBoxW` | MIT OR Apache-2.0 |
| `btleplug` | `0.11` | BLE peripheral advertisement scanning | MIT OR Apache-2.0 OR BSD-3-Clause |
| `rusqlite` (`bundled`) | `0.32` | Embedded SQLite 3 (WAL mode) durable storage | MIT (SQLite: Public Domain) |
| `tokio` | `1.x` | Async runtime & timers | MIT |
| `futures` | `0.3` | Async stream utilities | MIT OR Apache-2.0 |
| `serde` / `serde_json` | `1.x` | SBP 1.0 JSON codec & settings serialization | MIT OR Apache-2.0 |
| `uuid` (`v4`) | `1.x` | UUIDv4 event & incident IDs | Apache-2.0 OR MIT |
| `crc32fast` | `1.4` | IEEE 802.3 CRC-32 payload verification | MIT OR Apache-2.0 |
| `thiserror` | `2.x` | Structured error types | MIT OR Apache-2.0 |

---

## 2. Android Production App (`android/` — `io.phonescanner.app`, `1.0.0-rc.1`)

| Dependency | Version | Purpose | License / Distribution Note |
|---|---|---|---|
| `androidx.core:core-ktx` | `1.13.1` | Android KTX utilities | Apache-2.0 |
| `androidx.appcompat:appcompat` | `1.7.0` | AppCompat & per-app language support | Apache-2.0 |
| `androidx.compose:compose-bom` (`ui`, `material3`, `material-icons-extended`) | `2024.06.00` | Jetpack Compose Material 3 UI | Apache-2.0 |
| `androidx.activity:activity-compose` | `1.9.1` | Compose Activity integration | Apache-2.0 |
| `androidx.lifecycle:lifecycle-*` | `2.8.4` | MVVM ViewModel & Lifecycle | Apache-2.0 |
| `androidx.camera:camera-core` / `camera2` / `lifecycle` / `view` | `1.3.4` | CameraX preview & YUV image analysis | Apache-2.0 |
| `androidx.room:room-runtime` / `room-ktx` / `room-compiler` | `2.6.1` | Local SQLite (`phone_scanner_history.db`) | Apache-2.0 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | `1.8.1` | Coroutines & StateFlow | Apache-2.0 |
| `com.google.mlkit:barcode-scanning` | `17.3.0` | Offline barcode decoding (bundled model) | **Google ML Kit Terms of Service** — closed-source bundled offline binary SDK (NOT rebuildable from open-source; does not require Google Play Services network download at runtime) |
| `junit:junit` / `org.json:json` (test only) | `4.13.2` / `20240303` | Unit testing | EPL-1.0 / JSON License |

---

## 3. Historical Stage 0 PoC Tools (`ble-poc/`, `windows-unicode-poc/`)
- `ble-poc/windows-ble-client`: shares the same Rust crates listed in §1 (`btleplug`, `tokio`, `serde`, `uuid`, `crc32fast`, `rusqlite`).
- `windows-unicode-poc`: zero external crate dependencies; links directly to Windows system DLLs (`user32.dll`, `kernel32.dll`, `advapi32.dll`).
