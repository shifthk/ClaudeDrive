package dev.claudedrive

import ai.moonshine.voice.AssetDownloader
import ai.moonshine.voice.ModelSpec
import ai.moonshine.voice.TextToSpeech
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Downloads and loads Moonshine's offline (Piper) voices, for cars without a usable speech engine. */
object OfflineVoice {

    /** A Piper voice. Moonshine 0.1.6 can't run its Kokoro voices on Android (an unsupported ONNX operator). */
    data class Option(val id: String, val label: String) {
        /** Not one of Moonshine's: comes from this app's own release (see [AU_VOICES_URL]). */
        val australian get() = id.startsWith("en_AU")
        // Australian voices were trained on British pronunciations, so they use Moonshine's British rules.
        val language get() = if (id.startsWith("en_US")) "en_us" else "en_gb"
        val voice get() = "piper_$id"
    }

    const val DEFAULT = "en_US-lessac-medium"
    const val DESCRIPTION = "45 to 75 MB"
    private const val TAG = "OfflineVoice"

    val VOICES = listOf(
        Option(DEFAULT, "Lessac: American woman (default)"),
        Option("en_US-amy-medium", "Amy: American woman"),
        Option("en_US-kristin-medium", "Kristin: American woman"),
        Option("en_US-hfc_female-medium", "HFC: American woman"),
        Option("en_US-ljspeech-medium", "LJ: American woman"),
        Option("en_US-ryan-medium", "Ryan: American man"),
        Option("en_US-joe-medium", "Joe: American man"),
        Option("en_US-john-medium", "John: American man"),
        Option("en_US-bryce-medium", "Bryce: American man"),
        Option("en_US-norman-medium", "Norman: American man"),
        Option("en_US-hfc_male-medium", "HFC: American man"),
        Option("en_GB-cori-medium", "Cori: British woman"),
        Option("en_GB-jenny_dioco-medium", "Jenny: British woman"),
        Option("en_GB-alba-medium", "Alba: Scottish woman"),
        Option("en_GB-southern_english_female-low", "Southern English woman (lower quality)"),
        Option("en_GB-alan-medium", "Alan: British man"),
        Option("en_GB-northern_english_male-medium", "Northern English man"),
        Option("en_AU-banjo-medium", "Banjo: Australian man"),
        Option("en_AU-angus-medium", "Angus: Australian man"),
        Option("en_AU-flynn-medium", "Flynn: Australian man"),
        Option("en_AU-clancy-medium", "Clancy: man, may not sound Australian"),
        Option("en_AU-kirra-medium", "Kirra: Australian woman"),
        Option("en_AU-bindi-medium", "Bindi: Australian woman"),
        Option("en_AU-tully-medium", "Tully: Australian woman"),
        Option("en_AU-matilda-medium", "Matilda: Australian woman"),
        Option("en_AU-marlo-medium", "Marlo: Australian woman"),
        Option("en_AU-willow-medium", "Willow: Australian woman"),
    )

    /**
     * The Australian voices: the ten speakers of DataCraftsmanAustralia/piper-en_AU-librivox-medium
     * (CC BY 4.0, trained on public domain LibriVox recordings), each made into its own one-speaker
     * model because Moonshine always asks a many-speaker model for its first speaker.
     * scripts/australian-voices.py builds them.
     */
    private const val AU_VOICES_URL = "https://github.com/shifthk/ClaudeDrive/releases/download/voices-en-au-1/"

    /** The voice being downloaded and how far along it is. */
    @Volatile
    private var busy: Pair<String, ModelState>? = null
    private var tts: TextToSpeech? = null
    private var loadedId: String? = null

    fun selected(context: Context): Option {
        val id = Prefs(context).offlineVoiceName
        return VOICES.firstOrNull { it.id == id } ?: VOICES[0]
    }

    fun state(context: Context): ModelState {
        val voice = selected(context)
        busy?.takeIf { it.first == voice.id }?.let { return it.second }
        failed[voice.id]?.let { return it }
        return if (isReady(context, voice)) ModelState.Ready else ModelState.NotDownloaded
    }

    private val failed = HashMap<String, ModelState.Failed>()

    fun isReady(context: Context) = isReady(context, selected(context))

    private fun isReady(context: Context, voice: Option): Boolean {
        if (busy?.let { it.first == voice.id && it.second.isBusy } == true) return false
        val files = context.applicationContext.filesDir
        // Before voices could be chosen there was one, with an unnamed marker.
        return File(files, "offline-voice-${voice.id}.ready").exists() ||
            (voice.id == DEFAULT && File(files, "offline-voice.ready").exists())
    }

    /** Downloads the chosen voice (by loading it once) in the background unless that is running or done. */
    @Synchronized
    fun download(context: Context) {
        val app = context.applicationContext
        val voice = selected(app)
        if (busy?.second?.isBusy == true || isReady(app, voice)) return
        failed.remove(voice.id)
        busy = voice.id to ModelState.Downloading(0)
        Thread({
            try {
                // v1.3 downloaded a Kokoro voice that can't run; free that space (about 84 MB).
                File(app.noBackupFilesDir, "moonshine-models/tts-en_us/kokoro").deleteRecursively()
                load(app, voice) { fraction ->
                    busy = voice.id to ModelState.Downloading((fraction * 100).toInt().coerceIn(0, 99))
                }
                File(app.filesDir, "offline-voice-${voice.id}.ready").createNewFile()
            } catch (e: Exception) {
                Log.w(TAG, "Voice download failed", e)
                failed[voice.id] = ModelState.Failed(
                    if (e is IOException) "download failed, check the data connection" else "couldn't load the voice: ${e.message}"
                )
            } finally {
                busy = null
            }
        }, "offline-voice-download").start()
    }

    /** Loads a voice (the chosen one by default), downloading it first if needed. Slow, so call off the main thread. */
    @Synchronized
    fun load(context: Context, voice: Option = selected(context), onProgress: (Float) -> Unit = {}): TextToSpeech {
        tts?.takeIf { loadedId == voice.id }?.let { return it }
        val next = TextToSpeech(context.applicationContext)
            .language(voice.language)
            .voice(voice.voice)
            .apply { if (voice.australian) modelsFrom(australianFiles(context.applicationContext, voice, onProgress)) }
            .onProgress { fraction, _ -> onProgress(fraction) }
            .apply { load() }
            .onProgress { _, _ -> }
        tts?.let { old -> runCatching { old.close() } }
        tts = next
        loadedId = voice.id
        return next
    }

    /**
     * Fetches what an Australian voice needs into a folder of its own laid out the way Moonshine expects:
     * Moonshine's British pronunciation files, and the voice under en_gb/piper-voices. Returns the folder.
     */
    private fun australianFiles(context: Context, voice: Option, onProgress: (Float) -> Unit): File {
        val root = File(context.noBackupFilesDir, "au-voices")
        // The pronunciation files are a few MB; the voice is about 64 MB.
        AssetDownloader().ensureModelPresent(root, ModelSpec.g2p("en_gb")) { _, index, total, done, size ->
            val withinFile = if (size > 0) done.toFloat() / size else 0f
            onProgress(0.1f * ((index - 1) + withinFile) / total.coerceAtLeast(1))
        }
        val voices = File(root, "en_gb/piper-voices").apply { mkdirs() }
        fetch(AU_VOICES_URL + voice.id + ".onnx.json", File(voices, voice.id + ".onnx.json")) {}
        fetch(AU_VOICES_URL + voice.id + ".ort", File(voices, voice.id + ".ort")) { onProgress(0.1f + 0.9f * it) }
        return root
    }

    /** Downloads [url] to [dest] unless it is already there, via a .part file so a cut-off download isn't used. */
    private fun fetch(url: String, dest: File, onProgress: (Float) -> Unit) {
        if (dest.exists()) return
        val part = File(dest.path + ".part")
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000
        conn.readTimeout = 120_000
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode} fetching $url")
            val size = conn.contentLengthLong
            conn.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw IOException("Download interrupted")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (size > 0) onProgress(done.toFloat() / size)
                    }
                    if (size > 0 && done != size) throw IOException("Download of $url stopped early")
                }
            }
            if (!part.renameTo(dest)) throw IOException("Couldn't save $dest")
        } finally {
            conn.disconnect()
            part.delete()
        }
    }
}

/**
 * Speaks sentences with [OfflineVoice] one after another on a background thread.
 * [onUtteranceEnd] is called (on that thread) once per [enqueue], unless [stop] cancelled it.
 */
class OfflineVoicePlayer(private val context: Context, private val onUtteranceEnd: () -> Unit) {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "offline-voice") }

    @Volatile
    private var generation = 0

    @Volatile
    private var track: AudioTrack? = null

    fun enqueue(text: String) {
        val gen = generation
        worker.execute {
            try {
                if (gen == generation) play(text, gen)
            } catch (e: Exception) {
                Log.w("OfflineVoice", "Couldn't speak", e)
            } finally {
                if (gen == generation) onUtteranceEnd()
            }
        }
    }

    fun stop() {
        generation++
        track?.let { runCatching { it.pause(); it.flush() } }
    }

    fun shutdown() {
        stop()
        worker.shutdownNow()
        track?.release()
    }

    private fun play(text: String, gen: Int) {
        val result = OfflineVoice.load(context).synthesize(text)
        val samples = result.samples ?: return
        if (gen != generation || samples.isEmpty()) return
        val t = trackFor(result.sampleRateHz)
        val speed = Prefs(context).voiceSpeed.coerceIn(0.5f, 2f)
        t.flush()
        // Changes the speed and keeps the pitch.
        runCatching { if (t.playbackParams.speed != speed) t.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f) }
        t.play()
        val start = t.playbackHeadPosition
        var offset = 0
        while (offset < samples.size && gen == generation) {
            val n = t.write(samples, offset, minOf(4096, samples.size - offset), AudioTrack.WRITE_BLOCKING)
            if (n <= 0) break
            offset += n
        }
        // write() returns once audio is buffered; wait until it has actually played.
        val deadline = SystemClock.elapsedRealtime() + (samples.size * 1000L / result.sampleRateHz / speed).toLong() + 1000
        while (gen == generation && t.playbackHeadPosition - start < offset && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(20)
        }
    }

    private fun trackFor(rate: Int): AudioTrack {
        track?.takeIf { it.sampleRate == rate }?.let { return it }
        track?.release()
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, rate * 4 / 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { track = it }
    }
}
