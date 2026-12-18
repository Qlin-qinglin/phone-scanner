# Security Policy

## Supported Versions

| Version | Supported | Notes |
|---|---|---|
| `1.0.0-rc.2` (current RC) | Yes | Active release candidate for Android (API 28+) and Windows 10/11 (x64) |
| `< 1.0.0-rc.2` | No | Pre-release development builds |

## Security Architecture Summary

- **Zero Network Permissions**: The Android application requests no `INTERNET` permission and performs zero cloud sync or telemetry.
- **OS BLE Link Encryption + Allowlist**: BLE GATT data transport requires OS-level Bluetooth LE pairing/encryption plus explicit per-device allowlist authorization on Android. Plaintext downgrade is prohibited.
- **Safe Desktop Input Defaults**: Windows Desktop defaults to `Preview & Confirm` (native topmost dialog defaulting to **No**) with automatic typing disabled (`input_enabled = false`) until explicitly opted in by the user.
- **Local-Only Storage**: Android Room (`phone_scanner_history.db`, `allowBackup=false`) and Windows SQLite (WAL) store scan history locally only. CSV exports neutralize spreadsheet formula prefixes (`=`, `+`, `-`, `@`).

## Reporting a Vulnerability

Please **do not** open a public GitHub Issue for sensitive security vulnerabilities (such as BLE authorization bypass, keystroke injection bypass, or local privilege escalation).

Instead, use the repository's **GitHub Security Advisories** ("Report a vulnerability" in the Security tab) once the public repository is live, or contact the repository maintainer privately through the project's official maintainer channel.

When reporting, please include:
- Affected component (Android App / Windows Desktop / SBP 1.0 Protocol) and version
- Reproduction steps and expected vs. actual behavior
- Sanitized logs only (strip personal MAC addresses, serials, and raw scan contents)
