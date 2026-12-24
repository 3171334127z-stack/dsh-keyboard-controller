# DSH Keyboard Controller

供 **DSH (DeepSeek Harness) Agent** 调用的 Android 手机键盘控制插件。

- **不是独立输入法**（不含 `InputMethodService`，不要求更换用户当前默认输入法）
- **不是聊天应用，也不是独立 AI Agent**
- **不依赖电脑 ADB、不依赖云端 API、不依赖外部大模型、不绕过应用安全限制**

## 架构总览

```text
DSH Agent (DSHA / DSH-Android / DSH-forAndroid / Termux / Desktop)
   │  dsh.bundle (plugin/) — 零运行时依赖，注册 8 个工具
   ▼  HTTP/1.1 Loopback (127.0.0.1:18765) + Bearer Token (256-bit)
DSH Keyboard Controller Companion APK (android/)
   │  BridgeForegroundService + TypingExecutor (暂停/恢复/停止/进度状态机)
   ▼  KeyboardAccessibilityService (保留用户当前输入法)
   ├─ 优先 (API 33+): AccessibilityInputConnection (commitText / deleteSurroundingText / performEditorAction / sendKeyEvent)
   ├─ 回退 (API 26+): AccessibilityNodeInfo.ACTION_SET_TEXT + ACTION_SET_SELECTION + ACTION_IME_ENTER
   └─ 可选回退:       Clipboard + ACTION_PASTE (尽力恢复原剪贴板)
```

## 8 个插件工具

| 工具 | 参数 | 说明 |
| --- | --- | --- |
| `keyboard_type` | `text`, `speed`, `method?`, `replace?`, `wait?`, `returnOnPause?`, `charDelayMs?`, `jitterMs?`, `punctuationPauseMs?`, `newlinePauseMs?`, `chunkSize?`, `chunkDelayMs?` | 输入中英文、数字、标点、Emoji；支持 `FAST`/`NORMAL`/`NATURAL` 或自定义速度对象 |
| `keyboard_press` | `key`, `repeat?`, `meta?`, `method?` | 发送按键或编辑动作（`enter`, `backspace`, `delete`, `space`, `tab`, `escape`, 方向键, `select_all`, `copy`, `paste`, `cut`, `back` 等） |
| `keyboard_enter` | `mode?`, `action?`, `method?` | 回车或 IME 动作（`send`, `search`, `go`, `done`, `next`, `previous`） |
| `keyboard_backspace` | `count?`, `speed?`, `wait?` | Unicode 字符安全退格删除（支持中文与 Emoji 代理对） |
| `keyboard_pause` | 无 | 在安全边界暂停输入/退格任务 |
| `keyboard_resume` | `wait?`, `returnOnPause?` | 从断点恢复任务 |
| `keyboard_stop` | 无 | 立即停止当前任务 |
| `keyboard_status` | 无 | 查询连接状态、无障碍权限、当前默认输入法（未更换）、焦点元信息（绝不泄露密码）及输入进度 |

## 输入速度模式（v1.0.1 起默认跟随手机端设置）

- **DEVICE（默认）**：不覆盖速度参数，直接使用手机 App 当前选中的模式与滑块设置（`NORMAL` 与 `NATURAL` 均独立可调，支持 `0~500 ms/字`）。
- **FAST**：快速连续分块输入（默认每块 24 个字符单元，间隔 12 ms）。
- **NORMAL**：普通稳定逐字输入（默认 45 ms/字，标点停顿 120 ms，换行停顿 180 ms）。
- **NATURAL**：可配置逐字输入节奏（默认 90 ms/字，抖动 ±25 ms，标点停顿 260 ms，换行停顿 340 ms）。

## 目录结构

```text
dsh-keyboard-controller/
├── plugin/           # DSH 标准 bundle 插件源码（零第三方依赖）
├── android/          # Android 伴随无障碍服务源码（Kotlin + Gradle）
├── config/           # DSH cordis.patch 配置示例
├── examples/         # 工具调用 JSON 示例与本地 SDK 演示脚本
├── tests/plugin/     # Node.js 插件单元与回环集成测试
├── docs/             # 技术调研报告与安装/真机验证指南
└── dist/             # 构建产物（.tgz 与 .apk）
```

## 快速链接

- [技术调研报告](docs/TECHNICAL_RESEARCH.md)
- [安装、配置与真机验证说明](docs/INSTALL_AND_TEST.md)
- [配置示例](config/cordis.patch.example.yml)
- [工具调用示例](examples/tool-calls.json)
