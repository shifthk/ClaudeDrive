package dev.claudedrive

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Speaks streamed text sentence by sentence, so the first sentence plays while the rest is
 * still arriving. [onIdle] fires on the main thread once [finish] was called and all queued
 * speech has played.
 */
class Speaker(context: Context, private val onIdle: () -> Unit) : TextToSpeech.OnInitListener {
    private val main = Handler(Looper.getMainLooper())
    private val tts = TextToSpeech(context.applicationContext, this)
    private val buffer = StringBuilder()
    private val queuedBeforeReady = mutableListOf<String>()
    private val pending = AtomicInteger(0)
    private var counter = 0

    @Volatile
    private var ready = false

    @Volatile
    private var finished = true

    @Volatile
    private var failed = false

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            // No usable speech engine: answers stay on screen only, and the turn still ends.
            main.post {
                failed = true
                queuedBeforeReady.clear()
                checkIdle()
            }
            return
        }
        tts.language = Locale.getDefault()
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = utteranceEnded()

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = utteranceEnded()
            override fun onError(utteranceId: String?, errorCode: Int) = utteranceEnded()
            override fun onStop(utteranceId: String?, interrupted: Boolean) {}
        })
        main.post {
            ready = true
            queuedBeforeReady.forEach { enqueue(it) }
            queuedBeforeReady.clear()
            checkIdle()
        }
    }

    /** Starts a new spoken reply. Call on the main thread. */
    fun begin() {
        finished = false
    }

    /** Appends streamed text; complete sentences are spoken right away. Call on the main thread. */
    fun feed(delta: String) {
        buffer.append(delta)
        val end = lastSentenceEnd(buffer)
        if (end > 0) {
            speak(buffer.substring(0, end))
            buffer.delete(0, end)
        }
    }

    fun say(text: String) = speak(text)

    /** Flushes what is left; [onIdle] follows when playback ends. Call on the main thread. */
    fun finish() {
        if (buffer.isNotBlank()) speak(buffer.toString())
        buffer.clear()
        finished = true
        checkIdle()
    }

    fun stop() {
        buffer.clear()
        queuedBeforeReady.clear()
        finished = true
        pending.set(0)
        if (ready) tts.stop()
    }

    fun shutdown() {
        stop()
        tts.shutdown()
    }

    private fun speak(raw: String) {
        val text = clean(raw)
        if (text.isBlank() || failed) return
        if (!ready) {
            queuedBeforeReady += text
            return
        }
        enqueue(text)
    }

    private fun enqueue(text: String) {
        pending.incrementAndGet()
        val result = tts.speak(text, TextToSpeech.QUEUE_ADD, Bundle(), "u${counter++}")
        if (result != TextToSpeech.SUCCESS) pending.decrementAndGet()
    }

    private fun utteranceEnded() {
        if (pending.decrementAndGet() < 0) pending.set(0)
        main.post { checkIdle() }
    }

    private fun checkIdle() {
        if (finished && pending.get() == 0 && (ready || queuedBeforeReady.isEmpty())) onIdle()
    }

    companion object {
        private val SENTENCE_END = Regex("""[.!?…](?=\s)|\n""")
        private val LINK = Regex("""\[([^\]]+)]\([^)]*\)""")
        private val MARKUP = Regex("""[*_#`>|]+""")

        fun lastSentenceEnd(s: CharSequence): Int =
            SENTENCE_END.findAll(s).lastOrNull()?.range?.last?.plus(1) ?: 0

        fun clean(s: String): String =
            s.replace(LINK, "$1").replace(MARKUP, " ").replace(Regex("""\s+"""), " ").trim()
    }
}
