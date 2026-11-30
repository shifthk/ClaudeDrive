package dev.claudedrive

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakerTextTest {

    @Test
    fun speaksOnlyCompleteSentences() {
        val text = "There's a 360 kW charger 14 km ahead. You'd arrive at 61"
        val end = Speaker.lastSentenceEnd(text)
        assertEquals("There's a 360 kW charger 14 km ahead.", text.substring(0, end))
    }

    @Test
    fun decimalsAreNotSentenceEnds() {
        assertEquals(0, Speaker.lastSentenceEnd("Tyre pressure is 2.5"))
        assertEquals(0, Speaker.lastSentenceEnd("It's 21.5"))
    }

    @Test
    fun sentenceNeedsTrailingSpaceOrNewline() {
        assertEquals(0, Speaker.lastSentenceEnd("Done."))
        assertEquals(5, Speaker.lastSentenceEnd("Done. "))
        assertEquals(5, Speaker.lastSentenceEnd("Line\nnext"))
    }

    @Test
    fun cleanStripsMarkdownForSpeech() {
        assertEquals(
            "Northgate Plaza is open until 10 pm.",
            Speaker.clean("**Northgate Plaza** is open until [10 pm](https://example.com)."),
        )
        assertEquals("Range: 412 km", Speaker.clean("# Range:   412 km"))
    }
}
