package com.vrlizate.native_plugin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Opt-in ML inference over caller-owned NV21 frames. Never opens a camera.
 *
 * All results use ML Kit's rotation-corrected input-image pixels, without the
 * mirror/crop/scale of a Flutter preview. Pose z is model-relative, not metres.
 * One request owns the slot until BOTH ML tasks drain, even after a timeout or
 * lifecycle cancellation has already replied to Dart. No frame queue exists.
 */
class VrVisionInferencePlugin(context: Context, messenger: BinaryMessenger) : MethodChannel.MethodCallHandler {
    private val appContext = context.applicationContext
    private val channel = MethodChannel(messenger, "vrlizate/vision_inference")
    private val powerManager = appContext
        .getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var lazyWorker: java.util.concurrent.ExecutorService? = null
    private val generation = AtomicLong(0)

    @Synchronized
    private fun ensureWorker(): java.util.concurrent.ExecutorService {
        if (disposed) throw RejectedExecutionException("Vision inference disposed")
        return lazyWorker ?: Executors.newSingleThreadExecutor().also { lazyWorker = it }
    }
    private val pending = AtomicReference<Analysis?>(null)
    @Volatile private var foreground = false
    @Volatile private var disposed = false
    @Volatile private var poseExecutionVerified = false
    @Volatile private var markerExecutionVerified = false
    @Volatile private var handExecutionVerified = false
    private val poseDetectorCreations = AtomicLong(0)

    // Detector ownership and remaining-task counters belong to worker only.
    private var poseDetector: PoseDetector? = null
    private var markerDetector: BarcodeScanner? = null
    private var handLandmarker: HandLandmarker? = null
    private var handDelegateMode: String = "uninitialized"
    private var handGpuFallbackApplied: Boolean = false
    private var handSourceKey: String? = null
    private var lastHandTimestampMs: Long = 0L
    private var handFrameCounter: Long = 0L
    private var handPixelBuffer: IntArray? = null
    private var handBitmap: Bitmap? = null
    private var yPlaneScratch: ByteArray? = null
    private var uPlaneScratch: ByteArray? = null
    private var vPlaneScratch: ByteArray? = null
    private var cachedYuvLut: VrVisionFastYuvLut.Table? = null
    @Volatile private var handYuvConvertEmaMs: Double = 0.0
    @Volatile private var handInferenceEmaMs: Double = 0.0
    private val acceleratorProfile: VrHandAcceleratorProfile by lazy {
        VrHandAcceleratorPolicy.probeRuntime(appContext)
    }
    private var poseSourceKey: String? = null
    private var activeOnWorker: Analysis? = null
    private var resetWhenIdle = false

    // Tasks may finish after shutdown. Silently discard those late callbacks;
    // lifecycle/dispose has already completed the Dart result exactly once.
    private val callbacks = Executor { command -> submit { command.run() } }

    companion object {
        private const val TIMEOUT_MS = 5000L
        private const val MAX_PIXELS = 1280 * 720
        private const val MAX_MARKERS = 8
        private const val HAND_MODEL_ASSET = "hand_landmarker.task"
        private val SOURCE_ID = Regex("[A-Za-z0-9_.:/-]{1,80}")
        private val PUBLIC_MARKER = Regex("vrlizate-marker-v1:[A-Za-z0-9._-]{1,96}")
    }

    private data class Frame(
        val bytes: ByteArray?,
        val yuvPlanes: List<VrVisionYuvPlane>?,
        val width: Int,
        val height: Int,
        val rotation: Int,
        val sourceId: String,
        val sequence: Long,
        val detectPose: Boolean,
        val detectMarker: Boolean,
        val detectHands: Boolean,
        val compactHandLandmarks: Boolean,
    ) {
        val imageWidth get() = if (rotation == 90 || rotation == 270) height else width
        val imageHeight get() = if (rotation == 90 || rotation == 270) width else height
        val trackingKey get() = "$sourceId:$width:$height:$rotation"
        val inputLayout get() = if (yuvPlanes == null) "nv21" else "yuv420_planes"
    }

    private class Analysis(val frame: Frame, val result: MethodChannel.Result, val generation: Long) {
        val replied = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val startedNs = SystemClock.elapsedRealtimeNanos()
        var timeout: Runnable? = null
        var remaining = 0 // Worker only.
        var nv21PackingMs = 0.0 // Worker only; excludes MethodChannel decoding.
        var pose: Map<String, Any> = mapOf(
            "status" to if (frame.detectPose) "pending" else "not_requested",
            "present" to false,
            "landmarks" to emptyList<Map<String, Any>>(),
        )
        var markerStatus = if (frame.detectMarker) "pending" else "not_requested"
        var markers = emptyList<Map<String, Any>>()
        var handsStatus = if (frame.detectHands) "pending" else "not_requested"
        var handsError: String? = null
        var hands = emptyList<Map<String, Any>>()
    }

    init { channel.setMethodCallHandler(this) }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "capabilities" -> {
                val thermalStatus = readThermalStatus()
                result.success(mapOf(
                    "schemaVersion" to 1,
                    "supported" to (!disposed && Build.VERSION.SDK_INT >= 23),
                    "status" to when { disposed -> "disposed"; foreground -> "available"; else -> "paused" },
                    "source" to "mlkit_native",
                    "poseBackend" to "mlkit_pose_base_stream",
                    "poseVersion" to "18.0.0-beta5",
                    "markerBackend" to "mlkit_qr",
                    "markerVersion" to "17.3.0",
                    "handBackend" to "mediapipe_hand_landmarker_21",
                    "handVersion" to "0.10.32",
                    "handRunningMode" to "video",
                    "handDelegate" to handDelegateMode,
                    "hasQualcommHexagonNpu" to acceleratorProfile.hasQualcommHexagonNpu,
                    "hasQnnHtpRuntime" to acceleratorProfile.hasQnnHtpRuntime,
                    "hasBundledQnnHandModel" to acceleratorProfile.hasBundledQnnModel,
                    "preferredHandMlBackend" to acceleratorProfile.preferredBackend,
                    "handTargetLongSidePx" to acceleratorProfile.targetLongSidePx,
                    "handYuvConvertEmaMs" to handYuvConvertEmaMs,
                    "handInferenceEmaMs" to handInferenceEmaMs,
                    "poseBundled" to true,
                    "markerBundled" to true,
                    "handsBundled" to true,
                    "poseExecutionVerified" to poseExecutionVerified,
                    "handExecutionVerified" to handExecutionVerified,
                    // AUTO allows ML Kit to choose/fallback. It does not expose
                    // which backend actually ran; do not claim GPU execution.
                    "poseHardwarePolicy" to "mlkit_auto",
                    "poseHardwareBackendVerified" to false,
                    "poseDetectorCreations" to poseDetectorCreations.get(),
                    "markerExecutionVerified" to markerExecutionVerified,
                    "busy" to (pending.get() != null),
                    "opensCamera" to false,
                    "maxPixels" to MAX_PIXELS,
                    "maxLongSide" to 1280,
                    "maxShortSide" to 720,
                    "timeoutMs" to TIMEOUT_MS,
                    "inputFormat" to "nv21",
                    "supportsYuv420Planes" to true,
                    "yuvPlaneOrder" to "y_u_v",
                    "coordinateSpace" to "rotation_corrected_input_pixels",
                    "metricPoseReady" to false,
                    "thermalStatus" to thermalStatus,
                    "thermalStatusAvailable" to (thermalStatus != null),
                    "thermalBackoffThreshold" to VrVisionThermalPolicy.SEVERE,
                    "thermalRetryAfterMs" to VrVisionThermalPolicy.RETRY_AFTER_MS,
                ))
            }
            "analyze" -> analyze(call, result, yuvPlanes = false)
            "analyzeYuv" -> analyze(call, result, yuvPlanes = true)
            "reset" -> {
                cancel("reset")
                result.success(mapOf("status" to if (disposed) "disposed" else "reset"))
            }
            "dispose" -> {
                dispose()
                result.success(mapOf("status" to "disposed"))
            }
            else -> result.notImplemented()
        }
    }

    private fun parseFrame(arguments: Any?, yuvPlanes: Boolean): Frame {
        val args = arguments as? Map<*, *> ?: throw IllegalArgumentException("expected_map")
        fun integer(key: String): Long = when (val value = args[key]) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw IllegalArgumentException("invalid_$key")
        }
        val width = integer("width")
        val height = integer("height")
        require(width in 2..1280 && height in 2..1280 &&
            minOf(width, height) <= 720 && width * height <= MAX_PIXELS &&
            width % 2 == 0L && height % 2 == 0L) { "invalid_dimensions" }
        val planes = if (yuvPlanes) VrVisionYuv420.parsePlanes(
            args["planes"], width.toInt(), height.toInt(), MAX_PIXELS,
        ) else null
        val bytes = if (!yuvPlanes) {
            val nv21 = (args["bytes"] ?: args["nv21"]) as? ByteArray
                ?: throw IllegalArgumentException("invalid_nv21_bytes")
            require(nv21.size.toLong() == width * height * 3 / 2) { "invalid_nv21_length" }
            nv21
        } else null
        val rotation = integer("rotationDegrees")
        require(rotation in listOf(0L, 90L, 180L, 270L)) { "invalid_rotation" }
        val source = args["sourceId"] as? String ?: throw IllegalArgumentException("invalid_source_id")
        require(SOURCE_ID.matches(source)) { "invalid_source_id" }
        val sequence = integer("captureSequence")
        require(sequence >= 0) { "invalid_capture_sequence" }
        fun flag(key: String): Boolean {
            val value = args[key] ?: return false
            return value as? Boolean ?: throw IllegalArgumentException("invalid_$key")
        }
        val detectPose = flag("detectPose")
        val detectMarker = flag("detectMarker")
        val detectHands = flag("detectHands")
        require(detectPose || detectMarker || detectHands) { "no_detector_requested" }
        return Frame(
            bytes, planes, width.toInt(), height.toInt(), rotation.toInt(),
            source, sequence, detectPose, detectMarker, detectHands, flag("compactHandLandmarks"),
        )
    }

    private fun analyze(call: MethodCall, result: MethodChannel.Result, yuvPlanes: Boolean) {
        val frame = try {
            parseFrame(call.arguments, yuvPlanes)
        } catch (error: IllegalArgumentException) {
            // Validation messages are fixed local codes, never exception data
            // from a detector or the contents of an input image/QR.
            result.success(mapOf("status" to "invalid_request", "reason" to error.message))
            return
        }
        val request = Analysis(frame, result, generation.get())
        if (disposed || !foreground) {
            reply(request, emptyPayload(request, if (disposed) "disposed" else "paused"))
            return
        }
        val thermalStatus = readThermalStatus()
        if (VrVisionThermalPolicy.shouldBackOff(thermalStatus)) {
            reply(request, thermalBackoffPayload(request, thermalStatus!!))
            return
        }
        if (!pending.compareAndSet(null, request)) {
            reply(request, emptyPayload(request, "busy"))
            return
        }
        request.timeout = Runnable {
            if (pending.get() !== request) return@Runnable
            request.timedOut.set(true)
            reply(request, emptyPayload(request, "timeout"))
            // Keep the global slot until ML Kit actually completes. Its Task
            // is not a cancellable Future; accepting more frames would queue
            // native inference and retain arbitrarily many image buffers.
            // finish() owns cleanup after all tasks drain. A queued second reset
            // can otherwise tear down the detector of the following frame.
        }.also { main.postDelayed(it, TIMEOUT_MS) }
        if (!submit { begin(request) }) {
            pending.compareAndSet(request, null)
            request.timeout?.let { main.removeCallbacks(it) }
            reply(request, emptyPayload(request, "disposed"))
        }
    }

    private fun begin(request: Analysis) {
        if (!isCurrent(request) || request.timedOut.get()) {
            finish(request, emptyPayload(request, cancellationStatus(request)))
            return
        }
        // Recheck after scheduling: the device may have heated while a
        // previous callback/lifecycle operation occupied this worker.
        val thermalStatus = readThermalStatus()
        if (VrVisionThermalPolicy.shouldBackOff(thermalStatus)) {
            finish(request, thermalBackoffPayload(request, thermalStatus!!))
            return
        }
        activeOnWorker = request
        request.remaining = (if (request.frame.detectPose) 1 else 0) +
            (if (request.frame.detectMarker) 1 else 0) +
            (if (request.frame.detectHands) 1 else 0)
        val needsNv21 = request.frame.detectPose || request.frame.detectMarker ||
            request.frame.yuvPlanes == null
        val packedBytes = if (needsNv21) {
            try {
                request.frame.bytes ?: run {
                    val startedNs = SystemClock.elapsedRealtimeNanos()
                    VrVisionYuv420.packNv21(request.frame.yuvPlanes!!,
                        request.frame.width, request.frame.height).also {
                        request.nv21PackingMs =
                            (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000.0
                    }
                }
            } catch (_: Exception) {
                finish(request, emptyPayload(request, "invalid_request", "invalid_input_image"))
                return
            }
        } else null
        val image = if ((request.frame.detectPose || request.frame.detectMarker) && packedBytes != null) {
            try {
                InputImage.fromByteArray(packedBytes, request.frame.width,
                    request.frame.height, request.frame.rotation, ImageFormat.NV21)
            } catch (_: Exception) {
                finish(request, emptyPayload(request, "invalid_request", "invalid_input_image"))
                return
            }
        } else null
        if (request.frame.detectPose && image != null) {
            // A QR-only request from another source does not consume the Pose
            // tracker. Reset only when Pose itself changes image geometry.
            // This is per-process; another phone owns a different plugin.
            if (poseSourceKey != request.frame.trackingKey) {
                try { poseDetector?.close() } catch (_: Exception) {}
                poseDetector = null
                poseExecutionVerified = false
                poseSourceKey = request.frame.trackingKey
            }
            try {
                val detector = poseDetector ?: PoseDetection.getClient(
                    PoseDetectorOptions.Builder().setDetectorMode(PoseDetectorOptions.STREAM_MODE).build(),
                ).also {
                    poseDetector = it
                    poseDetectorCreations.incrementAndGet()
                }
                detector.process(image).addOnCompleteListener(callbacks) { task ->
                    request.pose = try {
                        if (!task.isSuccessful) detectorError(errorCode(task.exception))
                        else posePayload(task.result).also { poseExecutionVerified = true }
                    } catch (_: Exception) { detectorError("invalid_result") }
                    taskFinished(request)
                }
            } catch (_: Exception) {
                request.pose = detectorError("pose_unavailable")
                taskFinished(request)
            }
        }
        if (request.frame.detectMarker && image != null) {
            try {
                val detector = markerDetector ?: BarcodeScanning.getClient(
                    BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build(),
                ).also { markerDetector = it }
                detector.process(image).addOnCompleteListener(callbacks) { task ->
                    try {
                        if (task.isSuccessful) {
                            request.markers = markerPayload(task.result)
                            request.markerStatus = "ok"
                            markerExecutionVerified = true
                        } else {
                            request.markerStatus = errorCode(task.exception)
                        }
                    } catch (_: Exception) {
                        request.markerStatus = "invalid_result"
                    } finally {
                        taskFinished(request)
                    }
                }
            } catch (_: Exception) {
                request.markerStatus = "marker_unavailable"
                taskFinished(request)
            }
        }
        if (request.frame.detectHands) {
            try {
                if (handSourceKey != request.frame.trackingKey) {
                    try { handLandmarker?.close() } catch (_: Exception) {}
                    handLandmarker = null
                    handSourceKey = request.frame.trackingKey
                    lastHandTimestampMs = 0L
                }
                var landmarker = handLandmarker ?: createHandLandmarker(
                    preferGpu = !handGpuFallbackApplied,
                ).also {
                    handLandmarker = it
                    android.util.Log.i(
                        "VrVisionInference",
                        "MediaPipe HandLandmarker 21-pt VIDEO initialized OK (delegate=$handDelegateMode)",
                    )
                }
                val prepStartNs = SystemClock.elapsedRealtimeNanos()
                val bmp = if (request.frame.yuvPlanes != null && packedBytes == null) {
                    yuvPlanesToOrientedBitmap(
                        request.frame.yuvPlanes,
                        request.frame.width,
                        request.frame.height,
                        request.frame.rotation,
                    )
                } else {
                    nv21ToOrientedBitmap(
                        packedBytes!!,
                        request.frame.width,
                        request.frame.height,
                        request.frame.rotation,
                    )
                }
                val prepMs = (SystemClock.elapsedRealtimeNanos() - prepStartNs) / 1_000_000.0
                val mpStartNs = SystemClock.elapsedRealtimeNanos()
                val mpImage = BitmapImageBuilder(bmp).build()
                val tsMs = maxOf(lastHandTimestampMs + 1L, SystemClock.uptimeMillis())
                lastHandTimestampMs = tsMs
                val mpResult = try {
                    landmarker.detectForVideo(mpImage, tsMs)
                } catch (gpuErr: Throwable) {
                    if (handDelegateMode == "gpu" && !handGpuFallbackApplied) {
                        android.util.Log.w(
                            "VrVisionInference",
                            "GPU HandLandmarker runtime fallback to CPU: ${gpuErr.message}",
                        )
                        handGpuFallbackApplied = true
                        try { handLandmarker?.close() } catch (_: Exception) {}
                        landmarker = createHandLandmarker(preferGpu = false)
                        handLandmarker = landmarker
                        val retryTs = lastHandTimestampMs + 1L
                        lastHandTimestampMs = retryTs
                        landmarker.detectForVideo(mpImage, retryTs)
                    } else {
                        throw gpuErr
                    }
                }
                val mpMs = (SystemClock.elapsedRealtimeNanos() - mpStartNs) / 1_000_000.0
                handYuvConvertEmaMs = if (handFrameCounter == 0L) prepMs else handYuvConvertEmaMs * 0.80 + prepMs * 0.20
                handInferenceEmaMs = if (handFrameCounter == 0L) mpMs else handInferenceEmaMs * 0.80 + mpMs * 0.20
                request.hands = handsPayload(mpResult, request.frame.compactHandLandmarks)
                request.handsStatus = "ok"
                handExecutionVerified = true
                handFrameCounter++
                if (handFrameCounter == 1L || handFrameCounter % 60L == 0L) {
                    android.util.Log.i(
                        "VrVisionInference",
                        "hands#$handFrameCounter delegate=$handDelegateMode accel=${acceleratorProfile.preferredBackend} " +
                            "qnn=${acceleratorProfile.hasQnnHtpRuntime} mode=VIDEO " +
                            "size=${bmp.width}x${bmp.height} prep=${"%.2f".format(prepMs)}ms(ema=${"%.2f".format(handYuvConvertEmaMs)}) " +
                            "mp=${"%.2f".format(mpMs)}ms(ema=${"%.2f".format(handInferenceEmaMs)}) detected=${request.hands.size}",
                    )
                }
            } catch (t: Throwable) {
                request.handsStatus = "hands_unavailable"
                request.handsError = "${t.javaClass.simpleName}: ${t.message}"
                request.hands = emptyList()
                android.util.Log.e("VrVisionInference", "HandLandmarker failed: ${request.handsError}", t)
            } finally {
                taskFinished(request)
            }
        }
    }

    private val arCoreHandLock = Any()

    /**
     * Zero-copy direct MediaPipe 21-pt GPU HandLandmarker inference from an
     * ARCore [android.media.Image] (`YUV_420_888`), enabling Unified ARCore
     * 6DoF SLAM + Passthrough + 30 Hz Hands + Depth from one physical camera.
     */
    internal fun detectHandsFromArCoreImage(
        image: android.media.Image,
        rotationDegrees: Int,
    ): List<Map<String, Any>> {
        if (disposed || image.planes.size < 3) return emptyList()
        return synchronized(arCoreHandLock) {
            try {
                if (handSourceKey != "arcore_unified") {
                    try { handLandmarker?.close() } catch (_: Exception) {}
                    handLandmarker = null
                    handSourceKey = "arcore_unified"
                    lastHandTimestampMs = 0L
                }
                var landmarker = handLandmarker ?: createHandLandmarker(
                    preferGpu = !handGpuFallbackApplied,
                ).also {
                    handLandmarker = it
                    android.util.Log.i(
                        "VrVisionInference",
                        "Unified ARCore+MediaPipe HandLandmarker 21-pt VIDEO initialized OK (delegate=$handDelegateMode)",
                    )
                }
                val prepStartNs = SystemClock.elapsedRealtimeNanos()
                val bmp = imagePlanesToOrientedBitmap(image, rotationDegrees)
                val prepMs = (SystemClock.elapsedRealtimeNanos() - prepStartNs) / 1_000_000.0
                val mpStartNs = SystemClock.elapsedRealtimeNanos()
                val mpImage = BitmapImageBuilder(bmp).build()
                val tsMs = maxOf(lastHandTimestampMs + 1L, SystemClock.uptimeMillis())
                lastHandTimestampMs = tsMs
                val mpResult = try {
                    landmarker.detectForVideo(mpImage, tsMs)
                } catch (gpuErr: Throwable) {
                    if (handDelegateMode == "gpu" && !handGpuFallbackApplied) {
                        handGpuFallbackApplied = true
                        try { handLandmarker?.close() } catch (_: Exception) {}
                        landmarker = createHandLandmarker(preferGpu = false)
                        handLandmarker = landmarker
                        val retryTs = lastHandTimestampMs + 1L
                        lastHandTimestampMs = retryTs
                        landmarker.detectForVideo(mpImage, retryTs)
                    } else {
                        throw gpuErr
                    }
                }
                val mpMs = (SystemClock.elapsedRealtimeNanos() - mpStartNs) / 1_000_000.0
                handYuvConvertEmaMs = if (handFrameCounter == 0L) prepMs else handYuvConvertEmaMs * 0.80 + prepMs * 0.20
                handInferenceEmaMs = if (handFrameCounter == 0L) mpMs else handInferenceEmaMs * 0.80 + mpMs * 0.20
                handExecutionVerified = true
                handFrameCounter++
                val payload = handsPayload(mpResult)
                if (handFrameCounter == 1L || handFrameCounter % 60L == 0L) {
                    android.util.Log.i(
                        "VrVisionInference",
                        "arcore_hands#$handFrameCounter delegate=$handDelegateMode accel=${acceleratorProfile.preferredBackend} " +
                            "size=${bmp.width}x${bmp.height} prep=${"%.2f".format(prepMs)}ms mp=${"%.2f".format(mpMs)}ms detected=${payload.size}",
                    )
                }
                payload
            } catch (t: Throwable) {
                android.util.Log.w("VrVisionInference", "ARCore unified hands skipped: ${t.message}")
                emptyList()
            }
        }
    }

    private fun copyBufferToScratch(
        buf: java.nio.ByteBuffer,
        existing: ByteArray?,
    ): Pair<ByteArray, Int> {
        val len = buf.remaining()
        val arr = if (existing != null && existing.size >= len) existing else ByteArray(len)
        val pos = buf.position()
        buf.get(arr, 0, len)
        buf.position(pos)
        return arr to len
    }

    private fun acquireYuvLut(
        width: Int,
        height: Int,
        outW: Int,
        outH: Int,
        rotationDegrees: Int,
        yRowStride: Int,
        yPixStride: Int,
        uRowStride: Int,
        uPixStride: Int,
        vRowStride: Int,
        vPixStride: Int,
        yLimit: Int,
        uLimit: Int,
        vLimit: Int,
    ): VrVisionFastYuvLut.Table {
        val prev = cachedYuvLut
        if (prev != null && prev.matches(
                width, height, outW, outH, rotationDegrees,
                yRowStride, yPixStride, uRowStride, uPixStride, vRowStride, vPixStride,
            )
        ) {
            return prev
        }
        return VrVisionFastYuvLut.buildTable(
            width = width,
            height = height,
            outW = outW,
            outH = outH,
            rotationDegrees = rotationDegrees,
            yRowStride = yRowStride,
            yPixStride = yPixStride,
            uRowStride = uRowStride,
            uPixStride = uPixStride,
            vRowStride = vRowStride,
            vPixStride = vPixStride,
            yLimit = yLimit,
            uLimit = uLimit,
            vLimit = vLimit,
        ).also { cachedYuvLut = it }
    }

    /**
     * Fast bulk-transfer + precomputed-LUT ARCore YUV_420_888 -> oriented Bitmap.
     * Replaces ~150k per-pixel JNI DirectByteBuffer reads with 3 bulk array copies
     * and zero inner-loop divisions or rotation branches.
     */
    private fun imagePlanesToOrientedBitmap(
        image: android.media.Image,
        rotationDegrees: Int,
    ): Bitmap {
        val width = image.width
        val height = image.height
        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val orientedW = if (rotated) height else width
        val orientedH = if (rotated) width else height
        val (outW, outH) = handInputSize(orientedW, orientedH)

        val (pixels, bmp) = acquireReusableHandBitmap(outW, outH)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val (yArr, yLen) = copyBufferToScratch(yPlane.buffer, yPlaneScratch)
        yPlaneScratch = yArr
        val (uArr, uLen) = copyBufferToScratch(uPlane.buffer, uPlaneScratch)
        uPlaneScratch = uArr
        val (vArr, vLen) = copyBufferToScratch(vPlane.buffer, vPlaneScratch)
        vPlaneScratch = vArr

        val lut = acquireYuvLut(
            width = width,
            height = height,
            outW = outW,
            outH = outH,
            rotationDegrees = rotationDegrees,
            yRowStride = yPlane.rowStride,
            yPixStride = yPlane.pixelStride,
            uRowStride = uPlane.rowStride,
            uPixStride = uPlane.pixelStride,
            vRowStride = vPlane.rowStride,
            vPixStride = vPlane.pixelStride,
            yLimit = yLen,
            uLimit = uLen,
            vLimit = vLen,
        )
        VrVisionFastYuvLut.convertToArgb(
            lut = lut,
            yBytes = yArr,
            uBytes = uArr,
            vBytes = vArr,
            outPixels = pixels,
        )
        bmp.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        return bmp
    }

    private fun createHandLandmarker(preferGpu: Boolean): HandLandmarker {
        fun buildWith(delegate: Delegate): HandLandmarker {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(HAND_MODEL_ASSET)
                .setDelegate(delegate)
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.38f)
                .setMinHandPresenceConfidence(0.38f)
                .setMinTrackingConfidence(0.38f)
                .setRunningMode(RunningMode.VIDEO)
                .build()
            return HandLandmarker.createFromOptions(appContext, options)
        }
        if (preferGpu) {
            try {
                val gpu = buildWith(Delegate.GPU)
                handDelegateMode = "gpu"
                return gpu
            } catch (t: Throwable) {
                handGpuFallbackApplied = true
                android.util.Log.w(
                    "VrVisionInference",
                    "GPU delegate unavailable (${t.javaClass.simpleName}); using CPU VIDEO delegate",
                )
            }
        }
        val cpu = buildWith(Delegate.CPU)
        handDelegateMode = "cpu"
        return cpu
    }

    private inline fun <T> encodeHandPoints(
        points: List<T>, compact: Boolean,
        x: (T) -> Float, y: (T) -> Float, z: (T) -> Float,
    ): Any {
        if (!compact) return points.map { point ->
            mapOf(
                "x" to x(point).toDouble(),
                "y" to y(point).toDouble(),
                "z" to z(point).toDouble(),
            )
        }
        // StandardMessageCodec transports FloatArray as one typed block.
        val packed = FloatArray(points.size * 3)
        for (i in points.indices) {
            val point = points[i]
            packed[i * 3] = x(point)
            packed[i * 3 + 1] = y(point)
            packed[i * 3 + 2] = z(point)
        }
        return packed
    }

    private fun handsPayload(
        result: HandLandmarkerResult, compact: Boolean = false,
    ): List<Map<String, Any>> {
        val allLandmarks = result.landmarks()
        val allWorld = result.worldLandmarks()
        val allHandedness = result.handednesses()
        val out = mutableListOf<Map<String, Any>>()
        for (i in allLandmarks.indices) {
            val pts = allLandmarks[i]
            if (pts.size != 21) continue
            val cat = allHandedness.getOrNull(i)?.firstOrNull()
            val label = (cat?.categoryName() ?: "Right").lowercase()
            val score = (cat?.score() ?: 0.85f).toDouble().coerceIn(0.0, 1.0)
            val normList = encodeHandPoints(pts, compact, { it.x() }, { it.y() }, { it.z() })
            val worldPts = allWorld.getOrNull(i)
            val worldList = if (worldPts != null && worldPts.size == 21) {
                encodeHandPoints(worldPts, compact, { it.x() }, { it.y() }, { it.z() })
            } else null

            // Compute palm-normalized 4-finger pinch ratios & strengths directly on native side.
            // Prefer isotropic 3D metric worldLandmarks when available (eliminating 16:9 image stretch).
            val useWorldForPinch = worldPts != null && worldPts.size == 21
            fun dist(aIdx: Int, bIdx: Int): Double {
                if (useWorldForPinch) {
                    val a = worldPts[aIdx]
                    val b = worldPts[bIdx]
                    val dx = (a.x() - b.x()).toDouble()
                    val dy = (a.y() - b.y()).toDouble()
                    val dz = (a.z() - b.z()).toDouble()
                    return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
                }
                val a = pts[aIdx]
                val b = pts[bIdx]
                val dx = (a.x() - b.x()).toDouble()
                val dy = (a.y() - b.y()).toDouble()
                val dz = (a.z() - b.z()).toDouble()
                return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            }
            val palmScale = dist(0, 9).coerceAtLeast(if (useWorldForPinch) 0.035 else 0.025)
            val fingerTips = listOf("index" to 8, "middle" to 12, "ring" to 16, "pinky" to 20)
            val ratios = mutableMapOf<String, Double>()
            val strengths = mutableMapOf<String, Double>()
            var activeFinger = "none"
            var bestStrength = 0.0
            for ((name, tipIdx) in fingerTips) {
                val ratio = (dist(4, tipIdx) / palmScale).coerceIn(0.0, 4.0)
                val strength = ((0.68 - ratio) / (0.68 - 0.22)).coerceIn(0.0, 1.0)
                ratios[name] = ratio
                strengths[name] = strength
                if (strength > bestStrength) {
                    bestStrength = strength
                    if (strength >= 0.72) activeFinger = name
                }
            }
            val handMap = mutableMapOf<String, Any>(
                "handedness" to if (label == "left") "left" else "right",
                "score" to score,
                "landmarks" to normList,
                "pinchRatios" to ratios,
                "pinchStrengths" to strengths,
                "activePinchFinger" to activeFinger,
            )
            if (worldList != null) handMap["worldLandmarks"] = worldList
            out.add(handMap)
        }
        return out
    }

    private fun acquireReusableHandBitmap(outW: Int, outH: Int): Pair<IntArray, Bitmap> {
        val needed = outW * outH
        var pixels = handPixelBuffer
        if (pixels == null || pixels.size != needed) {
            pixels = IntArray(needed)
            handPixelBuffer = pixels
        }
        var bmp = handBitmap
        if (bmp == null || bmp.isRecycled || bmp.width != outW || bmp.height != outH) {
            try { bmp?.recycle() } catch (_: Exception) {}
            bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            handBitmap = bmp
        }
        return pixels to bmp
    }

    private fun handInputSize(width: Int, height: Int): Pair<Int, Int> {
        val targetLongSide = VrHandAcceleratorPolicy.effectiveTargetLongSidePx(
            profile = acceleratorProfile,
            thermalStatus = readThermalStatus(),
        )
        return VrVisionFastYuvLut.scaledSize(width, height, targetLongSide)
    }

    /** Zero-allocation LUT-accelerated YUV_420_888 planes -> upright ARGB_8888 Bitmap. */
    private fun yuvPlanesToOrientedBitmap(
        planes: List<VrVisionYuvPlane>,
        width: Int,
        height: Int,
        rotation: Int,
    ): Bitmap {
        val (sw, sh) = handInputSize(width, height)
        val rotated = rotation == 90 || rotation == 270
        val outW = if (rotated) sh else sw
        val outH = if (rotated) sw else sh
        val (pixels, bmp) = acquireReusableHandBitmap(outW, outH)
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val lut = acquireYuvLut(
            width = width,
            height = height,
            outW = outW,
            outH = outH,
            rotationDegrees = rotation,
            yRowStride = yPlane.rowStride,
            yPixStride = yPlane.pixelStride,
            uRowStride = uPlane.rowStride,
            uPixStride = uPlane.pixelStride,
            vRowStride = vPlane.rowStride,
            vPixStride = vPlane.pixelStride,
            yLimit = yPlane.bytes.size,
            uLimit = uPlane.bytes.size,
            vLimit = vPlane.bytes.size,
        )
        VrVisionFastYuvLut.convertToArgb(
            lut = lut,
            yBytes = yPlane.bytes,
            uBytes = uPlane.bytes,
            vBytes = vPlane.bytes,
            outPixels = pixels,
        )
        bmp.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        return bmp
    }

    /** Fast NV21 -> upright decimated ARGB_8888 Bitmap conversion (reuses buffer + Bitmap). */
    private fun nv21ToOrientedBitmap(
        nv21: ByteArray,
        width: Int,
        height: Int,
        rotation: Int,
    ): Bitmap {
        val (sw, sh) = handInputSize(width, height)
        val rotated = rotation == 90 || rotation == 270
        val outW = if (rotated) sh else sw
        val outH = if (rotated) sw else sh
        val (pixels, bmp) = acquireReusableHandBitmap(outW, outH)
        val frameSize = width * height
        for (sy in 0 until sh) {
            val ySrc = sy * height / sh
            val yRow = ySrc * width
            val uvRow = frameSize + (ySrc shr 1) * width
            for (sx in 0 until sw) {
                val xSrc = sx * width / sw
                val yVal = (nv21[yRow + xSrc].toInt() and 0xFF)
                val uvIdx = uvRow + (xSrc and 1.inv())
                val vVal = (nv21[uvIdx].toInt() and 0xFF) - 128
                val uVal = (nv21[uvIdx + 1].toInt() and 0xFF) - 128
                val r = (yVal + ((1436 * vVal) shr 10)).coerceIn(0, 255)
                val g = (yVal - ((352 * uVal + 731 * vVal) shr 10)).coerceIn(0, 255)
                val b = (yVal + ((1814 * uVal) shr 10)).coerceIn(0, 255)
                val argb = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                val dx: Int
                val dy: Int
                when (rotation) {
                    90 -> { dx = sh - 1 - sy; dy = sx }
                    180 -> { dx = sw - 1 - sx; dy = sh - 1 - sy }
                    270 -> { dx = sy; dy = sw - 1 - sx }
                    else -> { dx = sx; dy = sy }
                }
                pixels[dy * outW + dx] = argb
            }
        }
        bmp.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        return bmp
    }

    private fun posePayload(pose: Pose): Map<String, Any> {
        val points = pose.allPoseLandmarks.sortedBy { it.landmarkType }.map { landmark ->
            val point = landmark.position3D
            require(point.x.isFinite() && point.y.isFinite() && point.z.isFinite() &&
                landmark.inFrameLikelihood.isFinite() && landmark.inFrameLikelihood in 0f..1f)
            mapOf<String, Any>(
                "type" to landmark.landmarkType,
                "x" to point.x.toDouble(), "y" to point.y.toDouble(), "z" to point.z.toDouble(),
                "inFrameLikelihood" to landmark.inFrameLikelihood.toDouble(),
            )
        }
        return mapOf("status" to "ok", "present" to points.isNotEmpty(), "landmarks" to points,
            "depthSpace" to "model_relative_pixels_not_meters")
    }

    private fun markerPayload(barcodes: List<Barcode>): List<Map<String, Any>> = barcodes.mapNotNull { code ->
        val value = code.rawValue ?: return@mapNotNull null
        // Pairing invitations, arbitrary URLs and all other QR content never
        // leave this backend. Do not log rawValue, accepted or rejected.
        if (!PUBLIC_MARKER.matches(value)) return@mapNotNull null
        val corners = code.cornerPoints ?: return@mapNotNull null
        if (corners.size != 4) return@mapNotNull null
        mapOf<String, Any>("rawValue" to value, "corners" to corners.map {
            mapOf("x" to it.x.toDouble(), "y" to it.y.toDouble())
        })
    }.take(MAX_MARKERS)

    private fun detectorError(reason: String): Map<String, Any> = mapOf(
        "status" to "error", "reason" to reason, "present" to false,
        "landmarks" to emptyList<Map<String, Any>>(),
    )

    private fun taskFinished(request: Analysis) {
        request.remaining--
        if (request.remaining > 0) return
        val poseOk = !request.frame.detectPose || request.pose["status"] == "ok"
        val markerOk = !request.frame.detectMarker || request.markerStatus == "ok"
        val handsOk = !request.frame.detectHands || request.handsStatus == "ok"
        val anyOk = (request.frame.detectPose && poseOk) ||
            (request.frame.detectMarker && markerOk) ||
            (request.frame.detectHands && handsOk)
        val status = when {
            !isCurrent(request) || request.timedOut.get() -> cancellationStatus(request)
            poseOk && markerOk && handsOk -> "ok"
            anyOk -> "partial"
            else -> "inference_error"
        }
        val payload = if (isCurrent(request) && !request.timedOut.get()) basePayload(request, status).apply {
            put("pose", request.pose)
            put("markerStatus", request.markerStatus)
            put("markers", request.markers)
            put("handsStatus", request.handsStatus)
            put("hands", request.hands)
            request.handsError?.let { put("handsError", it) }
        } else emptyPayload(request, status)
        finish(request, payload)
    }

    private fun basePayload(request: Analysis, status: String): MutableMap<String, Any> = mutableMapOf(
        "schemaVersion" to 1,
        "sourceId" to request.frame.sourceId,
        "captureSequence" to request.frame.sequence,
        "status" to status,
        "source" to "mlkit_native",
        "inputLayout" to request.frame.inputLayout,
        "nv21PackingMs" to request.nv21PackingMs,
        "inferenceMs" to (SystemClock.elapsedRealtimeNanos() - request.startedNs) / 1_000_000.0,
        "inputWidth" to request.frame.width, "inputHeight" to request.frame.height,
        "imageWidth" to request.frame.imageWidth, "imageHeight" to request.frame.imageHeight,
        "rotationDegrees" to request.frame.rotation,
        "coordinateSpace" to "rotation_corrected_input_pixels",
        "mirrored" to false, "metricPoseReady" to false, "frameMappingKnown" to false,
    )

    private fun emptyPayload(request: Analysis, status: String, reason: String = status): Map<String, Any> =
        basePayload(request, status).apply {
            put("reason", reason)
            put("pose", mapOf("status" to status, "present" to false,
                "landmarks" to emptyList<Map<String, Any>>()))
            put("markerStatus", status)
            put("markers", emptyList<Map<String, Any>>())
            put("handsStatus", status)
            put("hands", emptyList<Map<String, Any>>())
        }

    private fun thermalBackoffPayload(request: Analysis, thermalStatus: Int): Map<String, Any> =
        emptyPayload(request, "thermal_backoff").toMutableMap().apply {
            put("thermalStatus", thermalStatus)
            put("retryAfterMs", VrVisionThermalPolicy.RETRY_AFTER_MS)
        }

    private fun readThermalStatus(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            powerManager?.currentThermalStatus?.takeIf { it in 0..6 }
        } catch (_: RuntimeException) { null }
    }

    private fun finish(request: Analysis, payload: Map<String, Any>) {
        if (activeOnWorker === request) activeOnWorker = null
        pending.compareAndSet(request, null)
        request.timeout?.let { main.removeCallbacks(it) }
        val timedOut = request.timedOut.get()
        if (timedOut && isCurrent(request) && VrHandAcceleratorPolicy.retryOnCpu(
                handDelegateMode, request.frame.detectHands,
                request.frame.detectPose, request.frame.detectMarker,
            )) {
            // Repeated GPU initialization can exceed the deadline on busy mobile
            // GPUs. Discard the late result and let the next fresh frame use CPU.
            handGpuFallbackApplied = true
            android.util.Log.w("VrVisionInference", "GPU hand timeout; next frame uses CPU")
        }
        if (resetWhenIdle || !isCurrent(request) || timedOut) closeDetectors()
        reply(request, payload)
    }

    private fun reply(request: Analysis, payload: Map<String, Any>) {
        main.post {
            if (!request.replied.compareAndSet(false, true)) return@post
            request.result.success(if (!isCurrent(request))
                emptyPayload(request, if (disposed) "disposed" else "paused") else payload)
        }
    }

    private fun isCurrent(request: Analysis) =
        !disposed && foreground && request.generation == generation.get()

    private fun cancellationStatus(request: Analysis) = when {
        disposed -> "disposed"
        request.timedOut.get() -> "timeout"
        else -> "paused"
    }

    private fun errorCode(error: Exception?) = when {
        error is MlKitException && error.errorCode == MlKitException.UNAVAILABLE -> "model_unavailable"
        else -> "detector_failed"
    }

    private fun submit(operation: () -> Unit): Boolean = try {
        ensureWorker().execute(operation)
        true
    } catch (_: RejectedExecutionException) { false }

    private fun submitIfRunning(operation: () -> Unit): Boolean {
        val current = synchronized(this) { lazyWorker } ?: return false
        return try {
            current.execute(operation)
            true
        } catch (_: RejectedExecutionException) { false }
    }

    fun onResume() { if (!disposed) foreground = true }

    fun onPause() {
        foreground = false
        cancel("paused")
    }

    private fun cancel(status: String) {
        generation.incrementAndGet()
        pending.get()?.let { request ->
            request.timeout?.let { main.removeCallbacks(it) }
            reply(request, emptyPayload(request, status))
        }
        submitIfRunning {
            resetWhenIdle = true
            if (activeOnWorker == null) closeDetectors()
        }
    }

    private fun closeDetectors() {
        try { poseDetector?.close() } catch (_: Exception) {}
        try { markerDetector?.close() } catch (_: Exception) {}
        try { handLandmarker?.close() } catch (_: Exception) {}
        try { handBitmap?.recycle() } catch (_: Exception) {}
        poseDetector = null
        markerDetector = null
        handLandmarker = null
        handBitmap = null
        handPixelBuffer = null
        yPlaneScratch = null
        uPlaneScratch = null
        vPlaneScratch = null
        cachedYuvLut = null
        handSourceKey = null
        lastHandTimestampMs = 0L
        handDelegateMode = "uninitialized"
        poseSourceKey = null
        poseExecutionVerified = false
        markerExecutionVerified = false
        handExecutionVerified = false
        resetWhenIdle = false
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        foreground = false
        generation.incrementAndGet()
        pending.getAndSet(null)?.let { request ->
            request.timeout?.let { main.removeCallbacks(it) }
            reply(request, emptyPayload(request, "disposed"))
        }
        channel.setMethodCallHandler(null)
        val current = synchronized(this) {
            val w = lazyWorker
            lazyWorker = null
            w
        }
        if (current != null) {
            val closedOnWorker = try {
                current.execute {
                    closeDetectors()
                    current.shutdown()
                }
                true
            } catch (_: RejectedExecutionException) { false }
            if (!closedOnWorker) current.shutdown()
        }
    }
}

/** Caller-owned copies of Android YUV_420_888 planes in Y, U, V order. */
internal data class VrVisionYuvPlane(
    val bytes: ByteArray,
    val rowStride: Int,
    val pixelStride: Int,
)

/** Pure layout validation/packing; packing runs only on the inference worker. */
internal object VrVisionYuv420 {
    fun parsePlanes(value: Any?, width: Int, height: Int, maxPixels: Int): List<VrVisionYuvPlane> {
        val values = value as? List<*> ?: throw IllegalArgumentException("invalid_yuv_planes")
        require(values.size == 3) { "invalid_yuv_plane_count" }
        var totalBytes = 0L
        val planes = values.mapIndexed { index, raw ->
            val plane = raw as? Map<*, *> ?: throw IllegalArgumentException("invalid_yuv_plane")
            val bytes = plane["bytes"] as? ByteArray
                ?: throw IllegalArgumentException("invalid_yuv_plane_bytes")
            fun positiveInt(key: String): Int {
                val number = when (val item = plane[key]) {
                    is Int -> item.toLong()
                    is Long -> item
                    else -> throw IllegalArgumentException("invalid_yuv_stride")
                }
                require(number in 1..(maxPixels.toLong() * 2)) { "invalid_yuv_stride" }
                return number.toInt()
            }
            val rowStride = positiveInt("bytesPerRow")
            val pixelStride = positiveInt("bytesPerPixel")
            // Android guarantees Y pixelStride=1; U/V are equal and may be
            // planar or semiplanar. No guess based on buffer length is safe.
            require(pixelStride == 1 || (index != 0 && pixelStride == 2)) {
                "invalid_yuv_pixel_stride"
            }
            val columns = if (index == 0) width else width / 2
            val rows = if (index == 0) height else height / 2
            val rowBytes = (columns - 1L) * pixelStride + 1
            val lastByte = (rows - 1L) * rowStride + rowBytes - 1
            require(rowStride >= rowBytes && lastByte < bytes.size.toLong() &&
                bytes.size.toLong() <= maxPixels.toLong() * 2) { "invalid_yuv_plane_length" }
            totalBytes += bytes.size
            VrVisionYuvPlane(bytes, rowStride, pixelStride)
        }
        require(planes[1].rowStride == planes[2].rowStride &&
            planes[1].pixelStride == planes[2].pixelStride) { "invalid_yuv_chroma_layout" }
        require(totalBytes <= maxPixels.toLong() * 4) { "invalid_yuv_total_length" }
        return planes
    }

    fun packNv21(planes: List<VrVisionYuvPlane>, width: Int, height: Int): ByteArray {
        val output = ByteArray(width * height * 3 / 2)
        val y = planes[0]
        // The final row need not contain trailing padding. Copy only pixels.
        for (row in 0 until height) {
            y.bytes.copyInto(output, row * width, row * y.rowStride, row * y.rowStride + width)
        }
        val u = planes[1]
        val v = planes[2]
        var writeIndex = width * height
        for (row in 0 until height / 2) {
            val uOffset = row * u.rowStride
            val vOffset = row * v.rowStride
            for (column in 0 until width / 2) {
                // NV21 is VU, whereas YUV_420_888 exposes planes Y, U, V.
                output[writeIndex++] = v.bytes[vOffset + column * v.pixelStride]
                output[writeIndex++] = u.bytes[uOffset + column * u.pixelStride]
            }
        }
        return output
    }
}

/** Android's public thermal severity values, independent of a device fixture. */
internal object VrVisionThermalPolicy {
    const val SEVERE = 3 // PowerManager.THERMAL_STATUS_SEVERE (API29).
    const val MODERATE = 2 // PowerManager.THERMAL_STATUS_MODERATE (API29).
    const val RETRY_AFTER_MS = 10_000L

    // Unknown/API<29 is not a fabricated healthy reading. The caller reports
    // availability separately; normal frame/rate budgets still apply.
    fun shouldBackOff(status: Int?) = status != null && status in SEVERE..6
}

/**
 * Pure JVM-testable precomputed lookup-table YUV420 -> oriented ARGB_8888
 * converter for real-time hand tracking (zero per-pixel divisions or rotation
 * branches in the hot loop).
 */
internal object VrVisionFastYuvLut {
    class Table(
        val width: Int,
        val height: Int,
        val outW: Int,
        val outH: Int,
        val rotationDegrees: Int,
        val yRowStride: Int,
        val yPixStride: Int,
        val uRowStride: Int,
        val uPixStride: Int,
        val vRowStride: Int,
        val vPixStride: Int,
        val yIndices: IntArray,
        val uIndices: IntArray,
        val vIndices: IntArray,
    ) {
        fun matches(
            w: Int,
            h: Int,
            ow: Int,
            oh: Int,
            rot: Int,
            yRs: Int,
            yPs: Int,
            uRs: Int,
            uPs: Int,
            vRs: Int,
            vPs: Int,
        ): Boolean =
            width == w && height == h && outW == ow && outH == oh &&
                rotationDegrees == rot &&
                yRowStride == yRs && yPixStride == yPs &&
                uRowStride == uRs && uPixStride == uPs &&
                vRowStride == vRs && vPixStride == vPs
    }

    // Fit the calibrated input budget without rounding a 720px source down
    // to 180px when the thermal policy actually permits 208px.
    fun scaledSize(width: Int, height: Int, targetLongSidePx: Int): Pair<Int, Int> {
        val longest = maxOf(width, height)
        val target = minOf(longest, targetLongSidePx.coerceIn(160, 480))
        fun fit(value: Int) = ((value.toLong() * target + longest / 2) / longest).toInt().coerceAtLeast(1)
        return fit(width) to fit(height)
    }

    fun buildTable(
        width: Int,
        height: Int,
        outW: Int,
        outH: Int,
        rotationDegrees: Int,
        yRowStride: Int,
        yPixStride: Int,
        uRowStride: Int,
        uPixStride: Int,
        vRowStride: Int,
        vPixStride: Int,
        yLimit: Int,
        uLimit: Int,
        vLimit: Int,
    ): Table {
        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val orientedW = if (rotated) height else width
        val orientedH = if (rotated) width else height
        val count = outW * outH
        val yIndices = IntArray(count)
        val uIndices = IntArray(count)
        val vIndices = IntArray(count)
        var dst = 0
        for (oy in 0 until outH) {
            val vy = (oy * orientedH) / outH
            for (ox in 0 until outW) {
                val vx = (ox * orientedW) / outW
                val sx: Int
                val sy: Int
                when (rotationDegrees) {
                    90 -> {
                        sx = vy
                        sy = height - 1 - vx
                    }
                    180 -> {
                        sx = width - 1 - vx
                        sy = height - 1 - vy
                    }
                    270 -> {
                        sx = width - 1 - vy
                        sy = vx
                    }
                    else -> {
                        sx = vx
                        sy = vy
                    }
                }
                val csx = sx.coerceIn(0, width - 1)
                val csy = sy.coerceIn(0, height - 1)
                val yIdx = csy * yRowStride + csx * yPixStride
                val uvX = csx shr 1
                val uvY = csy shr 1
                val uIdx = uvY * uRowStride + uvX * uPixStride
                val vIdx = uvY * vRowStride + uvX * vPixStride
                yIndices[dst] = if (yIdx in 0 until yLimit) yIdx else -1
                uIndices[dst] = if (uIdx in 0 until uLimit) uIdx else -1
                vIndices[dst] = if (vIdx in 0 until vLimit) vIdx else -1
                dst++
            }
        }
        return Table(
            width = width,
            height = height,
            outW = outW,
            outH = outH,
            rotationDegrees = rotationDegrees,
            yRowStride = yRowStride,
            yPixStride = yPixStride,
            uRowStride = uRowStride,
            uPixStride = uPixStride,
            vRowStride = vRowStride,
            vPixStride = vPixStride,
            yIndices = yIndices,
            uIndices = uIndices,
            vIndices = vIndices,
        )
    }

    fun convertToArgb(
        lut: Table,
        yBytes: ByteArray,
        uBytes: ByteArray,
        vBytes: ByteArray,
        outPixels: IntArray,
    ) {
        val yIdx = lut.yIndices
        val uIdx = lut.uIndices
        val vIdx = lut.vIndices
        val total = yIdx.size
        for (i in 0 until total) {
            val yi = yIdx[i]
            val ui = uIdx[i]
            val vi = vIdx[i]
            val yVal = if (yi >= 0) (yBytes[yi].toInt() and 0xFF) else 0
            val uVal = (if (ui >= 0) (uBytes[ui].toInt() and 0xFF) else 128) - 128
            val vVal = (if (vi >= 0) (vBytes[vi].toInt() and 0xFF) else 128) - 128
            val yC = (yVal - 16).coerceAtLeast(0) * 1192
            val r = ((yC + 1634 * vVal) shr 10).coerceIn(0, 255)
            val g = ((yC - 833 * vVal - 400 * uVal) shr 10).coerceIn(0, 255)
            val b = ((yC + 2066 * uVal) shr 10).coerceIn(0, 255)
            outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}

/**
 * Hardware-verified ML accelerator profile for Snapdragon Hexagon NPU / QNN
 * (Qualcomm AI Hub LiteRT readiness) & adaptive hand-tracking resolution.
 */
internal data class VrHandAcceleratorProfile(
    val socManufacturer: String,
    val socModel: String,
    val hasQualcommHexagonNpu: Boolean,
    val hasQnnHtpRuntime: Boolean,
    val hasBundledQnnModel: Boolean,
    val preferredBackend: String,
    val targetLongSidePx: Int,
)

internal object VrHandAcceleratorPolicy {
    // A mixed request may be waiting on ML Kit, not the hand delegate.
    fun retryOnCpu(delegate: String, hands: Boolean, pose: Boolean, marker: Boolean): Boolean =
        delegate == "gpu" && hands && !pose && !marker

    private val FLAGSHIP_SNAPDRAGON_PREFIXES = listOf("SM8750", "SM8650", "SM8550", "SM8475", "SM8450")

    fun resolvePolicy(
        socManufacturer: String,
        socModel: String,
        hasQnnHtpLib: Boolean,
        hasCdsprpcLib: Boolean,
        hasBundledQnnModel: Boolean,
    ): VrHandAcceleratorProfile {
        val makerUpper = socManufacturer.uppercase()
        val modelUpper = socModel.uppercase()
        val isQualcomm = makerUpper.contains("QTI") || makerUpper.contains("QUALCOMM") ||
            modelUpper.startsWith("SM") || modelUpper.startsWith("SDM")
        val hasHexagon = isQualcomm && (hasQnnHtpLib || hasCdsprpcLib)
        val isFlagshipSnapdragon = FLAGSHIP_SNAPDRAGON_PREFIXES.any { modelUpper.startsWith(it) }
        val preferred = when {
            hasQnnHtpLib && hasBundledQnnModel -> "qualcomm_qnn_htp_npu"
            isFlagshipSnapdragon && hasHexagon -> "mediapipe_gpu_adreno_qnn_ready"
            isQualcomm -> "mediapipe_gpu_adreno"
            else -> "mediapipe_gpu_or_xnnpack"
        }
        val targetPx = when {
            isFlagshipSnapdragon -> 320
            isQualcomm -> 288
            else -> 240
        }
        return VrHandAcceleratorProfile(
            socManufacturer = socManufacturer,
            socModel = socModel,
            hasQualcommHexagonNpu = hasHexagon,
            hasQnnHtpRuntime = hasQnnHtpLib,
            hasBundledQnnModel = hasBundledQnnModel,
            preferredBackend = preferred,
            targetLongSidePx = targetPx,
        )
    }

    fun effectiveTargetLongSidePx(
        profile: VrHandAcceleratorProfile,
        thermalStatus: Int?,
    ): Int {
        if (thermalStatus != null && thermalStatus >= VrVisionThermalPolicy.MODERATE) {
            return minOf(profile.targetLongSidePx, 208)
        }
        return profile.targetLongSidePx
    }

    fun probeRuntime(context: Context? = null): VrHandAcceleratorProfile {
        val maker = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else Build.HARDWARE
        val model = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.BOARD
        val hasQnnHtp = listOf(
            "/vendor/lib64/libQnnHtp.so",
            "/system/vendor/lib64/libQnnHtp.so",
            "/odm/lib64/libQnnHtp.so",
        ).any { java.io.File(it).exists() }
        val hasCdsprpc = listOf(
            "/vendor/lib64/libcdsprpc.so",
            "/system/vendor/lib64/libcdsprpc.so",
        ).any { java.io.File(it).exists() }
        val hasBundledQnn = try {
            context?.assets?.list("")?.contains("hand_landmarker_qnn.tflite") == true
        } catch (_: Exception) {
            false
        }
        return resolvePolicy(
            socManufacturer = maker ?: "unknown",
            socModel = model ?: "unknown",
            hasQnnHtpLib = hasQnnHtp,
            hasCdsprpcLib = hasCdsprpc,
            hasBundledQnnModel = hasBundledQnn,
        )
    }
}
