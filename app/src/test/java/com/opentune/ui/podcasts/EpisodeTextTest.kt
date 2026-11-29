package com.opentune.ui.podcasts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpisodeTextTest {
    @Test fun onlyTagsAndHandlesLeaveNoDescription() {
        assertNull(EpisodeText.description("@dailyledger #Election #ChiefCommissioner #Assembly #Democracy #Citizens #IndianDemocrac…"))
        assertNull(EpisodeText.description("#newsdesk #riverstate #morningshow #coastline #eveningbrief #hilltown …"))
    }

    @Test fun subscribeAndSupportLinesGo() {
        assertNull(EpisodeText.description("🔴 Subscribe To The Channel & Support Our Work! - https://www.patreon.com/someshow or YT Join Button …"))
        assertNull(EpisodeText.description("Like, share and hit the bell icon!\nFollow us on Instagram: instagram.com/someshow"))
    }

    @Test fun theWordsAroundTheNoiseStay() {
        assertEquals(
            "We talk to a lighthouse keeper about forty winters on the coast.",
            EpisodeText.description("We talk to a lighthouse keeper about forty winters on the coast. Subscribe for more! https://example.com/show #lighthouse @harbourhour"),
        )
    }

    @Test fun linesAreJoinedAndLinksDropped() {
        assertEquals(
            "Part two of the river series. The ferrymen remember the flood of the old town.",
            EpisodeText.description("Part two of the river series.\n\nThe ferrymen remember the flood of the old town.\nWatch the full episode here:\nhttps://youtu.be/abc123\nInstagram: @riverseries"),
        )
    }

    @Test fun devanagariStaysWhole() {
        val text = "परिसीमन को लेकर सरकार के पास क्या योजना है? आखिर नंबर कहां से आएंगे और इस बार विपक्ष की रणनीति क्या होगी?"
        assertEquals(text, EpisodeText.description("$text #राजनीति #समाचार"))
        assertNull(EpisodeText.description("चैनल को सब्सक्राइब करें और बेल आइकन दबाएं https://example.in"))
    }

    @Test fun tooLittleLeftIsNoDescription() {
        assertNull(EpisodeText.description("Episode 12 https://example.com"))
        assertNull(EpisodeText.description("   "))
        assertNull(EpisodeText.description(null))
    }

    @Test fun aDescriptionThatOnlyRepeatsTheTitleIsDropped() {
        assertNull(EpisodeText.description("The Quiet Harbour Hour, episode on winter ferries #ferries", title = "The Quiet Harbour Hour, episode on winter ferries"))
    }

    @Test fun emailsAndBareDomainsGo() {
        assertEquals(
            "A slow walk through the night market with two old friends.",
            EpisodeText.description("A slow walk through the night market with two old friends. For business enquiries: hello@example.com\nexample.org/market"),
        )
    }

    @Test fun trailingTagsComeOffTitles() {
        assertEquals("कसाई बोला बकरियों को सुरक्षा दी जाएगी", EpisodeText.title("कसाई बोला बकरियों को सुरक्षा दी जाएगी   #EP3577 #riverstate  #morning #up"))
        assertEquals("Winter ferries | Harbour Hour", EpisodeText.title("Winter ferries | Harbour Hour #shorts"))
    }

    @Test fun numberTagsAndInnerTagsStayInTitles() {
        assertEquals("#1458 Night Market Stories", EpisodeText.title("#1458 Night Market Stories"))
        assertEquals("Why #Kites fly higher in spring", EpisodeText.title("Why #Kites fly higher in spring"))
        assertEquals("Episode #12", EpisodeText.title("Episode #12"))
        assertEquals("#onlytags #here", EpisodeText.title("#onlytags #here"))
    }

    // ---- Channel credits in titles ----------------------------------------------------------------

    @Test fun creditsFromTheShowsNameOnComeOff() {
        assertEquals(
            "The Lantern and the Lighthouse Podcast",
            EpisodeText.withoutCredits("The Lantern and the Lighthouse Podcast | Harbour Talks | Ilan Varo | Tide Insurance", "Harbour Talks Podcast"),
        )
        assertEquals("Winter ferries", EpisodeText.withoutCredits("Winter ferries | Harbour Hour", "Harbour Hour"))
        assertEquals("Winter ferries", EpisodeText.withoutCredits("Winter ferries｜Harbour Hour｜Official", "Harbour Hour"))
    }

    @Test fun partsBeforeTheShowsNameStay() {
        assertEquals(
            "Winter ferries | Oren Vale",
            EpisodeText.withoutCredits("Winter ferries | Oren Vale | Harbour Hour | Tide Insurance", "Harbour Hour"),
        )
    }

    @Test fun withoutTheShowsNameNothingIsCut() {
        val title = "Did the Harbour Board Sink the Ferry Plan - Or Are the Islanders to Blame? | Oren Vale"
        assertEquals(title, EpisodeText.withoutCredits(title, "Island Social Tracker"))
        assertEquals("#1458 Ekantik Varta & Darshan / Shri Hit Lantern Ji", EpisodeText.withoutCredits("#1458 Ekantik Varta & Darshan / Shri Hit Lantern Ji", "Bhajan Path"))
        assertEquals("Winter ferries | Harbour Hour", EpisodeText.withoutCredits("Winter ferries | Harbour Hour", null))
        assertEquals("Winter ferries | Harbour Hour", EpisodeText.withoutCredits("Winter ferries | Harbour Hour", " "))
    }

    @Test fun aShortWordOfTheShowsNameIsNotTheShow() {
        // "Talks" is in "Harbour Talks Podcast", but it's no name of the show on its own.
        assertEquals("Winter ferries | Talks", EpisodeText.withoutCredits("Winter ferries | Talks", "Harbour Talks Podcast"))
        assertEquals("Winter ferries | HH", EpisodeText.withoutCredits("Winter ferries | HH", "HH"))
    }

    @Test fun aLastPartThatIsTheShowComesOff() {
        assertEquals(
            "परिसीमन पर बड़ा दांव, बंदरगाह में कैसे बंटेंगी सीटें?",
            EpisodeText.withoutCredits("परिसीमन पर बड़ा दांव, बंदरगाह में कैसे बंटेंगी सीटें?: Reporters Off Deck", "Reporters Off Deck | रिपोर्टर्स ऑफ डेक"),
        )
        assertEquals("The night market", EpisodeText.withoutCredits("The night market - Harbour Hour", "Harbour Hour"))
        assertEquals("The night market", EpisodeText.withoutCredits("The night market — रिपोर्टर्स ऑफ डेक", "Reporters Off Deck | रिपोर्टर्स ऑफ डेक"))
        // A dash inside the title, with no show's name after it, stays.
        assertEquals("Salt - and the sea", EpisodeText.withoutCredits("Salt - and the sea", "Harbour Hour"))
    }

    @Test fun theShowsNameInFrontComesOffWhenATitleFollows() {
        assertEquals("The night market", EpisodeText.withoutCredits("Harbour Hour | The night market", "Harbour Hour"))
        // What's left would be a stub: the title stays whole.
        assertEquals("Harbour Hour | Ep 3", EpisodeText.withoutCredits("Harbour Hour | Ep 3", "Harbour Hour"))
    }

    @Test fun aTitleThatIsOnlyTheShowStaysWhole() {
        assertEquals("Harbour Hour | Harbour Hour", EpisodeText.withoutCredits("Harbour Hour | Harbour Hour", "Harbour Hour"))
        assertEquals("Ep 3 | Harbour Hour", EpisodeText.withoutCredits("Ep 3 | Harbour Hour", "Harbour Hour"))
    }
}
