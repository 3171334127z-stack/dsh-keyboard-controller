# dsh-keyboard-controller

DSH (DeepSeek Harness) Android 手机键盘控制插件（Cordis / `dsh.bundle` 标准包）。

- 保留用户当前输入法，不更换默认输入法
- 零第三方运行时依赖，兼容 DSH 0.2.x / 0.3.x、DSHA、DSH-Android、DSH-forAndroid、Termux 与桌面 DSH
- 需配合手机端伴随无障碍服务 APK（`com.dsh.keyboardcontroller`）使用，默认仅监听 `127.0.0.1:18765`
- 提供 8 个工具：`keyboard_type`, `keyboard_press`, `keyboard_enter`, `keyboard_backspace`, `keyboard_pause`, `keyboard_resume`, `keyboard_stop`, `keyboard_status`

详见上级目录 [README.md](../README.md) 与 [INSTALL_AND_TEST.md](../docs/INSTALL_AND_TEST.md)。
