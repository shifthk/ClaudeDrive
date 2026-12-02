package dev.claudedrive

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Speaks streamed text sentence by sentence, so the first sentence plays while the rest is
 * still arriving. Uses the car's speech engine, or the downloaded offline voice when the driver
 * picked it or (in automatic mode) the car's engine can't speak English or fails, or Google's
 * online voice when the driver picked it and gave a key. When Google fails, the offline voice
 * (if downloaded) or the car's voice speaks instead.
 * [onIdle] fires on the main thread once [finish] was called and all queued speech has played.
 */
class Speaker(
    context: Context,
    private val prefs: Prefs,
    private val onIdle: () -> Unit,
) : TextToSpeech.OnInitListener {

    private enum class SystemState { STARTING, READY, UNUSABLE }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    /** The engine [tts] was created with; null is the car's default. */
    private var enginePackage: String? = prefs.carVoiceEngine
    private var ttsGeneration = 0
    private var tts = newTts()
    private var appliedVoice: String? = null

    /** A callback from an engine that has since been replaced is ignored. */
    private fun newTts(): TextToSpeech {
        val gen = ++ttsGeneration
        return TextToSpeech(app, { status -> if (gen == ttsGeneration) onInit(status) }, enginePackage)
    }
    private val offline = VoicePlayer(app, { OfflineVoice.synthesize(app, it) }) { utteranceEnded() }
    private val google = VoicePlayer(app, ::googleOrBackup, ::speakWithCar) { utteranceEnded() }
    private val buffer = StringBuilder()
    private val queuedBeforeReady = mutableListOf<String>()
    private val pending = AtomicInteger(0)
    private var counter = 0

    @Volatile
    private var system = SystemState.STARTING

    @Volatile
    private var finished = true

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            main.post { systemFailed("not available (no working speech engine)") }
            return
        }
        val language = listOf(Locale.getDefault(), Locale.US).firstOrNull {
            tts.setLanguage(it) >= TextToSpeech.LANG_AVAILABLE
        }
        if (language == null) {
            main.post { systemFailed("${engineName()} can't speak English") }
            return
        }
        applyVoice()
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

            override fun onError(utteranceId: String?, errorCode: Int) {
                Log.w(TAG, "Car's voice failed with error $errorCode")
                main.post {
                    prefs.voiceStatus = "${engineName()}: failed while speaking (error $errorCode)"
                    // In automatic mode, switch to the offline voice for the rest.
                    if (prefs.voiceEngine == Prefs.VOICE_AUTO && OfflineVoice.isReady(app)) system = SystemState.UNUSABLE
                }
                utteranceEnded()
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {}
        })
        main.post {
            system = SystemState.READY
            prefs.voiceStatus = "${engineName()}: ready (${language.toLanguageTag()})"
            flushQueued()
        }
    }

    private fun systemFailed(reason: String) {
        Log.w(TAG, "Car's voice $reason")
        system = SystemState.UNUSABLE
        prefs.voiceStatus = reason
        flushQueued()
    }

    private fun flushQueued() {
        val queued = queuedBeforeReady.toList()
        queuedBeforeReady.clear()
        queued.forEach { speak(it) }
        checkIdle()
    }

    private fun engineName(): String {
        val pkg = tts.defaultEngine ?: return "Car's voice"
        return tts.engines.firstOrNull { it.name == pkg }?.label ?: pkg
    }

    /** Starts a new spoken reply. Call on the main thread. */
    fun begin() {
        finished = false
        if (prefs.carVoiceEngine != enginePackage) {
            // A different speech engine was chosen in settings: start it.
            tts.shutdown()
            enginePackage = prefs.carVoiceEngine
            system = SystemState.STARTING
            appliedVoice = null
            tts = newTts()
        } else if (system == SystemState.READY) {
            applyVoice()
        }
    }

    /** The voice and speed chosen in settings. */
    private fun applyVoice() {
        val name = prefs.carVoiceName
        if (name != appliedVoice) {
            val voice = if (name == null) tts.defaultVoice
            else runCatching { tts.voices }.getOrNull()?.firstOrNull { it.name == name }
            if (voice != null) tts.voice = voice
            else Log.w(TAG, "Voice $name isn't available in ${engineName()}")
            appliedVoice = name
        }
        tts.setSpeechRate(prefs.voiceSpeed)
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
        if (system == SystemState.READY) tts.stop()
        offline.stop()
        google.stop()
    }

    fun shutdown() {
        stop()
        tts.shutdown()
        offline.shutdown()
        google.shutdown()
    }

    private fun useOffline(): Boolean = OfflineVoice.isReady(app) && when (prefs.voiceEngine) {
        Prefs.VOICE_OFFLINE -> true
        Prefs.VOICE_CAR -> false
        else -> system == SystemState.UNUSABLE
    }

    private fun useGoogle(): Boolean = prefs.voiceEngine == Prefs.VOICE_GOOGLE && prefs.googleTtsKey != null

    /** Runs on the Google player's thread: Google's audio, else the offline voice's, else null for the car's voice. */
    private fun googleOrBackup(text: String): Pcm? =
        GoogleVoice.speak(app, text)
            ?: if (OfflineVoice.isReady(app)) OfflineVoice.synthesize(app, text) else null

    /** Speaks a sentence with the car's engine from another thread; counted until the engine finishes it. */
    private fun speakWithCar(text: String) {
        pending.incrementAndGet()
        main.post {
            val result = if (system == SystemState.READY) tts.speak(text, TextToSpeech.QUEUE_ADD, Bundle(), "u${counter++}")
            else TextToSpeech.ERROR
            if (result != TextToSpeech.SUCCESS) utteranceEnded()
        }
    }

    private fun speak(raw: String) {
        val text = clean(raw)
        if (text.isBlank()) return
        when {
            useGoogle() -> {
                pending.incrementAndGet()
                google.enqueue(text)
            }
            useOffline() -> {
                pending.incrementAndGet()
                offline.enqueue(text)
            }
            system == SystemState.STARTING -> queuedBeforeReady += text
            system == SystemState.READY -> {
                pending.incrementAndGet()
                val result = tts.speak(text, TextToSpeech.QUEUE_ADD, Bundle(), "u${counter++}")
                if (result != TextToSpeech.SUCCESS) pending.decrementAndGet()
            }
            // No usable voice: the answer stays on screen only, and the turn still ends.
        }
    }

    private fun utteranceEnded() {
        if (pending.decrementAndGet() < 0) pending.set(0)
        main.post { checkIdle() }
    }

    private fun checkIdle() {
        if (finished && pending.get() == 0 && queuedBeforeReady.isEmpty()) onIdle()
    }

    companion object {
        private const val TAG = "Speaker"
        private val SENTENCE_END = Regex("""[.!?…](?=\s)|\n""")
        private val LINK = Regex("""\[([^\]]+)]\([^)]*\)""")
        private val MARKUP = Regex("""[*_#`>|]+""")

        fun lastSentenceEnd(s: CharSequence): Int =
            SENTENCE_END.findAll(s).lastOrNull()?.range?.last?.plus(1) ?: 0

        fun clean(s: String): String =
            s.replace(LINK, "$1").replace(MARKUP, " ").replace(Regex("""\s+"""), " ").trim()
    }
}
