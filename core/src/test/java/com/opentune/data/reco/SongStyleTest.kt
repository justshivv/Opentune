package com.opentune.data.reco

import com.opentune.data.model.Song
import com.opentune.data.reco.SongStyle.Script
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongStyleTest {
    private fun song(title: String, artist: String = "") = Song(title, title, artist, null)

    @Test fun theScriptFollowsTheTitle() {
        assertEquals(Script.LATIN, SongStyle.scriptOf("Blinding Lights"))
        assertEquals(Script.DEVANAGARI, SongStyle.scriptOf("तुम ही हो"))
        assertEquals(Script.HANGUL, SongStyle.scriptOf("강남스타일"))
        assertEquals(Script.CYRILLIC, SongStyle.scriptOf("Кино - Группа крови"))
        assertNull(SongStyle.scriptOf("1999 !!"))
    }

    @Test fun aTitleInItsOwnScriptWithALatinAsideKeepsItsScript() {
        assertEquals(Script.DEVANAGARI, SongStyle.scriptOf("केसरिया (From Brahmastra)"))
        assertEquals(Script.TAMIL, SongStyle.scriptOf("வா வா பெண்ணே (Official Video)"))
    }

    @Test fun anyKanaIsJapaneseEvenAmongHan() {
        assertEquals(Script.KANA, SongStyle.scriptOf("夜に駆ける"))
        assertEquals(Script.HAN, SongStyle.scriptOf("月亮代表我的心"))
    }

    @Test fun theArtistGivesTheScriptWhenTheTitleHasNone() {
        assertEquals(Script.HANGUL, SongStyle.of(song("2002", "아이유")).script)
    }

    @Test fun styleWordsAreFound() {
        assertEquals(setOf("slowed"), SongStyle.tagsOf("Tum Hi Ho (Slowed + Reverb)"))
        assertEquals(setOf("lofi"), SongStyle.tagsOf("Raataan Lambiyan - Lo-Fi"))
        assertEquals(setOf("remix"), SongStyle.tagsOf("Levitating (DaBaby Remix)"))
        assertEquals(setOf("spedup"), SongStyle.tagsOf("Little Dark Age (sped up)"))
        assertEquals(emptySet<String>(), SongStyle.tagsOf("Speed of Sound"))
    }

    @Test fun liveCountsOnlyAsAnAside() {
        assertEquals(emptySet<String>(), SongStyle.tagsOf("Live Forever"))
        assertEquals(setOf("live"), SongStyle.tagsOf("Yellow (Live in Buenos Aires)"))
        assertEquals(setOf("live"), SongStyle.tagsOf("Hotel California - Live"))
    }

    @Test fun theTargetLeansOnTheLatestSongs() {
        val target = SongStyle.target(listOf(song("तुम ही हो"), song("केसरिया"), song("Perfect")))!!
        assertEquals(Script.DEVANAGARI, target.script)
        assertTrue(target.scriptShare > 0.8)
        assertNull(SongStyle.target(emptyList()))
    }

    @Test fun aSongInTheSameScriptAndStyleFitsBest() {
        val target = SongStyle.target(listOf(song("तुम ही हो (Slowed + Reverb)"), song("केसरिया (Slowed)")))
        val same = SongStyle.fit(SongStyle.of(song("चन्ना मेरेया (Slowed + Reverb)")), target)
        val plain = SongStyle.fit(SongStyle.of(song("चन्ना मेरेया")), target)
        val english = SongStyle.fit(SongStyle.of(song("Perfect (Slowed)")), target)
        assertEquals(1.0, same, 1e-9)
        assertTrue(same > plain)
        assertTrue(plain > english)
        assertEquals(1.0, SongStyle.fit(SongStyle.of(song("Perfect")), null), 1e-9)
    }

    @Test fun aStyleWordTheTargetDoesNotCarryCosts() {
        val target = SongStyle.target(listOf(song("Perfect"), song("Photograph")))
        assertTrue(SongStyle.fit(SongStyle.of(song("Shape of You (Remix)")), target) < SongStyle.fit(SongStyle.of(song("Shape of You")), target))
    }
}
