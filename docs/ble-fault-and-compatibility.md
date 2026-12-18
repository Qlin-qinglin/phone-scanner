# BLE Fault Handling, Hardware Compatibility & Diagnostics Guide
# BLE 故障处理、硬件兼容性与诊断手册

---

## 1. HID 模式 vs BLE 数据模式对比 / HID vs BLE Data Mode

| 维度 | Bluetooth HID Keyboard | Bluetooth LE GATT (SBP 1.0) |
|---|---|---|
| 是否需要 Windows 桌面客户端 | 不需要（系统原生蓝牙键盘） | 需要 `Phone Scanner Desktop` |
| 支持字符集 | US-ANSI ASCII、数字、常见符号、Enter/Tab | **完整 UTF-8 / Unicode**（中/日/韩、Emoji、生僻字、多行 JSON） |
| 传输可靠性 | 无应用层 ACK（按键提交 ≠ 目标应用已录入） | **IEEE CRC-32 + SQLite 落盘后持久化 ACK + 断线重连有序补发** |
| 链路加密与授权 | 系统经典蓝牙配对 | 系统 LE 加密配对 + Android 白名单授权 + GATT 加密权限（禁止明文降级） |
| 适用场景 | 临时在无客户端电脑上扫纯英文/数字码 | 生产环境、高精度长文本、Unicode、批量扫码与历史审计 |

---

## 2. 硬件与系统兼容性矩阵 / Hardware Compatibility Matrix

### 2.1 Windows 蓝牙适配器实测与兼容性矩阵
| 蓝牙适配器 | 硬件 ID | 加密 BLE (SBP 1.0) | 状态与说明 |
|---|---|---|---|
| **Intel AX201（实测通过）** | `USB\VID_8087&PID_0026` | **PASS（实测通过：MTU 517，0 CRC 错误，0 MIC Failure）** | 已在 Windows 11 Build 26300 上实机验证稳定支持 LE Secure Connections 加密 GATT |
| **Intel AX200 / AX210 系列** | Intel Wireless Bluetooth | **推荐（待验证 / Pending Live Verification）** | 同系驱动架构推荐，但本次未在实机上单独测试 |
| **Actions USB 蓝牙棒** | `USB\VID_10D7&PID_B012` | **不推荐（与 MIC 故障强相关）** | 实测对照中与加密 BLE 链路 `HCI 0x3D (MIC Failure)` 断连强相关（对照试验不能单独证明其为唯一固件根因，但强烈不建议用于生产加密 BLE 传输） |

### 2.2 Android 手机实测结果
| 设备 | 系统版本 | 蓝牙地址类型 | 实测结论 |
|---|---|---|---|
| **Xiaomi 13** | Android 14 / MIUI 14 (`V14.0.5.0.UMCCNXM`) | Public MAC | **PASS**（BLE 加密 + HID + CameraX 10 分钟温控全通过） |
| **Xiaomi 15 (`2410DPN6CC`)** | Android 16 / HyperOS 3 (`OS3.0.3.0.WOBCNXM`) | Random / RPA | **PASS**（原生 WinRT `Cached-First` 服务发现 + MTU 517 + 加密 SBP 1.0） |

---

## 3. 统一 12 类 BLE 故障模型与平台边界 / 12-Code Fault Model & OS Boundaries

双端（Windows Rust 与 Android Kotlin）共享统一故障枚举：
- `MIC_FAILURE`
- `AUTHENTICATION_FAILURE`
- `ENCRYPTION_FAILURE`
- `REMOTE_DISCONNECT`
- `CONNECTION_TIMEOUT`
- `ADAPTER_UNAVAILABLE`
- `SERVICE_DISCOVERY_FAILURE`
- `GATT_ERROR`
- `UNKNOWN_DISCONNECT`
- `USER_DISCONNECT`
- `PROTOCOL_REJECTED`
- `AUTHORIZATION_DENIED`

每条故障记录均包含确认等级 `confirmation_level`：`CONFIRMED` / `OBSERVED` / `INFERRED`。

### Windows 平台 HCI `0x3D` 边界说明（诚实声明）
- Windows 非管理员态 WinRT API (`BluetoothLEDevice::ConnectionStatusChanged`) 仅返回 `Connected` / `Disconnected`，**不向用户态应用暴露底层 HCI 断连错误码（如 `0x3D`）**。
- Windows 内核态 ETW (`BTHUSB` / `BTHPORT`) 抓包需要管理员权限，与本软件最小权限安全模型冲突。
- 因此，**Windows 桌面端绝不伪造 `HCI 0x3D`，也不会仅凭普通断连推断 `MIC_FAILURE`**；无法确认底层原因的断连会如实记录为 `UNKNOWN_DISCONNECT (OBSERVED)`。当 Android 端 `BluetoothGattServerCallback` 明确上报 `status == 0x3D` (61) 时，双方在恢复加密连接后通过带应用层 ACK 的 `STATUS` 消息同步该 `CONFIRMED` 故障记录。

---

## 4. 故障恢复流程与本地数据路径 / Recovery & Data Locations

1. **故障期间**：
   - Android 保持持久化 `QUEUE_ONLY`（仅写入 Room + Outbox，绝不自动覆盖手机剪贴板）。
   - Windows 桌面端自动按指数退避（1s → 2s → 5s → 10s → 30s → 60s + 随机抖动）尝试安全重连，不删除配对记录，不降级明文。
2. **恢复后**：
   - 建立新的加密 BLE 连接并完成 `HELLO` / `HELLO_ACK`。
   - 双方通过 `STATUS` + `fault_ack_incident_id` 双向幂等同步未确认故障事件。
   - Android 按原始 `sequence` 顺序补发未 ACK 的扫描记录，Windows SQLite 事务提交后返回 `ACK`（相同 `event_id` 幂等去重，绝不重复自动输入）。
3. **本地数据存储路径**：
   - **Windows Desktop SQLite**：`%LOCALAPPDATA%\io.phonescanner.desktop\phone_scanner_desktop.db`（WAL 模式）
   - **Android Room 数据库**：应用私有存储 `phone_scanner_history.db`（`allowBackup=false`，防止云备份泄露扫描内容）
4. **脱敏诊断导出**：
   - 在 Windows 桌面端「系统诊断」页点击「导出脱敏诊断日志 (JSON)」，系统会自动剥离原始扫描文本、完整 MAC 地址、本机路径与前台窗口标题，并将 JSON 复制到剪贴板同时在界面内展开预览。
