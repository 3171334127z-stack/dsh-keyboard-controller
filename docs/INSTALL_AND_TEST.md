# 安装、配置与真机验证说明

## 一、交付物清单

- **DSH 插件源码**：`plugin/`
- **DSH 插件离线包**：`dist/dsh-keyboard-controller-1.0.1.tgz`（`npm pack` 产物，零运行时依赖；默认 `defaultSpeed: "DEVICE"` 跟随手机端滑块）
- **Android 伴随服务源码**：`android/`
- **Android 安装包**：`dist/dsh-keyboard-controller-debug.apk`（`minSdk 26` / Android 8.0+，`targetSdk 35`，`v1.0.1` / `versionCode 2`，修复 Android 15 顶部状态栏遮挡并支持 `NORMAL`/`NATURAL` 独立滑块）
- **配置与调用示例**：`config/cordis.patch.example.yml`、`examples/tool-calls.json`、`examples/dsh-sdk-demo.mjs`

## 二、安装 Android 伴随服务 APK

1. 将 `dist/dsh-keyboard-controller-debug.apk` 传输到手机并安装（允许安装来源）。
   - 该应用**不是输入法**，不会要求你在系统键盘设置中更换 Gboard / 搜狗 / 百度 / 微信输入法等默认输入法。
   - 若从 `v1.0.0` 覆盖升级，升级后 Android 系统会自动关闭无障碍服务，请回系统设置重新开启一次。
2. 打开 **DSH Keyboard Controller** 应用：
   - 点击 **无障碍设置**，找到并启用 **DSH Keyboard Controller** 无障碍服务。
   - 返回应用，确认状态显示「无障碍服务：已开启」以及当前默认输入法名称（未更换）。
   - Android 13+ 系统建议同时允许通知权限，以便在通知栏实时查看输入进度并一键暂停/恢复/停止。
3. 在「本地桥接与认证」卡片中：
   - 保持默认端口 `18765` 与关闭局域网模式（仅监听 `127.0.0.1`；如果 DSH 运行在另一台设备上才需手动开启局域网模式）。
   - 点击 **启动桥接**。
   - 点击 **复制令牌**（256-bit 随机 Bearer Token）。

## 三、安装 DSH 插件

### 方式 A：从离线 tarball 安装（推荐，适用于 DSHA / DSH-Android / Termux / 桌面 DSH）

```sh
dsh plugin --profile <你的profile名称> add ./dist/dsh-keyboard-controller-1.0.1.tgz
```

### 方式 B：从本地插件源码目录安装

```sh
dsh plugin --profile <你的profile名称> add ./plugin
```

> 在手机端 DSHA / DSH-Android 中，也可直接通过内置「插件管理 → 本地导入」选择 `dsh-keyboard-controller-1.0.1.tgz`。

### 配置认证令牌

三选一（优先级从高到低）：

1. 写入环境变量（推荐）：
   ```sh
   export DSH_KEYBOARD_TOKEN="<在手机 App 中复制的令牌>"
   ```
2. 写入默认令牌文件：
   ```sh
   mkdir -p ~/.dsh
   printf '%s' "<在手机 App 中复制的令牌>" > ~/.dsh/keyboard-controller-token
   chmod 600 ~/.dsh/keyboard-controller-token
   ```
3. 在 `$DSH_HOME/profiles/<profile>/cordis.patch.yml` 中配置 `tokenFile` 或参数覆盖（参考 `config/cordis.patch.example.yml`）。

### 验证插件已挂载

```sh
dsh --profile <你的profile名称> --dump-config | grep keyboard-controller
```

然后向 DSH Agent 发送：

> 调用 `keyboard_status` 检查手机键盘控制状态。

## 四、真实手机验证清单

> 说明：自动化构建环境为远程 Linux 虚拟机，未直连实体 Android 手机；`v1.0.0` 已由用户真机反馈通过 `INPUT_CONNECTION` 通道完成 `174/174 (100%)` 输入。`v1.0.1` 的顶部状态栏边距适配与 `NORMAL`/`NATURAL` 手机端滑块联动建议在升级后按以下清单复测：

1. **输入法未更换验证**：打开 Gboard / 搜狗 / 微信输入法等日常键盘，调用 `keyboard_status()` 确认 `activeIme.replacedByController === false` 且名称与当前输入法一致。
2. **内置测试区（App 首页底部）**：
   - 单行框：调用 `keyboard_type({ text: "你好，DSH 2026！abc 123", speed: "NORMAL" })`，确认中文、英文、数字、标点均正确出现且未覆盖原有文本。
   - 多行框：`FAST`、`NORMAL`、`NATURAL`（自定义 `charDelayMs`、`punctuationPauseMs`、`newlinePauseMs`）各测一次，确认换行与标点停顿生效。
   - 搜索框：调用 `keyboard_enter({ mode: "action", action: "search" })`，确认弹出“已触发 IME 搜索动作”提示。
   - 密码框：点击密码测试框后调用 `keyboard_type({ text: "test" })`，确认被拦截并返回 `PASSWORD_FIELD_PROTECTED`。
3. **暂停 / 恢复 / 停止与进度反馈**：
   - 对 60+ 字符文本调用 `keyboard_type({ text: "...", speed: "NATURAL", wait: false })`。
   - 中途调用 `keyboard_status()` 观察 `percent` 与 `elapsedMs` 增长。
   - 调用 `keyboard_pause()` 或点击通知栏「暂停」，确认输入停住且不再增加。
   - 调用 `keyboard_resume()`，确认从断点继续而非从头输入。
   - 再次异步输入后调用 `keyboard_stop()`，确认状态变为 `stopped`。
4. **跨应用真实输入框兼容性**（Android 13+ 预期优先使用 `INPUT_CONNECTION`）：
   - 系统备忘录 / 短信草稿（标准 `EditText`）
   - Chrome / WebView 网页表单
   - 微信 / Telegram 聊天输入框（`ACTION_IME_ENTER` 与多行回车行为因 App 设置不同而异）
   - 如遇到第三方编辑器拒绝 `INPUT_CONNECTION` 和 `ACTION_SET_TEXT`，检查 `fallbackUsed` 与 `activeBackend: "CLIPBOARD_PASTE"`。
5. **退格与按键**：
   - 在含中文与 Emoji（如 `你好🚀世界`）的光标后调用 `keyboard_backspace({ count: 2 })`，确认按完整字符删除且不出现乱码半代理字符。
   - 调用 `keyboard_press({ key: "select_all" })` / `keyboard_press({ key: "left", repeat: 2 })` 验证可用性。

## 五、常见问题排查

| 错误码 | 含义 | 处理方式 |
| --- | --- | --- |
| `TOKEN_MISSING` | 未配置令牌 | 设置 `DSH_KEYBOARD_TOKEN` 或写入 `~/.dsh/keyboard-controller-token` |
| `AUTH_FAILED` | 令牌不匹配 | 在 App 重新复制令牌并检查是否轮换过 |
| `BRIDGE_UNREACHABLE` | 无法连接 `127.0.0.1:18765` | 打开手机 App 点击「启动桥接」，并确认端口一致 |
| `ACCESSIBILITY_OFF` | 无障碍服务未启用 | 到系统无障碍设置中启用 `DSH Keyboard Controller`（升级 APK 后系统通常会自动关闭，需重开） |
| `NO_FOCUS` / `NOT_EDITABLE` | 无可编辑焦点框 | 先在目标 App 点击输入框使光标出现 |
| `PASSWORD_FIELD_PROTECTED` | 命中密码输入框 | 正常安全拦截，请由用户手动输入密码 |
| `SELF_PROTECTED` | 焦点在本 App 配置控件 | 切换到目标 App，或点击内置测试区的非密码测试框 |
