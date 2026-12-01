package com.opentune.data.addons

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstPartyAddonAuthTest {
    @Test fun publicOriginsDoNotNeedProof() {
        for (url in listOf(
            "https://public-addon.example/search?q=OpenTune",
            "https://public-addon.example/auth/web/info",
            "https://other.example/archive/stream/x",
        )) assertFalse(url, FirstPartyAddonAuth.protects(url.toHttpUrl()))
    }
}
