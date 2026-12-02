package dev.claudedrive

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Listens for "Hey Claude" with an offline [WakeDetector] while the assistant is idle.
 *
 * Call [start] and [stop] from the main thread; [onWake] runs there once the microphone is free.
 */
class WakeWord(private val context: Context, private val onWake: () -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private var session: Session? = null

    /** Starts listening unless it already is. [openDetector] runs on the listening thread. */
    fun start(openDetector: () -> WakeDetector) {
        if (session != null) return
        session = Session(openDetector).also { it.start() }
    }

    /** Stops listening and waits for the microphone to be released. */
    fun stop() {
        val old = session ?: return
        session = null
        old.cancelled = true
        // Moonshine may be partway through a pass; speech recognition needs both the microphone and model.
        old.join(3000)
        if (status == LISTENING) status = PAUSED
    }

    private inner class Session(private val openDetector: () -> WakeDetector) : Thread("wake-word") {
        @Volatile var cancelled = false

        override fun run() {
            var woke = false
            val detector = try {
                openDetector()
            } catch (e: Throwable) {
                Log.w(TAG, "Couldn't load the speech model", e)
                status = "Couldn't load the offline speech model: ${e.message ?: e.javaClass.simpleName}"
                // Let the next start try again.
                main.post { if (session === this) session = null }
                return
            }
            try {
                while (!cancelled) {
                    if (listen(detector)) {
                        woke = true
                        break
                    }
                    // The microphone wouldn't open or stopped; another app may have it. Try again shortly.
                    val until = System.currentTimeMillis() + RETRY_MS
                    while (!cancelled && System.currentTimeMillis() < until) sleep(100)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Wake word failed", e)
                status = "Listening for “Hey Claude” stopped: ${e.message ?: e.javaClass.simpleName}"
                main.post { if (session === this) session = null }
            } finally {
                // Before waking: the detector may share its model with speech recognition.
                detector.close()
            }
            if (woke) main.post {
                if (session === this && !cancelled) {
                    session = null
                    onWake()
                }
            }
        }

        /** Returns true when the phrase was heard, false if the microphone failed or listening was stopped. */
        private fun listen(detector: WakeDetector): Boolean {
            val mic = try {
                MicRecorder.open(context, Microphone.Config.from(Prefs(context)), OfflineRecognizer.RATE)
            } catch (e: SecurityException) {
                null
            }
            if (mic == null) {
                status = "Couldn't open the microphone. Trying again."
                return false
            }
            try {
                if (!mic.start()) {
                    status = "The microphone is busy. Trying again."
                    return false
                }
                status = LISTENING
                val buf = ShortArray(OfflineRecognizer.RATE / 10)
                while (!cancelled) {
                    val n = mic.read(buf)
                    if (n < 0) {
                        status = "The microphone stopped working. Trying again."
                        return false
                    }
                    if (n > 0 && detector.accept(buf, n)) {
                        Log.i(TAG, "Heard the wake phrase")
                        return true
                    }
                }
                return false
            } finally {
                mic.release()
            }
        }
    }

    companion object {
        private const val TAG = "WakeWord"
        private const val RETRY_MS = 3000L
        const val LISTENING = "Listening for “Hey Claude”."
        const val PAUSED = "Paused while Claude Drive is listening, answering or testing the microphone."

        /** What the listener last reported, for the settings screen. */
        @Volatile
        var status: String = "Not started."
            private set
    }
}
