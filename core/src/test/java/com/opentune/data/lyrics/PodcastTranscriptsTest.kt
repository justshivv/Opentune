package com.opentune.data.lyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A podcast episode's transcript, from its captions: real ones, saved from YouTube. */
class PodcastTranscriptsTest {
    private fun text(name: String) = javaClass.classLoader!!.getResource("transcripts/$name")!!.readText()
    private fun json(s: String) = Json.parseToJsonElement(s) as JsonObject
    private fun lang(t: JsonObject?) = (t?.get("languageCode") as? JsonPrimitive)?.contentOrNull
    private fun kind(t: JsonObject?) = (t?.get("kind") as? JsonPrimitive)?.contentOrNull

    @Test fun automaticCaptionsBecomeSentencesTimedWordByWord() {
        val lines = PodcastTranscripts.lines(text("auto-cs.xml"))
        val first = lines.first()
        assertEquals("Dobrý den, přátelé.", first.text)
        assertEquals(359L, first.startMs)
        assertTrue(first.wordSynced)
        assertEquals(listOf("Dobrý ", "den, ", "přátelé."), first.words.map { it.text })
        // Each word at its own time: the caption's start plus the word's offset.
        assertEquals(359L + 281, first.words[1].startMs)
        assertEquals("ends where the next word starts", first.words[2].startMs, first.words[1].endMs)
        assertEquals("Tady je podcast Kecia politika 292.", lines[1].text)
        // The empty captions between the shown ones leave no blank lines, and lines don't overlap.
        assertTrue(lines.all { it.text.isNotBlank() && it.text.length <= 120 })
        lines.zipWithNext().forEach { (a, b) -> assertTrue("${a.text} / ${b.text}", a.endMs <= b.startMs) }
    }

    @Test fun handMadeCaptionsJoinIntoSentences() {
        val xml = """<timedtext format="3"><body>
            <p t="140" d="3620">- The following is a conversation with
Preston Stewart</p>
            <p t="4180" d="4000">about the war &amp; its drones.</p>
            <p t="8380" d="2000">[Music]</p>
            <p t="12000" d="3000">Here we go.</p>
            </body></timedtext>"""
        val lines = PodcastTranscripts.lines(xml)
        // The sentence's two captions are one line.
        assertEquals(listOf("- The following is a conversation with Preston Stewart about the war & its drones.", "Here we go."), lines.map { it.text })
        assertFalse(lines.first().wordSynced)
        assertEquals(140L, lines.first().startMs)
        assertEquals("the words are spread over each caption's own time", 4180L, lines.first().words.first { it.text.startsWith("about") }.startMs)
    }

    @Test fun anotherSpeakerStartsALineAndDatesDontEndSentences() {
        val xml = """<timedtext format="3"><body>
            <p t="0" d="3000" w="1"><s>Bylo</s><s t="300"> to</s><s t="500"> v</s><s t="700"> neděli</s><s t="1000"> 15.</s><s t="1300"> listopadu.</s><s t="1700"> [odkašlání]</s><s t="1800"> No</s></p>
            <p t="2000" d="2000" w="1"><s>&gt;&gt; je</s><s t="200"> to</s><s t="400"> tak.</s></p>
            </body></timedtext>"""
        val lines = PodcastTranscripts.lines(xml)
        assertEquals(listOf("Bylo to v neděli 15. listopadu.", "No", "je to tak."), lines.map { it.text })
        assertEquals(2000L, lines[2].startMs)
    }

    private fun words(text: String) = text.split(' ').mapIndexed { i, w -> "<s t=\"${i * 200}\"> $w</s>" }
        .joinToString("", "<timedtext format=\"3\"><body><p t=\"0\" d=\"20000\" w=\"1\">", "</p></body></timedtext>")
    private fun lineTexts(text: String) = PodcastTranscripts.lines(words(text)).map { it.text }

    private val sentence = "Time passes and they are too busy playing some silly game to check any of their text messages."
    private val long = "I try to keep my thoughts focused on hoping they're just having a good time and too busy playing some silly game to check their text messages."

    @Test fun aSentenceIsLetFinish() {
        assertEquals(listOf(sentence), lineTexts(sentence))
    }

    @Test fun aSentenceTooLongForALineIsSplitEvenly() {
        val lines = lineTexts(long)
        assertEquals(2, lines.size)
        assertEquals(long, lines.joinToString(" "))
        assertTrue(lines.toString(), lines.all { it.length in 55..90 })
    }

    @Test fun severalSentencesShareALineOnlyUpToTheShorterLimit() {
        assertEquals(listOf("Yes. It was a really good day."), lineTexts("Yes. It was a really good day."))
        assertEquals(listOf("Yes.", sentence), lineTexts("Yes. $sentence"))
    }

    @Test fun wordsThatEndNoSentenceKeepTheShorterLimit() {
        val lines = lineTexts(long.dropLast(1))
        assertTrue(lines.toString(), lines.size == 2 && lines.all { it.length <= 70 })
    }

    @Test fun thePodcastsOwnLanguageIsChosenNotTheFirstListed() {
        // Arabic, Dutch, English and Polish automatic tracks; the episode is in English.
        val t = PodcastTranscripts.pick(json(text("renderer-several-auto.json")))
        assertEquals("en", lang(t))
    }

    @Test fun handMadeCaptionsBeatAutomaticOnes() {
        val r = json("""{"captionTracks":[{"languageCode":"en","kind":"asr","baseUrl":"a"},{"languageCode":"en-US","baseUrl":"m"},{"languageCode":"de","baseUrl":"d"}],
            "audioTracks":[{"captionTrackIndices":[0,1,2]}],"defaultAudioTrackIndex":0}""")
        val t = PodcastTranscripts.pick(r)
        assertEquals("en-US", lang(t))
        assertNull(kind(t))
    }

    @Test fun automaticCaptionsAloneAreUsedAndNoneMeansNoTranscript() {
        assertEquals("asr", kind(PodcastTranscripts.pick(json("""{"captionTracks":[{"languageCode":"cs","kind":"asr","baseUrl":"a"}]}"""))))
        assertNull(PodcastTranscripts.pick(json("""{"captionTracks":[]}""")))
    }
}
