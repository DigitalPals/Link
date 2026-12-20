package nl.digitalpals.link.store

import android.app.Application
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.api.Pins
import nl.digitalpals.link.domain.EnrollTarget
import nl.digitalpals.link.domain.PushMessage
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
 * The push registration and the one-time push key request of a phone enrolled
 * before push keys (contract sections 1.1 and 1.4), against a local HTTPS server
 * with the phone's pin.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AccountTest {
    private companion object {
        // Made up for the test; built so the repository's secret scan doesn't mistake them for real ones.
        val FAKE_TOKEN = listOf("test", "token", "value").joinToString("-")
        val FAKE_SIP = listOf("test", "sip", "credential").joinToString("-")
        const val FCM_TOKEN = "EXAMPLE-fcm-registration-token"
        const val VERSION = "0.2.0 (5)"
    }

    private val serverCert = HeldCertificate.Builder().commonName("link-callsvc").addSubjectAlternativeName("localhost").build()
    private lateinit var server: MockWebServer
    private lateinit var dir: File
    private lateinit var scope: CoroutineScope

    private class PlainBox : SecretBox {
        override fun seal(plain: ByteArray) = plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        override fun open(sealed: ByteArray) = seal(sealed)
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

    private class Tokens : PushTokens {
        override val available = true
        override suspend fun token(): String = FCM_TOKEN
        override suspend fun delete() {}
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(serverCert).build().sslSocketFactory())
        server.start()
        dir = Files.createTempDirectory("link-account").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
        dir.deleteRecursively()
    }

    private fun credentials(pushKey: String? = null) = Credentials(
        apiBase = server.url("/").toString(),
        pin = Pins.spkiPin(serverCert.certificate),
        deviceId = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d",
        deviceName = "Galaxy Z Fold8",
        enrolledAt = "2026-12-10T20:15:00Z",
        apiToken = FAKE_TOKEN,
        sipUsername = "dev-9b1e4c2a5d3f4a6b8c7d1e2f3a4b5c6d",
        sipPassword = FAKE_SIP,
        sipRealm = "link",
        sipPort = 5060,
        sipTransports = listOf("tcp", "udp"),
        pushKey = pushKey,
    )

    private val store by lazy { CredentialStore(File(dir, "credentials.bin"), PlainBox()) }

    private fun account(
        saved: Credentials,
        push: PushTokens = Tokens(),
        whatsAppAlerts: () -> Boolean = { false },
        onWhatsAppAlertsRefused: () -> Unit = {},
    ): Account {
        store.save(saved)
        return Account(
            scope = scope,
            store = CredentialStore(File(dir, "credentials.bin"), PlainBox()),
            prefs = AppPrefs(RuntimeEnvironment.getApplication()),
            cache = RecentsCache(File(dir, "recents.json")),
            push = push,
            sip = NoSip(),
            appVersion = VERSION,
            deviceName = { "Galaxy Z Fold8" },
            whatsAppAlerts = whatsAppAlerts,
            onWhatsAppAlertsRefused = onWhatsAppAlertsRefused,
        )
    }

    private fun ok(body: String) = MockResponse.Builder().code(200).body(body).build()

    /** The device as the server shows it, with this build's app_version (or another one). */
    private fun device(appVersion: String = VERSION, registered: Boolean = true, pushKeySet: Boolean? = true): String {
        val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture("device_view.json")).jsonObject.toMutableMap()
        fixture["app_version"] = JsonPrimitive(appVersion)
        if (pushKeySet == null) fixture.remove("push_key_set") else fixture["push_key_set"] = JsonPrimitive(pushKeySet)
        val push = fixture.getValue("push").jsonObject.toMutableMap()
        push["registered"] = JsonPrimitive(registered)
        fixture["push"] = kotlinx.serialization.json.JsonObject(push)
        return kotlinx.serialization.json.JsonObject(fixture).toString()
    }

    private fun takeAll(): List<RecordedRequest> = generateSequence { server.takeRequest(0, java.util.concurrent.TimeUnit.SECONDS) }.toList()

    private fun RecordedRequest.line() = "$method ${url.encodedPath}"

    private fun RecordedRequest.json() = LinkJson.parseToJsonElement(body!!.utf8())

    /** `whatsapp_alerts` only after WhatsApp's status answered 200 and with its notifications on (contract 5.8). */
    @Test
    fun theRegistrationAsksForWhatsAppPushesOnlyWhenTheServerHasWhatsApp() = runBlocking {
        var alerts = false
        val a = account(credentials(pushKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"), whatsAppAlerts = { alerts })
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals("unknown or an older server: nothing to change", listOf("GET /v1/devices/self"), takeAll().map { it.line() })

        alerts = true
        server.enqueue(ok(device()))
        server.enqueue(ok(device()))
        a.refreshDevice()
        var requests = takeAll()
        assertEquals(listOf("GET /v1/devices/self", "PUT /v1/devices/self/push"), requests.map { it.line() })
        assertEquals(
            LinkJson.parseToJsonElement("""{"provider":"fcm","token":"$FCM_TOKEN","app_version":"$VERSION","whatsapp_alerts":true}"""),
            requests[1].json(),
        )
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals("settled", listOf("GET /v1/devices/self"), takeAll().map { it.line() })

        // Notifications off on this phone: registered again without it, at once.
        alerts = false
        server.enqueue(ok(device()))
        a.whatsAppAlertsChanged()
        val put = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("PUT /v1/devices/self/push", put.line())
        assertEquals(LinkJson.parseToJsonElement("""{"provider":"fcm","token":"$FCM_TOKEN","app_version":"$VERSION"}"""), put.json())
    }

    // ---- WhatsApp alerts across starts (contract 5.8), with the real controller and prefs ----

    private val prefs get() = AppPrefs(RuntimeEnvironment.getApplication())

    private fun waStatus() = nl.digitalpals.link.api.WhatsAppStatus(
        state = "connected",
        readReceipts = true,
        account = nl.digitalpals.link.api.WhatsAppAccount("+31*******78", "2026-11-02T10:15:00Z", "Link server"),
        unreadChats = 0,
        unreadMessages = 0,
    )

    /**
     * This phone's Account and WhatsApp controller, wired as the app wires them, over the app's
     * prefs. The status answers [status] (by default never: no network or a timeout).
     */
    private fun withWhatsApp(
        saved: Credentials = credentials(pushKey = heldKey),
        status: suspend () -> nl.digitalpals.link.api.WhatsAppStatus = { throw java.io.IOException("timeout") },
    ): Pair<Account, WhatsAppController> {
        val p = prefs
        val backend = WhatsAppControllerTest.FakeBackend().apply { statusAnswer = status }
        lateinit var a: Account
        val wa = WhatsAppController(
            scope = scope,
            backend = { backend },
            outbox = WhatsAppControllerTest.Outbox(),
            onSupportChanged = { a.whatsAppAlertsChanged() },
            notifyAtStart = p.whatsAppNotify,
            saveNotify = { p.whatsAppNotify = it },
            seen = p.whatsAppSeenMark,
        )
        a = account(saved, whatsAppAlerts = wa::alertsWanted, onWhatsAppAlertsRefused = wa::alertsRefused)
        return a to wa
    }

    private fun alertsOf(r: RecordedRequest) = r.json().jsonObject["whatsapp_alerts"]

    /** Waits (on the test's IO scope) until [done]; the PUTs land after their answers. */
    private fun eventually(done: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done() && System.nanoTime() < until) Thread.sleep(10)
        assertTrue("timed out", done())
    }

    @Test
    fun confirmedWhatsAppAlertsOutlastAColdStartAndANewTokenWhileTheStatusDoesntAnswer() = runBlocking {
        // An earlier start: the server's status answered 200 and the alerts were registered.
        prefs.whatsAppSeen = true
        prefs.whatsAppAlertsSent = true
        val (a, wa) = withWhatsApp()
        // This start: the status doesn't answer (no network, a timeout) …
        wa.refresh().join()
        assertEquals(WhatsAppSupport.UNKNOWN, wa.state.value.support)
        // … and the device read answers first: nothing to register again, the alerts stay.
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
        // FCM rotates the token in the background before the status answers: the alerts go with it.
        server.enqueue(ok(device()))
        a.onNewPushToken("EXAMPLE-fcm-registration-token-2")
        val put = server.takeRequest(10, TimeUnit.SECONDS)!!
        assertEquals("PUT /v1/devices/self/push", put.line())
        assertEquals(JsonPrimitive(true), alertsOf(put))
        assertTrue(prefs.whatsAppAlertsSent)
    }

    @Test
    fun notificationsTurnedOffHereLeaveTheAlertsOutEvenBeforeTheStatus() = runBlocking {
        prefs.whatsAppSeen = true
        prefs.whatsAppAlertsSent = true
        // Turned off on a start whose registration never reached the server.
        prefs.whatsAppNotify = false
        val (a, _) = withWhatsApp()
        server.enqueue(ok(device()))
        server.enqueue(ok(device()))
        a.refreshDevice()
        val requests = takeAll()
        assertEquals(listOf("GET /v1/devices/self", "PUT /v1/devices/self/push"), requests.map { it.line() })
        assertNull(alertsOf(requests[1]))
        assertFalse(prefs.whatsAppAlertsSent)
    }

    @Test
    fun aServerWithoutWhatsAppDropsTheAlertsForThisAndLaterStarts() = runBlocking {
        prefs.whatsAppSeen = true
        prefs.whatsAppAlertsSent = true
        val (a, wa) = withWhatsApp(status = { throw nl.digitalpals.link.api.ApiException(404, "not_found") })
        server.enqueue(ok(device()))
        wa.refresh().join()
        val put = server.takeRequest(10, TimeUnit.SECONDS)!!
        assertEquals("PUT /v1/devices/self/push", put.line())
        assertNull(alertsOf(put))
        eventually { !prefs.whatsAppAlertsSent }
        assertFalse(prefs.whatsAppSeen)
        // The next start, before its status answers: still none.
        val (next, _) = withWhatsApp()
        server.enqueue(ok(device()))
        next.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
        server.enqueue(ok(device()))
        next.onNewPushToken(FCM_TOKEN)
        assertNull(alertsOf(server.takeRequest(10, TimeUnit.SECONDS)!!))
    }

    @Test
    fun anOlderServerThatRefusesWhatsAppAlertsStillRegistersCallsAndTexts() = runBlocking {
        // Rolled back to a call service without WhatsApp, before this start's status said so.
        prefs.whatsAppSeen = true
        prefs.whatsAppAlertsSent = false
        val (a, wa) = withWhatsApp()
        server.enqueue(ok(device()))
        server.enqueue(MockResponse.Builder().code(400).body("""{"error":{"code":"bad_request","message":"malformed JSON request body"}}""").build())
        server.enqueue(ok(device()))
        a.refreshDevice()
        val requests = takeAll()
        assertEquals(listOf("GET /v1/devices/self", "PUT /v1/devices/self/push", "PUT /v1/devices/self/push"), requests.map { it.line() })
        assertEquals(JsonPrimitive(true), alertsOf(requests[1]))
        // Registered again at once without it: calls and texts keep their pushes.
        assertEquals(LinkJson.parseToJsonElement("""{"provider":"fcm","token":"$FCM_TOKEN","app_version":"$VERSION"}"""), requests[2].json())
        assertEquals(true, a.line.value.reachable)
        assertFalse(prefs.whatsAppAlertsSent)
        assertFalse(wa.alertsWanted())
        // Not asked again on every refresh.
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    @Test
    fun lateRegistrationFallbackCannotClearAnotherEnrollmentsAlerts() = runBlocking {
        val refused = AtomicInteger()
        val a = account(credentials(pushKey = heldKey), whatsAppAlerts = { true }, onWhatsAppAlertsRefused = { refused.incrementAndGet() })
        val puts = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath != "/v1/devices/self/push") return ok(device())
                if (puts.incrementAndGet() == 1) {
                    return MockResponse.Builder().code(400).body("""{"error":{"code":"bad_request","message":"malformed JSON request body"}}""").build()
                }
                a.signOutLocally()
                return ok(device())
            }
        }
        a.refreshDevice()
        assertEquals(2, puts.get())
        assertEquals(0, refused.get())
    }

    @Test
    fun aRegistrationRefusedForAnotherReasonKeepsTheWhatsAppAlerts() = runBlocking {
        prefs.whatsAppSeen = true
        prefs.whatsAppAlertsSent = false
        val (a, wa) = withWhatsApp()
        val refused = """{"error":{"code":"bad_request","message":"malformed JSON request body"}}"""
        server.enqueue(MockResponse.Builder().code(400).body(refused).build())
        server.enqueue(MockResponse.Builder().code(400).body(refused).build())
        a.onNewPushToken("EXAMPLE-fcm-registration-token-2")
        val tried = List(2) { server.takeRequest(10, TimeUnit.SECONDS)!! }
        assertEquals(JsonPrimitive(true), alertsOf(tried[0]))
        assertNull(alertsOf(tried[1]))
        // Refused without the field too, so it wasn't the reason: the next registration (after
        // this one, in turn) still asks for the alerts.
        server.enqueue(ok(device()))
        a.onNewPushToken("EXAMPLE-fcm-registration-token-3")
        assertEquals(JsonPrimitive(true), alertsOf(server.takeRequest(10, TimeUnit.SECONDS)!!))
        assertTrue(prefs.whatsAppSeen)
        assertTrue(wa.alertsWanted())
        eventually { prefs.whatsAppAlertsSent }
    }

    @Test
    fun aNewEnrollmentAsksForWhatsAppAlertsOnlyAfterItsOwnStatus() = runBlocking {
        val enrolled = RepoFiles.fixture("enroll_response.json")
        val statusAnswered = CompletableDeferred<Unit>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/v1/enroll" -> ok(enrolled)
                else -> ok(device())
            }
        }
        prefs.whatsAppSeen = true
        prefs.whatsAppAlertsSent = true
        val (a, wa) = withWhatsApp(status = { statusAnswered.await(); waStatus() })
        // A sign-out forgets both.
        a.signOutLocally()
        assertFalse(prefs.whatsAppSeen)
        assertFalse(prefs.whatsAppAlertsSent)
        // Left behind by an earlier enrollment all the same (a sign-out clears them).
        prefs.whatsAppSeen = true
        prefs.whatsAppAlertsSent = true
        assertNull(a.enroll(EnrollTarget(server.url("/").toString(), "ABCD-EFGH", Pins.spkiPin(serverCert.certificate))))
        val enroll = takeAll().single { it.url.encodedPath == "/v1/enroll" }
        assertNull(enroll.json().jsonObject.getValue("push").jsonObject["whatsapp_alerts"])
        assertFalse(prefs.whatsAppAlertsSent)
        assertFalse(wa.alertsWanted())
        // Before its status: nothing more to register.
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
        // Its status answers 200: now the alerts.
        val refresh = wa.refresh()
        statusAnswered.complete(Unit)
        refresh.join()
        eventually { prefs.whatsAppAlertsSent }
        val put = takeAll().last { it.url.encodedPath == "/v1/devices/self/push" }
        assertEquals(JsonPrimitive(true), alertsOf(put))
    }

    @Test
    fun turningWhatsAppNotificationsOffAndOnQuicklyLeavesTheServerWithTheLastChoice() = runBlocking {
        var alerts = true
        prefs.whatsAppAlertsSent = true
        val first = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val puts = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath == "/v1/devices/self/push" && puts.getAndIncrement() == 0) {
                    first.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                return ok(device())
            }
        }
        val a = account(credentials(pushKey = heldKey), whatsAppAlerts = { alerts })
        // Off: its registration is on its way …
        alerts = false
        a.whatsAppAlertsChanged()
        assertTrue(first.await(10, TimeUnit.SECONDS))
        // … and on again before it lands.
        alerts = true
        a.whatsAppAlertsChanged()
        release.countDown()
        val off = server.takeRequest(10, TimeUnit.SECONDS)!!
        val on = server.takeRequest(10, TimeUnit.SECONDS)
        assertNull(alertsOf(off))
        assertEquals("the last choice reaches the server", JsonPrimitive(true), on?.let(::alertsOf))
        eventually { prefs.whatsAppAlertsSent }
    }

    @Test
    fun aDisabledPhoneCannotGetTheWhatsAppBackendUntilItIsEnabledAgain() = runBlocking {
        val a = account(credentials(pushKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"))
        assertTrue(a.whatsAppBackend() != null)
        server.enqueue(errorAnswer(403, "device_disabled"))
        a.refreshDevice()
        assertTrue(a.line.value.disabled)
        assertNull(a.whatsAppBackend())
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertFalse(a.line.value.disabled)
        assertTrue(a.whatsAppBackend() != null)
        val enabled = a.line.value.device!!
        a.onDevice(enabled.copy(enabled = false))
        assertNull(a.whatsAppBackend())
        a.onDevice(enabled)
        assertTrue(a.whatsAppBackend() != null)
    }

    @Test
    fun aNewVersionRegistersPushWithItsAppVersion() = runBlocking {
        val a = account(credentials(pushKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"))
        server.enqueue(ok(device(appVersion = "0.1.0 (1)")))
        server.enqueue(ok(device()))
        a.refreshDevice()
        val requests = takeAll()
        assertEquals(listOf("GET /v1/devices/self", "PUT /v1/devices/self/push"), requests.map { it.line() })
        assertEquals(
            LinkJson.parseToJsonElement("""{"provider":"fcm","token":"$FCM_TOKEN","app_version":"$VERSION"}"""),
            requests[1].json(),
        )
        // Settled: the next refresh only reads the device.
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    /** FCM's token, which [current] replaces; the first read is held until [release]. */
    private class RotatingTokens : PushTokens {
        override val available = true
        @Volatile var current = FCM_TOKEN
        val firstRead = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private val reads = AtomicInteger()
        override suspend fun token(): String {
            val t = current
            if (reads.getAndIncrement() == 0) {
                firstRead.complete(Unit)
                release.await()
            }
            return t
        }
        override suspend fun delete() {}
    }

    @Test
    fun overlappingRegistrationsLeaveTheServerWithTheNewestToken() = runBlocking {
        val newToken = "EXAMPLE-fcm-registration-token-2"
        val tokens = RotatingTokens()
        val a = account(credentials(pushKey = heldKey), tokens)
        server.enqueue(ok(device(registered = false)))
        server.enqueue(ok(device()))
        server.enqueue(ok(device()))
        // A refresh reads the old token, and FCM issues a new one before it is sent …
        val refresh = scope.launch { a.refreshDevice() }
        tokens.firstRead.await()
        tokens.current = newToken
        a.onNewPushToken(newToken)
        // (… where a registration that didn't wait its turn would go first.)
        delay(300)
        tokens.release.complete(Unit)
        refresh.join()
        val requests = List(3) { server.takeRequest(10, TimeUnit.SECONDS)!! }
        assertEquals(listOf("GET /v1/devices/self", "PUT /v1/devices/self/push", "PUT /v1/devices/self/push"), requests.map { it.line() })
        // … so the last registration the server gets carries the new one.
        assertEquals(JsonPrimitive(FCM_TOKEN), requests[1].json().jsonObject["token"])
        assertEquals(JsonPrimitive(newToken), requests[2].json().jsonObject["token"])
    }

    @Test
    fun aLateAnswerForASignedOutDeviceDoesntSignOutTheNextOne() = runBlocking {
        val newId = "4d2c8e1a-0b3f-4e5d-9a7c-6f1e2d3c4b5a"
        val enrolled = LinkJson.parseToJsonElement(RepoFiles.fixture("enroll_response.json")).jsonObject.toMutableMap()
        val newDevice = enrolled.getValue("device").jsonObject.toMutableMap()
        newDevice["device_id"] = JsonPrimitive(newId)
        enrolled["device"] = JsonObject(newDevice)
        val rotating = CompletableDeferred<Unit>()
        val answer = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/v1/devices/self" -> ok(device())
                "/v1/devices/self/rotate" -> {
                    rotating.complete(Unit)
                    answer.await(10, TimeUnit.SECONDS)
                    errorAnswer(401, "unauthorized")
                }
                "/v1/enroll" -> ok(JsonObject(enrolled).toString())
                else -> MockResponse.Builder().code(404).build()
            }
        }
        val a = account(credentials(pushKey = null))
        val previous = a.whatsAppBackend()!!
        val refresh = scope.launch { a.refreshDevice() }
        rotating.await()
        // Signed out and enrolled again while the old device's push-key request is on its way …
        a.signOutLocally()
        assertNull(a.enroll(EnrollTarget(server.url("/").toString(), "ABCD-EFGH", Pins.spkiPin(serverCert.certificate))))
        assertEquals(newId, a.credentials.value?.deviceId)
        // … so its late 401 belongs to the old device: the new one stays signed in.
        answer.countDown()
        refresh.join()
        assertEquals(newId, a.credentials.value?.deviceId)
        assertFalse(a.signedOutByServer.value)
        // A delayed callback from the previous enrollment must never use the new device's token.
        val failure = runCatching { previous.status() }.exceptionOrNull()
        assertEquals(401, (failure as? nl.digitalpals.link.api.ApiException)?.httpStatus)
        assertFalse(takeAll().any { it.url.encodedPath.startsWith("/v1/whatsapp/") })
    }

    @Test
    fun anOlderInstallAsksForAPushKeyOnceAndStoresIt() = runBlocking {
        val a = account(credentials(pushKey = null))
        server.enqueue(ok(device()))
        server.enqueue(ok(RepoFiles.fixture("rotate_push_key_response.json")))
        a.refreshDevice()
        val requests = takeAll()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), requests.map { it.line() })
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("rotate_push_key_request.json")), requests[1].json())

        val key = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8"
        assertEquals(key, a.credentials.value!!.pushKey)
        // The other credentials are untouched, and the key is sealed with them.
        assertEquals(FAKE_TOKEN, a.credentials.value!!.apiToken)
        assertEquals(key, CredentialStore(File(dir, "credentials.bin"), PlainBox()).load()!!.pushKey)

        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    @Test
    fun aRefusedPushKeyRequestIsNotRepeatedInThisRun() = runBlocking {
        val a = account(credentials(pushKey = null))
        server.enqueue(ok(device()))
        server.enqueue(MockResponse.Builder().code(400).body("""{"error":{"code":"invalid_request","message":"unknown field push_key"}}""").build())
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
        assertNull(a.credentials.value!!.pushKey)
        assertTrue("still signed in", a.enrolled)

        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    private fun errorAnswer(status: Int, code: String) =
        MockResponse.Builder().code(status).body("""{"error":{"code":"$code","message":"test"}}""").build()

    @Test
    fun aServerErrorRateLimitOrPausedPhoneIsAskedAgainAtTheNextRefresh() = runBlocking {
        val a = account(credentials(pushKey = null))
        for (answer in listOf(errorAnswer(500, "internal"), errorAnswer(503, "service_unavailable"), errorAnswer(429, "rate_limited"), errorAnswer(403, "device_disabled"))) {
            server.enqueue(ok(device()))
            server.enqueue(answer)
            a.refreshDevice()
            assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
            assertNull(a.credentials.value!!.pushKey)
            assertTrue("still signed in", a.enrolled)
        }
        server.enqueue(ok(device()))
        server.enqueue(ok(RepoFiles.fixture("rotate_push_key_response.json")))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
        assertEquals(rotatedKey, a.credentials.value!!.pushKey)
    }

    @Test
    fun anUnprocessableRequestIsNotRepeatedInThisRun() = runBlocking {
        val a = account(credentials(pushKey = null))
        server.enqueue(ok(device()))
        server.enqueue(errorAnswer(422, "invalid_field"))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    @Test
    fun aKeyWithTheWrongShapeIsNotStored() = runBlocking {
        val a = account(credentials(pushKey = null))
        server.enqueue(ok(device()))
        server.enqueue(ok("""{"credentials":{"push_key":"too-short"}}"""))
        a.refreshDevice()
        takeAll()
        assertNull(a.credentials.value!!.pushKey)
        // Not asked again until a refresh finds the key healthy.
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    @Test
    fun aPhoneWithAKeyNeverAsks() = runBlocking {
        val a = account(credentials(pushKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"))
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    // ---- push key recovery: the phone holds a key the server doesn't use (restored phone, server rollback) ----

    private val heldKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val rotatedKey = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8" // rotate_push_key_response.json

    /** call.incoming with a caller from server/callsvc/contract/testdata/push_caller.json, encrypted with [rotatedKey]. */
    private val pushForRotatedKey = PushMessage(
        PushMessage.Kind.INCOMING, "7d9e0f1a-2b3c-4d5e-8f60-718293a4b5c6", 1_796_936_705L, 1_796_936_645_000L, null,
        caller = "YGFiY2RlZmdoaWpryaecmcPhSWbNcVGLFUpzeRzKAGe8u9oCVDdEQodKWyA",
    )

    /** The same vectors: encrypted with [heldKey]. */
    private val pushForHeldKey = PushMessage(
        PushMessage.Kind.INCOMING, "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", 1_796_936_705L, 1_796_936_645_000L, null,
        caller = "QEFCQ0RFRkdISUpLyYqfFRcOtDf48iAOm2QTW7G0CdN6mxI1xaqy-5_63qI",
    )

    private fun stale() = AppPrefs(RuntimeEnvironment.getApplication()).pushKeyStale

    @Test
    fun aKeyTheServerDoesntHoldIsReplaced() = runBlocking {
        val a = account(credentials(pushKey = heldKey))
        server.enqueue(ok(device(pushKeySet = false)))
        server.enqueue(ok(RepoFiles.fixture("rotate_push_key_response.json")))
        a.refreshDevice()
        val requests = takeAll()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), requests.map { it.line() })
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("rotate_push_key_request.json")), requests[1].json())
        assertEquals(rotatedKey, a.credentials.value!!.pushKey)
        assertEquals(rotatedKey, CredentialStore(File(dir, "credentials.bin"), PlainBox()).load()!!.pushKey)
    }

    @Test
    fun aServerThatDoesntSayIsNotAsked() = runBlocking {
        val a = account(credentials(pushKey = heldKey))
        server.enqueue(ok(device(pushKeySet = null)))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    @Test
    fun aCallerThatDoesntDecryptGetsANewKeyAtTheNextRefresh() = runBlocking {
        val a = account(credentials(pushKey = heldKey))
        // The push handler: no request, the call shows without the caller, the key is marked.
        assertNull(a.decryptCaller(pushForRotatedKey))
        assertEquals(emptyList<String>(), takeAll().map { it.line() })
        assertTrue(stale())

        server.enqueue(ok(device()))
        server.enqueue(ok(RepoFiles.fixture("rotate_push_key_response.json")))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
        assertEquals(rotatedKey, a.credentials.value!!.pushKey)
        assertFalse(stale())
        // The next call's caller opens with the new key.
        assertEquals("+31201234567", a.decryptCaller(pushForRotatedKey))

        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    @Test
    fun aCallerThatDecryptsChangesNothing() = runBlocking {
        val a = account(credentials(pushKey = heldKey))
        assertEquals("+31612345678", a.decryptCaller(pushForHeldKey))
        assertNull(a.decryptCaller(pushForHeldKey.copy(caller = null)))
        assertFalse(stale())
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
    }

    @Test
    fun aRefusedReplacementIsNotRepeatedInThisRun() = runBlocking {
        val a = account(credentials(pushKey = heldKey))
        a.decryptCaller(pushForRotatedKey)
        server.enqueue(ok(device(pushKeySet = false)))
        server.enqueue(MockResponse.Builder().code(400).body("""{"error":{"code":"invalid_request","message":"unknown field push_key"}}""").build())
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
        assertEquals(heldKey, a.credentials.value!!.pushKey)
        assertTrue("still signed in", a.enrolled)

        server.enqueue(ok(device(pushKeySet = false)))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
        // Still marked: the next app start asks once more.
        assertTrue(stale())
    }

    private fun refusal() =
        MockResponse.Builder().code(400).body("""{"error":{"code":"invalid_request","message":"unknown field push_key"}}""").build()

    @Test
    fun aKeyLostLaterInTheRunIsReplacedAgain() = runBlocking {
        // Asked once, as by a phone updated from before push keys …
        val a = account(credentials(pushKey = null))
        server.enqueue(ok(device()))
        server.enqueue(ok(RepoFiles.fixture("rotate_push_key_response.json")))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
        // … then found healthy, which re-arms the request …
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
        // … so the server losing the key (a restored backup) gets a new one in the same run.
        server.enqueue(ok(device(pushKeySet = false)))
        server.enqueue(ok("""{"credentials":{"push_key":"$heldKey"}}"""))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
        assertEquals(heldKey, a.credentials.value!!.pushKey)
        // And again after the next healthy refresh, for a caller that doesn't decrypt.
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
        assertNull(a.decryptCaller(pushForRotatedKey))
        server.enqueue(ok(device()))
        server.enqueue(ok(RepoFiles.fixture("rotate_push_key_response.json")))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
        assertEquals(rotatedKey, a.credentials.value!!.pushKey)
        assertFalse(stale())
    }

    @Test
    fun aServerThatKeepsRefusingIsAskedOnceUntilTheKeyIsHealthy() = runBlocking {
        val a = account(credentials(pushKey = heldKey))
        server.enqueue(ok(device()))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self"), takeAll().map { it.line() })
        server.enqueue(ok(device(pushKeySet = false)))
        server.enqueue(refusal())
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "POST /v1/devices/self/rotate"), takeAll().map { it.line() })
        // Unhealthy since: neither more refreshes nor a caller that doesn't decrypt ask again.
        server.enqueue(ok(device(pushKeySet = false)))
        a.refreshDevice()
        a.decryptCaller(pushForRotatedKey)
        server.enqueue(ok(device(pushKeySet = false)))
        a.refreshDevice()
        assertEquals(listOf("GET /v1/devices/self", "GET /v1/devices/self"), takeAll().map { it.line() })
        assertEquals(heldKey, a.credentials.value!!.pushKey)
        assertTrue("still signed in", a.enrolled)
    }

    /** A `transcript` event moves the call's Recents mark at once, in the list and the saved copy (the state word only). */
    @Test
    fun aTranscriptEventMovesTheRecentsMark() {
        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json"))
        val first = history.entries.first()
        assertNull(first.transcript)
        RecentsCache(File(dir, "recents.json")).save(history)
        val account = account(credentials())
        account.transcriptChanged(first.callId, TranscriptState.PENDING)
        assertEquals(TranscriptState.PENDING, account.recents.value.entries.first().transcript)
        account.transcriptChanged(first.callId, TranscriptState.READY)
        assertEquals(TranscriptState.READY, account.recents.value.entries.first().transcript)
        val saved = RecentsCache(File(dir, "recents.json")).load()!!
        assertEquals(TranscriptState.READY, saved.entries.first().transcript)
        // The other entries are as they were.
        assertEquals(history.entries.drop(1), saved.entries.drop(1))
        assertTrue(takeAll().isEmpty())
    }

    /** Ready to ready (a correction, a new summary): the history is read again for its summary line. */
    @Test
    fun aReadyTranscriptEventReadsTheSummaryAgain() {
        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json"))
        val ready = history.entries.first { it.transcript == TranscriptState.READY }
        RecentsCache(File(dir, "recents.json")).save(history)
        val account = account(credentials())
        // Pending to pending changes nothing, and reads nothing.
        val pending = history.entries.first { it.transcript == null }
        account.transcriptChanged(pending.callId, TranscriptState.PENDING)
        account.transcriptChanged(pending.callId, TranscriptState.PENDING)
        assertNull(server.takeRequest(300, java.util.concurrent.TimeUnit.MILLISECONDS))
        server.enqueue(ok(RepoFiles.fixture("history_response.json")))
        account.transcriptChanged(ready.callId, TranscriptState.READY)
        val read = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals("GET /v1/history", read?.line())
    }

    /**
     * Two reads of the history at once (a refresh, then the one after a call ended): the later
     * read's answer stays, also when the earlier one comes back last. So a call's suspected spam
     * label (contract 4.19), only in the later answer, never goes away again.
     */
    @Test
    fun anOlderHistoryReadThatFinishesLastIsDropped() = runBlocking {
        val labelled = RepoFiles.fixture("history_response_spam.json")
        val older = LinkJson.decodeFromString(HistoryResponse.serializer(), labelled)
            .let { h -> HistoryResponse(h.entries.map { it.copy(suspectedSpam = null) }) }
        val firstAsked = java.util.concurrent.CountDownLatch(1)
        val firstMayAnswer = java.util.concurrent.CountDownLatch(1)
        val reads = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (reads.incrementAndGet() == 1) {
                    firstAsked.countDown()
                    firstMayAnswer.await(8, TimeUnit.SECONDS)
                    return ok(LinkJson.encodeToString(HistoryResponse.serializer(), older))
                }
                return ok(labelled)
            }
        }
        val a = account(credentials())
        val first = scope.launch { a.refreshRecents() }
        try {
            assertTrue("the first read was asked", firstAsked.await(6, TimeUnit.SECONDS))
            a.refreshRecents()
            assertTrue(a.recents.value.entries.first().suspectedSpam == true)
        } finally {
            firstMayAnswer.countDown()
        }
        first.join()
        assertTrue(a.recents.value.entries.all { it.suspectedSpam == true })
        assertFalse(a.recents.value.refreshing)
        assertFalse(a.recents.value.offline)
        assertTrue(RecentsCache(File(dir, "recents.json")).load()!!.entries.all { it.suspectedSpam == true })
        // The next read applies as usual.
        a.refreshRecents()
        assertEquals(3, reads.get())
        assertTrue(a.recents.value.entries.first().suspectedSpam == true)
    }

    /**
     * Signed out on this phone while a history read was out: what it brings is the account signed
     * out, and never comes back into Recents or the saved copy.
     */
    @Test
    fun aHistoryReadThatFinishesAfterSignOutIsDropped() = runBlocking {
        val asked = java.util.concurrent.CountDownLatch(1)
        val mayAnswer = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked.countDown()
                mayAnswer.await(8, TimeUnit.SECONDS)
                return ok(RepoFiles.fixture("history_response_spam.json"))
            }
        }
        val a = account(credentials())
        val read = scope.launch { a.refreshRecents() }
        try {
            assertTrue("the read was asked", asked.await(6, TimeUnit.SECONDS))
            a.signOutLocally()
        } finally {
            mayAnswer.countDown()
        }
        read.join()
        assertTrue(a.recents.value.entries.isEmpty())
        assertFalse(a.recents.value.loaded)
        assertFalse(a.recents.value.offline)
        assertNull(RecentsCache(File(dir, "recents.json")).load())
    }

    /** The signed-out account's history read answers 401 after the next one signed in: that one stays. */
    @Test
    fun aLateHistory401ForASignedOutDeviceDoesntSignOutTheNextOne() = runBlocking {
        val newId = "4d2c8e1a-0b3f-4e5d-9a7c-6f1e2d3c4b5a"
        val enrolled = LinkJson.parseToJsonElement(RepoFiles.fixture("enroll_response.json")).jsonObject.toMutableMap()
        val newDevice = enrolled.getValue("device").jsonObject.toMutableMap()
        newDevice["device_id"] = JsonPrimitive(newId)
        enrolled["device"] = JsonObject(newDevice)
        val asked = java.util.concurrent.CountDownLatch(1)
        val mayAnswer = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/v1/history" -> {
                    asked.countDown()
                    mayAnswer.await(8, TimeUnit.SECONDS)
                    errorAnswer(401, "unauthorized")
                }
                "/v1/enroll" -> ok(JsonObject(enrolled).toString())
                else -> MockResponse.Builder().code(404).build()
            }
        }
        val a = account(credentials())
        val read = scope.launch { a.refreshRecents() }
        try {
            assertTrue("the read was asked", asked.await(6, TimeUnit.SECONDS))
            a.signOutLocally()
            assertNull(a.enroll(EnrollTarget(server.url("/").toString(), "ABCD-EFGH", Pins.spkiPin(serverCert.certificate))))
            assertEquals(newId, a.credentials.value?.deviceId)
        } finally {
            mayAnswer.countDown()
        }
        read.join()
        assertEquals(newId, a.credentials.value?.deviceId)
        assertFalse(a.signedOutByServer.value)
        assertFalse(a.recents.value.loaded)
    }

    @Test
    fun aGeminiEraReplySuggestionsOptInIsNotConsentForOpenAi() {
        val app = RuntimeEnvironment.getApplication()
        // A build before OpenAI kept the choice under its old key.
        app.getSharedPreferences("link", android.content.Context.MODE_PRIVATE).edit().putBoolean("whatsapp_suggest", true).commit()
        val prefs = AppPrefs(app)
        assertFalse(prefs.whatsAppSuggest)
        assertTrue(prefs.whatsAppSuggestRenew)
        // Turning them on (or off) answers the question.
        prefs.whatsAppSuggest = true
        assertTrue(prefs.whatsAppSuggest)
        assertFalse(prefs.whatsAppSuggestRenew)
        prefs.clearAccountState()
        assertFalse(prefs.whatsAppSuggest)
    }

    @Test
    fun lineMarksAreKeptAndForgottenAtSignOut() {
        val prefs = AppPrefs(RuntimeEnvironment.getApplication())
        prefs.lineMarks.shown = mapOf("trunk_unregistered" to 1_796_936_645_123L)
        prefs.pushKeyStale = true
        assertEquals(mapOf("trunk_unregistered" to 1_796_936_645_123L), AppPrefs(RuntimeEnvironment.getApplication()).lineMarks.shown)
        prefs.clearAccountState()
        assertFalse(prefs.lineMarks.shown.isNotEmpty())
        assertFalse(prefs.pushKeyStale)
    }
}
