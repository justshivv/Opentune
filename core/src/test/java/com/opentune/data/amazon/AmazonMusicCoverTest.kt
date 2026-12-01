package com.opentune.data.amazon

import com.opentune.data.model.Song
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which finds are taken as the song Amazon names, and which are clearly another act's. */
class AmazonMusicCoverTest {
    private fun kept(title: String, artist: String?, found: String, by: String): Boolean =
        AmazonMusicImport.sungBy(AmazonMusicBackup.Track(title, artist), Song("video", found, by, null))

    @Test
    fun theSameActWrittenAnotherWayIsKept() {
        // A featuring Amazon hangs on the artist, where YouTube Music hangs it on the title.
        assertTrue(kept("Break Free", "Ariana Grande", "Break Free", "Ariana Grande [feat. Zedd]"))
        assertTrue(kept("Party Rock Anthem", "LMFAO [feat. Lauren Bennett & GoonRock]", "Party Rock Anthem", "LMFAO"))
        // A duet Amazon names in full and YouTube Music names in part.
        assertTrue(kept("Despacito", "Daddy Yankee & Luis Fonsi", "Despacito", "Luis Fonsi"))
        // One act with or without its article.
        assertTrue(kept("Rock That Body", "Black Eyed Peas", "Rock That Body", "The Black Eyed Peas"))
        // One act whose name is written with punctuation, money or a dollar sign.
        assertTrue(kept("Just Give Me a Reason", "P!nk", "Just Give Me a Reason", "Pink"))
        assertTrue(kept("Tik Tok", "Ke\$ha", "Tik Tok", "Kesha"))
        assertTrue(kept("All Falls Down", "A\$AP Rocky", "All Falls Down", "ASAP Rocky"))
    }

    @Test
    fun aNameOneLetterOffIsAnotherAct() {
        // A karaoke take credited "REMONES" stood in for two Ramones plays, one
        // letter from the name it was copying; a letter changed is a different
        // name, and only a letter left out is the same one written another way.
        assertFalse(kept("Blitzkrieg Bop", "Ramones", "Blitzkrieg Bop", "REMONES"))
        assertFalse(kept("Sedated", "Ramones", "Sedated", "Remones"))
        assertTrue(kept("Just Give Me a Reason", "Pink", "Just Give Me a Reason", "Pnk"))
    }

    @Test
    fun aNameWrittenWithoutItsMarksIsTheSameAct() {
        // One service writes the marks a name's letters wear and the other leaves
        // them off, far more often than they disagree over a letter. The marks
        // aren't part of the name, so the plays are still the artist's own, and
        // that holds whichever side is the one missing them.
        assertTrue(kept("Halo", "Beyoncé", "Halo", "Beyonce"))
        assertTrue(kept("Halo", "Beyonce", "Halo", "Beyoncé"))
        assertTrue(kept("Jóga", "Björk", "Jóga", "Bjork"))
        // A letter of its own is still another name, marks or no marks.
        assertFalse(kept("Blitzkrieg Bop", "Ramones", "Blitzkrieg Bop", "REMONES"))
    }

    @Test
    fun aCoverOrAKaraokeTakeByAnotherActIsPassedOver() {
        assertFalse(kept("Break Free", "Ariana Grande", "Break Free", "NYE Party Band"))
        assertFalse(kept("Umbrella", "Rihanna", "Umbrella", "The Gem Singers"))
        assertFalse(kept("Party Rock Anthem", "LMFAO", "Party Rock Anthem", "The True Star"))
        assertFalse(kept("In the End", "Linkin Park", "In the End", "Halocene"))
    }

    @Test
    fun aTributeActThatNamesTheRealOneIsStillAnotherAct() {
        assertFalse(kept("I Gotta Feeling", "Black Eyed Peas", "I Gotta Feeling", "Made famous by Black eyed peas"))
        assertFalse(kept("Someone Like You", "Adele", "Someone Like You", "In the Style of Adele"))
        assertFalse(kept("Bohemian Rhapsody", "Queen", "Bohemian Rhapsody", "A Tribute to Queen"))
        // No phrase has to be listed for it: any word of its own that is not an
        // article or a second singer makes a name a different act.
        assertFalse(kept("I Gotta Feeling", "Black Eyed Peas", "I Gotta Feeling", "Karaoke Hits: Black Eyed Peas"))
        assertFalse(kept("I Gotta Feeling", "Black Eyed Peas", "I Gotta Feeling", "Black Eyed Peas Sing-Along"))
        assertFalse(kept("I Gotta Feeling", "Black Eyed Peas", "I Gotta Feeling", "Black Eyed Peas Party Band"))
        // And the real one is still the real one, article and all.
        assertTrue(kept("I Gotta Feeling", "Black Eyed Peas", "I Gotta Feeling", "The Black Eyed Peas"))
        assertTrue(kept("I Gotta Feeling", "Black Eyed Peas", "I Gotta Feeling", "Black Eyed Peas feat. Fergie"))
    }

    @Test
    fun aRowThatNamesNoOneIsNotJudgedByTheFind() {
        assertTrue(kept("Zombie", null, "Zombie", "Anyone At All"))
        assertTrue(kept("Zombie", "", "Zombie", "Anyone At All"))
    }
}
