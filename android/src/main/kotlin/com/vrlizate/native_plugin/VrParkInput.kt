package com.vrlizate.native_plugin

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent

/** The VR-PARK advertises a mouse and keyboard as well as a gamepad.
 *  Never use the vendor ID alone, which other (non-controller) devices share. */
internal object VrParkInput {
    private val model = Regex("VR[- ]?PARK(?:[ -]Y1)?", RegexOption.IGNORE_CASE)

    fun matches(name: String?, id: Int, virtual: Boolean): Boolean =
        id > 0 && !virtual && name != null && model.matches(name.trim())

    fun isRemote(device: InputDevice?): Boolean =
        device != null && matches(device.name, device.id, device.isVirtual)

    // Both samples have already passed the device dead zone.
    fun useAlternateAxes(x: Float, y: Float) = x == 0f && y == 0f

    fun isMouse(source: Int): Boolean =
        source and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE ||
            source and InputDevice.SOURCE_MOUSE_RELATIVE == InputDevice.SOURCE_MOUSE_RELATIVE

    fun shouldLock(resumed: Boolean, focused: Boolean, remoteMouse: Boolean, otherMouse: Boolean) =
        resumed && focused && remoteMouse && !otherMouse

    // A window transition can revoke capture even when the controller and
    // activity remain the same. Never poll on every frame or retry off-screen.
    fun retryDelay(attempt: Int, foreground: Boolean, captured: Boolean): Long? {
        if (!foreground || captured) return null
        return when (attempt) {
            0 -> 80L
            1 -> 240L
            2 -> 600L
            else -> null
        }
    }

    // The same side trigger can generate both a mouse mask and an Android
    // navigation key. Collapse them before emitting any gamepad edges.
    fun sideMask(key: Int, source: Int, remote: Boolean): Int {
        if (!remote || !isMouse(source)) return 0
        return when (key) {
            KeyEvent.KEYCODE_BACK -> MotionEvent.BUTTON_BACK
            KeyEvent.KEYCODE_FORWARD -> MotionEvent.BUTTON_FORWARD
            else -> 0
        }
    }

    // Gamepad firmware reports the front triggers as shoulder buttons.
    // The mouse path already emits logical A/B and must bypass this table.
    fun gamepadKey(code: Int): Int = when (code) {
        KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_R2 -> KeyEvent.KEYCODE_BUTTON_A
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_L2 -> KeyEvent.KEYCODE_BUTTON_B
        KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_BUTTON_R1
        KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BUTTON_L1
        else -> code
    }

    // On the paired VR-PARK the upper trigger is PRIMARY and the lower
    // trigger is BACK (mask + synthetic key). Keep the two independent.
    fun logicalButtons(mask: Int): Int {
        val buttons = mask and (MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY or
            MotionEvent.BUTTON_TERTIARY or MotionEvent.BUTTON_FORWARD)
        return if (mask and MotionEvent.BUTTON_BACK != 0) buttons or MotionEvent.BUTTON_SECONDARY else buttons
    }

    // Merge the redundant Android edges and filter contact bounce per
    // trigger. Pressing B immediately after A must still work.
    class Buttons {
        private var previous = 0
        private val a = Trigger()
        private val b = Trigger()

        fun update(raw: Int, time: Long, emit: (Int, Boolean) -> Unit) {
            val next = logicalButtons(raw)
            if (previous == next) return
            val old = previous
            previous = next
            buttonEvents(old, next) { code, down ->
                val deliver = when (code) {
                    KeyEvent.KEYCODE_BUTTON_A -> a.accept(down, time)
                    KeyEvent.KEYCODE_BUTTON_B -> b.accept(down, time)
                    else -> true
                }
                if (deliver) emit(code, down)
            }
        }

        fun clear() {
            previous = 0
            a.clear()
            b.clear()
        }
    }

    class Trigger {
        private val quietMs = 64L
        private var lastDown = -quietMs
        private var accepted = false

        fun accept(down: Boolean, time: Long): Boolean {
            if (down) {
                accepted = time - lastDown >= quietMs
                if (accepted) lastDown = time
                return accepted
            }
            val sendUp = accepted
            accepted = false
            return sendUp
        }

        fun clear() {
            lastDown = -quietMs
            accepted = false
        }
    }

    // Android can report a single click as DOWN + BUTTON_PRESS and
    // BUTTON_RELEASE + UP. Compare masks so both edges are sent only once.
    fun buttonEvents(previous: Int, current: Int, emit: (Int, Boolean) -> Unit) {
        val changes = previous xor current
        if (changes and MotionEvent.BUTTON_PRIMARY != 0) {
            emit(KeyEvent.KEYCODE_BUTTON_A, current and MotionEvent.BUTTON_PRIMARY != 0)
        }
        if (changes and MotionEvent.BUTTON_SECONDARY != 0) {
            emit(KeyEvent.KEYCODE_BUTTON_B, current and MotionEvent.BUTTON_SECONDARY != 0)
        }
        if (changes and MotionEvent.BUTTON_TERTIARY != 0) {
            emit(KeyEvent.KEYCODE_BUTTON_START, current and MotionEvent.BUTTON_TERTIARY != 0)
        }
        if (changes and MotionEvent.BUTTON_FORWARD != 0) {
            emit(KeyEvent.KEYCODE_BUTTON_SELECT, current and MotionEvent.BUTTON_FORWARD != 0)
        }
    }
}
