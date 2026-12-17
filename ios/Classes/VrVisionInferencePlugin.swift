import CoreVideo
import CoreFoundation
import Flutter
import Foundation
import ImageIO
import UIKit
import Vision

/// Vision on caller-owned AVFoundation frames; never creates a capture session.
/// Points use the rotated input's top-left pixel coordinates. Body depth is
/// unavailable, and a detected QR does not establish a calibrated metric pose.
final class VrVisionInferencePlugin {
  private static let maxPixels = 1280 * 720
  private static let timeoutSeconds = 5.0
  private static let markerPattern = "^vrlizate-marker-v1:[A-Za-z0-9._-]{1,96}$"
  private static let sourcePattern = "^[A-Za-z0-9_.:/-]{1,80}$"

  private let channel: FlutterMethodChannel
  private let worker = DispatchQueue(label: "dev.vrlizate.vision", qos: .utility)
  // Lifecycle, pending slot and result completion are confined to the main queue.
  private var foreground = false
  private var disposed = false
  private var epoch: UInt64 = 0
  private var pending: Analysis?
  private var observers: [NSObjectProtocol] = []
  private var poseExecutionVerified = false
  private var markerExecutionVerified = false
  // Requests are used only by the serial worker and perform no person tracking.
  private let bodyRequest = VNDetectHumanBodyPoseRequest()
  private let barcodeRequest: VNDetectBarcodesRequest = {
    let request = VNDetectBarcodesRequest()
    request.symbologies = [.qr]
    return request
  }()

  private struct Plane {
    let bytes: Data
    let rowStride: Int
  }

  private struct Frame {
    let width: Int
    let height: Int
    let rotation: Int
    let sourceId: String
    let sequence: Int64
    let detectPose: Bool
    let detectMarker: Bool
    let mirrored: Bool
    let y: Plane
    let uv: Plane
    var imageWidth: Int { rotation % 180 == 0 ? width : height }
    var imageHeight: Int { rotation % 180 == 0 ? height : width }
    var orientation: CGImagePropertyOrientation {
      switch rotation {
      case 90: return .right
      case 180: return .down
      case 270: return .left
      default: return .up
      }
    }
  }

  private final class Analysis {
    let frame: Frame
    let epoch: UInt64
    let result: FlutterResult
    let started = ProcessInfo.processInfo.systemUptime
    var replied = false
    var timeout: DispatchWorkItem?
    private let cancellationLock = NSLock()
    private var cancellation: String?
    init(frame: Frame, epoch: UInt64, result: @escaping FlutterResult) {
      self.frame = frame
      self.epoch = epoch
      self.result = result
    }
    func invalidate(_ reason: String) {
      cancellationLock.lock()
      cancellation = reason
      cancellationLock.unlock()
    }
    var cancellationReason: String? {
      cancellationLock.lock()
      defer { cancellationLock.unlock() }
      return cancellation
    }
  }

  private struct InvalidFrame: Error {
    let reason: String
    init(_ reason: String) { self.reason = reason }
  }

  init(messenger: FlutterBinaryMessenger) {
    channel = FlutterMethodChannel(name: "vrlizate/vision_inference", binaryMessenger: messenger)
    foreground = UIApplication.shared.applicationState == .active
    channel.setMethodCallHandler { [weak self] call, result in
      guard let self else { result(["status": "disposed"]); return }
      self.handle(call, result: result)
    }
    let center = NotificationCenter.default
    for name in [UIApplication.willResignActiveNotification, UIApplication.didEnterBackgroundNotification] {
      observers.append(center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
        self?.pause()
      })
    }
    observers.append(center.addObserver(
      forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main
    ) { [weak self] _ in
      guard let self, !self.disposed else { return }
      self.foreground = true
    })
  }

  deinit {
    for observer in observers { NotificationCenter.default.removeObserver(observer) }
  }

  private func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    switch call.method {
    case "capabilities":
      result(capabilities())
    case "analyzeNv12":
      analyze(call.arguments, result: result)
    case "reset":
      cancel(status: "reset")
      result(["status": disposed ? "disposed" : "reset"])
    case "dispose":
      dispose()
      result(["status": "disposed"])
    default:
      result(FlutterMethodNotImplemented)
    }
  }

  private func capabilities() -> [String: Any] {
    [
      "schemaVersion": 1,
      "supported": !disposed,
      "status": disposed ? "disposed" : (foreground ? "available" : "paused"),
      "source": "apple_vision_native",
      "poseBackend": "apple_vision_body_2d",
      "markerBackend": "apple_vision_qr",
      "poseBundled": true,
      "markerBundled": true,
      "modelDelivery": "operating_system_framework",
      "poseExecutionVerified": poseExecutionVerified,
      "markerExecutionVerified": markerExecutionVerified,
      "poseHardwarePolicy": "vision_default",
      "poseHardwareBackendVerified": false,
      "busy": pending != nil,
      "opensCamera": false,
      "maxPixels": Self.maxPixels,
      "maxLongSide": 1280,
      "maxShortSide": 720,
      "timeoutMs": 5000,
      "inputFormat": "nv12_video_range",
      "supportsNv12Planes": true,
      "supportsYuv420Planes": false,
      "imageAlreadyOriented": true,
      "coordinateSpace": "rotation_corrected_input_pixels",
      "depthAvailable": false,
      "metricPoseReady": false,
      "frameMappingKnown": false,
      "thermalStatus": thermalStatus(),
      "thermalStatusAvailable": true,
      "thermalStatusScale": "android_compatible_severity_mapping",
      "nativeThermalState": nativeThermalState(),
      "thermalBackoffThreshold": 3,
      "thermalRetryAfterMs": 10000,
    ]
  }

  private static func matches(_ value: String, _ pattern: String) -> Bool {
    guard let range = value.range(of: pattern, options: .regularExpression) else { return false }
    return range.lowerBound == value.startIndex && range.upperBound == value.endIndex
  }

  private func parse(_ arguments: Any?) throws -> Frame {
    guard let args = arguments as? [String: Any] else { throw InvalidFrame("expected_map") }
    func integer(_ value: Any?, _ reason: String, min: Int64, max: Int64) throws -> Int64 {
      guard let number = value as? NSNumber,
        CFGetTypeID(number) != CFBooleanGetTypeID(),
        number.doubleValue.isFinite,
        number.doubleValue.rounded(.towardZero) == number.doubleValue,
        number.compare(NSNumber(value: min)) != .orderedAscending,
        number.compare(NSNumber(value: max)) != .orderedDescending
      else { throw InvalidFrame(reason) }
      return number.int64Value
    }
    func flag(_ key: String) throws -> Bool {
      guard let value = args[key] else { return false }
      guard let number = value as? NSNumber, CFGetTypeID(number) == CFBooleanGetTypeID()
      else { throw InvalidFrame("invalid_\(key)") }
      return number.boolValue
    }
    let width = Int(try integer(args["width"], "invalid_dimensions", min: 2, max: 1280))
    let height = Int(try integer(args["height"], "invalid_dimensions", min: 2, max: 1280))
    guard width % 2 == 0, height % 2 == 0,
      min(width, height) <= 720, width * height <= Self.maxPixels
    else { throw InvalidFrame("invalid_dimensions") }
    let rotation = Int(try integer(args["rotationDegrees"], "invalid_rotation", min: 0, max: 270))
    guard [0, 90, 180, 270].contains(rotation) else { throw InvalidFrame("invalid_rotation") }
    guard let source = args["sourceId"] as? String,
      Self.matches(source, Self.sourcePattern)
    else { throw InvalidFrame("invalid_source_id") }
    let sequence = try integer(args["captureSequence"], "invalid_capture_sequence", min: 0, max: Int64.max)
    let detectPose = try flag("detectPose"), detectMarker = try flag("detectMarker")
    guard detectPose || detectMarker else { throw InvalidFrame("no_detector_requested") }
    guard let planes = args["planes"] as? [[String: Any]], planes.count == 2
    else { throw InvalidFrame("invalid_nv12_planes") }
    func plane(_ raw: [String: Any], rows: Int) throws -> Plane {
      guard let bytes = raw["bytes"] as? FlutterStandardTypedData else {
        throw InvalidFrame("invalid_plane_bytes")
      }
      let stride = Int(try integer(raw["bytesPerRow"], "invalid_plane_stride", min: Int64(width), max: 8192))
      // NV12 UV has width/2 pairs of two bytes, so BOTH rows require width bytes.
      let minimum = (rows - 1) * stride + width
      guard bytes.data.count >= minimum, bytes.data.count <= stride * rows,
        bytes.data.count <= Self.maxPixels * 4
      else { throw InvalidFrame("invalid_plane_length") }
      return Plane(bytes: bytes.data, rowStride: stride)
    }
    return Frame(width: width, height: height, rotation: rotation, sourceId: source,
      sequence: sequence, detectPose: detectPose, detectMarker: detectMarker,
      mirrored: try flag("mirrored"), y: try plane(planes[0], rows: height),
      uv: try plane(planes[1], rows: height / 2))
  }

  private func analyze(_ arguments: Any?, result: @escaping FlutterResult) {
    let frame: Frame
    do { frame = try parse(arguments) }
    catch let error as InvalidFrame { result(["status": "invalid_request", "reason": error.reason]); return }
    catch { result(["status": "invalid_request", "reason": "invalid_frame"]); return }
    let request = Analysis(frame: frame, epoch: epoch, result: result)
    guard !disposed, foreground else {
      reply(request, empty(request, status: disposed ? "disposed" : "paused")); return
    }
    guard thermalStatus() < 3 else {
      reply(request, thermalPayload(request)); return
    }
    guard pending == nil else { reply(request, empty(request, status: "busy")); return }
    pending = request
    let timeout = DispatchWorkItem { [weak self, weak request] in
      guard let self, let request, self.pending === request else { return }
      request.invalidate("timeout")
      self.reply(request, self.empty(request, status: "timeout"))
      // Vision perform() is synchronous and not guaranteed cancellable. Keep
      // the slot occupied until the worker drains, even after replying once.
    }
    request.timeout = timeout
    DispatchQueue.main.asyncAfter(deadline: .now() + Self.timeoutSeconds, execute: timeout)
    worker.async { [self, request] in
      let payload: [String: Any] = autoreleasepool { perform(request) }
      DispatchQueue.main.async { [self, request] in
        guard pending === request else { return }
        pending = nil
        request.timeout?.cancel()
        if disposed || !foreground || request.epoch != epoch {
          reply(request, empty(request, status: disposed ? "disposed" : "paused"))
        } else {
          if (payload["pose"] as? [String: Any])?["status"] as? String == "ok" {
            poseExecutionVerified = true
          }
          if payload["markerStatus"] as? String == "ok" { markerExecutionVerified = true }
          reply(request, payload)
        }
      }
    }
  }

  private func perform(_ request: Analysis) -> [String: Any] {
    if let reason = request.cancellationReason { return empty(request, status: reason) }
    if thermalStatus() >= 3 { return thermalPayload(request) }
    let frame = request.frame
    let buffer: CVPixelBuffer
    do { buffer = try pixelBuffer(frame) }
    catch { return empty(request, status: "invalid_request", reason: "invalid_pixel_buffer") }
    let handler = VNImageRequestHandler(cvPixelBuffer: buffer, orientation: frame.orientation, options: [:])
    var pose: [String: Any] = ["status": "not_requested", "present": false, "landmarks": []]
    var markers: [[String: Any]] = []
    var markerStatus = "not_requested"
    if frame.detectPose {
      do {
        try handler.perform([bodyRequest])
        pose = bodyPayload(bodyRequest.results ?? [], frame: frame)
      } catch { pose = ["status": "error", "reason": "detector_failed", "present": false, "landmarks": []] }
    }
    if frame.detectMarker {
      if let reason = request.cancellationReason { return empty(request, status: reason) }
      do {
        try handler.perform([barcodeRequest])
        markers = markerPayload(barcodeRequest.results ?? [], frame: frame)
        markerStatus = "ok"
      } catch { markerStatus = "error" }
    }
    let poseOK = !frame.detectPose || pose["status"] as? String == "ok"
    let markerOK = !frame.detectMarker || markerStatus == "ok"
    let anyOK = (frame.detectPose && poseOK) || (frame.detectMarker && markerOK)
    let status = poseOK && markerOK ? "ok" : (anyOK ? "partial" : "inference_error")
    var payload = base(request, status: status)
    payload["pose"] = pose
    payload["markerStatus"] = markerStatus
    payload["markers"] = markers
    return payload
  }

  private func pixelBuffer(_ frame: Frame) throws -> CVPixelBuffer {
    var output: CVPixelBuffer?
    let status = CVPixelBufferCreate(kCFAllocatorDefault, frame.width, frame.height,
      kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
      [kCVPixelBufferIOSurfacePropertiesKey as String: [:]] as CFDictionary, &output)
    guard status == kCVReturnSuccess, let buffer = output else { throw InvalidFrame("pixel_buffer_allocation") }
    guard CVPixelBufferLockBaseAddress(buffer, []) == kCVReturnSuccess else {
      throw InvalidFrame("pixel_buffer_lock")
    }
    defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
    for (index, plane) in [frame.y, frame.uv].enumerated() {
      guard let target = CVPixelBufferGetBaseAddressOfPlane(buffer, index) else {
        throw InvalidFrame("pixel_buffer_plane")
      }
      let stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, index)
      let rows = index == 0 ? frame.height : frame.height / 2
      memset(target, 0, stride * rows)
      plane.bytes.withUnsafeBytes { source in
        for row in 0..<rows {
          memcpy(target.advanced(by: row * stride),
            source.baseAddress!.advanced(by: row * plane.rowStride), frame.width)
        }
      }
    }
    return buffer
  }

  private func bodyPayload(_ observations: [VNHumanBodyPoseObservation], frame: Frame) -> [String: Any] {
    // Only observed equivalents are emitted. Neck/root, fingers and toes are
    // not invented to pad Vision's skeleton into ML Kit's 33-point schema.
    let names: [(VNHumanBodyPoseObservation.JointName, Int)] = [
      (.nose, 0), (.leftEye, 2), (.rightEye, 5), (.leftEar, 7), (.rightEar, 8),
      (.leftShoulder, 11), (.rightShoulder, 12), (.leftElbow, 13), (.rightElbow, 14),
      (.leftWrist, 15), (.rightWrist, 16), (.leftHip, 23), (.rightHip, 24),
      (.leftKnee, 25), (.rightKnee, 26), (.leftAnkle, 27), (.rightAnkle, 28),
    ]
    // Existing SDK consumes one person. Choose the strongest observed torso,
    // not an arbitrary array order or synthetic person identity.
    let proposals: [[String: Any]] = observations.prefix(8).compactMap { observation in
      guard let points = try? observation.recognizedPoints(.all) else { return nil }
      let landmarks: [[String: Any]] = names.compactMap { name, type in
        guard let point = points[name], point.confidence.isFinite,
          point.confidence > 0, point.confidence <= 1,
          point.location.x.isFinite, point.location.y.isFinite else { return nil }
        return ["type": type, "x": Double(point.location.x) * Double(frame.imageWidth),
          "y": (1 - Double(point.location.y)) * Double(frame.imageHeight), "z": 0.0,
          "inFrameLikelihood": Double(point.confidence)]
      }
      let torso = [points[.leftShoulder], points[.rightShoulder], points[.leftHip], points[.rightHip]]
        .compactMap { $0 }.reduce(0.0) { $0 + Double($1.confidence) }
      return ["landmarks": landmarks, "score": torso]
    }
    let best = proposals.max { ($0["score"] as? Double ?? 0) < ($1["score"] as? Double ?? 0) }
    let landmarks = best?["landmarks"] as? [[String: Any]] ?? []
    return ["status": "ok", "present": !landmarks.isEmpty, "landmarks": landmarks,
      "depthAvailable": false, "depthSpace": "unavailable_2d",
      "confidenceSource": "apple_vision_recognized_point",
      "landmarkSchema": "mlkit_indices_observed_2d_subset"]
  }

  private func markerPayload(_ observations: [VNBarcodeObservation], frame: Frame) -> [[String: Any]] {
    var markers: [[String: Any]] = []
    for observation in observations {
      guard markers.count < 8 else { break }
      guard let raw = observation.payloadStringValue,
        Self.matches(raw, Self.markerPattern) else { continue }
      let points = [observation.topLeft, observation.topRight, observation.bottomRight, observation.bottomLeft]
      guard points.allSatisfy({ $0.x.isFinite && $0.y.isFinite }) else { continue }
      markers.append(["rawValue": raw, "corners": points.map {
        ["x": Double($0.x) * Double(frame.imageWidth), "y": (1 - Double($0.y)) * Double(frame.imageHeight)]
      }])
    }
    return markers
  }

  private func base(_ request: Analysis, status: String) -> [String: Any] {
    let frame = request.frame
    return ["schemaVersion": 1, "source": "apple_vision_native", "status": status,
      "sourceId": frame.sourceId, "captureSequence": frame.sequence,
      "inputLayout": "nv12_planes", "imageAlreadyOriented": true,
      "inputWidth": frame.width, "inputHeight": frame.height,
      "imageWidth": frame.imageWidth, "imageHeight": frame.imageHeight,
      "rotationDegrees": frame.rotation, "mirrored": frame.mirrored,
      "coordinateSpace": "rotation_corrected_input_pixels", "depthAvailable": false,
      "metricPoseReady": false, "frameMappingKnown": false,
      "inferenceMs": max(0, ProcessInfo.processInfo.systemUptime - request.started) * 1000]
  }

  private func empty(_ request: Analysis, status: String, reason: String? = nil) -> [String: Any] {
    var payload = base(request, status: status)
    payload["reason"] = reason ?? status
    payload["pose"] = ["status": status, "present": false, "landmarks": []] as [String: Any]
    payload["markers"] = [] as [[String: Any]]
    payload["markerStatus"] = status
    return payload
  }

  /// Common Dart cooldown protocol, with an explicit mapping from Apple's
  /// four-state severity scale (nominal/fair/serious/critical → 0/1/3/4).
  private func thermalStatus() -> Int {
    switch ProcessInfo.processInfo.thermalState {
    case .nominal: return 0
    case .fair: return 1
    case .serious: return 3
    case .critical: return 4
    @unknown default: return 3
    }
  }

  private func nativeThermalState() -> String {
    switch ProcessInfo.processInfo.thermalState {
    case .nominal: return "nominal"
    case .fair: return "fair"
    case .serious: return "serious"
    case .critical: return "critical"
    @unknown default: return "unknown"
    }
  }

  private func thermalPayload(_ request: Analysis) -> [String: Any] {
    var payload = empty(request, status: "thermal_backoff")
    payload["thermalStatus"] = thermalStatus()
    payload["nativeThermalState"] = nativeThermalState()
    payload["thermalStatusScale"] = "android_compatible_severity_mapping"
    payload["retryAfterMs"] = 10000
    return payload
  }

  private func reply(_ request: Analysis, _ payload: [String: Any]) {
    guard !request.replied else { return }
    request.replied = true
    request.result(payload)
  }

  private func cancel(status: String) {
    epoch &+= 1
    guard let request = pending else { return }
    request.invalidate(status)
    request.timeout?.cancel()
    reply(request, empty(request, status: status))
    // Do not release pending here: the running Vision request still owns it.
  }

  private func pause() {
    guard !disposed, foreground else { return }
    foreground = false
    cancel(status: "paused")
  }

  func dispose() {
    guard !disposed else { return }
    disposed = true
    foreground = false
    cancel(status: "disposed")
    for observer in observers { NotificationCenter.default.removeObserver(observer) }
    observers.removeAll()
  }
}
