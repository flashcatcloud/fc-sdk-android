# Datadog Session Replay Extension Support for Material UI Components

See the dedicated [Datadog Android Session Replay documentation][1] to learn how to add this extension when configuring Session Replay feature for your application.

[1]: https://docs.datadoghq.com/real_user_monitoring/session_replay/mobile/setup_and_configuration/?tab=android

## Material components in Flashcat Session Replay

Add `cloud.flashcat:dd-sdk-android-session-replay-material` at the same version as
the Session Replay SDK. Register the extension on your `SessionReplayConfiguration.Builder`
with `.addExtensionSupport(MaterialExtensionSupport())`. This optional module includes
a button mapper and keeps the Material dependency out of apps that do not use it.

Session Replay renders standard `MaterialButton` backgrounds as shapes. It captures
the current tint, uniform rounded corners, stroke and insets on all four sides.
This covers filled, outlined and text buttons, including subclasses that retain
the standard Material background. Card fills also follow the current drawable state.
Existing text and image privacy settings still apply. The extension does not capture
additional photos or icons.

Custom backgrounds, other shapes and unsupported tint modes use the default
capture path and may look different in replay. This extension does not add support
for custom Canvas drawing, SurfaceView, games or arbitrary images. For Compose UI,
use the separate Compose extension.
