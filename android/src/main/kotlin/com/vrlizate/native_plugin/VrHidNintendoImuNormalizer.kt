package com.vrlizate.native_plugin

/**
 * Pure-Kotlin IMU coordinate-frame normalizer for Nintendo Switch Joy-Con
 * (L/R), Switch Pro Controller, and LinYuvo KS31/KS42/KS52/KS53 pairs running
 * on Linux/Android `hid-nintendo` (USB VID `0x057E`).
 *
 * Verified live on Galaxy S25 Ultra (Android 17 / `Vendor_057e_Product_2006.kl`
 * & `Vendor_057e_Product_2007.kl` + kernel `drivers/hid/hid-nintendo.c`):
 * 1. Android `InputDevice.sensorManager` already delivers `SensorEvent.values`
 *    in canonical SI units (`rad/s` for gyroscope, `m/s²` for accelerometer).
 * 2. `hid-nintendo` unifies Joy-Con (L) and Joy-Con (R) into one consistent
 *    right-handed body frame:
 *      +X_jc = forward toward top shoulder triggers (`L/ZL` or `R/ZR`)
 *      +Y_jc = left across the button face
 *      +Z_jc = up out of the button face
 * 3. VRlizate's canonical VR controller frame (matching DualShock/DualSense &
 *    OpenGL/VR right-handed coordinates) is:
 *      +X_vr = right  (= -Y_jc)
 *      +Y_vr = up     (= +Z_jc)
 *      +Z_vr = back   (= -X_jc, pointing toward user)
 *    This basis change has determinant `+1` (pure SO(3) rotation), preserving
 *    the right-hand rule for both linear acceleration and angular velocity.
 */
internal object VrHidNintendoImuNormalizer {
    private const val NINTENDO_VENDOR_ID = 0x057E

    data class ImuSample(
        val gx: Float,
        val gy: Float,
        val gz: Float,
        val ax: Float,
        val ay: Float,
        val az: Float,
    )

    fun isNintendoHidImu(vendorId: Int, name: String?): Boolean {
        if (vendorId == NINTENDO_VENDOR_ID) return true
        val text = name?.trim()?.lowercase() ?: return false
        return text.contains("joy-con") ||
            text.contains("joycon") ||
            text.contains("nintendo") ||
            text.contains("linyuvo") ||
            text.contains("ks31") ||
            text.contains("ks42") ||
            text.contains("ks52") ||
            text.contains("ks53")
    }

    fun normalizeToVrFrame(
        gx: Float,
        gy: Float,
        gz: Float,
        ax: Float,
        ay: Float,
        az: Float,
        isNintendoHid: Boolean,
    ): ImuSample {
        if (!isNintendoHid) {
            return ImuSample(gx = gx, gy = gy, gz = gz, ax = ax, ay = ay, az = az)
        }
        return ImuSample(
            gx = -gy,
            gy = gz,
            gz = -gx,
            ax = -ay,
            ay = az,
            az = -ax,
        )
    }
}
