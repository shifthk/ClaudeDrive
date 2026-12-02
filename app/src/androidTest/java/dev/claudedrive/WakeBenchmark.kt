package dev.claudedrive

import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Compares the wake word detectors on recordings pushed to the app's external files folder:
 * wake-cases/cases.tsv lists each 16 kHz WAV, whether it holds the phrase, and when the phrase ends.
 * Writes wake-results.tsv beside it. Skipped when there are no recordings.
 */
@RunWith(AndroidJUnit4::class)
class WakeBenchmark {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun compareDetectors() {
        val dir = File(context.getExternalFilesDir(null), "wake-cases")
        val cases = File(dir, "cases.tsv").takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }
        assumeTrue("no recordings in $dir", cases != null)
        ensureModels()

        val configs = (InstrumentationRegistry.getArguments().getString("configs")
            ?: "vosk:0.6,moonshine:0.25,moonshine:0.5,moonshine-keyterm:0.25").split(",")
        val out = File(context.getExternalFilesDir(null), "wake-results.tsv").bufferedWriter()
        for (config in configs) {
            val open = opener(config)
            for (row in cases!!) {
                val (file, kind, wakeEnd) = row.split("\t")
                val audio = readWav(File(dir, file))
                var detector = open()
                val hits = mutableListOf<Double>()
                val heard = mutableListOf<String>()
                val cpu0 = Process.getElapsedCpuTime()
                val buf = ShortArray(OfflineRecognizer.RATE / 10)
                var pos = 0
                while (pos < audio.size) {
                    val n = minOf(buf.size, audio.size - pos)
                    System.arraycopy(audio, pos, buf, 0, n)
                    pos += n
                    if (detector.accept(buf, n)) {
                        hits += pos.toDouble() / OfflineRecognizer.RATE
                        (detector as? MoonshineWakeDetector)?.let { heard += it.heardLines }
                        detector.close()
                        detector = open()
                    }
                }
                (detector as? MoonshineWakeDetector)?.let { heard += it.heardLines }
                detector.close()
                val cpu = Process.getElapsedCpuTime() - cpu0
                val seconds = audio.size.toDouble() / OfflineRecognizer.RATE
                val line = listOf(config, file, kind, wakeEnd, "%.1f".format(seconds), cpu.toString(),
                    hits.joinToString(" ") { "%.2f".format(it) }, heard.joinToString(" | ")).joinToString("\t")
                Log.i(TAG, line)
                out.write(line + "\n")
                out.flush()
            }
        }
        out.close()
    }

    private fun opener(config: String): () -> WakeDetector {
        val (engine, value) = config.split(":")
        return when (engine) {
            "vosk" -> {
                val model = VoskModel.load(context)
                ({ VoskWakeDetector(model, value.toFloat()) })
            }
            "moonshine", "moonshine-keyterm" -> {
                val transcriber = MoonshineModel.load(context)
                transcriber.setKeyterms(if (engine == "moonshine-keyterm") listOf("Claude") else emptyList())
                ({ MoonshineWakeDetector(transcriber, updateInterval = value.toDouble()) })
            }
            else -> error("unknown engine $engine")
        }
    }

    private fun ensureModels() {
        VoskModel.download(context)
        MoonshineModel.download(context)
        val deadline = System.currentTimeMillis() + 15 * 60_000
        while (!(VoskModel.isReady(context) && MoonshineModel.isReady(context))) {
            check(System.currentTimeMillis() < deadline) { "models didn't download" }
            val failed = listOf(VoskModel.state(context), MoonshineModel.state(context)).filterIsInstance<ModelState.Failed>()
            check(failed.isEmpty()) { "download failed: $failed" }
            Thread.sleep(1000)
        }
    }

    private fun readWav(file: File): ShortArray {
        val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        while (at + 8 <= bytes.limit()) {
            val id = String(ByteArray(4) { bytes.get(at + it) }, Charsets.US_ASCII)
            val size = bytes.getInt(at + 4)
            if (id == "data") {
                val samples = ShortArray(size / 2)
                bytes.position(at + 8)
                bytes.asShortBuffer().get(samples)
                return samples
            }
            at += 8 + size + (size and 1)
        }
        error("no audio in $file")
    }

    private companion object {
        const val TAG = "WakeBenchmark"
    }
}
