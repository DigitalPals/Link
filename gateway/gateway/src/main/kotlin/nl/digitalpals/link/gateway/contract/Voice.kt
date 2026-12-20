package nl.digitalpals.link.gateway.contract

import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import kotlinx.serialization.Serializable

const val MEDIA_PATH = "/gateway/v1/media"
const val MEDIA_FEATURE = "media"

/** Single-dialog notification. Neither the digest nor the binding belongs in diagnostics. */
@Serializable
class MediaReady(val binding: String, val dialog: String) : Message {
    init { require(token(binding) && token(dialog) && binding != dialog) }

    companion object {
        fun forCall(binding: String, callId: String): MediaReady {
            require(callId.isNotBlank())
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(callId.encodeToByteArray())
            return MediaReady(binding, java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest))
        }
    }
}

const val VOICE_PATH = "/gateway/v1/voice"
const val SIP_PORT = 5061
const val REGISTER_SECONDS = 300
const val INCOMING_TARGET = "link-incoming"
const val CALLER_HEADER = "X-Link-Caller"
val voiceCodecs = listOf("opus/48000/2", "PCMU/8000", "PCMA/8000")

private val accountPattern = Regex("pixel-[0-9a-f]{32}")

// The host and trust anchor come only from the pairing. No generated toString.
@Serializable
class VoiceProfile(val binding: String, val account: String, val password: String) : Message {
    init {
        require(token(binding) && accountPattern.matches(account))
        require(token(password) && password != binding)
    }

    fun matches(claim: Claim) = binding == claim.binding && password != claim.credential
}

/** Use the accepted lifetime and monotonic elapsed time, including sleep. */
class Registration(
    val account: String,
    val authenticated: Boolean,
    val lifetimeSeconds: Int,
    val ageMillis: Long,
) {
    fun current(expected: String) =
        accountPattern.matches(expected) && account == expected && authenticated &&
            lifetimeSeconds in 1..REGISTER_SECONDS && ageMillis in 0 until lifetimeSeconds * 1000L
}

enum class Admission { admit, busy, unavailable }

// The selected route must be explicit. Check and reserve the line atomically.
fun Routes.admitCall(selected: Boolean, registered: Boolean, occupied: Boolean) = when {
    !selected -> Admission.unavailable
    occupied -> Admission.busy
    !calls || !registered -> Admission.unavailable
    else -> Admission.admit
}

private val dutchTarget = Regex("""\+31(?:[1-7][0-9]{8}|8[58][0-9]{7}|800[0-9]{4,7})""")
private val belgianMobile = Regex("""\+324[5-9][0-9]{7}""")

/** Selected locally by the APK before any services start. Neither the voice
 * credentials nor a command, caller header or SIM change can override it. */
enum class DialingProfile(val id: String) {
    NL_ODIDO("nl-odido"),
    NL_GENERIC("nl-generic"),
    BE_GENERIC("be-generic");

    fun accepts(user: String) = when (this) {
        NL_ODIDO -> user == "1233" || dutchTarget.matches(user)
        NL_GENERIC -> dutchTarget.matches(user)
        BE_GENERIC -> belgianMobile.matches(user)
    }

    // Only for a new caller ID or SMS from the selected SIM. The same digits
    // in a dial string, contact or saved receipt could be a Dutch number.
    internal fun incomingMobile(raw: String): String {
        if (this != BE_GENERIC || raw.length != 10 || raw[0] != '0') return raw
        val candidate = "+32" + raw.drop(1)
        return candidate.takeIf(belgianMobile::matches) ?: raw
    }

    companion object {
        private val installed = java.util.concurrent.atomic.AtomicReference<DialingProfile>()

        fun install(id: String) {
            check(installed.compareAndSet(null, entries.single { it.id == id }))
        }

        // Standalone JVM callers retain the legacy profile. The Android app
        // installs its immutable selection in GatewayApp's first initializer.
        internal val current get() = installed.get() ?: NL_ODIDO
    }
}

/** Only Link's canonical Request-URI user. No overrides or local normalization. */
fun dialTarget(user: String) = DialingProfile.current.accepts(user)

enum class Presentation { allowed, restricted, unavailable, unknown }

private val international = Regex("""\+[1-9][0-9]{5,14}""")
private val national = Regex("0[1-9][0-9]{8}")

/** Private SIP header value. Check presentation before looking at any digits. */
fun incomingCaller(presentation: Presentation, number: String?): String =
    DialingProfile.current.incomingCaller(presentation, number)

internal fun DialingProfile.incomingCaller(presentation: Presentation, number: String?): String {
    if (presentation == Presentation.restricted) return "restricted"
    if (presentation != Presentation.allowed || number == null) return "unavailable"
    val candidate = when {
        this != DialingProfile.BE_GENERIC && national.matches(number) -> "+31" + number.drop(1)
        number.startsWith("00") -> "+" + number.drop(2)
        else -> incomingMobile(number)
    }
    return candidate.takeIf(international::matches) ?: "unavailable"
}

/** Report.audio checks idle capabilities only. Never open a tap for a poll. */
data class AudioPreflight(val helper: Signal, val digitalMethod: Signal) {
    fun signal() = if (helper == Signal.ready) digitalMethod else helper
}

enum class MediaState { verifying, verified, failed }

/** Fresh evidence for this call only. Start verifying when both legs connect. */
data class DigitalAudio(val cellularToSip: Signal, val sipToCellular: Signal) {
    fun verify(previous: MediaState, elapsedMillis: Long): MediaState = when {
        previous == MediaState.failed || elapsedMillis < 0 -> MediaState.failed
        previous == MediaState.verifying && elapsedMillis >= SETUP_MILLIS -> MediaState.failed
        cellularToSip == Signal.ready && sipToCellular == Signal.ready -> MediaState.verified
        previous == MediaState.verified -> MediaState.failed
        pendingOrReady(cellularToSip) && pendingOrReady(sipToCellular) -> MediaState.verifying
        else -> MediaState.failed
    }

    private fun pendingOrReady(signal: Signal) = signal == Signal.unknown || signal == Signal.ready

    companion object {
        const val SETUP_MILLIS = 8_000L
        val format = PcmFormat.WIDEBAND
    }
}

fun keypadTone(connected: Boolean, digit: Char) = connected && digit in "0123456789*#"
