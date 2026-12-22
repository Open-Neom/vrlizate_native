package com.vrlizate.native_plugin

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PerformanceHintManager
import android.os.Process
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.DisplayMetrics
import android.view.Display
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Read-only device, sensor, radio, audio and display snapshot.
 *
 * Refresh rates describe display modes, not achieved application FPS.
 * Reads only non-identifying hardware feature flags and active transport band
 * without triggering runtime permission prompts or changing display state.
 */
class VrDeviceCapabilitiesPlugin(
    private val activity: Activity,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler {
    private val channel = MethodChannel(messenger, "vrlizate/device_capabilities")
    private var performanceHintSession: PerformanceHintManager.Session? = null

    init {
        channel.setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "read" -> readFullSnapshot(result)
            "installedSpeechLocales" -> installedSpeechLocales(result)
            "readRuntimeEnvironment" -> result.success(readRuntimeEnvironment())
            "applyOrientationPolicy" -> {
                val automatic = call.argument<Boolean>("automatic") ?: false
                result.success(applyOrientationPolicy(automatic))
            }
            "setPerformanceHintTarget" -> {
                val targetDurationNs = (call.argument<Number>("targetDurationNanos")?.toLong()) ?: 0L
                result.success(setPerformanceHintTarget(targetDurationNs))
            }
            "reportPerformanceHintWork" -> {
                val actualDurationNs = (call.argument<Number>("actualDurationNanos")?.toLong()) ?: 0L
                result.success(reportPerformanceHintWork(actualDurationNs))
            }
            else -> result.notImplemented()
        }
    }

    /** Queries installed offline speech languages without starting a listening session. */
    private fun installedSpeechLocales(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < 33 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(activity)) {
            result.success(null)
            return
        }
        val recognizer = try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(activity)
        } catch (_: RuntimeException) {
            result.success(null)
            return
        }
        val handler = Handler(Looper.getMainLooper())
        var finished = false
        fun finish(languages: List<String>?) {
            if (finished) return
            finished = true
            handler.removeCallbacksAndMessages(null)
            recognizer.destroy()
            result.success(languages)
        }
        handler.postDelayed({ finish(null) }, 1500L)
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            recognizer.checkRecognitionSupport(intent, activity.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(support: RecognitionSupport) = finish(support.installedOnDeviceLanguages)
                override fun onError(error: Int) = finish(null)
            })
        } catch (_: RuntimeException) { finish(null) }
    }

    private fun readFullSnapshot(result: MethodChannel.Result) {
        try {
            val display = currentDisplay()
            val activeMode: Map<String, Any>?
            val supportedModes: List<Map<String, Any>>
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                activeMode = display?.mode?.let { mode ->
                    modeData(mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
                }
                supportedModes = display?.supportedModes?.mapNotNull { mode ->
                    modeData(mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
                } ?: emptyList()
            } else {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display?.getRealMetrics(metrics)
                activeMode = display?.let {
                    modeData(metrics.widthPixels, metrics.heightPixels, it.refreshRate)
                }
                supportedModes = emptyList()
            }

            val payload = mutableMapOf<String, Any?>(
                "manufacturer" to Build.MANUFACTURER,
                "model" to Build.MODEL,
                "androidSdk" to Build.VERSION.SDK_INT,
                "activeMode" to activeMode,
                "supportedModes" to supportedModes,
                "cpuCores" to Runtime.getRuntime().availableProcessors(),
            )
            payload.putAll(readMemoryAndSoc())
            payload.putAll(readSensorsAndHaptics())
            payload.putAll(readCameraAndRadioSupport())
            payload.putAll(readRuntimeEnvironment())
            result.success(payload)
        } catch (_: RuntimeException) {
            result.error("display_unavailable", "Could not read display capabilities", null)
        }
    }

    private fun readMemoryAndSoc(): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        try {
            val am = activity.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                if (info.totalMem > 0L) {
                    out["totalRamMb"] = (info.totalMem / (1024L * 1024L)).toInt()
                }
                out["isLowRamDevice"] = am.isLowRamDevice
            }
        } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val socMaker = Build.SOC_MANUFACTURER
            val socModel = Build.SOC_MODEL
            if (socMaker != Build.UNKNOWN && socMaker.isNotBlank()) out["socManufacturer"] = socMaker
            if (socModel != Build.UNKNOWN && socModel.isNotBlank()) out["socModel"] = socModel
            if (Build.VERSION.MEDIA_PERFORMANCE_CLASS > 0) {
                out["mediaPerformanceClass"] = Build.VERSION.MEDIA_PERFORMANCE_CLASS
            }
        }
        val npuProfile = VrHandAcceleratorPolicy.probeRuntime()
        out["hasQualcommHexagonNpu"] = npuProfile.hasQualcommHexagonNpu
        out["hasQnnHtpRuntime"] = npuProfile.hasQnnHtpRuntime
        out["preferredHandMlBackend"] = npuProfile.preferredBackend
        out["handTargetLongSidePx"] = npuProfile.targetLongSidePx
        return out
    }

    private fun readSensorsAndHaptics(): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        try {
            val sm = activity.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            out["hasHardwareGyroscope"] = gyro != null
            out["hasGameRotationVector"] = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null
            if (gyro != null && gyro.minDelay > 0) {
                out["minGyroDelayUs"] = gyro.minDelay
            }
        } catch (_: Exception) {}
        try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (activity.applicationContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                    ?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                activity.applicationContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            val hasVibrator = vibrator?.hasVibrator() == true
            out["hasVibrator"] = hasVibrator
            if (hasVibrator && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                out["hasLinearHaptics"] = vibrator!!.areAllPrimitivesSupported(
                    VibrationEffect.Composition.PRIMITIVE_TICK,
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                )
            } else {
                out["hasLinearHaptics"] = false
            }
        } catch (_: Exception) {}
        return out
    }

    private fun readCameraAndRadioSupport(): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        try {
            val pm = activity.applicationContext.packageManager
            out["hasConcurrentCameras"] = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_CONCURRENT)
            } else {
                false
            }
            out["supportsWifiAware"] = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                pm.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
            } else {
                false
            }
        } catch (_: Exception) {}
        try {
            val wm = activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                out["supportsWifi5Ghz"] = wm.is5GHzBandSupported
                out["supportsWifiP2p"] = wm.isP2pSupported
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    out["supportsWifi6Ghz"] = wm.is6GHzBandSupported
                    out["supportsStaApConcurrency"] = wm.isStaApConcurrencySupported
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun readRuntimeEnvironment(): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        try {
            val cm = activity.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) cm?.activeNetwork else null
            val caps = if (network != null) cm?.getNetworkCapabilities(network) else null
            val wifiConnected = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val cellularConnected = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            out["wifiConnected"] = wifiConnected
            out["cellularConnected"] = cellularConnected
            var freqMhz: Int? = null
            if (wifiConnected && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val transportWifi = caps?.transportInfo as? WifiInfo
                if (transportWifi != null && transportWifi.frequency > 0) {
                    freqMhz = transportWifi.frequency
                }
            }
            if (wifiConnected && freqMhz == null) {
                val wm = activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val legacyFreq = wm?.connectionInfo?.frequency ?: 0
                if (legacyFreq > 0) freqMhz = legacyFreq
            }
            if (freqMhz != null) out["wifiFrequencyMhz"] = freqMhz
        } catch (_: Exception) {}
        try {
            val am = activity.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                out["audioOutputKind"] = classifyAudioOutput(devices)
            }
        } catch (_: Exception) {}
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val pm = activity.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null) {
                    out["thermalStatus"] = pm.currentThermalStatus
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val headroom = pm.getThermalHeadroom(10)
                        if (headroom.isFinite() && headroom >= 0f) {
                            out["thermalHeadroom"] = headroom.toDouble()
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        out.putAll(readDisplayPostureEnvironment())
        return out
    }

    /**
     * Evaluates foldable/tablet physical display geometry (`LARGE_SW_DP = 600`,
     * `NEAR_SQUARE = 1.25`) and distinguishes real external desktop / Samsung DeX
     * monitors (`displayId != DEFAULT_DISPLAY`, non-casting) from wireless
     * Miracast / screen-capture virtual displays (`isCastingActive`).
     */
    private fun readDisplayPostureEnvironment(): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        try {
            val display = currentDisplay()
            val displayId = display?.displayId ?: Display.DEFAULT_DISPLAY
            val isDefaultDisplay = displayId == Display.DEFAULT_DISPLAY

            val dm = activity.applicationContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val allDisplays = dm?.displays ?: emptyArray()

            var castingDetected = false
            for (d in allDisplays) {
                if (d.displayId != Display.DEFAULT_DISPLAY && isLikelyCastingDisplay(d)) {
                    castingDetected = true
                    break
                }
            }

            val dexEnabled = isSamsungDexEnabled(activity.resources.configuration)
            val currentIsCasting = display != null && !isDefaultDisplay && isLikelyCastingDisplay(display)
            val isExternalDesktopDisplay =
                !isDefaultDisplay && !currentIsCasting && (dexEnabled || (display?.flags ?: 0) and Display.FLAG_PRESENTATION != 0 || allDisplays.size > 1)

            val (maxW, maxH, density) = readMaximumPhysicalMetrics(display)
            val safeDensity = if (density > 0.25f) density else 1.0f
            val shortPx = minOf(maxW, maxH).coerceAtLeast(1)
            val longPx = maxOf(maxW, maxH).coerceAtLeast(1)
            val swDp = shortPx / safeDensity
            val aspect = longPx.toFloat() / shortPx.toFloat()

            val formFactor = when {
                isExternalDesktopDisplay && !castingDetected -> "externalDesktopMonitor"
                swDp >= LARGE_SW_DP && aspect < NEAR_SQUARE_ASPECT -> "unfoldedNearSquareFoldable"
                swDp >= LARGE_SW_DP -> "landscapeTablet"
                else -> "phone"
            }
            val recommendedSensorLandscape =
                formFactor == "phone" || formFactor == "landscapeTablet"

            out["displayId"] = displayId
            out["isDefaultDisplay"] = isDefaultDisplay
            out["isCastingActive"] = castingDetected || currentIsCasting
            out["isExternalDesktopDisplay"] = isExternalDesktopDisplay && !castingDetected
            out["dexDesktopMode"] = dexEnabled
            out["maxDisplayWidthPx"] = maxW
            out["maxDisplayHeightPx"] = maxH
            out["displayDensity"] = safeDensity.toDouble()
            out["smallestWidthDp"] = swDp.toDouble()
            out["displayAspectRatio"] = aspect.toDouble()
            out["displayFormFactor"] = formFactor
            out["recommendedSensorLandscape"] = recommendedSensorLandscape
        } catch (_: Exception) {}
        return out
    }

    private fun applyOrientationPolicy(automatic: Boolean): Map<String, Any?> {
        val env = readDisplayPostureEnvironment()
        val lockLandscape = !automatic && (env["recommendedSensorLandscape"] as? Boolean ?: true)
        activity.requestedOrientation = if (lockLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        val response = env.toMutableMap()
        response["appliedSensorLandscape"] = lockLandscape
        return response
    }

    private fun readMaximumPhysicalMetrics(display: Display?): Triple<Int, Int, Float> {
        val density = activity.resources.displayMetrics.density
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = activity.windowManager.maximumWindowMetrics.bounds
            val w = bounds.width()
            val h = bounds.height()
            if (w > 0 && h > 0) {
                return Triple(w, h, density)
            }
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        val w = if (metrics.widthPixels > 0) metrics.widthPixels else activity.resources.displayMetrics.widthPixels
        val h = if (metrics.heightPixels > 0) metrics.heightPixels else activity.resources.displayMetrics.heightPixels
        val d = if (metrics.density > 0f) metrics.density else density
        return Triple(w, h, d)
    }

    private fun isLikelyCastingDisplay(display: Display): Boolean {
        val name = (display.name ?: "").lowercase()
        if (name.contains("cast") ||
            name.contains("miracast") ||
            name.contains("wifi") ||
            name.contains("wireless") ||
            name.contains("screenrecord") ||
            name.contains("virtual") ||
            name.contains("scrcpy")
        ) {
            return true
        }
        // Public virtual presentation displays without secure/HDMI desktop mode
        // created while the user remains on DEFAULT_DISPLAY are treated as cast mirrors.
        val flags = display.flags
        val isPublicVirtual = (flags and Display.FLAG_PRESENTATION) == 0 &&
            (flags and Display.FLAG_PRIVATE) == 0 &&
            display.displayId != Display.DEFAULT_DISPLAY &&
            !isSamsungDexEnabled(activity.resources.configuration)
        return isPublicVirtual
    }

    private fun isSamsungDexEnabled(config: Configuration): Boolean {
        return try {
            val field = config.javaClass.getDeclaredField("semDesktopModeEnabled")
            val enabledConst = config.javaClass.getDeclaredField("SEM_DESKTOP_MODE_ENABLED")
            field.getInt(config) == enabledConst.getInt(null)
        } catch (_: Exception) {
            false
        }
    }

    private fun classifyAudioOutput(devices: Array<AudioDeviceInfo>): String {
        var hasBleAudio = false
        var hasUsb = false
        var hasWired = false
        var hasBluetoothA2dp = false
        for (dev in devices) {
            when (dev.type) {
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY -> hasUsb = true
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_LINE_ANALOG,
                AudioDeviceInfo.TYPE_AUX_LINE -> hasWired = true
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> hasBluetoothA2dp = true
                else -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                dev.type == AudioDeviceInfo.TYPE_BLE_BROADCAST))
                    ) {
                        hasBleAudio = true
                    }
                }
            }
        }
        return when {
            hasUsb -> "usb"
            hasWired -> "wired"
            hasBleAudio -> "bleAudio"
            hasBluetoothA2dp -> "bluetoothA2dp"
            else -> "speaker"
        }
    }

    @Suppress("DEPRECATION")
    private fun currentDisplay(): Display? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display ?: activity.windowManager.defaultDisplay
        } else {
            activity.windowManager.defaultDisplay
        }

    private fun modeData(width: Int, height: Int, refreshRate: Float): Map<String, Any>? {
        if (width <= 0 || height <= 0 || !refreshRate.isFinite() || refreshRate <= 0) return null
        return mapOf(
            "widthPixels" to width,
            "heightPixels" to height,
            "refreshRateHz" to refreshRate.toDouble(),
        )
    }

    private fun setPerformanceHintTarget(targetDurationNanos: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        try {
            if (targetDurationNanos <= 0L) {
                closePerformanceHintSession()
                return true
            }
            val existing = performanceHintSession
            if (existing != null) {
                existing.updateTargetWorkDuration(targetDurationNanos)
                return true
            }
            val manager = activity.applicationContext
                .getSystemService(Context.PERFORMANCE_HINT_SERVICE) as? PerformanceHintManager
                ?: return false
            val session = manager.createHintSession(
                intArrayOf(Process.myTid()),
                targetDurationNanos,
            ) ?: return false
            performanceHintSession = session
            return true
        } catch (_: Exception) {
            return false
        }
    }

    private fun reportPerformanceHintWork(actualDurationNanos: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || actualDurationNanos <= 0L) {
            return false
        }
        val session = performanceHintSession ?: return false
        return try {
            session.reportActualWorkDuration(actualDurationNanos)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun closePerformanceHintSession() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                performanceHintSession?.close()
            } catch (_: Exception) {}
        }
        performanceHintSession = null
    }

    fun dispose() {
        closePerformanceHintSession()
        channel.setMethodCallHandler(null)
    }

    companion object {
        private const val LARGE_SW_DP = 600f
        private const val NEAR_SQUARE_ASPECT = 1.25f
    }
}
