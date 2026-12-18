# Stage 0 编译指南

## 前置依赖
- JDK 17 或 21（已安装 JDK 21）
- Android SDK（`ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk`，包含 `platforms;android-34`、`build-tools;34.0.0`、`platform-tools`）
- Rust 工具链（`stable-x86_64-pc-windows-gnu` + MinGW-w64 GCC，或 `x86_64-pc-windows-msvc`）
- 如本地使用代理（例如 `127.0.0.1:7890`），Gradle 需传入 `-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=7890 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7890`，Cargo 需设置 `HTTP_PROXY`/`HTTPS_PROXY`。

## 1. 编译三个 Android PoC APK

```powershell
# 子项目 A: Camera + 视觉框 + 智能输出路由
cd camera-poc
.\gradlew.bat testDebugUnitTest assembleDebug
# 输出: camera-poc\app\build\outputs\apk\debug\app-debug.apk

# 子项目 B: Bluetooth HID Keyboard
cd ..\hid-poc
.\gradlew.bat testDebugUnitTest assembleDebug
# 输出: hid-poc\app\build\outputs\apk\debug\app-debug.apk

# 子项目 C (Android 端): BLE GATT Server (SBP 1.0)
cd ..\ble-poc\android-ble-server
.\gradlew.bat testDebugUnitTest assembleDebug
# 输出: ble-poc\android-ble-server\app\build\outputs\apk\debug\app-debug.apk
```

## 2. 编译 Windows BLE GATT Client（子项目 C）

```powershell
cd ble-poc\windows-ble-client
cargo test
cargo build --release
# 输出: ble-poc\windows-ble-client\target\release\phone-scanner-ble-client.exe
```

## 3. 编译 Windows Unicode 输入测试程序（子项目 D）

```powershell
cd windows-unicode-poc
cargo test
cargo build --release
# 输出: windows-unicode-poc\target\release\phone-scanner-unicode-poc.exe
```
