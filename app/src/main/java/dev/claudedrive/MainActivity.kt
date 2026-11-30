package dev.claudedrive

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import dev.claudedrive.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var car: CarState

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        car = CarState(this)

        b.toggleOverlay.setOnClickListener { toggleOverlay() }
        b.permOverlay.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        b.permMic.setOnClickListener { request(Manifest.permission.RECORD_AUDIO) }
        b.permLocation.setOnClickListener {
            request(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        b.permCar.setOnClickListener { request(*CAR_PERMISSIONS) }
        b.carRow.isVisible = car.isAutomotive
        b.speechServiceButton.setOnClickListener { pickSpeechService() }
        b.moonshineDownload.setOnClickListener {
            MoonshineModel.download(this)
            refreshModels()
        }
        b.voskDownload.setOnClickListener {
            VoskModel.download(this)
            refreshModels()
        }

        b.signOut.setOnClickListener {
            prefs.clearAuth()
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
        }

        when (prefs.model) {
            Prefs.MODEL_HAIKU -> b.modelHaiku.isChecked = true
            Prefs.MODEL_OPUS -> b.modelOpus.isChecked = true
            else -> b.modelSonnet.isChecked = true
        }
        b.modelGroup.setOnCheckedChangeListener { _, id ->
            prefs.model = when (id) {
                b.modelHaiku.id -> Prefs.MODEL_HAIKU
                b.modelOpus.id -> Prefs.MODEL_OPUS
                else -> Prefs.MODEL_SONNET
            }
        }

        when (prefs.answerLength) {
            Prefs.LENGTH_NORMAL -> b.lengthNormal.isChecked = true
            Prefs.LENGTH_DETAILED -> b.lengthDetailed.isChecked = true
            else -> b.lengthShort.isChecked = true
        }
        b.lengthGroup.setOnCheckedChangeListener { _, id ->
            prefs.answerLength = when (id) {
                b.lengthNormal.id -> Prefs.LENGTH_NORMAL
                b.lengthDetailed.id -> Prefs.LENGTH_DETAILED
                else -> Prefs.LENGTH_SHORT
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun toggleOverlay() {
        if (OverlayService.running) {
            OverlayService.stop(this)
            b.root.postDelayed({ refresh() }, 300)
            return
        }
        when {
            !Settings.canDrawOverlays(this) ->
                b.overlayStatus.text = "First allow Claude Drive to show over other apps."
            !granted(Manifest.permission.RECORD_AUDIO) ->
                b.overlayStatus.text = "First allow microphone access."
            !prefs.isLoggedIn ->
                b.overlayStatus.text = "First sign in with your Claude account."
            else -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !granted(Manifest.permission.POST_NOTIFICATIONS)
                ) {
                    request(Manifest.permission.POST_NOTIFICATIONS)
                }
                OverlayService.start(this)
                b.root.postDelayed({ refresh() }, 300)
            }
        }
    }

    private fun refresh() {
        val running = OverlayService.running
        b.toggleOverlay.text = if (running) "Hide floating button" else "Show floating button"
        if (running) {
            b.overlayStatus.text = "On. Tap it to ask, drag it to move, long-press it to open this screen."
        } else if (b.overlayStatus.text.isNullOrEmpty() || b.overlayStatus.text.startsWith("On.")) {
            b.overlayStatus.text = "Off."
        }

        setPermButton(b.permOverlay, Settings.canDrawOverlays(this))
        setPermButton(b.permMic, granted(Manifest.permission.RECORD_AUDIO))
        setPermButton(
            b.permLocation,
            granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION),
        )
        setPermButton(b.permCar, CAR_PERMISSIONS.all { granted(it) })

        val available = if (SpeechRecognizer.isRecognitionAvailable(this)) {
            "Car speech services: found."
        } else {
            "Car speech services: none found. Use offline speech."
        }
        val services = VoiceInput.installedServices(this)
        fun name(key: String?): String? = when (key) {
            VoiceInput.MOONSHINE -> "Moonshine (offline)"
            VoiceInput.VOSK -> "Vosk (offline)"
            else -> services.firstOrNull { it.component.flattenToString() == key }?.toString()
        }
        b.speechServiceButton.text = "Speech service: ${name(prefs.speechService)?.substringBefore(" (") ?: "Automatic"}"
        val lastGood = name(prefs.lastWorkingSpeechService)
        refreshModels()
        val installed = services.map { "• $it" }.ifEmpty { listOf("• none") }.joinToString("\n")
        val lastError = prefs.lastSpeechError.ifEmpty { "none yet" }
        b.speechStatus.text = "$available\n\n" +
            "Last service that worked: ${lastGood ?: "none yet"}\n" +
            "Car's default: ${VoiceInput.defaultService(this)}\n\n" +
            "Installed speech services:\n$installed\n\n" +
            "Last speech error:\n$lastError"

        b.accountStatus.text = if (prefs.isLoggedIn) "Signed in to Claude." else "Not signed in."
        b.lastExchange.text = prefs.lastExchange.ifEmpty { "Nothing yet. Tap the floating button and ask something." }
    }

    private fun pickSpeechService() {
        val services = VoiceInput.installedServices(this)
        val keys = listOf(null, VoiceInput.MOONSHINE, VoiceInput.VOSK) + services.map { it.component.flattenToString() }
        val labels = listOf(
            "Automatic (try each until one works)",
            "Moonshine (offline, English, most accurate)",
            "Vosk (offline, English, smaller download)",
        ) + services.map { it.toString() }
        AlertDialog.Builder(this)
            .setTitle("Speech service")
            .setSingleChoiceItems(labels.toTypedArray(), keys.indexOf(prefs.speechService).coerceAtLeast(0)) { dialog, which ->
                prefs.speechService = keys[which]
                when (keys[which]) {
                    VoiceInput.MOONSHINE -> MoonshineModel.download(this)
                    VoiceInput.VOSK -> VoskModel.download(this)
                }
                dialog.dismiss()
                refresh()
            }
            .show()
    }

    private val modelTick = Runnable { refreshModels() }

    private fun refreshModels() {
        b.root.removeCallbacks(modelTick)
        val moonshine = MoonshineModel.state(this)
        val vosk = VoskModel.state(this)
        showModel(b.moonshineStatus, b.moonshineDownload, "Moonshine", moonshine, MoonshineModel.DESCRIPTION)
        showModel(b.voskStatus, b.voskDownload, "Vosk", vosk, VoskModel.DESCRIPTION)
        if (moonshine.isBusy || vosk.isBusy) b.root.postDelayed(modelTick, 500)
    }

    private fun showModel(status: TextView, button: Button, name: String, state: ModelState, size: String) {
        status.text = "$name offline speech: " + when (state) {
            ModelState.NotDownloaded -> "not downloaded ($size)"
            is ModelState.Downloading -> "downloading ${state.percent}%"
            ModelState.Unpacking -> "unpacking"
            ModelState.Ready -> "ready"
            is ModelState.Failed -> state.message
        }
        button.isVisible = state == ModelState.NotDownloaded || state is ModelState.Failed
        button.text = if (state is ModelState.Failed) "Retry" else "Download"
    }

    override fun onPause() {
        super.onPause()
        b.root.removeCallbacks(modelTick)
    }

    private fun setPermButton(button: Button, isGranted: Boolean) {
        button.text = if (isGranted) "Allowed" else "Allow"
        button.isEnabled = !isGranted
        button.alpha = if (isGranted) 0.55f else 1f
    }

    private fun request(vararg permissions: String) = permissionLauncher.launch(arrayOf(*permissions))

    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    companion object {
        private val CAR_PERMISSIONS = arrayOf(
            "android.car.permission.CAR_ENERGY",
            "android.car.permission.CAR_SPEED",
        )
    }
}
