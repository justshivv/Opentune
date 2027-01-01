package com.opentune.data.lossless

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class LosslessHoldTest {
    private var now = 0L
    private val hold = LosslessHold { now }
    private fun minute(kbps: Long) { now += 60_000; hold.fetched(kbps * 10_000 / 8, 10_000) }

    @Test fun itEndsOnceTheConnectionHasBeenFastForAWhile() {
        assertFalse(hold.holds { true })
        hold.begin(onMobile = true)
        // The next one too: it's the connection.
        hold.begin(onMobile = true)
        repeat(3) { minute(5_000) }
        assertTrue(hold.holds { true })
        // One slow stretch starts the wait again.
        minute(300)
        repeat(3) { minute(5_000) }
        assertTrue(hold.holds { true })
        // A song's last few kilobytes don't.
        hold.fetched(4_000, 40)
        minute(5_000)
        assertFalse(hold.holds { true })
    }

    @Test fun oneSlowFileDoesntKeepLosslessFromTheSongsAfterIt() {
        hold.begin(onMobile = true)
        minute(5_000)
        assertTrue(hold.holds { true })
        // Not on a connection that is slow for everything.
        minute(300)
        minute(5_000)
        assertTrue(hold.holds { true })
        minute(5_000)
        assertFalse("the songs after it came in fast", hold.holds { true })
        // Another minutes later: it waits until the connection has been steady.
        hold.begin(onMobile = true)
        repeat(3) { minute(5_000) }
        assertTrue(hold.holds { true })
        minute(5_000)
        assertFalse(hold.holds { true })
        // A slow one much later is judged by itself again, and so is one on the other connection.
        now += LosslessHold.AGAIN_MS
        hold.begin(onMobile = true)
        repeat(2) { minute(5_000) }
        assertFalse(hold.holds { true })
        hold.begin(onMobile = false)
        repeat(2) { minute(5_000) }
        assertFalse(hold.holds { false })
    }

    @Test fun leavingMobileDataEndsIt() {
        hold.begin(onMobile = true)
        assertFalse(hold.holds { false })
        assertFalse("and it's over back on mobile data", hold.holds { true })
        hold.begin(onMobile = true)
        hold.end()
        assertFalse(hold.holds { true })
    }

    @Test fun weakWifiHoldsItUntilTheConnectionIsSteadyOrAnother() {
        hold.begin(onMobile = false)
        assertTrue(hold.holds { false })
        repeat(4) { minute(5_000) }
        assertFalse(hold.holds { false })
        hold.begin(onMobile = false)
        assertFalse("mobile data is another connection", hold.holds { true })
        assertFalse(hold.holds { false })
    }

    @Test fun itDoesntOutlastWhatItWasFor() {
        hold.begin(onMobile = false)
        now += 29 * 60_000
        assertTrue(hold.holds { false })
        // Still slow: it's kept from here.
        hold.fetched(500_000, 10_000)
        now += 29 * 60_000
        assertTrue(hold.holds { false })
        now += 60_000
        assertFalse("another day, maybe another Wi-Fi", hold.holds { false })
    }

    @Test fun aHiResFileNeedsAFasterConnection() {
        repeat(2) { hold.begin(onMobile = true, kbps = 3_000) }
        repeat(5) { minute(3_000) }
        assertTrue(hold.holds { true })
        repeat(4) { minute(5_000) }
        assertFalse(hold.holds { true })
    }

    private fun looks(vararg ahead: Long, loading: Boolean = true) = Draining().let { d -> ahead.map { d.look("a", it, loading) }.last() }

    @Test fun theSameStreamTriedAgainIsJudgedAfresh() {
        val draining = Draining()
        fun looks(vararg ahead: Long) = ahead.map { draining.look("a", it, true) }.last()
        assertTrue(looks(18_000, 17_200, 16_400, 15_500, 14_600, 13_700, 12_800, 11_900))
        assertFalse("back on it and filling", looks(10_000))
        assertTrue("running out again", looks(14_500, 14_100, 13_700, 13_300, 12_900, 12_500, 12_100, 11_700))
    }

    @Test fun aStreamRunningOutIsNoticedBeforeItStops() {
        assertTrue(looks(18_000, 17_200, 16_400, 15_500, 14_600, 13_700, 12_800, 11_900))
        assertTrue("slowly too", looks(14_400, 14_050, 13_700, 13_350, 13_000, 12_650, 12_300, 11_950))
        // Low but filling, as at a song's start; holding its own; or with plenty left.
        assertFalse(looks(1_000, 2_000, 3_000, 4_000, 5_000, 6_000, 7_000, 8_000))
        assertFalse(looks(11_000, 11_000, 10_900, 10_900, 10_900, 10_800, 10_800, 10_800))
        assertFalse(looks(90_000, 89_000, 88_000, 87_000, 86_000, 85_000, 84_000, 83_000))
        // Nothing being fetched, or a seek past what was ready.
        assertFalse(looks(18_000, 17_000, 16_000, 15_000, 14_000, 13_000, 12_000, 11_000, loading = false))
        assertFalse(looks(60_000, 59_000, 58_000, 57_000, 56_000, 55_000, 54_000, 500))
    }
}
