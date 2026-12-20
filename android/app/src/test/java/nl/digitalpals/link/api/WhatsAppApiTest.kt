package nl.digitalpals.link.api

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import nl.digitalpals.link.RepoFiles
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * WhatsApp's requests on the wire (contract 4.20) against a local pinned HTTPS server: the
 * contract's paths, one key per send, nothing private in a URL, and no replay of a send, a link
 * or an unlink whose answer was lost.
 */
class WhatsAppApiTest {
    private val serverCert = HeldCertificate.Builder().commonName("link-callsvc").addSubjectAlternativeName("10.42.0.40").build()
    private lateinit var server: MockWebServer

    private val chat = "wc_1c2d3e4f5a6b7c8d9e0fa1b2c3d4e5f6"
    private val key = "0b9d4c7e-2f6a-4e1b-9c3d-5a8f7e6d4c2b"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(serverCert).build().sslSocketFactory())
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun api() = LinkApi(server.url("/"), HttpClients.pinned(Pins.spkiPin(serverCert.certificate))) { "tok" }

    private fun answer(code: Int, fixture: String) = MockResponse.Builder().code(code).body(RepoFiles.fixture(fixture)).build()

    /** The connection drops right after the request: the client never saw an answer. */
    private fun lost(fixture: String) = MockResponse.Builder().code(201).body(RepoFiles.fixture(fixture)).onResponseStart(SocketEffect.CloseSocket()).build()

    private fun json(s: String) = LinkJson.parseToJsonElement(s)

    @Test
    fun aSendCarriesItsOwnKeyAndTheContractsBody() = runBlocking {
        server.enqueue(answer(202, "whatsapp_send_response_queued.json"))
        val m = api().whatsAppSend(SendWhatsAppRequest(chatId = chat, text = "Sending it now"), key).message
        assertEquals(WhatsAppMessageStatus.QUEUED, m.statusValue)
        val req = server.takeRequest()
        assertEquals("POST /v1/whatsapp/messages", "${req.method} ${req.url.encodedPath}")
        assertEquals(key, req.headers["Idempotency-Key"])
        assertEquals("Bearer tok", req.headers["Authorization"])
        assertEquals(json(RepoFiles.fixture("whatsapp_send_request.json")), json(req.body!!.utf8()))
    }

    @Test
    fun aSendWhoseAnswerIsLostIsNeverReplayed() = runBlocking {
        server.enqueue(lost("whatsapp_send_response_queued.json"))
        // What a replay would get: it must never be asked for.
        server.enqueue(answer(201, "whatsapp_send_response_queued.json"))
        try {
            api().whatsAppSend(SendWhatsAppRequest(chatId = chat, text = "Sending it now"), key)
            fail("a lost answer is an error for the caller to look up")
        } catch (e: IOException) {
            assertFalse("no answer is not a refusal", e is ApiException)
        }
        assertEquals("the client sent it once", 1, server.requestCount)
    }

    @Test
    fun anUnlinkWhoseAnswerIsLostIsNeverReplayed() = runBlocking {
        server.enqueue(lost("whatsapp_unlink_response.json"))
        server.enqueue(answer(200, "whatsapp_unlink_response.json"))
        try {
            api().whatsAppUnlink()
            fail("expected no answer")
        } catch (_: IOException) {
        }
        assertEquals(1, server.requestCount)
        val unlink = server.takeRequest()
        assertEquals("POST /v1/whatsapp/unlink", "${unlink.method} ${unlink.url.encodedPath}")
        assertEquals(json(RepoFiles.fixture("whatsapp_unlink_request.json")), json(unlink.body!!.utf8()))
    }

    @Test
    fun aLinkCodeRequestWhoseAnswerIsLostIsNeverReplayed() = runBlocking {
        server.enqueue(lost("whatsapp_link_code.json"))
        server.enqueue(answer(200, "whatsapp_link_code.json"))
        try {
            api().whatsAppLink()
            fail("expected no answer")
        } catch (_: IOException) {
        }
        assertEquals(1, server.requestCount)
        assertEquals("POST /v1/whatsapp/link", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })
    }

    @Test
    fun searchAndLookupKeepWordsAndNumbersOutOfTheUrl() = runBlocking {
        server.enqueue(answer(200, "whatsapp_search_response.json"))
        api().whatsAppSearch(WhatsAppSearchRequest("texel"))
        var req = server.takeRequest()
        assertEquals("POST /v1/whatsapp/search", "${req.method} ${req.url.encodedPath}")
        assertNull(req.url.query)
        assertEquals(json(RepoFiles.fixture("whatsapp_search_request.json")), json(req.body!!.utf8()))

        server.enqueue(answer(200, "whatsapp_lookup_response.json"))
        val found = api().whatsAppLookup("+31645678901")
        assertTrue(found.onWhatsapp)
        req = server.takeRequest()
        assertEquals("POST /v1/whatsapp/lookup", "${req.method} ${req.url.encodedPath}")
        assertNull(req.url.query)
        assertFalse(req.url.toString().contains("645678901"))
        assertEquals(json(RepoFiles.fixture("whatsapp_lookup_request.json")), json(req.body!!.utf8()))
    }

    @Test
    fun readingUsesTheContractsPaths() = runBlocking {
        server.enqueue(answer(200, "whatsapp_status.json"))
        assertEquals(WhatsAppState.CONNECTED, api().whatsAppStatus().stateValue)
        assertEquals("GET /v1/whatsapp/status", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })

        server.enqueue(answer(200, "whatsapp_chats_response.json"))
        api().whatsAppChats(limit = 50, before = "b1")
        var req = server.takeRequest()
        assertEquals("GET /v1/whatsapp/chats", "${req.method} ${req.url.encodedPath}")
        assertEquals("50", req.url.queryParameter("limit"))
        assertEquals("b1", req.url.queryParameter("before"))

        server.enqueue(answer(200, "whatsapp_messages_response.json"))
        api().whatsAppMessages(chat, limit = 50)
        assertEquals("GET /v1/whatsapp/chats/$chat/messages", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })

        server.enqueue(answer(200, "whatsapp_changes_response.json"))
        api().whatsAppChanges("c-1", 200)
        req = server.takeRequest()
        assertEquals("GET /v1/whatsapp/changes", "${req.method} ${req.url.encodedPath}")
        assertEquals("c-1", req.url.queryParameter("since"))

        server.enqueue(answer(410, "error_whatsapp_resync_required.json"))
        try {
            api().whatsAppChanges("c-1", 200)
            fail("expected 410")
        } catch (e: ApiException) {
            assertEquals(410, e.httpStatus)
            assertEquals("whatsapp_resync_required", e.code)
        }
        server.takeRequest()

        server.enqueue(answer(200, "whatsapp_message_response.json"))
        api().whatsAppSendLookup(key)
        assertEquals("GET /v1/whatsapp/sends/$key", server.takeRequest().let { "${it.method} ${it.url.encodedPath}" })
    }

    @Test
    fun aPhotoGoesWithItsOwnKeyAndIsNeverReplayed() = runBlocking {
        val request = LinkJson.decodeFromString(SendWhatsAppPhotoRequest.serializer(), RepoFiles.fixture("whatsapp_send_photo.json"))
        server.enqueue(answer(202, "whatsapp_send_response_queued.json"))
        api().whatsAppSendPhoto(request, key)
        val req = server.takeRequest()
        assertEquals("POST /v1/whatsapp/photos", "${req.method} ${req.url.encodedPath}")
        assertEquals(key, req.headers["Idempotency-Key"])
        assertEquals(json(RepoFiles.fixture("whatsapp_send_photo.json")), json(req.body!!.utf8()))

        // The answer lost: the client never sends it again by itself.
        server.enqueue(lost("whatsapp_send_response_queued.json"))
        server.enqueue(answer(201, "whatsapp_send_response_queued.json"))
        try {
            api().whatsAppSendPhoto(request, key)
            fail("a lost answer is an error for the caller to look up")
        } catch (e: IOException) {
            assertFalse(e is ApiException)
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun photosAndSuggestionsUseTheContractsPaths() = runBlocking {
        val message = "wm_8e7d6c5b4a39281706f5e4d3c2b1a090"
        server.enqueue(answer(200, "whatsapp_photo.json"))
        val photo = api().whatsAppPhoto(message)
        assertTrue(photo.jpeg.startsWith("/9j/"))
        val get = server.takeRequest()
        assertEquals("GET /v1/whatsapp/messages/$message/photo", "${get.method} ${get.url.encodedPath}")

        server.enqueue(answer(200, "whatsapp_suggestions.json"))
        assertEquals(2, api().whatsAppSuggestions(chat, message).replies.size)
        val post = server.takeRequest()
        assertEquals("POST /v1/whatsapp/chats/$chat/suggestions", "${post.method} ${post.url.encodedPath}")
        // Only the message id and who the person agreed to: the chat's text is the server's to read.
        val sent = post.body!!.utf8()
        assertEquals(json(RepoFiles.fixture("whatsapp_suggestions_request.json")), json(sent))
        assertEquals(setOf("message_id", "provider"), json(sent).jsonObject.keys)
        assertEquals("openai", json(sent).jsonObject["provider"]!!.jsonPrimitive.content)
        assertNull(post.url.query)
    }

    @Test
    fun idsAndKeysAreCheckedBeforeAnythingGoes() = runBlocking {
        val bad = listOf<suspend () -> Unit>(
            { api().whatsAppMessages("../../v1/devices/self") },
            { api().whatsAppRead(chat, "../x") },
            { api().whatsAppTyping("wc_short", WhatsAppTypingRequest.TYPING) },
            { api().whatsAppSend(SendWhatsAppRequest(chatId = chat, text = "x"), "not-a-key") },
            { api().whatsAppSendLookup("../../v1/devices/self") },
            { api().whatsAppMessage("31612345678@s.whatsapp.net") },
            { api().whatsAppPhoto("../../v1/devices/self") },
            { api().whatsAppSuggestions("wc_short", "wm_8e7d6c5b4a39281706f5e4d3c2b1a090") },
            { api().whatsAppSuggestions(chat, "wm_x") },
            { api().whatsAppSendPhoto(SendWhatsAppPhotoRequest("wc_short", "", "/9j/"), key) },
            { api().whatsAppSendPhoto(SendWhatsAppPhotoRequest(chat, "", "/9j/"), "not-a-key") },
        )
        for (call in bad) {
            try {
                call()
                fail("expected a refusal")
            } catch (_: IllegalArgumentException) {
                // nothing was sent
            }
        }
        assertEquals(0, server.requestCount)
    }
}
