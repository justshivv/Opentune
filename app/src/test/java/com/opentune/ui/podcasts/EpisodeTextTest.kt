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
}
