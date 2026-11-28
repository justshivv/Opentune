package com.opentune.data.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleWebTokenTest {
    private val day = 24L * 60 * 60 * 1000

    /** A token shaped like Apple's: header, a payload saying when it runs out (in seconds), signature. */
    private fun token(expSeconds: Long?): String {
        fun part(json: String) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        val payload = if (expSeconds != null) """{"iss":"AMPWebPlay","iat":1,"exp":$expSeconds}""" else """{"iss":"AMPWebPlay"}"""
        return part("""{"alg":"ES256","typ":"JWT"}""") + "." + part(payload) + ".c2lnbmF0dXJl"
    }

    @Test fun aTokenSaysWhenItRunsOut() {
        assertEquals(1_800_000_000_000L, AppleWebToken.expiryMs(token(1_800_000_000L)))
        assertNull(AppleWebToken.expiryMs(token(null)))
        assertNull(AppleWebToken.expiryMs("not a token"))
    }

    @Test fun aKeptTokenIsUsedUntilADayBeforeItRunsOut() {
        val exp = 1_800_000_000L
        val kept = token(exp)
        assertTrue(AppleWebToken.usable(kept, exp * 1000 - 30 * day))
        assertTrue(AppleWebToken.usable(kept, exp * 1000 - day - 1))
        assertFalse(AppleWebToken.usable(kept, exp * 1000 - day))
        assertFalse(AppleWebToken.usable(kept, exp * 1000 + day))
    }

    /** As before it could be kept: one that doesn't say is used until Apple refuses it. */
    @Test fun aTokenThatDoesNotSayIsUsedUntilRefused() {
        assertTrue(AppleWebToken.usable(token(null), 1_800_000_000_000L))
    }
}
