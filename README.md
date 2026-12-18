# Phone Scanner — 通用无线扫码终端

**Phone Scanner** 是一款开源、免费、本地优先、无云端依赖的无线扫码终端系统，将 Android 手机变成低延迟、可编程的无线扫码枪，并配套 Windows 桌面接收客户端。

- **开源协议**：[Apache License 2.0](./LICENSE)（第三方依赖与许可证清单见 [LICENSE-THIRD-PARTY.md](./LICENSE-THIRD-PARTY.md)）
- **English README**: [README.en.md](./README.en.md)
- **当前支持平台**：Android 9+（API 28+）与 Windows 10/11（x64）。Linux 与 macOS 仅为未来可能支持的平台，当前尚未支持。

---

## 核心特性

1. **三种独立输出模式**：
   - **Bluetooth LE GATT (SBP 1.0)**：基于**系统 BLE 链路加密 + 白名单授权**传输完整 UTF-8 / Unicode（中英日韩、Emoji、生僻字、多行 JSON），单事务 SQLite 落盘后返回持久化 ACK，支持断线离线排队与重连有序补发。
   - **Bluetooth HID Keyboard**：无需桌面客户端，将手机注册为标准蓝牙键盘（US-ANSI ASCII / 数字 / 常见符号 / Enter / Tab）。
   - **Android Clipboard**：未连接电脑且未处于 BLE 故障降级时，可复制到手机系统剪贴板。
2. **BLE 安全、设备隔离与故障闭环**：
   - 强制系统蓝牙 LE 配对 + Android 设备授权白名单 + GATT 加密权限，**禁止明文降级**。
   - 统一 12 类 BLE 故障模型、双端非模态结构化提示、冷启动状态屏障与原子持久化 `QUEUE_ONLY`（故障期间绝不自动覆盖手机剪贴板，AUTO 模式下不擅自转向 HID）。
   - 严格对端隔离：故障同步/ACK 与待发队列均按系统认证对端隔离，跨设备或旧版未绑定目标的积压队列自动冻结，需用户核对目标电脑与条数后手动确认迁移。
3. **安全可靠的 Windows Unicode 输入引擎**：
   - 首次启动默认使用 **「预览后确认（Preview & Confirm）」** 且关闭自动输入（`input_enabled = false`），自动输入需用户主动启用。
   - 逐字符原子 `SendInput(KEYEVENTF_UNICODE)` + 代理对保真 + 可选无损剪贴板粘贴（`Ctrl+V` 并还原剪贴板）+ 全局暂停快捷键（`Ctrl+Alt+P`）+ `NEEDS_REVIEW` 中断保护。
4. **隐私与本地优先**：
   - Android 应用无任何网络权限（无 `INTERNET`），内置 Google ML Kit Bundled 离线扫码 SDK（注：ML Kit 为 Google 闭源离线第三方 SDK，非本项目开源代码）。
   - 所有历史记录仅保存在本地 SQLite（Android `phone_scanner_history.db`，`allowBackup=false`；Windows SQLite WAL）。

---

## 快速使用流程

1. **安装**：在 Android 手机安装 APK（正式版需维护者使用正式密钥签名，见 [Android 签名指南](./docs/android-signing-guide.md)）；在 Windows 10/11 运行 NSIS 安装包或独立 EXE。
2. **开启 BLE 广播**：打开手机 Phone Scanner →「设备」→「开启 BLE 广播」。
3. **配对与授权**：在 Windows 桌面端「设备管理」点击「搜索附近 Phone Scanner」→「安全配对」核对 6 位 PIN；回到手机「设备 → BLE 白名单」点击该电脑右侧「授权」。
4. **连接与扫码**：在桌面端点击「连接」，完成加密 SBP 1.0 握手后即可扫码；首次默认弹出预览确认框，确认无误后可在「输入设置」中启用自动输入。

---

## 硬件兼容性与已知限制

| 类别 | 设备 / 适配器 | 状态 | 说明 |
|---|---|---|---|
| **Android 手机** | Xiaomi 13 (Android 14 / MIUI 14)、Xiaomi 15 (Android 16 / HyperOS 3 RPA) | **已实测通过** | 支持 CameraX 高速扫码、加密 BLE GATT (MTU 517) 与 HID |
| **Windows 蓝牙** | Intel AX201 (`USB\VID_8087&PID_0026`) | **已实测通过** | 加密 BLE 链路稳定，0 CRC 错误 / 0 MIC Failure |
| **Windows 蓝牙** | Intel AX200 / AX210 系列 | **推荐（待验证）** | 同系架构推荐，未单独实机验证 |
| **Windows 蓝牙** | Actions USB 蓝牙棒 (`USB\VID_10D7&PID_B012`) | **不推荐（与 MIC 故障强相关）** | 实测对照中与加密 BLE `HCI 0x3D` 断连强相关 |

### 已知问题与边界
- **Windows HCI `0x3D` 平台限制**：Windows 非管理员态 WinRT API 不向用户态应用暴露底层 HCI 断连码，因此 Windows 桌面端绝不伪造 `HCI 0x3D`，未确认原因的断连如实标记为 `UNKNOWN_DISCONNECT (OBSERVED)`。
- **Windows UIPI 限制**：非管理员态运行的桌面端无法向管理员权限（Elevated）窗口注入按键；界面会主动检测并给出 UIPI 警告。
- **Debug 与 Release APK 签名兼容**：旧 Debug 测试包不能直接被正式签名 Release 包覆盖安装，切换前请先在「历史」页导出 CSV。
- **不支持的平台**：Linux 与 macOS 当前尚未实现。

---

## 自行编译

### Windows Desktop (`desktop/`)
前置依赖：Rust (`stable`)、Node.js 20+、WebView2。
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

### Android 应用 (`android/`)
前置依赖：JDK 17 或 21、Android SDK (`compileSdk 34`)。
```powershell
cd android
.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease
```

---

## 文档导航

- [Android 端使用指南](./docs/android-guide.md)
- [Windows 桌面端使用指南](./docs/stage2-desktop-guide.md)
- [BLE 故障处理、硬件兼容性与诊断手册](./docs/ble-fault-and-compatibility.md)
- [SBP 1.0 通信协议规范](./protocol/sbp-1.0-spec.md) · [JSON Schema](./protocol/sbp-schema.json)
- [常见问题 FAQ](./docs/faq.md) · [Android 发布签名指南](./docs/android-signing-guide.md)
- [更新日志 CHANGELOG](./CHANGELOG.md) · [贡献指南 CONTRIBUTING](./CONTRIBUTING.md) · [安全策略 SECURITY](./SECURITY.md)
