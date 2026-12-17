package com.vrlizate.native_plugin

import android.app.Activity
import android.content.Context
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View

/** Owns only the focused activity's pointer. There is no background listener
 *  for key presses, accessibility service or system-wide remapping. */
internal class VrParkPointer(
    private val activity: Activity,
    private val motion: (String, Double, Double) -> Unit,
    private val button: (String, Int, Boolean) -> Unit,
    private val reset: () -> Unit,
) : InputManager.InputDeviceListener {
    private val inputs = activity.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val main = Handler(Looper.getMainLooper())
    private var resumed = false
    private var focused = false
    private var owner: View? = null
    private var retries = 0
    private val retry = Runnable {
        val target = owner ?: return@Runnable
        if (Build.VERSION.SDK_INT < 26 || !foreground || !target.hasWindowFocus() ||
            target.hasPointerCapture() || hasCompetingMouse) return@Runnable
        // The focused Flutter view may have changed during the mode switch.
        if (target !== (activity.currentFocus ?: activity.window.decorView)) {
            refresh()
        } else {
            target.requestPointerCapture()
            scheduleCheck()
        }
    }

    private fun scheduleCheck() {
        if (Build.VERSION.SDK_INT < 26 || owner == null) return
        val delay = VrParkInput.retryDelay(retries, foreground, owner?.hasPointerCapture() == true) ?: return
        main.removeCallbacks(retry)
        retries++
        main.postDelayed(retry, delay)
    }

    fun onCaptureChanged(captured: Boolean) {
        if (captured) {
            main.removeCallbacks(retry)
            retries = 0
        } else if (owner != null && foreground) {
            // Forget held keys when a dialog interrupts a press.
            clear()
            scheduleCheck()
        }
    }

    private val buttons = VrParkInput.Buttons()
    private var motionButtons = 0
    private var keyButtons = 0
    private var previousX = Float.NaN
    private var previousY = Float.NaN
    private val idle = Runnable { motion("VR-PARK", 0.0, 0.0) }
    var hasCompetingMouse = false
        private set
    var activeDevice: Int? = null
    val foreground get() = resumed && focused

    fun setResumed(value: Boolean) {
        if (resumed == value) return
        resumed = value
        if (value) {
            focused = activity.hasWindowFocus()
            inputs.registerInputDeviceListener(this, main)
        } else {
            inputs.unregisterInputDeviceListener(this)
        }
        refresh()
    }

    fun setFocused(value: Boolean) {
        focused = value
        refresh()
    }

    override fun onInputDeviceAdded(deviceId: Int) = refresh()
    override fun onInputDeviceChanged(deviceId: Int) = refresh()
    override fun onInputDeviceRemoved(deviceId: Int) {
        if (deviceId == activeDevice) clear()
        refresh()
    }

    private fun refresh() {
        if (!foreground) clear()
        if (Build.VERSION.SDK_INT < 26) return
        // Android's lock affects *all* mice. Leave it off if a different
        // physical mouse is also attached. Its input must reach Flutter.
        // Android changes the device source to MOUSE_RELATIVE on capture and
        // sends onInputDeviceChanged. Treat both as the same attached mouse.
        val mice = if (!foreground) emptyList() else inputs.inputDeviceIds.asList()
            .mapNotNull { inputs.getInputDevice(it) }
            .filter { !it.isVirtual && (Build.VERSION.SDK_INT < 29 || it.isExternal) &&
                VrParkInput.isMouse(it.sources) }
        val remote = mice.any(VrParkInput::isRemote)
        val other = mice.any { !VrParkInput.isRemote(it) }
        hasCompetingMouse = remote && other
        val lock = VrParkInput.shouldLock(resumed, focused, remote, other)
        val target = if (lock) activity.currentFocus ?: activity.window.decorView else null
        // InputDeviceChanged can arrive before hasPointerCapture() is true.
        // A pending request must not be released and reissued in that callback.
        if (owner === target) return
        main.removeCallbacks(retry)
        retries = 0
        val previous = owner
        owner = null
        previous?.let {
            it.setOnCapturedPointerListener(null)
            it.releasePointerCapture()
        }
        owner = target
        target?.setOnCapturedPointerListener { _, event -> handle(event) }
        target?.requestPointerCapture()
        scheduleCheck()
    }

    private fun relativeAxis(event: MotionEvent, axis: Int, fallback: Float): Float {
        val raw = event.getAxisValue(axis)
        return if (raw != 0f) raw else fallback
    }

    fun clear() {
        main.removeCallbacks(idle)
        previousX = Float.NaN
        previousY = Float.NaN
        buttons.clear()
        motionButtons = 0
        keyButtons = 0
        if (activeDevice != null) reset()
        activeDevice = null
    }

    fun sideKey(device: InputDevice, mask: Int, pressed: Boolean, eventTime: Long) {
        activeDevice = device.id
        keyButtons = if (pressed) keyButtons or mask else keyButtons and mask.inv()
        updateButtons(device.name, eventTime)
    }

    private fun updateButtons(name: String, eventTime: Long) {
        buttons.update(motionButtons or keyButtons, eventTime) { key, down ->
            button(name, key, down)
        }
    }

    fun handle(event: MotionEvent): Boolean {
        if (!foreground || !VrParkInput.isMouse(event.source)) return false
        val device = event.device ?: return false
        if (!VrParkInput.isRemote(device)) return false
        if (Build.VERSION.SDK_INT >= 26 && !hasCompetingMouse &&
            !event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) &&
            owner?.hasPointerCapture() != true) {
            // A genuine absolute sample can arrive after Android revokes a lock.
            if (owner == null) refresh() else if (retries == 0) scheduleCheck()
        }
        activeDevice = device.id
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            clear()
            return true
        }
        motionButtons = if (action == MotionEvent.ACTION_UP) 0 else event.buttonState
        updateButtons(device.name, event.eventTime)
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE) {
            val relative = event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)
            // The first absolute sample only establishes a baseline while
            // Android is granting capture. Never treat its screen position as a delta.
            val dx = if (relative) relativeAxis(event, MotionEvent.AXIS_RELATIVE_X, event.x)
                else event.x - previousX
            val dy = if (relative) relativeAxis(event, MotionEvent.AXIS_RELATIVE_Y, event.y)
                else event.y - previousY
            previousX = event.x
            previousY = event.y
            if (dx.isFinite() && dy.isFinite() && (dx != 0f || dy != 0f)) {
                // VR-PARK relative reports are HID counts (15 to 17 at full
                // travel on the paired remote), independent of screen density.
                val scale = if (relative) 16.0 else 32.0 * activity.resources.displayMetrics.density
                motion(device.name, (dx / scale).coerceIn(-1.0, 1.0),
                    (dy / scale).coerceIn(-1.0, 1.0))
                main.removeCallbacks(idle)
                main.postDelayed(idle, 120L)
            }
        }
        // Consume mouse scroll, hover and clicks even during a route change.
        // Never re-inject them as taps into Android or a Flutter form.
        return true
    }
}
