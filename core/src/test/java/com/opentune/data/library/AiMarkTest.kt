package com.opentune.data.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiMarkTest {
    @Test fun disclosureSectionCounts() {
        assertTrue(AiMark.inWatchResponse("""{"howThisWasMadeSectionViewModel":{"link":"youtube/answer/15447836"}}"""))
    }

    @Test fun dubbedSectionDoesNot() {
        assertFalse(AiMark.inWatchResponse("""{"howThisWasMadeSectionViewModel":{"link":"youtube/answer/99999999"}}"""))
    }

    @Test fun plainResponseDoesNot() {
        assertFalse(AiMark.inWatchResponse("""{"videoDetails":{}}"""))
    }
}
