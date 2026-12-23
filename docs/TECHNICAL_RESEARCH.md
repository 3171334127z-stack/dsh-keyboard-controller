# 技术调研报告：DSH Android 插件体系、DSAPI 与手机键盘控制方案

调研日期：2026-12-23。以下结论基于实际检查的开源仓库源码与 Android API 36/35 SDK 文档（`javap` 核对 `android.jar`）。

## 1. DSH (DeepSeek Harness) 官方插件规范

参考仓库与文档：`deepseek-ai/deepseek-harness`（`docs/user/develop/basic/tool.md`、`docs/cookbook/adding-a-tool.md`、`docs/subsystems/tools.md`、`package.json` `dsh.bundle` 规范）。

- **DSH 核心没有内置 Android 键盘输入 API**：`@deepseek-ai/deepseek-harness` 是基于 Cordis 内核的 Node.js Agent 运行时，所有工具与能力都通过插件（bundle）注册。
- **标准插件包形态**：npm ESM 包，在 `package.json` 中声明 `dsh.bundle.patch`（如 `"./cordis.patch.yml"`）与 `engines.dsh`。`cordis.patch.yml` 使用 `- insert:` 注册插件行。
- **工具注册契约**：插件导出 `name`、`inject`、`apply(ctx, config)`。通过 `ctx.tools.register(...)` 注册包含 `name`、`description`、`parameters`（JSON Schema）、必填 `output: { schema, render }`、`execute(args, exec)`、`isConcurrencySafe`、`timeoutMs`、`presentCall` 的工具定义。
- **跨版本兼容要点**：npm 上 `@deepseek-ai/dsh-tools` 的 `latest` 标签滞后（仍指向无法解析 peer 的 `0.0.1-rc.1`），而社区 Android 宿主分别运行 `dsh 0.2.1-rc.2` / `0.2.1-rc.5` / `0.2.2-rc.1`，桌面最新已到 `0.3.0-rc.4` / `0.3.0-rc.5`。因此采用**零 `@deepseek-ai/*` 运行时依赖、纯 ESM + 原生 `ToolDefinition` 对象**（与 `xiaoxin3309/dsh-phone-control` 相同的已验证方案）是跨版本兼容最佳选择，也避免了 `pnpm` 解析 peer 失败。
- **重要细节**：`patch` 层的 `config` 是整行替换，不做深合并；`dsh-keyboard-controller` 在 `index.js` 中对未传入的字段补全默认值，并通过 `ctx.effect` 自动清理已注册工具。`skills` 服务改为可选注入（`ctx.inject(['skills'], ...)`），保证在精简 profile（不含 `skills`）中也能正常激活。

## 2. DSH Android 生态真实实现调研

| 项目 | 内核与架构 | 插件 / 手机控制方式 | 与本项目的关系 |
| --- | --- | --- | --- |
| `DSH-APP/DSHA` | Ubuntu 24.04 arm64 + proot/proroot，`dsh 0.2.2-rc.1` | 第三方插件是标准 `dsh.bundle` npm 包；内置私有 `127.0.0.1:3090` token 桥接，通过无障碍 `ACTION_SET_TEXT` 处理 Unicode，虚拟屏纯 ASCII 走 `input -d <id> text` 并含密码焦点守卫（T97）。 | 不能直接往宿主 APK 插入第三方原生代码；标准做法是安装 `dsh.bundle` 插件，连接独立伴随无障碍服务 APK 的本地鉴权 HTTP 接口。 |
| `jackwener/DSH-Android` | 内置精简 Node 引擎，`dsh 0.2.1-rc.5`，`DSH_BRIDGE_FD` | `plugin-extensions` 强制拒绝原生 Node 模块（`pnpmfile.cjs`）和 Web-only 服务（`precheck.js`）；第三方插件为纯 JS `dsh.bundle`。 | 本项目插件**零原生依赖、无 `dsh.client` Web 面板**，完全符合 `DSH-Android` 插件准入门禁。 |
| `ATRI072121/DSH-forAndroid` | 本地宿主 + Shizuku/Root，`dsh 0.2.1-rc.2` | 内置 `phone-control-index.js` 经 `127.0.0.1:8081` + `X-DSH-Token` 调用 `/exec`、`/vd`（`a11ytext`）。 | 本项目不依赖 Shizuku/Root，直接通过标准 Android 无障碍权限即可在主屏焦点输入框工作。 |
| `xiaoxin3309/dsh-phone-control` | 通用模式（桌面或手机 DSH + 伴随 APK） | 标准 `dsh.bundle` 插件 + 独立 Android `AccessibilityService` APK（`ACTION_SET_TEXT` + 自我保护）。 | 本项目采用同样的双组件架构，但聚焦键盘控制，默认仅监听本机回环 `127.0.0.1:18765`，并升级为 **API 33+ `AccessibilityInputConnection` 优先 + 多通道回退 + 速度/暂停/恢复/停止状态机**。 |

## 3. DSAPI (DirectScreenAPI) 调研

从公开仓库 `ccc007ccc/dsapi-mcp-server` 查证：
- **DSAPI (DirectScreenAPI)** 是面向 Android 屏幕捕获与触控注入的 UDS 守护进程（`dsapi*.sock`），工具集中于截图（`get_annotated_screen`）、点击/滑动/缩放手势和系统导航键（`back`/`home`/`recents`/音量）。
- 系统按键路径通常依赖 `su -c input ...`（Root），**并不面向免 Root、免 ADB、保留当前输入法的通用中文/Unicode 逐字输入**。
- 因此本项目**不依赖 DSAPI 或 Root**，避免增加用户环境负担和安全风险。

## 4. Android 文本与键盘控制 API 对比（已用 `android-36/android.jar` `javap` 核对）

| 方案 | 是否更换默认输入法 | 中文/Unicode/Emoji | 逐字追加/不覆盖原文 | 回车/退格/按键 | 权限与限制 | 本项目决策 |
| --- | --- | --- | --- | --- | --- | --- |
| **`AccessibilityService.InputMethod` (`AccessibilityInputConnection`, API 33+)** | **否**（保留 Gboard/搜狗/微信等） | **完整支持** (`commitText`) | **原生支持** | `performEditorAction`, `deleteSurroundingText`, `sendKeyEvent`, `getSurroundingText` | 只需用户开启无障碍服务（`flagInputMethodEditor`），免 Root/ADB | **第一优先通道** |
| **`AccessibilityNodeInfo.ACTION_SET_TEXT` + `ACTION_SET_SELECTION` (API 26+)** | **否** | **完整支持** | 需自行维护快照缓冲与光标（并检查 `isShowingHintText`） | 退格用编辑缓冲+重设；回车在 API 30+ 支持 `ACTION_IME_ENTER` | 兼容 Android 8.0–12 及部分不提供 IC 的控件；整框替换在极少数编辑器会有闪动 | **第二回退通道** |
| **剪贴板 + `ACTION_PASTE`** | **否** | **完整支持** | 支持（光标处粘贴） | 不适用 | Android 12+ 可能显示粘贴提示；后台剪贴板读取受限，恢复旧剪贴板仅尽力而为 | **第三可选回退通道**（仅在前两通道拒绝且用户允许时触发） |
| 独立 `InputMethodService` | **是（违反需求）** | 支持 | 支持 | 支持 | 用户必须切换默认输入法 | **明确排除** |
| 电脑 ADB `input text` | 否 | 仅 ASCII（中文不可靠） | 有限 | 支持 | 需要电脑 ADB | **明确排除** |
| `su` / Shizuku 注入 | 否 | 有限 | 有限 | 支持 | 需要 Root 或 Shizuku | 不作为默认依赖 |

## 5. 安全边界与不可绕过项

- **严禁独立输入法**：APK 清单中无 `InputMethodService`，无 `BIND_INPUT_METHOD` 权限。
- **密码框拦截**：同时检查 `AccessibilityNodeInfo.isPassword` 与 `EditorInfo.inputType` 密码变体（文本密码、可见密码、Web 密码、数字密码），输入前与每个输入分块前都重新校验；一旦命中密码框，立即失败并返回 `PASSWORD_FIELD_PROTECTED`，绝不读取或绕过。
- **自保护**：拒绝自动向本应用配置界面（如端口输入框）输入；仅显式放行内置测试区中的三个非密码框（`playground_single_line`、`playground_multiline`、`playground_search`）。
- **认证与最小暴露**：默认仅绑定 `127.0.0.1:18765`；所有 `/v1/*` 接口要求 `Authorization: Bearer <256-bit 随机令牌>` 并使用常量时间比对（`MessageDigest.isEqual`）；日志绝不记录用户输入正文。
- **系统限制透明告知**：受 Android 安全模型约束，`FLAG_SECURE` 或彻底屏蔽无障碍与 `InputConnection` 的银行/支付/游戏画面将无法输入，插件会如实返回错误码，不会尝试绕过。
