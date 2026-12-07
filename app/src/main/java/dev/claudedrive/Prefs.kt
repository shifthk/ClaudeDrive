package dev.claudedrive

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("claude_drive", Context.MODE_PRIVATE)
    private val secrets = SecretStore(sp)

    var accessToken: String?
        get() = secrets.get(KEY_ACCESS_TOKEN)
        set(value) = secrets.put(KEY_ACCESS_TOKEN, value?.trim()?.takeIf { it.isNotEmpty() })

    var refreshToken: String?
        get() = secrets.get(KEY_REFRESH_TOKEN)
        set(value) = secrets.put(KEY_REFRESH_TOKEN, value?.trim()?.takeIf { it.isNotEmpty() })

    var tokenExpiresAt: Long
        get() = sp.getLong("token_expires_at", 0)
        set(value) = sp.edit().putLong("token_expires_at", value).apply()

    var oauthCodeVerifier: String?
        get() = sp.getString("oauth_code_verifier", null)
        set(value) = sp.edit().putString("oauth_code_verifier", value).apply()

    val isLoggedIn: Boolean
        get() = !accessToken.isNullOrBlank()

    fun clearAuth() {
        accessToken = null
        refreshToken = null
        tokenExpiresAt = 0
        oauthCodeVerifier = null
    }

    var model: String
        // Earlier versions saved model IDs that don't exist; fall back to the default for those.
        get() = sp.getString("model", null)?.takeIf { it in MODELS } ?: MODEL_HAIKU
        set(value) = sp.edit().putString("model", value).apply()

    /** A [Personality] id. */
    var personality: String
        get() = sp.getString("personality", Personality.STANDARD) ?: Personality.STANDARD
        set(value) = sp.edit().putString("personality", value).apply()

    /** The driver's own description, for [Personality.CUSTOM]. */
    var customPersonality: String
        get() = sp.getString("custom_personality", "") ?: ""
        set(value) = sp.edit().putString("custom_personality", value).apply()

    var answerLength: String
        get() = sp.getString("answer_length", LENGTH_SHORT) ?: LENGTH_SHORT
        set(value) = sp.edit().putString("answer_length", value).apply()

    var orbX: Int
        get() = sp.getInt("orb_x", -1)
        set(value) = sp.edit().putInt("orb_x", value).apply()

    var orbY: Int
        get() = sp.getInt("orb_y", -1)
        set(value) = sp.edit().putInt("orb_y", value).apply()

    var lastExchange: String
        get() = sp.getString("last_exchange", "") ?: ""
        set(value) = sp.edit().putString("last_exchange", value).apply()

    /** Flattened ComponentName of the driver's chosen recognizer; null means try each automatically. */
    var speechService: String?
        get() = sp.getString("speech_service", null)
        set(value) = sp.edit().putString("speech_service", value).apply()

    var lastWorkingSpeechService: String?
        get() = sp.getString("last_working_speech_service", null)
        set(value) = sp.edit().putString("last_working_speech_service", value).apply()

    /** Client ID of the driver's own app in Spotify's developer dashboard. */
    var spotifyClientId: String?
        get() = sp.getString("spotify_client_id", null)
        set(value) = sp.edit().putString("spotify_client_id", value?.trim()?.takeIf { it.isNotEmpty() }).apply()

    var spotifyRefreshToken: String?
        get() = secrets.get(KEY_SPOTIFY_REFRESH)
        set(value) = secrets.put(KEY_SPOTIFY_REFRESH, value)

    var spotifyAccessToken: String?
        get() = secrets.get(KEY_SPOTIFY_ACCESS)
        set(value) = secrets.put(KEY_SPOTIFY_ACCESS, value)

    /** When [spotifyAccessToken] stops working, in milliseconds since 1970. */
    var spotifyTokenExpiry: Long
        get() = sp.getLong("spotify_token_expiry", 0)
        set(value) = sp.edit().putLong("spotify_token_expiry", value).apply()

    /** PKCE verifier and state of a sign-in in progress. */
    var spotifyVerifier: String?
        get() = sp.getString("spotify_verifier", null)
        set(value) = sp.edit().putString("spotify_verifier", value).apply()

    var spotifyState: String?
        get() = sp.getString("spotify_state", null)
        set(value) = sp.edit().putString("spotify_state", value).apply()

    /** Address of the driver's Home Assistant, e.g. http://192.168.1.10:8123. */
    var homeAssistantUrl: String?
        get() = sp.getString("home_assistant_url", null)
        set(value) = sp.edit().putString("home_assistant_url", value?.trim()?.takeIf { it.isNotEmpty() }).apply()

    /** A long-lived access token from Home Assistant; kept encrypted. */
    var homeAssistantToken: String?
        get() = secrets.get(KEY_HOME_ASSISTANT)
        set(value) = secrets.put(KEY_HOME_ASSISTANT, value?.trim()?.takeIf { it.isNotEmpty() })

    /** The home's name, as Home Assistant reported it. */
    var homeAssistantName: String?
        get() = sp.getString("home_assistant_name", null)
        set(value) = sp.edit().putString("home_assistant_name", value).apply()

    /** The driver's WireGuard tunnel config (wg-quick format); holds the private key, so kept encrypted. */
    var wireGuardConfig: String?
        get() = secrets.get(KEY_WIREGUARD)
        set(value) = secrets.put(KEY_WIREGUARD, value?.trim()?.takeIf { it.isNotEmpty() })

    /** Send only Claude Drive's traffic through the VPN, rather than the whole car's. */
    var wireGuardOnlyThisApp: Boolean
        get() = sp.getBoolean("wireguard_only_this_app", false)
        set(value) = sp.edit().putBoolean("wireguard_only_this_app", value).apply()

    /** Connect when the assistant starts. */
    var wireGuardAutoConnect: Boolean
        get() = sp.getBoolean("wireguard_auto_connect", true)
        set(value) = sp.edit().putBoolean("wireguard_auto_connect", value).apply()

    /** What the Spotify sign-in may do, as Spotify reported it. */
    var spotifyScope: String?
        get() = sp.getString("spotify_scope", null)
        set(value) = sp.edit().putString("spotify_scope", value).apply()

    /** Display name of the connected Spotify account. */
    var spotifyUser: String?
        get() = sp.getString("spotify_user", null)
        set(value) = sp.edit().putString("spotify_user", value).apply()

    /** The driver's Google Cloud API key for [GoogleVoice]; kept encrypted. */
    var googleTtsKey: String?
        get() = secrets.get(KEY_GOOGLE_TTS)
        set(value) = secrets.put(KEY_GOOGLE_TTS, value?.trim()?.takeIf { it.isNotEmpty() })

    /** Name of one of Google's voices, e.g. en-AU-Chirp3-HD-Aoede. */
    var googleVoiceName: String
        get() = sp.getString("google_voice_name", GoogleVoice.DEFAULT_VOICE) ?: GoogleVoice.DEFAULT_VOICE
        set(value) = sp.edit().putString("google_voice_name", value).apply()

    /** What Google's voice last did, for the settings screen. */
    var googleVoiceStatus: String
        get() = sp.getString("google_voice_status", "") ?: ""
        set(value) = sp.edit().putString("google_voice_status", value).apply()

    /** Which voice speaks answers: [VOICE_AUTO], [VOICE_OFFLINE], [VOICE_CAR] or [VOICE_GOOGLE]. */
    var voiceEngine: String
        get() = sp.getString("voice_engine", VOICE_AUTO) ?: VOICE_AUTO
        set(value) = sp.edit().putString("voice_engine", value).apply()

    /** What the car's speech engine last reported, for the settings screen. */
    var voiceStatus: String
        get() = sp.getString("voice_status", "") ?: ""
        set(value) = sp.edit().putString("voice_status", value).apply()

    var lastSpeechError: String
        get() = sp.getString("last_speech_error", "") ?: ""
        set(value) = sp.edit().putString("last_speech_error", value).apply()

    /** Whether Claude may search the web. Turned off automatically if Claude refuses the search tool. */
    var webSearch: Boolean
        get() = sp.getBoolean("web_search", true)
        set(value) = sp.edit().putBoolean("web_search", value).apply()

    /** Why web search was last turned off or what it last did, for the settings screen. */
    var webSearchNote: String
        get() = sp.getString("web_search_note", "") ?: ""
        set(value) = sp.edit().putString("web_search_note", value).apply()

    /** Package of the maps app navigation opens in; null means automatic. */
    var navigationApp: String?
        get() = sp.getString("navigation_app", null)
        set(value) = sp.edit().putString("navigation_app", value).apply()

    /** When the microphone reopens after an answer: [FOLLOW_ALWAYS], [FOLLOW_QUESTIONS] or [FOLLOW_OFF]. */
    var followUp: String
        get() = sp.getString("follow_up", FOLLOW_ALWAYS) ?: FOLLOW_ALWAYS
        set(value) = sp.edit().putString("follow_up", value).apply()

    /** Which downloadable voice speaks offline: an [OfflineVoice.Option] id. */
    var offlineVoiceName: String
        get() = sp.getString("offline_voice_name", OfflineVoice.DEFAULT) ?: OfflineVoice.DEFAULT
        set(value) = sp.edit().putString("offline_voice_name", value).apply()

    /** Package of the car's speech engine to use; null means the car's default engine. */
    var carVoiceEngine: String?
        get() = sp.getString("car_voice_engine", null)
        set(value) = sp.edit().putString("car_voice_engine", value).apply()

    /** Name of one of that engine's voices; null means its default voice. */
    var carVoiceName: String?
        get() = sp.getString("car_voice_name", null)
        set(value) = sp.edit().putString("car_voice_name", value).apply()

    /** 1 is normal speed. */
    var voiceSpeed: Float
        get() = sp.getFloat("voice_speed", 1f)
        set(value) = sp.edit().putFloat("voice_speed", value).apply()

    /** [Microphone] input key; null means the car's default. */
    var micDevice: String?
        get() = sp.getString("mic_device", null)
        set(value) = sp.edit().putString("mic_device", value).apply()

    var micSource: Int
        get() = sp.getInt("mic_source", Microphone.DEFAULT_SOURCE)
        set(value) = sp.edit().putInt("mic_source", value).apply()

    /** 1 is no boost, 0 is automatic. */
    var micBoost: Float
        get() = sp.getFloat("mic_boost", Microphone.BOOST_OFF)
        set(value) = sp.edit().putFloat("mic_boost", value).apply()

    /** Whether saying "Hey Claude" starts listening, as tapping the floating button does. */
    var wakeWord: Boolean
        get() = sp.getBoolean(KEY_WAKE_WORD, false)
        set(value) = sp.edit().putBoolean(KEY_WAKE_WORD, value).apply()

    /** [WAKE_LOW], [WAKE_NORMAL] or [WAKE_HIGH]. */
    var wakeSensitivity: Int
        get() = sp.getInt(KEY_WAKE_SENSITIVITY, WAKE_NORMAL)
        set(value) = sp.edit().putInt(KEY_WAKE_SENSITIVITY, value).apply()

    /** How sure Vosk must be of each word of the wake phrase. */
    val wakeConfidence: Float
        get() = when (wakeSensitivity) {
            WAKE_LOW -> 0.8f
            WAKE_HIGH -> 0.4f
            else -> 0.6f
        }

    /** Which offline model listens for the wake word: [WAKE_VOSK] or [WAKE_MOONSHINE]. */
    var wakeEngine: String
        get() = sp.getString(KEY_WAKE_ENGINE, WAKE_VOSK) ?: WAKE_VOSK
        set(value) = sp.edit().putString(KEY_WAKE_ENGINE, value).apply()

    /** Spellings Moonshine may give "Claude" that still count; High also takes sound-alikes. */
    val wakeNames: Set<String>
        get() = if (wakeSensitivity == WAKE_HIGH) setOf("claude", "claud", "clawed", "clod", "cloud") else setOf("claude")

    /** Calls [listener] with the key of each setting that changes. Keep a reference to it while registered. */
    fun listen(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        sp.registerOnSharedPreferenceChangeListener(listener)

    fun unlisten(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        sp.unregisterOnSharedPreferenceChangeListener(listener)

    /** Speech services that ignored the sound we recorded for them, so they open the microphone themselves. */
    var micPipeUnsupported: Set<String>
        get() = sp.getStringSet("mic_pipe_unsupported", emptySet()) ?: emptySet()
        set(value) = sp.edit().putStringSet("mic_pipe_unsupported", value).apply()

    companion object {
        const val KEY_WAKE_WORD = "wake_word"
        const val KEY_WAKE_SENSITIVITY = "wake_sensitivity"
        const val KEY_WAKE_ENGINE = "wake_engine"
        const val WAKE_VOSK = "vosk"
        const val WAKE_MOONSHINE = "moonshine"
        const val WAKE_LOW = 0
        const val WAKE_NORMAL = 1
        const val WAKE_HIGH = 2
        /** Settings that change how the microphone is opened. */
        val MIC_KEYS = setOf("mic_device", "mic_source", "mic_boost")
        const val FOLLOW_ALWAYS = "always"
        const val FOLLOW_QUESTIONS = "questions"
        const val FOLLOW_OFF = "off"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        const val MODEL_SONNET = "claude-sonnet-5-5"
        // With a Claude subscription sign-in, only Haiku 4.5 is accepted; the 5.5 models get 429.
        const val MODEL_HAIKU = "claude-haiku-4-5"
        const val MODEL_OPUS = "claude-opus-5-5"
        private val MODELS = setOf(MODEL_SONNET, MODEL_HAIKU, MODEL_OPUS)
        const val VOICE_AUTO = "auto"
        const val VOICE_OFFLINE = "offline"
        const val VOICE_CAR = "car"
        const val VOICE_GOOGLE = "google"
        private const val KEY_GOOGLE_TTS = "google_tts_key"
        private const val KEY_WIREGUARD = "wireguard_config"
        private const val KEY_HOME_ASSISTANT = "home_assistant_token"
        private const val KEY_SPOTIFY_REFRESH = "spotify_refresh_token"
        private const val KEY_SPOTIFY_ACCESS = "spotify_access_token"
        const val LENGTH_SHORT = "short"
        const val LENGTH_NORMAL = "normal"
        const val LENGTH_DETAILED = "detailed"
    }
}

/** AES-GCM with a key that never leaves the Android keystore. */
private class SecretStore(private val sp: SharedPreferences) {
    private val alias = "claude_drive_secret"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    fun put(name: String, value: String?) {
        if (value == null) {
            sp.edit().remove(name).apply()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val stored = b64(cipher.iv) + ":" + b64(ct)
        sp.edit().putString(name, stored).apply()
    }

    fun get(name: String): String? {
        val stored = sp.getString(name, null) ?: return null
        val parts = stored.split(":")
        if (parts.size != 2) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, unb64(parts[0])))
            String(cipher.doFinal(unb64(parts[1])), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
}
