package dev.claudedrive

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Spotify's sign-in page inside the app, so no browser is needed in the car. Spotify sends the
 * result to [Spotify.REDIRECT_URI], which is caught here instead of being loaded.
 */
class SpotifyLoginActivity : AppCompatActivity() {

    private lateinit var spotify: Spotify
    private var handled = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        spotify = Spotify(this)
        val clientId = Prefs(this).spotifyClientId ?: return finish()
        val web = WebView(this)
        setContentView(web)
        CookieManager.getInstance().setAcceptCookie(true)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // Some sign-in pages refuse embedded browsers that say so.
        web.settings.userAgentString = web.settings.userAgentString.replace("; wv", "")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                catchRedirect(request.url)

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (catchRedirect(Uri.parse(url))) view.stopLoading()
            }
        }
        web.loadUrl(spotify.signInUrl(clientId))
    }

    private fun catchRedirect(url: Uri): Boolean {
        if (!url.toString().startsWith(Spotify.REDIRECT_URI)) return false
        if (handled) return true
        handled = true
        lifecycleScope.launch {
            try {
                val name = spotify.finishSignIn(url)
                Toast.makeText(this@SpotifyLoginActivity, "Spotify connected: $name", Toast.LENGTH_LONG).show()
                finish()
            } catch (e: Exception) {
                AlertDialog.Builder(this@SpotifyLoginActivity)
                    .setTitle("Couldn't connect Spotify")
                    .setMessage(e.message ?: e.javaClass.simpleName)
                    .setPositiveButton("OK") { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                    .show()
            }
        }
        return true
    }
}
