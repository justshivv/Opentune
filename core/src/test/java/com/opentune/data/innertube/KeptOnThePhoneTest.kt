package com.opentune.data.innertube

import android.content.Context
import com.metrolist.innertubex.extraction.PlayerConfig
import com.metrolist.innertubex.extraction.YtConfigParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What used to be downloaded at every start of the app and is now kept between them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class KeptOnThePhoneTest {
    private val context: Context get() = org.robolectric.RuntimeEnvironment.getApplication()
    private val hour = 60L * 60 * 1000

    // ---- YouTube's player script ---------------------------------------------

    private val script = "https://www.youtube.com/s/player/b485e332/player_ias.vflset/en_GB/base.js"
    private val body = "var player = 1;".repeat(10_000)

    @Before fun start() {
        PlayerScripts.init(context)
        SessionScopeStore.init(context)
        SessionScopeStore.clear()
    }

    @Test fun onlyAPlayerScriptHasAName() {
        assertEquals("b485e332_player_ias.vflset_en_GB_base.js", PlayerScripts.nameFor(script))
        assertEquals(PlayerScripts.nameFor(script), PlayerScripts.nameFor("$script?v=2"))
        assertNull(PlayerScripts.nameFor("https://www.youtube.com/iframe_api"))
        assertNull(PlayerScripts.nameFor("https://www.youtube.com/watch?v=abcdefghijk"))
        assertNull(PlayerScripts.nameFor("https://www.youtube.com/youtubei/v1/player"))
    }

    @Test fun aPlayerScriptDownloadedOnceIsReadFromThePhoneAfter() {
        assertNull(PlayerScripts.read(script))
        PlayerScripts.write(script, body)
        assertEquals(body, PlayerScripts.read(script))
        // Another version of the player is another file.
        assertNull(PlayerScripts.read(script.replace("b485e332", "0a1b2c3d")))
    }

    @Test fun anErrorPageIsNotKeptAsAPlayerScript() {
        val other = script.replace("b485e332", "ffffffff")
        PlayerScripts.write(other, "<html>Sorry</html>")
        assertNull(PlayerScripts.read(other))
    }

    @Test fun onlyTheNewestPlayerScriptsAreKept() {
        val ids = listOf("aaaaaaa1", "aaaaaaa2", "aaaaaaa3")
        ids.forEachIndexed { i, id ->
            PlayerScripts.write(script.replace("b485e332", id), body)
            java.io.File(context.filesDir, "newpipe_players").listFiles()!!
                .first { it.name.startsWith(id) }.setLastModified(1_000_000L * (i + 1))
        }
        PlayerScripts.write(script, body)
        assertNull(PlayerScripts.read(script.replace("b485e332", "aaaaaaa1")))
        assertNull(PlayerScripts.read(script.replace("b485e332", "aaaaaaa2")))
        assertNotNull(PlayerScripts.read(script))
    }

    // ---- The signed-in session's scope ---------------------------------------

    private val kept = SessionScopeStore.Kept("datasync-1", "page-1", "2", "1.20261124.13.00", "CgVISITOR")
    private val t0 = 1_800_000_000_000L

    @Test fun aSessionScopeIsHandedBackToTheSameCookie() {
        SessionScopeStore.write("SID=one", kept, t0)
        val read = SessionScopeStore.read("SID=one", t0 + hour)!!
        assertEquals("datasync-1", read.dataSyncId)
        assertEquals("page-1", read.pageId)
        assertEquals("2", read.authUser)
        assertEquals("1.20261124.13.00", read.clientVersion)
        assertEquals("CgVISITOR", read.visitorData)
    }

    /** Which account a play is credited to hangs on this: another cookie is another account. */
    @Test fun aSessionScopeIsNeverHandedToAnotherCookie() {
        SessionScopeStore.write("SID=one", kept, t0)
        assertNull(SessionScopeStore.read("SID=two", t0 + hour))
    }

    @Test fun aSessionScopeIsNotKeptPastHalfADay() {
        SessionScopeStore.write("SID=one", kept, t0)
        assertNotNull(SessionScopeStore.read("SID=one", t0 + 11 * hour))
        assertNull(SessionScopeStore.read("SID=one", t0 + 13 * hour))
        // A clock set back since: not trusted.
        assertNull(SessionScopeStore.read("SID=one", t0 - hour))
    }

    @Test fun aRefusedSessionScopeIsDropped() {
        SessionScopeStore.write("SID=one", kept, t0)
        SessionScopeStore.clear()
        assertNull(SessionScopeStore.read("SID=one", t0 + hour))
    }

    // ---- InnerTubeX's page config ----------------------------------------------

    private class Pages : YtConfigParser {
        var fetched = 0
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun fetchConfig(videoId: String, useLoginCookies: Boolean): PlayerConfig {
            fetched++
            gate?.await()
            return PlayerConfig("/s/player/b485e332/base.js", 20_400 + fetched, if (useLoginCookies) "CgIN" else "CgOUT", "2.2026", null)
        }
        override suspend fun fetchEmbeddedConfig(videoId: String, useLoginCookies: Boolean): PlayerConfig =
            PlayerConfig("/s/player/embedded/base.js", 1, null, null, null)
    }

    private fun parser(pages: Pages, cookie: () -> String?, now: () -> Long) = KeptYtConfigParser(
        pages,
        prefs = { context.getSharedPreferences("kept-config-test", Context.MODE_PRIVATE) },
        cookie = cookie,
        now = now,
    ).also { it.forget() }

    @Test fun theWatchPageIsReadOnceAndKept() = runBlocking {
        val pages = Pages()
        var now = t0
        val parser = parser(pages, { "SID=one" }) { now }
        val first = parser.fetchConfig("abcdefghijk", false)
        now += 2 * hour
        val second = parser.fetchConfig("zyxwvutsrqp", false)
        assertEquals(1, pages.fetched)
        assertEquals(first, second)
        assertEquals("CgOUT", second.visitorData)
    }

    @Test fun theSignedInPageIsItsOwnAnswer() = runBlocking {
        val pages = Pages()
        val parser = parser(pages, { "SID=one" }) { t0 }
        parser.fetchConfig("abcdefghijk", false)
        val signedIn = parser.fetchConfig("abcdefghijk", true)
        assertEquals(2, pages.fetched)
        assertEquals("CgIN", signedIn.visitorData)
        parser.fetchConfig("abcdefghijk", true)
        assertEquals(2, pages.fetched)
    }

    @Test fun theSignedInPageIsReadAgainForAnotherAccount() = runBlocking {
        val pages = Pages()
        var cookie = "SID=one"
        val parser = parser(pages, { cookie }) { t0 }
        parser.fetchConfig("abcdefghijk", true)
        cookie = "SID=two"
        parser.fetchConfig("abcdefghijk", true)
        assertEquals(2, pages.fetched)
    }

    @Test fun theWatchPageIsReadAgainAfterSomeHoursOrARefusal() = runBlocking {
        val pages = Pages()
        var now = t0
        val parser = parser(pages, { null }) { now }
        parser.fetchConfig("abcdefghijk", false)
        now += 7 * hour
        parser.fetchConfig("abcdefghijk", false)
        assertEquals(2, pages.fetched)
        // YouTube refused a stream: the player may have moved on.
        parser.forget()
        parser.fetchConfig("abcdefghijk", false)
        assertEquals(3, pages.fetched)
    }

    /** At a fresh start the warm-up and the first song both asked, and the page came down twice. */
    @Test fun twoAsksAtOnceReadThePageOnce() = runBlocking {
        val pages = Pages().apply { gate = CompletableDeferred() }
        val parser = parser(pages, { null }) { t0 }
        val a = async { parser.fetchConfig("abcdefghijk", false) }
        val b = async { parser.fetchConfig("abcdefghijk", false) }
        kotlinx.coroutines.yield()
        pages.gate!!.complete(Unit)
        assertEquals(a.await(), b.await())
        assertEquals(1, pages.fetched)
    }
}
