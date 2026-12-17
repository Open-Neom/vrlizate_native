/// Canonical `MethodChannel` and `EventChannel` identifiers exposed by
/// `vrlizate_native` on Android and iOS.
abstract final class VrNativeChannels {
  /// ARCore 6DoF SLAM, plane detection, depth grid and passthrough (Android).
  static const String spatialTracking = 'vrlizate/spatial_tracking';
  static const String spatialTrackingPoses = 'vrlizate/spatial_tracking/poses';

  /// 21-point hand, body pose and QR inference (Android MediaPipe/ML Kit, iOS Vision).
  static const String visionInference = 'vrlizate/vision_inference';

  /// Physical Bluetooth/USB gamepads, LinYuvo KS31–53, Joy-Con & VR-PARK (Android).
  static const String hardwareController = 'vrlizate/hardware_controller';
  static const String hardwareControllerEvents =
      'vrlizate/hardware_controller/events';

  /// Independent 60–120 Hz CoreMotion corrected head gyroscope (iOS).
  static const String headMotion = 'vrlizate/head_motion';
  static const String headMotionGyroscope = 'vrlizate/head_motion/gyroscope';

  /// Refresh rate, Wi-Fi 5 GHz band, thermal status and hardware hints (Android).
  static const String deviceCapabilities = 'vrlizate/device_capabilities';

  /// Experimental acoustic chirp self-echo probe (Android).
  static const String ultrasonicSonar = 'vrlizate/ultrasonic_sonar';

  /// Zero-copy Android Storage Access Framework (`content://` -> `fd:`) lease bridge.
  static const String safDescriptor = 'vrlizate/saf_fd';

  /// Open OS Wi-Fi, Bluetooth or notification settings screens.
  static const String systemSettings = 'vrlizate/system_settings';

  /// Receive Android `ACTION_SEND` text shares (e.g. YouTube 360° links).
  static const String shareIntent = 'vrlizate/share_intent';

  /// Verified split dual-hand controller profile IDs recognized natively.
  static const List<String> verifiedSplitControllerProfiles = <String>[
    'linyuvo_ks31',
    'linyuvo_ks42',
    'linyuvo_ks52',
    'linyuvo_ks53',
  ];
}
