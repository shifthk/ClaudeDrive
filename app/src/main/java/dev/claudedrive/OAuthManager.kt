package dev.claudedrive

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

class OAuthManager(private val prefs: Prefs) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private var codeVerifier: String? = null

    fun generateAuthUrl(): String {
        val verifier = generateVerifier()
        codeVerifier = verifier
        prefs.oauthCodeVerifier = verifier
        val challenge = generateChallenge(verifier)

        return "$AUTHORIZE_URL?" +
            "code=true" +
            "&client_id=$CLIENT_ID" +
            "&response_type=code" +
            "&redirect_uri=${android.net.Uri.encode(REDIRECT_URI)}" +
            "&scope=${android.net.Uri.encode(SCOPES)}" +
            "&code_challenge=$challenge" +
            "&code_challenge_method=S256" +
            "&state=$verifier"
    }

    fun parseCode(input: String): String {
        val trimmed = input.trim()
        if (trimmed.contains("code=")) {
            val uri = android.net.Uri.parse(trimmed)
            return uri.getQueryParameter("code") ?: trimmed
        }
        if (trimmed.contains("#")) {
            return trimmed.substringBefore("#")
        }
        return trimmed
    }

    suspend fun exchangeCode(code: String): TokenResult = withContext(Dispatchers.IO) {
        val verifier = codeVerifier ?: prefs.oauthCodeVerifier
        if (verifier.isNullOrBlank()) {
            return@withContext TokenResult.Error("OAuth session expired. Start the login again.")
        }
        try {
            val body = JSONObject().apply {
                put("grant_type", "authorization_code")
                put("code", code)
                put("state", verifier)
                put("redirect_uri", REDIRECT_URI)
                put("client_id", CLIENT_ID)
                put("code_verifier", verifier)
            }
            val request = Request.Builder()
                .url(TOKEN_URL)
                .header("Content-Type", "application/json")
                .header("User-Agent", USER_AGENT)
                .post(body.toString().toRequestBody(JSON_TYPE))
                .build()
            val response = http.newCall(request).execute()
            response.use { resp ->
                val respBody = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Token exchange failed ${resp.code}: $respBody")
                    return@withContext TokenResult.Error("Login failed (${resp.code}). Try again.")
                }
                val json = JSONObject(respBody)
                val accessToken = json.getString("access_token")
                val refreshToken = json.optString("refresh_token", "")
                val expiresIn = json.optLong("expires_in", 28800)

                prefs.accessToken = accessToken
                prefs.refreshToken = refreshToken
                prefs.tokenExpiresAt = System.currentTimeMillis() / 1000 + expiresIn
                prefs.oauthCodeVerifier = null
                codeVerifier = null

                TokenResult.Success(accessToken)
            }
        } catch (e: IOException) {
            Log.w(TAG, "Token exchange failed", e)
            TokenResult.Error("Can't reach Anthropic. Check your connection.")
        } catch (e: Exception) {
            Log.w(TAG, "Token exchange failed", e)
            TokenResult.Error("Login failed: ${e.message}")
        }
    }

    suspend fun getValidToken(): String? {
        val token = prefs.accessToken
        if (token.isNullOrBlank()) return null

        val expiresAt = prefs.tokenExpiresAt
        val now = System.currentTimeMillis() / 1000
        if (now < expiresAt - 600) return token

        return refreshAccessToken() ?: token
    }

    private suspend fun refreshAccessToken(): String? = withContext(Dispatchers.IO) {
        val refresh = prefs.refreshToken
        if (refresh.isNullOrBlank()) return@withContext null
        try {
            val body = JSONObject().apply {
                put("grant_type", "refresh_token")
                put("refresh_token", refresh)
                put("client_id", CLIENT_ID)
            }
            val request = Request.Builder()
                .url(TOKEN_URL)
                .header("Content-Type", "application/json")
                .header("User-Agent", USER_AGENT)
                .post(body.toString().toRequestBody(JSON_TYPE))
                .build()
            val response = http.newCall(request).execute()
            response.use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Token refresh failed: ${resp.code}")
                    return@withContext null
                }
                val json = JSONObject(resp.body?.string() ?: "{}")
                val newAccess = json.getString("access_token")
                val newRefresh = json.optString("refresh_token", refresh)
                val expiresIn = json.optLong("expires_in", 28800)

                prefs.accessToken = newAccess
                prefs.refreshToken = newRefresh
                prefs.tokenExpiresAt = System.currentTimeMillis() / 1000 + expiresIn
                newAccess
            }
        } catch (e: Exception) {
            Log.w(TAG, "Token refresh failed", e)
            null
        }
    }

    private fun generateVerifier(): String {
        val bytes = ByteArray(96)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            .take(128)
    }

    private fun generateChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    sealed class TokenResult {
        data class Success(val token: String) : TokenResult()
        data class Error(val message: String) : TokenResult()
    }

    companion object {
        private const val TAG = "OAuthManager"
        private const val CLIENT_ID = "9d1c250a-e61b-44d9-88ed-5944d1962f5e"
        private const val AUTHORIZE_URL = "https://claude.ai/oauth/authorize"
        private const val TOKEN_URL = "https://api.anthropic.com/v1/oauth/token"
        private const val REDIRECT_URI = "https://console.anthropic.com/oauth/code/callback"
        private const val SCOPES = "org:create_api_key user:profile user:inference"
        const val BETA_FLAGS = "claude-code-20250219,oauth-2025-04-20"
        const val USER_AGENT = "claude-cli/2.1.2 (external, cli)"
        private val JSON_TYPE = "application/json".toMediaType()
    }
}
