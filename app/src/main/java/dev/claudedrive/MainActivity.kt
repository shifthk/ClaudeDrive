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

    /** Android's "allow this app to set up a VPN" question. */
    private val vpnConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) connectVpn() else {
                toast("Claude Drive wasn't allowed to run a VPN")
                refreshVpn()
            }
        }

    private val openVpnFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val text = runCatching {
                contentResolver.openInputStream(uri)?.use { it.readBytes().take(64 * 1024).toByteArray().decodeToString() }
            }.getOrNull()
            if (text == null) toast("Couldn't read that file") else saveVpnConfig(text)
        }

    private val vpnTick = object : Runnable {
        override fun run() {
            refreshVpn()
            b.root.postDelayed(this, 2000)
        }
    }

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
        b.micButton.setOnClickListener {
            if (granted(Manifest.permission.RECORD_AUDIO)) MicTestDialog(this, prefs) { refresh() }.show()
            else request(Manifest.permission.RECORD_AUDIO)
        }
        b.wakeWord.isChecked = prefs.wakeWord
        b.wakeWord.setOnCheckedChangeListener { _, on ->
            if (on && !granted(Manifest.permission.RECORD_AUDIO)) request(Manifest.permission.RECORD_AUDIO)
            if (on) downloadWakeModel()
            prefs.wakeWord = on
            refreshModels()
        }
        b.wakeSensitivityButton.setOnClickListener { pickWakeSensitivity() }
        b.wakeEngineButton.setOnClickListener { pickWakeEngine() }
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
        b.offlineVoiceButton.setOnClickListener { pickOfflineVoice() }
        b.googleVoiceButton.setOnClickListener { pickGoogleVoice() }
        b.spotifyButton.setOnClickListener { setUpSpotify() }
        b.vpnButton.setOnClickListener { setUpVpn() }
        b.homeButton.setOnClickListener { setUpHome() }
        b.personalityButton.setOnClickListener { pickPersonality() }
        b.carVoiceButton.setOnClickListener { pickCarEngine() }
        b.voiceSpeedButton.setOnClickListener { pickSpeed() }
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
        OverlayService.regainMicrophoneIfBlocked(this)
        refresh()
        refreshSpotify()
        refreshPersonality()
        b.root.removeCallbacks(vpnTick)
        vpnTick.run()
        refreshHome()
    }

    // ---- Home Assistant ----

    private fun refreshHome() {
        val connected = HomeAssistant(this).configured
        b.homeButton.text = "Home Assistant: " + if (connected) "connected to " + (prefs.homeAssistantName ?: "your home") else "set up"
        b.homeStatus.text = if (connected) {
            "Ask Claude to open or close the garage, turn lights on or off, check the heating or whether the doors are locked. " +
                "Unlocking, disarming and opening the garage or gate need a spoken yes first."
        } else {
            "Lets Claude control your Home Assistant: lights, garage door, locks, heating and more. Needs its address and a long-lived access token."
        }
    }

    private fun setUpHome() {
        if (!HomeAssistant(this).configured) return askHomeAssistant()
        AlertDialog.Builder(this)
            .setTitle("Home Assistant")
            .setMessage("Connected to ${prefs.homeAssistantName ?: "your home"} at ${prefs.homeAssistantUrl}.")
            .setPositiveButton("Close", null)
            .setNeutralButton("Change") { _, _ -> askHomeAssistant() }
            .setNegativeButton("Disconnect") { _, _ ->
                prefs.homeAssistantToken = null
                prefs.homeAssistantName = null
                refreshHome()
            }
            .show()
    }

    private fun askHomeAssistant() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val help = TextView(this).apply {
            text = "1. Address: what you open Home Assistant at, e.g. http://192.168.1.10:8123 at home (with the VPN on " +
                "when you're away), or your https:// address if it's reachable from the internet.\n\n" +
                "2. Token: in Home Assistant, open your profile, then the Security tab, and under Long-lived access " +
                "tokens choose Create token. Paste it below. It's kept encrypted on this car."
            setTextIsSelectable(true)
        }
        val url = EditText(this).apply {
            hint = "http://homeassistant.local:8123"
            setSingleLine()
            setText(prefs.homeAssistantUrl.orEmpty())
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val token = EditText(this).apply {
            hint = "Long-lived access token"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(help)
            addView(url)
            addView(token)
        }
        AlertDialog.Builder(this)
            .setTitle("Connect Home Assistant")
            .setView(android.widget.ScrollView(this).apply { addView(form) })
            .setPositiveButton("Connect") { _, _ ->
                val address = url.text.toString().trim()
                // Keep the saved token when only the address changes.
                val key = token.text.toString().trim().ifEmpty { prefs.homeAssistantToken.orEmpty() }
                if (address.isEmpty() || key.isEmpty()) return@setPositiveButton toast("Add both the address and a token")
                b.homeButton.text = "Home Assistant: connecting…"
                Thread {
                    val result = runCatching { HomeAssistant(this).test(address, key) }
                    runOnUiThread {
                        result.onSuccess { name ->
                            prefs.homeAssistantUrl = address
                            prefs.homeAssistantToken = key
                            prefs.homeAssistantName = name
                            toast("Connected to $name")
                        }.onFailure { e ->
                            AlertDialog.Builder(this)
                                .setTitle("Couldn't connect")
                                .setMessage(e.message ?: e.javaClass.simpleName)
                                .setPositiveButton("OK", null)
                                .show()
                        }
                        refreshHome()
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- VPN (WireGuard) ----

    private fun toast(message: String) = android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()

    private fun refreshVpn() {
        val configured = Vpn.isConfigured(this)
        val up = configured && Vpn.isUp(this)
        b.vpnButton.text = "VPN: " + when {
            !configured -> "set up WireGuard"
            up -> "on"
            else -> "off"
        }
        b.vpnStatus.text = if (!configured) {
            "Connects through your own WireGuard server. Add the tunnel config your server gives you (the text with [Interface] and [Peer])."
        } else {
            "WireGuard: " + Vpn.status(this) + ".\n" +
                (if (prefs.wireGuardOnlyThisApp) "Only Claude Drive's traffic uses the VPN." else "All of the car's traffic uses the VPN.") +
                (if (prefs.wireGuardAutoConnect) " Connects when the assistant starts." else "")
        }
    }

    private fun setUpVpn() {
        if (!Vpn.isConfigured(this)) return askVpnConfig()
        val up = Vpn.isUp(this)
        val options = arrayOf(
            if (up) "Disconnect" else "Connect",
            "Traffic through the VPN: " + if (prefs.wireGuardOnlyThisApp) "only Claude Drive" else "the whole car",
            "Connect when the assistant starts: " + if (prefs.wireGuardAutoConnect) "on" else "off",
            "Replace the config…",
            "Remove the VPN",
        )
        AlertDialog.Builder(this)
            .setTitle("WireGuard VPN")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> if (up) Vpn.disconnect(this) { error -> runOnUiThread { error?.let(::toast); refreshVpn() } } else connectVpn()
                    1 -> pickVpnScope()
                    2 -> {
                        prefs.wireGuardAutoConnect = !prefs.wireGuardAutoConnect
                        refreshVpn()
                    }
                    3 -> askVpnConfig()
                    4 -> AlertDialog.Builder(this)
                        .setTitle("Remove the VPN?")
                        .setMessage("Disconnects and deletes the tunnel config, including its private key, from Claude Drive.")
                        .setPositiveButton("Remove") { _, _ ->
                            Vpn.disconnect(this) {
                                prefs.wireGuardConfig = null
                                runOnUiThread { refreshVpn() }
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun pickVpnScope() {
        val choices = arrayOf(
            "The whole car (every app)",
            "Only Claude Drive (Claude, voices, Spotify control)",
        )
        AlertDialog.Builder(this)
            .setTitle("Traffic through the VPN")
            .setSingleChoiceItems(choices, if (prefs.wireGuardOnlyThisApp) 1 else 0) { d, which ->
                val only = which == 1
                d.dismiss()
                if (only == prefs.wireGuardOnlyThisApp) return@setSingleChoiceItems
                prefs.wireGuardOnlyThisApp = only
                // A running tunnel picks up the change when it's brought up again.
                if (Vpn.isUp(this)) connectVpn() else refreshVpn()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askVpnConfig() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val help = TextView(this).apply {
            text = "Paste the tunnel config from your WireGuard server, or open a .conf file. It looks like:\n\n" +
                "[Interface]\nPrivateKey = …\nAddress = 10.0.0.2/32\nDNS = 1.1.1.1\n\n[Peer]\nPublicKey = …\n" +
                "Endpoint = vpn.example.com:51820\nAllowedIPs = 0.0.0.0/0\n\n" +
                "The private key stays on this car, encrypted."
            setTextIsSelectable(true)
        }
        val field = EditText(this).apply {
            hint = "[Interface] …"
            minLines = 6
            gravity = android.view.Gravity.TOP
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 13f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(help)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Set up WireGuard")
            .setView(android.widget.ScrollView(this).apply { addView(form) })
            .setPositiveButton("Save") { _, _ ->
                val text = field.text.toString()
                if (text.isNotBlank()) saveVpnConfig(text)
            }
            .setNeutralButton("Open a .conf file") { _, _ ->
                runCatching { openVpnFile.launch(arrayOf("*/*")) }.onFailure { toast("This car has no file picker; paste the config instead") }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveVpnConfig(text: String) {
        Vpn.check(text)?.let { problem ->
            AlertDialog.Builder(this)
                .setTitle("That config didn't work")
                .setMessage(problem)
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val wasUp = Vpn.isUp(this)
        prefs.wireGuardConfig = text
        refreshVpn()
        if (wasUp || prefs.wireGuardAutoConnect) connectVpn()
    }

    /** Asks Android's permission first if needed. */
    private fun connectVpn() {
        Vpn.consentIntent(this)?.let { return vpnConsent.launch(it) }
        b.vpnButton.text = "VPN: connecting…"
        Vpn.connect(this) { error ->
            runOnUiThread {
                error?.let { AlertDialog.Builder(this).setTitle("VPN didn't connect").setMessage(it).setPositiveButton("OK", null).show() }
                refreshVpn()
            }
        }
    }

    private fun refreshPersonality() {
        b.personalityButton.text = "Personality: " + Personality.selected(prefs).name
    }

    private fun pickPersonality() {
        val all = Personality.ALL
        AlertDialog.Builder(this)
            .setTitle("Personality")
            .setSingleChoiceItems(all.map { "${it.name}: ${it.summary}" }.toTypedArray(), all.indexOf(Personality.selected(prefs))) { dialog, which ->
                dialog.dismiss()
                val chosen = all[which]
                if (chosen.id == Personality.CUSTOM) return@setSingleChoiceItems describePersonality()
                prefs.personality = chosen.id
                refreshPersonality()
                speakSample(chosen.sample)
            }
            .show()
    }

    private fun describePersonality() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val field = EditText(this).apply {
            hint = "e.g. A cheeky British butler who calls me sir"
            setText(prefs.customPersonality)
            minLines = 3
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(TextView(this@MainActivity).apply {
                text = "Describe how Claude should talk. It still keeps answers short and safe for driving."
            })
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Your own personality")
            .setView(form)
            .setPositiveButton("Save") { _, _ ->
                val text = field.text.toString().trim().take(600)
                if (text.isEmpty()) return@setPositiveButton
                prefs.customPersonality = text
                prefs.personality = Personality.CUSTOM
                refreshPersonality()
                speakSample(Personality.ALL.first { it.id == Personality.CUSTOM }.sample)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshSpotify() {
        val spotify = Spotify(this)
        val carMaps = if (spotify.signedIn) null else SpotifyShare.carMapsStatus(this)
        b.spotifyButton.text = "Spotify: " + when {
            spotify.signedIn -> "connected" + (prefs.spotifyUser?.let { " as $it" } ?: "")
            carMaps?.canControl == true -> "using Car Maps' sign-in" + (carMaps.user?.let { " as $it" } ?: "")
            prefs.spotifyClientId != null -> "connect your account"
            else -> "set up"
        }
        val using = "Ask Claude to play a song, artist, album or one of your playlists, skip, pause, shuffle, queue a song or like what's playing. Controlling playback needs Spotify Premium."
        b.spotifyStatus.text = when {
            spotify.signedIn -> "$using Car Maps uses this sign-in too when it isn't signed in itself."
            carMaps?.canControl == true -> "$using Signed in through Car Maps; sign out there to disconnect."
            carMaps?.signedIn == true ->
                "Car Maps is signed in to Spotify, but only to show what's playing. To let Claude control your music, sign in again in Car Maps (Settings › Spotify) or connect Spotify here."
            else ->
                "Lets Claude play and control your Spotify, in the car or on your phone. Needs Spotify Premium and a free Spotify developer app of your own. If you sign in to Spotify in Car Maps instead, Claude Drive uses that."
        }
    }

    private fun setUpSpotify() {
        val spotify = Spotify(this)
        val carMaps = if (spotify.signedIn) null else SpotifyShare.carMapsStatus(this)
        if (spotify.signedIn) {
            AlertDialog.Builder(this)
                .setTitle("Spotify")
                .setMessage("Connected" + (prefs.spotifyUser?.let { " as $it" } ?: "") + ". Car Maps can use this sign-in too.")
                .setPositiveButton("Close", null)
                .setNeutralButton("Change Client ID") { _, _ -> askSpotifyClientId() }
                .setNegativeButton("Disconnect") { _, _ ->
                    spotify.signOut()
                    refreshSpotify()
                }
                .show()
        } else if (carMaps?.canControl == true) {
            AlertDialog.Builder(this)
                .setTitle("Spotify")
                .setMessage("Using the Spotify sign-in from Car Maps" + (carMaps.user?.let { " ($it)" } ?: "") +
                    ". To disconnect, sign out of Spotify in Car Maps.")
                .setPositiveButton("Close", null)
                .setNeutralButton("Sign in here instead") { _, _ ->
                    if (prefs.spotifyClientId == null) askSpotifyClientId()
                    else startActivity(Intent(this, SpotifyLoginActivity::class.java))
                }
                .show()
        } else if (prefs.spotifyClientId == null) {
            askSpotifyClientId()
        } else {
            AlertDialog.Builder(this)
                .setTitle("Spotify")
                .setMessage("Sign in to Spotify to let Claude control your music.")
                .setPositiveButton("Sign in") { _, _ -> startActivity(Intent(this, SpotifyLoginActivity::class.java)) }
                .setNeutralButton("Change Client ID") { _, _ -> askSpotifyClientId() }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun askSpotifyClientId() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val help = TextView(this).apply {
            text = "Spotify only lets apps like this one in through a developer app of your own (free, but the account needs Premium):\n\n" +
                "1. Go to ${Spotify.DASHBOARD} and sign in.\n" +
                "2. Create app. Any name and description. Redirect URI, exactly:\n${Spotify.REDIRECT_URI}\n" +
                "3. Tick Web API and save.\n" +
                "4. Copy the Client ID from the app's settings and paste it below.\n\n" +
                "No client secret is needed."
            setTextIsSelectable(true)
        }
        val field = EditText(this).apply {
            hint = "Client ID"
            setSingleLine()
            setText(prefs.spotifyClientId.orEmpty())
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(help)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Set up Spotify")
            .setView(android.widget.ScrollView(this).apply { addView(form) })
            .setPositiveButton("Sign in to Spotify") { _, _ ->
                val id = field.text.toString().trim()
                if (id.isEmpty()) return@setPositiveButton
                if (id != prefs.spotifyClientId) Spotify(this).signOut()
                prefs.spotifyClientId = id
                startActivity(Intent(this, SpotifyLoginActivity::class.java))
            }
            .setNegativeButton("Cancel", null)
            .show()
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
        val mic = Microphone.Config.from(prefs)
        b.micButton.text = "Microphone: ${Microphone.summary(this, mic)}"
        val ownMic = prefs.micPipeUnsupported.mapNotNull { k -> if (k == "default") "system default" else name(k) }
        val micNote = when {
            !mic.isCustom -> ""
            Build.VERSION.SDK_INT < 33 -> "\n\nThe microphone choice applies to Moonshine and Vosk. " +
                "Car speech services choose their own microphone on this Android version."
            ownMic.isNotEmpty() -> "\n\nThese services choose their own microphone, so the microphone " +
                "choice doesn't apply to them: ${ownMic.joinToString(", ")}"
            else -> ""
        }
        refreshModels()
        val installed = services.map { "• $it" }.ifEmpty { listOf("• none") }.joinToString("\n")
        val lastError = prefs.lastSpeechError.ifEmpty { "none yet" }
        b.speechStatus.text = "$available\n\n" +
            "Last service that worked: ${lastGood ?: "none yet"}\n" +
            "Car's default: ${VoiceInput.defaultService(this)}\n\n" +
            "Installed speech services:\n$installed\n\n" +
            "Last speech error:\n$lastError" + micNote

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
            Prefs.VOICE_GOOGLE -> "Google online voice"
            else -> "Automatic"
        }
        val google = prefs.voiceEngine == Prefs.VOICE_GOOGLE
        b.googleVoiceButton.isVisible = google
        b.googleVoiceButton.text = "Google voice: " +
            if (prefs.googleTtsKey == null) "add your API key" else GoogleVoice.Voice(prefs.googleVoiceName, "").shortName
        b.offlineVoiceButton.text = "Offline voice: " + OfflineVoice.selected(this).label.substringBefore(" (")
        b.carVoiceButton.text = "Car's voice: " + (prefs.carVoiceName?.let(::voiceLabel) ?: "default")
        b.voiceSpeedButton.text = "Speaking speed: " + (SPEEDS.firstOrNull { it.first == prefs.voiceSpeed }?.second ?: "${prefs.voiceSpeed}×")
        b.voiceStatus.text = (if (google) "Google voice: " + prefs.googleVoiceStatus.ifEmpty { "not tried yet. Tap Test voice." } + "\n" else "") +
            "Car's voice: " + prefs.voiceStatus.ifEmpty { "not checked yet. Tap Test voice." }
        refreshWake(if (prefs.wakeEngine == Prefs.WAKE_MOONSHINE) moonshine else vosk)
        // Also keeps the wake word's status current while this screen is open.
        if (moonshine.isBusy || vosk.isBusy || voice.isBusy || prefs.wakeWord) b.root.postDelayed(modelTick, 500)
    }

    private fun refreshWake(model: ModelState) {
        val (name, size) = if (prefs.wakeEngine == Prefs.WAKE_MOONSHINE) "Moonshine" to MoonshineModel.DESCRIPTION
            else "Vosk" to VoskModel.DESCRIPTION
        b.wakeStatus.text = when {
            !prefs.wakeWord -> "Off. Tap the floating button to ask."
            !granted(Manifest.permission.RECORD_AUDIO) -> "Needs microphone access."
            model is ModelState.Failed -> "Needs $name offline speech, whose download failed. Tap Retry beside it."
            model != ModelState.Ready -> "Waiting for $name offline speech to download ($size)."
            !OverlayService.running -> "Starts with the floating button."
            else -> WakeWord.status
        } + if (prefs.wakeWord) "\nSay “Hey Claude”, wait for the beep, then ask. Runs on the device; nothing is sent until the beep." else ""
        b.wakeSensitivityButton.isVisible = prefs.wakeWord
        b.wakeEngineButton.isVisible = prefs.wakeWord
        b.wakeEngineButton.text = "Listens with: " + WAKE_ENGINES.first { it.first == prefs.wakeEngine }.second
        b.wakeSensitivityButton.text = "Wake word sensitivity: " + WAKE_LEVELS.first { it.first == prefs.wakeSensitivity }.second
    }

    private fun downloadWakeModel() {
        // Each does nothing once its model is downloaded.
        if (prefs.wakeEngine == Prefs.WAKE_MOONSHINE) MoonshineModel.download(this) else VoskModel.download(this)
    }

    private fun pickWakeEngine() {
        val labels = WAKE_ENGINES.map { (_, name, detail) -> "$name: $detail" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Listen for “Hey Claude” with")
            .setSingleChoiceItems(labels, WAKE_ENGINES.indexOfFirst { it.first == prefs.wakeEngine }) { dialog, which ->
                prefs.wakeEngine = WAKE_ENGINES[which].first
                downloadWakeModel()
                dialog.dismiss()
                refreshModels()
            }
            .show()
    }

    private fun pickWakeSensitivity() {
        val labels = WAKE_LEVELS.map { (_, name, detail) -> "$name: $detail" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Wake word sensitivity")
            .setSingleChoiceItems(labels, WAKE_LEVELS.indexOfFirst { it.first == prefs.wakeSensitivity }) { dialog, which ->
                prefs.wakeSensitivity = WAKE_LEVELS[which].first
                dialog.dismiss()
                refreshModels()
            }
            .show()
    }

    private fun pickVoice() {
        val keys = listOf(Prefs.VOICE_AUTO, Prefs.VOICE_OFFLINE, Prefs.VOICE_CAR, Prefs.VOICE_GOOGLE)
        val labels = arrayOf(
            "Automatic (car's voice, offline voice if it can't speak)",
            "Offline voice (works without the car's speech engine)",
            "Car's voice only",
            "Google online voice (natural Australian voices; uses mobile data and your Google Cloud key)",
        )
        AlertDialog.Builder(this)
            .setTitle("Voice")
            .setSingleChoiceItems(labels, keys.indexOf(prefs.voiceEngine).coerceAtLeast(0)) { dialog, which ->
                prefs.voiceEngine = keys[which]
                if (keys[which] == Prefs.VOICE_OFFLINE) OfflineVoice.download(this)
                dialog.dismiss()
                refreshModels()
                if (keys[which] == Prefs.VOICE_GOOGLE && prefs.googleTtsKey == null) askGoogleKey()
            }
            .show()
    }

    private fun pickOfflineVoice() {
        val voices = OfflineVoice.VOICES
        val current = voices.indexOf(OfflineVoice.selected(this))
        AlertDialog.Builder(this)
            .setTitle("Offline voice (each is a $OFFLINE_SIZE download)")
            .setSingleChoiceItems(voices.map { it.label }.toTypedArray(), current) { dialog, which ->
                prefs.offlineVoiceName = voices[which].id
                // Choosing one means wanting to hear it: download it now if it isn't already.
                OfflineVoice.download(this)
                dialog.dismiss()
                refreshModels()
            }
            .show()
    }

    /** Asks for the driver's Google Cloud API key, then offers the voices. */
    private fun askGoogleKey() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val sha1 = GoogleVoice.certificateSha1ForDisplay(this) ?: "unknown"
        val help = TextView(this).apply {
            text = "In Google Cloud console, turn on the Cloud Text-to-Speech API and create an API key. " +
                "To keep the key from working anywhere else, restrict it to the Cloud Text-to-Speech API and to the Android app:\n" +
                "Package: $packageName\nSHA-1: $sha1\n\n" +
                "The key is stored encrypted on this device and sent only to Google."
            setTextIsSelectable(true)
        }
        val field = EditText(this).apply {
            hint = "Paste the API key"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(help)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Google Cloud API key")
            .setView(form)
            .setPositiveButton("Save") { _, _ ->
                val key = field.text.toString().trim()
                if (key.isNotEmpty()) {
                    prefs.googleTtsKey = key
                    prefs.googleVoiceStatus = ""
                    GoogleVoice.retryNow()
                    pickGoogleVoice()
                }
                refreshModels()
            }
            .setNegativeButton("Cancel", null)
            .apply {
                if (prefs.googleTtsKey != null) setNeutralButton("Remove key") { _, _ ->
                    prefs.googleTtsKey = null
                    prefs.googleVoiceStatus = ""
                    refreshModels()
                }
            }
            .show()
    }

    /** Lists Google's Australian voices (which checks the key too). */
    private fun pickGoogleVoice() {
        val key = prefs.googleTtsKey ?: return askGoogleKey()
        b.googleVoiceButton.text = "Google voice: loading voices…"
        Thread {
            val result = runCatching { GoogleVoice.voices(this, key) }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                refreshModels()
                val voices = result.getOrElse { e ->
                    AlertDialog.Builder(this)
                        .setTitle("Couldn't list Google's voices")
                        .setMessage(e.message ?: "Check the data connection.")
                        .setPositiveButton("Change key") { _, _ -> askGoogleKey() }
                        .setNegativeButton("Close", null)
                        .show()
                    return@runOnUiThread
                }
                if (voices.isEmpty()) {
                    AlertDialog.Builder(this).setMessage("Google didn't list any Australian voices.")
                        .setPositiveButton("OK", null).show()
                    return@runOnUiThread
                }
                val labels = listOf("Change API key…") + voices.map { it.label }
                AlertDialog.Builder(this)
                    .setTitle("Google voice (Chirp 3 HD costs more than the others)")
                    .setSingleChoiceItems(labels.toTypedArray(), 1 + voices.indexOfFirst { it.name == prefs.googleVoiceName }) { dialog, which ->
                        dialog.dismiss()
                        if (which == 0) return@setSingleChoiceItems askGoogleKey()
                        prefs.googleVoiceName = voices[which - 1].name
                        prefs.googleVoiceStatus = ""
                        GoogleVoice.retryNow()
                        refreshModels()
                        testVoice()
                    }
                    .show()
            }
        }.start()
    }

    /** The car may have several speech engines, each with its own voices. */
    private fun pickCarEngine() {
        withCarTts(prefs.carVoiceEngine) { tts ->
            val engines = tts.engines
            if (engines.size <= 1) return@withCarTts pickCarVoice(tts)
            val keys = listOf<String?>(null) + engines.map { it.name }
            val labels = listOf("Car's default (${engines.firstOrNull { it.name == tts.defaultEngine }?.label ?: "none"})") +
                engines.map { it.label }
            AlertDialog.Builder(this)
                .setTitle("Car's speech engine")
                .setSingleChoiceItems(labels.toTypedArray(), keys.indexOf(prefs.carVoiceEngine).coerceAtLeast(0)) { dialog, which ->
                    dialog.dismiss()
                    if (keys[which] != prefs.carVoiceEngine) {
                        prefs.carVoiceEngine = keys[which]
                        prefs.carVoiceName = null
                    }
                    tts.shutdown()
                    withCarTts(keys[which]) { pickCarVoice(it) }
                }
                .setOnCancelListener { tts.shutdown() }
                .show()
        }
    }

    private fun pickCarVoice(tts: android.speech.tts.TextToSpeech) {
        val voices = runCatching { tts.voices }.getOrNull().orEmpty()
            .filter { it.locale.language == "en" && !it.features.contains("notInstalled") }
            .sortedWith(compareBy({ it.locale.toLanguageTag() }, { it.isNetworkConnectionRequired }, { it.name }))
        if (voices.isEmpty()) {
            tts.shutdown()
            AlertDialog.Builder(this).setMessage("This speech engine didn't list any English voices.")
                .setPositiveButton("OK", null).show()
            return
        }
        val keys = listOf<String?>(null) + voices.map { it.name }
        val labels = listOf("Engine's default") + voices.map { v ->
            buildString {
                append(v.locale.displayName)
                append(" · ").append(v.name)
                if (v.isNetworkConnectionRequired) append(" · needs data")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Car's voice")
            .setSingleChoiceItems(labels.toTypedArray(), keys.indexOf(prefs.carVoiceName).coerceAtLeast(0)) { dialog, which ->
                prefs.carVoiceName = keys[which]
                dialog.dismiss()
                refreshModels()
                testVoice()
            }
            .setOnDismissListener { tts.shutdown() }
            .show()
    }

    /** Starts a speech engine just to list its voices. */
    private fun withCarTts(engine: String?, then: (android.speech.tts.TextToSpeech) -> Unit) {
        var tts: android.speech.tts.TextToSpeech? = null
        tts = android.speech.tts.TextToSpeech(this, { status ->
            val t = tts ?: return@TextToSpeech
            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                runOnUiThread { if (!isFinishing) then(t) else t.shutdown() }
            } else {
                t.shutdown()
                runOnUiThread {
                    AlertDialog.Builder(this).setMessage("The car's speech engine didn't start.")
                        .setPositiveButton("OK", null).show()
                }
            }
        }, engine)
    }

    private fun voiceLabel(name: String) = name

    private fun pickSpeed() {
        val current = SPEEDS.indexOfFirst { it.first == prefs.voiceSpeed }.coerceAtLeast(1)
        AlertDialog.Builder(this)
            .setTitle("Speaking speed")
            .setSingleChoiceItems(SPEEDS.map { it.second }.toTypedArray(), current) { dialog, which ->
                prefs.voiceSpeed = SPEEDS[which].first
                dialog.dismiss()
                refreshModels()
                testVoice()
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

    private fun testVoice() = speakSample("This is Claude Drive. If you can hear me, the voice is working.")

    private fun speakSample(text: String) {
        testSpeaker?.shutdown()
        testSpeaker = Speaker(this, prefs) { refreshModels() }.apply {
            begin()
            say(text)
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
        b.root.removeCallbacks(vpnTick)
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
        private const val OFFLINE_SIZE = "45 to 75 MB"
        private val WAKE_LEVELS = listOf(
            Triple(Prefs.WAKE_LOW, "Low", "starts by mistake least, but you may need to repeat yourself"),
            Triple(Prefs.WAKE_NORMAL, "Normal", "the default"),
            Triple(Prefs.WAKE_HIGH, "High", "hears you most easily, but may start when nobody asked"),
        )
        private val WAKE_ENGINES = listOf(
            Triple(Prefs.WAKE_VOSK, "Vosk", "light on the processor; tested on recordings (${VoskModel.DESCRIPTION})"),
            Triple(Prefs.WAKE_MOONSHINE, "Moonshine", "understands more voices but works the processor harder; not tested yet (${MoonshineModel.DESCRIPTION})"),
        )
        private val SPEEDS = listOf(
            0.85f to "Slower",
            1f to "Normal",
            1.15f to "A little faster",
            1.3f to "Faster",
        )
        private val CAR_PERMISSIONS = arrayOf(
            "android.car.permission.CAR_ENERGY",
            "android.car.permission.CAR_SPEED",
        )
    }
}
