package com.vrlizate.native_plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VrArCoreHandBudgetTest {
    @Test fun countsWorkAgainstDeadlineWithoutBurst() {
        assertEquals(34L, VrArCoreHandBudget.nextPollDelayMs(0))
        assertEquals(24L, VrArCoreHandBudget.nextPollDelayMs(10))
        assertEquals(1L, VrArCoreHandBudget.nextPollDelayMs(51))
    }

    @Test fun reducesBeforeSevereAndResumesGraduallyEvenAcrossSceneRestarts() {
        val gate = VrArCoreHandBudget()
        assertTrue(gate.tryStart(0))
        assertTrue(gate.tryStart(34))
        gate.observe(40, 2)
        assertFalse(gate.tryStart(68))
        assertTrue(gate.tryStart(102))
        gate.observe(110, 3)
        assertFalse(gate.tryStart(202))
        gate.reset()
        gate.observe(220, 0)
        assertFalse(gate.tryStart(10_109))
        assertTrue(gate.tryStart(10_110))
        assertFalse(gate.tryStart(10_144))
        assertTrue(gate.tryStart(10_178))
        assertTrue(gate.tryStart(15_200))
        assertTrue(gate.tryStart(15_234))
    }

    @Test fun repeatHotSamplesExtendPauseAndUnknownIsNotCool() {
        val gate = VrArCoreHandBudget()
        gate.observe(0, 6)
        gate.observe(8_000, 4)
        gate.observe(8_001, null)
        assertFalse(gate.tryStart(11_000))
        assertEquals(null, gate.status)
        gate.observe(18_000, 1)
        assertTrue(gate.tryStart(18_000))
    }
}
