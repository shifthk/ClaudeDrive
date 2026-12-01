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
import android.widget.EditText
import android.widget.LinearLayout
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
        b.offlineVoiceDownload.setOnClickListener {
            OfflineVoice.download(this)
            refreshModels()
        }
        b.voiceButton.setOnClickListener { pickVoice() }
        b.navigationButton.setOnClickListener { pickNavigationApp() }
        b.followUpButton.setOnClickListener { pickFollowUp() }
        b.addPlace.setOnClickListener { addPlace() }
        b.removeMemory.setOnClickListener { removeMemory() }
        b.webSearch.isChecked = prefs.webSearch
        b.webSearch.setOnCheckedChangeListener { _, on ->
            if (on != prefs.webSearch) {
                prefs.webSearch = on
                prefs.webSearchNote = ""
            }
            refreshClaude()
        }
        b.testVoice.setOnClickListener { testVoice() }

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
        refreshClaude()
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
        val voice = OfflineVoice.state(this)
        showModel(b.moonshineStatus, b.moonshineDownload, "Moonshine offline speech", moonshine, MoonshineModel.DESCRIPTION)
        showModel(b.voskStatus, b.voskDownload, "Vosk offline speech", vosk, VoskModel.DESCRIPTION)
        showModel(b.offlineVoiceStatus, b.offlineVoiceDownload, "Offline voice", voice, OfflineVoice.DESCRIPTION)
        b.voiceButton.text = "Voice: " + when (prefs.voiceEngine) {
            Prefs.VOICE_OFFLINE -> "Offline voice"
            Prefs.VOICE_CAR -> "Car's voice"
            else -> "Automatic"
        }
        b.voiceStatus.text = "Car's voice: " + prefs.voiceStatus.ifEmpty { "not checked yet. Tap Test voice." }
        if (moonshine.isBusy || vosk.isBusy || voice.isBusy) b.root.postDelayed(modelTick, 500)
    }

    private fun pickVoice() {
        val keys = listOf(Prefs.VOICE_AUTO, Prefs.VOICE_OFFLINE, Prefs.VOICE_CAR)
        val labels = arrayOf(
            "Automatic (car's voice, offline voice if it can't speak)",
            "Offline voice (works without the car's speech engine)",
            "Car's voice only",
        )
        AlertDialog.Builder(this)
            .setTitle("Voice")
            .setSingleChoiceItems(labels, keys.indexOf(prefs.voiceEngine).coerceAtLeast(0)) { dialog, which ->
                prefs.voiceEngine = keys[which]
                if (keys[which] == Prefs.VOICE_OFFLINE) OfflineVoice.download(this)
                dialog.dismiss()
                refreshModels()
            }
            .show()
    }

    /** Web search and navigation settings, which the assistant can change while this screen is closed. */
    private fun refreshClaude() {
        b.webSearch.isChecked = prefs.webSearch
        b.webSearchStatus.text = prefs.webSearchNote.ifEmpty {
            if (prefs.webSearch) "Claude can look up news, weather, opening hours and other current information."
            else "Off. Claude answers from what it already knows."
        }
        val chosen = prefs.navigationApp
        val label = chosen?.let { p -> CarTools.mapsApps(this).firstOrNull { it.packageName == p }?.label ?: p }
        b.navigationButton.text = "Navigation app: ${label ?: "Automatic"}"
        b.followUpButton.text = "After an answer: " + when (prefs.followUp) {
            Prefs.FOLLOW_QUESTIONS -> "listen if Claude asks something"
            Prefs.FOLLOW_OFF -> "stop listening"
            else -> "listen for a follow-up"
        }
        val memory = Memory(this)
        val lines = memory.places.map { "📍 ${it.name}: ${it.address}" } + memory.notes.map { "• $it" }
        b.memoryList.text = lines.joinToString("\n").ifEmpty { "Nothing saved yet." }
        b.removeMemory.isEnabled = lines.isNotEmpty()
        b.removeMemory.alpha = if (lines.isNotEmpty()) 1f else 0.55f
    }

    private fun pickFollowUp() {
        val keys = listOf(Prefs.FOLLOW_ALWAYS, Prefs.FOLLOW_QUESTIONS, Prefs.FOLLOW_OFF)
        val labels = arrayOf(
            "Listen for a follow-up (say \"thanks\" or nothing to finish)",
            "Listen only when Claude asks a question",
            "Stop listening; tap to ask again",
        )
        AlertDialog.Builder(this)
            .setTitle("After an answer")
            .setSingleChoiceItems(labels, keys.indexOf(prefs.followUp).coerceAtLeast(0)) { dialog, which ->
                prefs.followUp = keys[which]
                dialog.dismiss()
                refreshClaude()
            }
            .show()
    }

    private fun addPlace() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val name = EditText(this).apply { hint = "Name, e.g. home"; setSingleLine() }
        val address = EditText(this).apply { hint = "Address with town"; setSingleLine() }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(name)
            addView(address)
        }
        AlertDialog.Builder(this)
            .setTitle("Add place")
            .setView(form)
            .setPositiveButton("Save") { _, _ ->
                val n = name.text.toString().trim()
                val a = address.text.toString().trim()
                if (n.isNotEmpty() && a.isNotEmpty()) Memory(this).savePlace(n, a)
                refreshClaude()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun removeMemory() {
        val memory = Memory(this)
        val places = memory.places
        val notes = memory.notes
        val labels = (places.map { "${it.name}: ${it.address}" } + notes).toTypedArray()
        val picked = BooleanArray(labels.size)
        AlertDialog.Builder(this)
            .setTitle("Remove")
            .setMultiChoiceItems(labels, picked) { _, which, on -> picked[which] = on }
            .setPositiveButton("Remove") { _, _ ->
                places.forEachIndexed { i, p -> if (picked[i]) memory.removePlace(p) }
                notes.forEachIndexed { i, n -> if (picked[places.size + i]) memory.removeNote(n) }
                refreshClaude()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickNavigationApp() {
        val apps = CarTools.mapsApps(this)
        val keys = listOf(null) + apps.map { it.packageName }
        val labels = listOf("Automatic (Google Maps, otherwise the car's maps app)") + apps.map { it.label }
        AlertDialog.Builder(this)
            .setTitle(if (apps.isEmpty()) "No maps apps accept destinations" else "Navigation app")
            .setSingleChoiceItems(labels.toTypedArray(), keys.indexOf(prefs.navigationApp).coerceAtLeast(0)) { dialog, which ->
                prefs.navigationApp = keys[which]
                dialog.dismiss()
                refreshClaude()
            }
            .show()
    }

    private var testSpeaker: Speaker? = null

    private fun testVoice() {
        testSpeaker?.shutdown()
        testSpeaker = Speaker(this, prefs) { refreshModels() }.apply {
            begin()
            say("This is Claude Drive. If you can hear me, the voice is working.")
            finish()
        }
        b.root.postDelayed({ refreshModels() }, 1500)
    }

    override fun onDestroy() {
        testSpeaker?.shutdown()
        super.onDestroy()
    }

    private fun showModel(status: TextView, button: Button, name: String, state: ModelState, size: String) {
        status.text = "$name: " + when (state) {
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
