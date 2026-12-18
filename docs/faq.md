# Phone Scanner — 常见问题解答 / Frequently Asked Questions (FAQ)

### 1. 为什么 Windows 桌面端默认不自动打字？ / Why is Auto Type disabled by default?
为了安全防止误扫条码向错误窗口（例如终端、密码框、邮件）注入字符，首次启动默认使用 **「预览后确认（Preview & Confirm）」** 且关闭自动输入。确认配对与行为符合预期后，可在「输入设置」中主动开启「自动输入当前窗口（Auto Type）」。

### 2. BLE 数据模式和蓝牙键盘（HID）模式有什么区别？ / BLE Data Mode vs HID Mode?
- **BLE 数据模式（推荐）**：需要运行 Windows 桌面端，支持完整 UTF-8 / Unicode（中/日/韩/Emoji/多行 JSON），具备 CRC-32 校验、SQLite 持久化 ACK 及断线重连有序补发。
- **蓝牙 HID 模式**：无需安装桌面端，将手机模拟为标准蓝牙键盘，仅支持 US-ANSI ASCII / 数字 / 常见符号，且无应用层 ACK。

### 3. 为什么连接某些廉价 USB 蓝牙适配器时容易断连（MIC Failure）？
实测表明，部分低端 USB 蓝牙适配器（如 Actions `VID_10D7&PID_B012`）在加密 BLE 链路下与 `HCI 0x3D (MIC Failure)` 断连强相关。建议使用 **Intel AX201（已实测通过）** 或同系列蓝牙网卡。此外，Windows 非管理员态 WinRT API 不暴露底层 HCI 码，未确认原因的断连会如实显示为 `UNKNOWN_DISCONNECT (OBSERVED)`。

### 4. BLE 断连期间扫的码会丢失吗？会覆盖手机剪贴板吗？
**不会丢失，也不会覆盖手机剪贴板。** 意外断连时 Android 会原子进入持久化的 `QUEUE_ONLY` 状态，扫码继续写入本地 Room 数据库与待发队列（即使强杀 App 或重启手机也完整保留），待安全连接恢复并完成 `HELLO_ACK` 后按原顺序自动补发。

### 5. 换了一台电脑连接，为什么旧的待发记录被冻结了？
为了防止将归属电脑 A 的敏感条码误发到电脑 B，跨设备或旧版未绑定目标的积压队列会自动冻结。您可以在手机「设备」页核对目标电脑与待迁移数量后，手动点击「确认发送」。

### 6. 为什么正式签名 APK 不能直接覆盖安装旧的 Debug 测试包？
Android 系统要求覆盖安装必须使用相同的签名证书。如果手机上此前安装的是 Debug 测试 APK，请先在「历史」页点击 **导出 CSV** 备份数据，再卸载 Debug 包并安装正式签名包。

### 7. 支持 Linux 或 macOS 吗？
当前正式发布候选仅支持 **Android (API 28+)** 与 **Windows 10/11 (x64)**。Linux 与 macOS 已在桌面架构中预留平台抽象接口，但尚未实现，属于未来可能支持的平台。
