package com.opentune.data

import com.opentune.data.lossless.ExternalStreams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a shared log says of the app hanging. */
class HangNotesTest {
    @Test
    fun hangsAreKeptWholeHoweverMuchWasLoggedSince() {
        val hang = listOf(
            "12-31 12:58:00.000 W Hang: The app hasn't answered for 700 ms (BLOCKED)",
            "    at androidx.media3.datasource.cache.SimpleCache.getContentMetadata(SimpleCache.java:1)",
        )
        val closed = "12-31 13:01:00.000 I Exit: Closed at 12-31 13:00:00: it stopped answering"
        val error = listOf("12-31 12:59:00.000 W RelayPool: 503", "    java.io.IOException: relay")
        val noise = (1..5_000).map { "12-31 13:02:00.000 D ExternalStreams: song $it: searching" }
        assertEquals((hang + closed).joinToString("\n"), LogExport.hangs(hang + error + closed + noise))
        assertEquals("", LogExport.hangs(noise))
    }

    @Test
    fun aWaitingThreadIsNoHang() {
        fun stack(method: String) = arrayOf(StackTraceElement("android.os.MessageQueue", method, "MessageQueue.java", 1))
        assertTrue(HangWatch.idle(stack("nativePollOnce")))
        assertTrue(HangWatch.idle(emptyArray()))
        assertFalse(HangWatch.idle(stack("next")))
        assertEquals("\n    at android.os.MessageQueue.next(MessageQueue.java:1)", HangWatch.frames(stack("next") + stack("loop"), 1))
    }

    @Test
    fun onlyTheMainThreadIsTakenFromAndroidsTrace() {
        val trace = """
            ----- pid 1 -----
            "Signal Catcher" daemon prio=10
              at nothing.here(X.java:1)

            "main" prio=5 tid=1 Blocked
              | group="main" sCount=1
              at com.opentune.Slow.read(Slow.kt:12)
              - waiting to lock <0x01> held by thread 9

            "other" prio=5
              at other.Thing.run(T.java:2)
        """.trimIndent()
        assertEquals("\n    \"main\" prio=5 tid=1 Blocked\n    at com.opentune.Slow.read(Slow.kt:12)\n    - waiting to lock <0x01> held by thread 9",
            AppExits.mainThread(trace.lineSequence()))
    }

    @Test
    fun aSourceReportLogsOnlyWhatIsNew() {
        assertEquals(listOf("A: searching"), ExternalStreams.newLines(null, "A: searching"))
        assertEquals(listOf("B: verified FLAC"), ExternalStreams.newLines("A: searching\nB: searching", "A: searching\nB: verified FLAC"))
        assertTrue(ExternalStreams.newLines("A: searching\nB: searching", "A: searching").isEmpty())
    }
}
