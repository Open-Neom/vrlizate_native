## 1.0.0

- Extracted official native Android (Kotlin) and iOS (Swift) plugin bridges for VRlizate SDK:
  - **Android:** ARCore 1.56 6DoF spatial tracking (`VrSpatialTrackingPlugin`), MediaPipe 21-pt hand & ML Kit pose/barcode vision (`VrVisionInferencePlugin`), dual-hand split Bluetooth controllers including LinYuvo KS31/KS42/KS52/KS53 and VR-PARK (`VrHardwareControllerPlugin`, `VrSplitControllerMatcher`), device capabilities (`VrDeviceCapabilitiesPlugin`), experimental ultrasonic sonar (`VrUltrasonicSonarPlugin`), Android SAF zero-copy `fd:` descriptor bridge (`VrSafDescriptorPlugin`), system settings and share intent channels.
  - **iOS:** Apple Vision hand/body/barcode inference (`VrVisionInferencePlugin`), independent CoreMotion 60–120 Hz corrected head gyroscope (`VrHeadMotionPlugin`), and notification settings channel.
  - **Dart API:** `VrNativeChannels`, `VrNativeSystemSettings`, `VrNativeSafChannel`, `VrNativeShareIntentChannel`, and `VrNativePluginCatalog`.
