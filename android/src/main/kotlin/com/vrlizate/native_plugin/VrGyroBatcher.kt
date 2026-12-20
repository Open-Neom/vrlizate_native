package com.vrlizate.native_plugin

import kotlin.math.abs

/** One instance per sensor. Keep angular travel even when we skip a channel message. */
internal class VrGyroBatcher {
    data class Batch(val gx: Double, val gy: Double, val gz: Double, val dtSeconds: Double)

    private var lastNs = -1L
    private var elapsedNs = 0L
    private var angleX = 0.0
    private var angleY = 0.0
    private var angleZ = 0.0
    private var moving = false
    private var first = true

    fun reset() {
        lastNs = -1L
        first = true
        clearBatch()
    }

    private fun clearBatch() {
        elapsedNs = 0L
        angleX = 0.0
        angleY = 0.0
        angleZ = 0.0
        moving = false
    }

    fun add(timestampNs: Long, gx: Float, gy: Float, gz: Float, heartbeat: Boolean): Batch? {
        if (timestampNs < 0 || !gx.isFinite() || !gy.isFinite() || !gz.isFinite()) {
            reset()
            return null
        }
        val prev = lastNs
        if (timestampNs == prev) return null
        lastNs = timestampNs
        val dtNs = timestampNs - prev
        // A missing stream is not evidence of motion during the gap.
        if (prev < 0 || dtNs < 0 || dtNs > 50_000_000L) {
            clearBatch()
            first = true
            return null
        }
        val dt = dtNs / 1e9
        elapsedNs += dtNs
        angleX += gx * dt
        angleY += gy * dt
        angleZ += gz * dt
        moving = moving || abs(gx) >= 0.015f || abs(gy) >= 0.015f || abs(gz) >= 0.015f
        val intervalNs = if (moving) 14_000_000L else 100_000_000L
        if (!first && elapsedNs < intervalNs) return null
        if (!first && !moving && !heartbeat) {
            clearBatch()
            return null
        }

        // Preserve the wire format. Weighted mean times elapsed time equals sum(omega * dt).
        val seconds = elapsedNs / 1e9
        val batch = Batch(angleX / seconds, angleY / seconds, angleZ / seconds, seconds)
        clearBatch()
        first = false
        return batch
    }
}
