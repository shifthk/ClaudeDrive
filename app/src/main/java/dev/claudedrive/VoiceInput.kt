package dev.claudedrive

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

/**
 * Turns speech into text using the car's recognition services or the app's built-in one.
 * The system default may be a service that refuses other apps (such as Home Assistant's),
 * so unless the driver picked one, each is tried until one starts. Use from the main thread only.
 */
class VoiceInput(
    private val context: Context,
    private val prefs: Prefs,
    private val callbacks: Callbacks,
) {

    interface Callbacks {
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onLevel(rmsDb: Float)
        /** The driver stopped listening or stayed silent; not an error. */
        fun onNothingHeard()
        /** [detail] is diagnostic text for the screen, not for speaking. */
        fun onError(message: String, detail: String? = null)
    }

    data class Service(val component: ComponentName, val label: String) {
        override fun toString() = "$label (${component.packageName})"
    }

    private sealed class Engine {
        /** A system recognition service; a null component means the system default. */
        data class System(val component: ComponentName?) : Engine()
        object Moonshine : Engine()
        object Vosk : Engine()
    }

    private var recognizer: SpeechRecognizer? = null
    /** Our own recording of the chosen microphone, handed to a system service. */
    private var feeder: MicFeeder? = null
    private val moonshine = OfflineRecognizer.moonshine(context)
    private val vosk = OfflineRecognizer.vosk(context)
    private val main = Handler(Looper.getMainLooper())
    private var plan: List<Engine> = emptyList()
    private var attempt = 0

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context) ||
        MoonshineModel.isReady(context) || VoskModel.isReady(context)

    fun start() {
        stop()
        plan = attemptPlan()
        attempt = 0
        startInternal()
    }

    private fun startInternal() {
        when (val engine = plan[attempt]) {
            Engine.Moonshine -> moonshine.start(offlineListener)
            Engine.Vosk -> vosk.start(offlineListener)
            is Engine.System -> {
                val r = SpeechRecognizer.createSpeechRecognizer(context, engine.component)
                r.setRecognitionListener(systemListener)
                recognizer = r
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                feedMicrophone(engine, intent)
                r.startListening(intent)
            }
        }
    }

    /**
     * When the driver chose a microphone, input type or boost, records it ourselves and hands the
     * sound to the service. Needs Android 13; a service that ignores it uses its own microphone.
     */
    private fun feedMicrophone(engine: Engine.System, intent: Intent) {
        val config = Microphone.Config.from(prefs)
        val service = engine.component?.flattenToString() ?: "default"
        if (Build.VERSION.SDK_INT < 33 || !config.isCustom || service in prefs.micPipeUnsupported) return
        val f = MicFeeder.open(context, config, OfflineRecognizer.RATE) ?: return
        feeder = f
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, f.readEnd)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, OfflineRecognizer.RATE)
        main.postAtTime({
            if (feeder !== f || f.bytesWritten >= f.bytesFor(PIPE_CHECK_S - 1.0)) return@postAtTime
            // It isn't reading what we record: let it have the microphone, now and from now on.
            Log.w(TAG, "$service ignores recorded sound; it will use its own microphone")
            prefs.micPipeUnsupported = prefs.micPipeUnsupported + service
            f.finish()
            feeder = null
        }, RETRY_TOKEN, SystemClock.uptimeMillis() + (PIPE_CHECK_S * 1000).toLong())
    }

    /** The engines to try in order. A single system choice gets one retry. */
    private fun attemptPlan(): List<Engine> {
        when (val choice = prefs.speechService) {
            MOONSHINE -> return listOf(Engine.Moonshine)
            VOSK -> return listOf(Engine.Vosk)
            else -> choice?.let(ComponentName::unflattenFromString)?.let {
                return listOf(Engine.System(it), Engine.System(it))
            }
        }
        val offline = listOfNotNull(
            Engine.Moonshine.takeIf { MoonshineModel.isReady(context) },
            Engine.Vosk.takeIf { VoskModel.isReady(context) },
        )
        // With nothing usable, still try Moonshine so the driver is told to download it.
        val all = (installedServices(context).map { Engine.System(it.component) } + offline)
            .ifEmpty { listOf(Engine.Moonshine) }
        val lastGood = prefs.lastWorkingSpeechService
        val ordered = all.sortedBy { if (key(it) == lastGood) -1 else rank(it) }
        val only = ordered.singleOrNull()
        return if (only is Engine.System) listOf(only, only) else ordered
    }

    /** Stops listening and delivers whatever was heard so far as the final result. */
    fun finishNow() {
        recognizer?.stopListening()
        moonshine.finish()
        vosk.finish()
    }

    fun stop() {
        main.removeCallbacksAndMessages(RETRY_TOKEN)
        destroyRecognizer()
        moonshine.stop()
        vosk.stop()
    }

    private fun destroyRecognizer() {
        recognizer?.let {
            it.cancel()
            it.destroy()
        }
        recognizer = null
        feeder?.finish()
        feeder = null
    }

    private fun markWorking() {
        plan.getOrNull(attempt)?.let(::key)?.let { prefs.lastWorkingSpeechService = it }
    }

    private fun deliverFinal(text: String?) {
        stop()
        if (text.isNullOrBlank()) callbacks.onNothingHeard() else callbacks.onFinal(text)
    }

    private fun handleError(error: Int) {
        val engine = plan.getOrNull(attempt)
        Log.w(TAG, "Speech error $error (${errorName(error)}) from ${engine?.let(::describe)}")
        destroyRecognizer()
        moonshine.stop()
        vosk.stop()

        if (error in RETRYABLE_ERRORS && attempt + 1 < plan.size) {
            attempt++
            main.postAtTime({ startInternal() }, RETRY_TOKEN, SystemClock.uptimeMillis() + RETRY_DELAY_MS)
            return
        }

        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            callbacks.onNothingHeard()
            return
        }

        val tried = plan.take(attempt + 1).distinct().joinToString("\n") { "• ${describe(it)}" }
        val detail = "Error $error (${errorName(error)}) · language ${Locale.getDefault().toLanguageTag()}\n" +
            "Tried:\n$tried"
        callbacks.onError(
            detail = detail,
            message = when (error) {
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs a data connection."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    "Microphone access is off. Allow it in the Claude Drive app."
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The microphone is busy. Try again."
                SpeechRecognizer.ERROR_AUDIO -> "The microphone isn't working right now."
                OfflineRecognizer.ERROR_MODEL_MISSING ->
                    "Offline speech isn't downloaded yet. Download it in the Claude Drive app."
                SpeechRecognizer.ERROR_CLIENT ->
                    if (MoonshineModel.isReady(context) || VoskModel.isReady(context)) {
                        "No speech service would start. Pick a different one in the Claude Drive app."
                    } else {
                        "No speech service would start. Download offline speech in the Claude Drive app."
                    }
                SpeechRecognizer.ERROR_SERVER ->
                    "The speech server couldn't be reached. Check your data connection."
                else -> "Speech error $error (${errorName(error)}). Try again."
            }
        )
    }

    private fun describe(engine: Engine): String = when (engine) {
        Engine.Moonshine -> "Moonshine (offline)"
        Engine.Vosk -> "Vosk (offline)"
        is Engine.System -> engine.component?.let { c ->
            installedServices(context).firstOrNull { it.component == c }?.toString() ?: c.packageName
        } ?: "system default (${defaultService(context)})"
    }

    private val offlineListener = object : OfflineRecognizer.Listener {
        override fun onReady() = markWorking()
        override fun onPartial(text: String) = callbacks.onPartial(text)
        override fun onLevel(rmsDb: Float) = callbacks.onLevel(rmsDb)
        override fun onFinal(text: String) = deliverFinal(text)
        override fun onError(code: Int) = handleError(code)
    }

    private val systemListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = markWorking()
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) = callbacks.onLevel(rmsdB)
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            firstResult(partialResults)?.let { callbacks.onPartial(it) }
        }

        override fun onResults(results: Bundle?) = deliverFinal(firstResult(results))
        override fun onError(error: Int) = handleError(error)
    }

    private fun firstResult(b: Bundle?): String? =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()

    companion object {
        /** Stored in [Prefs.speechService] when the driver picks an offline engine. */
        const val MOONSHINE = "moonshine"
        const val VOSK = "builtin"
        private const val TAG = "VoiceInput"
        private const val RETRY_DELAY_MS = 500L
        /** After this long, a service that reads our recording has taken nearly all of it. */
        private const val PIPE_CHECK_S = 4.0
        private val RETRY_TOKEN = Any()
        private val RETRYABLE_ERRORS = setOf(
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            OfflineRecognizer.ERROR_MODEL_MISSING,
        )

        private fun key(engine: Engine): String? = when (engine) {
            Engine.Moonshine -> MOONSHINE
            Engine.Vosk -> VOSK
            is Engine.System -> engine.component?.flattenToString()
        }

        /** Google's recognizers first, then other system ones, Home Assistant's, Moonshine, Vosk. */
        private fun rank(engine: Engine): Int = when (engine) {
            Engine.Moonshine -> 3
            Engine.Vosk -> 4
            is Engine.System -> {
                val pkg = engine.component?.packageName.orEmpty()
                when {
                    pkg.startsWith("com.google.") -> 0
                    "homeassistant" in pkg -> 2
                    else -> 1
                }
            }
        }

        /** The recognizer the system picks for apps, as set in the car's settings. */
        fun defaultService(context: Context): String =
            Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
                ?.takeIf { it.isNotBlank() } ?: "none set"

        fun installedServices(context: Context): List<Service> {
            val pm = context.packageManager
            return pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0).map {
                Service(
                    ComponentName(it.serviceInfo.packageName, it.serviceInfo.name),
                    it.loadLabel(pm).toString(),
                )
            }
        }

        private fun errorName(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
            SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
            SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
            SpeechRecognizer.ERROR_SERVER -> "SERVER"
            SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
            SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "RECOGNIZER_BUSY"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "INSUFFICIENT_PERMISSIONS"
            OfflineRecognizer.ERROR_MODEL_MISSING -> "MODEL_MISSING"
            else -> "UNKNOWN_$code"
        }
    }
}
