package dev.claudedrive

import ai.moonshine.voice.TextToSpeech
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Downloads and loads Moonshine's offline Kokoro voice, for cars without a usable speech engine. */
object OfflineVoice {

    const val DESCRIPTION = "about 45 MB"
    private const val TAG = "OfflineVoice"
    private const val LANGUAGE = "en_us"
    // A Piper voice: Moonshine 0.1.6 can't run its Kokoro voices on Android (an unsupported ONNX operator).
    private const val VOICE = "piper_en_US-lessac-medium"
    private const val READY_MARKER = "offline-voice.ready"

    @Volatile
    private var current: ModelState? = null
    private var tts: TextToSpeech? = null

    fun state(context: Context): ModelState =
        current ?: if (isReady(context)) ModelState.Ready else ModelState.NotDownloaded

    fun isReady(context: Context) = current?.isBusy != true && marker(context).exists()

    private fun marker(context: Context) = File(context.applicationContext.filesDir, READY_MARKER)

    /** Downloads the voice (by loading it once) in the background unless that is running or done. */
    @Synchronized
    fun download(context: Context) {
        val app = context.applicationContext
        if (current?.isBusy == true || isReady(app)) return
        current = ModelState.Downloading(0)
        Thread({
            current = try {
                // v1.3 downloaded a Kokoro voice that can't run; free that space (about 84 MB).
                File(app.noBackupFilesDir, "moonshine-models/tts-en_us/kokoro").deleteRecursively()
                load(app) { fraction -> current = ModelState.Downloading((fraction * 100).toInt().coerceIn(0, 99)) }
                marker(app).createNewFile()
                ModelState.Ready
            } catch (e: Exception) {
                Log.w(TAG, "Voice download failed", e)
                ModelState.Failed(if (e is IOException) "download failed, check the data connection" else "couldn't load the voice: ${e.message}")
            }
        }, "offline-voice-download").start()
    }

    /** Loads the voice, downloading it first if needed. Slow, so call off the main thread. */
    @Synchronized
    fun load(context: Context, onProgress: (Float) -> Unit = {}): TextToSpeech {
        tts?.let { return it }
        return TextToSpeech(context.applicationContext)
            .language(LANGUAGE)
            .voice(VOICE)
            .onProgress { fraction, _ -> onProgress(fraction) }
            .apply { load() }
            .onProgress { _, _ -> }
            .also { tts = it }
    }
}

/**
 * Speaks sentences with [OfflineVoice] one after another on a background thread.
 * [onUtteranceEnd] is called (on that thread) once per [enqueue], unless [stop] cancelled it.
 */
class OfflineVoicePlayer(private val context: Context, private val onUtteranceEnd: () -> Unit) {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "offline-voice") }

    @Volatile
    private var generation = 0

    @Volatile
    private var track: AudioTrack? = null

    fun enqueue(text: String) {
        val gen = generation
        worker.execute {
            try {
                if (gen == generation) play(text, gen)
            } catch (e: Exception) {
                Log.w("OfflineVoice", "Couldn't speak", e)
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
        worker.shutdownNow()
        track?.release()
    }

    private fun play(text: String, gen: Int) {
        val result = OfflineVoice.load(context).synthesize(text)
        val samples = result.samples ?: return
        if (gen != generation || samples.isEmpty()) return
        val t = trackFor(result.sampleRateHz)
        t.flush()
        t.play()
        val start = t.playbackHeadPosition
        var offset = 0
        while (offset < samples.size && gen == generation) {
            val n = t.write(samples, offset, minOf(4096, samples.size - offset), AudioTrack.WRITE_BLOCKING)
            if (n <= 0) break
            offset += n
        }
        // write() returns once audio is buffered; wait until it has actually played.
        val deadline = SystemClock.elapsedRealtime() + samples.size * 1000L / result.sampleRateHz + 1000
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
}
