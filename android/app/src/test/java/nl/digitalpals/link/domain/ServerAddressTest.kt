package nl.digitalpals.link.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.digitalpals.link.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings › Server address: which addresses count, and how they are shown (as LinkKit's `ServerAddress`). */
class ServerAddressTest {
    @Serializable
    data class Case(val input: String, val address: String? = null, val kind: String? = null)

    @Serializable
    data class Vectors(val cases: List<Case>)

    private val vectors: List<Case> by lazy {
        Json { ignoreUnknownKeys = true }.decodeFromString<Vectors>(RepoFiles.text("server/callsvc/contract/testdata/server_addresses.json")).cases
    }

    /**
     * contract.NormalizeServerAddress's vectors: the app takes exactly the addresses the server
     * lists (contract 3.1), in the same form but for the app's trailing slash, of the same kind.
     */
    @Test
    fun normalizeApiAndKindMatchTheSharedVectors() {
        assertTrue("expected the shared vectors", vectors.size >= 20)
        for (v in vectors) {
            val got = EnrollLink.normalizeApi(v.input)
            if (v.address == null) {
                assertNull(v.input, got)
                continue
            }
            assertEquals(v.input, "${v.address}/", got)
            val kind = when (ServerAddress.kindOf(got!!)) {
                ServerAddress.Kind.HOME -> "home"
                ServerAddress.Kind.TAILSCALE -> "tailscale"
            }
            assertEquals(v.input, v.kind, kind)
        }
    }

    @Test
    fun tailscaleAddressesAndNamesAreTailscaleTheRestIsHome() {
        assertEquals(ServerAddress.Kind.HOME, ServerAddress.kind("10.42.0.66"))
        assertEquals(ServerAddress.Kind.HOME, ServerAddress.kind("192.168.178.20"))
        assertEquals(ServerAddress.Kind.HOME, ServerAddress.kind("172.16.0.5"))
        assertEquals(ServerAddress.Kind.TAILSCALE, ServerAddress.kind("100.101.102.103"))
        assertEquals(ServerAddress.Kind.TAILSCALE, ServerAddress.kind("100.64.0.1"))
        assertEquals(ServerAddress.Kind.TAILSCALE, ServerAddress.kind("100.127.255.254"))
        assertEquals(ServerAddress.Kind.HOME, ServerAddress.kind("100.128.0.1"))
        assertEquals(ServerAddress.Kind.TAILSCALE, ServerAddress.kind("demo-pbx.tail1234.ts.net"))
        assertEquals(ServerAddress.Kind.TAILSCALE, ServerAddress.kindOf("https://100.101.102.103:8443/"))
        assertEquals("Home network", ServerAddress.Kind.HOME.label)
        assertEquals("Tailscale", ServerAddress.Kind.TAILSCALE.label)
    }

    // ---- the addresses the phone knows, and their order (contract 3.1) ----------------------

    private val home = "https://10.42.0.66:8443/"
    private val tsIp = "https://100.101.102.103:8443/"
    private val tsName = "https://demo-pbx.tail1234.ts.net:8443/"

    @Test
    fun theServersListReplacesTheOldOneUnlessItIsEmpty() {
        val listed = listOf("https://10.42.0.66:8443", "https://100.101.102.103:8443", "https://demo-pbx.tail1234.ts.net:8443")
        assertEquals(listOf(home, tsIp, tsName), ServerAddress.learn(emptyList(), listed))
        // The whole list replaces the one before.
        assertEquals(listOf(tsIp), ServerAddress.learn(listOf(home, tsIp, tsName), listOf("https://100.101.102.103:8443")))
        // An empty or missing list (an older server) keeps it.
        assertEquals(listOf(home, tsIp), ServerAddress.learn(listOf(home, tsIp), emptyList()))
        // Entries that aren't home network or Tailscale addresses are ignored, and each counts once.
        assertEquals(
            listOf(tsIp),
            ServerAddress.learn(emptyList(), listOf("https://8.8.8.8:8443", "http://10.42.0.66:8443", "https://100.101.102.103:8443", "https://100.101.102.103:8443/")),
        )
        // Nothing usable: as an empty list.
        assertEquals(listOf(home), ServerAddress.learn(listOf(home), listOf("https://link.example.com:8443")))
        // At most eight.
        val many = (1..10).map { "https://10.42.0.$it:8443" }
        assertEquals((1..8).map { "https://10.42.0.$it:8443/" }, ServerAddress.learn(emptyList(), many))
    }

    @Test
    fun anAddressChosenByHandIsRememberedFirst() {
        assertEquals(listOf(tsIp), ServerAddress.remember(emptyList(), tsIp))
        assertEquals(listOf(home, tsIp), ServerAddress.remember(listOf(tsIp), home))
        assertEquals(listOf(tsIp, home), ServerAddress.remember(listOf(home, tsIp), tsIp))
        val many = (1..8).map { "https://10.42.0.$it:8443/" }
        assertEquals(listOf(tsIp) + many.take(7), ServerAddress.remember(many, tsIp))
    }

    @Test
    fun onTheHomeNetworkHomeAddressesComeFirst() {
        // In use: the Tailscale name. The server lists home, Tailscale address, Tailscale name.
        val order = ServerAddress.order(
            inUse = tsName,
            server = listOf(home, tsIp, tsName),
            previous = "https://10.42.0.67:8443/",
            chosen = listOf(tsName, "https://192.168.1.20:8443/"),
            onHomeNetwork = true,
        )
        // Home first (in use none of them, then the server's order, then the rest), then Tailscale (in use first).
        assertEquals(listOf(home, "https://10.42.0.67:8443/", "https://192.168.1.20:8443/", tsName, tsIp), order)
    }

    @Test
    fun awayFromHomeTailscaleAddressesComeFirst() {
        val order = ServerAddress.order(
            inUse = home,
            server = listOf(home, tsIp, tsName),
            previous = null,
            chosen = listOf(home),
            onHomeNetwork = false,
        )
        assertEquals(listOf(tsIp, tsName, home), order)
        // The address in use leads its kind.
        assertEquals(
            listOf(tsName, tsIp, home),
            ServerAddress.order(inUse = tsName, server = listOf(home, tsIp, tsName), previous = home, chosen = emptyList(), onHomeNetwork = false),
        )
        // A phone without the server's list (an older server) still knows its own and its previous address.
        assertEquals(
            listOf(tsIp, home),
            ServerAddress.order(inUse = home, server = emptyList(), previous = tsIp, chosen = emptyList(), onHomeNetwork = false),
        )
    }

    @Test
    fun homeOrderingNeedsALocalSubnetWithAnEnrolledServerAddress() {
        val local = ServerAddress.LocalAddress("10.42.1.254", 23)
        val other = ServerAddress.LocalAddress("192.168.178.20", 24)
        assertTrue(ServerAddress.onHomeNetwork(listOf(local), listOf(tsName, home)))
        assertTrue(ServerAddress.onHomeNetwork(listOf(other), listOf("https://192.168.178.77:8443/")))
        assertEquals(false, ServerAddress.onHomeNetwork(listOf(other), listOf(tsIp, home)))
        assertEquals(false, ServerAddress.onHomeNetwork(listOf(local.copy(prefix = 24)), listOf(home)))
        assertEquals(false, ServerAddress.onHomeNetwork(emptyList(), listOf(home)))
        assertEquals(false, ServerAddress.onHomeNetwork(listOf(local), listOf(tsIp, tsName)))
    }

    @Test
    fun aTypedAddressKeepsThePortInUse() {
        val current = "https://10.42.0.66:8443/"
        assertEquals("https://100.101.102.103:8443/", ServerAddress.normalize("100.101.102.103", current))
        assertEquals("https://100.101.102.103:9443/", ServerAddress.normalize("100.101.102.103", "https://10.42.0.66:9443/"))
        assertEquals("https://100.101.102.103:8443/", ServerAddress.normalize(" https://100.101.102.103:8443 ", "https://10.42.0.66:9443/"))
        assertEquals("https://demo-pbx.tail1234.ts.net:8443/", ServerAddress.normalize("Demo-Pbx.tail1234.ts.net", current))
    }

    @Test
    fun onlyHomeNetworkAndTailscaleAddressesAreAccepted() {
        val current = "https://10.42.0.66:8443/"
        assertNull(ServerAddress.normalize("203.0.113.7", current))
        assertNull(ServerAddress.normalize("link.example.com", current))
        assertNull(ServerAddress.normalize("http://100.101.102.103", current))
        assertNull(ServerAddress.normalize("100.101.102.103/v1", current))
        assertNull(ServerAddress.normalize("100.101.102.103:70000", current))
        assertNull(ServerAddress.normalize("", current))
    }

    @Test
    fun theUsualPortIsLeftOut() {
        assertEquals("10.42.0.66", ServerAddress.display("https://10.42.0.66:8443/"))
        assertEquals("100.101.102.103:9443", ServerAddress.display("https://100.101.102.103:9443/"))
        assertEquals("demo-pbx.tail1234.ts.net", ServerAddress.display("https://demo-pbx.tail1234.ts.net:8443/"))
    }

    @Test
    fun useAgainWritesThePortOnlyWhenItDiffers() {
        assertEquals("10.42.0.66", ServerAddress.input("https://10.42.0.66:8443/", "https://100.101.102.103:8443/"))
        assertEquals("10.42.0.66:8443", ServerAddress.input("https://10.42.0.66:8443/", "https://100.101.102.103:9443/"))
        assertEquals("10.42.0.66:9443", ServerAddress.input("https://10.42.0.66:9443/", "https://100.101.102.103:8443/"))
        assertEquals("10.42.0.66:9443", ServerAddress.input("https://10.42.0.66:9443/", "https://100.101.102.103:9443/"))
        val previous = "https://10.42.0.66:8443/"
        val current = "https://100.101.102.103:9443/"
        assertEquals(previous, ServerAddress.normalize(ServerAddress.input(previous, current), current))
    }

    @Test
    fun theConfirmationNamesTheKeyAndTheAddress() {
        assertEquals(
            "It's your Link server: its key matches (q3Vx Tz8L Ka2M). Switch to 100.101.102.103 (Tailscale)? " +
                "Calls, texts and updates then use this address.",
            AddressText.confirm("q3Vx Tz8L Ka2M", "100.101.102.103", ServerAddress.Kind.TAILSCALE),
        )
    }
}
