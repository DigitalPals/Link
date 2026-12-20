package nl.digitalpals.link.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.PowerManager
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nl.digitalpals.link.LinkApp
import nl.digitalpals.link.call.CallKeyExtras
import nl.digitalpals.link.call.CallManager
import nl.digitalpals.link.domain.CallKey
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallRules
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.RouteType
import nl.digitalpals.link.ui.theme.LinkTheme

/**
 * The incoming (board 4) and in-call (board 5) screens. Shows over the lock
 * screen and turns the screen on; closes itself when the call is gone.
 */
class CallActivity : ComponentActivity() {
    private lateinit var calls: CallManager
    private var locked by mutableStateOf(false)

    /** The fold in this window while it shows: half-folded on a table, the screens split at the hinge. */
    private var fold by mutableStateOf(WindowFold())

    private var proximityLock: PowerManager.WakeLock? = null
    private var sensorManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var guardRegistered = false

    /** The pocket guard: answer and decline ignore touches while the proximity sensor is covered. */
    @Volatile
    private var covered = false

    private var tones: ToneGenerator? = null

    /** Assistant was pressed on this screen for this call: once Link took it, the live view opens. */
    private var sentHere: String? = null

    private val guard = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val range = event.sensor.maximumRange
            covered = event.values.isNotEmpty() && event.values[0] < minOf(range, 5f)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** The ring Answer was pressed on while the microphone question shows. */
    private val answerAfterPermission = AnswerAfterPermission { key -> calls.answer(key) }

    // A ComponentActivity, not a FragmentActivity: the old Fragment bug this lint guards against
    // can't apply. (fragment 1.1.0 only arrives transitively through Google Play services.)
    private val micRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Answer either way: without the microphone the caller can't hear, but the call is still taken.
        answerAfterPermission.replied()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        // Call screens are dark posters in both themes: light status and navigation bar icons.
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        calls = LinkApp.graph(this).callManager
        answerAfterPermission.restore(savedInstanceState)
        if (calls.call.value == null) {
            finish()
            return
        }
        sensorManager = getSystemService(SensorManager::class.java)
        proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        if (savedInstanceState == null) handleIntent(intent)
        followFold { f ->
            fold = f
            calls.reportPosture(POSTURE_SCREEN, f.posture)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                calls.call.collect { ui ->
                    if (ui == null) {
                        finish()
                    } else {
                        updateProximityLock(ui)
                        // Sent to the assistant from here: follow it in the live view (contract 4.16).
                        if (ui.phase == CallPhase.ENDED && ui.end == CallRules.SENT_TO_ASSISTANT && sentHere == ui.callId) {
                            sentHere = null
                            startActivity(AssistantCallActivity.intent(this@CallActivity, ui.callId, fromRing = true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            finish()
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    calls.call.collect { ui ->
                        if (ui != null) updatePocketGuard(ui) else unregisterGuard()
                    }
                } finally {
                    unregisterGuard()
                }
            }
        }

        val photos = LinkApp.graph(this).photos
        setContent {
            LinkTheme {
                CompositionLocalProvider(LocalPhotos provides photos) {
                    CallContent()
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        handleVolumeKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        handleVolumeKey(event) || super.onKeyUp(keyCode, event)

    private fun handleVolumeKey(event: KeyEvent): Boolean {
        val ui = calls.activeAudio ?: return false
        val audio = getSystemService(AudioManager::class.java)
        return audio?.handleCallVolume(event, ui.boost, calls::setBoost) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        answerAfterPermission.save(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    }

    override fun onDestroy() {
        releaseProximityLock()
        unregisterGuard()
        tones?.release()
        tones = null
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == ACTION_ANSWER) {
            intent.action = null
            // The notification's Answer is for the ring it was posted for.
            CallKeyExtras.read(intent)?.let(::answerWithMicrophone)
        }
    }

    /**
     * Message on the ring (design B): this phone stops ringing (Decline; the other phones ring on)
     * and the conversation with [number] opens in Messages to write the caller. Over the lock
     * screen the phone asks to be unlocked first; cancelled, it keeps ringing.
     */
    private fun messageInstead(number: String, key: CallKey) {
        val open = {
            // The ring Message was pressed on: once unlocked, a later ring is never declined by it.
            calls.decline(key)
            startActivity(
                Intent(this, MainActivity::class.java)
                    .setAction(MainActivity.ACTION_MESSAGES)
                    .putExtra(MainActivity.EXTRA_PEER, number)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            keyguard.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() = open()
                },
            )
        } else {
            open()
        }
    }

    /** Answer on [key]'s ring, asking for the microphone first when this phone hasn't allowed it. */
    private fun answerWithMicrophone(key: CallKey) {
        if (SystemAccess.has(this, Manifest.permission.RECORD_AUDIO)) {
            calls.answer(key)
        } else {
            answerAfterPermission.asked(key)
            micRequest.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // ---- proximity -------------------------------------------------------------------------

    /** With the earpiece in use, the screen turns off at the ear (design README section 5.3). */
    private fun updateProximityLock(ui: CallUi) {
        val earpiece = ui.route == null || ui.route.type == RouteType.EARPIECE
        val want = ui.phase == CallPhase.CONNECTED && earpiece
        if (want) {
            if (proximityLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java) ?: return
            if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
            proximityLock = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "link:proximity").apply {
                setReferenceCounted(false)
                acquire(MAX_CALL_MS)
            }
        } else {
            releaseProximityLock()
        }
    }

    private fun releaseProximityLock() {
        proximityLock?.takeIf { it.isHeld }?.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
        proximityLock = null
    }

    private fun updatePocketGuard(ui: CallUi) {
        if (ui.phase == CallPhase.RINGING) {
            val sensor = proximitySensor ?: return
            if (!guardRegistered) {
                guardRegistered = sensorManager?.registerListener(guard, sensor, SensorManager.SENSOR_DELAY_NORMAL) == true
            }
        } else {
            unregisterGuard()
        }
    }

    private fun unregisterGuard() {
        if (guardRegistered) sensorManager?.unregisterListener(guard)
        guardRegistered = false
        covered = false
    }

    // ---- keypad tones ----------------------------------------------------------------------

    /** A short local tone; the real tone goes out as RFC 4733 (design README section 5.3). */
    private fun dtmf(digit: Char) {
        calls.sendDtmf(digit)
        val tone = when (digit) {
            in '0'..'9' -> ToneGenerator.TONE_DTMF_0 + (digit - '0')
            '*' -> ToneGenerator.TONE_DTMF_S
            '#' -> ToneGenerator.TONE_DTMF_P
            else -> return
        }
        val gen = tones ?: runCatching { ToneGenerator(AudioManager.STREAM_DTMF, TONE_VOLUME) }.getOrNull()?.also { tones = it }
        gen?.startTone(tone, TONE_MS)
    }

    @Composable
    private fun CallContent() {
        val call by calls.call.collectAsStateWithLifecycle()
        // Message on the ring needs texts to work (SMS through the Pixel, set up on the server).
        val sms by LinkApp.graph(this).messages.state.collectAsStateWithLifecycle()
        val ui = call ?: return
        // Unfolded: the screens split at the fold.
        val crease = rememberHingeX(this)
        var keypadOpen by rememberSaveable { mutableStateOf(false) }
        var audioOpen by rememberSaveable { mutableStateOf(false) }
        var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(ui.phase) {
            while (ui.phase == CallPhase.CONNECTED) {
                nowMs = System.currentTimeMillis()
                delay(1000 - nowMs % 1000)
            }
        }
        var endedAt by remember(ui.callId) { mutableStateOf<String?>(null) }
        LaunchedEffect(ui.callId, ui.phase) {
            if (ui.phase == CallPhase.ENDED && endedAt == null) {
                endedAt = END_TIME.format(Instant.now().atZone(ZoneId.systemDefault()))
            }
        }

        if (ui.showsIncomingScreen()) {
            IncomingCallScreen(
                call = ui,
                // Each button is for the ring this screen shows (contract 4.2, Rings).
                onAnswer = { if (!covered) answerWithMicrophone(ui.key) },
                onDecline = { if (!covered) calls.decline(ui.key) },
                locked = locked,
                endedAt = endedAt,
                onSendToAssistant = {
                    if (!covered) {
                        sentHere = ui.callId
                        calls.sendToAssistant(ui.key)
                    }
                },
                onTranscribe = calls::setTranscribe,
                tabletop = fold.tabletop,
                onMessage = ui.number?.let { number -> { if (!covered) messageInstead(number, ui.key) } },
                canText = sms.canCompose,
                crease = crease,
            )
        } else {
            InCallScreen(
                call = ui,
                nowMs = nowMs,
                keypadOpen = keypadOpen,
                audioSheetOpen = audioOpen,
                onMute = calls::setMuted,
                onToggleKeypad = { keypadOpen = !keypadOpen },
                onDtmf = ::dtmf,
                onAudio = { audioOpen = true },
                onSelectRoute = { id ->
                    calls.selectRoute(id)
                    audioOpen = false
                },
                onDismissAudio = { audioOpen = false },
                onHangup = calls::hangup,
                onToggleSpeaker = calls::toggleSpeaker,
                onTranscribe = calls::setTranscribe,
                tabletop = fold.tabletop,
                crease = crease,
            )
        }
    }

    companion object {
        const val ACTION_ANSWER = "nl.digitalpals.link.ANSWER"

        /** How this screen names itself when it reports the posture (CallManager.reportPosture). */
        private const val POSTURE_SCREEN = "call"
        private const val TONE_MS = 120
        private const val TONE_VOLUME = 80
        private const val MAX_CALL_MS = 4 * 60 * 60 * 1000L
        private val END_TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    }
}
