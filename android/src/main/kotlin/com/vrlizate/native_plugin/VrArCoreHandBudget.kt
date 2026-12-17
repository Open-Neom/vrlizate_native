package com.vrlizate.native_plugin

/** Admission before acquiring the ARCore image. Pose tracking runs independently. */
internal class VrArCoreHandBudget {
    var status: Int? = null
        private set
    private var resumeAt = 0L
    private var lastStart = -100L

    fun reset() {
        status = null
        lastStart = -100L
        // A scene restart must not bypass an active cooldown.
    }

    fun observe(nowMs: Long, value: Int?) {
        status = value?.takeIf { it in 0..6 }
        if (VrVisionThermalPolicy.shouldBackOff(status)) {
            resumeAt = nowMs + VrVisionThermalPolicy.RETRY_AFTER_MS
        }
    }

    fun paused(nowMs: Long) = nowMs < resumeAt || VrVisionThermalPolicy.shouldBackOff(status)

    fun tryStart(nowMs: Long): Boolean {
        if (paused(nowMs)) return false
        // Allow the first frame immediately, and ease back in after heat.
        val easing = resumeAt != 0L && nowMs - resumeAt < 5_000L
        val interval = if (easing || status == VrVisionThermalPolicy.MODERATE) 66L else 33L
        if (nowMs - lastStart < interval) return false
        lastStart = nowMs
        return true
    }

    companion object {
        fun nextPollDelayMs(elapsedMs: Long) = (34L - elapsedMs).coerceIn(1L, 34L)
    }
}
