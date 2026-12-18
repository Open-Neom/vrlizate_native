package com.vrlizate.native_plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrSplitControllerMatcherTest {
    @Test fun matchesVerifiedLinYuvoModelsKs31Ks42Ks52Ks53() {
        assertEquals("linyuvo_ks31", VrSplitControllerMatcher.matchVerifiedProfileId("LinYuvo KS31 (L)"))
        assertEquals("linyuvo_ks31", VrSplitControllerMatcher.matchVerifiedProfileId("United Travel (R)"))
        assertEquals("linyuvo_ks31", VrSplitControllerMatcher.matchVerifiedProfileId("Travel KS Joypad"))
        assertEquals("linyuvo_ks42", VrSplitControllerMatcher.matchVerifiedProfileId("LinYuvo KS42-R"))
        assertEquals("linyuvo_ks52", VrSplitControllerMatcher.matchVerifiedProfileId("KS52 Wireless Joypad"))
        assertEquals("linyuvo_ks53", VrSplitControllerMatcher.matchVerifiedProfileId("LinYuvo KS53 (R)"))
        assertEquals(
            "linyuvo_ks52",
            VrSplitControllerMatcher.matchVerifiedProfileId("Joy-Con (L)", "LinYuvo KS-52 (R)"),
        )
        assertEquals(
            "linyuvo_ks31",
            VrSplitControllerMatcher.matchVerifiedProfileId(
                "Nintendo Switch Left Joy-Con",
                "Nintendo Switch Right Joy-Con",
                vendorId = 0x057E,
                productId = 0x2007,
            ),
        )
        assertEquals(
            "linyuvo_ks31",
            VrSplitControllerMatcher.matchVerifiedProfileId(
                "Joy-Con (R)",
                vendorId = 0x057E,
                productId = 0x2007,
            ),
        )
        assertNull(VrSplitControllerMatcher.matchVerifiedProfileId("DualSense Wireless Controller"))
    }

    @Test fun infersLeftAndRightSplitHandsIncludingSiblingImuDevices() {
        assertEquals("left", VrSplitControllerMatcher.inferHand("LinYuvo KS42 (L)"))
        assertEquals("right", VrSplitControllerMatcher.inferHand("LinYuvo KS42 (R)"))
        assertEquals("left", VrSplitControllerMatcher.inferHand("LinYuvo KS52-L"))
        assertEquals("right", VrSplitControllerMatcher.inferHand("LinYuvo KS31_R"))
        assertEquals("left", VrSplitControllerMatcher.inferHand("LinYuvo KS53-L"))
        assertEquals("right", VrSplitControllerMatcher.inferHand("LinYuvo KS53 (R)"))
        assertEquals("left", VrSplitControllerMatcher.inferHand("Joy-Con (L)", 0x057E, 0x2006))
        assertEquals("right", VrSplitControllerMatcher.inferHand("Joy-Con (R)", 0x057E, 0x2007))
        assertEquals(
            "left",
            VrSplitControllerMatcher.inferHand("Nintendo Switch Left Joy-Con IMU", 0x057E, 0x2006),
        )
        assertEquals(
            "right",
            VrSplitControllerMatcher.inferHand("Nintendo Switch Right Joy-Con IMU", 0x057E, 0x2007),
        )
        assertTrue(VrSplitControllerMatcher.isImuCompanionDevice("Nintendo Switch Right Joy-Con IMU"))
        assertFalse(VrSplitControllerMatcher.isImuCompanionDevice("Nintendo Switch Right Joy-Con"))
        assertNull(VrSplitControllerMatcher.inferHand("DualSense Wireless Controller"))
        assertNull(VrSplitControllerMatcher.inferHand("Xbox Wireless Controller"))
        assertNull(VrSplitControllerMatcher.inferHand("VR-PARK"))
    }

    @Test fun normalizesNintendoHidImuAxesToRightHandedVrFrame() {
        assertTrue(VrHidNintendoImuNormalizer.isNintendoHidImu(0x057E, "Nintendo Switch Left Joy-Con"))
        assertTrue(VrHidNintendoImuNormalizer.isNintendoHidImu(0, "LinYuvo KS31 (R)"))
        assertFalse(VrHidNintendoImuNormalizer.isNintendoHidImu(0x054C, "DualSense Wireless Controller"))

        // Flat face-up Joy-Con resting gravity (+Z_jc = +9.81) -> VR up (+Y_vr = +9.81).
        val flat = VrHidNintendoImuNormalizer.normalizeToVrFrame(
            gx = 0f,
            gy = 0f,
            gz = 1.2f, // Joy-Con swung LEFT (CCW around +Z_jc)
            ax = 0f,
            ay = 0f,
            az = 9.81f,
            isNintendoHid = true,
        )
        assertEquals(0f, flat.gx, 1e-5f)
        assertEquals(1.2f, flat.gy, 1e-5f) // +Y_vr CCW = LEFT
        assertEquals(0f, flat.gz, 1e-5f)
        assertEquals(0f, flat.ax, 1e-5f)
        assertEquals(9.81f, flat.ay, 1e-5f)
        assertEquals(0f, flat.az, 1e-5f)

        // Joy-Con pitched nose UP (-gy_jc, +ax_jc) & rolled LEFT (-gx_jc, -ay_jc):
        val pitchedAndRolledLeft = VrHidNintendoImuNormalizer.normalizeToVrFrame(
            gx = -0.8f, // rolled LEFT
            gy = -1.1f, // pitched nose UP
            gz = 0f,
            ax = 4.9f,  // nose UP gravity component
            ay = -3.2f, // rolled LEFT gravity component
            az = 7.8f,
            isNintendoHid = true,
        )
        assertEquals(1.1f, pitchedAndRolledLeft.gx, 1e-5f) // +pitch UP
        assertEquals(0.8f, pitchedAndRolledLeft.gz, 1e-5f) // +Z_vr CCW = roll LEFT
        assertEquals(3.2f, pitchedAndRolledLeft.ax, 1e-5f) // right edge raised (+X_vr)
        assertEquals(7.8f, pitchedAndRolledLeft.ay, 1e-5f)
        assertEquals(-4.9f, pitchedAndRolledLeft.az, 1e-5f) // nose UP (-Z_vr raised)

        // Non-Nintendo (DualSense) passes through untouched.
        val dualSense = VrHidNintendoImuNormalizer.normalizeToVrFrame(
            gx = 0.5f,
            gy = -0.4f,
            gz = 0.2f,
            ax = 1f,
            ay = 9.5f,
            az = -1.2f,
            isNintendoHid = false,
        )
        assertEquals(0.5f, dualSense.gx, 1e-5f)
        assertEquals(-0.4f, dualSense.gy, 1e-5f)
        assertEquals(0.2f, dualSense.gz, 1e-5f)
        assertEquals(9.5f, dualSense.ay, 1e-5f)
    }
}
