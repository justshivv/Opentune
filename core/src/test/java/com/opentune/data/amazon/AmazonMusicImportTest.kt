package com.opentune.data.amazon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What an import won't look up: a lone word finds covers and karaoke on
 * YouTube Music's search, never the song, so it is left alone.
 */
class AmazonMusicImportTest {
    @Test fun aOneWordTitleWithNobodyNamedIsNotSearchedFor() {
        assertFalse(AmazonMusicImport.searchable(AmazonMusicBackup.Track("Toxicity")))
        assertFalse(AmazonMusicImport.searchable(AmazonMusicBackup.Track("Fantasy", artist = "")))
        assertFalse(AmazonMusicImport.searchable(AmazonMusicBackup.Track(" Elephant ")))
    }

    @Test fun aOneWordTitleWithAnArtistIsWorthASearch() {
        assertTrue(AmazonMusicImport.searchable(AmazonMusicBackup.Track("Mantra", artist = "BLACKPINK")))
        assertTrue(AmazonMusicImport.searchable(AmazonMusicBackup.Track("Toxicity", artist = "System of a Down")))
    }

    @Test fun aNameOfTwoWordsOrMoreStandsOnItsOwn() {
        assertTrue(AmazonMusicImport.searchable(AmazonMusicBackup.Track("Black Hole Sun")))
        assertTrue(AmazonMusicImport.searchable(AmazonMusicBackup.Track("I Alone")))
    }
}
