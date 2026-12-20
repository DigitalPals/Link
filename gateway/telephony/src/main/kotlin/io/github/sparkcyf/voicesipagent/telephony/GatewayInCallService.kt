// Modified by DigitalPals for Link Gateway, 2026-12-15. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.os.Build
import android.os.Handler

/** Shared Telecom callbacks; this component is a companion and its dialer subclass provides UI. */
open class GatewayInCallService : InCallService() {
    internal var reportedMuteState: Boolean? = null
        private set
    internal val microphoneMuted: Boolean?
        get() = if (Build.VERSION.SDK_INT >= 34) reportedMuteState else legacyMicrophoneMuted()

    @Suppress("DEPRECATION")
    private fun legacyMicrophoneMuted(): Boolean? = callAudioState?.isMuted
    protected open val isDialerService = false
    internal val serviceDescription: String
        get() = if (isDialerService) "default-dialer InCallService" else "companion InCallService"
    override fun onCreate() {
        super.onCreate()
        CellularEndpoint.attachManagedService(this, isDialerService)
    }

    private var mainHandler: Handler? = null

    /** The main thread's handler, for callbacks on calls no endpoint observes. Main thread. */
    internal fun handler(): Handler = mainHandler ?: Handler(mainLooper).also { mainHandler = it }

    override fun onCallAdded(call: Call) {
        CellularEndpoint.callAdded(this, call, ::handler)
    }

    override fun onCallRemoved(call: Call) {
        CellularEndpoint.callRemoved(this, call)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        // The initial snapshot still arrives here on API 34+, before any mute change event.
        if (reportedMuteState == null) reportedMuteState = audioState.isMuted
    }

    override fun onMuteStateChanged(isMuted: Boolean) {
        reportedMuteState = isMuted
    }

    override fun onDestroy() {
        try { CellularEndpoint.detachManagedService(this) } finally { super.onDestroy() }
    }
}
