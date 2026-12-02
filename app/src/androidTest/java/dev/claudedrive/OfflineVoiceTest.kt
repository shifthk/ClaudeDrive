package dev.claudedrive

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Downloads the offline voice on a real device and checks that it produces audio. */
@RunWith(AndroidJUnit4::class)
class OfflineVoiceTest {
    @Test
    fun downloadsAndSpeaks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val tts = try {
            OfflineVoice.load(context) { Log.i(TAG, "progress $it") }
        } catch (e: Throwable) {
            Log.e(TAG, "load failed", e)
            throw e
        }
        val result = tts.synthesize("This is Claude Drive. If you can hear me, the voice is working.")
        val samples = result.samples?.size ?: 0
        Log.i(TAG, "synthesized $samples samples at ${result.sampleRateHz} Hz")
        assertTrue("no audio produced", samples > result.sampleRateHz)
    }

    /** An American man, a British woman and an Australian man (from this app's own release, not Moonshine's). */
    @Test
    fun otherVoicesLoadAndSpeak() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (id in listOf("en_US-ryan-medium", "en_GB-cori-medium", "en_AU-banjo-medium")) {
            val voice = OfflineVoice.VOICES.first { it.id == id }
            val result = OfflineVoice.load(context, voice).synthesize("Turn left in two hundred metres.")
            val samples = result.samples?.size ?: 0
            Log.i(TAG, "$id: $samples samples at ${result.sampleRateHz} Hz")
            assertTrue("$id produced no audio", samples > result.sampleRateHz / 2)
        }
    }

    private companion object {
        const val TAG = "OfflineVoiceTest"
    }
}
