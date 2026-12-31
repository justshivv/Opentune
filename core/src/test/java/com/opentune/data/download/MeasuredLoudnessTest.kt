package com.opentune.data.download

import com.opentune.data.local.LocalLoudness
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeasuredLoudnessTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun theMethodIsSavedWithTheFigure() {
        val text = json.encodeToString(MeasuredLoudness.serializer(), MeasuredLoudness(-9.0, -0.5, 100, MeasuredLoudness.METHOD))
        assertTrue(text, text.contains("\"method\":${MeasuredLoudness.METHOD}"))
        assertEquals(MeasuredLoudness.METHOD, json.decodeFromString(MeasuredLoudness.serializer(), text).method)
    }

    @Test fun aFigureSavedWithoutAMethodIsNotTakenForTheCurrentOne() {
        val old = json.decodeFromString(MeasuredLoudness.serializer(), """{"lufs":-9.0,"truePeakDb":-0.5,"bytes":100}""")
        assertTrue(old.method != MeasuredLoudness.METHOD)
    }

    @Test fun aPhoneFileFigureSavesItsMethodToo() {
        val m = LocalLoudness.Measured(-9.0, -0.5, 100, 5, MeasuredLoudness.METHOD)
        val text = json.encodeToString(LocalLoudness.Measured.serializer(), m)
        assertTrue(text, text.contains("\"method\":${MeasuredLoudness.METHOD}"))
    }
}
