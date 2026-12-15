# Datadog Session Replay Extension Support for Material UI Components

See the dedicated [Datadog Android Session Replay documentation][1] to learn how to add this extension when configuring Session Replay feature for your application.

[1]: https://docs.datadoghq.com/real_user_monitoring/session_replay/mobile/setup_and_configuration/?tab=android

## Flashcat Material 回放适配

接入同版本的 `cloud.flashcat:dd-sdk-android-session-replay-material`，并在
`SessionReplayConfiguration.Builder` 上注册 `.addExtensionSupport(MaterialExtensionSupport())`。
无需客户自行实现按钮 mapper。此模块为可选依赖，避免给不用 Material 的 App 引入 Material 依赖。

标准 MaterialButton 的状态颜色、等半径圆角、边框和上下 inset 使用 shape 数据还原，
包括其子类及使用标准背景的填充、描边和文字按钮。卡片颜色跟随当前状态。
文字和图片继续遵循原有隐私策略，不额外采集照片或图标。

自定义背景、非圆角矩形、特殊 tint 混合模式沿用原有采集路径，不能保证像素级还原。
自绘 Canvas、SurfaceView、游戏画面和任意图片不在此修复的支持范围内。
Compose UI 需单独接入 Compose 扩展。
