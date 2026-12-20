package nl.digitalpals.link.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Pins
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Connect at home's rules: which addresses count, key comparison, the PIN and the words of each refusal. */
class LanPairingTest {
    @Test
    fun manualEnrollmentAcceptsThePrivateAddressFromTheConsole() {
        for (host in listOf("10.55.1.4", "172.20.3.8", "192.168.23.40")) {
            assertEquals("https://$host:8443/", EnrollLink.normalizeApi(host))
        }
    }

    @Test
    fun onlyLiteralHomeAddressesOnTheLinkPort() {
        assertEquals("https://10.42.0.66:8443/", LanPairing.candidate("10.42.0.66", 8443))
        assertEquals("https://10.42.1.255:8443/", LanPairing.candidate("10.42.1.255", 8443))
        assertEquals("https://10.42.0.0:8443/", LanPairing.candidate("10.42.0.0", 8443))
        // Another port, public IP, name, tunnel, loopback, IPv6 or sloppy literal: never.
        assertNull(LanPairing.candidate("10.42.0.66", 9443))
        assertNull(LanPairing.candidate("10.42.0.66", 443))
        for (host in listOf("10.42.2.1", "10.11.0.66", "172.20.2.3", "192.168.1.20")) {
            assertEquals("https://$host:8443/", LanPairing.candidate(host, 8443))
        }
        for (host in listOf("127.0.0.1", "8.8.8.8", "172.15.0.1", "172.32.0.1", "192.169.1.2", "169.254.1.2")) {
            assertNull(LanPairing.candidate(host, 8443))
        }
        assertNull(LanPairing.candidate("100.88.44.22", 8443))
        assertNull(LanPairing.candidate("demo-pbx.local", 8443))
        assertNull(LanPairing.candidate("link.example.ts.net", 8443))
        assertNull(LanPairing.candidate("fe80::1", 8443))
        assertNull(LanPairing.candidate("010.42.0.66", 8443))
        assertNull(LanPairing.candidate("10.42.0.66.", 8443))
        assertNull(LanPairing.candidate("10.42.0.256", 8443))
        assertNull(LanPairing.candidate("10.42.0", 8443))
        assertNull(LanPairing.candidate("", 8443))
        assertNull(LanPairing.candidate(null, 8443))
    }

    @Serializable
    data class Announcement(val local: String, val prefix: Int, val host: String, val port: Int, val accepted: Boolean)

    @Test
    fun onlyOnLinkPrivateServersAreDiscovered() {
        val vectors = Json.decodeFromString<List<Announcement>>(RepoFiles.text("server/callsvc/contract/testdata/lan_discovery.json"))
        assertTrue(vectors.isNotEmpty())
        for (v in vectors) {
            val link = ServerAddress.LocalAddress(v.local, v.prefix)
            assertEquals(v.toString(), v.accepted, link.contains(v.host) && LanPairing.candidate(v.host, v.port) != null)
        }
    }

    @Test
    fun compareTheInstallationKey() {
        val pin = "q3VxTz8LKa2MbP0uYc7Wd1Ne5Rf9Gh3Jk6Lm2Np4Qs8"
        assertTrue(Pins.isWellFormed(pin))
        assertEquals("q3Vx Tz8L Ka2M", LanPairing.fingerprint(pin))
        assertEquals("Server key q 3 V x, T z 8 L, K a 2 M", LanPairing.spokenFingerprint(pin))
    }

    @Test
    fun aPinIsSixAsciiDigits() {
        assertTrue(LanPairing.validPin("012345"))
        assertTrue(LanPairing.validPin("000000"))
        assertFalse(LanPairing.validPin("01234"))
        assertFalse(LanPairing.validPin("0123456"))
        assertFalse(LanPairing.validPin("01234a"))
        assertFalse(LanPairing.validPin("01234 "))
        // Other scripts' digits are digits to Character.isDigit, not to Link.
        assertFalse(LanPairing.validPin("٠١٢٣٤٥"))
        assertFalse(LanPairing.validPin("０１２３４５"))
    }

    @Test
    fun modesAndWhatPhonesShows() {
        assertEquals(LanPairing.Mode.SETUP, LanPairing.Mode.of("setup"))
        assertEquals(LanPairing.Mode.JOIN, LanPairing.Mode.of("join"))
        assertEquals(LanPairing.Mode.LOCKED, LanPairing.Mode.of("locked"))
        assertNull(LanPairing.Mode.of("open"))
        assertNull(LanPairing.Mode.of(null))
        assertEquals(LanPairing.PinStatus.SET, LanPairing.status(LanPairing.Mode.JOIN))
        assertEquals(LanPairing.PinStatus.NOT_SET, LanPairing.status(LanPairing.Mode.LOCKED))
        assertEquals(LanPairing.PinStatus.NOT_SET, LanPairing.status(LanPairing.Mode.SETUP))
        assertEquals(LanPairing.PinStatus.UNKNOWN, LanPairing.status(null))
        assertEquals("Set · new phones enter it on home Wi-Fi", LanPairing.pinSubtitle(LanPairing.PinStatus.SET))
        assertEquals("3 of 6 digits entered", LanPairing.spokenCount(3))
    }

    @Test
    fun refusals() {
        assertEquals(LanPairing.UNREACHABLE, LanPairing.problem(null))
        assertEquals(LanPairing.HOME_ONLY, LanPairing.problem(ApiException(403, "home_lan_only")))
        assertEquals(LanPairing.WRONG_PIN, LanPairing.problem(ApiException(403, "forbidden")))
        assertEquals("Too many tries. Try again in 42 seconds.", LanPairing.problem(ApiException(429, "rate_limited", retryAfterS = 42)))
        assertEquals("Too many tries. Try again in 15 minutes.", LanPairing.problem(ApiException(429, "rate_limited", retryAfterS = 900)))
        assertEquals(LanPairing.DEVICE_LIMIT, LanPairing.problem(ApiException(409, "device_limit_reached")))
        assertEquals(LanPairing.BAD_PIN, LanPairing.problem(ApiException(422, "invalid_field", field = "pin")))
        assertEquals("The Link server refused this phone (internal).", LanPairing.problem(ApiException(500, "internal")))
    }
}
