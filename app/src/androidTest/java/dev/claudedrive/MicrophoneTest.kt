package dev.claudedrive

import android.Manifest
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MicrophoneTest {
    @get:Rule val mic: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO)
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val rate = OfflineRecognizer.RATE

    /** Records about [ms] and returns the loudest 100 ms level. */
    private fun level(config: Microphone.Config, ms: Int = 600): Float? {
        val rec = MicRecorder.open(context, config, rate) ?: return null
        try {
            if (!rec.start()) return null
            val buf = ShortArray(rate / 10)
            var loudest = -90f
            repeat(ms / 100) {
                val n = rec.read(buf)
                assertTrue("read returned $n", n >= 0)
                loudest = maxOf(loudest, Microphone.dbfs(buf, n))
            }
            return loudest
        } finally {
            rec.release()
        }
    }

    @Test
    fun opensEveryMicrophoneAndInputType() {
        val inputs = Microphone.inputs(context)
        Log.i(TAG, "Inputs: " + inputs.joinToString { it.label })
        for (input in inputs) for (source in Microphone.SOURCES) {
            val db = level(Microphone.Config(input.key, source.value, Microphone.BOOST_OFF))
            Log.i(TAG, "${input.label} / ${source.label}: ${db ?: "wouldn't open"}")
        }
        assertNotNull("the default microphone must open", level(Microphone.Config(null, Microphone.DEFAULT_SOURCE, 1f)))
    }

    @Test
    fun boostRaisesTheLevel() {
        val plain = level(Microphone.Config(null, Microphone.DEFAULT_SOURCE, 1f), 1000)!!
        val boosted = level(Microphone.Config(null, Microphone.DEFAULT_SOURCE, 16f), 1000)!!
        val auto = level(Microphone.Config(null, Microphone.DEFAULT_SOURCE, Microphone.BOOST_AUTO), 3000)!!
        Log.i(TAG, "Room: plain $plain dB, 16x $boosted dB, auto $auto dB")
        // 16x is +24 dB; the room's noise changes a little between recordings.
        assertTrue("16x ($boosted) should be well above plain ($plain)", boosted > plain + 12)
        assertTrue("auto ($auto) should be above plain ($plain)", auto > plain + 3)
    }

    @Test
    fun feederNeverBlocksWhenNothingReads() {
        val f = MicFeeder.open(context, Microphone.Config(null, Microphone.DEFAULT_SOURCE, 2f), rate)!!
        Thread.sleep(4000)
        val written = f.bytesWritten
        Log.i(TAG, "Unread pipe took $written bytes in 4 s")
        // A pipe holds about 2 s of sound; the rest must have been dropped, not blocked on.
        assertTrue("wrote $written", written in 1..f.bytesFor(3.0))
        f.finish()
        f.join(1000)
        assertTrue("feeder should stop promptly", !f.isAlive)
    }

    @Test
    fun feederKeepsUpWhenRead() {
        val f = MicFeeder.open(context, Microphone.Config(null, Microphone.DEFAULT_SOURCE, 2f), rate)!!
        val input = android.os.ParcelFileDescriptor.AutoCloseInputStream(f.readEnd)
        val buf = ByteArray(4096)
        var got = 0L
        val end = System.currentTimeMillis() + 4000
        while (System.currentTimeMillis() < end) got += maxOf(0, input.read(buf))
        Log.i(TAG, "Reader got $got bytes in 4 s")
        assertTrue("got $got", got >= f.bytesFor(3.5))
        f.finish()
        f.join(1000)
        assertTrue(!f.isAlive)
    }

    companion object {
        private const val TAG = "MicrophoneTest"
    }
}
