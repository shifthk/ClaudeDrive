package dev.claudedrive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicSilenceTest {
    @Test
    fun onlyExactZerosCountAsNoSound() {
        val buf = ShortArray(1600)
        assertFalse(WakeWord.hasSound(buf, buf.size))
        buf[1599] = 1
        assertTrue(WakeWord.hasSound(buf, buf.size))
        // Only the samples that were read count.
        assertFalse(WakeWord.hasSound(buf, 1000))
        assertFalse(WakeWord.hasSound(buf, 0))
    }
}
