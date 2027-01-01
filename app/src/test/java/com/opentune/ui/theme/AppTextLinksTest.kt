package com.opentune.ui.theme

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import org.junit.Assert.assertEquals
import org.junit.Test

class AppTextLinksTest {
    @Test fun linksSurviveTheContentDirection() {
        val text = buildAnnotatedString {
            append("Lyrics from ")
            withLink(LinkAnnotation.Url("https://example.org")) { append("Unison") }
        }
        val shown = directedByContent(text)
        assertEquals(text.text, shown.text)
        assertEquals(1, shown.getLinkAnnotations(0, shown.length).size)
    }
}
