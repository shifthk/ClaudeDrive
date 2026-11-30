package dev.claudedrive

import ai.moonshine.voice.Transcriber
import ai.moonshine.voice.TranscriptEvent
import ai.moonshine.voice.TranscriptEventListener
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import org.json.JSONObject
import org.vosk.Recognizer
import java.util.function.Consumer
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Records the microphone itself and feeds an on-device speech model ([Decoder]).
 * Handles levels, the no-speech timeout and finishing early. Call from the main thread.
 */
class OfflineRecognizer(
    private val context: Context,
    private val isModelReady: (Context) -> Boolean,
    private val openDecoder: (Context) -> Decoder,
) {

    /** Called on the main thread. Error codes are SpeechRecognizer's, plus [ERROR_MODEL_MISSING]. */
    interface Listener {
        fun onReady()
        fun onPartial(text: String)
        fun onLevel(rmsDb: Float)
        fun onFinal(text: String)
        fun onError(code: Int)
    }

    /** One utterance's worth of decoding. Used from a single background thread. */
    interface Decoder {
        /** Feeds 16 kHz mono audio; returns the text once the model decides the utterance is over. */
        fun accept(samples: ShortArray, count: Int, onPartial: (String) -> Unit): String?
        /** Ends the utterance now and returns what was heard. */
        fun finish(): String
        fun close()
    }

    private var session: Session? = null

    fun start(listener: Listener) {
        stop()
        session = Session(listener).also { it.start() }
    }

    /** Stops listening and delivers what was heard so far. */
    fun finish() {
        session?.finishRequested = true
    }

    fun stop() {
        val old = session ?: return
        session = null
        old.cancelled = true
        // Let it release the microphone before anything else opens it.
        old.join(500)
    }

    private inner class Session(private val listener: Listener) : Thread("offline-speech") {
        @Volatile var finishRequested = false
        @Volatile var cancelled = false
        private val main = Handler(Looper.getMainLooper())

        private fun post(block: Listener.() -> Unit) {
            main.post { if (!cancelled) listener.block() }
        }

        override fun run() {
            if (!isModelReady(context)) return post { onError(ERROR_MODEL_MISSING) }
            val decoder = try {
                openDecoder(context)
            } catch (e: Throwable) {
                Log.w(TAG, "Couldn't load speech model", e)
                return post { onError(SpeechRecognizer.ERROR_CLIENT) }
            }
            try {
                record(decoder)
            } finally {
                decoder.close()
            }
        }

        private fun record(decoder: Decoder) {
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return post { onError(SpeechRecognizer.ERROR_AUDIO) }
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, RATE),
                )
            } catch (e: SecurityException) {
                return post { onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) }
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return post { onError(SpeechRecognizer.ERROR_AUDIO) }
            }
            try {
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    return post { onError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY) }
                }
                post { onReady() }
                listen(record, decoder)
            } catch (e: Throwable) {
                Log.w(TAG, "Offline recognition failed", e)
                post { onError(SpeechRecognizer.ERROR_CLIENT) }
            } finally {
                runCatching { record.stop() }
                record.release()
            }
        }

        private fun listen(record: AudioRecord, decoder: Decoder) {
            val buf = ShortArray(RATE / 10) // 100 ms
            val started = SystemClock.elapsedRealtime()
            var heardSpeech = false
            var lastPartial = ""
            val onPartial = { partial: String ->
                if (partial.isNotEmpty() && partial != lastPartial) {
                    heardSpeech = true
                    lastPartial = partial
                    post { onPartial(partial) }
                }
            }
            while (!cancelled) {
                val n = record.read(buf, 0, buf.size)
                if (n < 0) return post { onError(SpeechRecognizer.ERROR_AUDIO) }
                if (n == 0) continue
                val level = levelOf(buf, n)
                post { onLevel(level) }

                if (finishRequested) return deliver(decoder.finish())
                val done = decoder.accept(buf, n, onPartial)
                if (!done.isNullOrBlank()) return post { onFinal(done.trim()) }

                val elapsed = SystemClock.elapsedRealtime() - started
                if (!heardSpeech && elapsed > NO_SPEECH_MS) return post { onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }
                if (elapsed > MAX_LISTEN_MS) return deliver(decoder.finish())
            }
        }

        private fun deliver(text: String) {
            val t = text.trim()
            post { if (t.isEmpty()) onError(SpeechRecognizer.ERROR_NO_MATCH) else onFinal(t) }
        }
    }

    companion object {
        const val ERROR_MODEL_MISSING = 100
        const val RATE = 16_000
        private const val TAG = "OfflineRecognizer"
        private const val NO_SPEECH_MS = 8_000L
        private const val MAX_LISTEN_MS = 30_000L

        fun vosk(context: Context) = OfflineRecognizer(context, VoskModel::isReady) { VoskDecoder(Recognizer(VoskModel.load(it), RATE.toFloat())) }

        fun moonshine(context: Context) = OfflineRecognizer(context, MoonshineModel::isReady) { MoonshineDecoder(MoonshineModel.load(it)) }

        /** Maps loudness onto SpeechRecognizer's usual -2..10 dB onRmsChanged scale. */
        private fun levelOf(buf: ShortArray, n: Int): Float {
            var sum = 0.0
            for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
            val rms = sqrt(sum / n).coerceAtLeast(1.0)
            val dbfs = 20 * log10(rms / Short.MAX_VALUE)
            return ((dbfs + 60) / 50 * 12 - 2).toFloat().coerceIn(-2f, 10f)
        }
    }
}

private class VoskDecoder(private val rec: Recognizer) : OfflineRecognizer.Decoder {
    override fun accept(samples: ShortArray, count: Int, onPartial: (String) -> Unit): String? {
        // Vosk reports a finished utterance after a pause; empty ones are just silence.
        if (rec.acceptWaveForm(samples, count)) return textOf(rec.result, "text").ifEmpty { null }
        onPartial(textOf(rec.partialResult, "partial"))
        return null
    }

    override fun finish() = textOf(rec.finalResult, "text")

    override fun close() = rec.close()

    private fun textOf(json: String, key: String): String =
        runCatching { JSONObject(json).optString(key) }.getOrDefault("").trim()
}

/** Moonshine's streaming model ends a line itself when the speaker pauses. */
private class MoonshineDecoder(private val transcriber: Transcriber) : OfflineRecognizer.Decoder {
    @Volatile private var latest = ""
    @Volatile private var completed: String? = null
    @Volatile private var error: Throwable? = null
    private var stopped = false
    private val floats = FloatArray(OfflineRecognizer.RATE)

    private val visitor = object : TranscriptEventListener() {
        override fun onLineTextChanged(event: TranscriptEvent.LineTextChanged) {
            latest = event.line.text.orEmpty().trim()
        }

        override fun onLineCompleted(event: TranscriptEvent.LineCompleted) {
            val text = event.line.text.orEmpty().trim()
            if (text.isNotEmpty()) completed = listOfNotNull(completed, text).joinToString(" ")
        }

        override fun onError(event: TranscriptEvent.Error) {
            error = event.cause
        }
    }
    private val listener = Consumer<TranscriptEvent> { it.accept(visitor) }

    init {
        transcriber.addListener(listener)
        transcriber.start()
    }

    override fun accept(samples: ShortArray, count: Int, onPartial: (String) -> Unit): String? {
        for (i in 0 until count) floats[i] = samples[i] / 32768f
        transcriber.addAudio(if (count == floats.size) floats else floats.copyOf(count), OfflineRecognizer.RATE)
        error?.let { throw it }
        onPartial(latest)
        return completed
    }

    override fun finish(): String {
        stopTranscriber()
        return completed ?: latest
    }

    override fun close() {
        stopTranscriber()
        transcriber.removeListener(listener)
    }

    private fun stopTranscriber() {
        if (stopped) return
        stopped = true
        runCatching { transcriber.stop() }
    }
}
