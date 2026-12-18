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
}
