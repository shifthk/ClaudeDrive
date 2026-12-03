package dev.claudedrive

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Listens for "Hey Claude" with an offline [WakeDetector] while the assistant is idle.
 *
 * Call [start] and [stop] from the main thread; [onWake] runs there once the microphone is free.
 * [onSilenced] runs there when Android is handing the app silence instead of the microphone, which
 * the app can only fix by coming to the front for a moment.
 *
 * The microphone is reopened whenever it fails, freezes or sends nothing but silence, which is what
 * a car's microphone can do after the car has been asleep.
 */
class WakeWord(
    private val context: Context,
    private val onSilenced: () -> Unit = {},
    private val onWake: () -> Unit,
) {

    private val main = Handler(Looper.getMainLooper())
    private var session: Session? = null

    /** Reopens the microphone when a read hasn't come back for a while. */
    private val watchdog = object : Runnable {
        override fun run() {
            val s = session ?: return
            if (s.listening && SystemClock.elapsedRealtime() - s.lastReadAt > STALL_MS) {
                Log.w(TAG, "The microphone stopped sending sound; reopening it")
                status = "The microphone stopped sending sound. Reopening it."
                s.mic?.interrupt()
            }
            main.postDelayed(this, WATCHDOG_MS)
        }
    }

    /** Starts listening unless it already is. [openDetector] runs on the listening thread. */
    fun start(openDetector: () -> WakeDetector) {
        if (session != null) return
        session = Session(openDetector).also { it.start() }
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, WATCHDOG_MS)
    }


    /** Stops listening and waits for the microphone to be released. */
    fun stop() {
        val old = session ?: return
        session = null
        main.removeCallbacks(watchdog)
        old.cancelled = true
        // Moonshine may be partway through a pass; speech recognition needs both the microphone and model.
        old.join(3000)
        if (status == LISTENING) status = PAUSED
    }

    private inner class Session(private val openDetector: () -> WakeDetector) : Thread("wake-word") {
        @Volatile var cancelled = false
        @Volatile var listening = false
        @Volatile var mic: MicRecorder? = null
        @Volatile var lastReadAt = 0L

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
            this.mic = mic
            try {
                if (!mic.start()) {
                    status = "The microphone is busy. Trying again."
                    return false
                }
                status = LISTENING
                val buf = ShortArray(OfflineRecognizer.RATE / 10)
                var soundAt = SystemClock.elapsedRealtime()
                var checkedAt = 0L
                lastReadAt = soundAt
                listening = true
                while (!cancelled) {
                    val n = mic.read(buf)
                    val now = SystemClock.elapsedRealtime()
                    lastReadAt = now
                    if (n < 0 || !mic.isRecording) {
                        if (!cancelled) status = "The microphone stopped working. Trying again."
                        return false
                    }
                    if (now - checkedAt >= 1000) {
                        checkedAt = now
                        if (mic.isSilenced) {
                            Log.w(TAG, "Android is muting the microphone for this app")
                            status = SILENCED
                            main.post(onSilenced)
                            return false
                        }
                    }
                    // A working microphone always picks up a little noise; only zeros means it isn't.
                    if (hasSound(buf, n)) soundAt = now
                    if (now - soundAt > SILENT_MS) {
                        Log.w(TAG, "Only silence from the microphone; reopening it")
                        status = "The microphone sent only silence. Reopening it."
                        return false
                    }
                    if (n > 0 && detector.accept(buf, n)) {
                        Log.i(TAG, "Heard the wake phrase")
                        return true
                    }
                }
                return false
            } finally {
                listening = false
                this.mic = null
                mic.release()
            }
        }
    }

    companion object {
        private const val TAG = "WakeWord"
        private const val RETRY_MS = 3000L
        private const val WATCHDOG_MS = 2000L
        /** A read normally returns every 100 ms. */
        private const val STALL_MS = 4000L
        private const val SILENT_MS = 15_000L
        const val SILENCED = "Android has muted the microphone for Claude Drive. Reconnecting it; if that fails, open Claude Drive once."

        internal fun hasSound(buf: ShortArray, n: Int): Boolean {
            for (i in 0 until n) if (buf[i].toInt() != 0) return true
            return false
        }
        const val LISTENING = "Listening for “Hey Claude”."
        const val PAUSED = "Paused while Claude Drive is listening, answering or testing the microphone."

        /** What the listener last reported, for the settings screen. */
        @Volatile
        var status: String = "Not started."
            private set
    }
}
