package com.opentune.data.addons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityPolicyTest {
    @Test fun autoStepsDownOnMetered() {
        assertEquals("HI_RES_LOSSLESS", QualityPolicy.tier(QualityMode.AUTO, metered = false))
        assertEquals("LOSSLESS", QualityPolicy.tier(QualityMode.AUTO, metered = true))
    }

    @Test fun fixedChoiceIsRespected() {
        assertEquals("HI_RES_LOSSLESS", QualityPolicy.tier(QualityMode.HI_RES, metered = true))
        assertEquals("LOSSLESS", QualityPolicy.tier(QualityMode.LOSSLESS, metered = false))
        assertEquals("HIGH", QualityPolicy.tier(QualityMode.HIGH, metered = false))
    }

    @Test fun compressedOnlyWhenFixedHigh() {
        assertTrue(QualityPolicy.acceptsCompressed(QualityMode.HIGH))
        assertFalse(QualityPolicy.acceptsCompressed(QualityMode.AUTO))
        assertEquals(QualityMode.AUTO, QualityPolicy.parse("nonsense"))
        assertEquals(QualityMode.LOSSLESS, QualityPolicy.parse("LOSSLESS"))
    }
}
