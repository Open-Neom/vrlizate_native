import Flutter
import UIKit
import CoreMotion

/// An independent Core Motion session for corrected, relative angular velocity.
/// It never consumes attitude/heading or shares sensors_plus' motion manager.
/// The owning Dart tracker decides when to subscribe again after suspension.
final class VrHeadMotionPlugin: NSObject, FlutterStreamHandler {
  private struct PendingFrame {
    let generation: UInt64
    let timestampUs: Int64
    let x: Double
    let y: Double
    let z: Double
  }

  private let manager = CMMotionManager()
  private let methods: FlutterMethodChannel
  private let events: FlutterEventChannel
  private let motionQueue: OperationQueue = {
    let queue = OperationQueue()
    queue.name = "vrlizate.head_motion.corrected_gyroscope"
    queue.maxConcurrentOperationCount = 1
    queue.qualityOfService = .userInitiated
    return queue
  }()
  // Both native sources use uptime -> epoch, as sensors_plus does for gravity.
  // One fixed anchor avoids wall-clock adjustments changing integration deltas.
  private let epochAtBoot = Date().timeIntervalSince1970 - ProcessInfo.processInfo.systemUptime
  private let frameLock = NSLock()
  private var acceptedGeneration: UInt64 = 0
  private var pendingFrame: PendingFrame?
  private var deliveryScheduled = false
  private var lastTimestampUs: Int64 = 0
  // Flutter handlers, lifecycle notifications and sink delivery run on main.
  private var generation: UInt64 = 0
  private var sink: FlutterEventSink?
  private var disposed = false
  private var backgroundObserver: NSObjectProtocol?

  init(messenger: FlutterBinaryMessenger) {
    methods = FlutterMethodChannel(name: "vrlizate/head_motion", binaryMessenger: messenger)
    events = FlutterEventChannel(name: "vrlizate/head_motion/gyroscope", binaryMessenger: messenger)
    super.init()
    manager.showsDeviceMovementDisplay = false
    methods.setMethodCallHandler { [weak self] call, result in
      guard let self, !self.disposed else {
        result(false)
        return
      }
      switch call.method {
      case "isAvailable":
        result(self.isAvailable)
      default:
        result(FlutterMethodNotImplemented)
      }
    }
    events.setStreamHandler(self)
    backgroundObserver = NotificationCenter.default.addObserver(
      forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main
    ) { [weak self] _ in
      guard let self, !self.disposed else { return }
      self.stopCapture(
        error: FlutterError(
          code: "motion-suspended", message: "Head motion paused while the app is in background.",
          details: nil
        ), endStream: true
      )
    }
  }

  private var isAvailable: Bool {
    manager.isDeviceMotionAvailable &&
      CMMotionManager.availableAttitudeReferenceFrames().contains(.xArbitraryZVertical)
  }

  func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
    stopCapture(endStream: true)
    guard !disposed else {
      return FlutterError(code: "motion-disposed", message: "Head motion is unavailable.", details: nil)
    }
    guard isAvailable else {
      return FlutterError(code: "motion-unavailable", message: "Corrected gyroscope is unavailable.", details: nil)
    }
    guard UIApplication.shared.applicationState != .background else {
      return FlutterError(code: "motion-inactive", message: "Head motion requires the foreground app.", details: nil)
    }
    var periodUs = 10_000.0
    if let arguments {
      guard let values = arguments as? [String: Any] else {
        return FlutterError(code: "motion-invalid-arguments", message: "Invalid motion sampling period.", details: nil)
      }
      if let requested = values["samplingPeriodUs"] {
        guard let number = requested as? NSNumber,
              CFGetTypeID(number) != CFBooleanGetTypeID(),
              number.doubleValue.isFinite, number.doubleValue > 0 else {
          return FlutterError(code: "motion-invalid-arguments", message: "Invalid motion sampling period.", details: nil)
        }
        periodUs = number.doubleValue
      }
    }
    // This stream exists only for the visible visor; keep its requested range
    // within 60...120 Hz instead of inheriting unbounded sensor sampling.
    manager.deviceMotionUpdateInterval = min(max(periodUs / 1_000_000, 1.0 / 120), 1.0 / 60)
    sink = events
    generation &+= 1
    let captureGeneration = generation
    frameLock.lock()
    acceptedGeneration = captureGeneration
    lastTimestampUs = 0
    pendingFrame = nil
    frameLock.unlock()
    manager.startDeviceMotionUpdates(using: .xArbitraryZVertical, to: motionQueue) { [weak self] data, error in
      guard let self else { return }
      if error != nil {
        DispatchQueue.main.async { [weak self] in
          guard let self, self.generation == captureGeneration, self.sink != nil,
                !self.disposed else { return }
          self.stopCapture(
            error: FlutterError(code: "motion-failed", message: "Corrected head motion stopped.", details: nil),
            endStream: true
          )
        }
        return
      }
      guard let data else { return }
      let rate = data.rotationRate
      let epochUs = (self.epochAtBoot + data.timestamp) * 1_000_000
      guard rate.x.isFinite, rate.y.isFinite, rate.z.isFinite,
            epochUs.isFinite, epochUs > 0, epochUs < Double(Int64.max) else { return }
      self.enqueue(PendingFrame(
        generation: captureGeneration, timestampUs: Int64(epochUs.rounded()),
        x: rate.x, y: rate.y, z: rate.z
      ))
    }
    return nil
  }

  func onCancel(withArguments arguments: Any?) -> FlutterError? {
    stopCapture()
    return nil
  }

  private func enqueue(_ frame: PendingFrame) {
    frameLock.lock()
    guard acceptedGeneration == frame.generation, frame.timestampUs > lastTimestampUs else {
      frameLock.unlock()
      return
    }
    lastTimestampUs = frame.timestampUs
    // If Flutter's platform thread is busy, replace the pending sample rather
    // than queuing a history of old head poses that would replay as lag.
    pendingFrame = frame
    let schedule = !deliveryScheduled
    deliveryScheduled = true
    frameLock.unlock()
    guard schedule else { return }
    DispatchQueue.main.async { [weak self] in self?.deliverLatest() }
  }

  private func deliverLatest() {
    frameLock.lock()
    let frame = pendingFrame
    pendingFrame = nil
    deliveryScheduled = false
    frameLock.unlock()
    guard let frame, !disposed, generation == frame.generation,
          UIApplication.shared.applicationState != .background, let sink else { return }
    sink([frame.x, frame.y, frame.z, NSNumber(value: frame.timestampUs)])
  }

  private func stopCapture(error: FlutterError? = nil, endStream: Bool = false) {
    generation &+= 1
    frameLock.lock()
    acceptedGeneration = 0
    pendingFrame = nil
    frameLock.unlock()
    manager.stopDeviceMotionUpdates()
    motionQueue.cancelAllOperations()
    let previous = sink
    sink = nil
    if let error { previous?(error) }
    if endStream { previous?(FlutterEndOfEventStream) }
  }

  func dispose() {
    guard !disposed else { return }
    disposed = true
    stopCapture(endStream: true)
    methods.setMethodCallHandler(nil)
    events.setStreamHandler(nil)
    if let observer = backgroundObserver {
      NotificationCenter.default.removeObserver(observer)
      backgroundObserver = nil
    }
  }

  deinit {
    manager.stopDeviceMotionUpdates()
    motionQueue.cancelAllOperations()
    if let observer = backgroundObserver { NotificationCenter.default.removeObserver(observer) }
  }
}
