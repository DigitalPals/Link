package nl.digitalpals.link.gateway

import io.github.sparkcyf.voicesipagent.pjsua2.PjsipConfig
import io.github.sparkcyf.voicesipagent.pjsua2.PjsipEndpoint
import io.github.sparkcyf.voicesipagent.pjsua2.SipTransport
import io.github.sparkcyf.voicesipagent.pjsua2.SrtpPolicy
import io.github.sparkcyf.voicesipagent.pjsua2.TlsCertificates
import io.github.sparkcyf.voicesipagent.pjsua2.TlsPolicy
import java.net.Inet4Address

/** Construct an idle endpoint. No DNS, registration, permission prompt or SIM access. */
internal fun linkVoice(server: Inet4Address, account: String, password: String, caPem: String): PjsipEndpoint {
    require(server.isSiteLocalAddress) { "A private LAN address is required" }
    require(account.matches(Regex("[a-zA-Z0-9._-]{1,64}")) && password.isNotBlank()) {
        "A SIP account and password are required"
    }
    return PjsipEndpoint(
        PjsipConfig(
            server = requireNotNull(server.hostAddress),
            port = SipTransport.TLS.defaultPort,
            transport = SipTransport.TLS,
            username = account,
            password = password,
            tls = TlsPolicy(verifyServer = true, caPem = TlsCertificates.normalize(caPem)),
            srtp = SrtpPolicy.MANDATORY,
        ),
    )
}
