package nl.digitalpals.link.gateway

import java.security.cert.X509Certificate
import nl.digitalpals.link.gateway.contract.*

/** One inspection. Lost call control withdraws the incoming account even if its SIP grant is still fresh. */
class VoiceCheck(
    helper: Signal,
    supported: Boolean = false,
    val control: Boolean? = null,
    registered: Boolean = false,
) {
    val audio = AudioPreflight(helper, if (supported) Signal.ready else Signal.unavailable).signal()
    val incomingSip = if (registered && control == true) Signal.ready else Signal.unavailable
}

/** Only delivered after a pinned exchange. Neither the profile nor the certificate is persisted. */
class VoiceSession internal constructor(
    val server: String,
    val subscription: Int,
    val profile: VoiceProfile,
    val certificate: X509Certificate,
    val rootAudio: Boolean = false,
) {
    fun same(other: VoiceSession) = server == other.server && subscription == other.subscription &&
        rootAudio == other.rootAudio &&
        profile.binding == other.profile.binding && profile.account == other.profile.account &&
        profile.password == other.profile.password && certificate == other.certificate
}

/** Request-URI only. A body, display name or asserted identity cannot select the mobile target. */
fun linkTarget(message: String): String? {
    val lines = message.lineSequence().iterator()
    val user = Regex("""INVITE sips?:([^@ ]+)@[^ @]+ SIP/2\.0""")
        .matchEntire(lines.next())?.groupValues?.get(1)?.takeIf(::dialTarget) ?: return null
    for (line in lines) {
        if (line.isEmpty()) return user
        val name = line.substringBefore(':').trim().lowercase()
        if (name.startsWith("x-vsa-") || name.startsWith("x-link-") ||
            name in setOf("replaces", "join", "refer-to", "x-sim", "x-dial")) return null
    }
    return null
}

fun linkHost(host: String) = privateIPv4(host)
