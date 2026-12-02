package dev.claudedrive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordTest {
    private fun result(vararg words: Triple<String, Double, Double>) =
        """{"result": [${words.joinToString(",") { (w, conf, start) ->
            """{"word": "$w", "conf": $conf, "start": $start, "end": ${start + 0.3}}"""
        }}], "text": "${words.joinToString(" ") { it.first }}"}"""

    @Test
    fun heardWhenBothWordsAreSure() {
        assertTrue(VoskWakeDetector.heard(result(Triple("hey", 0.9, 1.0), Triple("claude", 0.7, 1.35)), 0.6f))
    }

    @Test
    fun heardInsideLongerSpeech() {
        val r = result(Triple("[unk]", 1.0, 0.2), Triple("hey", 1.0, 1.0), Triple("claude", 1.0, 1.4), Triple("what", 0.8, 2.0))
        assertTrue(VoskWakeDetector.heard(r, 0.6f))
    }

    @Test
    fun notHeardWhenUnsure() {
        assertFalse(VoskWakeDetector.heard(result(Triple("hey", 0.9, 1.0), Triple("claude", 0.5, 1.35)), 0.6f))
        assertTrue(VoskWakeDetector.heard(result(Triple("hey", 0.9, 1.0), Triple("claude", 0.5, 1.35)), 0.4f))
    }

    @Test
    fun notHeardWithALongPauseOrOtherWords() {
        assertFalse(VoskWakeDetector.heard(result(Triple("hey", 1.0, 1.0), Triple("claude", 1.0, 2.0)), 0.6f))
        assertFalse(VoskWakeDetector.heard(result(Triple("hey", 1.0, 1.0), Triple("cloud", 1.0, 1.35)), 0.6f))
        assertFalse(VoskWakeDetector.heard(result(Triple("claude", 1.0, 1.0)), 0.6f))
        assertFalse(VoskWakeDetector.heard("""{"text": ""}""", 0.6f))
        assertFalse(VoskWakeDetector.heard("not json", 0.6f))
    }
}

class MoonshineWakeTest {
    private val names = setOf("claude")

    @Test
    fun matchesThePhraseAnywhere() {
        assertTrue(MoonshineWakeDetector.matches("Hey Claude.", names))
        assertTrue(MoonshineWakeDetector.matches("Hey, Claude, what's the weather tomorrow?", names))
        assertTrue(MoonshineWakeDetector.matches("okay hi claude", names))
    }

    @Test
    fun ignoresOtherSpeech() {
        assertFalse(MoonshineWakeDetector.matches("Claude said hey", names))
        assertFalse(MoonshineWakeDetector.matches("Hey Chloe, it looks cloudy", names))
        assertFalse(MoonshineWakeDetector.matches("hey claudia", names))
        assertFalse(MoonshineWakeDetector.matches("", names))
    }

    @Test
    fun lowOnlyCountsThePhraseFirst() {
        assertTrue(MoonshineWakeDetector.matches("Hey Claude, open the map", names, atStart = true))
        assertFalse(MoonshineWakeDetector.matches("I told him hey Claude", names, atStart = true))
    }

    @Test
    fun acceptsExtraNames() {
        assertTrue(MoonshineWakeDetector.matches("Hey Cloud!", setOf("claude", "cloud")))
    }
}
