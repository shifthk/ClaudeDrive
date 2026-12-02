package dev.claudedrive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Mono audio from a voice, -1 to 1. */
class Pcm(val samples: FloatArray, val rate: Int)

/**
 * Speaks sentences one after another with [synthesize], which runs on a thread of its own so the
 * next sentence is made while the current one plays. When it gives no audio, [onFailed] gets the
 * sentence (on that thread) to speak some other way. [onUtteranceEnd] is called once per [enqueue],
 * unless [stop] cancelled it.
 */
class VoicePlayer(
    private val context: Context,
    private val synthesize: (String) -> Pcm?,
    private val onFailed: (String) -> Unit = {},
    private val onUtteranceEnd: () -> Unit,
) {
    private val maker = Executors.newSingleThreadExecutor { Thread(it, "voice-synth") }
    private val player = Executors.newSingleThreadExecutor { Thread(it, "voice-play") }

    @Volatile
    private var generation = 0

    @Volatile
    private var track: AudioTrack? = null

    fun enqueue(text: String) {
        val gen = generation
        val audio = maker.submit(Callable {
            if (gen != generation) return@Callable null
            try {
                synthesize(text)
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't make speech", e)
                null
            }
        })
        player.execute {
            try {
                val pcm = if (gen == generation) runCatching { audio.get() }.getOrNull() else null
                when {
                    gen != generation -> {}
                    pcm == null -> onFailed(text)
                    else -> play(pcm, gen)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't speak", e)
            } finally {
                if (gen == generation) onUtteranceEnd()
            }
        }
    }

    fun stop() {
        generation++
        track?.let { runCatching { it.pause(); it.flush() } }
    }

    fun shutdown() {
        stop()
        maker.shutdownNow()
        player.shutdownNow()
        track?.release()
    }

    private fun play(pcm: Pcm, gen: Int) {
        val samples = pcm.samples
        if (samples.isEmpty()) return
        val t = trackFor(pcm.rate)
        val speed = Prefs(context).voiceSpeed.coerceIn(0.5f, 2f)
        t.flush()
        // Changes the speed and keeps the pitch.
        runCatching { if (t.playbackParams.speed != speed) t.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f) }
        t.play()
        val start = t.playbackHeadPosition
        var offset = 0
        while (offset < samples.size && gen == generation) {
            val n = t.write(samples, offset, minOf(4096, samples.size - offset), AudioTrack.WRITE_BLOCKING)
            if (n <= 0) break
            offset += n
        }
        // write() returns once audio is buffered; wait until it has actually played.
        val deadline = SystemClock.elapsedRealtime() + (samples.size * 1000L / pcm.rate / speed).toLong() + 1000
        while (gen == generation && t.playbackHeadPosition - start < offset && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(20)
        }
    }

    private fun trackFor(rate: Int): AudioTrack {
        track?.takeIf { it.sampleRate == rate }?.let { return it }
        track?.release()
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, rate * 4 / 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { track = it }
    }

    private companion object {
        const val TAG = "VoicePlayer"
    }
}
