package dev.claudedrive

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Google Cloud Text-to-Speech with the driver's own API key: each sentence is one request.
 * Requests carry the app's package and signing certificate, so the key can be restricted to this app.
 */
object GoogleVoice {

    const val DEFAULT_VOICE = "en-AU-Chirp3-HD-Aoede"
    const val LANGUAGE = "en-AU"
    private const val TAG = "GoogleVoice"
    private const val API = "https://texttospeech.googleapis.com/v1"
    private const val RATE = 24_000

    /** After a failure, the backup voice speaks for this long before Google is tried again. */
    private const val BACK_OFF_MS = 60_000L

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var pausedUntil = 0L

    /** One of Google's voices, e.g. en-AU-Chirp3-HD-Aoede. */
    data class Voice(val name: String, val gender: String) {
        private val parts get() = name.split("-")

        /** The model family, e.g. "Chirp3-HD" or "Neural2". */
        val kind get() = parts.drop(2).dropLast(1).joinToString("-")
        val shortName get() = parts.last()

        val label: String
            get() {
                val who = when (gender) {
                    "FEMALE" -> "woman"
                    "MALE" -> "man"
                    else -> "voice"
                }
                val quality = when (kind) {
                    "Chirp3-HD" -> "Chirp 3 HD, most natural"
                    "Chirp-HD" -> "Chirp HD"
                    "Wavenet" -> "WaveNet"
                    "Standard" -> "Standard, robotic, cheapest"
                    else -> kind
                }
                return "$shortName · $who · $quality"
            }

        /** Most natural first. */
        val rank
            get() = when (kind) {
                "Chirp3-HD" -> 0
                "Chirp-HD" -> 1
                "Neural2" -> 2
                "Wavenet" -> 4
                "Standard" -> 5
                else -> 3
            }
    }

    /** Whether Google's voice should be tried now, rather than the backup after a recent failure. */
    fun available() = SystemClock.elapsedRealtime() >= pausedUntil

    /** Lets the next sentence try Google again, e.g. after the key or voice was changed. */
    fun retryNow() {
        pausedUntil = 0
    }

    /**
     * Speaks [text] with the driver's chosen voice. On failure, records why for the settings
     * screen, pauses Google for a minute and returns null. Call off the main thread.
     */
    fun speak(context: Context, text: String): Pcm? {
        val prefs = Prefs(context)
        val key = prefs.googleTtsKey ?: return null
        if (!available()) return null
        return try {
            synthesize(context, key, prefs.googleVoiceName, text).also { setStatus(prefs, "working") }
        } catch (e: IOException) {
            Log.w(TAG, "Google voice failed", e)
            pausedUntil = SystemClock.elapsedRealtime() + BACK_OFF_MS
            setStatus(prefs, (e.message ?: "couldn't reach Google") + ". Using the backup voice for a minute.")
            null
        }
    }

    private fun setStatus(prefs: Prefs, status: String) {
        if (prefs.googleVoiceStatus != status) prefs.googleVoiceStatus = status
    }

    /** Throws [IOException] with a message for the driver. */
    fun synthesize(context: Context, key: String, voice: String, text: String): Pcm {
        val body = requestJson(text, voice).toRequestBody("application/json".toMediaType())
        val json = call(context, key, Request.Builder().url("$API/text:synthesize").post(body))
        val audio = JSONObject(json).optString("audioContent")
        if (audio.isEmpty()) throw IOException("Google sent no audio")
        return pcmFromWav(Base64.getDecoder().decode(audio))
    }

    /** Google's Australian voices, most natural first. Throws [IOException]. */
    fun voices(context: Context, key: String): List<Voice> =
        parseVoices(call(context, key, Request.Builder().url("$API/voices?languageCode=$LANGUAGE").get()))

    private fun call(context: Context, key: String, builder: Request.Builder): String {
        val request = builder
            .header("X-Goog-Api-Key", key)
            .header("X-Android-Package", context.packageName)
            .apply { certificateSha1(context)?.let { header("X-Android-Cert", it) } }
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException(errorMessage(response.code, text))
            return text
        }
    }

    /** SHA-1 of the app's signing certificate as hex, which Google's Android key restriction checks. */
    fun certificateSha1(context: Context): String? = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val cert = info.signingInfo?.apkContentsSigners?.firstOrNull() ?: return null
        MessageDigest.getInstance("SHA-1").digest(cert.toByteArray()).joinToString("") { "%02X".format(it) }
    }.getOrNull()

    /** The SHA-1 written the way Google Cloud console shows it, with colons. */
    fun certificateSha1ForDisplay(context: Context): String? =
        certificateSha1(context)?.chunked(2)?.joinToString(":")

    internal fun requestJson(text: String, voice: String): String = JSONObject()
        .put("input", JSONObject().put("text", text))
        .put("voice", JSONObject().put("languageCode", voice.split("-").take(2).joinToString("-")).put("name", voice))
        .put("audioConfig", JSONObject().put("audioEncoding", "LINEAR16").put("sampleRateHertz", RATE))
        .toString()

    internal fun parseVoices(json: String): List<Voice> {
        val list = JSONObject(json).optJSONArray("voices") ?: JSONArray()
        return (0 until list.length()).map { list.getJSONObject(it) }
            .filter { v ->
                val codes = v.optJSONArray("languageCodes") ?: JSONArray()
                (0 until codes.length()).any { codes.optString(it) == LANGUAGE }
            }
            .map { Voice(it.optString("name"), it.optString("ssmlGender")) }
            .filter { it.name.startsWith("$LANGUAGE-") }
            .sortedWith(compareBy({ it.rank }, { it.kind }, { it.shortName }))
    }

    /** A short explanation of a failed request, for the settings screen. */
    internal fun errorMessage(code: Int, body: String): String {
        val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
        val message = error?.optString("message").orEmpty()
        val reason = error?.optJSONArray("details")?.let { d ->
            (0 until d.length()).map { d.optJSONObject(it)?.optString("reason").orEmpty() }.firstOrNull { it.isNotEmpty() }
        }.orEmpty()
        return when {
            reason == "API_KEY_INVALID" || message.contains("API key not valid") -> "Google rejected the API key"
            reason == "SERVICE_DISABLED" || message.contains("has not been used") || message.contains("is disabled") ->
                "The Cloud Text-to-Speech API isn't turned on for this key's project"
            reason == "API_KEY_ANDROID_APP_BLOCKED" || reason.startsWith("API_KEY_") ->
                "The API key's restrictions don't allow this app"
            code == 403 && message.contains("billing", ignoreCase = true) -> "Billing isn't set up for this key's project"
            code == 429 -> "Google's limit for this key was reached"
            message.isNotEmpty() -> "Google: ${message.take(160)}"
            else -> "Google answered with error $code"
        }
    }

    /** Google's LINEAR16 audio is a WAV file of 16-bit samples. */
    internal fun pcmFromWav(bytes: ByteArray): Pcm {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var rate = RATE
        var at = 12
        if (bytes.size < 12 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") {
            // Plain samples with no header.
            return Pcm(toFloats(buf, 0, bytes.size), rate)
        }
        while (at + 8 <= bytes.size) {
            val id = String(bytes, at, 4, Charsets.US_ASCII)
            val size = buf.getInt(at + 4)
            if (id == "fmt ") rate = buf.getInt(at + 12)
            if (id == "data") {
                // Some streams give 0 or a size larger than what arrived.
                val length = if (size <= 0 || at + 8 + size > bytes.size) bytes.size - at - 8 else size
                return Pcm(toFloats(buf, at + 8, length), rate)
            }
            at += 8 + size + (size and 1)
        }
        throw IOException("Google's audio had no samples")
    }

    private fun toFloats(buf: ByteBuffer, start: Int, length: Int): FloatArray {
        val count = length / 2
        return FloatArray(count) { buf.getShort(start + it * 2) / 32768f }
    }
}
