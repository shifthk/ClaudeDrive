package dev.claudedrive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DismissalTest {
    @Test
    fun signOffsEndTheConversation() {
        listOf("Thanks", "thank you", "No.", "Nope", "That's all", "no that's all thanks", "That’s it, thanks Claude",
            "Okay", "I'm good", "all good", "bye", "nothing else", "cheers mate").forEach {
            assertTrue(it, OverlayService.isDismissal(it))
        }
    }

    @Test
    fun realQuestionsGoToClaude() {
        listOf("No, what about tomorrow?", "Thanks, and how far is it?", "is it open", "what's the weather",
            "okay navigate there", "stop at a charger on the way", "").forEach {
            assertFalse(it, OverlayService.isDismissal(it))
        }
    }
}
