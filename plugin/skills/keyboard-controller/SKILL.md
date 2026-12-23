---
name: keyboard-controller
description: 控制 Android 当前正在使用的手机键盘向焦点输入框输入文字、按键、回车、退格、暂停/恢复/停止和查看进度。不更换默认输入法，不使用电脑 ADB，不绕过密码框安全限制。
---

# DSH Keyboard Controller

本技能用于指导 DSH Agent 安全、可靠地调用 `keyboard_*` 工具控制 Android 当前焦点输入框。

## 可用工具

- `keyboard_status()`: 先检查伴随服务连接、无障碍权限、当前输入通道（`INPUT_CONNECTION` / `SET_TEXT` / `CLIPBOARD_PASTE`）、默认输入法及任务进度。
- `keyboard_type(text, speed, ...)`: 输入中文、英文、数字、标点和 Emoji。
  - `FAST`: 快速连续分块输入，适合长文本。
  - `NORMAL`: 普通稳定逐字输入。
  - `NATURAL`: 带可配置字符间隔、随机抖动、标点停顿和换行停顿的自然节奏。
  - 也可传自定义速度对象 `{ mode, charDelayMs, jitterMs, punctuationPauseMs, newlinePauseMs, chunkSize, chunkDelayMs }`。
- `keyboard_press(key, repeat?, meta?)`: 发送按键或编辑快捷键（`enter`, `backspace`, `delete`, `space`, `tab`, `escape`, `up`, `down`, `left`, `right`, `home`, `end`, `select_all`, `copy`, `paste`, `cut`, `back`）。
- `keyboard_enter(mode?, action?)`: 按下回车或 IME 动作键（`send`, `search`, `go`, `done`, `next`, `previous`）。
- `keyboard_backspace(count?, speed?)`: 退格删除指定数量的 Unicode 字符。
- `keyboard_pause()` / `keyboard_resume()` / `keyboard_stop()`: 暂停、恢复、停止当前输入或退格任务。

## 操作纪律

1. 首次输入或出现失败时，先调用 `keyboard_status()` 确认 `accessibilityEnabled` 与 `focusedEditable`。
2. 遇到 `PASSWORD_FIELD_PROTECTED` 时立即停止并提示用户手动输入密码，绝不尝试绕过安全限制。
3. 遇到 `BRIDGE_UNREACHABLE`、`TOKEN_MISSING` 或 `ACCESSIBILITY_OFF` 时，直接告诉用户需要在手机伴随 App 中启动服务、配置令牌或开启无障碍权限。
4. 如需支持用户中途暂停或取消，长文本可传 `wait: false` 后按需轮询 `keyboard_status()`。
