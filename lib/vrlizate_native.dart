/// Native Android (Kotlin) and iOS (Swift) hardware bridge plugin for the
/// **VRlizate SDK**.
///
/// Bundles the native channel implementations consumed automatically by
/// `vrlizate_tracking`, `vrlizate_joystick`, `vrlizate_ble`, and `vrlizate`:
/// - ARCore 1.56 6DoF spatial tracking, depth & passthrough (Android)
/// - MediaPipe 21-pt hand + ML Kit pose/QR inference (Android) & Apple Vision (iOS)
/// - Dual-hand split Bluetooth controllers (LinYuvo KS31/KS42/KS52/KS53, Joy-Con,
///   PS4/PS5, Xbox, VR-PARK) with 6-axis gyro (Android)
/// - Independent 60–120 Hz CoreMotion corrected head gyroscope (iOS)
/// - Device capabilities, experimental ultrasonic sonar, SAF zero-copy `fd:`
///   descriptors, system settings, and incoming share intents.
library;

export 'src/vr_native_channels.dart';
export 'src/vr_native_saf_channel.dart';
export 'src/vr_native_share_intent_channel.dart';
export 'src/vr_native_system_settings.dart';
