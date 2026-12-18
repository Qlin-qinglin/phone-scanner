# Android Release Keystore Generation & Signing Guide

> **Security Notice**: Never commit `.jks` / `.keystore` files, keystore passwords, or `signing.properties` into Git, audit ZIPs, or CI logs. Keep your release keystore in an encrypted offline backup controlled solely by the maintainer.

## 1. Generate a Maintainer Release Keystore (One-Time)

```powershell
keytool -genkeypair -v `
  -keystore phone-scanner-release.jks `
  -alias phonescanner `
  -keyalg RSA -keysize 4096 -validity 10000
```

## 2. Sign the Unsigned Release RC APK Locally

Locate `apksigner` inside your Android SDK build-tools directory (e.g. `Android\Sdk\build-tools\34.0.0\apksigner.bat`):

```powershell
# Step 1: Verify zipalign (Gradle release output is already aligned; re-check if needed)
zipalign -c -v 4 PhoneScanner-1.0.0-rc.2-release-unsigned.apk

# Step 2: Sign with your private release keystore
apksigner sign `
  --ks phone-scanner-release.jks `
  --ks-key-alias phonescanner `
  --out PhoneScanner-1.0.0-rc.2-release-signed.apk `
  PhoneScanner-1.0.0-rc.2-release-unsigned.apk

# Step 3: Verify signature and record public SHA-256 certificate fingerprint
apksigner verify --verbose --print-certs PhoneScanner-1.0.0-rc.2-release-signed.apk
```

## 3. Publish Public Certificate Fingerprint Only

Record only the **public** `Signer #1 certificate SHA-256 digest` in Release Notes so users can verify APK authenticity. Never publish the `.jks` file or passwords.

## 4. Debug-to-Release Upgrade Compatibility

- Devices running a **Debug-signed** test APK cannot install a **Release-signed** APK directly over it (Android enforces matching signing certificates).
- Before switching from Debug to Release-signed APK, export scan history via **History → Export CSV**, then uninstall the Debug build and install the Release-signed build.
- Subsequent upgrades signed with the **same** release keystore (`versionCode` strictly increasing) will upgrade cleanly in-place without losing Room history or settings.
