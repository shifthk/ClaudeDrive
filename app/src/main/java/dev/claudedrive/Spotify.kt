package dev.claudedrive

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Spotify's Web API with the driver's own Spotify app (Development Mode) and sign-in (Authorization
 * Code with PKCE, so there is no client secret). Playback commands need Spotify Premium.
 */
class Spotify(private val context: Context) {

    private val prefs = Prefs(context)

    class SpotifyException(message: String) : IOException(message)

    /** Signed in to Spotify in Claude Drive itself. */
    val signedIn get() = prefs.spotifyClientId != null && prefs.spotifyRefreshToken != null

    /** Claude can control Spotify: signed in here, or through Car Maps' sign-in when it allows control. */
    val connected get() = signedIn || SpotifyShare.carMapsStatus(context)?.canControl == true

    /** What this app's own sign-in may do; every sign-in here asks for all of [SCOPES]. */
    private val scope get() = prefs.spotifyScope ?: SCOPES

    // ---- Sign-in ----

    /** The address to open for sign-in; remembers the PKCE verifier for [finishSignIn]. */
    fun signInUrl(clientId: String): String {
        val verifier = randomString(64)
        val state = randomString(16)
        prefs.spotifyVerifier = verifier
        prefs.spotifyState = state
        val challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        return Uri.parse(AUTHORIZE_URL).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("state", state)
            .build().toString()
    }

    /** Exchanges the code Spotify sent to [REDIRECT_URI]; returns the account's display name. */
    suspend fun finishSignIn(redirect: Uri): String = withContext(Dispatchers.IO) {
        redirect.getQueryParameter("error")?.let {
            throw SpotifyException(if (it == "access_denied") "Spotify access wasn't allowed" else "Spotify said: $it")
        }
        val code = redirect.getQueryParameter("code") ?: throw SpotifyException("Spotify didn't send a code")
        if (redirect.getQueryParameter("state") != prefs.spotifyState) throw SpotifyException("The sign-in expired. Try again.")
        val clientId = prefs.spotifyClientId ?: throw SpotifyException("Add your Spotify Client ID first")
        val verifier = prefs.spotifyVerifier ?: throw SpotifyException("The sign-in expired. Try again.")
        tokenRequest(
            FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", REDIRECT_URI)
                .add("client_id", clientId)
                .add("code_verifier", verifier)
                .build()
        )
        prefs.spotifyVerifier = null
        prefs.spotifyState = null
        val me = JSONObject(call("GET", "/me"))
        me.optString("display_name").ifEmpty { me.optString("id") }.also { prefs.spotifyUser = it }
    }

    fun signOut() {
        prefs.spotifyRefreshToken = null
        prefs.spotifyAccessToken = null
        prefs.spotifyUser = null
        prefs.spotifyScope = null
    }

    // ---- Sharing with Car Maps (see SpotifyShare) ----

    fun shareStatus() = Bundle().apply {
        putBoolean(SpotifyShare.KEY_SIGNED_IN, signedIn)
        if (signedIn) {
            putString(SpotifyShare.KEY_SCOPE, scope)
            putString(SpotifyShare.KEY_USER, prefs.spotifyUser)
        }
    }

    /** An access token from this app's own sign-in; a token borrowed from Car Maps is never passed on. */
    fun lend(refresh: Boolean) = Bundle().apply {
        putBoolean(SpotifyShare.KEY_SIGNED_IN, signedIn)
        if (!signedIn) {
            putString(SpotifyShare.KEY_ERROR, "Claude Drive isn't signed in to Spotify")
            return@apply
        }
        try {
            putString(SpotifyShare.KEY_ACCESS_TOKEN, accessToken(forceRefresh = refresh))
            putLong(SpotifyShare.KEY_EXPIRES_AT, prefs.spotifyTokenExpiry)
            putString(SpotifyShare.KEY_SCOPE, scope)
            putString(SpotifyShare.KEY_USER, prefs.spotifyUser)
        } catch (e: IOException) {
            putString(SpotifyShare.KEY_ERROR, e.message ?: "Couldn't reach Spotify")
        }
    }

    private fun borrowedToken(forceRefresh: Boolean): String {
        borrowed?.takeIf { !forceRefresh && System.currentTimeMillis() < it.expiresAt }?.let { return it.accessToken }
        return SpotifyShare.carMapsToken(context, forceRefresh).also { borrowed = it }.accessToken
    }

    private fun tokenRequest(form: FormBody) {
        val request = Request.Builder().url(TOKEN_URL).post(form).build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (!response.isSuccessful) {
                if (json.optString("error") == "invalid_grant") {
                    signOut()
                    throw SpotifyException("Spotify's sign-in has expired. Connect Spotify again in Claude Drive's settings")
                }
                throw SpotifyException("Spotify sign-in failed (${response.code}): ${json.optString("error_description").ifEmpty { text.take(120) }}")
            }
            prefs.spotifyAccessToken = json.getString("access_token")
            prefs.spotifyTokenExpiry = System.currentTimeMillis() + json.optLong("expires_in", 3600) * 1000 - 60_000
            // Spotify sometimes sends no new refresh token; the old one stays valid then.
            json.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { prefs.spotifyRefreshToken = it }
            json.optString("scope").takeIf { it.isNotEmpty() }?.let { prefs.spotifyScope = it }
        }
    }

    /**
     * One at a time across the app: Spotify may replace the refresh token on each use, so two
     * refreshes at once (Claude and Car Maps asking together) could leave a used one behind.
     */
    private fun accessToken(forceRefresh: Boolean = false): String = synchronized(TOKEN_LOCK) {
        if (!signedIn) return borrowedToken(forceRefresh)
        val token = prefs.spotifyAccessToken
        if (!forceRefresh && token != null && System.currentTimeMillis() < prefs.spotifyTokenExpiry) return token
        val refresh = prefs.spotifyRefreshToken ?: throw SpotifyException("Spotify isn't connected. Connect it in Claude Drive's settings")
        val clientId = prefs.spotifyClientId ?: throw SpotifyException("Spotify isn't connected")
        tokenRequest(
            FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refresh)
                .add("client_id", clientId)
                .build()
        )
        return prefs.spotifyAccessToken!!
    }

    // ---- Web API ----

    /** Returns the body ("" when there is none). Throws [SpotifyException] with a message for Claude. */
    private fun call(method: String, path: String, query: Map<String, String> = emptyMap(), body: JSONObject? = null): String {
        var retried = false
        while (true) {
            val url = (API + path).toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
            val requestBody = when {
                body != null -> body.toString().toRequestBody(JSON)
                method == "GET" -> null
                else -> ByteArray(0).toRequestBody(null)
            }
            val request = Request.Builder().url(url)
                .header("Authorization", "Bearer " + accessToken(forceRefresh = retried))
                .method(method, requestBody)
                .build()
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) return text
                if (response.code == 401 && !retried) {
                    retried = true
                    return@use
                }
                throw SpotifyException(errorMessage(response.code, text))
            }
        }
    }

    private suspend fun api(method: String, path: String, query: Map<String, String> = emptyMap(), body: JSONObject? = null) =
        withContext(Dispatchers.IO) { call(method, path, query, body) }

    /** What's playing and where, or null when nothing is. */
    suspend fun nowPlaying(): JSONObject? {
        val text = api("GET", "/me/player")
        if (text.isBlank()) return null
        return describePlayer(JSONObject(text))
    }

    suspend fun devices(): List<JSONObject> {
        val list = JSONObject(api("GET", "/me/player/devices")).optJSONArray("devices") ?: JSONArray()
        return (0 until list.length()).map { list.getJSONObject(it) }.filter { !it.optBoolean("is_restricted") }
    }

    /**
     * Runs a player command; when no device is active, sends it to the best available device, and
     * when there is none, opens Spotify on this car and waits for it to appear.
     */
    private suspend fun onDevice(command: suspend (deviceId: String?) -> Unit) {
        try {
            command(null)
            return
        } catch (e: SpotifyException) {
            if (!(e.message ?: "").startsWith(NO_DEVICE)) throw e
        }
        var device = pickDevice(devices())
        if (device == null && openSpotifyApp()) {
            for (i in 0 until 10) {
                delay(800)
                device = pickDevice(devices())
                if (device != null) break
            }
        }
        device ?: throw SpotifyException("Spotify isn't open on any device. Open Spotify in the car or on the driver's phone, then try again")
        command(device.getString("id"))
    }

    private fun pickDevice(devices: List<JSONObject>): JSONObject? =
        devices.firstOrNull { it.optBoolean("is_active") }
            ?: devices.firstOrNull { it.optString("type").equals("Automobile", true) }
            ?: devices.firstOrNull { it.optString("name").equals(android.os.Build.MODEL, true) }
            ?: devices.firstOrNull { it.optString("type").equals("Smartphone", true) }
            ?: devices.firstOrNull()

    private fun openSpotifyApp(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(SPOTIFY_PACKAGE) ?: return false
        return runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    private fun deviceQuery(id: String?) = if (id != null) mapOf("device_id" to id) else emptyMap()

    suspend fun resume() = onDevice { api("PUT", "/me/player/play", deviceQuery(it)) }
    suspend fun pause() = onDevice { api("PUT", "/me/player/pause", deviceQuery(it)) }
    suspend fun next() = onDevice { api("POST", "/me/player/next", deviceQuery(it)) }
    suspend fun previous() = onDevice { api("POST", "/me/player/previous", deviceQuery(it)) }
    suspend fun shuffle(on: Boolean) = onDevice { api("PUT", "/me/player/shuffle", deviceQuery(it) + ("state" to on.toString())) }
    suspend fun repeat(mode: String) = onDevice { api("PUT", "/me/player/repeat", deviceQuery(it) + ("state" to mode)) }
    suspend fun volume(percent: Int) =
        onDevice { api("PUT", "/me/player/volume", deviceQuery(it) + ("volume_percent" to percent.coerceIn(0, 100).toString())) }

    /** Plays a search result, one of the driver's playlists, or their Liked Songs. Returns what started. */
    suspend fun play(query: String?, type: String): String {
        val (body, label) = when (type) {
            "liked_songs" -> {
                val items = JSONObject(api("GET", "/me/tracks", mapOf("limit" to "50"))).optJSONArray("items") ?: JSONArray()
                val uris = JSONArray()
                for (i in 0 until items.length()) items.getJSONObject(i).optJSONObject("track")?.optString("uri")?.let { uris.put(it) }
                if (uris.length() == 0) throw SpotifyException("The driver has no Liked Songs")
                JSONObject().put("uris", uris) to "the driver's Liked Songs (${uris.length()} most recent)"
            }
            "my_playlist" -> {
                val playlist = findMyPlaylist(query.orEmpty())
                    ?: throw SpotifyException("None of the driver's playlists is called \"$query\". Their playlists: " + myPlaylistNames().take(15).joinToString(", "))
                JSONObject().put("context_uri", playlist.getString("uri")) to "the playlist ${playlist.optString("name")}"
            }
            else -> {
                if (query.isNullOrBlank()) throw SpotifyException("Say what to play")
                val item = search(query, type).firstOrNull() ?: throw SpotifyException("Spotify found no $type for \"$query\"")
                val uri = item.getString("uri")
                val body = if (type == "track") JSONObject().put("uris", JSONArray().put(uri)) else JSONObject().put("context_uri", uri)
                body to describeItem(item, type)
            }
        }
        onDevice { api("PUT", "/me/player/play", deviceQuery(it), body) }
        return label
    }

    /** Adds the best matching track to the queue; returns its description. */
    suspend fun queue(query: String): String {
        val item = search(query, "track").firstOrNull() ?: throw SpotifyException("Spotify found no song for \"$query\"")
        onDevice { api("POST", "/me/player/queue", deviceQuery(it) + ("uri" to item.getString("uri"))) }
        return describeItem(item, "track")
    }

    /** Saves the current track to Liked Songs; returns its description. */
    suspend fun likeCurrent(): String {
        val player = JSONObject(api("GET", "/me/player").ifBlank { throw SpotifyException("Nothing is playing on Spotify") })
        val item = player.optJSONObject("item") ?: throw SpotifyException("Nothing is playing on Spotify")
        api("PUT", "/me/library", mapOf("uris" to item.getString("uri")))
        return describeItem(item, "track")
    }

    private suspend fun search(query: String, type: String): List<JSONObject> {
        val json = JSONObject(api("GET", "/search", mapOf("q" to query, "type" to type, "limit" to "5")))
        val items = json.optJSONObject(type + "s")?.optJSONArray("items") ?: JSONArray()
        // Spotify can return null entries in playlist results.
        return (0 until items.length()).mapNotNull { items.optJSONObject(it) }
    }

    private suspend fun myPlaylists(): List<JSONObject> {
        val all = mutableListOf<JSONObject>()
        var offset = 0
        while (offset < 200) {
            val page = JSONObject(api("GET", "/me/playlists", mapOf("limit" to "50", "offset" to offset.toString())))
            val items = page.optJSONArray("items") ?: break
            (0 until items.length()).mapNotNullTo(all) { items.optJSONObject(it) }
            if (page.isNull("next") || items.length() == 0) break
            offset += 50
        }
        return all
    }

    private suspend fun myPlaylistNames() = myPlaylists().map { it.optString("name") }

    private suspend fun findMyPlaylist(name: String): JSONObject? = bestPlaylist(myPlaylists(), name)

    companion object {
        /** Must be registered exactly like this in the driver's Spotify app. */
        const val REDIRECT_URI = "http://127.0.0.1:8888/callback"
        const val DASHBOARD = "developer.spotify.com/dashboard"
        const val SPOTIFY_PACKAGE = "com.spotify.music"
        private const val AUTHORIZE_URL = "https://accounts.spotify.com/authorize"
        private const val TOKEN_URL = "https://accounts.spotify.com/api/token"
        private const val API = "https://api.spotify.com/v1"
        private const val SCOPES = "user-read-playback-state user-modify-playback-state user-read-currently-playing " +
            "playlist-read-private playlist-read-collaborative user-library-read user-library-modify"
        private val TOKEN_LOCK = Any()

        /** The last token borrowed from Car Maps, until it runs out. */
        @Volatile
        private var borrowed: SpotifyShare.Token? = null

        private const val NO_DEVICE = "No active Spotify device"
        private val JSON = "application/json".toMediaType()

        private val http = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        internal fun errorMessage(code: Int, body: String): String {
            val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
            val reason = error?.optString("reason").orEmpty()
            val message = error?.optString("message").orEmpty()
            return when {
                reason == "NO_ACTIVE_DEVICE" || (code == 404 && message.contains("device", true)) -> NO_DEVICE
                reason == "PREMIUM_REQUIRED" || message.contains("premium", true) ->
                    "Spotify only lets Premium accounts control playback"
                code == 403 && message.contains("not be registered", true) || message.contains("user may not be registered", true) ->
                    "This Spotify account isn't added as a user of the driver's Spotify app (User Management in Spotify's developer dashboard)"
                code == 429 -> "Spotify asked to slow down. Try again in a minute"
                message.isNotEmpty() -> "Spotify: $message"
                else -> "Spotify answered with error $code"
            }
        }

        /** The driver's playlist whose name matches [name] best, ignoring case and punctuation. */
        internal fun bestPlaylist(playlists: List<JSONObject>, name: String): JSONObject? {
            fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), "").replace(Regex("\\s+"), " ").trim()
            val want = norm(name).removeSuffix(" playlist").trim()
            if (want.isEmpty()) return null
            val named = playlists.map { it to norm(it.optString("name")) }
            return named.firstOrNull { it.second == want }?.first
                ?: named.firstOrNull { it.second.startsWith(want) || want.startsWith(it.second) && it.second.isNotEmpty() }?.first
                ?: named.firstOrNull { it.second.contains(want) }?.first
                ?: named.firstOrNull { (_, n) -> want.split(" ").all { it in n.split(" ") } }?.first
        }

        internal fun describeItem(item: JSONObject, type: String): String {
            val name = item.optString("name")
            val artists = item.optJSONArray("artists")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("name") } }
                .orEmpty().joinToString(", ")
            return when (type) {
                "track" -> "\"$name\" by $artists"
                "album" -> "the album \"$name\" by $artists"
                "artist" -> "songs by $name"
                "playlist" -> "the playlist \"$name\"" + (item.optJSONObject("owner")?.optString("display_name")?.let { " by $it" } ?: "")
                "show" -> "the podcast \"$name\""
                else -> name
            }
        }

        internal fun describePlayer(player: JSONObject): JSONObject {
            val out = JSONObject().put("is_playing", player.optBoolean("is_playing"))
            player.optJSONObject("item")?.let { item ->
                out.put("title", item.optString("name"))
                item.optJSONArray("artists")?.let { a ->
                    out.put("artists", (0 until a.length()).joinToString(", ") { a.getJSONObject(it).optString("name") })
                }
                item.optJSONObject("album")?.let { out.put("album", it.optString("name")) }
                item.optJSONObject("show")?.let { out.put("podcast", it.optString("name")) }
                out.put("position_s", player.optLong("progress_ms") / 1000)
                out.put("length_s", item.optLong("duration_ms") / 1000)
            }
            player.optJSONObject("device")?.let { d ->
                out.put("device", d.optString("name"))
                if (!d.isNull("volume_percent")) out.put("volume_percent", d.optInt("volume_percent"))
            }
            out.put("shuffle", player.optBoolean("shuffle_state"))
            out.put("repeat", player.optString("repeat_state"))
            return out
        }

        private fun randomString(bytes: Int): String = b64url(ByteArray(bytes).also { SecureRandom().nextBytes(it) })

        private fun b64url(bytes: ByteArray): String =
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }
}
