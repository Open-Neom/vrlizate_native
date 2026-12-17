package com.vrlizate.native_plugin

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VrParkInputTest {
    @Test fun triggerDeliversOnePairForTheS25BurstAndAcceptsTheNextPress() {
        val trigger = VrParkInput.Trigger()
        assertTrue(trigger.accept(true, 100L))
        assertTrue(trigger.accept(false, 103L))
        for (t in listOf(104L, 124L, 147L)) {
            assertFalse(trigger.accept(true, t))
            assertFalse(trigger.accept(false, t + 1))
        }
        assertTrue(trigger.accept(true, 241L))
        assertTrue(trigger.accept(false, 901L))
        assertTrue(trigger.accept(true, 922L))
        trigger.clear()
        assertFalse(trigger.accept(false, 923L))
        assertTrue(trigger.accept(true, 924L))
    }

    @Test fun recognizesThePairedRemoteWithoutClaimingOtherDevices() {
        assertTrue(VrParkInput.matches("VR-PARK", 11, false))
        assertTrue(VrParkInput.matches("VRPARK Y1", 4, false))
        assertFalse(VrParkInput.matches("VR-PARK", 11, true))
        assertFalse(VrParkInput.matches("VR-PARK", 0, false))
        assertFalse(VrParkInput.matches("VR-PARK spare keyboard", 9, false))
        assertFalse(VrParkInput.matches("Bluetooth Mouse", 9, false))
    }

    @Test fun bothKindsOfMouseAreHandledSeparatelyFromTouchAndGamepad() {
        assertTrue(VrParkInput.isMouse(InputDevice.SOURCE_MOUSE))
        assertTrue(VrParkInput.isMouse(InputDevice.SOURCE_MOUSE_RELATIVE))
        assertFalse(VrParkInput.isMouse(InputDevice.SOURCE_TOUCHSCREEN))
        assertFalse(VrParkInput.isMouse(InputDevice.SOURCE_JOYSTICK))
        assertFalse(VrParkInput.isMouse(InputDevice.SOURCE_GAMEPAD))
    }

    @Test fun captureDoesNotToggleWhenAndroidReclassifiesTheSameDevice() {
        val controls = InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD or
            InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK
        for (source in listOf(InputDevice.SOURCE_MOUSE, InputDevice.SOURCE_MOUSE_RELATIVE)) {
            assertTrue(VrParkInput.shouldLock(true, true, VrParkInput.isMouse(controls or source), false))
        }
        assertFalse(VrParkInput.isMouse(controls))
    }

    @Test fun onlySideKeysOfTheRemoteBelongToTheGame() {
        val mouse = InputDevice.SOURCE_MOUSE_RELATIVE
        assertEquals(MotionEvent.BUTTON_BACK, VrParkInput.sideMask(KeyEvent.KEYCODE_BACK, mouse, true))
        assertEquals(MotionEvent.BUTTON_FORWARD, VrParkInput.sideMask(KeyEvent.KEYCODE_FORWARD, InputDevice.SOURCE_MOUSE, true))
        assertEquals(0, VrParkInput.sideMask(KeyEvent.KEYCODE_BACK, mouse, false))
        assertEquals(0, VrParkInput.sideMask(KeyEvent.KEYCODE_BACK, InputDevice.SOURCE_KEYBOARD, true))
        assertEquals(0, VrParkInput.sideMask(KeyEvent.KEYCODE_HOME, mouse, true))
    }

    @Test fun gamepadModePreservesAllEightControls() {
        assertEquals(listOf(96, 97, 99, 100, 103, 102, 108, 109),
            listOf(103, 102, 99, 100, 96, 97, 108, 109).map(VrParkInput::gamepadKey))
        assertEquals(96, VrParkInput.gamepadKey(105))
        assertEquals(97, VrParkInput.gamepadKey(104))
    }

    @Test fun upperTwiceThenLowerAndSyntheticBackGiveExactlyAAB() {
        val buttons = VrParkInput.Buttons()
        val seen = mutableListOf<Pair<Int, Boolean>>()
        fun feed(raw: Int, time: Long) {
            buttons.update(raw, time) { code, down -> seen.add(code to down) }
        }
        val a = MotionEvent.BUTTON_PRIMARY
        val b = MotionEvent.BUTTON_BACK
        for (t in listOf(100L, 364L)) {
            feed(a, t)
            feed(a, t)
            feed(0, t + 4)
        }
        feed(b, 715L)
        feed(b, 716L)
        feed(b, 722L)
        feed(0, 724L)
        feed(b, 731L)
        feed(0, 732L)
        assertEquals(listOf(96, 96, 97).flatMap { listOf(it to true, it to false) }, seen)
    }

    @Test fun heldTriggersAreIndependentAndResetClearsDebounceAndMenus() {
        val buttons = VrParkInput.Buttons()
        val seen = mutableListOf<Pair<Int, Boolean>>()
        fun feed(raw: Int, time: Long) {
            buttons.update(raw, time) { code, down -> seen.add(code to down) }
        }
        val a = MotionEvent.BUTTON_PRIMARY
        val b = MotionEvent.BUTTON_BACK
        feed(b, 100L)
        feed(a or b, 106L)
        feed(a, 111L)
        feed(0, 112L)
        buttons.clear()
        feed(a, 119L)
        feed(0, 125L)
        feed(MotionEvent.BUTTON_TERTIARY, 126L)
        feed(0, 127L)
        feed(MotionEvent.BUTTON_FORWARD, 128L)
        feed(0, 129L)
        assertEquals(listOf(97, 96, 96, 108, 109), seen.filter { it.second }.map { it.first })
        assertEquals(seen.filter { it.second }.map { it.first }, seen.filterNot { it.second }.map { it.first })
    }

    @Test fun usesAnAlternateStickOnlyWhenBothPrimaryAxesAreIdle() {
        assertTrue(VrParkInput.useAlternateAxes(0f, 0f))
        assertFalse(VrParkInput.useAlternateAxes(0.75f, 0f))
        assertFalse(VrParkInput.useAlternateAxes(0f, -1f))
    }

    @Test fun recoveryIsBoundedAndStopsOnFocusLossOrSuccess() {
        assertEquals(listOf(80L, 240L, 600L), (0..10).mapNotNull {
            VrParkInput.retryDelay(it, true, false)
        })
        assertEquals(null, VrParkInput.retryDelay(0, false, false))
        assertEquals(null, VrParkInput.retryDelay(1, true, true))
    }

    @Test fun releasesOnPauseFocusLossRemovalOrASecondMouse() {
        assertTrue(VrParkInput.shouldLock(true, true, true, false))
        assertFalse(VrParkInput.shouldLock(false, true, true, false))
        assertFalse(VrParkInput.shouldLock(true, false, true, false))
        assertFalse(VrParkInput.shouldLock(true, true, false, false))
        assertFalse(VrParkInput.shouldLock(true, true, true, true))
    }

    @Test fun oneActionPerEdgeEvenIfAndroidDeliversTouchAndButtonReports() {
        val primary = MotionEvent.BUTTON_PRIMARY
        val both = primary or MotionEvent.BUTTON_SECONDARY
        val result = mutableListOf<Pair<Int, Boolean>>()
        listOf(0, primary, primary, both, both, primary, 0, 0).zipWithNext { a, b ->
            VrParkInput.buttonEvents(a, b) { key, down -> result.add(key to down) }
        }
        assertEquals(listOf(
            KeyEvent.KEYCODE_BUTTON_A to true, KeyEvent.KEYCODE_BUTTON_B to true,
            KeyEvent.KEYCODE_BUTTON_B to false, KeyEvent.KEYCODE_BUTTON_A to false
        ), result)
    }
}
