package nl.digitalpals.link.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import nl.digitalpals.link.LinkApp
import nl.digitalpals.link.call.CallManager
import nl.digitalpals.link.domain.AssistantLiveRules
import nl.digitalpals.link.domain.AssistantLiveRules.ArmedPickUp
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.LiveCallUi
import nl.digitalpals.link.ui.theme.LinkTheme

/**
 * The live view of a call the assistant has (contract 4.16): opened from Home's bar, from the
 * `assistant.answered` notification, and after this phone sent its ring to the assistant. It
 * follows the call while it shows (the event stream stays open, the live transcript is read and
 * kept only meanwhile). Pick up takes the call over: the in-call screen opens, and this view
 * closes once the call is connected here; if the join fails, the assistant has the call again
 * and this view offers Pick up once more. Over the lock screen it never shows what is said
 * ([LiveLockGate]).
 */
class AssistantCallActivity : ComponentActivity() {
    private lateinit var calls: CallManager
    private val callId = MutableStateFlow<String?>(null)
    private val lock by lazy { LiveLockGate(this) }

    /** The in-call screen was opened for this view's pickup (once per pickup). */
    private var handedOver: String? = null

    /** The fold in this window while it shows: half-folded on a table, the view splits at the hinge. */
    private val fold = MutableStateFlow(WindowFold())

    // Pick up either way: without the microphone the caller can't hear the owner, but the call is still taken.
    private val micRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { calls.pickUp() }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The live view is a dark poster in both themes: light status and navigation bar icons.
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        calls = LinkApp.graph(this).callManager
        if (!take(intent)) {
            finish()
            return
        }
        // Pick up on the Calls tab's live card: once, not again after a rotation or a fold. It acts
        // only while this view is in front, and goes when it can't happen now (AssistantLiveRules.armedPickUp).
        if (savedInstanceState == null) armPickUp(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(pickUpFor, calls.live) { want, live -> want?.let { it to AssistantLiveRules.armedPickUp(it.callId, live) } }
                    .collect { armed ->
                        val (want, next) = armed ?: return@collect
                        if (next == ArmedPickUp.WAIT || pickUpFor.value !== want) return@collect
                        pickUpFor.value = null
                        if (next == ArmedPickUp.PICK_UP) pickUp()
                    }
            }
        }
        // Reported too, so a call picked up half-folded starts on the speaker before the call screen shows.
        followFold { f ->
            fold.value = f
            calls.reportPosture(POSTURE_SCREEN, f.posture)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                callId.collectLatest { id ->
                    if (id == null) return@collectLatest
                    calls.watchLive(id)
                    try {
                        awaitCancellation()
                    } finally {
                        calls.stopWatchingLive(id)
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                calls.call.collect { ui ->
                    val id = callId.value ?: return@collect
                    if (ui?.callId != id) return@collect
                    // Picked up here: the in-call screen takes over, and this view closes once connected.
                    if ((ui.phase == CallPhase.ANSWERING || ui.phase == CallPhase.CONNECTED) && handedOver != id) {
                        handedOver = id
                        openCallScreen()
                    }
                    if (ui.phase == CallPhase.CONNECTED) finish()
                    if (ui.phase == CallPhase.ENDED) handedOver = null
                }
            }
        }
        val photos = LinkApp.graph(this).photos
        setContent {
            LinkTheme {
                CompositionLocalProvider(LocalPhotos provides photos) { Content() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (take(intent)) armPickUp(intent)
    }

    /** A Pick up from the live card ([EXTRA_PICK_UP]), until it happens or goes. */
    private class Armed(val callId: String)

    /** The call that picks up as soon as the live view knows it can; null for none. */
    private val pickUpFor = MutableStateFlow<Armed?>(null)

    private fun armPickUp(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_PICK_UP, false) != true) {
            // Another call or plain Open: an earlier Pick up doesn't carry over.
            pickUpFor.value = null
            return
        }
        val armed = Armed(callId.value ?: return)
        pickUpFor.value = armed
        // Not picked up within a few seconds: it goes, and never picks up later on its own.
        lifecycleScope.launch {
            delay(AssistantLiveRules.PICK_UP_ARMED_MS)
            if (pickUpFor.value === armed) pickUpFor.value = null
        }
    }

    override fun onStop() {
        super.onStop()
        // Out of sight: a Pick up still waiting goes with it.
        pickUpFor.value = null
    }

    override fun onResume() {
        super.onResume()
        lock.refresh()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The system's unlock screen came and went.
        if (hasFocus) lock.refresh()
    }

    /** The call [intent] names; false when it names none. */
    private fun take(intent: Intent?): Boolean {
        val id = intent?.getStringExtra(EXTRA_CALL_ID)?.takeIf { CALL_ID.matches(it) }
        // Right after this phone sent its ring here, over the lock screen as the ring was; any other
        // intent (also one naming no call) takes that away again.
        lock.take(fromRing = id != null && intent?.getBooleanExtra(EXTRA_FROM_RING, false) == true)
        if (id == null) return callId.value != null
        callId.value = id
        return true
    }

    private fun pickUp() {
        if (SystemAccess.has(this, Manifest.permission.RECORD_AUDIO)) calls.pickUp() else micRequest.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun openCallScreen() {
        startActivity(Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @Composable
    private fun Content() {
        val id by callId.collectAsStateWithLifecycle()
        val live by calls.live.collectAsStateWithLifecycle()
        val call by calls.call.collectAsStateWithLifecycle()
        val locked by lock.locked.collectAsStateWithLifecycle()
        val window by fold.collectAsStateWithLifecycle()
        val callId = id ?: return
        // Until the call manager follows this call: who and where from what it knows.
        val state = live?.takeIf { it.callId == callId } ?: LiveCallUi(callId)
        val mine = call?.takeIf { it.callId == callId && it.phase != CallPhase.ENDED }
        AssistantCallScreen(
            state = state,
            onPickUp = ::pickUp,
            onBack = ::finish,
            onReturnToCall = mine?.let { { openCallScreen() } },
            locked = locked,
            onUnlock = lock::unlock,
            tabletop = window.tabletop,
            crease = rememberHingeX(this),
        )
    }

    companion object {
        const val EXTRA_CALL_ID = "call_id"

        /** Opened by the ring this phone just sent to the assistant: shows over the lock screen like it. */
        const val EXTRA_FROM_RING = "from_ring"

        /** How this view names itself when it reports the posture (CallManager.reportPosture). */
        private const val POSTURE_SCREEN = "live"

        private val CALL_ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

        /** Opened from the Calls tab's Pick up: takes the call over at once (the microphone asked as usual). */
        const val EXTRA_PICK_UP = "pick_up"

        fun intent(context: Context, callId: String, fromRing: Boolean = false, pickUp: Boolean = false): Intent =
            Intent(context, AssistantCallActivity::class.java)
                .putExtra(EXTRA_CALL_ID, callId)
                .putExtra(EXTRA_FROM_RING, fromRing)
                .putExtra(EXTRA_PICK_UP, pickUp)
                // One live view: another call's notification replaces it.
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
