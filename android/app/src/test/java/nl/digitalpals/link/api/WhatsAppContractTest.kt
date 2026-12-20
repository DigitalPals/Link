package nl.digitalpals.link.api

import kotlin.enums.enumEntries
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.domain.PushMessage
import nl.digitalpals.link.domain.WhatsAppPush
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WhatsApp on Link (contract 4.20, 5.8): the wire types against the shared fixtures. */
class WhatsAppContractTest {
    private val stringMap = MapSerializer(String.serializer(), String.serializer())

    /** Every WhatsApp fixture the app reads or writes, decoded and encoded back field for field. */
    private val fixtures: Map<String, KSerializer<*>> = mapOf(
        "whatsapp_status.json" to WhatsAppStatus.serializer(),
        "whatsapp_status_unlinked.json" to WhatsAppStatus.serializer(),
        "whatsapp_settings_request.json" to WhatsAppSettingsPatch.serializer(),
        "whatsapp_link_code.json" to WhatsAppLinkCode.serializer(),
        "whatsapp_unlink_request.json" to WhatsAppUnlinkRequest.serializer(),
        "whatsapp_unlink_response.json" to WhatsAppUnlinkResponse.serializer(),
        "whatsapp_chats_response.json" to WhatsAppChatsResponse.serializer(),
        "whatsapp_chat_response.json" to WhatsAppChatResponse.serializer(),
        "whatsapp_messages_response.json" to WhatsAppMessagesResponse.serializer(),
        "whatsapp_history_page.json" to WhatsAppMessagesResponse.serializer(),
        "whatsapp_message_response.json" to WhatsAppMessageResponse.serializer(),
        "whatsapp_send_response_queued.json" to WhatsAppMessageResponse.serializer(),
        "whatsapp_send_request.json" to SendWhatsAppRequest.serializer(),
        "whatsapp_send_number_request.json" to SendWhatsAppRequest.serializer(),
        "whatsapp_read_request.json" to WhatsAppReadRequest.serializer(),
        "whatsapp_typing_request.json" to WhatsAppTypingRequest.serializer(),
        "whatsapp_search_request.json" to WhatsAppSearchRequest.serializer(),
        "whatsapp_search_response.json" to WhatsAppSearchResponse.serializer(),
        "whatsapp_lookup_request.json" to WhatsAppLookupRequest.serializer(),
        "whatsapp_lookup_response.json" to WhatsAppLookupResponse.serializer(),
        "whatsapp_changes_response.json" to WhatsAppChanges.serializer(),
        "whatsapp_event_status.json" to WhatsAppEvent.serializer(),
        "whatsapp_event_chat.json" to WhatsAppEvent.serializer(),
        "whatsapp_event_message.json" to WhatsAppEvent.serializer(),
        "whatsapp_event_removed.json" to WhatsAppEvent.serializer(),
        "whatsapp_event_typing.json" to WhatsAppEvent.serializer(),
        "push_registration_fcm_whatsapp.json" to PushRegistration.serializer(),
        "whatsapp_photo.json" to WhatsAppPhoto.serializer(),
        "whatsapp_send_photo.json" to SendWhatsAppPhotoRequest.serializer(),
        "whatsapp_suggestions.json" to WhatsAppSuggestions.serializer(),
        "whatsapp_suggestions_request.json" to WhatsAppSuggestionsRequest.serializer(),
    )

    private fun <T> read(serializer: KSerializer<T>, name: String): T = LinkJson.decodeFromString(serializer, RepoFiles.fixture(name))

    @Suppress("UNCHECKED_CAST")
    @Test
    fun everyWhatsAppFixtureRoundTrips() {
        for ((name, serializer) in fixtures) {
            val s = serializer as KSerializer<Any>
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(s, LinkJson.decodeFromJsonElement(s, fixture)))
        }
        val onDisk = RepoFiles.fixtures.list()!!.filter { it.startsWith("whatsapp_") }.toSet()
        assertEquals(onDisk, fixtures.keys.filter { it.startsWith("whatsapp_") }.toSet())
    }

    /** Every value of the contract's enums (openapi.json) has its own entry here, not the fallback. */
    @Test
    fun enumsCoverTheContract() {
        // testdata/whatsapp_enums.json, which the Go tests keep equal to openapi.json; a change
        // there runs this test and the iPhone's (fast-test watches contract/testdata).
        val enums = LinkJson.parseToJsonElement(RepoFiles.text("server/callsvc/contract/testdata/whatsapp_enums.json"))
            .jsonObject.getValue("enums").jsonObject
        assertEquals(8, enums.size)
        fun values(name: String) = enums.getValue(name).jsonArray.map { it.jsonPrimitive.content }
        val schemas = LinkJson.parseToJsonElement(RepoFiles.text("server/callsvc/api/openapi.json"))
            .jsonObject.getValue("components").jsonObject.getValue("schemas").jsonObject
        fun schemaValues(schema: String) = schemas.getValue(schema).jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }
        fun names(entries: List<Enum<*>>) = entries.map { it.name.lowercase() }.filter { it != "unknown" }
        assertEquals(values("WhatsAppState"), names(enumEntries<WhatsAppState>()))
        assertEquals(values("WhatsAppChatKind"), names(enumEntries<WhatsAppChatKind>()))
        assertEquals(values("WhatsAppMessageKind"), names(enumEntries<WhatsAppMessageKind>()))
        assertEquals(values("WhatsAppMessageStatus"), names(enumEntries<WhatsAppMessageStatus>()))
        assertEquals(values("WhatsAppFailure"), names(enumEntries<WhatsAppFailure>()))
        assertEquals(values("WhatsAppOrigin"), names(enumEntries<WhatsAppOrigin>()))
        assertEquals(values("WhatsAppTypingState"), names(enumEntries<WhatsAppTypingState>()))
        assertEquals(values("WhatsAppEventKind"), names(enumEntries<WhatsAppEventKind>()))
        assertTrue(WhatsAppEvent.EVENT in schemaValues("EventType"))
        assertTrue(WhatsAppPush.KIND in schemaValues("PushKind"))
    }

    @Test
    fun statusReadsTheStates() {
        val connected = read(WhatsAppStatus.serializer(), "whatsapp_status.json")
        assertEquals(WhatsAppState.CONNECTED, connected.stateValue)
        assertTrue(connected.stateValue.linked && connected.stateValue.canRead && !connected.stateValue.canLink)
        assertEquals("+31*******78", connected.account!!.numberRedacted)
        assertEquals(3, connected.unreadMessages)
        assertEquals(1000, connected.limits.maxTextChars)

        val unlinked = read(WhatsAppStatus.serializer(), "whatsapp_status_unlinked.json")
        assertEquals(WhatsAppState.UNLINKED, unlinked.stateValue)
        assertTrue(unlinked.stateValue.canLink && !unlinked.stateValue.canUnlink && !unlinked.stateValue.canRead)
        assertNull(unlinked.account)

        val paused = read(WhatsAppEvent.serializer(), "whatsapp_event_status.json").status!!
        assertEquals(WhatsAppState.PAUSED, paused.stateValue)
        assertTrue(paused.stateValue.linked)
        // A state this app doesn't know reads as unavailable, never as linked.
        assertEquals(WhatsAppState.UNAVAILABLE, connected.copy(state = "hibernating").stateValue)
        assertTrue(WhatsAppState.LOGGED_OUT.canLink && WhatsAppState.LOGGED_OUT.canUnlink)
        assertFalse(WhatsAppState.LOGGED_OUT.canRead)
        assertFalse(WhatsAppState.UNAVAILABLE.canLink || WhatsAppState.UNAVAILABLE.canRead)

        val removed = read(WhatsAppUnlinkResponse.serializer(), "whatsapp_unlink_response.json")
        assertTrue(removed.remoteRemoved)
        assertEquals(WhatsAppState.UNLINKED, removed.status.stateValue)
    }

    @Test
    fun messagesReadSafely() {
        val page = read(WhatsAppMessagesResponse.serializer(), "whatsapp_messages_response.json")
        assertEquals(WhatsAppChatKind.DIRECT, page.chat.kindValue)
        assertNotNull(page.nextBefore)
        val (inbound, uncertain, voice, revoked, fromPrimary, photo) = page.messages
        assertEquals(118L, inbound.createdSeq)
        assertEquals(Direction.INBOUND, inbound.directionValue)
        assertEquals(WhatsAppMessageStatus.RECEIVED, inbound.statusValue)
        assertEquals(WhatsAppMessageStatus.UNCERTAIN, uncertain.statusValue)
        assertFalse(uncertain.statusValue.acknowledged)
        assertEquals(WhatsAppOrigin.LINK, uncertain.originValue)
        assertEquals("iPhone Duo", uncertain.sentBy!!.name)
        assertEquals(WhatsAppMessageKind.VOICE, voice.kindValue)
        assertEquals(14, voice.durationS)
        assertNull(voice.text)
        assertEquals(true, revoked.revoked)
        assertNull(revoked.text)
        assertEquals(WhatsAppOrigin.PRIMARY, fromPrimary.originValue)
        assertTrue(fromPrimary.statusValue.acknowledged)
        assertNotNull(fromPrimary.editedAt)
        assertEquals(WhatsAppMessageKind.PHOTO, photo.kindValue)
        assertNotNull(photo.text)

        // Values from a later contract: an unknown kind is a placeholder, an unknown status is
        // "not sure", never delivered or failed.
        assertEquals(WhatsAppMessageKind.OTHER, inbound.copy(kind = "gif").kindValue)
        assertEquals(WhatsAppMessageStatus.UNCERTAIN, uncertain.copy(status = "bouncing").statusValue)

        val group = read(WhatsAppChatsResponse.serializer(), "whatsapp_chats_response.json").chats[1]
        assertEquals(WhatsAppChatKind.GROUP, group.kindValue)
        assertEquals(3, group.members)
        assertNull(group.phone)
        assertEquals("Noor Bakker", group.lastMessage!!.sender!!.name)

        val changes = read(WhatsAppChanges.serializer(), "whatsapp_changes_response.json")
        val failed = changes.messages.single { it.statusValue == WhatsAppMessageStatus.FAILED }
        assertEquals(WhatsAppFailure.OFFLINE_TOO_LONG, failed.failureValue)
        assertEquals(1, changes.removedMessageIds.size)
        assertFalse(changes.more)

        val queued = read(WhatsAppMessageResponse.serializer(), "whatsapp_send_response_queued.json").message
        assertEquals(WhatsAppMessageStatus.QUEUED, queued.statusValue)
        assertEquals(failed.messageId, queued.messageId)
        assertTrue(failed.version > queued.version)
    }

    @Test
    fun eventsDecodeApartFromTheCallEvents() {
        val kinds = mapOf(
            "whatsapp_event_status.json" to WhatsAppEventKind.STATUS,
            "whatsapp_event_chat.json" to WhatsAppEventKind.CHAT,
            "whatsapp_event_message.json" to WhatsAppEventKind.MESSAGE,
            "whatsapp_event_removed.json" to WhatsAppEventKind.REMOVED,
            "whatsapp_event_typing.json" to WhatsAppEventKind.TYPING,
        )
        for ((name, kind) in kinds) {
            val event = SseEvent("7", "whatsapp", RepoFiles.fixture(name).trim())
            assertEquals(name, kind, decodeWhatsAppEvent(event)!!.kindValue)
            // The existing decoder leaves it alone: no existing `when` over LinkEvent changes.
            assertNull(name, decodeLinkEvent(event))
        }
        val typing = decodeWhatsAppEvent(SseEvent(null, "whatsapp", RepoFiles.fixture("whatsapp_event_typing.json")))!!.typing!!
        assertEquals(WhatsAppTypingState.TYPING, typing.stateValue)
        assertNull(decodeWhatsAppEvent(SseEvent(null, "sms", RepoFiles.fixture("whatsapp_event_message.json"))))
        assertEquals(WhatsAppEventKind.UNKNOWN, decodeWhatsAppEvent(SseEvent(null, "whatsapp", """{"kind":"reaction","reaction":{}}"""))!!.kindValue)
        assertNull(decodeWhatsAppEvent(SseEvent(null, "whatsapp", "not json")))
    }

    @Test
    fun pushCarriesOnlyTheChatAndNeverRings() {
        val data = Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_whatsapp_received.json"))
        assertEquals(setOf("v", "kind", "chat_id", "expires_at", "sent_at_ms"), data.keys)
        // The call push parser ignores it, so it can never reach PushPolicy and ring.
        assertNull(PushMessage.parse(data))
        val push = WhatsAppPush.parse(data)!!
        assertEquals("wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718", push.chatId)
        assertEquals(1797673861L, push.expiresAtS)
        assertEquals(1797673261000L, push.sentAtMs)
        assertEquals("wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718|1797673261000|whatsapp.received", push.dedupeKey)
        // The iPhone's alert carries the same chat.
        val apns = LinkJson.parseToJsonElement(RepoFiles.fixture("push_apns_whatsapp_received.json")).jsonObject
        assertEquals(push.chatId, apns.getValue("chat_id").jsonPrimitive.content)

        assertNotNull(WhatsAppPush.parse(data + ("later_field" to "x")))
        for (bad in listOf(
            data + ("v" to "2"),
            data + ("kind" to "sms.received"),
            data + ("chat_id" to "31612345678@s.whatsapp.net"),
            data + ("chat_id" to "wc_4F1D2C3B5A6978E0A1B2C3D4E5F60718"),
            data + ("call_id" to "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"),
            data + ("expires_at" to "+1797673861"),
            data + ("expires_at" to "0"),
            data + ("sent_at_ms" to "0"),
            data + ("sent_at_ms" to "9223372036854775808"),
            data + ("sent_at_ms" to ""),
            data - "chat_id",
            data - "expires_at",
        )) {
            assertNull(bad.toString(), WhatsAppPush.parse(bad))
        }
    }

    @Test
    fun requestsEncodeLikeTheContract() {
        fun json(name: String) = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
        assertEquals(
            json("whatsapp_send_request.json"),
            LinkJson.encodeToJsonElement(SendWhatsAppRequest.serializer(), SendWhatsAppRequest(chatId = "wc_1c2d3e4f5a6b7c8d9e0fa1b2c3d4e5f6", text = "Sending it now")),
        )
        assertEquals(
            json("whatsapp_send_number_request.json"),
            LinkJson.encodeToJsonElement(SendWhatsAppRequest.serializer(), SendWhatsAppRequest(to = "+31 6 4567 8901", text = "Hi Lotte, this is Alex 👋")),
        )
        assertEquals(json("whatsapp_settings_request.json"), LinkJson.encodeToJsonElement(WhatsAppSettingsPatch.serializer(), WhatsAppSettingsPatch(paused = true)))
        assertEquals("""{"read_receipts":false}""", LinkJson.encodeToString(WhatsAppSettingsPatch.serializer(), WhatsAppSettingsPatch(readReceipts = false)))
        assertEquals(json("whatsapp_unlink_request.json"), LinkJson.encodeToJsonElement(WhatsAppUnlinkRequest.serializer(), WhatsAppUnlinkRequest()))
        assertEquals(json("whatsapp_typing_request.json"), LinkJson.encodeToJsonElement(WhatsAppTypingRequest.serializer(), WhatsAppTypingRequest(WhatsAppTypingRequest.TYPING)))
        assertEquals(json("whatsapp_search_request.json"), LinkJson.encodeToJsonElement(WhatsAppSearchRequest.serializer(), WhatsAppSearchRequest("texel")))
        assertEquals(json("whatsapp_lookup_request.json"), LinkJson.encodeToJsonElement(WhatsAppLookupRequest.serializer(), WhatsAppLookupRequest("+31645678901")))
        assertEquals(json("whatsapp_read_request.json"), LinkJson.encodeToJsonElement(WhatsAppReadRequest.serializer(), WhatsAppReadRequest("wm_8e7d6c5b4a39281706f5e4d3c2b1a090", 118)))

        // The registration names WhatsApp only when the app asks for its pushes.
        assertEquals(
            json("push_registration_fcm_whatsapp.json"),
            LinkJson.encodeToJsonElement(
                PushRegistration.serializer(),
                PushRegistration("fcm", "EXAMPLE-fcm-registration-token:APA91bEXAMPLEonly", appVersion = "1.7.0 (1500)", whatsappAlerts = true),
            ),
        )
        assertEquals(json("push_registration_fcm.json"), LinkJson.encodeToJsonElement(PushRegistration.serializer(), PushRegistration("fcm", "EXAMPLE-fcm-registration-token:APA91bEXAMPLEonly", appVersion = "0.2.0 (5)")))
    }

    /** Photos and reply suggestions: the shared fixtures, and an older server's message without `photo_available`. */
    @Test
    fun photosAndSuggestionsReadAndWriteLikeTheContract() {
        fun json(name: String) = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
        val photo = read(WhatsAppPhoto.serializer(), "whatsapp_photo.json")
        val bytes = nl.digitalpals.link.domain.WhatsAppPhotoRules.decode(photo.jpeg)!!
        assertEquals(16 to 16, nl.digitalpals.link.domain.WhatsAppPhotoRules.checkReceived(bytes))

        val send = read(SendWhatsAppPhotoRequest.serializer(), "whatsapp_send_photo.json")
        assertEquals("By the canal", send.text)
        assertEquals(json("whatsapp_send_photo.json"), LinkJson.encodeToJsonElement(SendWhatsAppPhotoRequest.serializer(), SendWhatsAppPhotoRequest(send.chatId, "By the canal", photo.jpeg)))
        // No caption is an empty string, never a missing field.
        assertEquals(
            setOf("chat_id", "text", "jpeg"),
            LinkJson.encodeToJsonElement(SendWhatsAppPhotoRequest.serializer(), SendWhatsAppPhotoRequest(send.chatId, "", photo.jpeg)).jsonObject.keys,
        )

        assertEquals(json("whatsapp_suggestions_request.json"), LinkJson.encodeToJsonElement(WhatsAppSuggestionsRequest.serializer(), WhatsAppSuggestionsRequest("wm_8e7d6c5b4a39281706f5e4d3c2b1a090")))
        assertEquals(2, read(WhatsAppSuggestions.serializer(), "whatsapp_suggestions.json").replies.size)
        assertEquals(emptyList<String>(), LinkJson.decodeFromString(WhatsAppSuggestions.serializer(), "{\"replies\":[]}").replies)

        // An older server says nothing of photos: the placeholder stays. A newer one says whether Link has it.
        val page = read(WhatsAppMessagesResponse.serializer(), "whatsapp_messages_response.json")
        val older = page.messages.first { it.kindValue == WhatsAppMessageKind.PHOTO }.copy(photoAvailable = null)
        val encoded = LinkJson.encodeToJsonElement(WhatsAppMessage.serializer(), older).jsonObject
        assertFalse("absent stays absent", "photo_available" in encoded.keys)
        val newer = LinkJson.decodeFromJsonElement(WhatsAppMessage.serializer(), JsonObject(encoded + ("photo_available" to JsonPrimitive(true))))
        assertEquals(true, newer.photoAvailable)

        // Nothing private when logged.
        for (text in listOf(send.toString(), photo.toString(), read(WhatsAppSuggestions.serializer(), "whatsapp_suggestions.json").toString())) {
            for (secret in listOf("canal", "/9j/", "bike")) assertFalse("$secret in $text", text.contains(secret))
        }
    }

    /** No log line made from these types holds a text, a name, a number or a QR code. */
    @Test
    fun nothingPrivateInLogs() {
        val page = read(WhatsAppMessagesResponse.serializer(), "whatsapp_messages_response.json")
        val chats = read(WhatsAppChatsResponse.serializer(), "whatsapp_chats_response.json")
        val printed = listOf(
            page.toString(), chats.toString(),
            read(WhatsAppLinkCode.serializer(), "whatsapp_link_code.json").toString(),
            read(SendWhatsAppRequest.serializer(), "whatsapp_send_number_request.json").toString(),
            read(WhatsAppSearchRequest.serializer(), "whatsapp_search_request.json").toString(),
            read(WhatsAppLookupRequest.serializer(), "whatsapp_lookup_request.json").toString(),
            read(WhatsAppEvent.serializer(), "whatsapp_event_typing.json").toString(),
            read(WhatsAppSearchResponse.serializer(), "whatsapp_search_response.json").toString(),
            read(PushRegistration.serializer(), "push_registration_fcm_whatsapp.json").toString(),
        )
        for (text in printed) {
            for (secret in listOf("Anna", "Milo", "Noor", "Lotte", "Texel", "texel", "canal", "+31", "4567", "EXAMPLE", "👋")) {
                assertFalse("$secret in $text", text.contains(secret))
            }
        }
    }
}

private operator fun <T> List<T>.component6(): T = this[5]
