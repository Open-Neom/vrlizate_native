package com.vrlizate.native_plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrGyroBatcherTest {
    @Test fun integratesToLastEmissionAtCommonSensorRates() {
        for (hz in listOf(50, 60, 100, 120)) {
            val stream = VrGyroBatcher()
            var angle = 0.0
            var messages = 0
            val speed = (Math.PI / 2).toFloat()
            for (i in 0 until hz) {
                val ts = i * 1_000_000_000L / hz
                val batch = stream.add(ts, 0f, speed, 0f, true) ?: continue
                messages++
                angle += batch.gy * batch.dtSeconds
                assertEquals(speed * (ts / 1e9), angle, 1e-9)
            }
            assertTrue(messages in 49..60)
            if (hz == 100) assertEquals(89.1, Math.toDegrees(angle), 1e-5)
        }
    }

    @Test fun weightsEachAxisAndRetainsBriefMotionWhenLatestReadingIsStill() {
        val left = VrGyroBatcher()
        val right = VrGyroBatcher()
        for (stream in listOf(left, right)) {
            assertNull(stream.add(0, 0f, 0f, 0f, true))
            stream.add(10_000_000, 0f, 0f, 0f, true)!!
        }
        assertNull(left.add(14_000_000, 1f, 2f, -1f, true))
        assertNull(left.add(20_000_000, 2f, -2f, 3f, true))
        assertNull(left.add(20_000_000, 100f, 0f, 0f, true))
        val b = left.add(25_000_000, 0f, 0f, 0f, true)!!
        assertEquals(0.015, b.dtSeconds, 1e-12)
        assertEquals(0.016, b.gx * b.dtSeconds, 1e-12)
        assertEquals(-0.004, b.gy * b.dtSeconds, 1e-12)
        assertEquals(0.014, b.gz * b.dtSeconds, 1e-12)
        for (i in 2..10) {
            assertNull(right.add(i * 10_000_000L, 0f, 0f, 0f, true))
        }
        val idle = right.add(110_000_000, 0f, 0f, 0f, true)!!
        assertEquals(0.1, idle.dtSeconds, 1e-12)
        assertEquals(0.0, idle.gx, 0.0)
    }

    @Test fun resetsPendingMotionOnPauseOrLostSensor() {
        for (explicitReset in listOf(true, false)) {
            val stream = VrGyroBatcher()
            stream.add(0, 0f, 0f, 0f, true)
            stream.add(10_000_000, 0f, 0f, 0f, true)
            assertNull(stream.add(20_000_000, 15f, 0f, 0f, true))
            if (explicitReset) stream.reset()
            val resumed = if (explicitReset) 30_000_000L else 1_000_000_000L
            assertNull(stream.add(resumed, 15f, 0f, 0f, true))
            val batch = stream.add(resumed + 10_000_000, 1f, 0f, 0f, true)!!
            assertEquals(0.01, batch.dtSeconds, 1e-12)
            assertEquals(1.0, batch.gx, 1e-12)
        }
    }
}
