package com.vrlizate.native_plugin

import android.app.Activity
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.CombinedVibration
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Native Android universal bridge for external Bluetooth & USB controllers:
 * - Mini 1-stick VR remotes (VR Box, VRPARK Y1, Shinecon SC-B03, MOCUTE)
 * - Dual-stick gamepads (PS4 DualShock 4, PS5 DualSense, Xbox, 8BitDo, clones)
 * - External controller 6-axis gyroscopes on Android 12+ (API 31+)
 * - 3DoF Bluetooth Air Mouse / VR ring pointers (`SOURCE_MOUSE`)
 */
class VrHardwareControllerPlugin(
    activity: Activity,
    messenger: BinaryMessenger,
) : EventChannel.StreamHandler,
    MethodChannel.MethodCallHandler,
    InputManager.InputDeviceListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val inputManager =
        activity.applicationContext.getSystemService(Context.INPUT_SERVICE) as? InputManager

    private val eventChannel = EventChannel(messenger, "vrlizate/hardware_controller/events")
    private val controlChannel = MethodChannel(messenger, "vrlizate/hardware_controller/control")

    private var sink: EventChannel.EventSink? = null
    private var captureEnabled: Boolean = false
    private var diagnosticCapture: Boolean = false

    private var prevAxisX = 0f
    private var prevAxisY = 0f
    private var prevRightX = 0f
    private var prevRightY = 0f
    private var prevHatX = 0f
    private var prevHatY = 0f
    private var prevLTrigger = 0f
    private var prevRTrigger = 0f

    private var lastMouseX: Float? = null
    private var lastMouseY: Float? = null

    private inner class ImuSlot(val hand: String?) : SensorEventListener {
        var deviceId: Int? = null
            private set
        var deviceName: String? = null
            private set
        var vendorId: Int = 0
            private set
        var productId: Int = 0
            private set
        var hasAccelerometer: Boolean = false
            private set
        private var manager: SensorManager? = null
        private var lastGyroTimestampNs: Long = 0L
        private var lastGyroEmitNs: Long = 0L
        private var lastAx: Float = 0f
        private var lastAy: Float = 0f
        private var lastAz: Float = 0f
        private var hasAccelSample: Boolean = false
        private var isNintendoHidFrame: Boolean = false
        private var loggedFirstSample: Boolean = false

        fun attach(device: InputDevice) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            if (deviceId == device.id && manager != null) return
            detach()
            try {
                val mgr = device.sensorManager
                val gyro = mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
                val accel = mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                lastGyroTimestampNs = 0L
                lastGyroEmitNs = 0L
                hasAccelSample = false
                loggedFirstSample = false
                isNintendoHidFrame = VrHidNintendoImuNormalizer.isNintendoHidImu(
                    vendorId = device.vendorId,
                    name = device.name,
                )
                if (mgr.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)) {
                    var accelAttached = false
                    if (accel != null) {
                        accelAttached = try {
                            mgr.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME)
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    deviceId = device.id
                    deviceName = device.name
                    vendorId = device.vendorId
                    productId = device.productId
                    hasAccelerometer = accelAttached
                    manager = mgr
                    Log.i(
                        TAG,
                        "Attached IMU hand=${hand ?: "single"} dev=${device.id} " +
                            "name=${device.name} accel=$accelAttached " +
                            "nintendoFrame=$isNintendoHidFrame",
                    )
                }
            } catch (_: Throwable) {
                detach()
            }
        }

        fun detach() {
            val mgr = manager
            manager = null
            deviceId = null
            deviceName = null
            vendorId = 0
            productId = 0
            hasAccelerometer = false
            lastGyroTimestampNs = 0L
            lastGyroEmitNs = 0L
            hasAccelSample = false
            isNintendoHidFrame = false
            loggedFirstSample = false
            if (mgr != null) {
                try {
                    mgr.unregisterListener(this)
                } catch (_: Throwable) {
                    // Guards against the known Android 12 InputDeviceSensorManager CME bug.
                }
            }
        }

        override fun onSensorChanged(event: SensorEvent) {
            if (!pointer.foreground || (!captureEnabled && !diagnosticCapture)) return
            if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                lastAx = event.values.getOrNull(0) ?: 0f
                lastAy = event.values.getOrNull(1) ?: 0f
                lastAz = event.values.getOrNull(2) ?: 0f
                hasAccelSample = true
                return
            }
            if (event.sensor.type != Sensor.TYPE_GYROSCOPE) return

            val ts = event.timestamp
            val prev = lastGyroTimestampNs
            lastGyroTimestampNs = ts
            if (prev == 0L) return

            val dtNs = ts - prev
            if (dtNs <= 0L) return
            val dtSec = (dtNs / 1_000_000_000.0).coerceIn(0.0, 0.05)

            val rawGx = event.values.getOrNull(0) ?: 0f
            val rawGy = event.values.getOrNull(1) ?: 0f
            val rawGz = event.values.getOrNull(2) ?: 0f
            val sample = VrHidNintendoImuNormalizer.normalizeToVrFrame(
                gx = rawGx,
                gy = rawGy,
                gz = rawGz,
                ax = lastAx,
                ay = lastAy,
                az = lastAz,
                isNintendoHid = isNintendoHidFrame,
            )
            val gx = sample.gx
            val gy = sample.gy
            val gz = sample.gz
            val moving = abs(gx) >= 0.015f || abs(gy) >= 0.015f || abs(gz) >= 0.015f

            if (!loggedFirstSample && hasAccelSample) {
                loggedFirstSample = true
                Log.i(
                    TAG,
                    "First IMU sample hand=${hand ?: "single"} " +
                        "rawAccel=(${"%.2f".format(lastAx)}, ${"%.2f".format(lastAy)}, ${"%.2f".format(lastAz)}) " +
                        "vrAccel=(${"%.2f".format(sample.ax)}, ${"%.2f".format(sample.ay)}, ${"%.2f".format(sample.az)}) " +
                        "vrGyro=(${"%.3f".format(gx)}, ${"%.3f".format(gy)}, ${"%.3f".format(gz)})",
                )
            }

            // Throttle to ~60 Hz when moving, or ~10 Hz gravity heartbeat when steady
            // so dual-hand accelerometer complementary fusion stays locked with zero drift.
            val minIntervalNs = if (moving) 14_000_000L else 100_000_000L
            if (lastGyroEmitNs != 0L && ts - lastGyroEmitNs < minIntervalNs) return
            if (!moving && !hasAccelSample && lastGyroEmitNs != 0L) return

            lastGyroEmitNs = ts
            emitOnMain(
                hashMapOf<String, Any?>(
                    "type" to "gyro",
                    "deviceId" to deviceId,
                    "deviceName" to deviceName,
                    "vendorId" to vendorId,
                    "productId" to productId,
                    "hand" to hand,
                    "gx" to gx.toDouble(),
                    "gy" to gy.toDouble(),
                    "gz" to gz.toDouble(),
                    "ax" to sample.ax.toDouble(),
                    "ay" to sample.ay.toDouble(),
                    "az" to sample.az.toDouble(),
                    "hasAccel" to hasAccelSample,
                    "dt" to dtSec,
                )
            )
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val leftImu = ImuSlot("left")
    private val rightImu = ImuSlot("right")
    private val singleImu = ImuSlot(null)

    private var leftSplitDeviceId: Int? = null
    private var rightSplitDeviceId: Int? = null
    private var singleControllerDeviceId: Int? = null
    private var leftVibratorDeviceId: Int? = null
    private var rightVibratorDeviceId: Int? = null
    private var singleVibratorDeviceId: Int? = null

    private val pointer = VrParkPointer(activity, ::mouseMotion, ::mouseButton, ::neutralize)

    fun setResumed(resumed: Boolean) {
        pointer.setResumed(resumed)
        updateCapture()
    }

    fun setFocused(focused: Boolean) {
        pointer.setFocused(focused)
        updateCapture()
    }

    private fun updateCapture() {
        if (!pointer.foreground || (!captureEnabled && !diagnosticCapture)) {
            pointer.clear()
            detachGyro()
        } else if (sink != null) {
            scanAndPublishPrimaryDevice()
        }
    }

    fun onPointerCaptureChanged(hasCapture: Boolean) = pointer.onCaptureChanged(hasCapture)

    fun handleMouse(event: MotionEvent) = pointer.handle(event)

    private fun neutralize() {
        prevAxisX = 0f
        prevAxisY = 0f
        prevRightX = 0f
        prevRightY = 0f
        lastMouseX = null
        lastMouseY = null
        prevHatX = 0f
        prevHatY = 0f
        prevLTrigger = 0f
        prevRTrigger = 0f
        sink?.success(mapOf("type" to "reset"))
    }

    private fun mouseMotion(name: String, x: Double, y: Double) {
        if (!pointer.foreground || !(captureEnabled || diagnosticCapture)) return
        sink?.success(mapOf("type" to "motion", "deviceName" to name,
            "deviceId" to pointer.activeDevice, "axisX" to x, "axisY" to y, "relative" to true))
    }

    private fun mouseButton(name: String, code: Int, pressed: Boolean) {
        if (!pointer.foreground || !(captureEnabled || diagnosticCapture)) return
        sink?.success(mapOf("type" to "key", "deviceName" to name, "keyCode" to code,
            "deviceId" to pointer.activeDevice, "keyLabel" to when (code) {
                KeyEvent.KEYCODE_BUTTON_A -> "MOUSE_PRIMARY"
                KeyEvent.KEYCODE_BUTTON_B -> "MOUSE_BACK"
                else -> KeyEvent.keyCodeToString(code)
            },
            "action" to if (pressed) "down" else "up", "repeatCount" to 0))
    }

    init {
        eventChannel.setStreamHandler(this)
        controlChannel.setMethodCallHandler(this)
        inputManager?.registerInputDeviceListener(this, mainHandler)
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        sink = events
        scanAndPublishPrimaryDevice()
    }

    override fun onCancel(arguments: Any?) {
        pointer.clear()
        sink = null
        detachGyro()
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "setCaptureEnabled" -> {
                captureEnabled = call.argument<Boolean>("enabled") ?: false
                updateCapture()
                result.success(null)
            }
            "setDiagnosticCapture" -> {
                val testing = call.argument<Boolean>("enabled") ?: false
                if (testing != diagnosticCapture) {
                    // Never carry a held game action into or out of the tester.
                    pointer.clear()
                    diagnosticCapture = testing
                }
                updateCapture()
                result.success(null)
            }
            "scanDevices" -> {
                scanAndPublishPrimaryDevice()
                result.success(null)
            }
            "vibrate" -> {
                val hand = (call.argument<String>("hand") ?: "both").lowercase()
                val durationMs = (call.argument<Number>("durationMs")?.toInt() ?: 24).coerceIn(5, 800)
                val amplitude = (call.argument<Number>("amplitude")?.toInt() ?: 140).coerceIn(1, 255)
                val timings = call.argument<List<Number>>("timings")?.map { it.toLong().coerceAtLeast(0L) }?.toLongArray()
                val amplitudes = call.argument<List<Number>>("amplitudes")?.map { it.toInt().coerceIn(0, 255) }?.toIntArray()
                val ok = triggerControllerVibration(
                    hand = hand,
                    durationMs = durationMs,
                    amplitude = amplitude,
                    timings = timings,
                    amplitudes = amplitudes,
                )
                result.success(ok)
            }
            "cancelVibration" -> {
                cancelControllerVibration((call.argument<String>("hand") ?: "both").lowercase())
                result.success(null)
            }
            "getBatteryLevels" -> {
                result.success(
                    hashMapOf<String, Any?>(
                        "left" to readBatteryPercent(leftSplitDeviceId?.let { InputDevice.getDevice(it) }),
                        "right" to readBatteryPercent(rightSplitDeviceId?.let { InputDevice.getDevice(it) }),
                        "single" to readBatteryPercent(singleControllerDeviceId?.let { InputDevice.getDevice(it) }),
                    )
                )
            }
            else -> result.notImplemented()
        }
    }

    override fun onInputDeviceAdded(deviceId: Int) {
        scanAndPublishPrimaryDevice()
    }

    override fun onInputDeviceRemoved(deviceId: Int) {
        if (leftImu.deviceId == deviceId) leftImu.detach()
        if (rightImu.deviceId == deviceId) rightImu.detach()
        if (singleImu.deviceId == deviceId) singleImu.detach()
        if (deviceId == leftSplitDeviceId) {
            val hadLeft = prevAxisX != 0f || prevAxisY != 0f ||
                prevHatX != 0f || prevHatY != 0f || prevLTrigger != 0f
            prevAxisX = 0f
            prevAxisY = 0f
            prevHatX = 0f
            prevHatY = 0f
            prevLTrigger = 0f
            if (hadLeft) {
                emitOnMain(
                    hashMapOf<String, Any?>(
                        "type" to "motion",
                        "deviceId" to deviceId,
                        "hand" to "left",
                        "axisX" to 0.0,
                        "axisY" to 0.0,
                        "rightX" to 0.0,
                        "rightY" to 0.0,
                        "hasRightStick" to false,
                        "hatX" to 0.0,
                        "hatY" to 0.0,
                        "lTrigger" to 0.0,
                        "rTrigger" to 0.0,
                    )
                )
            }
        }
        if (deviceId == rightSplitDeviceId) {
            val hadRight = prevRightX != 0f || prevRightY != 0f || prevRTrigger != 0f
            prevRightX = 0f
            prevRightY = 0f
            prevRTrigger = 0f
            if (hadRight) {
                emitOnMain(
                    hashMapOf<String, Any?>(
                        "type" to "motion",
                        "deviceId" to deviceId,
                        "hand" to "right",
                        "axisX" to 0.0,
                        "axisY" to 0.0,
                        "rightX" to 0.0,
                        "rightY" to 0.0,
                        "hasRightStick" to true,
                        "hatX" to 0.0,
                        "hatY" to 0.0,
                        "lTrigger" to 0.0,
                        "rTrigger" to 0.0,
                    )
                )
            }
        }
        scanAndPublishPrimaryDevice()
    }

    override fun onInputDeviceChanged(deviceId: Int) {
        scanAndPublishPrimaryDevice()
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (handleMouse(event)) return true
        if (!pointer.foreground) return false
        val activeSink = sink ?: return false
        if (!captureEnabled && !diagnosticCapture) return false

        val src = event.source
        val device = event.device

        // 1. Joystick / Dual-stick gamepad axes
        val isControllerMotion =
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        if (isControllerMotion && event.action == MotionEvent.ACTION_MOVE) {
            pointer.activeDevice = event.deviceId
            val splitHand = resolveSplitHand(device)
            val x = readAxis(event, device, MotionEvent.AXIS_X)
            val y = readAxis(event, device, MotionEvent.AXIS_Y)
            val zAxis = readAxis(event, device, MotionEvent.AXIS_Z)
            val rzAxis = readAxis(event, device, MotionEvent.AXIS_RZ)
            val rxAxis = readAxis(event, device, MotionEvent.AXIS_RX)
            val ryAxis = readAxis(event, device, MotionEvent.AXIS_RY)
            val secondX = if (abs(zAxis) >= abs(rxAxis)) zAxis else rxAxis
            val secondY = if (abs(rzAxis) >= abs(ryAxis)) rzAxis else ryAxis
            val hx = readAxis(event, device, MotionEvent.AXIS_HAT_X)
            val hy = readAxis(event, device, MotionEvent.AXIS_HAT_Y)
            val lt = maxOf(
                readTrigger(event, MotionEvent.AXIS_LTRIGGER),
                readTrigger(event, MotionEvent.AXIS_BRAKE),
            )
            val rt = maxOf(
                readTrigger(event, MotionEvent.AXIS_RTRIGGER),
                readTrigger(event, MotionEvent.AXIS_GAS),
            )

            // Split dual-hand Left controller (e.g. LinYuvo KS31-04 L):
            // sends ONLY left-hand axes (never cross-packing Right stick values),
            // and always emits exact return-to-zero packets so sticks never stick.
            if (splitHand == "left") {
                val returnedToZero =
                    (x == 0f && prevAxisX != 0f) ||
                    (y == 0f && prevAxisY != 0f) ||
                    (hx == 0f && prevHatX != 0f) ||
                    (hy == 0f && prevHatY != 0f) ||
                    (lt == 0f && prevLTrigger != 0f)
                val changed =
                    returnedToZero ||
                    abs(x - prevAxisX) > 0.005f ||
                    abs(y - prevAxisY) > 0.005f ||
                    abs(hx - prevHatX) > 0.005f ||
                    abs(hy - prevHatY) > 0.005f ||
                    abs(lt - prevLTrigger) > 0.01f
                if (!changed) return true
                prevAxisX = x
                prevAxisY = y
                prevHatX = hx
                prevHatY = hy
                prevLTrigger = lt
                if (device != null && leftImu.deviceId == null && hasDeviceGyroscope(device)) {
                    leftImu.attach(device)
                }
                activeSink.success(
                    hashMapOf<String, Any?>(
                        "type" to "motion",
                        "deviceId" to device?.id,
                        "deviceName" to device?.name,
                        "vendorId" to device?.vendorId,
                        "productId" to device?.productId,
                        "hand" to "left",
                        "axisX" to x.toDouble(),
                        "axisY" to y.toDouble(),
                        "rightX" to 0.0,
                        "rightY" to 0.0,
                        "hasRightStick" to false,
                        "hatX" to hx.toDouble(),
                        "hatY" to hy.toDouble(),
                        "lTrigger" to lt.toDouble(),
                        "rTrigger" to 0.0,
                    )
                )
                return true
            }

            // Split dual-hand Right controller (e.g. LinYuvo KS31-04 R):
            // picks its physical thumbstick axis deterministically and sends ONLY
            // right-hand axes (never packing Left's prevAxisX/Y, which previously
            // caused releasing Right while holding Left to spin forever!).
            if (splitHand == "right") {
                val rightUsesZ = device != null &&
                    hasAxis(device, MotionEvent.AXIS_Z) &&
                    hasAxis(device, MotionEvent.AXIS_RZ)
                val rightUsesR = device != null &&
                    hasAxis(device, MotionEvent.AXIS_RX) &&
                    hasAxis(device, MotionEvent.AXIS_RY)
                val rx = when {
                    rightUsesZ -> zAxis
                    rightUsesR -> rxAxis
                    else -> x
                }
                val ry = when {
                    rightUsesZ -> rzAxis
                    rightUsesR -> ryAxis
                    else -> y
                }
                val effRt = maxOf(rt, lt)
                val returnedToZero =
                    (rx == 0f && prevRightX != 0f) ||
                    (ry == 0f && prevRightY != 0f) ||
                    (effRt == 0f && prevRTrigger != 0f)
                val changed =
                    returnedToZero ||
                    abs(rx - prevRightX) > 0.005f ||
                    abs(ry - prevRightY) > 0.005f ||
                    abs(effRt - prevRTrigger) > 0.01f
                if (!changed) return true
                prevRightX = rx
                prevRightY = ry
                prevRTrigger = effRt
                if (device != null && rightImu.deviceId == null && hasDeviceGyroscope(device)) {
                    rightImu.attach(device)
                }
                activeSink.success(
                    hashMapOf<String, Any?>(
                        "type" to "motion",
                        "deviceId" to device?.id,
                        "deviceName" to device?.name,
                        "vendorId" to device?.vendorId,
                        "productId" to device?.productId,
                        "hand" to "right",
                        "axisX" to 0.0,
                        "axisY" to 0.0,
                        "rightX" to rx.toDouble(),
                        "rightY" to ry.toDouble(),
                        "hasRightStick" to true,
                        "hatX" to 0.0,
                        "hatY" to 0.0,
                        "lTrigger" to 0.0,
                        "rTrigger" to effRt.toDouble(),
                    )
                )
                return true
            }

            // The VR-PARK advertises X/Y and Z/RZ even with a single stick.
            // Some HID modes send only Z/RZ. Never drive both sticks at once.
            val mini = VrParkInput.isRemote(device)
            val fallback = mini && VrParkInput.useAlternateAxes(x, y)
            val ax = if (fallback) secondX else x
            val ay = if (fallback) secondY else y
            val rightX = if (mini) 0f else secondX
            val rightY = if (mini) 0f else secondY
            val hasRightStick = device != null && hasRightStickAxes(device)

            val returnedToZero =
                (ax == 0f && prevAxisX != 0f) ||
                (ay == 0f && prevAxisY != 0f) ||
                (rightX == 0f && prevRightX != 0f) ||
                (rightY == 0f && prevRightY != 0f) ||
                (hx == 0f && prevHatX != 0f) ||
                (hy == 0f && prevHatY != 0f) ||
                (lt == 0f && prevLTrigger != 0f) ||
                (rt == 0f && prevRTrigger != 0f)
            val changed =
                returnedToZero ||
                abs(ax - prevAxisX) > 0.005f ||
                abs(ay - prevAxisY) > 0.005f ||
                abs(rightX - prevRightX) > 0.005f ||
                abs(rightY - prevRightY) > 0.005f ||
                abs(hx - prevHatX) > 0.005f ||
                abs(hy - prevHatY) > 0.005f ||
                abs(lt - prevLTrigger) > 0.01f ||
                abs(rt - prevRTrigger) > 0.01f
            if (!changed) return true

            prevAxisX = ax
            prevAxisY = ay
            prevRightX = rightX
            prevRightY = rightY
            prevHatX = hx
            prevHatY = hy
            prevLTrigger = lt
            prevRTrigger = rt

            if (device != null && singleImu.deviceId != device.id && hasDeviceGyroscope(device)) {
                leftImu.detach()
                rightImu.detach()
                singleImu.attach(device)
            }

            activeSink.success(
                hashMapOf<String, Any?>(
                    "type" to "motion",
                    "deviceId" to device?.id,
                    "deviceName" to device?.name,
                    "vendorId" to device?.vendorId,
                    "productId" to device?.productId,
                    "axisX" to ax.toDouble(),
                    "axisY" to ay.toDouble(),
                    "rightX" to rightX.toDouble(),
                    "rightY" to rightY.toDouble(),
                    "hasRightStick" to hasRightStick,
                    "hatX" to hx.toDouble(),
                    "hatY" to hy.toDouble(),
                    "lTrigger" to lt.toDouble(),
                    "rTrigger" to rt.toDouble(),
                )
            )
            return true
        }

        // 2. External Bluetooth Air Mouse / 3DoF gyroscope pointer (`SOURCE_MOUSE`)
        val isExternalMouse =
            (src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE &&
            (src and InputDevice.SOURCE_TOUCHSCREEN) != InputDevice.SOURCE_TOUCHSCREEN &&
            device != null && !device.isVirtual && !pointer.hasCompetingMouse
        if (isExternalMouse &&
            (event.action == MotionEvent.ACTION_HOVER_MOVE ||
                event.action == MotionEvent.ACTION_MOVE ||
                event.action == MotionEvent.ACTION_SCROLL ||
                event.action == MotionEvent.ACTION_BUTTON_PRESS ||
                event.action == MotionEvent.ACTION_BUTTON_RELEASE)
        ) {
            pointer.activeDevice = event.deviceId
            var dx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
            var dy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
            if (dx == 0f && dy == 0f &&
                (event.action == MotionEvent.ACTION_HOVER_MOVE ||
                    event.action == MotionEvent.ACTION_MOVE)
            ) {
                val px = lastMouseX
                val py = lastMouseY
                if (px != null && py != null) {
                    dx = event.x - px
                    dy = event.y - py
                }
                lastMouseX = event.x
                lastMouseY = event.y
            }
            val scrollY = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val buttons = event.buttonState
            val primary = (buttons and MotionEvent.BUTTON_PRIMARY) != 0
            val secondary = (buttons and MotionEvent.BUTTON_SECONDARY) != 0

            activeSink.success(
                hashMapOf<String, Any?>(
                    "type" to "air_mouse",
                    "deviceId" to device.id,
                    "deviceName" to device.name,
                    "deltaX" to dx.toDouble(),
                    "deltaY" to dy.toDouble(),
                    "scrollY" to scrollY.toDouble(),
                    "primaryDown" to primary,
                    "secondaryDown" to secondary,
                )
            )
            return true
        }

        return false
    }

    fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!pointer.foreground) return false
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
            return false
        }

        val keyCode = event.keyCode
        val device = event.device
        val src = event.source
        val fromGamepad =
            (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (keyCode == KeyEvent.KEYCODE_POWER ||
            keyCode == KeyEvent.KEYCODE_APP_SWITCH ||
            (keyCode == KeyEvent.KEYCODE_HOME && !fromGamepad)
        ) {
            return false
        }
        val fromVrPark = VrParkInput.isRemote(device)
        val side = VrParkInput.sideMask(keyCode, src, fromVrPark)
        if (side != 0 && device != null) {
            if (event.repeatCount == 0) {
                pointer.sideKey(device, side, event.action == KeyEvent.ACTION_DOWN, event.eventTime)
            }
            return true
        }
        // Even between Flutter routes, a VR-PARK Back must not close the activity.
        val activeSink = sink ?: return fromVrPark
        if (!captureEnabled && !diagnosticCapture) return fromVrPark
        val controllerDevice = device != null && !device.isVirtual &&
            (device.supportsSource(InputDevice.SOURCE_GAMEPAD) ||
                device.supportsSource(InputDevice.SOURCE_JOYSTICK))

        val isDedicatedGamepadKey = KeyEvent.isGamepadButton(keyCode)
        val isControllerDpad =
            (fromGamepad || controllerDevice) && (
                keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            )
        val isControllerBackOrEnter =
            fromGamepad && (
                keyCode == KeyEvent.KEYCODE_BACK ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_HOME
            )

        val shouldCapture =
            isDedicatedGamepadKey ||
            isControllerDpad ||
            isControllerBackOrEnter ||
            fromVrPark || (diagnosticCapture && controllerDevice)

        if (!shouldCapture) return false
        pointer.activeDevice = event.deviceId

        val logicalCode = if (fromVrPark && isDedicatedGamepadKey)
            VrParkInput.gamepadKey(keyCode) else keyCode
        activeSink.success(
            hashMapOf<String, Any?>(
                "type" to "key",
                "hasMouseSource" to (fromVrPark && device != null && VrParkInput.isMouse(device.sources)),
                "deviceId" to device?.id,
                "deviceName" to device?.name,
                "vendorId" to device?.vendorId,
                "productId" to device?.productId,
                "hand" to resolveSplitHand(device),
                "keyCode" to logicalCode,
                "keyLabel" to KeyEvent.keyCodeToString(keyCode),
                "action" to if (event.action == KeyEvent.ACTION_DOWN) "down" else "up",
                "repeatCount" to event.repeatCount,
            )
        )
        return true
    }

    private fun resolveSplitHand(device: InputDevice?): String? {
        if (device == null) return null
        if (device.id == leftSplitDeviceId) return "left"
        if (device.id == rightSplitDeviceId) return "right"
        return VrSplitControllerMatcher.inferHand(
            name = device.name,
            vendorId = device.vendorId,
            productId = device.productId,
        )
    }

    private fun scanAndPublishPrimaryDevice() {
        val ids = InputDevice.getDeviceIds()
        var bestDevice: InputDevice? = null
        var bestScore = 0
        var bestLeft: InputDevice? = null
        var bestLeftScore = 0
        var bestRight: InputDevice? = null
        var bestRightScore = 0
        var bestLeftImu: InputDevice? = null
        var bestRightImu: InputDevice? = null
        var bestSingleImu: InputDevice? = null
        var bestLeftVib: InputDevice? = null
        var bestRightVib: InputDevice? = null
        var bestSingleVib: InputDevice? = null

        for (id in ids) {
            val dev = InputDevice.getDevice(id) ?: continue
            if (dev.isVirtual) continue
            if (Build.VERSION.SDK_INT >= 29 && !dev.isExternal) continue

            val hand = VrSplitControllerMatcher.inferHand(
                name = dev.name,
                vendorId = dev.vendorId,
                productId = dev.productId,
            )
            // On Android 12–17 (hid-nintendo), split controllers expose their
            // 6-axis Gyro + Accelerometer on a separate SENSOR-only sibling InputDevice
            // with no GAMEPAD/JOYSTICK class.
            if (hasDeviceGyroscope(dev)) {
                val isDedicatedImu = VrSplitControllerMatcher.isImuCompanionDevice(dev.name)
                when (hand) {
                    "left" -> if (bestLeftImu == null || isDedicatedImu) bestLeftImu = dev
                    "right" -> if (bestRightImu == null || isDedicatedImu) bestRightImu = dev
                    else -> if (bestSingleImu == null || isDedicatedImu) bestSingleImu = dev
                }
            }
            // Similarly scan sibling InputDevices for FF_RUMBLE / VibratorManager actuators.
            if (hasDeviceVibrator(dev)) {
                when (hand) {
                    "left" -> if (bestLeftVib == null) bestLeftVib = dev
                    "right" -> if (bestRightVib == null) bestRightVib = dev
                    else -> if (bestSingleVib == null) bestSingleVib = dev
                }
            }

            val score = scoreControllerCandidate(dev)
            if (score <= 0) continue

            if (hand == "left" && score > bestLeftScore) {
                bestLeftScore = score
                bestLeft = dev
            } else if (hand == "right" && score > bestRightScore) {
                bestRightScore = score
                bestRight = dev
            }

            if (score > bestScore) {
                bestScore = score
                bestDevice = dev
            }
        }

        leftSplitDeviceId = bestLeft?.id
        rightSplitDeviceId = bestRight?.id
        singleControllerDeviceId = bestDevice?.id
        leftVibratorDeviceId = bestLeft?.takeIf { hasDeviceVibrator(it) }?.id ?: bestLeftVib?.id
        rightVibratorDeviceId = bestRight?.takeIf { hasDeviceVibrator(it) }?.id ?: bestRightVib?.id
        singleVibratorDeviceId = bestDevice?.takeIf { hasDeviceVibrator(it) }?.id ?: bestSingleVib?.id

        // Dual-hand split pair (e.g. LinYuvo KS31 / KS42 / KS52 or Joy-Con L + R):
        // fuse both halves into a unified standing VR pair and attach BOTH 6-axis IMUs.
        val hasSplitPair = bestLeft != null && bestRight != null
        val singleVerifiedSplit = (bestLeft ?: bestRight)?.let {
            VrSplitControllerMatcher.matchVerifiedProfileId(
                name = it.name,
                vendorId = it.vendorId,
                productId = it.productId,
            ) != null
        } == true

        if (hasSplitPair || singleVerifiedSplit) {
            val primary = bestRight ?: bestLeft!!
            val verifiedId = VrSplitControllerMatcher.matchVerifiedProfileId(
                name = bestLeft?.name,
                secondaryName = bestRight?.name,
                vendorId = primary.vendorId,
                productId = primary.productId,
            )
            val leftImuTarget = bestLeftImu ?: bestLeft?.takeIf { hasDeviceGyroscope(it) }
            val rightImuTarget = bestRightImu ?: bestRight?.takeIf { hasDeviceGyroscope(it) }
            val leftGyro = leftImuTarget != null
            val rightGyro = rightImuTarget != null
            val hasGyro = rightGyro || leftGyro
            val hasDualImu = leftGyro && rightGyro
            val hasAccel =
                (leftImuTarget != null && hasDeviceAccelerometer(leftImuTarget)) ||
                (rightImuTarget != null && hasDeviceAccelerometer(rightImuTarget))

            if (pointer.foreground && sink != null && (captureEnabled || diagnosticCapture)) {
                singleImu.detach()
                if (leftImuTarget != null) {
                    leftImu.attach(leftImuTarget)
                } else {
                    leftImu.detach()
                }
                if (rightImuTarget != null) {
                    rightImu.attach(rightImuTarget)
                    pointer.activeDevice = primary.id
                } else {
                    rightImu.detach()
                    if (leftImuTarget != null) pointer.activeDevice = primary.id
                }
            } else {
                detachGyro()
            }

            Log.i(
                TAG,
                "Split pair detected: profile=$verifiedId " +
                    "left=${bestLeft?.name}(${bestLeft?.id}) right=${bestRight?.name}(${bestRight?.id}) " +
                    "leftImu=${leftImuTarget?.id} rightImu=${rightImuTarget?.id} accel=$hasAccel",
            )

            val hasLeftStick = bestLeft != null &&
                hasAxis(bestLeft, MotionEvent.AXIS_X) && hasAxis(bestLeft, MotionEvent.AXIS_Y)
            val hasRightStick = bestRight != null &&
                ((hasAxis(bestRight, MotionEvent.AXIS_X) && hasAxis(bestRight, MotionEvent.AXIS_Y)) ||
                    hasRightStickAxes(bestRight))
            val hasHat =
                (bestLeft != null && hasAxis(bestLeft, MotionEvent.AXIS_HAT_X) && hasAxis(bestLeft, MotionEvent.AXIS_HAT_Y)) ||
                (bestRight != null && hasAxis(bestRight, MotionEvent.AXIS_HAT_X) && hasAxis(bestRight, MotionEvent.AXIS_HAT_Y))
            val hasTriggers = listOfNotNull(bestLeft, bestRight).any { d ->
                hasAxis(d, MotionEvent.AXIS_LTRIGGER) ||
                    hasAxis(d, MotionEvent.AXIS_RTRIGGER) ||
                    hasAxis(d, MotionEvent.AXIS_GAS) ||
                    hasAxis(d, MotionEvent.AXIS_BRAKE)
            }
            val hasVibrator = leftVibratorDeviceId != null || rightVibratorDeviceId != null
            val leftBattery = readBatteryPercent(bestLeft) ?: readBatteryPercent(bestLeftImu)
            val rightBattery = readBatteryPercent(bestRight) ?: readBatteryPercent(bestRightImu)
            Log.i(
                TAG,
                "Split pair haptics/battery: leftVib=$leftVibratorDeviceId rightVib=$rightVibratorDeviceId " +
                    "leftBat=$leftBattery% rightBat=$rightBattery%",
            )

            emitOnMain(
                hashMapOf<String, Any?>(
                    "type" to "device",
                    "connected" to true,
                    "deviceId" to primary.id,
                    "deviceName" to primary.name,
                    "vendorId" to primary.vendorId,
                    "productId" to primary.productId,
                    "verifiedProfileId" to verifiedId,
                    "isSplitPair" to true,
                    "leftHandConnected" to (bestLeft != null),
                    "rightHandConnected" to (bestRight != null),
                    "leftDeviceName" to bestLeft?.name,
                    "rightDeviceName" to bestRight?.name,
                    "leftImuConnected" to leftGyro,
                    "rightImuConnected" to rightGyro,
                    "hasDualImu" to hasDualImu,
                    "hasAccelerometer" to hasAccel,
                    "hasLeftStick" to hasLeftStick,
                    "hasRightStick" to hasRightStick,
                    "hasDpadHat" to hasHat,
                    "hasAnalogTriggers" to hasTriggers,
                    "hasGyroscope" to hasGyro,
                    "hasTouchpad" to false,
                    "isAirMouse" to false,
                    "hasVibrator" to hasVibrator,
                    "leftBatteryPercent" to leftBattery,
                    "rightBatteryPercent" to rightBattery,
                )
            )
            return
        }

        if (bestDevice == null) {
            detachGyro()
            emitOnMain(hashMapOf<String, Any?>("type" to "device", "connected" to false))
            return
        }

        val singleImuTarget =
            bestDevice.takeIf { hasDeviceGyroscope(it) }
                ?: bestSingleImu?.takeIf {
                    it.vendorId == bestDevice.vendorId && it.productId == bestDevice.productId
                }
        val hasGyro = singleImuTarget != null
        val hasAccel = singleImuTarget != null && hasDeviceAccelerometer(singleImuTarget)
        if (singleImuTarget != null && pointer.foreground && sink != null && (captureEnabled || diagnosticCapture)) {
            leftImu.detach()
            rightImu.detach()
            pointer.activeDevice = bestDevice.id
            singleImu.attach(singleImuTarget)
        } else {
            detachGyro()
        }

        val src = bestDevice.sources
        val hasLeft = hasAxis(bestDevice, MotionEvent.AXIS_X) && hasAxis(bestDevice, MotionEvent.AXIS_Y)
        val hasRight = hasRightStickAxes(bestDevice)
        val hasHat = hasAxis(bestDevice, MotionEvent.AXIS_HAT_X) && hasAxis(bestDevice, MotionEvent.AXIS_HAT_Y)
        val hasTriggers =
            hasAxis(bestDevice, MotionEvent.AXIS_LTRIGGER) ||
            hasAxis(bestDevice, MotionEvent.AXIS_RTRIGGER) ||
            hasAxis(bestDevice, MotionEvent.AXIS_GAS) ||
            hasAxis(bestDevice, MotionEvent.AXIS_BRAKE)
        val hasTouchpad = (src and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
        val isAirMouse =
            (src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE &&
            !hasLeft && !hasRight &&
            !VrParkInput.isRemote(bestDevice)
        val hasVibrator = singleVibratorDeviceId != null || hasDeviceVibrator(bestDevice)
        val verifiedId = VrSplitControllerMatcher.matchVerifiedProfileId(
            name = bestDevice.name,
            vendorId = bestDevice.vendorId,
            productId = bestDevice.productId,
        )

        emitOnMain(
            hashMapOf<String, Any?>(
                "type" to "device",
                "connected" to true,
                "deviceId" to bestDevice.id,
                "deviceName" to bestDevice.name,
                "vendorId" to bestDevice.vendorId,
                "productId" to bestDevice.productId,
                "verifiedProfileId" to verifiedId,
                "isSplitPair" to false,
                "leftHandConnected" to false,
                "rightHandConnected" to false,
                "leftImuConnected" to false,
                "rightImuConnected" to false,
                "hasDualImu" to false,
                "hasAccelerometer" to hasAccel,
                "hasLeftStick" to hasLeft,
                "hasRightStick" to hasRight,
                "hasDpadHat" to hasHat,
                "hasAnalogTriggers" to hasTriggers,
                "hasGyroscope" to hasGyro,
                "hasTouchpad" to hasTouchpad,
                "isAirMouse" to isAirMouse,
                "hasVibrator" to hasVibrator,
                "batteryPercent" to readBatteryPercent(bestDevice),
            )
        )
    }

    private fun hasDeviceVibrator(device: InputDevice): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vmgr = device.vibratorManager
                if (vmgr.vibratorIds.isNotEmpty()) return true
                if (vmgr.defaultVibrator.hasVibrator()) return true
            }
            @Suppress("DEPRECATION")
            device.vibrator.hasVibrator()
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveVibrationTargetIds(hand: String): List<Int> {
        val leftId = leftVibratorDeviceId ?: leftSplitDeviceId
        val rightId = rightVibratorDeviceId ?: rightSplitDeviceId
        val singleId = singleVibratorDeviceId ?: singleControllerDeviceId
        return when (hand) {
            "left" -> listOfNotNull(leftId ?: singleId)
            "right" -> listOfNotNull(rightId ?: singleId)
            else -> listOfNotNull(leftId, rightId)
                .distinct()
                .ifEmpty { listOfNotNull(singleId) }
        }
    }

    private fun triggerControllerVibration(
        hand: String,
        durationMs: Int,
        amplitude: Int,
        timings: LongArray?,
        amplitudes: IntArray?,
    ): Boolean {
        val targetIds = resolveVibrationTargetIds(hand)
        if (targetIds.isEmpty()) return false
        var fired = false
        for (id in targetIds) {
            val dev = InputDevice.getDevice(id) ?: continue
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val effect =
                        if (timings != null && timings.isNotEmpty() && amplitudes != null && amplitudes.size == timings.size) {
                            VibrationEffect.createWaveform(timings, amplitudes, -1)
                        } else {
                            VibrationEffect.createOneShot(durationMs.toLong(), amplitude)
                        }
                    val vmgr = dev.vibratorManager
                    if (vmgr.vibratorIds.isNotEmpty()) {
                        vmgr.vibrate(CombinedVibration.createParallel(effect))
                        fired = true
                        continue
                    }
                    if (vmgr.defaultVibrator.hasVibrator()) {
                        vmgr.defaultVibrator.vibrate(effect)
                        fired = true
                        continue
                    }
                }
                @Suppress("DEPRECATION")
                val legacy = dev.vibrator
                if (legacy.hasVibrator()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val effect =
                            if (timings != null && timings.isNotEmpty() && amplitudes != null && amplitudes.size == timings.size) {
                                VibrationEffect.createWaveform(timings, amplitudes, -1)
                            } else {
                                VibrationEffect.createOneShot(durationMs.toLong(), amplitude)
                            }
                        legacy.vibrate(effect)
                    } else {
                        @Suppress("DEPRECATION")
                        legacy.vibrate(durationMs.toLong())
                    }
                    fired = true
                }
            } catch (_: Throwable) {
                // Non-fatal: some Bluetooth HID clones report a motor but decline waveforms.
            }
        }
        return fired
    }

    private fun cancelControllerVibration(hand: String) {
        for (id in resolveVibrationTargetIds(hand)) {
            val dev = InputDevice.getDevice(id) ?: continue
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    dev.vibratorManager.cancel()
                } else {
                    @Suppress("DEPRECATION")
                    dev.vibrator.cancel()
                }
            } catch (_: Throwable) {
                // Ignore transient disconnect errors.
            }
        }
    }

    private fun readBatteryPercent(device: InputDevice?): Int? {
        if (device == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            val state = device.batteryState
            if (!state.isPresent) return null
            val cap = state.capacity
            if (!cap.isFinite() || cap < 0f) return null
            (cap * 100f).roundToInt().coerceIn(0, 100)
        } catch (_: Throwable) {
            null
        }
    }

    private fun scoreControllerCandidate(device: InputDevice): Int {
        if (Build.VERSION.SDK_INT >= 29 && !device.isExternal) return 0
        val src = device.sources
        val isGamepad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        val isJoystick = (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        val isMouse = (src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE &&
            (src and InputDevice.SOURCE_TOUCHSCREEN) != InputDevice.SOURCE_TOUCHSCREEN
        if (!isGamepad && !isJoystick && !isMouse) return 0

        var score = 0
        if (isGamepad) score += 20
        if (isJoystick) score += 20
        if (hasRightStickAxes(device)) score += 30
        if (hasDeviceGyroscope(device)) score += 25
        if (isMouse && !isGamepad && !isJoystick) score += 10
        return score
    }

    private fun hasRightStickAxes(device: InputDevice): Boolean {
        if (VrParkInput.isRemote(device)) return false
        val hasZ = hasAxis(device, MotionEvent.AXIS_Z) && hasAxis(device, MotionEvent.AXIS_RZ)
        val hasR = hasAxis(device, MotionEvent.AXIS_RX) && hasAxis(device, MotionEvent.AXIS_RY)
        return hasZ || hasR
    }

    private fun hasAxis(device: InputDevice, axis: Int): Boolean {
        return device.motionRanges.any { it.axis == axis }
    }

    private fun hasDeviceGyroscope(device: InputDevice): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            device.sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasDeviceAccelerometer(device: InputDevice): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            device.sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
        } catch (_: Throwable) {
            false
        }
    }

    private fun detachGyro() {
        leftImu.detach()
        rightImu.detach()
        singleImu.detach()
    }

    companion object {
        private const val TAG = "VrHardwareController"
    }

    private fun emitOnMain(payload: Map<String, Any?>) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            sink?.success(payload)
        } else {
            mainHandler.post { sink?.success(payload) }
        }
    }

    private fun readAxis(event: MotionEvent, device: InputDevice?, axis: Int): Float {
        val raw = event.getAxisValue(axis)
        val deviceFlat = device?.getMotionRange(axis, event.source)?.flat ?: 0.05f
        val flat = maxOf(deviceFlat, 0.06f)
        return if (abs(raw) > flat) raw.coerceIn(-1f, 1f) else 0f
    }

    private fun readTrigger(event: MotionEvent, axis: Int): Float {
        val raw = event.getAxisValue(axis)
        return if (raw > 0.02f) raw.coerceIn(0f, 1f) else 0f
    }

    fun dispose() {
        pointer.setResumed(false)
        captureEnabled = false
        diagnosticCapture = false
        detachGyro()
        inputManager?.unregisterInputDeviceListener(this)
        sink = null
        eventChannel.setStreamHandler(null)
        controlChannel.setMethodCallHandler(null)
    }
}
