package nl.digitalpals.link.sip

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import nl.digitalpals.link.domain.AudioRoute
import nl.digitalpals.link.domain.VoiceBoost

/** The SIP account the call service issued at enrollment; host is the API's host. */
data class SipConfig(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val realm: String,
    val transports: List<String>,
) {
    override fun toString(): String = "SipConfig($host:$port, $username)"
}

enum class SipLegState { DIALING, RINGING, CONNECTED, ENDED, FAILED }

/** The one SIP leg Link ever has: the join leg to `attach<token>`. */
data class SipLeg(
    val callId: String,
    val state: SipLegState,
    val codec: String? = null,
    val muted: Boolean = false,
    /** Receive gain requested for this leg ([LouderVoice]). */
    val boost: VoiceBoost = VoiceBoost.OFF,
    val routes: List<AudioRoute> = emptyList(),
    val route: AudioRoute? = null,
    /** Set on FAILED: the leg never connected. */
    val failure: String? = null,
) {
    val isOver: Boolean get() = state == SipLegState.ENDED || state == SipLegState.FAILED
}

/**
 * What the call code needs from a SIP stack. Linphone implements it; PJSIP
 * would slot in behind the same interface (design README section 4.4).
 * Link never registers while idle: it only places join INVITEs.
 */
interface SipEngine {
    val leg: StateFlow<SipLeg?>

    /**
     * One report for each leg that connected, when that leg ends (also by an error): its audio's
     * numbers, how often its output and the phone's network changed, and how it ended.
     */
    val reports: Flow<LegReport> get() = emptyFlow()

    /** Places `sip:<extension>@host` with `X-Link-Call-Id`, TCP first, then UDP. */
    fun join(config: SipConfig, extension: String, callId: String, deadlineAtMs: Long)

    /** BYE, or CANCEL before the leg is answered. */
    fun hangup()

    fun setMuted(muted: Boolean)

    fun setSpeakerMuted(muted: Boolean) {}

    /** Every join starts without extra playback gain. */
    fun setBoost(boost: VoiceBoost) {}

    fun sendDtmf(digit: Char)

    fun selectRoute(routeId: String)

    /**
     * A call is about to need SIP (ringing, or while POST /v1/calls runs): start the stack
     * and set up the account now, so [join] only has to invite. No REGISTER and no call
     * audio mode: nothing a person or the network notices. [unprepare], a [join] or a
     * timeout of its own ends it.
     */
    fun prepare(config: SipConfig) {}

    /** The call [prepare] was for ended without a join (declined, missed, answered elsewhere). */
    fun unprepare() {}

    /** A one-off REGISTER, then an unregister: does the server accept this account? */
    suspend fun checkAccount(config: SipConfig): Boolean

    /** Forget the leg once the call screen has shown its end. */
    fun reset()
}
