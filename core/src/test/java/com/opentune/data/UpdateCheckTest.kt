package com.opentune.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {
    @Test fun comparesNumberByNumber() {
        assertTrue(UpdateCheck.isNewer("1.10", "1.9"))
        assertTrue(UpdateCheck.isNewer("2.0.1", "2.0"))
        assertFalse(UpdateCheck.isNewer("1.0", "1.0.0"))
        assertFalse(UpdateCheck.isNewer("0.9", "1.0"))
    }

    @Test fun aBetaComesBeforeItsRelease() {
        // A tester on a beta is offered the release, and later betas, but never an older one.
        assertTrue(UpdateCheck.isNewer("1.3.0", "1.3.0-beta.2"))
        assertTrue(UpdateCheck.isNewer("1.3.0-beta.2", "1.3.0-beta.1"))
        assertTrue(UpdateCheck.isNewer("1.3.0-beta.10", "1.3.0-beta.9"))
        assertTrue(UpdateCheck.isNewer("1.3.0-beta.1", "1.2.0"))
        assertFalse(UpdateCheck.isNewer("1.2.0", "1.3.0-beta.1"))
        assertFalse(UpdateCheck.isNewer("1.3.0-beta.1", "1.3.0"))
        assertFalse(UpdateCheck.isNewer("1.3.0-beta.1", "1.3.0-beta.1"))
        // Other suffixes count for nothing, as before: a preview build isn't offered its own release.
        assertFalse(UpdateCheck.isNewer("1.2.0", "1.2.0-preview"))
        assertFalse(UpdateCheck.isNewer("1.2.0-preview", "1.2.0"))
    }

    private fun listed(tag: String, prerelease: Boolean = "-beta" in tag, draft: Boolean = false, apk: Boolean = true) =
        """{"tag_name":"$tag","prerelease":$prerelease,"draft":$draft,"assets":[""" +
            (if (apk) """{"name":"NepTune-$tag-arm64-v8a.apk","browser_download_url":"https://x/$tag.apk","size":1}""" else "") + "]}"

    private fun offered(vararg releases: String) =
        UpdateCheck.newestOffered(Json.parseToJsonElement(releases.joinToString(",", "[", "]")).jsonArray, listOf("arm64-v8a"))?.version

    @Test fun aTesterIsOfferedTheHighestOfBetasAndReleases() {
        assertEquals("1.3.0-beta.10", offered(listed("v1.3.0-beta.9"), listed("v1.2.0"), listed("v1.3.0-beta.10")))
        assertEquals("1.3.0", offered(listed("v1.3.0-beta.10"), listed("v1.3.0")))
    }

    @Test fun otherPrereleasesDraftsAndReleasesWithoutAPhoneApkAreNotOffered() {
        assertEquals(
            "1.2.0",
            offered(
                listed("ios", prerelease = true), listed("v1.4.0", prerelease = true),
                listed("v1.3.0-beta.2", draft = true), listed("v1.3.0-beta.1", apk = false), listed("v1.2.0"),
            ),
        )
        assertNull(offered(listed("ios", prerelease = true)))
    }

    @Test fun theFeedOffersBetasWhenTheApiSaysNo() {
        val link = { tag: String -> """<link href="https://github.com/justshivv/Opentune/releases/tag/$tag"/>""" }
        val r = UpdateCheck.fromFeed(link("v1.2.0") + link("v1.3.0-beta.2") + link("ios") + link("v1.3.0-beta.1"), listOf("arm64-v8a"))!!
        assertEquals("1.3.0-beta.2", r.version)
        assertEquals("NepTune-v1.3.0-beta.2-arm64-v8a.apk", r.apk?.name)
        assertNull(UpdateCheck.fromFeed(link("ios"), listOf("arm64-v8a")))
    }

    @Test fun aDownloadedBetaKeepsItsVersion() {
        assertEquals("1.3.0-beta.1", Updater.versionOf("NepTune-v1.3.0-beta.1-arm64-v8a.apk"))
        assertEquals("1.2.0", Updater.versionOf("NepTune-v1.2.0-universal.apk"))
    }

    private val release = Json.parseToJsonElement(
        """
        {"tag_name":"v0.3.0","html_url":"https://github.com/justshivv/Opentune/releases/tag/v0.3.0","body":"Notes",
         "assets":[
          {"name":"OpenTune-v0.3.0-armeabi-v7a.apk","browser_download_url":"https://x/v7a.apk","size":9000000},
          {"name":"OpenTune-v0.3.0-arm64-v8a.apk","browser_download_url":"https://x/arm64.apk","size":9300000},
          {"name":"OpenTune-v0.3.0-universal.apk","browser_download_url":"https://x/universal.apk","size":11800000},
          {"name":"SHA256SUMS.txt","browser_download_url":"https://x/sums","size":300}
         ]}
        """,
    ).jsonObject

    @Test fun picksTheApkForThePhonesProcessor() {
        val r = UpdateCheck.parse(release, listOf("arm64-v8a", "armeabi-v7a", "armeabi"))!!
        assertEquals("0.3.0", r.version)
        assertEquals("OpenTune-v0.3.0-arm64-v8a.apk", r.apk?.name)
        assertEquals(9_300_000L, r.apk?.bytes)
        assertEquals("SHA256SUMS.txt", r.sums?.name)
        assertEquals("Notes", r.notes)
    }

    @Test fun theWatchAppsApkIsNeverTheApkForThePhone() {
        val withWatch = Json.parseToJsonElement(
            """{"tag_name":"v1.3.0","assets":[
              {"name":"NepTune-v1.3.0-arm64-v8a.apk","browser_download_url":"https://x/phone","size":1},
              {"name":"NepTune-TV-v1.3.0.apk","browser_download_url":"https://x/tv","size":2},
              {"name":"NepTune-Wear-v1.3.0.apk","browser_download_url":"https://x/watch","size":3}
            ]}""",
        ).jsonObject
        val r = UpdateCheck.parse(withWatch, listOf("arm64-v8a", "armeabi-v7a"))!!
        assertEquals("NepTune-v1.3.0-arm64-v8a.apk", r.apk?.name)
        assertEquals("NepTune-Wear-v1.3.0.apk", r.watchApk?.name)
        assertEquals(null, UpdateCheck.parse(release, listOf("arm64-v8a"))?.watchApk)
        // A watch file named like a phone one is still the watch's.
        val odd = Json.parseToJsonElement(
            """{"tag_name":"v1.3.0","assets":[{"name":"NepTune-Wear-v1.3.0-universal.apk","browser_download_url":"https://x/w","size":3}]}""",
        ).jsonObject
        assertEquals(null, UpdateCheck.parse(odd, listOf("arm64-v8a"))?.apk)
    }

    @Test fun fallsBackToUniversal() {
        assertEquals("OpenTune-v0.3.0-universal.apk", UpdateCheck.parse(release, listOf("riscv64"))?.apk?.name)
    }

    @Test fun readsTheVersionFromAnApkName() {
        assertEquals("0.5.0", Updater.versionOf("OpenTune-v0.5.0-arm64-v8a.apk"))
        assertEquals("0.4.10", Updater.versionOf("OpenTune-v0.4.10-universal.apk"))
        assertEquals("1.2", Updater.versionOf("OpenTune-v1.2-x86_64.apk"))
        assertEquals("1.2.0", Updater.versionOf("NepTune-v1.2.0-arm64-v8a.apk"))
        assertNull(Updater.versionOf("NepTune-TV-v1.2.0.apk"))
        assertNull(Updater.versionOf("OpenTune-v0.5.0-arm64-v8a.apk.part"))
        assertNull(Updater.versionOf("notes.txt"))
    }

    @Test fun readsSha256sumOutput() {
        val sums = """
            0f1e2d3c  OpenTune-v0.3.0-arm64-v8a.apk
            aabbccdd *OpenTune-v0.3.0-universal.apk
        """.trimIndent()
        assertEquals("0f1e2d3c", Updater.expectedSum(sums, "OpenTune-v0.3.0-arm64-v8a.apk"))
        assertEquals("aabbccdd", Updater.expectedSum(sums, "OpenTune-v0.3.0-universal.apk"))
        assertNull(Updater.expectedSum(sums, "OpenTune-v0.3.0-x86_64.apk"))
    }

    @Test fun readsTheLatestReleaseFromWhereTheReleasesPageLeads() {
        val r = UpdateCheck.fromPage("https://github.com/justshivv/Opentune/releases/tag/v1.2.0", listOf("arm64-v8a", "armeabi-v7a"))!!
        assertEquals("1.2.0", r.version)
        assertEquals("NepTune-v1.2.0-arm64-v8a.apk", r.apk?.name)
        assertEquals("https://github.com/justshivv/Opentune/releases/download/v1.2.0/NepTune-v1.2.0-arm64-v8a.apk", r.apk?.url)
        assertEquals("https://github.com/justshivv/Opentune/releases/download/v1.2.0/SHA256SUMS.txt", r.sums?.url)
        // A processor releases have no APK of their own for gets the universal one.
        assertEquals("NepTune-v1.2.0-universal.apk", UpdateCheck.fromPage("https://github.com/justshivv/Opentune/releases/tag/v1.2.0", listOf("riscv64"))!!.apk?.name)
        // No release yet: the page stays on the release list.
        assertNull(UpdateCheck.fromPage("https://github.com/justshivv/Opentune/releases", listOf("arm64-v8a")))
    }
}
