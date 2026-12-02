package dev.claudedrive

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Microphone settings with a live level meter, and a scan that listens to each microphone and
 * input type in turn while the driver talks, then picks the loudest.
 */
class MicTestDialog(private val activity: Activity, private val prefs: Prefs, private val onSaved: () -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private val inputs = Microphone.inputs(activity)
    private var config = Microphone.Config.from(prefs)
    @Volatile private var worker: Thread? = null
    @Volatile private var generation = 0

    private lateinit var inputSpinner: Spinner
    private lateinit var sourceSpinner: Spinner
    private lateinit var boostSpinner: Spinner
    private lateinit var meter: ProgressBar
    private lateinit var levelText: TextView
    private lateinit var scanButton: Button

    fun show() {
        val pad = (20 * activity.resources.displayMetrics.density).roundToInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun label(text: String) = TextView(activity).apply {
            this.text = text
            setPadding(0, pad / 2, 0, 0)
        }
        inputSpinner = spinner(inputs.map { it.label }, inputs.indexOfFirst { it.key == config.deviceKey }.coerceAtLeast(0))
        sourceSpinner = spinner(Microphone.SOURCES.map { it.label },
            Microphone.SOURCES.indexOfFirst { it.value == config.source }.coerceAtLeast(0))
        boostSpinner = spinner(Microphone.BOOSTS.map { it.label },
            Microphone.BOOSTS.indexOfFirst { it.value == config.boost }.coerceAtLeast(0))
        meter = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = METER_RANGE
            setPadding(0, pad / 2, 0, 0)
        }
        levelText = TextView(activity).apply { text = "Speak to see the level." }
        scanButton = Button(activity).apply {
            text = "Find the best microphone"
            isAllCaps = false
            setOnClickListener { scan() }
        }
        box.addView(label("Microphone (${inputs.size - 1} found)"))
        box.addView(inputSpinner)
        box.addView(label("Input type"))
        box.addView(sourceSpinner)
        box.addView(label("Boost"))
        box.addView(boostSpinner)
        box.addView(meter)
        box.addView(levelText)
        box.addView(TextView(activity).apply {
            text = "From the driver's seat, normal speech should reach about −25 dB or louder. " +
                "If it doesn't, try another microphone or input type, or turn up the boost."
            alpha = 0.7f
            setPadding(0, pad / 2, 0, 0)
        })
        box.addView(scanButton)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Microphone")
            .setView(android.widget.ScrollView(activity).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                prefs.micDevice = config.deviceKey
                prefs.micSource = config.source
                prefs.micBoost = config.boost
                onSaved()
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnDismissListener {
            stopWorker()
            OverlayService.holdMicrophone(false)
        }
        // The wake word would compete with the meter and the scan for the microphone.
        OverlayService.holdMicrophone(true)
        dialog.show()
        listOf(inputSpinner, sourceSpinner, boostSpinner).forEach { it.onItemSelectedListener = changed }
        startMeter()
    }

    private fun spinner(items: List<String>, selected: Int) = Spinner(activity).apply {
        adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(selected)
    }

    private val changed = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            val next = Microphone.Config(
                inputs[inputSpinner.selectedItemPosition].key,
                Microphone.SOURCES[sourceSpinner.selectedItemPosition].value,
                Microphone.BOOSTS[boostSpinner.selectedItemPosition].value,
            )
            if (next != config) {
                config = next
                startMeter()
            }
        }

        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    private fun stopWorker() {
        generation++
        worker?.join(500)
        worker = null
    }

    /** Shows the live level of the current choice until something changes. */
    private fun startMeter() {
        stopWorker()
        val gen = generation
        val cfg = config
        worker = Thread {
            val rec = try {
                MicRecorder.open(activity, cfg, OfflineRecognizer.RATE)
            } catch (e: SecurityException) {
                return@Thread show(gen, "Allow microphone access first.")
            } ?: return@Thread show(gen, "Android wouldn't open this microphone with this input type.")
            try {
                if (!rec.start()) return@Thread show(gen, "The microphone is busy. Close the floating button's listening first.")
                val buf = ShortArray(OfflineRecognizer.RATE / 10)
                var loudest = -90f
                var loudestAt = 0L
                while (gen == generation) {
                    val n = rec.read(buf)
                    if (n < 0) return@Thread show(gen, "The microphone stopped working.")
                    val db = Microphone.dbfs(buf, n)
                    val now = SystemClock.elapsedRealtime()
                    // The loudest of the last few seconds, so a word stays on screen long enough to read.
                    if (db >= loudest || now - loudestAt > 3000) {
                        loudest = db
                        loudestAt = now
                    }
                    val peak = loudest
                    main.post {
                        if (gen != generation) return@post
                        meter.progress = (db + METER_RANGE).roundToInt().coerceIn(0, METER_RANGE)
                        meter.secondaryProgress = (peak + METER_RANGE).roundToInt().coerceIn(0, METER_RANGE)
                        levelText.text = "Now ${db.roundToInt()} dB · loudest ${peak.roundToInt()} dB"
                    }
                }
            } finally {
                rec.release()
            }
        }.apply { start() }
    }

    /** Listens to every microphone and input type for a moment each, then picks the loudest. */
    private fun scan() {
        stopWorker()
        val gen = generation
        val boost = config.boost
        val candidates = inputs.flatMap { input ->
            SCAN_SOURCES.map { Microphone.Config(input.key, it, Microphone.BOOST_OFF) }
        }
        scanButton.isEnabled = false
        worker = Thread {
            val results = mutableListOf<Pair<Microphone.Config, Float>>()
            for ((i, cfg) in candidates.withIndex()) {
                if (gen != generation) return@Thread
                show(gen, "Keep talking… trying ${i + 1} of ${candidates.size}")
                val level = measure(cfg) ?: continue
                results += cfg to level
            }
            main.post {
                if (gen != generation) return@post
                scanButton.isEnabled = true
                val best = results.maxByOrNull { it.second }
                if (best == null) {
                    levelText.text = "No microphone could be opened."
                    return@post
                }
                val sourceLabel = { s: Int -> Microphone.SOURCES.first { it.value == s }.label.substringBefore(" (") }
                val inputLabel = { k: String? -> inputs.first { it.key == k }.label }
                config = best.first.copy(boost = boost)
                inputSpinner.setSelection(inputs.indexOfFirst { it.key == config.deviceKey })
                sourceSpinner.setSelection(Microphone.SOURCES.indexOfFirst { it.value == config.source })
                AlertDialog.Builder(activity)
                    .setTitle("Loudest: ${inputLabel(best.first.deviceKey)}, ${sourceLabel(best.first.source)}")
                    .setMessage(results.sortedByDescending { it.second }.joinToString("\n") { (c, db) ->
                        "${db.roundToInt()} dB  ${inputLabel(c.deviceKey)}, ${sourceLabel(c.source)}"
                    } + "\n\nIt's now selected. Tap Save to keep it.")
                    .setPositiveButton("OK", null)
                    .show()
                startMeter()
            }
        }.apply { start() }
    }

    /** How loud speech was through [cfg]: the 90th percentile of 100 ms levels, or null if it wouldn't open. */
    private fun measure(cfg: Microphone.Config): Float? {
        val rec = try {
            MicRecorder.open(activity, cfg, OfflineRecognizer.RATE)
        } catch (e: SecurityException) {
            null
        } ?: return null
        try {
            if (!rec.start()) return null
            val buf = ShortArray(OfflineRecognizer.RATE / 10)
            val levels = mutableListOf<Float>()
            val end = SystemClock.elapsedRealtime() + SCAN_MS
            var skip = 2 // the first 200 ms can be the microphone settling
            while (SystemClock.elapsedRealtime() < end) {
                val n = rec.read(buf)
                if (n < 0) return null
                if (n > 0 && skip-- <= 0) levels += Microphone.dbfs(buf, n)
            }
            if (levels.isEmpty()) return null
            levels.sort()
            return levels[max(0, (levels.size * 0.9).toInt() - 1)]
        } finally {
            rec.release()
        }
    }

    private fun show(gen: Int, text: String) {
        main.post { if (gen == generation) levelText.text = text }
    }

    companion object {
        private const val METER_RANGE = 60
        private const val SCAN_MS = 1500L
        private val SCAN_SOURCES = listOf(
            android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
            android.media.MediaRecorder.AudioSource.MIC,
            android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            android.media.MediaRecorder.AudioSource.UNPROCESSED,
        )
    }
}
