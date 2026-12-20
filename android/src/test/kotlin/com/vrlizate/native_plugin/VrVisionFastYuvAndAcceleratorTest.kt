package com.vrlizate.native_plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VrVisionFastYuvAndAcceleratorTest {
    @Test
    fun onlyTimeoutsIsolatedToGpuHandsTriggerCpuRecovery() {
        assertTrue(VrHandAcceleratorPolicy.retryOnCpu("gpu", true, false, false))
        assertFalse(VrHandAcceleratorPolicy.retryOnCpu("gpu", true, true, false))
        assertFalse(VrHandAcceleratorPolicy.retryOnCpu("gpu", true, false, true))
        assertFalse(VrHandAcceleratorPolicy.retryOnCpu("gpu", false, false, false))
        assertFalse(VrHandAcceleratorPolicy.retryOnCpu("cpu", true, false, false))
    }

    @Test
    fun lutMatchesRotationsAndConvertsNeutralGreyCleanly() {
        val w = 8
        val h = 4
        val y = ByteArray(w * h) { idx -> (40 + idx * 5).coerceAtMost(235).toByte() }
        val u = ByteArray((w / 2) * (h / 2)) { 128.toByte() }
        val v = ByteArray((w / 2) * (h / 2)) { 128.toByte() }

        for (rot in listOf(0, 90, 180, 270)) {
            val outW = if (rot == 90 || rot == 270) h else w
            val outH = if (rot == 90 || rot == 270) w else h
            val lut = VrVisionFastYuvLut.buildTable(
                width = w,
                height = h,
                outW = outW,
                outH = outH,
                rotationDegrees = rot,
                yRowStride = w,
                yPixStride = 1,
                uRowStride = w / 2,
                uPixStride = 1,
                vRowStride = w / 2,
                vPixStride = 1,
                yLimit = y.size,
                uLimit = u.size,
                vLimit = v.size,
            )
            val pixels = IntArray(outW * outH)
            VrVisionFastYuvLut.convertToArgb(lut, y, u, v, pixels)
            assertEquals(outW * outH, pixels.size)
            for (argb in pixels) {
                // Opaque alpha and neutral grey R == G == B when U=V=128.
                assertEquals(0xFF, (argb ushr 24) and 0xFF)
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                assertEquals(r, g)
                assertEquals(g, b)
            }
        }
    }

    @Test
    fun handInputFillsTheCappedBudgetWithoutEnlargingTheSource() {
        assertEquals(320 to 180, VrVisionFastYuvLut.scaledSize(1280, 720, 320))
        assertEquals(320 to 213, VrVisionFastYuvLut.scaledSize(720, 480, 320))
        assertEquals(139 to 208, VrVisionFastYuvLut.scaledSize(480, 720, 208))
        assertEquals(208 to 156, VrVisionFastYuvLut.scaledSize(640, 480, 208))
        assertEquals(120 to 160, VrVisionFastYuvLut.scaledSize(120, 160, 320))
    }

    @Test
    fun acceleratorPolicyRecognizesS25UltraSnapdragon8EliteAndThermalStepdown() {
        val s25 = VrHandAcceleratorPolicy.resolvePolicy(
            socManufacturer = "QTI",
            socModel = "SM8750",
            hasQnnHtpLib = true,
            hasCdsprpcLib = true,
            hasBundledQnnModel = false,
        )
        assertTrue(s25.hasQualcommHexagonNpu)
        assertTrue(s25.hasQnnHtpRuntime)
        assertEquals("mediapipe_gpu_adreno_qnn_ready", s25.preferredBackend)
        assertEquals(320, s25.targetLongSidePx)
        assertEquals(320, VrHandAcceleratorPolicy.effectiveTargetLongSidePx(s25, thermalStatus = 0))
        assertEquals(208, VrHandAcceleratorPolicy.effectiveTargetLongSidePx(s25, thermalStatus = VrVisionThermalPolicy.MODERATE))

        val s25WithQnnModel = VrHandAcceleratorPolicy.resolvePolicy(
            socManufacturer = "QTI",
            socModel = "SM8750",
            hasQnnHtpLib = true,
            hasCdsprpcLib = true,
            hasBundledQnnModel = true,
        )
        assertEquals("qualcomm_qnn_htp_npu", s25WithQnnModel.preferredBackend)

        val moto = VrHandAcceleratorPolicy.resolvePolicy(
            socManufacturer = "Mediatek",
            socModel = "MT6853",
            hasQnnHtpLib = false,
            hasCdsprpcLib = false,
            hasBundledQnnModel = false,
        )
        assertFalse(moto.hasQualcommHexagonNpu)
        assertEquals(240, moto.targetLongSidePx)
    }
}
