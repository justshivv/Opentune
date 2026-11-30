package com.opentune.data.amazon

import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a second import of one archive may change: nothing. The search behind it
 * doesn't answer the same way twice — two runs of this same backup found 79
 * songs the first had parked and lost 52 it had found, adding 606 plays that
 * were already accounted for — so each answer is kept and read instead of
 * asked for again, and the review list keeps what the run before left on it.
 */
class AmazonMusicRepeatImportTest {
    private fun song(videoId: String, title: String, artist: String) =
        Song(videoId, title, artist, thumbnailUrl = null)

    private val archive = AmazonMusicBackup.Backup(
        history = listOf(
            AmazonMusicBackup.Play(AmazonMusicBackup.Track("Golden", "Harry Styles", asin = "A1"), playedAt = 1_000L, listenedMs = 200_000L),
            AmazonMusicBackup.Play(AmazonMusicBackup.Track("Raining Tacos", "Parry Gripp", asin = "A2"), playedAt = 2_000L, listenedMs = 60_000L),
        ),
    )

    /** A run of YouTube Music's search: what it answers for each Amazon track, how often it was asked, and what it can't answer. */
    private class Search(private val answers: Map<String, Song?>, private val broken: Set<String> = emptySet()) {
        var asked = 0
        var titles = mutableListOf<String>()
        suspend fun find(track: AmazonMusicBackup.Track): Song? {
            asked++
            titles += track.title
            // No network, or the search timed out: an answer this run never got.
            if (track.asin in broken) throw java.io.IOException("no network")
            return answers[track.asin]
        }
    }

    /** The finder the last [importHistory] built, so a test can read what it asked again and what it found. */
    private var lastFinder: AmazonMusicImport.Finder? = null

    /** The import's listening-history stage over [search] instead of the network, reading [book] as it goes. */
    private fun importHistory(book: AmazonMusicMatches.Book, search: Search): Int = runBlocking {
        val finder = AmazonMusicImport.Finder(book) { search.find(it) }
        lastFinder = finder
        val records = archive.history.mapNotNull { play ->
            finder.find(play.track)?.let { found ->
                PlayRecord(
                    videoId = found.videoId,
                    title = found.title,
                    artist = found.artist,
                    thumbnailUrl = found.thumbnailUrl,
                    playedAt = play.playedAt,
                    listenedMs = play.listenedMs,
                    fromAccount = true,
                )
            }
        }
        History.addImported(records)
    }

    @Test
    fun aReRunOfTheSameBackupAddsNoPlaysEvenWhenTheSearchAnswersDifferently() {
        History.clear()
        val book = AmazonMusicMatches.Book()
        val first = Search(mapOf("A1" to song("golden", "Golden", "Harry Styles"), "A2" to song("tacos", "Raining Tacos", "Parry Gripp")))
        assertEquals(2, importHistory(book, first))
        assertEquals(2, History.records.value.size)

        // The same archive again: the search lands another video for one song and nothing at all for the other.
        val second = Search(mapOf("A1" to song("golden-live", "Golden (Live)", "Harry Styles"), "A2" to null))
        assertEquals(0, importHistory(book, second))
        assertEquals(2, History.records.value.size)
        // Neither song was asked about again: last run's answers were read instead.
        assertEquals(0, second.asked)
    }

    @Test
    fun aSongMissedOnceStaysMissedRatherThanBeingLandedOnTheNextRun() {
        History.clear()
        val book = AmazonMusicMatches.Book()
        // Nothing to be found for either song, so no play comes over.
        val first = Search(mapOf("A1" to null, "A2" to null))
        assertEquals(0, importHistory(book, first))
        assertTrue(book.has(AmazonMusicMatches.keyOf("Golden", "Harry Styles")))

        // The next run's search would land them both; the miss it kept settles it, so nothing is added.
        val second = Search(mapOf("A1" to song("golden", "Golden", "Harry Styles"), "A2" to song("tacos", "Raining Tacos", "Parry Gripp")))
        assertEquals(0, importHistory(book, second))
        assertEquals(0, second.asked)
        assertEquals(0, History.records.value.size)
    }

    @Test
    fun aSearchThatFailsIsAskedAgainRatherThanKeptAsNotFound() {
        History.clear()
        val book = AmazonMusicMatches.Book()
        // Nothing wrong with the archive: the search itself couldn't be reached.
        val offline = Search(mapOf("A1" to song("golden", "Golden", "Harry Styles")), broken = setOf("A1", "A2"))
        assertEquals(0, importHistory(book, offline))
        assertEquals(0, History.records.value.size)
        // A failed search says nothing of the song, so nothing is kept to read as "not found".
        assertFalse(book.has(AmazonMusicMatches.keyOf("Golden", "Harry Styles")))
        assertFalse(book.has(AmazonMusicMatches.keyOf("Raining Tacos", "Parry Gripp")))

        // The next import asks again, and this time brings both plays over.
        val online = Search(mapOf("A1" to song("golden", "Golden", "Harry Styles"), "A2" to song("tacos", "Raining Tacos", "Parry Gripp")))
        assertEquals(2, importHistory(book, online))
        assertEquals(2, online.asked)
        assertEquals(2, History.records.value.size)
    }

    @Test
    fun aMissKeptBeforeAFailedSearchWasToldApartIsAskedAgainOnceAndThenLeftAlone() {
        History.clear()
        // What the phone holds today: a bare map from before a failed search could be told from a
        // real one, so a miss in it may be a search that never answered at all.
        val golden = AmazonMusicMatches.keyOf("Golden", "Harry Styles")
        val tacos = AmazonMusicMatches.keyOf("Raining Tacos", "Parry Gripp")
        val kept = AmazonMusicMatches.parse("""{"$golden":null,"$tacos":null}""")
        assertEquals(2, kept.songs.size)
        assertEquals(setOf(golden, tacos), kept.unverified)
        // Saved before the asking is done, the file still says so: a run cut short, or a song picked
        // by hand in between, must not settle a miss nobody asked about.
        val halfSaved = AmazonMusicMatches.parse(AmazonMusicMatches.format(kept.songs, kept.unverified))
        assertEquals(setOf(golden, tacos), halfSaved.unverified)
        val book = AmazonMusicMatches.Book()
        book.fill(kept.songs, kept.unverified)

        // The next import asks about both again: one is there after all, and its play comes back.
        val first = Search(mapOf("A1" to song("golden", "Golden", "Harry Styles"), "A2" to null))
        assertEquals(1, importHistory(book, first))
        assertEquals(2, first.asked)
        assertEquals(setOf(golden), lastFinder!!.recovered())
        assertEquals(2, lastFinder!!.reaskedCount())

        // Kept as settled now: the next run reads it rather than asking, and adds nothing.
        val saved = AmazonMusicMatches.parse(AmazonMusicMatches.format(book.snapshot(), book.unverified()))
        assertTrue(saved.unverified.isEmpty())
        val after = AmazonMusicMatches.Book()
        after.fill(saved.songs, saved.unverified)
        val second = Search(mapOf("A1" to song("golden-live", "Golden (Live)", "Harry Styles"), "A2" to song("tacos", "Raining Tacos", "Parry Gripp")))
        assertEquals(0, importHistory(after, second))
        assertEquals(0, second.asked)
        assertEquals(1, History.records.value.size)
    }

    @Test
    fun aMissKeptOnceASearchCouldBeTrustedIsBelievedRatherThanAskedAgain() {
        History.clear()
        val golden = AmazonMusicMatches.keyOf("Golden", "Harry Styles")
        // What an import of this build leaves: a stamped file, every miss in it one a search answered.
        val kept = AmazonMusicMatches.parse(AmazonMusicMatches.format(mapOf(golden to null), emptySet()))
        assertTrue(kept.unverified.isEmpty())
        val book = AmazonMusicMatches.Book()
        book.fill(kept.songs, kept.unverified)

        // The search would land it now; the miss it kept was a real no-result, so it is not asked about.
        val search = Search(mapOf("A1" to song("golden", "Golden", "Harry Styles")))
        assertEquals(0, importHistory(book, search))
        // Only the song nothing is known of was asked about; the kept miss was read as it is.
        assertEquals(listOf("Raining Tacos"), search.titles)
        assertEquals(0, History.records.value.size)
    }

    @Test
    fun theReviewListKeepsWhatAnEarlierImportLeftAndTakesInThisRunsMisses() {
        val handClap = AmazonMusicUnmatched.Item("HandClap", "Fitz and the Tantrums", plays = listOf(AmazonMusicUnmatched.Play(1_000L, 200_000L)))
        val apt = AmazonMusicUnmatched.Item("APT.", "ROSÉ", plays = listOf(AmazonMusicUnmatched.Play(2_000L, 30_000L)))
        val typa = AmazonMusicUnmatched.Item("Typa Girl", "BLACKPINK", plays = listOf(AmazonMusicUnmatched.Play(3_000L, 20_000L)))
        // This run found APT. and missed the other two — the one the run before left on the list stays.
        val merged = AmazonMusicUnmatched.merged(listOf(handClap, apt), listOf(typa), found = setOf(apt.key))
        assertEquals(setOf(handClap.key, typa.key), merged.map { it.key }.toSet())
        assertEquals(200_000L, merged.single { it.key == handClap.key }.plays.single().listenedMs)
    }

    @Test
    fun aSongMissedAgainKeepsEachOfItsPlaysOnce() {
        val miss = AmazonMusicUnmatched.Item("HandClap", plays = listOf(AmazonMusicUnmatched.Play(1_000L, 200_000L)))
        // The next run misses the same song again, and knows it was liked.
        val again = AmazonMusicUnmatched.Item("HandClap", liked = true, plays = listOf(AmazonMusicUnmatched.Play(1_000L, 200_000L)))
        val merged = AmazonMusicUnmatched.merged(listOf(miss), listOf(again), found = emptySet())
        val one = merged.single()
        assertEquals(1, one.plays.size)
        assertTrue(one.liked)
    }
}
