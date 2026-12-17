package com.vrlizate.native_plugin

import android.app.Activity
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlin.math.abs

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

    private var activeGyroDeviceId: Int? = null
    private var activeGyroHand: String? = null
    private var activeGyroManager: SensorManager? = null
    private var lastGyroTimestampNs: Long = 0L
    private var lastGyroEmitNs: Long = 0L

    private var leftSplitDeviceId: Int? = null
    private var rightSplitDeviceId: Int? = null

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

    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_GYROSCOPE) return
            if (!pointer.foreground || (!captureEnabled && !diagnosticCapture)) return
            val ts = event.timestamp
            val prev = lastGyroTimestampNs
            lastGyroTimestampNs = ts
            if (prev == 0L) return

            val dtNs = ts - prev
            if (dtNs <= 0L) return
            val dtSec = (dtNs / 1_000_000_000.0).coerceIn(0.0, 0.05)

            // Throttle to ~60 Hz so we never flood the Flutter platform channel.
            if (ts - lastGyroEmitNs < 14_000_000L) return

            val gx = event.values.getOrNull(0) ?: 0f
            val gy = event.values.getOrNull(1) ?: 0f
            val gz = event.values.getOrNull(2) ?: 0f
            if (abs(gx) < 0.015f && abs(gy) < 0.015f && abs(gz) < 0.015f) return

            lastGyroEmitNs = ts
            val devId = activeGyroDeviceId
            val devName = devId?.let { InputDevice.getDevice(it)?.name }
            emitOnMain(
                hashMapOf<String, Any?>(
                    "type" to "gyro",
                    "deviceId" to devId,
                    "deviceName" to devName,
                    "hand" to activeGyroHand,
                    "gx" to gx.toDouble(),
                    "gy" to gy.toDouble(),
                    "gz" to gz.toDouble(),
                    "dt" to dtSec,
                )
            )
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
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
            else -> result.notImplemented()
        }
    }

    override fun onInputDeviceAdded(deviceId: Int) {
        scanAndPublishPrimaryDevice()
    }

    override fun onInputDeviceRemoved(deviceId: Int) {
        if (activeGyroDeviceId == deviceId) {
            detachGyro()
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

            // Split dual-hand Left controller (e.g. LinYuvo KS31/KS42/KS52 L or Joy-Con L):
            // updates only walk stick + D-pad + L trigger, preserving the Right hand's state.
            if (splitHand == "left") {
                val changed =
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
                if (device != null && activeGyroDeviceId == null) {
                    attachGyroIfAvailable(device, hand = "left")
                }
                activeSink.success(
                    hashMapOf<String, Any?>(
                        "type" to "motion",
                        "deviceId" to device?.id,
                        "deviceName" to device?.name,
                        "hand" to "left",
                        "axisX" to x.toDouble(),
                        "axisY" to y.toDouble(),
                        "rightX" to prevRightX.toDouble(),
                        "rightY" to prevRightY.toDouble(),
                        "hasRightStick" to (rightSplitDeviceId != null),
                        "hatX" to hx.toDouble(),
                        "hatY" to hy.toDouble(),
                        "lTrigger" to lt.toDouble(),
                        "rTrigger" to prevRTrigger.toDouble(),
                    )
                )
                return true
            }

            // Split dual-hand Right controller (e.g. LinYuvo KS31/KS42/KS52 R or Joy-Con R):
            // routes its thumbstick into rightX/rightY (360° look) without clearing walk state.
            if (splitHand == "right") {
                val rx = if (abs(secondX) >= abs(x)) secondX else x
                val ry = if (abs(secondY) >= abs(y)) secondY else y
                val effRt = maxOf(rt, lt)
                val changed =
                    abs(rx - prevRightX) > 0.005f ||
                    abs(ry - prevRightY) > 0.005f ||
                    abs(effRt - prevRTrigger) > 0.01f
                if (!changed) return true
                prevRightX = rx
                prevRightY = ry
                prevRTrigger = effRt
                if (device != null && activeGyroDeviceId != device.id) {
                    attachGyroIfAvailable(device, hand = "right")
                }
                activeSink.success(
                    hashMapOf<String, Any?>(
                        "type" to "motion",
                        "deviceId" to device?.id,
                        "deviceName" to device?.name,
                        "hand" to "right",
                        "axisX" to prevAxisX.toDouble(),
                        "axisY" to prevAxisY.toDouble(),
                        "rightX" to rx.toDouble(),
                        "rightY" to ry.toDouble(),
                        "hasRightStick" to true,
                        "hatX" to prevHatX.toDouble(),
                        "hatY" to prevHatY.toDouble(),
                        "lTrigger" to prevLTrigger.toDouble(),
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

            val changed =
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

            if (device != null && activeGyroDeviceId != device.id) {
                attachGyroIfAvailable(device)
            }

            activeSink.success(
                hashMapOf<String, Any?>(
                    "type" to "motion",
                    "deviceId" to device?.id,
                    "deviceName" to device?.name,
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
        if (keyCode == KeyEvent.KEYCODE_POWER ||
            keyCode == KeyEvent.KEYCODE_HOME ||
            keyCode == KeyEvent.KEYCODE_APP_SWITCH
        ) {
            return false
        }

        val device = event.device
        val src = event.source
        val fromGamepad =
            (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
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
            fromGamepad && (
                keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            )
        val isControllerBackOrEnter =
            fromGamepad && (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ENTER)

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

        for (id in ids) {
            val dev = InputDevice.getDevice(id) ?: continue
            if (dev.isVirtual) continue
            val score = scoreControllerCandidate(dev)
            if (score <= 0) continue

            val hand = VrSplitControllerMatcher.inferHand(
                name = dev.name,
                vendorId = dev.vendorId,
                productId = dev.productId,
            )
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

        // Dual-hand split pair (e.g. LinYuvo KS31 / KS42 / KS52 or Joy-Con L + R):
        // fuse both halves into a unified standing VR pair, preferring the Right
        // hand's gyroscope as the primary 3DoF laser pointer.
        val hasSplitPair = bestLeft != null && bestRight != null
        val singleVerifiedSplit = (bestLeft ?: bestRight)?.let {
            VrSplitControllerMatcher.matchVerifiedProfileId(it.name) != null
        } == true

        if (hasSplitPair || singleVerifiedSplit) {
            val primary = bestRight ?: bestLeft!!
            val verifiedId = VrSplitControllerMatcher.matchVerifiedProfileId(
                bestLeft?.name,
                bestRight?.name,
            )
            val rightGyro = bestRight != null && hasDeviceGyroscope(bestRight)
            val leftGyro = bestLeft != null && hasDeviceGyroscope(bestLeft)
            val hasGyro = rightGyro || leftGyro
            val gyroTarget = if (rightGyro) bestRight else if (leftGyro) bestLeft else null
            if (gyroTarget != null && pointer.foreground && sink != null && (captureEnabled || diagnosticCapture)) {
                val gyroHand = if (rightGyro) "right" else "left"
                pointer.activeDevice = gyroTarget.id
                attachGyroIfAvailable(gyroTarget, hand = gyroHand)
            } else {
                detachGyro()
            }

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
            val hasVibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                listOfNotNull(bestLeft, bestRight).any { it.vibratorManager.vibratorIds.isNotEmpty() }
            } else {
                false
            }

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
                    "hasLeftStick" to hasLeftStick,
                    "hasRightStick" to hasRightStick,
                    "hasDpadHat" to hasHat,
                    "hasAnalogTriggers" to hasTriggers,
                    "hasGyroscope" to hasGyro,
                    "hasTouchpad" to false,
                    "isAirMouse" to false,
                    "hasVibrator" to hasVibrator,
                )
            )
            return
        }

        if (bestDevice == null) {
            detachGyro()
            emitOnMain(hashMapOf<String, Any?>("type" to "device", "connected" to false))
            return
        }

        val hasGyro = hasDeviceGyroscope(bestDevice)
        if (hasGyro && pointer.foreground && sink != null && (captureEnabled || diagnosticCapture)) {
            pointer.activeDevice = bestDevice.id
            attachGyroIfAvailable(bestDevice)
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
        val hasVibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            bestDevice.vibratorManager.vibratorIds.isNotEmpty()
        } else {
            false
        }
        val verifiedId = VrSplitControllerMatcher.matchVerifiedProfileId(bestDevice.name)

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
                "hasLeftStick" to hasLeft,
                "hasRightStick" to hasRight,
                "hasDpadHat" to hasHat,
                "hasAnalogTriggers" to hasTriggers,
                "hasGyroscope" to hasGyro,
                "hasTouchpad" to hasTouchpad,
                "isAirMouse" to isAirMouse,
                "hasVibrator" to hasVibrator,
            )
        )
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

    private fun attachGyroIfAvailable(device: InputDevice, hand: String? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (activeGyroDeviceId == device.id) return
        detachGyro()
        try {
            val mgr = device.sensorManager
            val gyro = mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
            lastGyroTimestampNs = 0L
            lastGyroEmitNs = 0L
            if (mgr.registerListener(gyroListener, gyro, SensorManager.SENSOR_DELAY_GAME)) {
                activeGyroDeviceId = device.id
                activeGyroHand = hand
                activeGyroManager = mgr
            }
        } catch (_: Throwable) {
            detachGyro()
        }
    }

    private fun detachGyro() {
        val mgr = activeGyroManager
        activeGyroManager = null
        activeGyroDeviceId = null
        activeGyroHand = null
        lastGyroTimestampNs = 0L
        lastGyroEmitNs = 0L
        if (mgr != null) {
            try {
                mgr.unregisterListener(gyroListener)
            } catch (_: Throwable) {
                // Guards against the known Android 12 InputDeviceSensorManager CME bug.
            }
        }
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
        val flat = device?.getMotionRange(axis, event.source)?.flat ?: 0.05f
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
