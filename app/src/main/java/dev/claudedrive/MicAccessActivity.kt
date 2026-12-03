package dev.claudedrive

import android.app.Activity
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * An invisible screen that closes as soon as it opens. While it is in front, Android counts the app
 * as in use, so the service may use the microphone again after Android restarted it in the
 * background (when it hands the app silence, or refuses the microphone outright).
 */
class MicAccessActivity : Activity() {
    override fun onResume() {
        super.onResume()
        runCatching {
            ContextCompat.startForegroundService(
                this, Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_REGAIN_MIC),
            )
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
