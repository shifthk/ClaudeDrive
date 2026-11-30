package dev.claudedrive

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

/** Wraps the car's speech recognition service. Use from the main thread only. */
class VoiceInput(private val context: Context, private val callbacks: Callbacks) {

    interface Callbacks {
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onLevel(rmsDb: Float)
        /** [detail] is diagnostic text for the screen, not for speaking. */
        fun onError(message: String, detail: String? = null)
    }

    private var recognizer: SpeechRecognizer? = null
    private val main = Handler(Looper.getMainLooper())
    private var retryCount = 0

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun start() {
        stop()
        retryCount = 0
        startInternal()
    }

    private fun startInternal() {
        val r = SpeechRecognizer.createSpeechRecognizer(context)
        r.setRecognitionListener(listener)
        recognizer = r
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        r.startListening(intent)
    }

    /** Stops listening and delivers whatever was heard so far as the final result. */
    fun finishNow() {
        recognizer?.stopListening()
    }

    fun stop() {
        main.removeCallbacksAndMessages(RETRY_TOKEN)
        recognizer?.let {
            it.cancel()
            it.destroy()
        }
        recognizer = null
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) = callbacks.onLevel(rmsdB)
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            firstResult(partialResults)?.let { callbacks.onPartial(it) }
        }

        override fun onResults(results: Bundle?) {
            val text = firstResult(results)
            stop()
            if (text.isNullOrBlank()) callbacks.onError("I didn't catch that.")
            else callbacks.onFinal(text)
        }

        override fun onError(error: Int) {
            Log.w(TAG, "Speech error code: $error (${errorName(error)})")
            recognizer?.let {
                it.cancel()
                it.destroy()
            }
            recognizer = null

            if (error in RETRYABLE_ERRORS && retryCount < MAX_RETRIES) {
                retryCount++
                Log.d(TAG, "Retrying speech recognition (attempt $retryCount)")
                main.postAtTime({ startInternal() }, RETRY_TOKEN, android.os.SystemClock.uptimeMillis() + RETRY_DELAY_MS)
                return
            }

            val detail = "Error $error (${errorName(error)}) after ${retryCount + 1} " +
                (if (retryCount == 0) "try" else "tries") +
                " · language ${Locale.getDefault().toLanguageTag()}\n" +
                "Speech service: ${defaultService(context)}"
            callbacks.onError(
                detail = detail,
                message = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn't catch that."
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs a data connection."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "Microphone access is off. Allow it in the Claude Drive app."
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The microphone is busy. Try again."
                    SpeechRecognizer.ERROR_AUDIO -> "The microphone isn't working right now."
                    SpeechRecognizer.ERROR_CLIENT ->
                        "Speech service failed to start. Check that Google is updated in Settings > Apps."
                    SpeechRecognizer.ERROR_SERVER ->
                        "Google's speech server couldn't be reached. Check your data connection."
                    else -> "Speech error $error (${errorName(error)}). Try again."
                }
            )
        }
    }

    private fun firstResult(b: Bundle?): String? =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()

    companion object {
        private const val TAG = "VoiceInput"
        private const val MAX_RETRIES = 2
        private const val RETRY_DELAY_MS = 500L
        private val RETRY_TOKEN = Any()
        private val RETRYABLE_ERRORS = setOf(
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
        )

        /** The recognizer the system picks for apps, as set in the car's settings. */
        fun defaultService(context: Context): String =
            Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
                ?.takeIf { it.isNotBlank() } ?: "none set"

        /** Every installed speech recognition service, by package and label. */
        fun installedServices(context: Context): List<String> {
            val pm = context.packageManager
            return pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0).map {
                "${it.loadLabel(pm)} (${it.serviceInfo.packageName})"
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
            else -> "UNKNOWN_$code"
        }
    }
}
