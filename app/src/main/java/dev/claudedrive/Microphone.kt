package dev.claudedrive

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Which of the car's microphones to record from, how Android should treat the sound, and how much
 * to boost it. Cars often have several microphones (one per seat, or an array in the roof) and some
 * give a very quiet signal through Android's default choice.
 */
object Microphone {

    data class Input(val key: String?, val label: String)
    data class Choice<T>(val value: T, val label: String)

    data class Config(val deviceKey: String?, val source: Int, val boost: Float) {
        /** Anything other than Android's own choice, which needs us to record the sound ourselves. */
        val isCustom get() = deviceKey != null || source != DEFAULT_SOURCE || boost != BOOST_OFF

        companion object {
            fun from(prefs: Prefs) = Config(prefs.micDevice, prefs.micSource, prefs.micBoost)
        }
    }

    const val DEFAULT_SOURCE = MediaRecorder.AudioSource.VOICE_RECOGNITION
    const val BOOST_AUTO = 0f
    const val BOOST_OFF = 1f

    val SOURCES = listOf(
        Choice(MediaRecorder.AudioSource.VOICE_RECOGNITION, "Voice recognition (default)"),
        Choice(MediaRecorder.AudioSource.MIC, "Plain microphone"),
        Choice(MediaRecorder.AudioSource.VOICE_COMMUNICATION, "Phone call (cancels echo and noise)"),
        Choice(MediaRecorder.AudioSource.CAMCORDER, "Camcorder"),
        Choice(MediaRecorder.AudioSource.UNPROCESSED, "Unprocessed (raw)"),
    )

    val BOOSTS = listOf(
        Choice(BOOST_OFF, "Off"),
        Choice(BOOST_AUTO, "Automatic"),
        Choice(2f, "2× (+6 dB)"),
        Choice(4f, "4× (+12 dB)"),
        Choice(8f, "8× (+18 dB)"),
        Choice(16f, "16× (+24 dB)"),
    )

    /** Inputs that can't be a person speaking. */
    private val NOT_MICS = setOf(
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX, AudioDeviceInfo.TYPE_FM_TUNER, AudioDeviceInfo.TYPE_TV_TUNER,
        AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, 28, /* echo reference */
    )

    /** The car's default first, then every microphone Android reports. */
    fun inputs(context: Context): List<Input> {
        val devices = devices(context)
        val counts = devices.groupingBy { typeName(it.type) }.eachCount()
        val seen = HashMap<String, Int>()
        return listOf(Input(null, "Car's default")) + devices.map { d ->
            val type = typeName(d.type)
            val n = (seen[type] ?: 0) + 1
            seen[type] = n
            val detail = listOfNotNull(
                d.address.takeIf { it.isNotBlank() },
                d.productName?.toString()?.takeIf { it.isNotBlank() && it != android.os.Build.MODEL },
            ).distinct().joinToString(", ")
            val numbered = if ((counts[type] ?: 0) > 1) "$type $n" else type
            Input(keyOf(d), if (detail.isEmpty()) numbered else "$numbered ($detail)")
        }
    }

    fun label(context: Context, key: String?): String =
        inputs(context).firstOrNull { it.key == key }?.label ?: if (key == null) "Car's default" else "Not connected"

    fun summary(context: Context, config: Config): String {
        val parts = mutableListOf(label(context, config.deviceKey))
        if (config.source != DEFAULT_SOURCE) parts += SOURCES.first { it.value == config.source }.label.substringBefore(" (")
        parts += "boost " + (BOOSTS.firstOrNull { it.value == config.boost }?.label?.substringBefore(" (")?.lowercase() ?: "off")
        return parts.joinToString(" · ")
    }

    private fun devices(context: Context): List<AudioDeviceInfo> =
        context.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isSource && it.type !in NOT_MICS }

    internal fun find(context: Context, key: String?): AudioDeviceInfo? =
        key?.let { k -> devices(context).firstOrNull { keyOf(it) == k } }

    /** Device ids change between restarts; this doesn't. */
    private fun keyOf(d: AudioDeviceInfo) = "${d.type}|${d.address}|${d.productName}"

    private fun typeName(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in microphone"
        AudioDeviceInfo.TYPE_BUS -> "Car audio input"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth headset or phone"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB microphone"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
        26 /* BLE headset */ -> "Bluetooth headset"
        else -> "Input type $type"
    }

    /** Loudness in dB below full scale, from about -90 (silence) to 0. */
    fun dbfs(buf: ShortArray, n: Int): Float {
        if (n <= 0) return -90f
        var sum = 0.0
        for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
        val rms = sqrt(sum / n).coerceAtLeast(1.0)
        return (20 * log10(rms / Short.MAX_VALUE)).toFloat()
    }
}

/**
 * Records 16 kHz mono speech from the chosen microphone, boosted. If the microphone gives two
 * channels (two microphones), it uses whichever is louder at the moment, which is usually the one
 * nearer whoever is speaking.
 */
class MicRecorder private constructor(
    private val record: AudioRecord,
    private val channels: Int,
    private val boost: Float,
) {
    private var raw = ShortArray(0)
    private var channel = 0
    private var gain = if (boost == Microphone.BOOST_AUTO) 1f else boost
    private var peakTrack = 0f

    val isRecording get() = record.recordingState == AudioRecord.RECORDSTATE_RECORDING

    fun start(): Boolean {
        record.startRecording()
        return isRecording
    }

    /**
     * Android is handing this app silence instead of the microphone. It does that, without an error,
     * to an app that lost microphone access, for example after being restarted in the background.
     */
    val isSilenced
        get() = runCatching { record.activeRecordingConfiguration?.isClientSilenced == true }.getOrDefault(false)

    /** Stops recording from another thread, which ends a [read] that is stuck waiting. */
    fun interrupt() {
        runCatching { record.stop() }
    }

    /** Fills [out] with boosted mono samples. @return how many, or a negative AudioRecord error */
    fun read(out: ShortArray): Int {
        val want = out.size * channels
        if (raw.size < want) raw = ShortArray(want)
        val got = record.read(raw, 0, want)
        if (got <= 0) return got
        val frames = got / channels
        if (channels > 1) pickChannel(frames)
        var peak = 0
        for (i in 0 until frames) {
            val s = raw[i * channels + channel].toInt()
            out[i] = s.toShort()
            peak = max(peak, abs(s))
        }
        if (boost == Microphone.BOOST_AUTO) adjustGain(peak)
        if (gain != 1f) {
            for (i in 0 until frames) {
                out[i] = (out[i] * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
        return frames
    }

    /** Switches to the other channel only when it's clearly (3 dB) louder, so it doesn't flicker. */
    private fun pickChannel(frames: Int) {
        val energy = DoubleArray(channels)
        for (i in 0 until frames) for (c in 0 until channels) {
            val s = raw[i * channels + c].toDouble()
            energy[c] += s * s
        }
        val loudest = energy.indices.maxBy { energy[it] }
        if (loudest != channel && energy[loudest] > energy[channel] * 2) channel = loudest
    }

    /** Aims the loudest recent sound at about half of full scale: quick to turn down, slow to turn up. */
    private fun adjustGain(peak: Int) {
        peakTrack = max(peak.toFloat(), peakTrack * 0.97f)
        val wanted = (Short.MAX_VALUE / 2f / max(peakTrack, 300f)).coerceIn(1f, MAX_AUTO_GAIN)
        gain = if (wanted < gain) wanted else gain + (wanted - gain) * 0.1f
    }

    fun release() {
        runCatching { record.stop() }
        record.release()
    }

    companion object {
        private const val TAG = "MicRecorder"
        private const val MAX_AUTO_GAIN = 12f

        /**
         * @return a recorder ready to start, or null if Android won't open that microphone
         * @throws SecurityException without the microphone permission
         */
        fun open(context: Context, config: Microphone.Config, rate: Int): MicRecorder? {
            val device = Microphone.find(context, config.deviceKey)
            val twoChannels = device != null && device.channelCounts.any { it >= 2 }
            // Two microphones on one input: try for both, and settle for one if Android refuses.
            for (channels in if (twoChannels) listOf(2, 1) else listOf(1)) {
                build(config.source, rate, channels, device)?.let { return MicRecorder(it, channels, config.boost) }
            }
            // That source isn't available on this car: Android's usual one is better than nothing.
            if (config.source != Microphone.DEFAULT_SOURCE) {
                Log.w(TAG, "Source ${config.source} unavailable; using the default")
                build(Microphone.DEFAULT_SOURCE, rate, 1, device)?.let { return MicRecorder(it, 1, config.boost) }
            }
            return null
        }

        private fun build(source: Int, rate: Int, channels: Int, device: AudioDeviceInfo?): AudioRecord? {
            val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val minBuf = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return null
            val r = try {
                AudioRecord(source, rate, mask, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, rate * 2 * channels))
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                r.release()
                return null
            }
            if (device != null && !r.setPreferredDevice(device)) Log.w(TAG, "Couldn't choose ${device.productName}")
            return r
        }
    }
}

/**
 * Records the chosen microphone for one of the car's speech services, which reads it through a pipe
 * (Android 13 and later, for services that support it). A service that doesn't support it opens the
 * microphone itself and leaves the pipe unread; [bytesWritten] then stops growing, which is how
 * [VoiceInput] tells.
 */
class MicFeeder private constructor(private val recorder: MicRecorder, private val rate: Int) : Thread("mic-feeder") {
    private val pipe = ParcelFileDescriptor.createPipe()
    /** Goes to the speech service. */
    val readEnd: ParcelFileDescriptor get() = pipe[0]
    @Volatile private var stopped = false
    @Volatile var bytesWritten = 0L
        private set

    override fun run() {
        val buf = ShortArray(rate / 10) // 100 ms, 3200 bytes: under a pipe's atomic write size
        val bytes = ByteArray(buf.size * 2)
        val out = pipe[1].fileDescriptor
        val poll = arrayOf(StructPollfd().apply { fd = out; events = OsConstants.POLLOUT.toShort() })
        try {
            if (!recorder.start()) return
            while (!stopped) {
                val n = recorder.read(buf)
                if (n < 0) break
                if (n == 0) continue
                for (i in 0 until n) {
                    bytes[2 * i] = (buf[i].toInt() and 0xff).toByte()
                    bytes[2 * i + 1] = (buf[i].toInt() shr 8).toByte()
                }
                // Never block: if nothing is reading, drop this piece and keep listening for stop().
                poll[0].revents = 0
                if (Os.poll(poll, 50) <= 0 || poll[0].revents.toInt() and OsConstants.POLLOUT == 0) continue
                Os.write(out, bytes, 0, n * 2)
                bytesWritten += n * 2
            }
        } catch (e: Exception) {
            // The service closed its end: it has finished listening.
            Log.i("MicFeeder", "Stopped: ${e.message}")
        } finally {
            recorder.release()
            runCatching { pipe[1].close() }
        }
    }

    fun finish() {
        stopped = true
        runCatching { pipe[0].close() }
    }

    /** How many bytes [seconds] of sound would be. */
    fun bytesFor(seconds: Double) = (seconds * rate * 2).toLong()

    companion object {
        fun open(context: Context, config: Microphone.Config, rate: Int): MicFeeder? = try {
            MicRecorder.open(context, config, rate)?.let { MicFeeder(it, rate).apply { start() } }
        } catch (e: SecurityException) {
            null
        }
    }
}
