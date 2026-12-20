package nl.digitalpals.link.gateway

import io.github.sparkcyf.voicesipagent.pjsua2.SipTransport
import io.github.sparkcyf.voicesipagent.pjsua2.SrtpPolicy
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class LinkVoiceTest {
    private val lan = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)) as Inet4Address

    @Test fun endpointIsIdlePrivateAndAuthenticated() {
        val endpoint = linkVoice(lan, "gateway-test", "dummy", TEST_CERT_PEM)
        assertFalse(endpoint.status.ready)
        assertEquals("stopped", endpoint.status.detail)
        with(endpoint.config) {
            assertEquals(SipTransport.TLS, transport)
            assertEquals(5061, port)
            assertTrue(tls.verifyServer)
            assertEquals(TEST_CERT_PEM.trim(), tls.caPem?.trim())
            assertEquals(SrtpPolicy.MANDATORY, srtp)
            assertTrue(acceptOnlyFromServer)
            for (sensitive in listOf(username, password, server, "BEGIN", "pbx.test")) {
                assertFalse(toString().contains(sensitive))
            }
        }
    }

    @Test fun refusesNonLocalOrIncompleteConfiguration() {
        val outside = InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)) as Inet4Address
        assertThrows(IllegalArgumentException::class.java) { linkVoice(outside, "gw", "x", TEST_CERT_PEM) }
        assertThrows(IllegalArgumentException::class.java) { linkVoice(lan, "gw@other", "x", TEST_CERT_PEM) }
        assertThrows(IllegalArgumentException::class.java) { linkVoice(lan, "gw", "", TEST_CERT_PEM) }
        assertThrows(IllegalArgumentException::class.java) { linkVoice(lan, "gw", "x", "") }
    }
}
