# Phone Scanner — Wireless Barcode Scanner System

**Phone Scanner** is an open-source, free, local-first, zero-cloud wireless barcode scanner system that turns an Android phone into a low-latency, programmable wireless scanner paired with a native Windows desktop receiver.

- **License**: [Apache License 2.0](./LICENSE) (Third-party licenses & notices in [LICENSE-THIRD-PARTY.md](./LICENSE-THIRD-PARTY.md))
- **中文文档**: [README.md](./README.md)
- **Supported Platforms**: **Android 9+ (API 28+)** and **Windows 10/11 (x64)**. Linux and macOS are planned for future consideration and are **not currently supported**.

---

## Key Features

1. **Three Independent Output Modes**:
   - **BLE GATT Data Mode (SBP 1.0)**: Transmits full UTF-8/Unicode (CJK, Emoji, surrogates, multi-line JSON) protected by **OS BLE Link Encryption + Allowlist Authorization** (no separate SBP application-layer E2EE), with atomic SQLite persistence before ACK and ordered offline replay.
   - **Bluetooth HID Keyboard Mode**: Zero-desktop-client standard Bluetooth keyboard emulation (US-ANSI ASCII, digits, common symbols, Enter, Tab).
   - **Android Clipboard Mode**: Local clipboard copy when disconnected and not in BLE fault degradation.
2. **BLE Security, Peer Isolation & Fault Closure**:
   - Mandatory OS Bluetooth LE pairing + Android allowlist + encrypted GATT characteristics; **no plaintext downgrade**.
   - 12-code BLE fault model, dual-side non-modal banners, cold-start hydration barrier, and atomic persistent `QUEUE_ONLY` (never overwrites phone clipboard or silently switches `AUTO` to HID during BLE faults).
   - Strict peer isolation for fault sync/ACKs and pending scan outboxes; foreign-peer and unassigned legacy pending items freeze until explicit user confirmation showing target PC and pending count.
3. **Safe Windows Unicode Input Engine**:
   - Safe first-run defaults: **Preview & Confirm** (native topmost dialog defaulting to **No**) and `input_enabled = false`; Auto Type requires explicit opt-in.
   - Atomic per-character `SendInput(KEYEVENTF_UNICODE)` with surrogate preservation, optional lossless Clipboard Paste (`Ctrl+V` with restore), global pause (`Ctrl+Alt+P`), and `NEEDS_REVIEW` recovery.
4. **Local-First & Privacy**:
   - Android requests **zero network permissions** (`INTERNET` absent) and uses Google ML Kit Bundled offline barcode scanning (note: ML Kit is a third-party closed-source offline SDK, not project-authored open-source code).
   - Local-only SQLite storage (`phone_scanner_history.db` with `allowBackup=false` on Android; SQLite WAL on Windows).

---

## Quick Start

1. **Install**: Install the Android APK (for public release, sign the unsigned RC APK per [Android Signing Guide](./docs/android-signing-guide.md)); run the Windows NSIS installer or standalone EXE.
2. **Start BLE Advertising**: On Android, open **Devices → Start BLE Advertising**.
3. **Pair & Authorize**: On Windows **Devices**, click **Scan Nearby Phone Scanner → Pair Securely** and confirm the 6-digit PIN; on Android **Devices → BLE Allowlist**, tap **Authorize** next to your PC.
4. **Connect & Scan**: Click **Connect** on Windows. After SBP 1.0 handshake completes, scans arrive in **Preview & Confirm** mode by default; opt into **Auto Type** under **Input Settings** when ready.

---

## Hardware Compatibility & Known Limitations

| Category | Device / Adapter | Status | Notes |
|---|---|---|---|
| **Android** | Xiaomi 13 (Android 14 / MIUI 14), Xiaomi 15 (Android 16 / HyperOS 3 RPA) | **Verified Live** | CameraX scanning, encrypted BLE GATT (MTU 517), HID |
| **Windows BT** | Intel AX201 (`USB\VID_8087&PID_0026`) | **Verified Live** | Stable encrypted BLE, 0 CRC errors / 0 MIC failures |
| **Windows BT** | Intel AX200 / AX210 series | **Recommended (Pending Verification)** | Same driver family; not individually hardware-tested |
| **Windows BT** | Actions USB Dongle (`USB\VID_10D7&PID_B012`) | **Not Recommended (MIC Fault Correlated)** | Strongly correlated with encrypted BLE `HCI 0x3D` disconnects |

### Known Limitations
- **Windows HCI `0x3D` Boundary**: Unprivileged WinRT BLE APIs do not expose raw HCI disconnect reason codes. Windows Desktop never fabricates `HCI 0x3D` and reports unconfirmed drops as `UNKNOWN_DISCONNECT (OBSERVED)`.
- **Windows UIPI**: Non-elevated Desktop cannot inject keystrokes into elevated (Administrator) windows; a UIPI warning is displayed.
- **Debug vs Release APK Signing**: Release-signed APKs cannot install directly over Debug-signed APKs; export CSV first before switching.
- **Unsupported Platforms**: Linux and macOS are not yet implemented.

---

## Build from Source

### Windows Desktop (`desktop/`)
Prerequisites: Rust (`stable`), Node.js 20+, WebView2.
```powershell
cd desktop
npm ci
npm run typecheck
npm run build
cd src-tauri
cargo test --locked
cd ..
npx tauri build --bundles nsis
```

### Android App (`android/`)
Prerequisites: JDK 17 or 21, Android SDK (`compileSdk 34`).
```powershell
cd android
.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease
```

---

## Documentation

- [Android User Guide](./docs/android-guide.md) · [Windows Desktop Guide](./docs/stage2-desktop-guide.md)
- [BLE Fault Handling, Compatibility & Diagnostics](./docs/ble-fault-and-compatibility.md)
- [SBP 1.0 Specification](./protocol/sbp-1.0-spec.md) · [JSON Schema](./protocol/sbp-schema.json)
- [FAQ](./docs/faq.md) · [Android Release Signing Guide](./docs/android-signing-guide.md)
- [CHANGELOG](./CHANGELOG.md) · [CONTRIBUTING](./CONTRIBUTING.md) · [SECURITY](./SECURITY.md)
