package com.vrlizate.native_plugin

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import io.flutter.view.TextureRegistry

/**
 * Official Android FlutterPlugin entry point for `vrlizate_native`.
 *
 * Automatically wires all VRlizate native hardware bridges when attached to a
 * host [Activity]:
 * - `VrVisionInferencePlugin` (MediaPipe 21-pt hands, ML Kit pose & QR)
 * - `VrSpatialTrackingPlugin` (ARCore 6DoF, Depth & Passthrough)
 * - `VrHardwareControllerPlugin` (LinYuvo KS31/42/52/53, Joy-Con, PS5, Xbox, VR-PARK)
 * - `VrDeviceCapabilitiesPlugin` (refresh rate, Wi-Fi band, thermal status)
 * - `VrUltrasonicSonarPlugin` (experimental acoustic echo sensor)
 * - `VrSafDescriptorPlugin` (Android SAF zero-copy `fd:` descriptor bridge)
 * - `vrlizate/system_settings` and `vrlizate/share_intent`
 *
 * Host Activities can forward lifecycle & hardware input events via the static
 * companion helpers (`VrlizateNativePlugin.dispatchKeyEvent`, etc.).
 */
class VrlizateNativePlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.ActivityResultListener {

    private var messenger: BinaryMessenger? = null
    private var textureRegistry: TextureRegistry? = null
    private var activityBinding: ActivityPluginBinding? = null
    private var activity: Activity? = null

    private var visionInference: VrVisionInferencePlugin? = null
    private var spatialTracking: VrSpatialTrackingPlugin? = null
    private var deviceCapabilities: VrDeviceCapabilitiesPlugin? = null
    private var ultrasonicSonar: VrUltrasonicSonarPlugin? = null
    private var safDescriptor: VrSafDescriptorPlugin? = null
    private var hardwareController: VrHardwareControllerPlugin? = null
    private var systemSettings: MethodChannel? = null
    private var shareIntentChannel: MethodChannel? = null
    private var pendingSharedPayload: Map<String, String?>? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        messenger = binding.binaryMessenger
        textureRegistry = binding.textureRegistry
        activeInstance = this
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        disposeAll()
        messenger = null
        textureRegistry = null
        if (activeInstance === this) {
            activeInstance = null
        }
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        attachActivity(binding)
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        attachActivity(binding)
    }

    override fun onDetachedFromActivityForConfigChanges() {
        detachActivity()
    }

    override fun onDetachedFromActivity() {
        detachActivity()
    }

    private fun attachActivity(binding: ActivityPluginBinding) {
        detachActivity()
        val hostActivity = binding.activity
        val binaryMessenger = messenger ?: return
        val textures = textureRegistry ?: return

        activityBinding = binding
        activity = hostActivity
        binding.addActivityResultListener(this)

        pendingSharedPayload = extractSharedPayload(hostActivity.intent)

        val vision = VrVisionInferencePlugin(hostActivity, binaryMessenger)
        visionInference = vision
        spatialTracking = VrSpatialTrackingPlugin(
            hostActivity,
            binaryMessenger,
            textures,
            vision,
        )
        deviceCapabilities = VrDeviceCapabilitiesPlugin(hostActivity, binaryMessenger)
        ultrasonicSonar = VrUltrasonicSonarPlugin(hostActivity, binaryMessenger)
        safDescriptor = VrSafDescriptorPlugin(hostActivity, binaryMessenger)
        hardwareController = VrHardwareControllerPlugin(hostActivity, binaryMessenger)

        systemSettings = MethodChannel(binaryMessenger, "vrlizate/system_settings").also { ch ->
            ch.setMethodCallHandler { call, result ->
                if (call.method == "open") {
                    result.success(openSystemSettings(hostActivity, call.arguments as? String))
                } else {
                    result.notImplemented()
                }
            }
        }
        shareIntentChannel = MethodChannel(binaryMessenger, "vrlizate/share_intent").also { ch ->
            ch.setMethodCallHandler { call, result ->
                if (call.method == "getInitialSharedText") {
                    val payload = pendingSharedPayload ?: extractSharedPayload(hostActivity.intent)
                    pendingSharedPayload = null
                    result.success(payload)
                } else {
                    result.notImplemented()
                }
            }
        }
    }

    private fun detachActivity() {
        activityBinding?.removeActivityResultListener(this)
        activityBinding = null
        activity = null
        disposeAll()
    }

    private fun disposeAll() {
        shareIntentChannel?.setMethodCallHandler(null)
        shareIntentChannel = null
        systemSettings?.setMethodCallHandler(null)
        systemSettings = null
        spatialTracking?.dispose()
        spatialTracking = null
        deviceCapabilities?.dispose()
        deviceCapabilities = null
        ultrasonicSonar?.dispose()
        ultrasonicSonar = null
        visionInference?.dispose()
        visionInference = null
        safDescriptor?.dispose()
        safDescriptor = null
        hardwareController?.dispose()
        hardwareController = null
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        return safDescriptor?.onActivityResult(requestCode, resultCode, data) == true
    }

    private fun extractSharedPayload(intent: Intent?): Map<String, String?>? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val type = intent.type ?: return null
        if (!type.startsWith("text/")) return null
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
        if (text.isNullOrEmpty()) return null
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim()
        return mapOf("text" to text, "subject" to subject)
    }

    private fun openSystemSettings(host: Activity, page: String?): Boolean {
        val destination = when (page) {
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "notifications" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, host.packageName)
            } else {
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${host.packageName}"),
                )
            }
            else -> return false
        }
        return try {
            host.startActivity(destination)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    companion object {
        @Volatile
        private var activeInstance: VrlizateNativePlugin? = null

        @JvmStatic
        fun onResume() {
            val p = activeInstance ?: return
            p.hardwareController?.setResumed(true)
            p.spatialTracking?.onResume()
            p.visionInference?.onResume()
        }

        @JvmStatic
        fun onPause() {
            val p = activeInstance ?: return
            p.hardwareController?.setResumed(false)
            p.spatialTracking?.onPause()
            p.visionInference?.onPause()
        }

        @JvmStatic
        fun onWindowFocusChanged(hasFocus: Boolean) {
            activeInstance?.hardwareController?.setFocused(hasFocus)
        }

        @JvmStatic
        fun onPointerCaptureChanged(hasCapture: Boolean) {
            activeInstance?.hardwareController?.onPointerCaptureChanged(hasCapture)
        }

        @JvmStatic
        fun dispatchTouchEvent(event: MotionEvent): Boolean =
            activeInstance?.hardwareController?.handleMouse(event) == true

        @JvmStatic
        fun dispatchTrackballEvent(event: MotionEvent): Boolean =
            activeInstance?.hardwareController?.handleMouse(event) == true

        @JvmStatic
        fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
            activeInstance?.hardwareController?.onGenericMotionEvent(event) == true

        @JvmStatic
        fun dispatchKeyEvent(event: KeyEvent): Boolean =
            activeInstance?.hardwareController?.dispatchKeyEvent(event) == true

        @JvmStatic
        fun onConfigurationChanged(newConfig: Configuration) {
            activeInstance?.spatialTracking?.updateDisplayGeometry()
        }

        @JvmStatic
        fun onNewIntent(intent: Intent): Boolean {
            val p = activeInstance ?: return false
            val shared = p.extractSharedPayload(intent) ?: return false
            val ch = p.shareIntentChannel
            if (ch != null) {
                ch.invokeMethod("onSharedText", shared)
            } else {
                p.pendingSharedPayload = shared
            }
            return true
        }
    }
}
