import Flutter
import UIKit

/// Official iOS FlutterPlugin entry point for `vrlizate_native`.
///
/// Automatically registers:
/// - `VrVisionInferencePlugin` (Apple Vision 21-pt hand, pose & barcode inference)
/// - `VrHeadMotionPlugin` (independent 60-120 Hz CoreMotion corrected gyroscope)
/// - `vrlizate/system_settings` (notification settings deep link)
public class VrlizateNativePlugin: NSObject, FlutterPlugin {
  private var visionInference: VrVisionInferencePlugin?
  private var headMotion: VrHeadMotionPlugin?
  private var systemSettings: FlutterMethodChannel?

  public static func register(with registrar: FlutterPluginRegistrar) {
    let instance = VrlizateNativePlugin()
    let messenger = registrar.messenger()
    instance.visionInference = VrVisionInferencePlugin(messenger: messenger)
    instance.headMotion = VrHeadMotionPlugin(messenger: messenger)
    let settings = FlutterMethodChannel(
      name: "vrlizate/system_settings",
      binaryMessenger: messenger
    )
    settings.setMethodCallHandler { call, result in
      guard call.method == "open" else {
        result(FlutterMethodNotImplemented)
        return
      }
      guard let page = call.arguments as? String, page == "notifications" else {
        result(false)
        return
      }
      let destination: String
      if #available(iOS 16.0, *) {
        destination = UIApplication.openNotificationSettingsURLString
      } else {
        destination = UIApplication.openSettingsURLString
      }
      guard let url = URL(string: destination) else {
        result(false)
        return
      }
      UIApplication.shared.open(url, options: [:]) { opened in
        result(opened)
      }
    }
    instance.systemSettings = settings
    registrar.publish(instance)
  }

  public func detachFromEngine(for registrar: FlutterPluginRegistrar) {
    systemSettings?.setMethodCallHandler(nil)
    systemSettings = nil
    visionInference?.dispose()
    visionInference = nil
    headMotion?.dispose()
    headMotion = nil
  }
}
