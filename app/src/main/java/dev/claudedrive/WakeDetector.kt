package dev.claudedrive

import ai.moonshine.voice.Transcriber
import ai.moonshine.voice.TranscriptEvent
import ai.moonshine.voice.TranscriptEventListener
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.function.Consumer

/** Spots "Hey Claude" in 16 kHz mono audio fed about 100 ms at a time. Used from one background thread. */
interface WakeDetector {
    /** Returns true when the phrase has just been heard. */
    fun accept(samples: ShortArray, count: Int): Boolean
    fun close()
}

/**
 * Vosk picks between the phrase, a few hundred everyday words and sound-alikes ("cloud", "they",
 * "clawed"), so ordinary talk is matched to those instead of the phrase. When its running guess
 * contains the phrase, it is made to settle on its answer, and the phrase counts only if Vosk is
 * sure enough of both words.
 */
class VoskWakeDetector(model: Model, private val minConfidence: Float) : WakeDetector {
    private val rec = Recognizer(model, OfflineRecognizer.RATE.toFloat(), GRAMMAR).apply { setWords(true) }

    override fun accept(samples: ShortArray, count: Int): Boolean {
        val result = when {
            rec.acceptWaveForm(samples, count) -> rec.result
            PHRASE in partialText(rec.partialResult) -> rec.finalResult
            else -> return false
        }
        return heard(result, minConfidence)
    }

    override fun close() = rec.close()

    companion object {
        private const val PHRASE = "hey claude"

        /** Longest pause allowed between "hey" and "claude", in seconds. */
        private const val MAX_GAP_S = 0.5

        /**
         * Whether a Vosk result (with words) holds "hey claude" as two neighbouring words, each at
         * least [minConfidence] sure.
         */
        internal fun heard(resultJson: String, minConfidence: Float): Boolean {
            val words = runCatching { JSONObject(resultJson).optJSONArray("result") }.getOrNull() ?: JSONArray()
            for (i in 0 until words.length() - 1) {
                val a = words.getJSONObject(i)
                val b = words.getJSONObject(i + 1)
                if (a.optString("word") == "hey" && b.optString("word") == "claude" &&
                    a.optDouble("conf", 0.0) >= minConfidence && b.optDouble("conf", 0.0) >= minConfidence &&
                    b.optDouble("start") - a.optDouble("end") < MAX_GAP_S
                ) return true
            }
            return false
        }

        private fun partialText(json: String) =
            runCatching { JSONObject(json).optString("partial") }.getOrDefault("")

        /**
         * The phrase, then everyday words and sound-alikes for Vosk to match other speech to.
         * Words missing from the model's vocabulary are skipped by Vosk.
         */
        private val GRAMMAR: String = JSONArray().apply {
            put(PHRASE)
            """a about after again all almost also am an and any are around as ask at away back bad be
            because been before being best better big bit both but by call came can car cat change charge check
            city close coffee cold come could day did do does doing done down drive each eat else end even ever
            every exit far fast find first five for four from fuel get give go going good got great had has have
            he hear her here hi high him his home hot hour how i if in into is it just keep kind know last late
            later left let like little long look lot make many may me meet mile minute more morning most move much
            music my need never new next nice night no not now of off oh ok okay old on once one only open or other
            our out over park pass pay people phone play please put rain rather really right road say see she
            should show side so some soon start still stop street sure take talk tell than thank thanks that the
            their them then there these they thing think this those though three through time to today tomorrow
            tonight too took traffic try turn two under until up us very wait want was water way we weather well
            went were what when where which while who why will with work would yeah yes yesterday you your
            hey hay day way play
            cloud clawed claw clod code called lord glad card loud crowd clued closed clear clean
            chloe claudia cool clyde god odd awed"""
                .split(Regex("\\s+")).filter { it.isNotEmpty() && it != "claude" }.toSortedSet()
                .forEach { put(it) }
            put("[unk]")
        }.toString()
    }
}

/**
 * Transcribes everything with Moonshine's streaming model and wakes when a line's text has "hey"
 * followed by one of [names] (only as the line's first words when [atStart]). Shares the app's
 * transcriber, so it must be closed before anything else uses it.
 */
class MoonshineWakeDetector(
    private val transcriber: Transcriber,
    private val names: Set<String> = setOf("claude"),
    private val atStart: Boolean = false,
    updateInterval: Double = UPDATE_INTERVAL_S,
) : WakeDetector {
    @Volatile private var heard = false
    @Volatile private var error: Throwable? = null
    private var lineOpen = false
    private var linesDone = 0
    private var restarting = false
    private val floats = FloatArray(OfflineRecognizer.RATE)
    private val previousInterval = transcriber.updateInterval

    /** The last few finished lines, oldest first, for tests that want to see what was heard. */
    val heardLines = mutableListOf<String>()

    private val visitor = object : TranscriptEventListener() {
        override fun onLineStarted(event: TranscriptEvent.LineStarted) {
            lineOpen = true
        }

        override fun onLineTextChanged(event: TranscriptEvent.LineTextChanged) {
            if (!restarting && matches(event.line.text.orEmpty(), names, atStart)) heard = true
        }

        override fun onLineCompleted(event: TranscriptEvent.LineCompleted) {
            lineOpen = false
            linesDone++
            val text = event.line.text.orEmpty().trim()
            if (text.isNotEmpty()) {
                heardLines += text
                if (heardLines.size > 20) heardLines.removeAt(0)
            }
            if (!restarting && matches(text, names, atStart)) heard = true
        }

        override fun onError(event: TranscriptEvent.Error) {
            error = event.cause
        }
    }
    private val listener = Consumer<TranscriptEvent> { it.accept(visitor) }

    init {
        transcriber.updateInterval = updateInterval
        transcriber.addListener(listener)
        transcriber.start()
    }

    override fun accept(samples: ShortArray, count: Int): Boolean {
        for (i in 0 until count) floats[i] = samples[i] / 32768f
        transcriber.addAudio(if (count == floats.size) floats else floats.copyOf(count), OfflineRecognizer.RATE)
        error?.let { throw it }
        if (heard) {
            heard = false
            restart()
            return true
        }
        // Start afresh between sentences so the transcript doesn't grow all day.
        if (!lineOpen && linesDone > 0) restart()
        return false
    }

    private fun restart() {
        restarting = true
        runCatching { transcriber.stop() }
        restarting = false
        lineOpen = false
        linesDone = 0
        transcriber.start()
    }

    override fun close() {
        restarting = true
        runCatching { transcriber.stop() }
        transcriber.removeListener(listener)
        transcriber.updateInterval = previousInterval
    }

    companion object {
        /** How often the running transcript is redone, in seconds of audio. */
        const val UPDATE_INTERVAL_S = 0.25

        /**
         * Whether [text] has "hey" (or "hi") right before one of [names], ignoring case and
         * punctuation; with [atStart], only as its first two words.
         */
        internal fun matches(text: String, names: Set<String>, atStart: Boolean = false): Boolean {
            val words = text.lowercase().split(Regex("[^a-z']+")).filter { it.isNotEmpty() }
            val pairs = words.zipWithNext().let { if (atStart) it.take(1) else it }
            return pairs.any { (a, b) -> (a == "hey" || a == "hi") && b in names }
        }
    }
}
