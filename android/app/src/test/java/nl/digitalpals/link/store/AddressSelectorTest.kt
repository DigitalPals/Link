package nl.digitalpals.link.store

import android.app.Application
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.Pins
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
 * Link picks the server's address by itself (contract 3.1, “The app rule”): against local HTTPS
 * servers, “a” and “b” are the same server (one key) at two addresses, “other” a server with
 * another key, and a closed port an address that doesn't answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AddressSelectorTest {
    private companion object {
        // Made up for the test; built so the repository's secret scan doesn't mistake them for real ones.
        val FAKE_TOKEN = listOf("test", "token", "value").joinToString("-")
        val FAKE_SIP = listOf("test", "sip", "credential").joinToString("-")
        const val DEVICE_ID = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
    }

    private val serverCert = HeldCertificate.Builder().commonName("link-callsvc").build()
    private val otherCert = HeldCertificate.Builder().commonName("someone-else").build()
    private lateinit var a: MockWebServer
    private lateinit var b: MockWebServer
    private lateinit var other: MockWebServer
    private lateinit var dir: File
    private lateinit var scope: CoroutineScope
    private lateinit var single: ExecutorCoroutineDispatcher

    private class TestBox : SecretBox {
        override fun seal(plain: ByteArray) = plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        override fun open(sealed: ByteArray) = sealed.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        override fun destroy() {}
    }

    private class NoSip : SipEngine {
        override val leg: StateFlow<SipLeg?> = MutableStateFlow(null)
        override fun join(config: SipConfig, extension: String, callId: String, deadlineAtMs: Long) {}
        override fun hangup() {}
        override fun setMuted(muted: Boolean) {}
        override fun sendDtmf(digit: Char) {}
        override fun selectRoute(routeId: String) {}
        override suspend fun checkAccount(config: SipConfig) = true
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
        a = https(serverCert)
        b = https(serverCert)
        other = https(otherCert)
        dir = Files.createTempDirectory("link-selector").toFile()
        single = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        scope = CoroutineScope(SupervisorJob() + single)
    }

    @After
    fun tearDown() {
        scope.cancel()
        single.close()
        a.close()
        b.close()
        other.close()
        dir.deleteRecursively()
    }

    private fun base(server: MockWebServer) = "https://127.0.0.1:${server.port}/"

    /** An address where nothing listens. */
    private fun closed(): String {
        val s = MockWebServer().apply { start() }
        val port = s.port
        s.close()
        return "https://127.0.0.1:$port/"
    }

    private fun credentials(inUse: String, listed: List<String> = emptyList(), previous: String? = null) = Credentials(
        apiBase = inUse,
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
        previousApiBase = previous,
        serverAddresses = listed,
    )

    private val box = TestBox()
    private val file by lazy { File(dir, "credentials.bin") }

    private inner class Rig(
        saved: Credentials,
        var home: Boolean = true,
        var busy: Boolean = false,
        probe: (suspend (String, String) -> AddressProbe)? = null,
        debounceMs: Long = 1000,
        var now: Long = 0,
    ) {
        var addressChanged = 0
        val account: Account

        init {
            CredentialStore(file, box).save(saved)
            account = Account(
                scope = scope,
                store = CredentialStore(file, box),
                prefs = AppPrefs(RuntimeEnvironment.getApplication()),
                cache = RecentsCache(File(dir, "recents.json")),
                push = NoPush(),
                sip = NoSip(),
                appVersion = "0.2.0 (5)",
                deviceName = { "Galaxy Z Fold8" },
                onAddressChanged = { addressChanged++ },
            )
        }

        val selector = if (probe == null) {
            AddressSelector(scope, account, onHomeNetwork = { home }, callLive = { busy }, clock = { now }, debounceMs = debounceMs)
        } else {
            AddressSelector(scope, account, onHomeNetwork = { home }, callLive = { busy }, probe = probe, clock = { now }, debounceMs = debounceMs)
        }

        fun stored(): Credentials? = CredentialStore(file, box).load()

        suspend fun choose(): AddressChoice = withTimeout(20_000) { withContext(single) { selector.choose() } }
    }

    private fun ok(body: String) = MockResponse.Builder().code(200).body(body).build()
    private fun health() = ok(RepoFiles.fixture("health.json"))

    private fun MockWebServer.takeAll(): List<RecordedRequest> = generateSequence { takeRequest(0, TimeUnit.SECONDS) }.toList()

    // ---- choosing -------------------------------------------------------------------------

    @Test
    fun theFirstAddressThatAnswersIsUsed() = runBlocking {
        val gone = closed()
        // Match device_view's push_key_set. A missing key would also trigger a rotation
        // that could reach the server before the concurrent history read.
        val saved = credentials(inUse = gone, listed = listOf(gone, base(b)))
            .copy(pushKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        val r = Rig(saved)
        val device = RepoFiles.fixture("device_view.json")
        b.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/v1/health" -> health()
                "/v1/devices/self" -> ok(device)
                "/v1/history" -> ok("""{"entries":[]}""")
                else -> MockResponse.Builder().code(404).build()
            }
        }
        assertEquals(AddressChoice.Switched(base(b)), r.choose())
        // The health check, without the token, chose it; then this device and the history are read there.
        val probe = b.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1/health", probe.url.encodedPath)
        assertNull(probe.headers["Authorization"])
        val after = listOf(b.takeRequest(5, TimeUnit.SECONDS)!!, b.takeRequest(5, TimeUnit.SECONDS)!!)
        assertEquals(setOf("/v1/devices/self", "/v1/history"), after.map { it.url.encodedPath }.toSet())
        assertTrue(after.all { it.headers["Authorization"] == "Bearer $FAKE_TOKEN" })
        assertEquals(0, a.requestCount)
        // Switched and kept: the old address is the previous one, the rest unchanged.
        val now = r.stored()!!
        assertEquals(base(b), now.apiBase)
        assertEquals(gone, now.previousApiBase)
        assertEquals(listOf(gone, base(b)), now.serverAddresses)
        assertEquals(saved.pushKey, now.pushKey)
        assertEquals(now, r.account.credentials.value)
        assertEquals(1, r.addressChanged)
        // Everything follows: the API, SMS and calls (SIP to the same host).
        assertEquals(base(b), r.account.api()!!.baseUrl.toString())
        assertEquals("127.0.0.1", r.account.backend()!!.sip.host)
    }

    @Test
    fun theAddressInUseStaysWhenItAnswersFirst() = runBlocking {
        val r = Rig(credentials(inUse = base(a), listed = listOf(base(a), base(b))))
        a.enqueue(health())
        assertEquals(AddressChoice.Kept, r.choose())
        assertEquals(1, a.requestCount)
        assertEquals(0, b.requestCount)
        assertEquals(credentials(inUse = base(a), listed = listOf(base(a), base(b))), r.stored())
        assertEquals(0, r.addressChanged)
    }

    @Test
    fun anotherKeyStopsTheSearchAndIsReportedAsAPinMismatch() = runBlocking {
        val gone = closed()
        val saved = credentials(inUse = gone, listed = listOf(gone, base(other), base(b)))
        val r = Rig(saved)
        b.enqueue(health())
        assertEquals(AddressChoice.PinMismatch, r.choose())
        // Nothing reached the other server (the handshake failed), and no address was tried after it.
        assertEquals(0, other.requestCount)
        assertEquals(0, b.requestCount)
        assertTrue(r.account.line.value.pinMismatch)
        assertEquals(saved, r.stored())
        assertEquals(0, r.addressChanged)
    }

    @Test
    fun whenNoneAnswersTheAddressInUseStays() = runBlocking {
        val gone = closed()
        val alsoGone = closed()
        val saved = credentials(inUse = gone, listed = listOf(gone, alsoGone))
        val r = Rig(saved)
        assertEquals(AddressChoice.NoneAnswered, r.choose())
        assertEquals(saved, r.stored())
        assertEquals(0, r.addressChanged)
        assertFalse(r.account.line.value.pinMismatch)
    }

    @Test
    fun oneKnownAddressNeedsNoChoice() = runBlocking {
        // An older server lists none, and the phone never switched: nothing is asked.
        val r = Rig(credentials(inUse = base(a)))
        assertEquals(AddressChoice.Kept, r.choose())
        assertEquals(0, a.requestCount)
    }

    @Test
    fun theOrderFollowsTheNetwork() = runBlocking {
        val home = "https://10.42.0.66:8443/"
        val tsIp = "https://100.101.102.103:8443/"
        val tsName = "https://demo-pbx.tail1234.ts.net:8443/"
        val tried = mutableListOf<String>()
        val r = Rig(
            credentials(inUse = home, listed = listOf(home, tsIp, tsName)),
            home = false,
            probe = { address, _ -> tried += address; AddressProbe.UNREACHABLE },
        )
        assertEquals(AddressChoice.NoneAnswered, r.choose())
        assertEquals(listOf(tsIp, tsName, home), tried)

        tried.clear()
        r.home = true
        assertEquals(AddressChoice.NoneAnswered, r.choose())
        assertEquals(listOf(home, tsIp, tsName), tried)
    }

    @Test
    fun theProbeTrustsOnlyTheEnrolledPin() = runBlocking {
        val pins = mutableListOf<String>()
        val r = Rig(
            credentials(inUse = base(a), listed = listOf(base(a), base(b))),
            probe = { _, pin -> pins += pin; AddressProbe.UNREACHABLE },
        )
        r.choose()
        assertEquals(listOf(Pins.spkiPin(serverCert.certificate)), pins.distinct())
    }

    // ---- not during a call ----------------------------------------------------------------

    @Test
    fun aLiveCallIsNeverMovedAndTheChoiceFollowsItsEnd() = runBlocking {
        val gone = closed()
        val saved = credentials(inUse = gone, listed = listOf(gone, base(b)))
        val r = Rig(saved, busy = true)
        assertEquals(AddressChoice.CallLive, r.choose())
        assertEquals(0, b.requestCount)
        assertEquals(saved, r.stored())

        // The call ended: Link chooses again.
        b.enqueue(health())
        r.busy = false
        withContext(single) { r.selector.callEnded() }
        withTimeout(10_000) { while (r.account.credentials.value!!.apiBase != base(b)) delay(20) }
        assertEquals(base(b), r.stored()!!.apiBase)

        // Ending a call when nothing waited for it chooses nothing.
        withContext(single) { r.selector.callEnded() }
        delay(200)
        assertEquals(1, b.takeAll().count { it.url.encodedPath == "/v1/health" })
    }

    @Test
    fun aCallThatStartsWhileCheckingKeepsTheAddress() = runBlocking {
        val gone = closed()
        val saved = credentials(inUse = gone, listed = listOf(gone, base(b)))
        lateinit var r: Rig
        r = Rig(saved, probe = { address, _ ->
            if (address == base(b)) {
                r.busy = true
                AddressProbe.ANSWERED
            } else {
                AddressProbe.UNREACHABLE
            }
        })
        assertEquals(AddressChoice.CallLive, r.choose())
        assertEquals(saved, r.stored())
        assertEquals(0, r.addressChanged)
    }

    // ---- triggers -------------------------------------------------------------------------

    @Test
    fun triggersCoalesceIntoOneChoiceAtATime() = runBlocking {
        var gate = CompletableDeferred<Unit>()
        val inFlight = AtomicInteger()
        var most = 0
        val runs = AtomicInteger()
        val home = "https://10.42.0.66:8443/"
        val tsIp = "https://100.101.102.103:8443/"
        val r = Rig(
            credentials(inUse = home, listed = listOf(home, tsIp)),
            probe = { address, _ ->
                if (address == home) runs.incrementAndGet()
                most = maxOf(most, inFlight.incrementAndGet())
                gate.await()
                inFlight.decrementAndGet()
                AddressProbe.UNREACHABLE
            },
            debounceMs = 50,
        )
        // A start, the foreground and a failed request while one choice runs: they wait for it.
        val first = async { r.choose() }
        delay(100)
        withContext(single) {
            r.selector.request()
            r.selector.request()
        }
        val second = async { r.choose() }
        delay(100)
        assertEquals(1, runs.get())
        gate.complete(Unit)
        assertEquals(AddressChoice.NoneAnswered, first.await())
        assertEquals(AddressChoice.NoneAnswered, second.await())
        delay(100)
        assertEquals(1, runs.get())

        // A network change while one runs: it runs once more for the new network.
        gate = CompletableDeferred()
        val third = async { r.choose() }
        delay(100)
        withContext(single) {
            r.selector.networkChanged()
        }
        delay(200)
        assertEquals(2, runs.get())
        gate.complete(Unit)
        assertEquals(AddressChoice.NoneAnswered, third.await())
        assertEquals(3, runs.get())
        assertEquals(1, most)
    }

    @Test
    fun networkChangesAreDebounced() = runBlocking {
        val runs = AtomicInteger()
        val home = "https://10.42.0.66:8443/"
        val r = Rig(
            credentials(inUse = home, listed = listOf(home, "https://100.101.102.103:8443/")),
            probe = { address, _ -> if (address == home) runs.incrementAndGet(); AddressProbe.UNREACHABLE },
            debounceMs = 300,
        )
        withContext(single) {
            r.selector.networkChanged()
            r.selector.networkChanged()
            r.selector.networkChanged()
        }
        delay(150)
        assertEquals(0, runs.get())
        delay(600)
        assertEquals(1, runs.get())
    }

    @Test
    fun anUnreachableAddressInUseChoosesAgainButNotOverAndOver() = runBlocking {
        val runs = AtomicInteger()
        val home = "https://10.42.0.66:8443/"
        val r = Rig(
            credentials(inUse = home, listed = listOf(home, "https://100.101.102.103:8443/")),
            probe = { address, _ -> if (address == home) runs.incrementAndGet(); AddressProbe.UNREACHABLE },
        )
        withContext(single) { r.selector.unreachable() }
        withTimeout(5_000) { while (runs.get() < 1) delay(10) }
        delay(100)
        // Every failed request says so; a choice that just ran isn't run again at once.
        r.now += 5_000
        withContext(single) { r.selector.unreachable() }
        delay(200)
        assertEquals(1, runs.get())
        r.now += 30_000
        withContext(single) { r.selector.unreachable() }
        withTimeout(5_000) { while (runs.get() < 2) delay(10) }
        // A network change always chooses.
        r.now += 1_000
        withContext(single) { r.selector.request() }
        withTimeout(5_000) { while (runs.get() < 3) delay(10) }
    }

    @Test
    fun theAccountSaysWhenTheAddressInUseCantBeReached() = runBlocking {
        val gone = closed()
        var unreachable = 0
        CredentialStore(file, box).save(credentials(inUse = gone))
        val account = Account(
            scope = scope,
            store = CredentialStore(file, box),
            prefs = AppPrefs(RuntimeEnvironment.getApplication()),
            cache = RecentsCache(File(dir, "recents.json")),
            push = NoPush(),
            sip = NoSip(),
            appVersion = "0.2.0 (5)",
            deviceName = { "Galaxy Z Fold8" },
            onUnreachable = { unreachable++ },
        )
        account.refreshDevice()
        assertEquals(1, unreachable)
        // The call manager's requests and the event stream (CallManager.Listener).
        account.onReachable(false)
        assertEquals(2, unreachable)
        account.onReachable(true)
        assertEquals(2, unreachable)
        // A changed key is no reason to try another address.
        account.onPinMismatch()
        assertEquals(2, unreachable)
        assertEquals(ServerAddress.Kind.HOME, ServerAddress.kindOf(gone))
    }
}
