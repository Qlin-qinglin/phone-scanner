# Contributing to Phone Scanner

Thank you for your interest in contributing to **Phone Scanner**!

## Project Scope & Architecture

- **Android (`android/`)**: Kotlin, Jetpack Compose, CameraX, ML Kit Bundled Model (third-party offline SDK), Room (`phone_scanner_history.db`), `BluetoothHidDevice`, `BluetoothGattServer` (SBP 1.0).
- **Windows Desktop (`desktop/`)**: Tauri 2, Rust, React 18, TypeScript, SQLite (WAL), WinRT BLE GATT Client, Win32 `SendInput`.
- **Protocol (`protocol/`)**: SBP 1.0 specification and JSON Schema.
- **Platform Support**: Currently **Android (API 28+)** and **Windows 10/11 (x64)** only. Linux and macOS are planned for future consideration and are not currently supported.

## Local Build & Test

### Windows Desktop
Prerequisites: Rust (`stable`), Node.js 20+, WebView2.

```powershell
cd desktop
npm ci
npm run typecheck
npm run build
cd src-tauri
cargo test --locked
```

### Android App
Prerequisites: JDK 17 or 21, Android SDK (compileSdk 34).

```powershell
cd android
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

## Contribution Guidelines

1. **Preserve Security & Privacy Invariants**:
   - Never add `android.permission.INTERNET` or any cloud telemetry/analytics.
   - Never weaken BLE GATT encryption permissions (`PERMISSION_READ_ENCRYPTED` / `PERMISSION_WRITE_ENCRYPTED`) or allow plaintext downgrade.
   - Never commit real Bluetooth MAC addresses, ADB serials, personal device nicknames, local absolute paths, raw scan screenshots, databases, or signing keys.
2. **Protocol Compatibility**: Keep SBP 1.0 backward-compatible; update `protocol/sbp-1.0-spec.md` and `protocol/sbp-schema.json` for any optional field extensions.
3. **Tests Required**: Include unit tests for any change to routing, SBP framing, BLE fault classification/sync, SQLite storage, or Windows Unicode input.
4. **License**: All contributions are licensed under the [Apache License 2.0](./LICENSE).
