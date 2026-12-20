package nl.digitalpals.link.api

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.domain.DeleteOutcome
import nl.digitalpals.link.domain.DeleteRules
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** The pinned TLS client and the request/response handling, against a local HTTPS server. */
class ApiTest {
    private val serverCert = HeldCertificate.Builder().commonName("link-callsvc").addSubjectAlternativeName("10.42.0.40").build()
    private val otherCert = HeldCertificate.Builder().commonName("someone-else").build()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(serverCert).build().sslSocketFactory())
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun api(pin: String = Pins.spkiPin(serverCert.certificate), token: String? = "tok") =
        LinkApi(server.url("/"), HttpClients.pinned(pin)) { token }

    private fun ok(body: String) = MockResponse.Builder().code(200).body(body).build()

    @Test
    fun pinIsBase64UrlSha256OfTheKey() {
        val pin = Pins.spkiPin(serverCert.certificate)
        assertTrue(Pins.isWellFormed(pin))
        assertEquals(43, pin.length)
        assertEquals(pin.take(4) + " " + pin.substring(4, 8) + " " + pin.substring(8, 12), Pins.displayPrefix(pin))
    }

    @Test
    fun trustsOnlyThePinnedKey() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("health.json")))
        assertEquals("ok", api().health().status)

        server.enqueue(ok(RepoFiles.fixture("health.json")))
        try {
            api(pin = Pins.spkiPin(otherCert.certificate)).health()
            fail("a different key must be refused")
        } catch (e: IOException) {
            val chain = generateSequence<Throwable>(e) { it.cause }.joinToString(" <- ") { "${it.javaClass.name}: ${it.message}" }
            assertTrue(chain, e.isPinMismatch())
            assertFalse(e.isNetworkFailure())
        }
    }

    @Test
    fun capturesThePinForManualEnrollment() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("health.json")))
        val trust = PinCapturingTrustManager()
        LinkApi(server.url("/"), HttpClients.withTrust(trust)) { null }.health()
        assertEquals(Pins.spkiPin(serverCert.certificate), trust.capturedPin)
    }

    @Test
    fun automaticDiscoveryOnlyReadsTheCertificate() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("health.json")))
        val trust = PinCapturingTrustManager(stopAfterCapture = true)
        val api = LinkApi(server.url("/"), HttpClients.withTrust(trust)) { null }
        try {
            api.health()
            fail("the probe must stop during TLS")
        } catch (_: IOException) {
            assertEquals(Pins.spkiPin(serverCert.certificate), trust.capturedPin)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun discoveryBoundsUntrustedSuccessAndErrorBodies() = runBlocking {
        for (status in listOf(200, 403)) {
            server.enqueue(MockResponse.Builder().code(status).body(" ".repeat(4097) + RepoFiles.fixture("health.json")).build())
            try {
                api().health()
                fail("oversize discovery answer")
            } catch (e: IOException) {
                assertEquals("oversize discovery response", e.message)
            }
            assertEquals(null, server.takeRequest().headers["Authorization"])
        }
    }

    @Test
    fun homePairingSendsTheTokenOnlyToChangeThePin() = runBlocking {
        // GET and POST are for a phone without credentials: never a token, even when one is at hand.
        server.enqueue(ok(RepoFiles.fixture("pairing_status.json")))
        assertEquals("join", api().pairingStatus().mode)
        val get = server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/v1/pairing", get.url.encodedPath)
        assertEquals(null, get.headers["Authorization"])

        server.enqueue(MockResponse.Builder().code(201).body(RepoFiles.fixture("enroll_response.json")).build())
        val join = LinkJson.decodeFromString(PairingRequest.serializer(), RepoFiles.fixture("pairing_request.json"))
        assertTrue(api().pair(join).credentials.apiToken!!.isNotEmpty())
        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertEquals("/v1/pairing", post.url.encodedPath)
        assertEquals(null, post.headers["Authorization"])
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("pairing_request.json")), LinkJson.parseToJsonElement(post.body!!.utf8()))

        server.enqueue(MockResponse.Builder().code(204).build())
        api().setPairingPin(PairingPinRequest("012345", "654321"))
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/v1/pairing", put.url.encodedPath)
        assertEquals("Bearer tok", put.headers["Authorization"])
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("pairing_pin_request.json")), LinkJson.parseToJsonElement(put.body!!.utf8()))

        // Away from home Link refuses all three.
        server.enqueue(MockResponse.Builder().code(403).body(RepoFiles.fixture("error_home_lan_only.json")).build())
        try {
            api().pairingStatus()
            fail("refused")
        } catch (e: ApiException) {
            assertEquals(403, e.httpStatus)
            assertEquals("home_lan_only", e.code)
        }
    }

    @Test
    fun sendsTokenAndIdempotencyKey() = runBlocking {
        server.enqueue(MockResponse.Builder().code(201).body(RepoFiles.fixture("place_call_response.json")).build())
        val r = api().placeCall("020 123 4567", "key-1")
        assertTrue(r.join.extension.startsWith("attach"))
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/calls", req.url.encodedPath)
        assertEquals("Bearer tok", req.headers["Authorization"])
        assertEquals("key-1", req.headers["Idempotency-Key"])
        assertEquals("""{"to":"020 123 4567"}""", req.body?.utf8())
    }

    @Test
    fun errorsCarryTheContractCode() = runBlocking {
        server.enqueue(MockResponse.Builder().code(429).body(RepoFiles.fixture("error_rate_limited.json")).build())
        try {
            api().placeCall("0201234567", "k")
            fail("expected 429")
        } catch (e: ApiException) {
            assertEquals(429, e.httpStatus)
            assertEquals("rate_limited", e.code)
            assertEquals(42, e.retryAfterS)
            assertFalse(e.isNetworkFailure())
        }
        server.enqueue(MockResponse.Builder().code(503).setHeader("Retry-After", "7").body("not json").build())
        try {
            api().health()
            fail("expected 503")
        } catch (e: ApiException) {
            assertEquals("http_503", e.code)
            assertEquals(7, e.retryAfterS)
        }
    }

    @Test
    fun aDegradedLinkStillAnswersItsHealth() = runBlocking {
        // `degraded` is a 200 with the same shape: Link is up, so probes and address checks go on.
        server.enqueue(ok(RepoFiles.fixture("health_degraded.json")))
        val health = api(token = null).health()
        assertEquals("degraded", health.status)
        assertEquals("v1", health.apiVersion)
        assertEquals(null, server.takeRequest().headers["Authorization"])
    }

    @Test
    fun ringReportUsesTheOfferedCallAndDeviceToken() = runBlocking {
        val json = RepoFiles.fixture("ring_report.json")
        val report = LinkJson.decodeFromString(RingReport.serializer(), json)
        server.enqueue(MockResponse.Builder().code(204).build())
        val id = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"
        api().reportRing(id, report)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/calls/$id/ring-report", req.url.encodedPath)
        assertEquals("Bearer tok", req.headers["Authorization"])
        assertEquals(LinkJson.parseToJsonElement(json), LinkJson.parseToJsonElement(req.body!!.utf8()))
    }

    @Test
    fun qualityGoesOnceToItsCallWithTheToken() = runBlocking {
        val report = LinkJson.decodeFromString(CallQualityReport.serializer(), RepoFiles.fixture("call_quality.json"))
        server.enqueue(MockResponse.Builder().code(204).build())
        api().reportQuality("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", report)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/calls/3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70/quality", req.url.encodedPath)
        assertEquals("Bearer tok", req.headers["Authorization"])
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("call_quality.json")), LinkJson.parseToJsonElement(req.body!!.utf8()))

        // An older server: 404, as an error the caller drops.
        server.enqueue(MockResponse.Builder().code(404).body(RepoFiles.fixture("error_transcript_not_found.json")).build())
        try {
            api().reportQuality("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", report)
            fail("expected 404")
        } catch (e: ApiException) {
            assertEquals(404, e.httpStatus)
        }
        // Only a call id goes in the path.
        try {
            api().reportQuality("local-1", report)
            fail("not an id")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aCorrectionIsAPatchOfItsCallsTranscript() = runBlocking {
        val id = "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d"
        server.enqueue(ok(RepoFiles.fixture("transcript_response_editing.json")))
        val t = api().patchTranscript(
            id,
            TranscriptPatchRequest.correct(0, "Tandartspraktijk De Linde, goedemiddag.", "Tandartspraktijk De Linden, goedemiddag.", "De Linden"),
        )
        assertTrue(t.canEdit)
        assertTrue(t.updatingSummary)
        val req = server.takeRequest()
        assertEquals("PATCH", req.method)
        assertEquals("/v1/calls/$id/transcript", req.url.encodedPath)
        assertEquals("Bearer tok", req.headers["Authorization"])
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("transcript_patch_request.json")), LinkJson.parseToJsonElement(req.body!!.utf8()))

        // Update summary: `regenerate` alone.
        server.enqueue(ok(RepoFiles.fixture("transcript_response_editing.json")))
        api().patchTranscript(id, TranscriptPatchRequest.regenerate())
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("transcript_regenerate_request.json")), LinkJson.parseToJsonElement(server.takeRequest().body!!.utf8()))

        // Without a spelling, `remember` is left out.
        server.enqueue(ok(RepoFiles.fixture("transcript_response_editing.json")))
        api().patchTranscript(id, TranscriptPatchRequest.correct(1, "a", "b"))
        assertEquals(setOf("index", "expected", "text"), LinkJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject.keys)

        // Another phone corrected it first.
        server.enqueue(MockResponse.Builder().code(409).body("""{"error":{"code":"transcript_changed","message":"reload"}}""").build())
        try {
            api().patchTranscript(id, TranscriptPatchRequest.regenerate())
            fail("expected 409")
        } catch (e: ApiException) {
            assertEquals(409, e.httpStatus)
            assertEquals("transcript_changed", e.code)
        }
    }

    @Test
    fun theVocabularyIsReadAndPutWhole() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("vocabulary_response.json")))
        assertEquals(Vocabulary(1, listOf("De Linden")), api().vocabulary())
        val get = server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/v1/vocabulary", get.url.encodedPath)

        server.enqueue(ok(RepoFiles.fixture("vocabulary_response.json")))
        api().putVocabulary(Vocabulary(0, listOf("De Linden")))
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/v1/vocabulary", put.url.encodedPath)
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("vocabulary_request.json")), LinkJson.parseToJsonElement(put.body!!.utf8()))
    }

    @Test
    fun historyPagesWithTheCursor() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("history_response.json")))
        api().history(limit = 100, before = "abc")
        val req = server.takeRequest()
        assertEquals("/v1/history", req.url.encodedPath)
        assertEquals("100", req.url.queryParameter("limit"))
        assertEquals("abc", req.url.queryParameter("before"))
    }

    @Test
    fun answerDeclineAndAssistantNameTheRingOnlyWhenTheCallHasOne() = runBlocking {
        // Contract 4.2, Rings: {"ring": n} for the ring acted on, {} (as before rings) without one.
        val id = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"
        fun sent(): String = server.takeRequest().let { "${it.method} ${it.url.encodedPath} ${it.body?.utf8()}" }
        server.enqueue(ok(RepoFiles.fixture("answer_response.json")))
        api().answer(id, 2)
        assertEquals("""POST /v1/calls/$id/answer {"ring":2}""", sent())
        server.enqueue(ok(RepoFiles.fixture("answer_response.json")))
        api().answer(id)
        assertEquals("POST /v1/calls/$id/answer {}", sent())
        server.enqueue(ok(RepoFiles.fixture("decline_response.json")))
        api().decline(id, 1)
        assertEquals("""POST /v1/calls/$id/decline {"ring":1}""", sent())
        server.enqueue(ok(RepoFiles.fixture("decline_response.json")))
        api().decline(id, null)
        assertEquals("POST /v1/calls/$id/decline {}", sent())
        server.enqueue(ok(RepoFiles.fixture("assistant_response.json")))
        api().sendToAssistant(id, "Jan", 1)
        assertEquals("""POST /v1/calls/$id/assistant {"first_name":"Jan","ring":1}""", sent())
        server.enqueue(ok(RepoFiles.fixture("assistant_response.json")))
        api().sendToAssistant(id, null, null)
        assertEquals("POST /v1/calls/$id/assistant {}", sent())
        // A ring that is over: Link's refusal, for the call manager to drop.
        server.enqueue(MockResponse.Builder().code(409).body(RepoFiles.fixture("error_stale_ring.json")).build())
        try {
            api().answer(id, 1)
            fail("expected a refusal")
        } catch (e: ApiException) {
            assertEquals(409, e.httpStatus)
            assertEquals("invalid_call_state", e.code)
        }
        assertEquals("""POST /v1/calls/$id/answer {"ring":1}""", sent())
    }

    @Test
    fun refusesCallIdsThatAreNotUuids() = runBlocking {
        try {
            api().answer("../devices/self")
            fail("expected a refusal")
        } catch (e: IllegalArgumentException) {
            // nothing was sent
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun noTokenMeansUnauthorizedWithoutSending() = runBlocking {
        try {
            api(token = null).deviceSelf()
            fail("expected 401")
        } catch (e: ApiException) {
            assertEquals(401, e.httpStatus)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun eventStreamDeliversEventsUntilItCloses() = runBlocking {
        val hello = LinkJson.parseToJsonElement(RepoFiles.fixture("hello_event.json")).toString()
        val call = LinkJson.parseToJsonElement(RepoFiles.fixture("call_inbound_answered_elsewhere.json")).toString()
        val body = ": ping\n\nevent: hello\ndata: $hello\n\n: ping\n\nevent: call\nid: 2\ndata: $call\n\nevent: future\ndata: {}\n\n"
        server.enqueue(MockResponse.Builder().code(200).setHeader("Content-Type", "text/event-stream").body(body).build())
        val events = mutableListOf<LinkEvent>()
        var connected = false
        try {
            EventStream(api(), HttpClients.pinned(Pins.spkiPin(serverCert.certificate))).run({ connected = true }) { events += it }
            fail("the stream ends by throwing")
        } catch (e: IOException) {
            assertTrue(e.isNetworkFailure())
        }
        assertTrue(connected)
        assertEquals(2, events.size)
        assertEquals(1, (events[0] as LinkEvent.Hello).hello.activeCalls.size)
        assertEquals(DeviceCallState.ANSWERED_ELSEWHERE, (events[1] as LinkEvent.Call).call.deviceValue)
        assertEquals("text/event-stream", server.takeRequest().headers["Accept"])
    }

    @Test
    fun smsRequestsUseTheContractsPathsAndKeepTheKey() = runBlocking {
        val id = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d"
        server.enqueue(ok(RepoFiles.fixture("sms_messages_response.json")))
        val list = api().smsMessages(limit = 200, before = "MTc5")
        assertEquals(SmsAvailability.READY, list.statusValue)
        assertEquals(70, list.limits.maxChars)
        var req = server.takeRequest()
        assertEquals("GET /v1/sms/messages", "${req.method} ${req.url.encodedPath}")
        assertEquals("200", req.url.queryParameter("limit"))
        assertEquals("MTc5", req.url.queryParameter("before"))

        server.enqueue(MockResponse.Builder().code(202).body(RepoFiles.fixture("sms_message_response.json")).build())
        val sent = api().sendSms(SendSmsRequest("+31612345678", "On my way!"), "0b9d4c7e-2f6a-4e1b-9c3d-5a8f7e6d4c2b")
        assertEquals(SmsStatus.UNCERTAIN, sent.message.statusValue)
        req = server.takeRequest()
        assertEquals("POST /v1/sms/messages", "${req.method} ${req.url.encodedPath}")
        assertEquals("0b9d4c7e-2f6a-4e1b-9c3d-5a8f7e6d4c2b", req.headers["Idempotency-Key"])
        assertEquals("""{"to":"+31612345678","body":"On my way!"}""", req.body?.utf8())

        for (op in listOf("get", "reconcile", "retry")) {
            server.enqueue(ok(RepoFiles.fixture("sms_message_response.json")))
            when (op) {
                "get" -> api().smsMessage(id)
                "reconcile" -> api().reconcileSms(id)
                else -> api().retrySms(id)
            }
            req = server.takeRequest()
            val want = if (op == "get") "GET /v1/sms/messages/$id" else "POST /v1/sms/messages/$id/$op"
            assertEquals(want, "${req.method} ${req.url.encodedPath}")
        }
        server.enqueue(ok(RepoFiles.fixture("sms_sync_response.json")))
        assertEquals(1, api().syncSms().newInbound)
        assertEquals("POST /v1/sms/sync", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })

        server.enqueue(MockResponse.Builder().code(409).body("""{"error":{"code":"sms_reconcile_required","message":"x"}}""").build())
        try {
            api().retrySms(id)
            fail("expected 409")
        } catch (e: ApiException) {
            assertEquals("sms_reconcile_required", e.code)
        }
        try {
            api().retrySms("../../v1/devices/self")
            fail("expected a refusal")
        } catch (e: IllegalArgumentException) {
            // nothing was sent
        }
    }

    @Test
    fun favouritesUseTheContractsPathsAndCarryTheVersion() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("favourites_response.json")))
        val list = api().favourites()
        assertEquals(7L, list.version)
        assertEquals("+31612345678", list.favourites.first().number)
        val get = server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/v1/favourites", get.url.encodedPath)
        assertEquals("Bearer tok", get.headers["Authorization"])

        server.enqueue(ok(RepoFiles.fixture("favourites_response.json")))
        val request = LinkJson.decodeFromString(FavouritesPutRequest.serializer(), RepoFiles.fixture("favourites_put_request.json"))
        api().putFavourites(request)
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/v1/favourites", put.url.encodedPath)
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("favourites_put_request.json")),
            LinkJson.parseToJsonElement(put.body!!.utf8()),
        )

        // Another phone was first: 409 with the contract's code.
        server.enqueue(MockResponse.Builder().code(409).body(RepoFiles.fixture("error_favourites_changed.json")).build())
        try {
            api().putFavourites(request)
            fail("expected 409")
        } catch (e: ApiException) {
            assertEquals(409, e.httpStatus)
            assertEquals("favourites_changed", e.code)
        }
    }

    @Test
    fun deletesPostTheirBodiesAndMapTheirErrors() = runBlocking {
        val callIds = listOf("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d")
        server.enqueue(MockResponse.Builder().code(204).build())
        api().deleteHistory(callIds)
        var req = server.takeRequest()
        assertEquals("POST /v1/history/delete", "${req.method} ${req.url.encodedPath}")
        assertEquals("Bearer tok", req.headers["Authorization"])
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("history_delete_request.json")),
            LinkJson.parseToJsonElement(req.body!!.utf8()),
        )

        // The peer goes in the body, never in the URL.
        server.enqueue(MockResponse.Builder().code(204).build())
        api().deleteSms(SmsDeleteRequest(peer = "+31612345678"))
        req = server.takeRequest()
        assertEquals("POST /v1/sms/delete", "${req.method} ${req.url.encodedPath}")
        assertEquals(null, req.url.query)
        assertEquals("""{"peer":"+31612345678"}""", req.body?.utf8())

        // A server from before deletes answers 404: the app keeps it on this phone only.
        server.enqueue(MockResponse.Builder().code(404).body("""{"error":{"code":"not_found","message":"no such endpoint"}}""").build())
        try {
            api().deleteSms(SmsDeleteRequest(messageIds = listOf("c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f")))
            fail("expected 404")
        } catch (e: ApiException) {
            assertEquals(404, e.httpStatus)
            assertEquals(DeleteOutcome.LOCAL_ONLY, DeleteRules.outcome(e))
        }
        server.enqueue(MockResponse.Builder().code(503).body("busy").build())
        try {
            api().deleteHistory(callIds)
            fail("expected 503")
        } catch (e: ApiException) {
            assertEquals(DeleteOutcome.RETRY, DeleteRules.outcome(e))
        }
    }

    @Test
    fun statusIsOneGetWithLinksClock() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("status_response.json")).newBuilder().setHeader("Date", "Wed, 18 May 2033 03:33:20 GMT").build())
        val status = api().status()
        assertEquals("gateway", status.value.line.route)
        assertEquals(java.time.Instant.parse("2033-05-18T03:33:20Z"), status.date)
        val req = server.takeRequest()
        assertEquals("GET /v1/status", "${req.method} ${req.url.encodedPath}")
        assertEquals("Bearer tok", req.headers["Authorization"])
        // An older Link: 404, which hides the bars and Settings' Status row.
        server.enqueue(MockResponse.Builder().code(404).body("""{"error":{"code":"not_found","message":"not found"}}""").build())
        val e = runCatching { api().status() }.exceptionOrNull() as ApiException
        assertEquals(404, e.httpStatus)
    }

    @Test
    fun gatewayCallsUseTheContractsPathsBodiesAndLinksClock() = runBlocking {
        // GET: the status, with the answer's Date (Link's clock) for the countdown.
        server.enqueue(ok(RepoFiles.fixture("gateway_status_paired.json")).newBuilder().setHeader("Date", "Wed, 18 May 2033 03:33:20 GMT").build())
        val status = api().gateway()
        assertEquals(GatewayStatus.PAIRED, status.value.state)
        assertEquals(java.time.Instant.parse("2033-05-18T03:33:20Z"), status.date)
        var req = server.takeRequest()
        assertEquals("GET /v1/gateway", "${req.method} ${req.url.encodedPath}")
        assertEquals("Bearer tok", req.headers["Authorization"])

        // No Date (or a broken one): no offset, the phone's clock is used.
        server.enqueue(ok(RepoFiles.fixture("gateway_status_invited.json")).newBuilder().setHeader("Date", "soon").build())
        assertEquals(null, api().gateway().date)
        server.takeRequest()

        // The invitation: POST without a body.
        server.enqueue(MockResponse.Builder().code(201).body(RepoFiles.fixture("gateway_invitation_response.json")).build())
        val invitation = api().gatewayInvitation()
        assertEquals("2033-05-18T03:38:20Z", invitation.value.expiresAt)
        req = server.takeRequest()
        assertEquals("POST /v1/gateway/invitation", "${req.method} ${req.url.encodedPath}")
        assertEquals(0L, req.bodySize)

        // Confirm sends exactly the claim's code.
        server.enqueue(ok(RepoFiles.fixture("gateway_status_paired.json")))
        api().confirmGateway("3f9a0c47b2e81d65")
        req = server.takeRequest()
        assertEquals("POST /v1/gateway/confirmation", "${req.method} ${req.url.encodedPath}")
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_confirmation_request.json")), LinkJson.parseToJsonElement(req.body!!.utf8()))

        // A switch sends only its own field.
        server.enqueue(ok(RepoFiles.fixture("gateway_status_paired.json")))
        api().setGatewaySwitches(GatewaySwitchesRequest(calls = true))
        req = server.takeRequest()
        assertEquals("PATCH /v1/gateway", "${req.method} ${req.url.encodedPath}")
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_switches_request.json")), LinkJson.parseToJsonElement(req.body!!.utf8()))

        server.enqueue(ok("""{"state":"empty","switches":{"calls":false,"sms":false},"selected":{"calls":true,"sms":true},"calls":"off","sms":"off"}"""))
        assertEquals(GatewayStatus.EMPTY, api().removeGateway().value.state)
        req = server.takeRequest()
        assertEquals("DELETE /v1/gateway", "${req.method} ${req.url.encodedPath}")

        // Errors keep the contract's codes.
        server.enqueue(MockResponse.Builder().code(403).body(RepoFiles.fixture("error_gateway_lan_only.json")).build())
        try {
            api().gatewayInvitation()
            fail("expected 403")
        } catch (e: ApiException) {
            assertEquals(403, e.httpStatus)
            assertEquals("gateway_lan_only", e.code)
        }
        server.enqueue(MockResponse.Builder().code(409).body(RepoFiles.fixture("error_gateway_not_claimed.json")).build())
        try {
            api().confirmGateway("3f9a0c47b2e81d65")
            fail("expected 409")
        } catch (e: ApiException) {
            assertEquals(409, e.httpStatus)
            assertEquals("gateway_not_claimed", e.code)
        }
    }

    @Test
    fun remoteControlUsesTheContractsPathsAndBodies() = runBlocking {
        server.enqueue(MockResponse.Builder().code(202).body(RepoFiles.fixture("gateway_command_response.json")).build())
        val command = api().gatewayCommand(GatewayCommand.TEST_CALL)
        assertEquals(GatewayCommand.SENT, command.state)
        var req = server.takeRequest()
        assertEquals("POST /v1/gateway/commands", "${req.method} ${req.url.encodedPath}")
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_command_request.json")), LinkJson.parseToJsonElement(req.body!!.utf8()))

        server.enqueue(ok(RepoFiles.fixture("gateway_logs_response.json")))
        assertEquals(4, api().gatewayLogs().lines.size)
        req = server.takeRequest()
        assertEquals("GET /v1/gateway/logs", "${req.method} ${req.url.encodedPath}")

        server.enqueue(ok(RepoFiles.fixture("gateway_timing_response.json")))
        assertEquals(1250L, api().gatewayTiming().medianAudioMs)
        req = server.takeRequest()
        assertEquals("GET /v1/gateway/timing", "${req.method} ${req.url.encodedPath}")

        server.enqueue(MockResponse.Builder().code(409).body(RepoFiles.fixture("error_gateway_busy.json")).build())
        val busy = runCatching { api().gatewayCommand(GatewayCommand.RESTART) }.exceptionOrNull() as ApiException
        assertEquals("gateway_busy", busy.code)
        server.enqueue(MockResponse.Builder().code(404).body(RepoFiles.fixture("error_gateway_logs_none.json")).build())
        val none = runCatching { api().gatewayLogs() }.exceptionOrNull() as ApiException
        assertEquals(404 to "gateway_logs_none", none.httpStatus to none.code)
    }

    @Test
    fun serverPageUsesTheContractsPathsAndBodies() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("activity_response.json")))
        val page = api().activity(limit = 3, before = "213")
        assertTrue(page.more)
        var req = server.takeRequest()
        assertEquals("GET /v1/activity", "${req.method} ${req.url.encodedPath}")
        assertEquals("3", req.url.queryParameter("limit"))
        assertEquals("213", req.url.queryParameter("before"))
        server.enqueue(ok("""{"events":[],"more":false}"""))
        api().activity()
        assertEquals(null, server.takeRequest().url.queryParameter("before"))

        server.enqueue(ok(RepoFiles.fixture("releases_response.json")))
        assertEquals("0.3.0", api().releases().android?.versionName)
        assertEquals("GET /v1/releases", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })
        server.enqueue(ok(RepoFiles.fixture("backups_response.json")))
        assertEquals(3, api().backups().recent.size)
        assertEquals("GET /v1/backups", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })

        server.enqueue(MockResponse.Builder().code(202).body(RepoFiles.fixture("server_restart_response.json")).build())
        assertEquals(RestartTarget.CALLSVC, api().restartServer(RestartTarget.CALLSVC).target)
        req = server.takeRequest()
        assertEquals("POST /v1/server/restart", "${req.method} ${req.url.encodedPath}")
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("server_restart_request.json")), LinkJson.parseToJsonElement(req.body!!.utf8()))

        server.enqueue(MockResponse.Builder().code(429).body(RepoFiles.fixture("error_restart_too_soon.json")).build())
        val soon = runCatching { api().restartServer(RestartTarget.ASTERISK) }.exceptionOrNull() as ApiException
        assertEquals(429 to "restart_too_soon", soon.httpStatus to soon.code)
        assertEquals(38, soon.retryAfterS)
    }

    @Test
    fun voicesAndTheirSampleOverThePinnedClient() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("assistant_voices_response.json")))
        assertEquals("Cedar", api().assistantVoices().voices.single().label)
        assertEquals("GET /v1/assistant/voices", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })

        val wav = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 1, 2, 3)
        server.enqueue(MockResponse.Builder().code(200).setHeader("Content-Type", "audio/wav").body(okio.Buffer().write(wav)).build())
        assertTrue(wav.contentEquals(api().voicePreview("cedar")))
        val req = server.takeRequest()
        assertEquals("GET /v1/assistant/voices/cedar/preview", "${req.method} ${req.url.encodedPath}")
        assertEquals("Bearer tok", req.headers["Authorization"])

        server.enqueue(MockResponse.Builder().code(503).body(RepoFiles.fixture("error_assistant_unavailable.json")).build())
        val e = runCatching { api().voicePreview("cedar") }.exceptionOrNull() as ApiException
        assertEquals("assistant_unavailable", e.code)
        // An id that isn't one path segment never reaches the network.
        assertTrue(runCatching { api().voicePreview("../devices") }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun theStreamsDeletedEventCarriesTheIds() {
        val e = decodeLinkEvent(SseEvent("11", "deleted", RepoFiles.fixture("deleted_event.json"))) as LinkEvent.Deleted
        assertEquals("history", e.event.kind)
        assertEquals(2, e.event.ids.size)
        // An event this app doesn't know is ignored, as older apps ignore `deleted`.
        assertEquals(null, decodeLinkEvent(SseEvent("12", "something_new", "{}")))
    }

    @Test
    fun settingsUseTheContractsPathsAndCarryTheVersion() = runBlocking {
        server.enqueue(ok(RepoFiles.fixture("settings_response.json")))
        val settings = api().settings()
        assertEquals(4L, settings.version)
        assertEquals(QuietHours.SCHEDULED, settings.quietHours.mode)
        val get = server.takeRequest()
        assertEquals("GET /v1/settings", "${get.method} ${get.url.encodedPath}")
        assertEquals("Bearer tok", get.headers["Authorization"])

        server.enqueue(ok(RepoFiles.fixture("settings_response.json")))
        api().patchSettings(SettingsPatchRequest(4, QuietHoursPatch(mode = QuietHours.ON)))
        val patch = server.takeRequest()
        assertEquals("PATCH /v1/settings", "${patch.method} ${patch.url.encodedPath}")
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("settings_patch_request.json")),
            LinkJson.parseToJsonElement(patch.body!!.utf8()),
        )

        // Another phone was first: 409 with the contract's code.
        server.enqueue(MockResponse.Builder().code(409).body(RepoFiles.fixture("error_settings_changed.json")).build())
        val conflict = runCatching { api().patchSettings(SettingsPatchRequest(4, QuietHoursPatch(mode = QuietHours.ON))) }.exceptionOrNull() as ApiException
        assertEquals(409, conflict.httpStatus)
        assertEquals("settings_changed", conflict.code)
        // An older Link: 404, which hides quiet hours.
        server.enqueue(MockResponse.Builder().code(404).body("""{"error":{"code":"not_found","message":"no such path"}}""").build())
        val old = runCatching { api().settings() }.exceptionOrNull() as ApiException
        assertEquals(404, old.httpStatus)
    }

    @Test
    fun theStreamsSettingsEventCarriesTheVersion() {
        val e = decodeLinkEvent(SseEvent("13", "settings", RepoFiles.fixture("settings_event.json"))) as LinkEvent.Settings
        assertEquals(5L, e.version)
    }

    @Test
    fun theStreamsFavouritesEventCarriesTheVersion() {
        val e = decodeLinkEvent(SseEvent("9", "favourites", RepoFiles.fixture("favourites_event.json"))) as LinkEvent.Favourites
        assertEquals(8L, e.version)
    }

    @Test
    fun theStreamsSmsEventCarriesTheMessage() {
        val m = LinkJson.parseToJsonElement(RepoFiles.fixture("sms_message_response.json")).let { it.jsonObject["message"].toString() }
        val e = decodeLinkEvent(SseEvent("7", "sms", m)) as LinkEvent.Sms
        assertEquals("a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d", e.message.messageId)
        assertEquals("iPhone Duo", e.message.sentBy?.name)
    }

    @Test
    fun sseParserHandlesMultilineDataAndComments() {
        val p = SseParser()
        assertEquals(null, p.feed(": ping"))
        assertEquals(null, p.feed(""))
        p.feed("event: call")
        p.feed("data: {\"a\":")
        p.feed("data:1}")
        assertEquals(SseEvent(null, "call", "{\"a\":\n1}"), p.feed(""))
        p.feed("data: x")
        assertEquals(SseEvent(null, "message", "x"), p.feed(""))
    }
}
