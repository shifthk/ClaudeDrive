package dev.claudedrive

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

/**
 * Shares one Spotify sign-in between Claude Drive and Car Maps, so signing in to either app is enough.
 *
 * Each app answers through a content provider, only to apps signed with the same certificate (the
 * driver's own apps), and lends a short-lived access token, never the refresh token. Only the app
 * that signed in refreshes it, so the two never use up each other's refresh tokens.
 */
object SpotifyShare {
    const val AUTHORITY = "dev.claudedrive.spotify"
    const val CAR_MAPS_AUTHORITY = "com.carmaps.spotify"

    const val METHOD_STATUS = "status"
    const val METHOD_TOKEN = "token"
    const val ARG_REFRESH = "refresh"

    const val KEY_SIGNED_IN = "signed_in"
    const val KEY_ACCESS_TOKEN = "access_token"
    const val KEY_EXPIRES_AT = "expires_at"
    const val KEY_SCOPE = "scope"
    const val KEY_USER = "user"
    const val KEY_ERROR = "error"

    private const val CONTROL_SCOPE = "user-modify-playback-state"

    /** Car Maps' sign-in, without a token. */
    data class Status(val signedIn: Boolean, val scope: String, val user: String?) {
        /** Car Maps sign-ins from before version 2.24 can only read what's playing. */
        val canControl get() = signedIn && canControl(scope)
    }

    class Token(val accessToken: String, val expiresAt: Long)

    fun canControl(scope: String) = scope.split(' ').contains(CONTROL_SCOPE)

    /** Null when Car Maps isn't installed, is too old to share, or isn't signed like this app. */
    fun carMapsStatus(context: Context): Status? {
        val b = callCarMaps(context, METHOD_STATUS, null) ?: return null
        return Status(b.getBoolean(KEY_SIGNED_IN), b.getString(KEY_SCOPE).orEmpty(), b.getString(KEY_USER))
    }

    /** An access token from Car Maps' sign-in. Throws [Spotify.SpotifyException] with a message for Claude. */
    fun carMapsToken(context: Context, refresh: Boolean): Token {
        val b = callCarMaps(context, METHOD_TOKEN, if (refresh) ARG_REFRESH else null)
            ?: throw Spotify.SpotifyException("Spotify isn't connected. Connect it in Claude Drive's settings")
        b.getString(KEY_ERROR)?.let { throw Spotify.SpotifyException(it) }
        val token = b.getString(KEY_ACCESS_TOKEN)
            ?: throw Spotify.SpotifyException("Car Maps didn't hand over its Spotify sign-in")
        return Token(token, b.getLong(KEY_EXPIRES_AT))
    }

    private fun callCarMaps(context: Context, method: String, arg: String?): Bundle? = try {
        context.contentResolver.call(Uri.parse("content://$CAR_MAPS_AUTHORITY"), method, arg, null)
    } catch (e: Exception) {
        // Not installed, an older version without sharing, or signed with another key.
        null
    }

    /** Whether the calling app may borrow the sign-in: this app, or one signed with the same certificate. */
    internal fun callerAllowed(context: Context): Boolean {
        val uid = Binder.getCallingUid()
        return uid == Process.myUid() ||
            context.packageManager.checkSignatures(uid, Process.myUid()) == PackageManager.SIGNATURE_MATCH
    }
}

/** Lends Claude Drive's own Spotify sign-in to Car Maps. Runs on a binder thread, so network work is fine. */
class SpotifyShareProvider : ContentProvider() {

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val context = context ?: return null
        if (!SpotifyShare.callerAllowed(context)) throw SecurityException("Only the driver's own apps can use this")
        val spotify = Spotify(context)
        return when (method) {
            SpotifyShare.METHOD_STATUS -> spotify.shareStatus()
            SpotifyShare.METHOD_TOKEN -> spotify.lend(refresh = arg == SpotifyShare.ARG_REFRESH)
            else -> null
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
