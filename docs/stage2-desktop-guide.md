# Phone Scanner Desktop — Stage 2.0 使用与构建指南

- **版本**：`0.1.0-stage2.0`
- **支持平台**：Windows 10 / Windows 11 (x64)
- **技术栈**：Tauri 2 + Rust + React + TypeScript + SQLite (WAL) + WinRT BLE + Win32 SendInput
- **配套 Android 版本**：Phone Scanner `v1.0.3-stage1.2` (`io.phonescanner.app`)

---

## 1. 安装与卸载

1. 运行 `Phone Scanner Desktop_0.1.0-stage2.0_x64-setup.exe`（NSIS 安装包，支持简体中文与 English 向导），按提示完成安装。
2. 卸载时可通过 Windows「设置 → 应用 → 已安装的应用」正常卸载；**卸载程序默认保留用户应用数据目录中的本地 SQLite 扫描历史数据库**（`%APPDATA%\io.phonescanner.desktop\phone_scanner_desktop.db`），不会未经确认删除历史数据。

---

## 2. 源码构建方法

```powershell
# 1. 构建前端并打包 Windows NSIS 安装包
cd desktop
npm install
npm run typecheck
npx tauri build --bundles nsis

# 2. 运行 Rust 后端单元测试
cd src-tauri
cargo test
```

> 原有 CLI 回归测试客户端保留在 `ble-poc/windows-ble-client/`，可独立通过 `cargo build --release` 构建用于协议回归测试。

---

## 3. 蓝牙配对与连接说明

1. 在 Android 手机打开 **Phone Scanner → 设备 → 开启 BLE 广播**。
2. 打开 **Phone Scanner Desktop → 设备管理**，点击 **「搜索附近 Phone Scanner」**。
3. 点击对应手机右侧的 **「安全配对」**：
   - 桌面端会弹出 **6 位配对 PIN 码确认框**；
   - 请核对与手机屏幕上的 6 位 PIN 码一致，先在手机点击「配对」，再在桌面端点击 **「确认配对」**。
4. 在 Android 手机 **Phone Scanner → 设备 → 已授权 BLE 数据接收电脑（白名单）** 中点击本电脑右侧 **「授权」**。
5. 回到桌面端点击 **「连接」**，待顶部状态栏显示 **「BLE 已连接」+「SBP 握手完成」** 即可接收扫描数据。

---

## 4. Unicode 输入与安全保护

- **默认安全模式（Task H 统一标准）**：首次启动默认处于 **「预览后确认 (Preview & Confirm)」** 模式且 **`允许自动向活动窗口输入 = 关闭`**。收到条码后先安全写入 SQLite 并向手机回发 ACK，同时在当前工作窗口上方弹出 Windows 原生置顶确认框（默认焦点在「否」以防误按回车），点击「是」后自动还原原窗口焦点并立即输入。
- **启用自动输入**：在 **「输入设置」** 切换为 **「自动输入当前窗口 (Auto Type)」** 并勾选 **「允许自动向活动窗口输入」** 后，扫描结果将通过统一 FIFO 队列自动注入当前活动窗口。
- **一键暂停与全局快捷键**：随时点击顶部 **「暂停输入」** 按钮或按全局快捷键 **`Ctrl+Alt+P`**（基于 Win32 `RegisterHotKey`，不使用键盘钩子）真正暂停队列并安全中断长文本输入（已中断任务标记为 `NEEDS_REVIEW`）。
- **逐字符精准注入与可选极速粘贴**：默认采用严格逐字符原子 `SendInput(KEYEVENTF_UNICODE)`（`batch_size = 2`，默认字符间隔 `12ms` + 冒号 `:` 后 `18ms` 缓冲 + 换行 Flush Barrier `20ms`），保证 UTF-16 代理对（Emoji / 生僻汉字）原子不拆散、防 WinUI 3 乱序；针对 100+ 字符长 JSON 料盘码高频连扫，可在「输入设置」按需勾选 **极速剪贴板粘贴模式 (`Ctrl+V` + 自动还原纯文本剪贴板)**。
- **焦点切换与 UIPI 保护**：
  - 若输入过程中前台窗口切换，输入引擎立即中止并将该任务标为 `NEEDS_REVIEW`；
  - 若目标应用以管理员权限运行而本客户端为普通权限，Windows UIPI 会阻止 `SendInput`，界面会直接给出红色预警提示；
  - 程序异常崩溃重启后，所有上次处于 `DISPATCHING` 的任务自动转为 `NEEDS_REVIEW`，绝不自动重输导致重复录入。

---

## 5. 故障排查

1. **提示 `0x80650005`（需要身份验证）**：说明两端尚未完成 BLE LE 加密配对，请先在「设备管理」点击「安全配对」。
2. **提示 `MIC Failure` 或连上后立刻断开**：请检查 Windows 蓝牙适配器型号；部分旧款/廉价 USB 蓝牙适配器（如 `USB\VID_10D7&PID_B012`）在 BLE AES-CCM 加密态存在固件兼容问题，详见 `reports/stage2-ble-security-investigation.md`。
3. **提示 `SBP HELLO_ACK timed out`**：说明 Windows 已配对但尚未在 Android 手机端加入白名单，请在手机「设备 → BLE 白名单」点击「授权」。
4. **目标窗口打不出字但状态显示 `SUBMITTED`**：请检查目标窗口是否以管理员权限运行（UIPI 限制）或是否为远程桌面内的本地硬件键盘冲突。
