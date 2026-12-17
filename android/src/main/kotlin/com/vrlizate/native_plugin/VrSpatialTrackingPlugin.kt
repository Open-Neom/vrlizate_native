package com.vrlizate.native_plugin

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.view.Surface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.Build
import android.util.Log
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.LightEstimate
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.view.TextureRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground-only, optional visual-inertial head pose. No images leave ARCore.
 *
 * Coordinates: ARCore's right-handed local world, metres, +Y up. The quaternion
 * is XYZW from Camera.getDisplayOrientedPose(): +X is screen-right, +Y screen-up,
 * and the camera looks along -Z. The world origin is session-local and may change
 * after restarting/relocalizing; callers must establish their own local origin.
 * Android displayRotation is Surface.ROTATION_0/90/180/270 = 0/1/2/3, not degrees.
 *
 * Non-tracking events deliberately omit position/orientation. A stale or zero pose
 * must never be interpreted as measured head motion. Emission timestamps use the
 * Android monotonic elapsedRealtimeNanos clock; frameTimestampNs is ARCore's frame
 * timestamp. This is head tracking, not body/hand inference or an AR depth feed.
 */
class VrSpatialTrackingPlugin(
    private val activity: Activity,
    messenger: BinaryMessenger,
    private val textureRegistry: TextureRegistry? = null,
    private val visionInference: VrVisionInferencePlugin? = null,
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler {
    private val main = Handler(Looper.getMainLooper())
    private var lazyThread: HandlerThread? = null
    private var lazyWorker: Handler? = null
    private val generation = AtomicLong(0)

    @Synchronized
    private fun ensureWorker(): Handler? {
        if (disposed) return null
        lazyWorker?.let { return it }
        val t = HandlerThread("VRlizateSpatialTracking").apply { start() }
        val h = Handler(t.looper)
        lazyThread = t
        lazyWorker = h
        return h
    }

    @Synchronized
    private fun activeWorker(): Handler? = lazyWorker
    private val methods = MethodChannel(messenger, "vrlizate/spatial_tracking")
    private val events = EventChannel(messenger, "vrlizate/spatial_tracking/poses")
    private var sink: EventChannel.EventSink? = null // Main-thread only.
    private var foreground = false // Main-thread only; resume never starts camera.
    private var calibrationQueryPending = false // Main-thread only; at most one metadata query.
    @Volatile private var disposed = false
    @Volatile private var geometry = DisplayGeometry(0, 1, 1)

    // All Session/EGL objects belong exclusively to the worker thread.
    private val powerManager = activity.applicationContext
        .getSystemService(Context.POWER_SERVICE) as? PowerManager
    private var session: Session? = null
    private var egl: OffscreenCameraContext? = null
    private var poll: Runnable? = null
    private var lastFrameNs = 0L
    private var lastEnvTelemetryNs = 0L
    private val handBudget = VrArCoreHandBudget()
    private var activePlanesEnabled = false
    private var activeDepthEnabled = false
    private var activeLightEnabled = false
    private var activeHandsEnabled = false
    private var activePassthroughTextureEnabled = false
    private var passthroughTextureEntry: TextureRegistry.SurfaceTextureEntry? = null
    private var passthroughSurface: Surface? = null
    private var lastState = ""
    private var lastReason = ""

    init {
        methods.setMethodCallHandler(this)
        events.setStreamHandler(this)
        updateDisplayGeometry()
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (disposed) {
            result.error("disposed", "Spatial tracking is detached", null)
            return
        }
        when (call.method) {
            "availability" -> checkAvailability { result.success(availabilityMap(it)) }
            "cameraCalibration" -> queryCameraCalibration(call, result)
            "start" -> start(call, result)
            "stop" -> stop("requested") { result.success(null) }
            else -> result.notImplemented()
        }
    }

    override fun onListen(arguments: Any?, eventSink: EventChannel.EventSink) {
        sink = eventSink
    }

    override fun onCancel(arguments: Any?) {
        sink = null
        stop("listener_cancelled")
    }

    fun onResume() {
        foreground = true
        updateDisplayGeometry()
        // The Flutter caller must explicitly opt in again after a lifecycle pause.
    }

    fun onPause() {
        foreground = false
        stop("activity_paused")
    }

    @Suppress("DEPRECATION")
    fun updateDisplayGeometry() {
        val display = activity.windowManager.defaultDisplay
        val size = android.graphics.Point()
        display.getRealSize(size)
        geometry = DisplayGeometry(display.rotation, size.x.coerceAtLeast(1), size.y.coerceAtLeast(1))
    }

    private fun checkAvailability(callback: (ArCoreApk.Availability) -> Unit) {
        // Queries support/install state only. Never calls requestInstall().
        try {
            ArCoreApk.getInstance().checkAvailabilityAsync(activity) { availability ->
                main.post { callback(availability) }
            }
        } catch (_: Exception) {
            main.post { callback(ArCoreApk.Availability.UNKNOWN_ERROR) }
        }
    }

    private fun availabilityMap(value: ArCoreApk.Availability): Map<String, Any> {
        val cameraCapabilities = readCameraCapabilities()
        // Camera IDs/facing describe hardware, never a user/device identifier.
        // Reporting groups is not a claim that this plugin can operate them.
        Log.i("VrSpatialCapabilities", "cameraOwnership=exclusive; sharedCameraImplemented=false; " +
            "concurrentCameraImplemented=false; sdk=${Build.VERSION.SDK_INT}; " +
            "wifiRttSupported=${cameraCapabilities["wifiRttSupported"]}; " +
            "bluetoothLeSupported=${cameraCapabilities["bluetoothLeSupported"]}; " +
            "uwbSupported=${cameraCapabilities["uwbSupported"]}; " +
            "gyroscopePresent=${cameraCapabilities["gyroscopePresent"]}; " +
            "accelerometerPresent=${cameraCapabilities["accelerometerPresent"]}; " +
            "rfSensingImplemented=false; rangingBackendImplemented=false; " +
            "status=${cameraCapabilities["cameraCapabilityStatus"]}; " +
            "concurrentCameraIds=${cameraCapabilities["concurrentCameraIds"]}; " +
            "cameraDevices=${cameraCapabilities["cameraDevices"]}")
        return mapOf(
            "supported" to value.isSupported,
            "installed" to (value == ArCoreApk.Availability.SUPPORTED_INSTALLED),
            "reason" to when (value) {
                ArCoreApk.Availability.SUPPORTED_INSTALLED -> "available"
                ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> "arcore_not_installed"
                ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD -> "arcore_update_required"
                ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> "device_not_supported"
                ArCoreApk.Availability.UNKNOWN_CHECKING -> "availability_checking"
                ArCoreApk.Availability.UNKNOWN_TIMED_OUT -> "availability_timed_out"
                else -> "availability_unknown"
            },
        ) + cameraCapabilities
    }

    private fun readCameraCapabilities(): Map<String, Any> {
        val capabilities = mutableMapOf<String, Any>(
            "androidApiLevel" to Build.VERSION.SDK_INT,
            "cameraOwnership" to if (visionInference != null) "unified_arcore_mr" else "exclusive",
            "sharedCameraImplemented" to (visionInference != null),
            "concurrentCameraImplemented" to false,
            "concurrentCameraQuerySupported" to (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R),
            "concurrentCameraIds" to emptyList<List<String>>(),
            "cameraDevices" to emptyList<Map<String, Any>>(),
            "cameraCapabilityStatus" to "unavailable",
            "rfSensingImplemented" to false,
            "rangingBackendImplemented" to false,
            "cameraCalibrationMetadataImplemented" to true,
            "frameCalibrationImplemented" to false,
        )
        val packageManager = activity.packageManager
        capabilities["wifiRttSupported"] = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)
        capabilities["bluetoothLeSupported"] = packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        // The public constant was added in API 34; earlier versions can query
        // the same feature name without invoking a newer framework field.
        val uwbFeature = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            PackageManager.FEATURE_UWB else "android.hardware.uwb"
        capabilities["uwbSupported"] = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            packageManager.hasSystemFeature(uwbFeature)
        val sensors = activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        capabilities["gyroscopePresent"] = sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
        capabilities["accelerometerPresent"] = sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
        try {
            val manager = activity.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return capabilities
            capabilities["cameraDevices"] = manager.cameraIdList.map { id ->
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                val entry = mutableMapOf<String, Any>(
                    "id" to id,
                    "lensFacing" to when (facing) {
                        CameraCharacteristics.LENS_FACING_BACK -> "back"
                        CameraCharacteristics.LENS_FACING_FRONT -> "front"
                        CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                        else -> "unknown"
                    },
                )
                chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.let { focals ->
                    val valid = focals.filter { it.isFinite() && it > 0 }
                    if (valid.isNotEmpty()) {
                        val minFocal = valid.minOrNull()!!.toDouble()
                        entry["minFocalLengthMm"] = minFocal
                        chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let { phys ->
                            if (phys.width.isFinite() && phys.width > 0) {
                                val fovDeg = Math.toDegrees(2.0 * kotlin.math.atan(phys.width.toDouble() / (2.0 * minFocal)))
                                entry["estimatedHorizontalFovDeg"] = fovDeg
                                entry["isUltraWideOrFisheye"] = fovDeg >= 95.0
                            }
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { range ->
                        if (range.lower.isFinite() && range.upper.isFinite()) {
                            entry["minZoomRatio"] = range.lower.toDouble()
                            entry["maxZoomRatio"] = range.upper.toDouble()
                        }
                    }
                } else {
                    chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)?.let { maxZ ->
                        if (maxZ.isFinite() && maxZ >= 1f) {
                            entry["minZoomRatio"] = 1.0
                            entry["maxZoomRatio"] = maxZ.toDouble()
                        }
                    }
                }
                entry
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                capabilities["concurrentCameraIds"] = manager.concurrentCameraIds
                    .map { it.sorted() }.sortedBy { it.joinToString(",") }
            }
            capabilities["cameraCapabilityStatus"] = "available"
        } catch (_: SecurityException) {
            capabilities["cameraCapabilityStatus"] = "permission_required"
        } catch (_: Exception) {
            capabilities["cameraCapabilityStatus"] = "query_failed"
        }
        return capabilities
    }

    /**
     * Read static Camera2 metadata without opening a camera or requesting permission.
     * This is not K for an active CameraX/ARCore frame: crop, distortion correction,
     * zoom, stabilization, rotation and physical-camera selection remain unknown.
     */
    private fun queryCameraCalibration(call: MethodCall, result: MethodChannel.Result) {
        val arguments = call.arguments
        if (arguments != null && arguments !is Map<*, *>) {
            result.error("invalid_arguments", "Expected an optional cameraId map", null)
            return
        }
        val requested = (arguments as? Map<*, *>)?.get("cameraId")
        if (requested != null && (requested !is String || requested.isBlank())) {
            result.error("invalid_camera_id", "cameraId must be a non-empty string", null)
            return
        }
        if (calibrationQueryPending) {
            result.error("busy", "A camera metadata query is already pending", null)
            return
        }
        calibrationQueryPending = true
        val posted = ensureWorker()?.post {
            val metadata = if (!disposed) readCameraCalibration(requested as? String) else null
            main.post {
                calibrationQueryPending = false
                if (disposed || metadata == null) {
                    result.error("disposed", "Spatial tracking is detached", null)
                } else {
                    result.success(metadata)
                }
            }
        } == true
        if (!posted) {
            calibrationQueryPending = false
            result.error("disposed", "Spatial tracking worker is unavailable", null)
        }
    }

    private fun readCameraCalibration(requestedId: String?): Map<String, Any> {
        val permissionGranted = activity.checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val metadata = mutableMapOf<String, Any>(
            "schemaVersion" to 1,
            "androidApiLevel" to Build.VERSION.SDK_INT,
            "source" to "android_camera2_characteristics",
            "quality" to "vendor_static_unverified",
            "status" to "unavailable",
            "reason" to "camera_manager_unavailable",
            "cameraPermissionGranted" to permissionGranted,
            "opensCamera" to false,
            "frameMappingKnown" to false,
            "previewCalibrationVerified" to false,
            "metricPoseReady" to false,
            "poseImplemented" to false,
            "activePhysicalCameraKnown" to false,
            "streamCombinationsValidated" to false,
            "requiredFrameMetadata" to listOf(
                "cameraIdAndActivePhysicalCameraId", "imageSizeAndCropRect", "sensorTimestamp",
                "sensorToBufferTransform", "rotationAndMirroring", "zoomRatioAndCropRegion",
                "distortionCorrectionMode", "stabilizationTransform", "sensorPixelMode",
            ),
            "cameras" to emptyList<Map<String, Any>>(),
        )
        try {
            val manager = activity.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return metadata
            val publicIds = manager.cameraIdList.toSet()
            val characteristics = mutableMapOf<String, CameraCharacteristics>()
            val parents = mutableMapOf<String, MutableList<String>>()
            for (id in publicIds.sorted()) {
                val camera = manager.getCameraCharacteristics(id)
                characteristics[id] = camera
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    for (physicalId in camera.physicalCameraIds) {
                        parents.getOrPut(physicalId) { mutableListOf() }.add(id)
                    }
                }
            }
            val ids = (publicIds + parents.keys).sorted()
            if (requestedId != null && requestedId !in ids) {
                metadata["status"] = "unknown_camera_id"
                metadata["reason"] = "camera_id_not_advertised"
                return metadata
            }
            if (ids.isEmpty()) {
                metadata["status"] = "no_cameras"
                metadata["reason"] = "no_camera_ids_advertised"
                return metadata
            }
            metadata["cameras"] = ids.filter { requestedId == null || it == requestedId }.map { id ->
                try {
                    describeCameraCalibration(
                        id, characteristics[id] ?: manager.getCameraCharacteristics(id),
                        id in publicIds, parents[id]?.sorted() ?: emptyList(), permissionGranted,
                    )
                } catch (_: SecurityException) {
                    mapOf("id" to id, "cameraId" to id, "name" to "Camera $id", "status" to "permission_required")
                } catch (_: Exception) {
                    mapOf("id" to id, "cameraId" to id, "name" to "Camera $id", "status" to "query_failed")
                }
            }
            metadata["status"] = "metadata_only"
            metadata["reason"] = "static_metadata_not_frame_calibration"
        } catch (_: SecurityException) {
            metadata["status"] = "permission_required"
            metadata["reason"] = "camera_metadata_permission_required"
        } catch (_: Exception) {
            metadata["status"] = "query_failed"
            metadata["reason"] = "camera_metadata_query_failed"
        }
        return metadata
    }

    private fun describeCameraCalibration(
        id: String,
        camera: CameraCharacteristics,
        isPublicId: Boolean,
        logicalParentIds: List<String>,
        permissionGranted: Boolean,
    ): Map<String, Any> {
        val data = mutableMapOf<String, Any>(
            "id" to id,
            "cameraId" to id,
            "name" to "Camera $id",
            "isPublicCameraId" to isPublicId,
            "logicalParentCameraIds" to logicalParentIds,
            "status" to "metadata_only",
            "source" to "android_camera2_characteristics",
            "quality" to "vendor_static_unverified",
            "frameMappingKnown" to false,
            "previewCalibrationVerified" to false,
            "metricPoseReady" to false,
            "sensorPixelMode" to "default_metadata_not_active_capture_result",
            "lensFacing" to when (camera.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                else -> "unknown"
            },
        )
        camera.get(CameraCharacteristics.SENSOR_ORIENTATION)?.let { data["sensorOrientationDegrees"] = it }
        camera.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)?.let { data["hardwareLevel"] = it }
        camera.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let {
            data["activeArrayPixels"] = calibrationRect(it)
        }
        camera.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let {
            data["pixelArraySizePixels"] = mapOf("width" to it.width, "height" to it.height)
        }
        camera.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let {
            if (it.width.isFinite() && it.height.isFinite() && it.width > 0 && it.height > 0) {
                // Sensor size is not the physical phone body or marker size.
                data["sensorPhysicalSizeMm"] = mapOf("width" to it.width.toDouble(), "height" to it.height.toDouble())
            }
        }
        camera.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.let { values ->
            if (values.isNotEmpty() && values.all { it.isFinite() && it > 0 }) {
                val focals = values.map { it.toDouble() }
                data["availableFocalLengthsMm"] = focals
                val minFocal = focals.minOrNull()
                val phys = camera.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                if (minFocal != null && phys != null && phys.width.isFinite() && phys.width > 0) {
                    val fovDeg = Math.toDegrees(2.0 * kotlin.math.atan(phys.width.toDouble() / (2.0 * minFocal)))
                    data["estimatedHorizontalFovDeg"] = fovDeg
                    data["isUltraWideOrFisheye"] = fovDeg >= 95.0
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            camera.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { range ->
                if (range.lower.isFinite() && range.upper.isFinite()) {
                    data["minZoomRatio"] = range.lower.toDouble()
                    data["maxZoomRatio"] = range.upper.toDouble()
                }
            }
        } else {
            camera.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)?.let { maxZ ->
                if (maxZ.isFinite() && maxZ >= 1f) {
                    data["minZoomRatio"] = 1.0
                    data["maxZoomRatio"] = maxZ.toDouble()
                }
            }
        }
        val intrinsicSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
        val intrinsic = if (intrinsicSupported && permissionGranted)
            camera.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) else null
        val validIntrinsic = intrinsic != null && intrinsic.size == 5 &&
            intrinsic.all { it.isFinite() } && intrinsic[0] > 0 && intrinsic[1] > 0
        data["intrinsicsStatus"] = when {
            !intrinsicSupported -> "api_unsupported"
            !permissionGranted -> "permission_required"
            intrinsic == null -> "not_reported"
            !validIntrinsic -> "invalid_values"
            else -> "reported_not_frame_calibrated"
        }
        if (validIntrinsic) {
            data["intrinsicCalibration"] = intrinsic!!.map { it.toDouble() }
            data["intrinsicCalibrationOrder"] = listOf("fx", "fy", "cx", "cy", "skew")
            data["intrinsicsCoordinateSystem"] = "pre_correction_active_array_pixels_origin_at_rect_top_left"
            data["intrinsicsSource"] = "android.lens.intrinsicCalibration"
        }
        if (intrinsicSupported) {
            camera.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)?.let {
                data["preCorrectionActiveArrayPixels"] = calibrationRect(it)
            }
        }
        val distortionSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val distortion = if (distortionSupported && permissionGranted)
            camera.get(CameraCharacteristics.LENS_DISTORTION) else null
        val validDistortion = distortion != null && distortion.isNotEmpty() && distortion.all { it.isFinite() }
        data["distortionStatus"] = when {
            !distortionSupported -> "api_unsupported"
            !permissionGranted -> "permission_required"
            distortion == null -> "not_reported"
            !validDistortion -> "invalid_values"
            else -> "reported_android_model"
        }
        if (validDistortion) {
            // Preserve Android order/model; these are not directly an OpenCV D vector.
            data["lensDistortion"] = distortion!!.map { it.toDouble() }
            data["distortionSource"] = "android.lens.distortion"
            data["distortionModel"] = "android_camera2_not_opencv_coefficients"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            data["physicalCameraIds"] = camera.physicalCameraIds.sorted()
            camera.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)?.let {
                data["availableDistortionCorrectionModes"] = it.toList()
            }
        }
        camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.let { streams ->
            fun sizes(values: Array<out android.util.Size>?) = values?.sortedWith(
                compareBy<android.util.Size> { it.width }.thenBy { it.height },
            )?.map { mapOf("width" to it.width, "height" to it.height) } ?: emptyList()
            data["singleOutputSizesPixels"] = mapOf(
                "yuv420888" to sizes(streams.getOutputSizes(ImageFormat.YUV_420_888)),
                "jpeg" to sizes(streams.getOutputSizes(ImageFormat.JPEG)),
                "surfaceTexture" to sizes(streams.getOutputSizes(SurfaceTexture::class.java)),
            )
        }
        return data
    }

    private fun calibrationRect(rect: Rect): Map<String, Int> = mapOf(
        "left" to rect.left, "top" to rect.top, "right" to rect.right, "bottom" to rect.bottom,
        "width" to rect.width(), "height" to rect.height(),
    )

    private fun start(call: MethodCall, result: MethodChannel.Result) {
        if (!foreground) {
            result.success(mapOf("started" to false, "reason" to "activity_not_resumed"))
            return
        }
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            result.success(mapOf("started" to false, "reason" to "camera_permission_required"))
            return
        }
        val enablePlanes = call.argument<Boolean>("enablePlanes") == true
        val enableDepth = call.argument<Boolean>("enableDepth") == true
        val enableLight = call.argument<Boolean>("enableLightEstimation") == true
        val enableHands = call.argument<Boolean>("enableHands") == true
        val enablePassthroughTex = call.argument<Boolean>("enablePassthroughTexture") == true
        updateDisplayGeometry()
        val token = generation.incrementAndGet()
        // Cancel existing work immediately, even while the asynchronous support check runs.
        activeWorker()?.post { closeSession() }
        checkAvailability { availability ->
            if (!isCurrent(token) || !foreground) {
                result.success(mapOf("started" to false, "reason" to "start_cancelled"))
                return@checkAvailability
            }
            if (availability != ArCoreApk.Availability.SUPPORTED_INSTALLED) {
                result.success(mapOf("started" to false, "reason" to availabilityMap(availability)["reason"]!!))
                return@checkAvailability
            }
            // Create Flutter SurfaceTexture on the main thread when requested.
            var createdEntry: TextureRegistry.SurfaceTextureEntry? = null
            var createdSurface: Surface? = null
            if (enablePassthroughTex && textureRegistry != null) {
                try {
                    val entry = textureRegistry.createSurfaceTexture()
                    entry.surfaceTexture().setDefaultBufferSize(1280, 720)
                    createdEntry = entry
                    createdSurface = Surface(entry.surfaceTexture())
                } catch (e: Exception) {
                    Log.w("VrSpatialTracking", "Passthrough SurfaceTexture unavailable: ${e.message}")
                    try { createdEntry?.release() } catch (_: Exception) {}
                    createdEntry = null
                    createdSurface = null
                }
            }
            if (ensureWorker()?.post {
                beginSession(
                    token,
                    result,
                    enablePlanes,
                    enableDepth,
                    enableLight,
                    enableHands,
                    createdEntry,
                    createdSurface,
                )
            } != true) {
                try { createdSurface?.release() } catch (_: Exception) {}
                try { createdEntry?.release() } catch (_: Exception) {}
                result.success(mapOf("started" to false, "reason" to "start_cancelled"))
            }
        }
    }

    private fun beginSession(
        token: Long,
        result: MethodChannel.Result,
        enablePlanes: Boolean,
        enableDepth: Boolean,
        enableLight: Boolean,
        enableHands: Boolean,
        ptEntry: TextureRegistry.SurfaceTextureEntry?,
        ptSurface: Surface?,
    ) {
        if (!isCurrent(token)) {
            try { ptSurface?.release() } catch (_: Exception) {}
            if (ptEntry != null) main.post { try { ptEntry.release() } catch (_: Exception) {} }
            replyStart(result, false, "start_cancelled")
            return
        }
        try {
            closeSession()
            passthroughTextureEntry = ptEntry
            passthroughSurface = ptSurface
            activeHandsEnabled = enableHands && visionInference != null
            activePassthroughTextureEnabled = ptEntry != null && ptSurface != null
            egl = OffscreenCameraContext()
            egl!!.create(ptSurface)
            val ar = Session(activity.applicationContext)
            session = ar
            activePlanesEnabled = enablePlanes
            activeDepthEnabled = enableDepth && ar.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
            activeLightEnabled = enableLight
            val config = Config(ar).apply {
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                focusMode = Config.FocusMode.AUTO
                depthMode = if (activeDepthEnabled) Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED
                planeFindingMode = if (activePlanesEnabled) {
                    Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                } else {
                    Config.PlaneFindingMode.DISABLED
                }
                lightEstimationMode = if (activeLightEnabled) {
                    Config.LightEstimationMode.ENVIRONMENTAL_HDR
                } else {
                    Config.LightEstimationMode.DISABLED
                }
                instantPlacementMode = Config.InstantPlacementMode.DISABLED
            }
            ar.configure(config)
            ar.setCameraTextureName(egl!!.textureId)
            setGeometry(ar)
            ar.resume()
            if (!isCurrent(token)) {
                closeSession()
                replyStart(result, false, "start_cancelled")
                return
            }
            lastFrameNs = 0L
            lastEnvTelemetryNs = 0L
            handBudget.reset()
            lastState = ""
            lastReason = ""
            emit(token, "paused", "initializing", 0L)
            replyStart(
                result,
                true,
                "started",
                token,
                passthroughTextureId = if (activePassthroughTextureEnabled) ptEntry?.id()?.toInt() else null,
            )
            poll = object : Runnable {
                override fun run() {
                    if (!isCurrent(token)) return
                    val startMs = SystemClock.uptimeMillis()
                    if (updatePose(token)) {
                        // Count camera + inference time in the interval, with no catch-up queue.
                        val delay = VrArCoreHandBudget.nextPollDelayMs(
                            SystemClock.uptimeMillis() - startMs,
                        )
                        activeWorker()?.postDelayed(this, delay)
                    }
                }
            }.also { activeWorker()?.postDelayed(it, 34L) }
        } catch (error: Exception) {
            closeSession()
            val reason = failureReason(error)
            emit(token, "error", reason, 0L)
            replyStart(result, false, reason)
        }
    }

    private fun updatePose(token: Long): Boolean {
        val ar = session ?: return false
        return try {
            setGeometry(ar)
            val frame = ar.update()
            if (activePassthroughTextureEnabled) {
                egl?.blitPassthrough()
            }
            val camera = frame.camera
            val state = when (camera.trackingState) {
                TrackingState.TRACKING -> "tracking"
                TrackingState.STOPPED -> "stopped"
                else -> "paused"
            }
            val reason = if (state == "tracking") "none" else camera.trackingFailureReason.name.lowercase()
            if (state == "tracking" && frame.timestamp != 0L && frame.timestamp != lastFrameNs) {
                val pose = camera.displayOrientedPose
                var extras: MutableMap<String, Any>? = null
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val envDue = (nowNs - lastEnvTelemetryNs) >= 250_000_000L
                val nowMs = nowNs / 1_000_000L
                if (envDue) {
                    val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try { powerManager?.currentThermalStatus } catch (_: RuntimeException) { null }
                    } else null
                    handBudget.observe(nowMs, status)
                }
                var detectedHands: List<Map<String, Any>> = emptyList()
                var handsInferenceRan = false
                var handRotDeg = 90
                if (activeHandsEnabled && visionInference != null && handBudget.tryStart(nowMs)) {
                    try {
                        frame.acquireCameraImage().use { camImg ->
                            handRotDeg = when (geometry.rotation) {
                                android.view.Surface.ROTATION_90 -> 0
                                android.view.Surface.ROTATION_180 -> 270
                                android.view.Surface.ROTATION_270 -> 180
                                else -> 90
                            }
                            detectedHands = visionInference.detectHandsFromArCoreImage(camImg, handRotDeg)
                            handsInferenceRan = true
                        }
                    } catch (_: Exception) {
                        // Frame camera image temporarily unavailable while ARCore warms up.
                    }
                }
                val needDepthNow = activeDepthEnabled && (envDue || detectedHands.isNotEmpty())
                var depthGridPayload: Map<String, Any>? = null
                if (needDepthNow) {
                    try {
                        frame.acquireDepthImage16Bits().use { depthImg ->
                            if (detectedHands.isNotEmpty()) {
                                detectedHands = attachArCoreHandDepths(
                                    hands = detectedHands,
                                    depthImg = depthImg,
                                    rotationDegrees = handRotDeg,
                                )
                            }
                            if (envDue) {
                                depthGridPayload = buildDepthTelemetry(depthImg)
                            }
                        }
                    } catch (_: Exception) {
                        // Depth not yet available on this frame.
                    }
                }
                // Always emit "hands" (including emptyList) whenever hand inference
                // ran on this frame so Dart's 180 ms kinematic infiller bridges brief
                // FOV-edge dropouts and expires cleanly instead of freezing 750 ms.
                if (handsInferenceRan) {
                    extras = (extras ?: mutableMapOf()).also {
                        it["hands"] = if (activePassthroughTextureEnabled) {
                            detectedHands.map { hand -> registerPassthroughHand(frame, hand, handRotDeg) }
                        } else detectedHands
                        it["handObservationAgeUs"] = (SystemClock.elapsedRealtimeNanos() - nowNs) / 1000L
                    }
                }
                if (envDue) {
                    lastEnvTelemetryNs = nowNs
                    val env = extras ?: mutableMapOf()
                    handBudget.status?.let { env["thermalStatus"] = it }
                    if (activeHandsEnabled && handBudget.paused(nowMs)) {
                        env["handsStatus"] = "thermal_backoff"
                    }
                    if (activePlanesEnabled) {
                        val planesList = ar.getAllTrackables(Plane::class.java)
                            .filter { it.trackingState == TrackingState.TRACKING && it.subsumedBy == null }
                            .take(10)
                            .map { plane ->
                                val cp = plane.centerPose
                                val yAxis = cp.yAxis
                                mapOf(
                                    "id" to "p_${System.identityHashCode(plane)}",
                                    "isVertical" to (plane.type == Plane.Type.VERTICAL),
                                    "center" to listOf(cp.tx().toDouble(), cp.ty().toDouble(), cp.tz().toDouble()),
                                    "normal" to listOf(yAxis[0].toDouble(), yAxis[1].toDouble(), yAxis[2].toDouble()),
                                    "extentX" to plane.extentX.toDouble(),
                                    "extentZ" to plane.extentZ.toDouble(),
                                )
                            }
                        env["planes"] = planesList
                    }
                    depthGridPayload?.let { env.putAll(it) }
                    if (activeLightEnabled) {
                        val le = frame.lightEstimate
                        if (le.state == LightEstimate.State.VALID) {
                            val dir = le.environmentalHdrMainLightDirection
                            val mainInt = le.environmentalHdrMainLightIntensity
                            val sh = le.environmentalHdrAmbientSphericalHarmonics
                            val maxInt = maxOf(mainInt[0], mainInt[1], mainInt[2], 0.1f)
                            env["lightEstimate"] = mapOf(
                                "valid" to true,
                                "direction" to listOf(dir[0].toDouble(), dir[1].toDouble(), dir[2].toDouble()),
                                "intensity" to maxInt.toDouble().coerceIn(0.15, 3.0),
                                "ambientRgb" to listOf(
                                    (sh.getOrElse(0) { 0.4f } * 0.5f + 0.35f).toDouble().coerceIn(0.0, 1.0),
                                    (sh.getOrElse(1) { 0.4f } * 0.5f + 0.35f).toDouble().coerceIn(0.0, 1.0),
                                    (sh.getOrElse(2) { 0.45f } * 0.5f + 0.35f).toDouble().coerceIn(0.0, 1.0),
                                ),
                            )
                        }
                    }
                    if (env.isNotEmpty()) extras = env
                }
                emit(token, state, reason, frame.timestamp, pose.translation, pose.rotationQuaternion, extras)
            } else if (state != "tracking" && (state != lastState || reason != lastReason)) {
                emit(token, state, reason, frame.timestamp)
            }
            lastFrameNs = frame.timestamp
            lastState = state
            lastReason = reason
            if (state == "stopped") { closeSession(); false } else true
        } catch (error: Exception) {
            emit(token, "error", failureReason(error), 0L)
            closeSession()
            false
        }
    }

    private fun readDepthMmFromPlane(
        plane: android.media.Image.Plane,
        width: Int,
        height: Int,
        px: Int,
        py: Int,
    ): Int {
        val x = px.coerceIn(0, width - 1)
        val y = py.coerceIn(0, height - 1)
        val buf = plane.buffer
        val off = y * plane.rowStride + x * plane.pixelStride
        if (off < 0 || off + 1 >= buf.limit()) return 0
        val lo = buf.get(off).toInt() and 0xFF
        val hi = buf.get(off + 1).toInt() and 0xFF
        return (hi shl 8) or lo
    }

    private fun rawCameraUv(u: Double, v: Double, rotationDegrees: Int) = when (rotationDegrees) {
        90 -> v to (1.0 - u)
        180 -> (1.0 - u) to (1.0 - v)
        270 -> (1.0 - v) to u
        else -> u to v
    }

    // The passthrough blit assigns (0,0) to the top-left vertex. Its displayed
    // coordinates are the external camera texture UVs, not the CPU image UVs.
    private fun registerPassthroughHand(
        frame: Frame,
        hand: Map<String, Any>,
        rotationDegrees: Int,
    ): Map<String, Any> {
        val points = hand["landmarks"] as? List<*> ?: return hand
        if (points.size != 21) return hand
        val imageUv = FloatArray(42)
        for ((index, item) in points.withIndex()) {
            val p = item as? Map<*, *> ?: return hand
            val u = (p["x"] as? Number)?.toDouble() ?: return hand
            val v = (p["y"] as? Number)?.toDouble() ?: return hand
            if (!u.isFinite() || !v.isFinite()) return hand
            val (x, y) = rawCameraUv(u, v, rotationDegrees)
            imageUv[2 * index] = x.toFloat()
            imageUv[2 * index + 1] = y.toFloat()
        }
        val textureUv = FloatArray(42) { Float.NaN }
        return try {
            frame.transformCoordinates2d(
                Coordinates2d.IMAGE_NORMALIZED, imageUv,
                Coordinates2d.TEXTURE_NORMALIZED, textureUv,
            )
            if (textureUv.all { it.isFinite() }) {
                hand + ("previewTextureUv" to textureUv.map { it.toDouble() })
            } else hand
        } catch (_: RuntimeException) {
            hand // Keep gesture detection active when the texture cannot be registered.
        }
    }

    /**
     * Samples a 3x3 median ARCore depth patch (in meters) at oriented normalized
     * camera coordinates `(u, v) in [0, 1]`, rejecting zero/far background pixels.
     */
    private fun sampleMedianDepthMeters(
        depthImg: android.media.Image,
        uOriented: Double,
        vOriented: Double,
        rotationDegrees: Int,
    ): Double? {
        val dw = depthImg.width
        val dh = depthImg.height
        if (dw < 4 || dh < 4 || depthImg.planes.isEmpty()) return null
        val u = uOriented.coerceIn(0.0, 1.0)
        val v = vOriented.coerceIn(0.0, 1.0)
        // Map upright MediaPipe UV back to raw sensor depth image coordinates.
        val (su, sv) = rawCameraUv(u, v, rotationDegrees)
        val cx = (su * (dw - 1)).toInt().coerceIn(0, dw - 1)
        val cy = (sv * (dh - 1)).toInt().coerceIn(0, dh - 1)
        val plane = depthImg.planes[0]
        val samples = IntArray(9)
        var count = 0
        for (dy in -1..1) {
            for (dx in -1..1) {
                val mm = readDepthMmFromPlane(plane, dw, dh, cx + dx, cy + dy)
                if (mm in 160..2200) {
                    samples[count++] = mm
                }
            }
        }
        if (count == 0) return null
        samples.sort(0, count)
        return samples[count / 2] / 1000.0
    }

    private fun attachArCoreHandDepths(
        hands: List<Map<String, Any>>,
        depthImg: android.media.Image,
        rotationDegrees: Int,
    ): List<Map<String, Any>> {
        return hands.map { hand ->
            val lms = hand["landmarks"] as? List<*> ?: return@map hand
            if (lms.size != 21) return@map hand
            fun uvAt(idx: Int): Pair<Double, Double>? {
                val pt = lms[idx] as? Map<*, *> ?: return null
                val x = (pt["x"] as? Number)?.toDouble() ?: return null
                val y = (pt["y"] as? Number)?.toDouble() ?: return null
                return if (x.isFinite() && y.isFinite()) x to y else null
            }
            val wrist = uvAt(0)
            val mMcp = uvAt(9)
            val thumbTip = uvAt(4)
            val indexTip = uvAt(8)
            val palmDepth = if (wrist != null && mMcp != null) {
                sampleMedianDepthMeters(
                    depthImg,
                    (wrist.first + mMcp.first) * 0.5,
                    (wrist.second + mMcp.second) * 0.5,
                    rotationDegrees,
                )
            } else null
            val pinchDepth = if (thumbTip != null && indexTip != null) {
                sampleMedianDepthMeters(
                    depthImg,
                    (thumbTip.first + indexTip.first) * 0.5,
                    (thumbTip.second + indexTip.second) * 0.5,
                    rotationDegrees,
                )
            } else null
            if (palmDepth == null && pinchDepth == null) {
                hand
            } else {
                val enriched = hand.toMutableMap()
                if (palmDepth != null) enriched["arCorePalmDepthMeters"] = palmDepth
                if (pinchDepth != null) enriched["arCorePinchDepthMeters"] = pinchDepth
                enriched
            }
        }
    }

    private fun buildDepthTelemetry(depthImg: android.media.Image): Map<String, Any> {
        val dw = depthImg.width
        val dh = depthImg.height
        val plane = depthImg.planes[0]
        val out = mutableMapOf<String, Any>()
        val centerMm = readDepthMmFromPlane(plane, dw, dh, dw / 2, dh / 2)
        if (centerMm in 180..5500) {
            out["centerDepthMeters"] = centerMm / 1000.0
        }
        // High-resolution 16x12 AR depth occlusion grid (192 ints, 4x finer than 8x6).
        val gw = 16
        val gh = 12
        val grid = ArrayList<Int>(gw * gh)
        for (gy in 0 until gh) {
            val py = ((gy + 0.5) / gh * dh).toInt()
            for (gx in 0 until gw) {
                val px = ((gx + 0.5) / gw * dw).toInt()
                grid.add(readDepthMmFromPlane(plane, dw, dh, px, py))
            }
        }
        out["depthGridWidth"] = gw
        out["depthGridHeight"] = gh
        out["depthGridMm"] = grid
        return out
    }

    private fun setGeometry(ar: Session) {
        val current = geometry
        ar.setDisplayGeometry(current.rotation, current.width, current.height)
    }

    private fun emit(
        token: Long,
        state: String,
        reason: String,
        frameTimestampNs: Long,
        position: FloatArray? = null,
        orientation: FloatArray? = null,
        extras: Map<String, Any>? = null,
    ) {
        val event = mutableMapOf<String, Any>(
            "timestampNs" to SystemClock.elapsedRealtimeNanos(),
            "frameTimestampNs" to frameTimestampNs,
            "state" to state,
            "reason" to reason,
            "displayRotation" to geometry.rotation,
        )
        if (state == "tracking" && position != null && orientation != null) {
            event["position"] = position.map { it.toDouble() }
            event["orientation"] = orientation.map { it.toDouble() }
        }
        if (extras != null) {
            event.putAll(extras)
        }
        main.post { if (isCurrent(token)) sink?.success(event) }
    }

    private fun stop(reason: String, completed: (() -> Unit)? = null) {
        val token = generation.incrementAndGet()
        if (disposed) { completed?.invoke(); return }
        val w = activeWorker()
        if (w == null) {
            emit(token, "stopped", reason, 0L)
            main.post { completed?.invoke() }
            return
        }
        w.post {
            closeSession()
            emit(token, "stopped", reason, 0L)
            main.post { completed?.invoke() }
        }
    }

    private fun closeSession() {
        poll?.let { activeWorker()?.removeCallbacks(it) }
        poll = null
        activeHandsEnabled = false
        activePassthroughTextureEnabled = false
        val ar = session
        session = null
        if (ar != null) {
            try { ar.pause() } catch (_: Exception) {}
            try { ar.close() } catch (_: Exception) {}
        }
        egl?.close()
        egl = null
        val surf = passthroughSurface
        passthroughSurface = null
        if (surf != null) {
            try { surf.release() } catch (_: Exception) {}
        }
        val entry = passthroughTextureEntry
        passthroughTextureEntry = null
        if (entry != null) {
            main.post { try { entry.release() } catch (_: Exception) {} }
        }
    }

    private fun replyStart(
        result: MethodChannel.Result,
        started: Boolean,
        reason: String,
        token: Long? = null,
        passthroughTextureId: Int? = null,
    ) {
        main.post {
            val valid = token == null || isCurrent(token)
            val payload = mutableMapOf<String, Any>(
                "started" to (started && valid),
                "reason" to if (valid) reason else "start_cancelled",
            )
            if (started && valid && passthroughTextureId != null) {
                payload["passthroughTextureId"] = passthroughTextureId
            }
            result.success(payload)
        }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        foreground = false
        generation.incrementAndGet()
        // AudioService can retain the Dart engine while its Activity/plugin is
        // recreated. End the old subscription so Dart can listen to the new
        // handler; dropping the sink alone would leave an open, silent stream.
        sink?.endOfStream()
        sink = null
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        val (t, w) = synchronized(this) {
            val pair = lazyThread to lazyWorker
            lazyThread = null
            lazyWorker = null
            pair
        }
        if (w != null && t != null) {
            if (!w.post {
                closeSession()
                t.quitSafely()
            }) {
                t.quitSafely()
            }
        }
    }

    private fun isCurrent(token: Long) = !disposed && generation.get() == token
    private fun failureReason(error: Exception) = when (error) {
        is SecurityException -> "camera_permission_required"
        is com.google.ar.core.exceptions.CameraNotAvailableException -> "camera_not_available"
        is com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException -> "arcore_not_installed"
        is com.google.ar.core.exceptions.UnavailableApkTooOldException -> "arcore_update_required"
        is com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException -> "device_not_supported"
        else -> "${error.javaClass.simpleName}: ${error.message ?: "spatial_tracking_failed"}"
    }

    private data class DisplayGeometry(val rotation: Int, val width: Int, val height: Int)

    /** Own context/surface, never binds Flutter's render thread or graphics context. */
    private class OffscreenCameraContext {
        private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var passthroughSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var blitProgram = 0
        private var aPosLoc = -1
        private var aUvLoc = -1
        private var quadVerts: FloatBuffer? = null
        var textureId = 0
            private set

        fun create(windowSurface: Surface? = null) {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY) { "EGL display unavailable" }
            val versions = IntArray(2)
            check(EGL14.eglInitialize(display, versions, 0, versions, 1)) { "EGL initialization failed" }
            val attributes = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT or EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) { "EGL config unavailable" }
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            check(context != EGL14.EGL_NO_CONTEXT) { "EGL context creation failed" }
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            check(surface != EGL14.EGL_NO_SURFACE) { "EGL surface creation failed" }
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "EGL context activation failed" }
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            textureId = ids[0]
            check(textureId != 0) { "Camera texture allocation failed" }
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            if (windowSurface != null && windowSurface.isValid) {
                try {
                    val ws = EGL14.eglCreateWindowSurface(
                        display,
                        configs[0],
                        windowSurface,
                        intArrayOf(EGL14.EGL_NONE),
                        0,
                    )
                    if (ws != EGL14.EGL_NO_SURFACE) {
                        passthroughSurface = ws
                        initBlitShader()
                    }
                } catch (_: Exception) {
                    passthroughSurface = EGL14.EGL_NO_SURFACE
                }
            }
        }

        private fun initBlitShader() {
            val vsSrc = """
                attribute vec2 aPos;
                attribute vec2 aUv;
                varying vec2 vUv;
                void main() {
                  vUv = aUv;
                  gl_Position = vec4(aPos, 0.0, 1.0);
                }
            """.trimIndent()
            val fsSrc = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES uTex;
                varying vec2 vUv;
                void main() {
                  gl_FragColor = texture2D(uTex, vUv);
                }
            """.trimIndent()
            fun compile(type: Int, src: String): Int {
                val s = GLES20.glCreateShader(type)
                GLES20.glShaderSource(s, src)
                GLES20.glCompileShader(s)
                return s
            }
            val vs = compile(GLES20.GL_VERTEX_SHADER, vsSrc)
            val fs = compile(GLES20.GL_FRAGMENT_SHADER, fsSrc)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            blitProgram = prog
            aPosLoc = GLES20.glGetAttribLocation(prog, "aPos")
            aUvLoc = GLES20.glGetAttribLocation(prog, "aUv")
            val data = floatArrayOf(
                -1f, -1f, 0f, 1f,
                 1f, -1f, 1f, 1f,
                -1f,  1f, 0f, 0f,
                 1f,  1f, 1f, 0f,
            )
            quadVerts = ByteBuffer.allocateDirect(data.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply { put(data); position(0) }
        }

        fun blitPassthrough() {
            val ws = passthroughSurface
            val buf = quadVerts
            if (ws == EGL14.EGL_NO_SURFACE || blitProgram == 0 || buf == null) return
            if (!EGL14.eglMakeCurrent(display, ws, ws, context)) return
            GLES20.glViewport(0, 0, 1280, 720)
            GLES20.glUseProgram(blitProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            buf.position(0)
            GLES20.glEnableVertexAttribArray(aPosLoc)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, buf)
            buf.position(2)
            GLES20.glEnableVertexAttribArray(aUvLoc)
            GLES20.glVertexAttribPointer(aUvLoc, 2, GLES20.GL_FLOAT, false, 16, buf)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGL14.eglSwapBuffers(display, ws)
            EGL14.eglMakeCurrent(display, surface, surface, context)
        }

        fun close() {
            if (display == EGL14.EGL_NO_DISPLAY) return
            if (blitProgram != 0 && context != EGL14.EGL_NO_CONTEXT) {
                GLES20.glDeleteProgram(blitProgram)
                blitProgram = 0
            }
            if (textureId != 0 && context != EGL14.EGL_NO_CONTEXT) {
                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                textureId = 0
            }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (passthroughSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, passthroughSurface)
                passthroughSurface = EGL14.EGL_NO_SURFACE
            }
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            // Do not eglTerminate the process-wide default display: Flutter or a
            // camera plugin may have independent contexts on that same display.
            display = EGL14.EGL_NO_DISPLAY
            context = EGL14.EGL_NO_CONTEXT
            surface = EGL14.EGL_NO_SURFACE
        }
    }
}
