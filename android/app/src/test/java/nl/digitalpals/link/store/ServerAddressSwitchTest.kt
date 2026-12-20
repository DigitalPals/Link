package nl.digitalpals.link.store

import android.app.Application
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.Pins
import nl.digitalpals.link.domain.AddressText
import nl.digitalpals.link.domain.EnrollTarget
import nl.digitalpals.link.domain.ServerAddress
import nl.digitalpals.link.sip.SipConfig
import nl.digitalpals.link.sip.SipEngine
import nl.digitalpals.link.sip.SipLeg
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Settings › Server address: switching the enrolled server between two of its
 * addresses (home network and Tailscale) without enrolling again, against local
 * HTTPS servers. “Old” and “new” are the same server (one key) at two addresses;
 * “other” is a server with another key.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ServerAddressSwitchTest {
    private companion object {
        // Made up for the test; built so the repository's secret scan doesn't mistake them for real ones.
        val FAKE_TOKEN = listOf("test", "token", "value").joinToString("-")
        val FAKE_SIP = listOf("test", "sip", "credential").joinToString("-")
        const val PUSH_KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        const val DEVICE_ID = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
        const val VERSION = "0.2.0 (5)"
    }

    private val serverCert = HeldCertificate.Builder().commonName("link-callsvc").build()
    private val otherCert = HeldCertificate.Builder().commonName("someone-else").build()
    private lateinit var old: MockWebServer
    private lateinit var new: MockWebServer
    private lateinit var other: MockWebServer
    private lateinit var dir: File
    private lateinit var scope: CoroutineScope
    private lateinit var single: ExecutorCoroutineDispatcher

    /** XORs instead of the Keystore; [failSeal] makes the next save fail before it writes. */
    private class TestBox : SecretBox {
        @Volatile var failSeal = false
        override fun seal(plain: ByteArray): ByteArray {
            if (failSeal) throw IOException("disk full")
            return plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        }
        override fun open(sealed: ByteArray) = sealed.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        override fun destroy() {}
    }

    /** Records the SIP accounts tried, and answers [ok]; [onCheck] runs during each try. */
    private class CheckingSip(var ok: Boolean = true, private val onCheck: () -> Unit = {}) : SipEngine {
        val checked = mutableListOf<SipConfig>()
        override val leg: StateFlow<SipLeg?> = MutableStateFlow(null)
        override fun join(config: SipConfig, extension: String, callId: String, deadlineAtMs: Long) {}
        override fun hangup() {}
        override fun setMuted(muted: Boolean) {}
        override fun sendDtmf(digit: Char) {}
        override fun selectRoute(routeId: String) {}
        override suspend fun checkAccount(config: SipConfig): Boolean {
            synchronized(checked) { checked += config }
            onCheck()
            return ok
        }
        override fun reset() {}
    }

    private class NoPush : PushTokens {
        override val available = true
        override suspend fun token(): String? = null
        override suspend fun delete() {}
    }

    private fun https(cert: HeldCertificate) = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        start()
    }

    @Before
    fun setUp() {
        old = https(serverCert)
        new = https(serverCert)
        other = https(otherCert)
        dir = Files.createTempDirectory("link-address").toFile()
        single = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        scope = CoroutineScope(SupervisorJob() + single)
    }

    @After
    fun tearDown() {
        scope.cancel()
        single.close()
        old.close()
        new.close()
        other.close()
        dir.deleteRecursively()
    }

    /** The addresses as a person types them: the servers listen on the loopback address. */
    private fun typed(server: MockWebServer) = "127.0.0.1:${server.port}"
    private fun base(server: MockWebServer) = "https://127.0.0.1:${server.port}/"

    private fun credentials() = Credentials(
        apiBase = base(old),
        pin = Pins.spkiPin(serverCert.certificate),
        deviceId = DEVICE_ID,
        deviceName = "Galaxy Z Fold8",
        enrolledAt = "2026-12-10T20:15:00Z",
        apiToken = FAKE_TOKEN,
        sipUsername = "dev-9b1e4c2a5d3f4a6b8c7d1e2f3a4b5c6d",
        sipPassword = FAKE_SIP,
        sipRealm = "link",
        sipPort = 5060,
        sipTransports = listOf("tcp", "udp"),
        pushKey = PUSH_KEY,
    )

    private val box = TestBox()
    private val file by lazy { File(dir, "credentials.bin") }

    private inner class Rig(
        saved: Credentials = credentials(),
        val sip: CheckingSip = CheckingSip(),
        callLive: () -> Boolean = { false },
    ) {
        var addressChanged = 0
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        val account: Account

        init {
            CredentialStore(file, box).save(saved)
            account = Account(
                scope = scope,
                store = CredentialStore(file, box),
                prefs = prefs,
                cache = RecentsCache(File(dir, "recents.json")),
                push = NoPush(),
                sip = sip,
                appVersion = VERSION,
                deviceName = { "Galaxy Z Fold8" },
                callLive = callLive,
                onAddressChanged = { addressChanged++ },
            )
        }

        val changer = AddressChanger(scope, account)

        /** The blob on disk, read as a new start of the app would. */
        fun stored(): Credentials? = CredentialStore(file, box).load()
    }

    private fun ok(body: String) = MockResponse.Builder().code(200).body(body).build()
    private fun health() = ok(RepoFiles.fixture("health.json"))

    private fun device(id: String = DEVICE_ID, enabled: Boolean = true, addresses: List<String>? = null): MockResponse {
        val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture("device_view.json")).jsonObject.toMutableMap()
        fixture["device_id"] = JsonPrimitive(id)
        fixture["enabled"] = JsonPrimitive(enabled)
        fixture["app_version"] = JsonPrimitive(VERSION)
        if (addresses != null) fixture["server_addresses"] = JsonArray(addresses.map(::JsonPrimitive))
        return ok(kotlinx.serialization.json.JsonObject(fixture).toString())
    }

    private fun unauthorized() = MockResponse.Builder().code(401)
        .body("""{"error":{"code":"unauthorized","message":"unknown token"}}""").build()

    private fun MockWebServer.takeAll(): List<RecordedRequest> = generateSequence { takeRequest(0, TimeUnit.SECONDS) }.toList()

    private fun RecordedRequest.line() = "$method ${url.encodedPath}"

    private suspend fun AddressChanger.settled(): AddressChangeState? =
        withTimeout(10_000) { state.first { it == null || !it.busy } }

    // ---- the switch ---------------------------------------------------------------------

    @Test
    fun switchesToAnotherAddressOfTheSameServerAndKeepsIt() = runBlocking {
        val r = Rig()
        new.enqueue(health())
        new.enqueue(device())

        val check = r.account.checkAddress(typed(new)) as AddressCheck.Ok
        assertEquals(base(new), check.apiBase)
        assertEquals("127.0.0.1", check.display.substringBefore(':'))
        assertEquals(Pins.displayPrefix(credentials().pin), check.pinPrefix)
        // Checking sends nothing but the health probe, without the token, and changes nothing.
        val probe = new.takeAll().single()
        assertEquals("GET /v1/health", probe.line())
        assertNull(probe.headers["Authorization"])
        assertEquals(base(old), r.account.credentials.value!!.apiBase)
        assertEquals(base(old), r.stored()!!.apiBase)

        assertNull(r.account.switchAddress(check.apiBase))
        val confirm = new.takeAll().single()
        assertEquals("GET /v1/devices/self", confirm.line())
        assertEquals("Bearer $FAKE_TOKEN", confirm.headers["Authorization"])
        // Calling was tried at the new host before anything was saved.
        assertEquals(listOf("127.0.0.1"), r.sip.checked.map { it.host })

        val now = r.account.credentials.value!!
        assertEquals(base(new), now.apiBase)
        assertEquals(base(old), now.previousApiBase)
        // The address chosen by hand is kept among those the phone knows (contract 3.1).
        assertEquals(credentials().copy(apiBase = base(new), previousApiBase = base(old), chosenAddresses = listOf(base(new))), now)
        // Kept: a new start of the app (an app update, a reboot) uses the new address.
        assertEquals(now, r.stored())
        assertEquals(1, r.addressChanged)
        assertTrue(r.account.line.value.reachable == true)
        assertTrue(r.account.line.value.sipOk == true)

        // Everything follows the new address: the API, SMS, the call backend and SIP.
        assertEquals(base(new), r.account.api()!!.baseUrl.toString())
        assertEquals("127.0.0.1", r.account.backend()!!.sip.host)
        assertEquals("127.0.0.1", r.account.sipConfig(now).host)
        new.enqueue(ok(RepoFiles.fixture("history_response.json")))
        new.enqueue(ok("""{"entries":[]}"""))
        r.account.refreshRecents()
        assertTrue(new.takeAll().all { it.url.encodedPath == "/v1/history" })
        // The old address was never asked anything.
        assertEquals(0, old.requestCount)
    }

    @Test
    fun switchesBackToTheAddressItUsedBefore() = runBlocking {
        val r = Rig()
        new.enqueue(health())
        new.enqueue(device())
        withContext(single) {
            r.changer.open()
            r.changer.setInput(typed(new))
            r.changer.check()
        }
        assertEquals(AddressChangeState.Step.CONFIRM, r.changer.settled()!!.step)
        withContext(single) { r.changer.confirm() }
        assertNull(r.changer.settled())
        assertEquals(base(new), r.account.credentials.value!!.apiBase)

        // Settings offers the old address again.
        old.enqueue(health())
        old.enqueue(device())
        withContext(single) { r.changer.open() }
        assertEquals(ServerAddress.display(base(old)), r.changer.state.value!!.previous)
        withContext(single) { r.changer.useAgain() }
        assertEquals(AddressChangeState.Step.CONFIRM, r.changer.settled()!!.step)
        withContext(single) { r.changer.confirm() }
        assertNull(r.changer.settled())
        val back = r.account.credentials.value!!
        assertEquals(base(old), back.apiBase)
        assertEquals(base(new), back.previousApiBase)
        assertEquals(back, r.stored())
        assertEquals(2, r.addressChanged)
    }

    @Test
    fun aPausedPhoneSwitchesWithoutTheSipCheck() = runBlocking {
        val r = Rig()
        // What the server answers a paused phone: it matched the token, and refuses the request.
        new.enqueue(
            MockResponse.Builder().code(403)
                .body("""{"error":{"code":"device_disabled","message":"this device is disabled"}}""").build(),
        )
        assertNull(r.account.switchAddress(base(new)))
        assertTrue(r.sip.checked.isEmpty())
        assertEquals(base(new), r.stored()!!.apiBase)
        assertTrue(r.account.line.value.disabled)
        assertNull(r.account.line.value.sipOk)

        // A device view that says it is paused counts the same.
        val back = Rig(saved = credentials().copy(apiBase = base(new)))
        old.enqueue(device(enabled = false))
        assertNull(back.account.switchAddress(base(old)))
        assertTrue(back.sip.checked.isEmpty())
        assertTrue(back.account.line.value.disabled)
    }

    // ---- refused: nothing changes ---------------------------------------------------------

    private fun Rig.assertUnchanged() {
        assertEquals(credentials(), account.credentials.value)
        assertEquals(credentials(), stored())
        assertEquals(0, addressChanged)
    }

    @Test
    fun aDegradedServerIsStillAnotherAddressOfTheSameServer() = runBlocking {
        // `degraded` (200, the same shape) says Link is up with a problem: the address is still Link's.
        val r = Rig()
        new.enqueue(ok(RepoFiles.fixture("health_degraded.json")))
        val check = r.account.checkAddress(typed(new)) as AddressCheck.Ok
        assertEquals(base(new), check.apiBase)
        assertEquals("GET /v1/health", new.takeAll().single().line())
        r.assertUnchanged()
    }

    @Test
    fun aServerWithAnotherKeyIsRefusedBeforeAnythingIsSent() = runBlocking {
        val r = Rig()
        assertEquals(AddressCheck.Bad(AddressText.PIN_MISMATCH), r.account.checkAddress(typed(other)))
        // Even straight to the switch: the handshake fails before the token could be sent.
        assertEquals(AddressText.PIN_MISMATCH, r.account.switchAddress(base(other)))
        assertEquals(0, other.requestCount)
        assertTrue(r.sip.checked.isEmpty())
        r.assertUnchanged()
    }

    @Test
    fun anAddressThatDoesNotAnswerChangesNothing() = runBlocking {
        val r = Rig()
        val closed = MockWebServer().apply { start() }
        val port = closed.port
        closed.close()
        assertEquals(AddressCheck.Bad(AddressText.UNREACHABLE), r.account.checkAddress("127.0.0.1:$port"))
        assertEquals(AddressText.UNREACHABLE, r.account.switchAddress("https://127.0.0.1:$port/"))
        r.assertUnchanged()
    }

    @Test
    fun aServerThatDoesNotKnowThisPhoneChangesNothingAndKeepsItEnrolled() = runBlocking {
        val r = Rig()
        new.enqueue(unauthorized())
        assertEquals(AddressText.UNKNOWN_DEVICE, r.account.switchAddress(base(new)))
        // A 401 at an address being tried is no sign-out.
        assertTrue(r.account.enrolled)
        assertFalse(r.account.signedOutByServer.value)
        new.enqueue(device(id = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"))
        assertEquals(AddressText.UNKNOWN_DEVICE, r.account.switchAddress(base(new)))
        assertTrue(r.sip.checked.isEmpty())
        r.assertUnchanged()
    }

    @Test
    fun anAddressWhereCallsCannotConnectChangesNothing() = runBlocking {
        val r = Rig(sip = CheckingSip(ok = false))
        new.enqueue(device())
        assertEquals(AddressText.SIP_FAILED, r.account.switchAddress(base(new)))
        assertEquals(listOf("127.0.0.1"), r.sip.checked.map { it.host })
        r.assertUnchanged()
    }

    @Test
    fun aLiveCallBlocksTheSwitch() = runBlocking {
        val r = Rig(callLive = { true })
        assertEquals(AddressCheck.Bad(AddressText.CALL_LIVE), r.account.checkAddress(typed(new)))
        assertEquals(AddressText.CALL_LIVE, r.account.switchAddress(base(new)))
        assertEquals(0, new.requestCount)
        r.assertUnchanged()
    }

    @Test
    fun aCallThatStartsDuringTheSwitchKeepsTheOldAddress() = runBlocking {
        var live = false
        // The call rings while calling is being tried at the new address, the last step before saving.
        val r = Rig(sip = CheckingSip(onCheck = { live = true }), callLive = { live })
        new.enqueue(device())
        assertEquals(AddressText.CALL_LIVE, r.account.switchAddress(base(new)))
        r.assertUnchanged()
    }

    @Test
    fun aFailedSaveChangesNothing() = runBlocking {
        val r = Rig()
        new.enqueue(device())
        box.failSeal = true
        assertEquals(AddressText.SAVE_FAILED, r.account.switchAddress(base(new)))
        box.failSeal = false
        r.assertUnchanged()
        assertEquals(base(old), r.account.api()!!.baseUrl.toString())
    }

    @Test
    fun theSameOrAPublicAddressIsRefusedWithoutAsking() = runBlocking {
        val r = Rig()
        assertEquals(AddressCheck.Bad(AddressText.SAME), r.account.checkAddress(typed(old)))
        assertEquals(AddressCheck.Bad(AddressText.SAME), r.account.checkAddress("https://127.0.0.1:${old.port}"))
        assertEquals(AddressCheck.Bad(AddressText.NOT_PRIVATE), r.account.checkAddress("203.0.113.7"))
        assertEquals(AddressCheck.Bad(AddressText.NOT_PRIVATE), r.account.checkAddress("link.example.com"))
        assertEquals(0, old.requestCount)
        r.assertUnchanged()
    }

    // ---- the dialog: cancel and errors ------------------------------------------------------

    @Test
    fun cancelAfterTheCheckChangesNothing() = runBlocking {
        val r = Rig()
        new.enqueue(health())
        withContext(single) {
            r.changer.open()
            r.changer.setInput(typed(new))
            r.changer.check()
        }
        val confirm = r.changer.settled()!!
        assertEquals(AddressChangeState.Step.CONFIRM, confirm.step)
        assertEquals(ServerAddress.Kind.HOME, confirm.kind)
        withContext(single) { r.changer.cancel() }
        assertNull(r.changer.state.value)
        // Only the health probe reached the server: the token was never sent.
        assertEquals(listOf("GET /v1/health"), new.takeAll().map { it.line() })
        r.assertUnchanged()
    }

    @Test
    fun cancelWhileCheckingDropsTheLateAnswer() = runBlocking {
        val r = Rig()
        new.enqueue(health().newBuilder().headersDelay(500, TimeUnit.MILLISECONDS).build())
        withContext(single) {
            r.changer.open()
            r.changer.setInput(typed(new))
            r.changer.check()
        }
        assertEquals(AddressChangeState.Step.CHECKING, r.changer.state.value!!.step)
        withContext(single) { r.changer.cancel() }
        Thread.sleep(800)
        assertNull(r.changer.state.value)
        r.assertUnchanged()
    }

    @Test
    fun aRefusedSwitchShowsWhyAndKeepsTheDialogOpen() = runBlocking {
        val r = Rig()
        new.enqueue(health())
        new.enqueue(unauthorized())
        withContext(single) {
            r.changer.open()
            r.changer.setInput(typed(new))
            r.changer.check()
        }
        assertEquals(AddressChangeState.Step.CONFIRM, r.changer.settled()!!.step)
        withContext(single) { r.changer.confirm() }
        val after = r.changer.settled()!!
        assertEquals(AddressChangeState.Step.EDIT, after.step)
        assertEquals(AddressText.UNKNOWN_DEVICE, after.error)
        assertEquals(typed(new), after.input)
        r.assertUnchanged()
    }

    @Test
    fun signOutClosesTheDialog() = runBlocking {
        val r = Rig()
        withContext(single) {
            r.changer.open()
            r.changer.setInput(typed(new))
        }
        withContext(single) { r.changer.close() }
        assertNull(r.changer.state.value)
    }

    // ---- upgrade --------------------------------------------------------------------------

    @Test
    fun credentialsFromTheLastVersionKeepTheirAddress() = runBlocking {
        // As the previous Link wrote them: no previous address.
        val json = """{"api_base":"https://10.42.0.66:8443/","pin":"${credentials().pin}","device_id":"$DEVICE_ID",""" +
            """"device_name":"Galaxy Z Fold8","enrolled_at":"2026-12-10T20:15:00Z","api_token":"$FAKE_TOKEN",""" +
            """"sip_username":"dev-x","sip_password":"$FAKE_SIP","sip_realm":"link","sip_port":5060,""" +
            """"sip_transports":["tcp","udp"],"push_key":"$PUSH_KEY"}"""
        file.writeBytes(box.seal(json.encodeToByteArray()))
        val loaded = CredentialStore(file, box).load()!!
        assertEquals("https://10.42.0.66:8443/", loaded.apiBase)
        assertNull(loaded.previousApiBase)
        assertEquals(PUSH_KEY, loaded.pushKey)
        // Without the server's addresses: the phone knows only its own until it reads them.
        assertEquals(emptyList<String>(), loaded.serverAddresses)
        assertEquals(emptyList<String>(), loaded.chosenAddresses)
    }

    // ---- the server's addresses (contract 3.1) ----------------------------------------------

    private val listed = listOf("https://10.42.0.66:8443", "https://100.101.102.103:8443", "https://demo-pbx.tail1234.ts.net:8443")
    private val kept = listed.map { "$it/" }

    @Test
    fun enrollingKeepsTheServersAddresses() = runBlocking {
        val r = Rig()
        new.enqueue(ok(RepoFiles.fixture("enroll_response.json")))
        assertNull(r.account.enroll(EnrollTarget(base(new), "ABCDEFGHJKMN", credentials().pin)))
        val c = r.stored()!!
        assertEquals(base(new), c.apiBase)
        assertEquals(kept, c.serverAddresses)
        // The address enrolled with is known too, also when the server doesn't list it.
        assertEquals(listOf(base(new)), c.chosenAddresses)
        assertEquals(c, r.account.credentials.value)
    }

    @Test
    fun eachReadOfThisDeviceReplacesTheServersAddresses() = runBlocking {
        val r = Rig()
        old.enqueue(device(addresses = listed))
        r.account.refreshDevice()
        assertEquals(kept, r.stored()!!.serverAddresses)
        assertEquals(kept, r.account.credentials.value!!.serverAddresses)

        // The whole list replaces the one before; what isn't a home network or Tailscale address is ignored.
        old.enqueue(device(addresses = listOf("https://100.101.102.103:8443", "https://203.0.113.7:8443")))
        r.account.refreshDevice()
        assertEquals(listOf("https://100.101.102.103:8443/"), r.stored()!!.serverAddresses)

        // An empty or missing list (an older server) keeps it.
        old.enqueue(device(addresses = emptyList()))
        r.account.refreshDevice()
        old.enqueue(device())
        r.account.refreshDevice()
        assertEquals(listOf("https://100.101.102.103:8443/"), r.stored()!!.serverAddresses)

        // At most eight.
        old.enqueue(device(addresses = (1..10).map { "https://10.42.0.$it:8443" }))
        r.account.refreshDevice()
        assertEquals((1..8).map { "https://10.42.0.$it:8443/" }, r.stored()!!.serverAddresses)

        // Learning the addresses switches nothing.
        assertEquals(base(old), r.stored()!!.apiBase)
        assertNull(r.stored()!!.previousApiBase)
        assertEquals(0, r.addressChanged)
        assertEquals(0, new.requestCount)
    }

    @Test
    fun nothingSwitchesOnItsOwn() = runBlocking {
        val r = Rig()
        old.enqueue(device())
        r.account.refreshDevice()
        assertEquals(credentials(), r.stored())
        assertEquals(base(old), r.account.api()!!.baseUrl.toString())
        assertEquals(0, new.requestCount)
        assertEquals(0, r.addressChanged)
    }
}
