package dev.claudedrive

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class LoginActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var oauth: OAuthManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = Prefs(this)
        oauth = OAuthManager(prefs)

        if (prefs.isLoggedIn) {
            openMain()
            return
        }

        setContentView(R.layout.activity_login)

        val orbDot = findViewById<View>(R.id.orbDot)
        val signInBtn = findViewById<Button>(R.id.signInButton)
        val codeSection = findViewById<LinearLayout>(R.id.codeSection)
        val codeInput = findViewById<EditText>(R.id.codeInput)
        val connectBtn = findViewById<Button>(R.id.connectButton)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val status = findViewById<TextView>(R.id.statusText)

        val pulse = ObjectAnimator.ofPropertyValuesHolder(
            orbDot,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.12f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.12f),
        ).apply {
            duration = 1800
            repeatMode = ObjectAnimator.REVERSE
            repeatCount = ObjectAnimator.INFINITE
            interpolator = OvershootInterpolator(1.5f)
        }
        pulse.start()

        signInBtn.setOnClickListener {
            val url = oauth.generateAuthUrl()
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            codeSection.isVisible = true
            status.text = "After approving, copy the code shown and paste it here."
            status.setTextColor(getColor(R.color.text_muted))
        }

        connectBtn.setOnClickListener {
            val raw = codeInput.text.toString().trim()
            if (raw.isEmpty()) {
                status.text = "Paste the authorization code first."
                status.setTextColor(getColor(R.color.clay_soft))
                return@setOnClickListener
            }
            connectBtn.isEnabled = false
            signInBtn.isEnabled = false
            progress.isVisible = true
            status.text = "Signing in…"
            status.setTextColor(getColor(R.color.text_muted))

            val code = oauth.parseCode(raw)
            lifecycleScope.launch {
                when (val result = oauth.exchangeCode(code)) {
                    is OAuthManager.TokenResult.Success -> {
                        status.text = "Signed in ✓"
                        status.setTextColor(getColor(R.color.ok))
                        connectBtn.postDelayed({ openMain() }, 600)
                    }
                    is OAuthManager.TokenResult.Error -> {
                        status.text = result.message
                        status.setTextColor(getColor(R.color.clay_soft))
                        connectBtn.isEnabled = true
                        signInBtn.isEnabled = true
                        progress.isVisible = false
                    }
                }
            }
        }
    }

    private fun openMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
