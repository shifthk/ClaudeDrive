package dev.claudedrive

import android.Manifest
import android.animation.ValueAnimator
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.animation.doOnEnd
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import dev.claudedrive.databinding.OverlayPanelBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.hypot
import kotlin.math.max

class OverlayService : Service() {

    private enum class Phase { IDLE, LISTENING, THINKING, SPEAKING, CONFIRMING }
    private enum class ListenMode { QUESTION, FOLLOW_UP, CONFIRM }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var car: CarState
    private lateinit var agent: ClaudeAgent
    private lateinit var voice: VoiceInput
    private lateinit var speaker: Speaker
    private lateinit var wake: WakeWord
    private lateinit var orb: OrbView
    private lateinit var ui: OverlayPanelBinding
    private lateinit var themed: Context
    private lateinit var orbParams: WindowManager.LayoutParams
    private lateinit var panelParams: WindowManager.LayoutParams

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var turnJob: Job? = null
    private var turnId = 0
    private var phase = Phase.IDLE
    private var listenMode = ListenMode.QUESTION
    private var confirmation: CompletableDeferred<Boolean>? = null
    private var answerSegmentFresh = true
    private val reply = StringBuilder()
    /** The current turn ended with a real answer (not an error), so a follow-up makes sense. */
    private var answeredOk = false
    private var heardFollowUp = false

    private val density by lazy { resources.displayMetrics.density }
    private val orbSize by lazy { dp(120) }
    private val edgeMargin by lazy { dp(16) }

    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
    }

    private val hideCard = Runnable {
        ui.answerCard.isVisible = false
        refreshPanel()
    }
    private val dimOrb = Runnable { if (phase == Phase.IDLE) orb.dimmed = true }
    private val wakeRetry = Runnable { updateWake() }

    /**
     * Android is handing the app silence instead of the microphone, or refused to let the service use
     * it (both happen when Android restarts the app in the background while the car is parked).
     */
    private var micBlocked = false
    private var regainAskedAt = -REGAIN_EVERY_MS

    /** When the car wakes up: a fresh microphone, since it may have stopped while the car slept. */
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.i(TAG, "Screen on: reopening the microphone")
            main.removeCallbacks(afterWakeUp)
            main.postDelayed(afterWakeUp, 2000)
        }
    }
    private val afterWakeUp = Runnable {
        if (micBlocked) regainMicrophone(force = true)
        wake.stop()
        updateWake()
    }
    /** Restarts the wake word listener when its settings or the microphone settings change. */
    private val prefsChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_WAKE_WORD || key == Prefs.KEY_WAKE_SENSITIVITY || key == Prefs.KEY_WAKE_ENGINE || key in Prefs.MIC_KEYS) {
            wake.stop()
            updateWake()
        }
    }
    private val followUpTimeout = Runnable {
        if (phase == Phase.LISTENING && listenMode == ListenMode.FOLLOW_UP && !heardFollowUp) {
            voice.stop()
            finishTurn()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        startInForeground()
        wm = getSystemService(WindowManager::class.java)
        prefs = Prefs(this)
        car = CarState(this).also { it.start() }
        agent = ClaudeAgent(prefs, OAuthManager(prefs), car, CarTools(this, car), Memory(this))
        voice = VoiceInput(this, prefs, voiceCallbacks)
        speaker = Speaker(this, prefs) { onSpeechIdle() }
        wake = WakeWord(this, onSilenced = {
            micBlocked = true
            regainMicrophone()
        }) { onWake() }
        if (prefs.wireGuardAutoConnect && Vpn.isConfigured(this) && !Vpn.isUp(this)) {
            Vpn.connect(this) { error -> error?.let { Log.w(TAG, "VPN didn't connect: $it") } }
        }
        ContextCompat.registerReceiver(this, screenOn, IntentFilter(Intent.ACTION_SCREEN_ON), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (micBlocked) main.post { regainMicrophone(force = true) }
        addPanel()
        addOrb()
        instance = this
        prefs.listen(prefsChanged)
        setPhase(Phase.IDLE)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REGAIN_MIC) {
            // Started from MicAccessActivity while it's in front, so Android lets us use the microphone again.
            Log.i(TAG, "Regaining microphone access")
            if (startInForeground()) micBlocked = false
            wake.stop()
            updateWake()
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        clampOrb()
        snapToEdge()
    }

    override fun onDestroy() {
        running = false
        instance = null
        prefs.unlisten(prefsChanged)
        runCatching { unregisterReceiver(screenOn) }
        cancelTurn()
        wake.stop()
        scope.cancel()
        voice.stop()
        speaker.shutdown()
        car.stop()
        main.removeCallbacksAndMessages(null)
        runCatching { wm.removeView(orb) }
        runCatching { wm.removeView(ui.root) }
        super.onDestroy()
    }

    // ---- Conversation flow ----

    private fun onOrbTap() {
        orb.dimmed = false
        when (phase) {
            Phase.IDLE -> if (micBlocked && regainMicrophone(force = true)) {
                // Give Android a moment to hand the microphone back before listening.
                main.postDelayed({ if (phase == Phase.IDLE) startListening() }, REGAIN_WAIT_MS)
            } else {
                startListening()
            }
            Phase.LISTENING -> voice.finishNow()
            else -> cancelTurn()
        }
    }

    /** "Hey Claude" was heard: start listening as a tap would, with a beep to say so. */
    private fun onWake() {
        if (phase != Phase.IDLE) return
        orb.dimmed = false
        startListening()
        if (phase == Phase.LISTENING) beep()
    }

    private fun beep() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
            main.postDelayed({ tone.release() }, 500)
        }.onFailure { android.util.Log.w("OverlayService", "Couldn't beep", it) }
    }

    /**
     * Listens for the wake word only while idle, so it never holds the microphone that speech
     * recognition needs. Stopping it waits until the microphone is released.
     */
    private fun updateWake() {
        main.removeCallbacks(wakeRetry)
        val wanted = prefs.wakeWord && phase == Phase.IDLE && !micHeld && prefs.isLoggedIn &&
            hasPermission(Manifest.permission.RECORD_AUDIO)
        val moonshine = prefs.wakeEngine == Prefs.WAKE_MOONSHINE
        val ready = if (moonshine) MoonshineModel.isReady(this) else VoskModel.isReady(this)
        if (wanted && ready) {
            if (moonshine) {
                val names = prefs.wakeNames
                val atStart = prefs.wakeSensitivity == Prefs.WAKE_LOW
                wake.start { MoonshineWakeDetector(MoonshineModel.load(this), names, atStart) }
            } else {
                val confidence = prefs.wakeConfidence
                wake.start { VoskWakeDetector(VoskModel.load(this), confidence) }
            }
        } else {
            wake.stop()
            // Still downloading: check again in a while.
            if (wanted) main.postDelayed(wakeRetry, WAKE_RETRY_MS)
        }
    }

    private fun startListening() {
        main.removeCallbacks(followUpTimeout)
        main.removeCallbacks(hideCard)
        ui.answerCard.isVisible = false
        when {
            !prefs.isLoggedIn ->
                return notice("Sign in with your Claude account in the Claude Drive app first.")
            !hasPermission(Manifest.permission.RECORD_AUDIO) ->
                return notice("Allow microphone access in the Claude Drive app.")
            !voice.isAvailable() ->
                return notice("This car has no speech recognition service. Download offline speech in the Claude Drive app.")
        }
        speaker.stop()
        requestFocus()
        listenMode = ListenMode.QUESTION
        setPhase(Phase.LISTENING)
        showPill(getString(R.string.listening), listening = true)
        voice.start()
    }

    private fun ask(question: String) {
        val id = ++turnId
        main.removeCallbacks(followUpTimeout)
        setPhase(Phase.THINKING)
        showPill("“$question”", listening = false)
        answeredOk = false
        answerSegmentFresh = true
        reply.clear()
        speaker.begin()

        val listener = object : ClaudeAgent.Listener {
            override fun onToolStarted(label: String) = onMain(id) {
                if (phase == Phase.SPEAKING) setPhase(Phase.THINKING)
                if (!ui.pill.isVisible) showPill("Checking", listening = false)
                addChip(label)
                answerSegmentFresh = true
            }

            override fun onTextDelta(text: String) = onMain(id) {
                if (phase == Phase.THINKING) {
                    setPhase(Phase.SPEAKING)
                    hidePill()
                }
                if (answerSegmentFresh) {
                    reply.clear()
                    answerSegmentFresh = false
                }
                reply.append(text)
                showCard(Speaker.clean(reply.toString()), "Speaking")
                speaker.feed(text)
            }

            override fun onDone(fullText: String) = onMain(id) {
                prefs.lastExchange = "You: $question\n\nClaude: ${fullText.trim()}"
                answeredOk = fullText.isNotBlank()
                if (fullText.isBlank()) finishTurn() else speaker.finish()
            }

            override fun onError(message: String) = onMain(id) {
                answeredOk = false
                hidePill()
                setPhase(Phase.SPEAKING)
                showCard(message, "")
                speaker.say(message)
                speaker.finish()
            }
        }
        turnJob = scope.launch { agent.ask(question, listener, ::confirmAction) }
    }

    /** Asks the driver to approve an action, by voice or by tapping Yes / No. */
    private suspend fun confirmAction(prompt: String): Boolean = withContext(Dispatchers.Main) {
        val decision = CompletableDeferred<Boolean>()
        confirmation = decision
        hidePill()
        setPhase(Phase.CONFIRMING)
        showCard(prompt, "Needs your OK", confirm = true)
        speaker.say(prompt)
        speaker.finish() // listening for yes/no starts once this has been spoken
        val approved = withTimeoutOrNull(CONFIRM_TIMEOUT_MS) { decision.await() } ?: false
        confirmation = null
        voice.stop()
        ui.confirmRow.isVisible = false
        ui.answerStatus.text = if (approved) "Confirmed" else "Cancelled"
        setPhase(Phase.THINKING)
        showPill(if (approved) "Working on it" else "Cancelled", listening = false)
        answerSegmentFresh = true
        speaker.begin()
        approved
    }

    private fun resolveConfirmation(approved: Boolean) {
        confirmation?.complete(approved)
    }

    private fun onSpeechIdle() {
        when (phase) {
            Phase.SPEAKING -> if (wantsFollowUp()) startFollowUp() else finishTurn()
            Phase.CONFIRMING -> if (confirmation?.isActive == true) {
                listenMode = ListenMode.CONFIRM
                orb.state = OrbView.State.LISTENING
                voice.start()
            }
            Phase.IDLE -> abandonFocus()
            else -> Unit
        }
    }

    private fun wantsFollowUp(): Boolean {
        if (!answeredOk || !voice.isAvailable() || !hasPermission(Manifest.permission.RECORD_AUDIO)) return false
        return when (prefs.followUp) {
            Prefs.FOLLOW_ALWAYS -> true
            Prefs.FOLLOW_QUESTIONS -> reply.trim().endsWith("?")
            else -> false
        }
    }

    /** Reopens the microphone briefly so the driver can reply without tapping. */
    private fun startFollowUp() {
        answeredOk = false
        heardFollowUp = false
        listenMode = ListenMode.FOLLOW_UP
        setPhase(Phase.LISTENING)
        showPill(getString(R.string.follow_up), listening = true)
        voice.start()
        main.postDelayed(followUpTimeout, FOLLOW_UP_MS)
    }

    private fun finishTurn() {
        main.removeCallbacks(followUpTimeout)
        setPhase(Phase.IDLE)
        hidePill()
        abandonFocus()
        scheduleHideCard()
    }

    private fun cancelTurn() {
        turnId++
        main.removeCallbacks(followUpTimeout)
        confirmation?.complete(false)
        confirmation = null
        turnJob?.cancel()
        turnJob = null
        scope.launch(Dispatchers.IO) { agent.abortStream() }
        voice.stop()
        speaker.stop()
        abandonFocus()
        setPhase(Phase.IDLE)
        hidePill()
        ui.answerCard.isVisible = false
        refreshPanel()
    }

    private fun notice(message: String, detail: String? = null) {
        setPhase(Phase.IDLE)
        hidePill()
        showCard(if (detail == null) message else "$message\n\n$detail", "")
        if (detail != null) ui.answerText.maxLines = 10
        speaker.begin()
        speaker.say(message)
        speaker.finish()
        scheduleHideCard(if (detail != null) ERROR_CARD_MS else HIDE_CARD_MS)
    }

    private val voiceCallbacks = object : VoiceInput.Callbacks {
        override fun onPartial(text: String) {
            if (listenMode == ListenMode.CONFIRM || phase != Phase.LISTENING || text.isBlank()) return
            heardFollowUp = true
            ui.pillText.text = text
        }

        override fun onLevel(rmsDb: Float) {
            ui.waveform.setLevel(rmsDb)
            orb.setLevel(rmsDb)
        }

        override fun onFinal(text: String) {
            when {
                listenMode == ListenMode.CONFIRM -> resolveConfirmation(isYes(text))
                phase != Phase.LISTENING -> Unit
                listenMode == ListenMode.FOLLOW_UP && isDismissal(text) -> finishTurn()
                else -> ask(text)
            }
        }

        override fun onNothingHeard() {
            if (listenMode == ListenMode.CONFIRM) {
                resolveConfirmation(false)
                return
            }
            if (phase != Phase.LISTENING) return
            if (listenMode == ListenMode.FOLLOW_UP) return finishTurn()
            abandonFocus()
            setPhase(Phase.IDLE)
            hidePill()
        }

        override fun onError(message: String, detail: String?) {
            if (detail != null) {
                val time = java.text.DateFormat.getDateTimeInstance().format(java.util.Date())
                prefs.lastSpeechError = "$time\n$message\n$detail"
            }
            if (listenMode == ListenMode.CONFIRM) {
                resolveConfirmation(false)
                return
            }
            if (phase != Phase.LISTENING) return
            // A failed follow-up isn't worth interrupting the driver for; the error is saved above.
            if (listenMode == ListenMode.FOLLOW_UP) return finishTurn()
            abandonFocus()
            notice(message, detail)
        }
    }

    private fun isYes(text: String): Boolean {
        val words = text.lowercase().split(Regex("""[^\p{L}']+""")).toSet()
        if (words.any { it in NO_WORDS }) return false
        return words.any { it in YES_WORDS }
    }

    private fun onMain(id: Int, block: () -> Unit) {
        main.post { if (id == turnId) block() }
    }

    // ---- Panel ----

    private fun setPhase(p: Phase) {
        phase = p
        updateWake()
        orb.state = when (p) {
            Phase.IDLE -> OrbView.State.IDLE
            Phase.LISTENING -> OrbView.State.LISTENING
            Phase.THINKING -> OrbView.State.THINKING
            Phase.SPEAKING, Phase.CONFIRMING -> OrbView.State.SPEAKING
        }
        orb.contentDescription = getString(if (p == Phase.IDLE) R.string.orb_ask else R.string.orb_stop)
        main.removeCallbacks(dimOrb)
        if (p == Phase.IDLE) main.postDelayed(dimOrb, DIM_AFTER_MS)
    }

    private fun showPill(text: String, listening: Boolean) {
        ui.pill.isVisible = true
        ui.waveform.isVisible = listening
        ui.thinking.isVisible = !listening
        ui.pillText.text = text
        if (listening) {
            ui.waveform.reset()
            ui.chips.removeAllViews()
        }
        refreshPanel()
    }

    private fun hidePill() {
        ui.pill.isVisible = false
        ui.chips.removeAllViews()
        refreshPanel()
    }

    private fun addChip(label: String) {
        for (i in 0 until ui.chips.childCount) {
            if ((ui.chips.getChildAt(i) as? TextView)?.text == label) return
        }
        val chip = TextView(themed).apply {
            text = label
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.chip_nav_fg))
            background = ContextCompat.getDrawable(context, R.drawable.bg_chip)
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(10) }
        ui.chips.addView(chip, lp)
    }

    private fun showCard(text: String, status: String, confirm: Boolean = false) {
        main.removeCallbacks(hideCard)
        ui.answerCard.isVisible = true
        ui.answerText.maxLines = if (car.isMoving) 3 else 10
        ui.answerText.text = text
        ui.answerStatus.text = status
        ui.confirmRow.isVisible = confirm
        refreshPanel()
    }

    private fun scheduleHideCard(delayMs: Long = HIDE_CARD_MS) {
        main.removeCallbacks(hideCard)
        main.postDelayed(hideCard, delayMs)
    }

    private fun refreshPanel() {
        ui.root.isVisible = ui.answerCard.isVisible || ui.pill.isVisible
    }

    // ---- Windows ----

    private fun overlayParams(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun addPanel() {
        themed = ContextThemeWrapper(this, R.style.Overlay)
        ui = OverlayPanelBinding.inflate(LayoutInflater.from(themed))
        ui.root.isVisible = false
        ui.closeButton.setOnClickListener { cancelTurn() }
        ui.yesButton.setOnClickListener { resolveConfirmation(true) }
        ui.noButton.setOnClickListener { resolveConfirmation(false) }
        ui.root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) main.post { positionPanel() }
        }
        panelParams = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
        wm.addView(ui.root, panelParams)
    }

    private fun addOrb() {
        orb = OrbView(themed)
        orbParams = overlayParams(orbSize, orbSize)
        val (_, sh) = screenSize()
        orbParams.x = prefs.orbX.takeIf { it >= 0 } ?: edgeMargin
        orbParams.y = prefs.orbY.takeIf { it >= 0 } ?: (sh - orbSize - dp(140))
        clampOrb()
        orb.setOnClickListener { onOrbTap() }
        orb.setOnLongClickListener {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }
        orb.setOnTouchListener(OrbDrag())
        wm.addView(orb, orbParams)
    }

    /** Places the panel beside the orb, on whichever side has room, with bottoms lined up. */
    private fun positionPanel() {
        if (!::orbParams.isInitialized || !ui.root.isAttachedToWindow) return
        val (sw, sh) = screenSize()
        val w = ui.root.width
        val h = ui.root.height
        val onLeft = orbParams.x + orbSize / 2 < sw / 2
        panelParams.x = (if (onLeft) orbParams.x + orbSize else orbParams.x - w).coerceIn(0, max(0, sw - w))
        panelParams.y = (orbParams.y + dp(108) - h).coerceIn(0, max(0, sh - h))
        wm.updateViewLayout(ui.root, panelParams)
    }

    private fun clampOrb() {
        val (sw, sh) = screenSize()
        orbParams.x = orbParams.x.coerceIn(0, max(0, sw - orbSize))
        orbParams.y = orbParams.y.coerceIn(0, max(0, sh - orbSize))
        if (::orb.isInitialized && orb.isAttachedToWindow) wm.updateViewLayout(orb, orbParams)
    }

    private fun snapToEdge() {
        if (!::orb.isInitialized) return
        val (sw, _) = screenSize()
        val target = if (orbParams.x + orbSize / 2 < sw / 2) edgeMargin else sw - orbSize - edgeMargin
        ValueAnimator.ofInt(orbParams.x, target).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                orbParams.x = it.animatedValue as Int
                if (orb.isAttachedToWindow) {
                    wm.updateViewLayout(orb, orbParams)
                    positionPanel()
                }
            }
            doOnEnd {
                prefs.orbX = orbParams.x
                prefs.orbY = orbParams.y
            }
            start()
        }
    }

    private inner class OrbDrag : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@OverlayService).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false
        private var longPressed = false
        private val longPress = Runnable {
            if (!dragging) {
                longPressed = true
                orb.performLongClick()
            }
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = orbParams.x
                    startY = orbParams.y
                    dragging = false
                    longPressed = false
                    orb.dimmed = false
                    main.postDelayed(longPress, LONG_PRESS_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) {
                        dragging = true
                        main.removeCallbacks(longPress)
                    }
                    if (dragging) {
                        orbParams.x = startX + dx.toInt()
                        orbParams.y = startY + dy.toInt()
                        clampOrb()
                        positionPanel()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (dragging) snapToEdge() else if (!longPressed) v.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    if (dragging) snapToEdge()
                }
            }
            return true
        }
    }

    // ---- System ----

    /**
     * Opens [MicAccessActivity] for an instant, invisibly, which brings the app to the front so
     * Android gives it the microphone back. Only while the screen is on, and at most once a minute
     * unless [force]. @return whether it was opened
     */
    private fun regainMicrophone(force: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - regainAskedAt < REGAIN_EVERY_MS) return false
        if (!getSystemService(PowerManager::class.java).isInteractive) return false
        if (!Settings.canDrawOverlays(this)) return false
        regainAskedAt = now
        return runCatching {
            startActivity(
                Intent(this, MicAccessActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        }.onFailure { Log.w(TAG, "Couldn't open MicAccessActivity", it) }.isSuccess
    }

    /** @return false if Android wouldn't let the service use the microphone (the app wasn't in front) */
    private fun startInForeground(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notif_stop), stop)
            .build()
        var type = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
                hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
            ) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            true
        } catch (e: Exception) {
            // Android 14 and later refuse the microphone to a service restarted in the background.
            Log.w(TAG, "Couldn't start in the foreground with the microphone", e)
            micBlocked = true
            false
        }
    }

    private fun requestFocus() {
        audio.requestAudioFocus(focusRequest)
    }

    private fun abandonFocus() {
        audio.abandonAudioFocusRequest(focusRequest)
    }

    private fun screenSize(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wm.currentWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun dp(v: Int) = (v * density).toInt()

    companion object {
        const val ACTION_STOP = "dev.claudedrive.action.STOP"
        const val ACTION_REGAIN_MIC = "dev.claudedrive.action.REGAIN_MIC"
        private const val TAG = "OverlayService"
        private const val REGAIN_EVERY_MS = 60_000L
        private const val REGAIN_WAIT_MS = 800L
        private const val CHANNEL = "assistant"
        private const val NOTIFICATION_ID = 7
        private const val CONFIRM_TIMEOUT_MS = 15_000L
        private const val HIDE_CARD_MS = 8_000L
        private const val ERROR_CARD_MS = 30_000L
        private const val DIM_AFTER_MS = 10_000L
        private const val LONG_PRESS_MS = 700L
        private const val FOLLOW_UP_MS = 7_000L
        private const val WAKE_RETRY_MS = 5_000L
        // Words that end a conversation, and words that may accompany them ("no that's all thanks").
        private val SIGN_OFFS = setOf(
            "thanks", "thank", "cheers", "ta", "no", "nope", "nah", "all", "nothing", "stop", "cancel",
            "bye", "goodbye", "good", "fine", "ok", "okay", "great", "perfect", "done",
        )
        private val FILLERS = setOf("you", "that's", "that", "is", "it", "i'm", "im", "i", "am", "mate", "claude", "for", "now", "else", "much", "very", "so")

        /** "Thanks", "no", "that's all" and the like end the conversation instead of asking Claude. */
        internal fun isDismissal(text: String): Boolean {
            val words = text.lowercase().replace('’', '\'').split(Regex("""[^\p{L}']+""")).filter { it.isNotEmpty() }
            return words.isNotEmpty() && words.any { it in SIGN_OFFS } && words.all { it in SIGN_OFFS || it in FILLERS }
        }
        private val YES_WORDS = setOf("yes", "yeah", "yep", "yup", "sure", "ok", "okay", "go", "confirm", "please", "do")
        private val NO_WORDS = setOf("no", "nope", "don't", "dont", "cancel", "stop", "not", "never")

        @Volatile
        var running = false
            private set

        private var instance: OverlayService? = null
        private var micHeld = false

        /** Pauses the wake word while another part of the app uses the microphone. Call on the main thread. */
        fun holdMicrophone(held: Boolean) {
            micHeld = held
            instance?.updateWake()
        }

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, OverlayService::class.java))

        fun stop(context: Context) = context.stopService(Intent(context, OverlayService::class.java))

        /** From a screen of the app that is in front: gives the service the microphone back if Android took it. */
        fun regainMicrophoneIfBlocked(context: Context) {
            if (instance?.micBlocked != true) return
            ContextCompat.startForegroundService(
                context, Intent(context, OverlayService::class.java).setAction(ACTION_REGAIN_MIC),
            )
        }
    }
}
