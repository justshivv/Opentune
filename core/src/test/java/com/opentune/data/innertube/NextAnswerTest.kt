package com.opentune.data.innertube

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** YouTube Music's answers kept for a few minutes: small, and the same once read again. */
class NextAnswerTest {
    @Test fun aKeptAnswerComesBackAsItWas() {
        val text = javaClass.classLoader!!.getResource("ytm-playlist-page1.json")!!.readText()
        for (answer in listOf(text, """{"title":"Beyoncé \"Halo\" 日本 🎵\n","plays":12,"live":false,"album":null}""").map { Json.parseToJsonElement(it).jsonObject }) {
            assertEquals(answer, Json.parseToJsonElement(Innertube.unpacked(Innertube.packed(answer))))
        }
        val kept = Innertube.packed(Json.parseToJsonElement(text).jsonObject).size
        assertTrue("$kept bytes kept of ${text.length}", kept < text.length / 5)
    }
}
