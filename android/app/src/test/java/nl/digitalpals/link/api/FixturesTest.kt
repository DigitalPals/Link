package nl.digitalpals.link.api

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallRules
import nl.digitalpals.link.domain.CallerCrypto
import nl.digitalpals.link.domain.EnrollLink
import nl.digitalpals.link.domain.EnrollParse
import nl.digitalpals.link.domain.GatewayAlerts
import nl.digitalpals.link.domain.LineAlerts
import nl.digitalpals.link.domain.PushAction
import nl.digitalpals.link.domain.PushMessage
import nl.digitalpals.link.domain.PushPolicy
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.ServerAlerts
import nl.digitalpals.link.domain.VocabularyRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every fixture of the call service contract (server/callsvc/api/fixtures)
 * is either decoded by the app's own types or listed as not used by Android,
 * so a new or changed fixture fails here until the app handles it.
 */
class FixturesTest {
    /** Responses and events the app reads. */
    private val reads: Map<String, KSerializer<*>> = mapOf(
        "ai_status.json" to AiStatus.serializer(),
        "settings_response_ai.json" to SettingsResponse.serializer(),
        "active_calls_response.json" to ActiveCallsResponse.serializer(),
        "answer_response.json" to AnswerResponse.serializer(),
        "app_android_response.json" to AndroidAppRelease.serializer(),
        "call_inbound_answered_elsewhere.json" to CallView.serializer(),
        "call_inbound_caller_cancelled.json" to CallView.serializer(),
        "call_inbound_ringing.json" to CallView.serializer(),
        "call_inbound_ringing_be.json" to CallView.serializer(),
        "decline_response.json" to DeclineResponse.serializer(),
        "deleted_event.json" to DeletedEvent.serializer(),
        "device_view.json" to DeviceView.serializer(),
        "device_self_response.json" to DeviceView.serializer(),
        "enroll_response.json" to EnrollResponse.serializer(),
        "favourites_event.json" to FavouritesEvent.serializer(),
        "favourites_response.json" to FavouritesResponse.serializer(),
        "error_answered_elsewhere.json" to ErrorResponse.serializer(),
        "error_favourites_changed.json" to ErrorResponse.serializer(),
        "error_number_premium.json" to ErrorResponse.serializer(),
        "error_rate_limited.json" to ErrorResponse.serializer(),
        "health.json" to HealthResponse.serializer(),
        "hello_event.json" to HelloEvent.serializer(),
        "history_response.json" to HistoryResponse.serializer(),
        "place_call_response.json" to PlaceCallResponse.serializer(),
        "place_call_response_be.json" to PlaceCallResponse.serializer(),
        "rotate_push_key_response.json" to RotateResponse.serializer(),
        "rotate_response.json" to RotateResponse.serializer(),
        "sms_inbound_response_be.json" to SmsMessageResponse.serializer(),
        "sms_message_response.json" to SmsMessageResponse.serializer(),
        "sms_message_response_be.json" to SmsMessageResponse.serializer(),
        "sms_messages_response.json" to SmsMessagesResponse.serializer(),
        "sms_sync_response.json" to SmsSyncResponse.serializer(),
        "gateway_status_paired.json" to GatewayStatus.serializer(),
        "gateway_status_invited.json" to GatewayStatus.serializer(),
        "gateway_status_legacy_trial.json" to GatewayStatus.serializer(),
        "gateway_status_claimed.json" to GatewayStatus.serializer(),
        "gateway_status_offline.json" to GatewayStatus.serializer(),
        "gateway_invitation_response.json" to GatewayInvitation.serializer(),
        "status_response.json" to StatusResponse.serializer(),
        "status_response_no_service.json" to StatusResponse.serializer(),
        "status_response_no_gateway.json" to StatusResponse.serializer(),
        "error_gateway_lan_only.json" to ErrorResponse.serializer(),
        "error_gateway_not_claimed.json" to ErrorResponse.serializer(),
        "settings_response.json" to SettingsResponse.serializer(),
        "settings_response_default.json" to SettingsResponse.serializer(),
        "settings_event.json" to SettingsEvent.serializer(),
        "error_settings_changed.json" to ErrorResponse.serializer(),
        "devices_response.json" to DevicesResponse.serializer(),
        "device_update_response.json" to PhoneView.serializer(),
        "enrollment_code_response.json" to EnrollmentCodeResponse.serializer(),
        "error_device_self.json" to ErrorResponse.serializer(),
        "error_home_lan_only.json" to ErrorResponse.serializer(),
        "transcript_response_ready.json" to TranscriptResponse.serializer(),
        "transcript_response_pending.json" to TranscriptResponse.serializer(),
        "transcript_event.json" to TranscriptEvent.serializer(),
        "error_transcript_not_found.json" to ErrorResponse.serializer(),
        "call_inbound_assistant_unanswered.json" to CallView.serializer(),
        "history_response_assistant_unanswered.json" to HistoryResponse.serializer(),
        "call_inbound_assistant.json" to CallView.serializer(),
        "call_inbound_screening.json" to CallView.serializer(),
        "history_response_assistant.json" to HistoryResponse.serializer(),
        "transcript_response_assistant.json" to TranscriptResponse.serializer(),
        "assistant_response.json" to AssistantResponse.serializer(),
        "error_assistant_unavailable.json" to ErrorResponse.serializer(),
        "pickup_response.json" to AnswerResponse.serializer(),
        "live_transcript_response.json" to LiveTranscript.serializer(),
        "live_transcript_event.json" to LiveTranscriptEvent.serializer(),
        "transcribe_response.json" to TranscribeResponse.serializer(),
        "error_transcribe_locked.json" to ErrorResponse.serializer(),
        // Remote control of the Link Gateway (contract 4.10).
        "gateway_command_response.json" to GatewayCommand.serializer(),
        "gateway_command_answered.json" to GatewayCommand.serializer(),
        "gateway_command_expired.json" to GatewayCommand.serializer(),
        "gateway_logs_response.json" to GatewayLogs.serializer(),
        "gateway_timing_response.json" to GatewayTiming.serializer(),
        "error_gateway_busy.json" to ErrorResponse.serializer(),
        "error_gateway_logs_none.json" to ErrorResponse.serializer(),
        // The server page (contract 4.17) and the assistant's voices (4.18).
        "activity_response.json" to ActivityResponse.serializer(),
        "releases_response.json" to ReleasesResponse.serializer(),
        "backups_response.json" to BackupsResponse.serializer(),
        "server_restart_response.json" to RestartResponse.serializer(),
        "error_calls_active.json" to ErrorResponse.serializer(),
        "error_restart_too_soon.json" to ErrorResponse.serializer(),
        "assistant_voices_response.json" to AssistantVoicesResponse.serializer(),
        // Suspected spam (contract 4.19).
        "call_inbound_spam_ringing.json" to CallView.serializer(),
        "call_inbound_spam_sent.json" to CallView.serializer(),
        "call_inbound_spam_assistant.json" to CallView.serializer(),
        "history_response_spam.json" to HistoryResponse.serializer(),
        // Rings (contract 4.2): views from a server with rings, and its refusal of another ring.
        "call_inbound_ringing_ring.json" to CallView.serializer(),
        "call_inbound_screening_ring.json" to CallView.serializer(),
        "error_stale_ring.json" to ErrorResponse.serializer(),
        // Call quality: the wait for the Pixel's audio, and a Link that says it is degraded.
        "call_audio_pending.json" to CallView.serializer(),
        "health_degraded.json" to HealthResponse.serializer(),
        // Corrections and the vocabulary (docs/transcripts.md).
        "transcript_response_editing.json" to TranscriptResponse.serializer(),
        "vocabulary_response.json" to Vocabulary.serializer(),
        // This Pixel: the paired status with the Pixel's own settings and its report.
        "gateway_status_managed.json" to GatewayStatus.serializer(),
        // Connect at home (contract 3.2).
        "pairing_status.json" to PairingStatus.serializer(),
        // WhatsApp (contract 4.20); WhatsAppContractTest checks them field by field.
        "whatsapp_status.json" to WhatsAppStatus.serializer(),
        "whatsapp_status_unlinked.json" to WhatsAppStatus.serializer(),
        "whatsapp_link_code.json" to WhatsAppLinkCode.serializer(),
        "whatsapp_unlink_response.json" to WhatsAppUnlinkResponse.serializer(),
        "whatsapp_chats_response.json" to WhatsAppChatsResponse.serializer(),
        "whatsapp_chat_response.json" to WhatsAppChatResponse.serializer(),
        "whatsapp_messages_response.json" to WhatsAppMessagesResponse.serializer(),
        "whatsapp_history_page.json" to WhatsAppMessagesResponse.serializer(),
        "whatsapp_message_response.json" to WhatsAppMessageResponse.serializer(),
        "whatsapp_send_response_queued.json" to WhatsAppMessageResponse.serializer(),
        "whatsapp_search_response.json" to WhatsAppSearchResponse.serializer(),
        "whatsapp_lookup_response.json" to WhatsAppLookupResponse.serializer(),
        "whatsapp_changes_response.json" to WhatsAppChanges.serializer(),
        "whatsapp_event_status.json" to WhatsAppEvent.serializer(),
        "whatsapp_event_chat.json" to WhatsAppEvent.serializer(),
        "whatsapp_event_message.json" to WhatsAppEvent.serializer(),
        "whatsapp_event_removed.json" to WhatsAppEvent.serializer(),
        "whatsapp_event_typing.json" to WhatsAppEvent.serializer(),
        "error_whatsapp_paused.json" to ErrorResponse.serializer(),
        "error_whatsapp_send_abandoned.json" to ErrorResponse.serializer(),
        "error_whatsapp_resync_required.json" to ErrorResponse.serializer(),
        "error_whatsapp_not_on_whatsapp.json" to ErrorResponse.serializer(),
        "error_whatsapp_unavailable.json" to ErrorResponse.serializer(),
        // WhatsApp photos and reply suggestions.
        "whatsapp_photo.json" to WhatsAppPhoto.serializer(),
        "whatsapp_suggestions.json" to WhatsAppSuggestions.serializer(),
    )

    /** Requests the app sends: its encoding must equal the fixture. */
    private val writes: Map<String, KSerializer<*>> = mapOf(
        "history_search_request.json" to HistorySearchRequest.serializer(),
        "enroll_request.json" to EnrollRequest.serializer(),
        "favourites_put_request.json" to FavouritesPutRequest.serializer(),
        "history_delete_request.json" to HistoryDeleteRequest.serializer(),
        "place_call_request.json" to PlaceCallRequest.serializer(),
        "push_registration_fcm.json" to PushRegistration.serializer(),
        "rotate_push_key_request.json" to RotateRequest.serializer(),
        "rotate_request.json" to RotateRequest.serializer(),
        "sms_delete_ids_request.json" to SmsDeleteRequest.serializer(),
        "sms_delete_peer_request.json" to SmsDeleteRequest.serializer(),
        "sms_check_request.json" to SmsCheckRequest.serializer(),
        "sms_send_request.json" to SendSmsRequest.serializer(),
        "gateway_switches_request.json" to GatewaySwitchesRequest.serializer(),
        "gateway_confirmation_request.json" to GatewayConfirmation.serializer(),
        "settings_patch_request.json" to SettingsPatchRequest.serializer(),
        "settings_patch_battery_care_request.json" to SettingsPatchRequest.serializer(),
        "settings_patch_transcripts_request.json" to SettingsPatchRequest.serializer(),
        "settings_patch_receptionist_request.json" to SettingsPatchRequest.serializer(),
        "settings_patch_spam_request.json" to SettingsPatchRequest.serializer(),
        "device_update_request.json" to UpdateDeviceRequest.serializer(),
        "enrollment_code_request.json" to AppEnrollmentCodeRequest.serializer(),
        "assistant_request.json" to AssistantRequest.serializer(),
        "transcribe_request.json" to TranscribeRequest.serializer(),
        "gateway_command_request.json" to GatewayCommandRequest.serializer(),
        "server_restart_request.json" to RestartRequest.serializer(),
        // Rings (contract 4.2): the ring an answer, a decline or a send to the assistant is for.
        "answer_request.json" to RingRequest.serializer(),
        "decline_request.json" to RingRequest.serializer(),
        "assistant_request_ring.json" to AssistantRequest.serializer(),
        // A connected leg's audio at its end.
        "ring_report.json" to RingReport.serializer(),
        "call_quality.json" to CallQualityReport.serializer(),
        // Corrections and the vocabulary (docs/transcripts.md).
        "transcript_patch_request.json" to TranscriptPatchRequest.serializer(),
        "transcript_regenerate_request.json" to TranscriptPatchRequest.serializer(),
        "vocabulary_request.json" to Vocabulary.serializer(),
        // This Pixel: one setting against its revision.
        "gateway_management_request.json" to GatewayManagementRequest.serializer(),
        // Connect at home (contract 3.2): joining with the PIN, and changing it.
        "pairing_request.json" to PairingRequest.serializer(),
        "pairing_pin_request.json" to PairingPinRequest.serializer(),
        // WhatsApp (contract 4.20), and the registration that asks for its pushes (5.8).
        "whatsapp_settings_request.json" to WhatsAppSettingsPatch.serializer(),
        "whatsapp_unlink_request.json" to WhatsAppUnlinkRequest.serializer(),
        "whatsapp_send_request.json" to SendWhatsAppRequest.serializer(),
        "whatsapp_send_number_request.json" to SendWhatsAppRequest.serializer(),
        "whatsapp_read_request.json" to WhatsAppReadRequest.serializer(),
        "whatsapp_typing_request.json" to WhatsAppTypingRequest.serializer(),
        "whatsapp_search_request.json" to WhatsAppSearchRequest.serializer(),
        "whatsapp_lookup_request.json" to WhatsAppLookupRequest.serializer(),
        "push_registration_fcm_whatsapp.json" to PushRegistration.serializer(),
        "whatsapp_send_photo.json" to SendWhatsAppPhotoRequest.serializer(),
        "whatsapp_suggestions_request.json" to WhatsAppSuggestionsRequest.serializer(),
    )

    private val pushes = setOf(
        "push_fcm_incoming.json", "push_fcm_ended.json", "push_fcm_sms_received.json", "push_fcm_line_status.json", "push_fcm_gateway_changed.json",
        "push_fcm_server_changed.json", "push_fcm_server_changed_phone_removed.json",
        "push_fcm_incoming_screened.json", "push_fcm_ended_assistant.json", "push_fcm_ended_screened.json", "push_fcm_assistant_message.json",
        "push_fcm_assistant_answered.json", "push_fcm_assistant_answered_spam.json",
        "push_fcm_incoming_ring.json", "push_fcm_incoming_screened_ring.json",
        "push_fcm_ended_ring.json", "push_fcm_ended_assistant_ring.json", "push_fcm_ended_screened_ring.json",
        "push_fcm_whatsapp_received.json",
    )

    /** Not used by the Android app: the admin API and the iPhone's APNs payloads and registration. */
    private val notForAndroid = setOf(
        "admin_create_code_request.json",
        "admin_create_code_response.json",
        "admin_health.json",
        "admin_update_device_request.json",
        "push_apns_assistant_answered.json",
        "push_apns_assistant_answered_spam.json",
        "push_apns_assistant_message.json",
        "push_apns_gateway_changed.json",
        "push_apns_incoming.json",
        "push_apns_incoming_ring.json",
        "push_apns_incoming_screened.json",
        "push_apns_incoming_screened_ring.json",
        "push_apns_line_status.json",
        "push_apns_server_changed.json",
        "push_apns_server_changed_phone_removed.json",
        "push_apns_sms_received.json",
        "push_registration_apns.json",
        "push_apns_whatsapp_received.json",
        "push_registration_apns_whatsapp.json",
    )

    @Test
    fun everyFixtureIsClassified() {
        val all = RepoFiles.fixtures.list()!!.filter { it.endsWith(".json") }.toSet()
        val known = reads.keys + writes.keys + pushes + notForAndroid
        assertEquals("unclassified fixtures", emptySet<String>(), all - known)
        assertEquals("missing fixtures", emptySet<String>(), known - all)
    }

    @Test
    fun homePairingShapes() {
        val status = LinkJson.decodeFromString(PairingStatus.serializer(), RepoFiles.fixture("pairing_status.json"))
        assertEquals(nl.digitalpals.link.domain.LanPairing.Mode.JOIN, nl.digitalpals.link.domain.LanPairing.Mode.of(status.mode))

        // What the app sends to join: the mode it showed, the PIN, the usual device fields, no code.
        val join = PairingRequest(mode = "join", pin = "012345", platform = "android", deviceName = "Galaxy Z Fold8", appVersion = "0.1.0 (1)")
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("pairing_request.json")), LinkJson.encodeToJsonElement(PairingRequest.serializer(), join))
        // With a push token, as at enrollment by code.
        val withPush = LinkJson.encodeToJsonElement(PairingRequest.serializer(), join.copy(push = PushRegistration("fcm", "tok"))).jsonObject
        assertEquals(setOf("mode", "pin", "platform", "device_name", "app_version", "push"), withPush.keys)

        // Changing the PIN sends the current one; setting the first leaves it out.
        val change = PairingPinRequest(pin = "012345", currentPin = "654321")
        assertEquals(LinkJson.parseToJsonElement(RepoFiles.fixture("pairing_pin_request.json")), LinkJson.encodeToJsonElement(PairingPinRequest.serializer(), change))
        assertEquals("""{"pin":"012345"}""", LinkJson.encodeToString(PairingPinRequest.serializer(), PairingPinRequest("012345")))

        // The PIN never shows in a log line.
        listOf(join.toString(), change.toString()).forEach { text ->
            assertFalse(text, text.contains("012345"))
            assertFalse(text, text.contains("654321"))
        }
    }

    @Test
    fun linkAiShapes() {
        val statusJson = RepoFiles.fixture("ai_status.json")
        val status = LinkJson.decodeFromString(AiStatus.serializer(), statusJson)
        assertEquals(AiStatus("2026-12", 120, 10, listOf(AiIssue.OPENAI_UNAVAILABLE, AiIssue.TRANSCRIPTION_STALLED, AiIssue.SUMMARIES_FAILING, AiIssue.BUDGET_WARNING)), status)
        assertEquals(LinkJson.parseToJsonElement(statusJson), LinkJson.encodeToJsonElement(AiStatus.serializer(), status))
        // Every field is required; issues may be empty.
        assertEquals(emptyList<String>(), LinkJson.decodeFromString(AiStatus.serializer(), """{"month":"2026-12","seconds":0,"estimated_cents":0,"issues":[]}""").issues)
        assertTrue(runCatching { LinkJson.decodeFromString(AiStatus.serializer(), """{"month":"2026-12","seconds":0,"estimated_cents":0}""") }.isFailure)

        val withAi = RepoFiles.fixture("settings_response_default.json")
        val settings = LinkJson.decodeFromString(SettingsResponse.serializer(), withAi)
        assertEquals(AiSettings(), settings.ai)
        assertEquals(LinkJson.parseToJsonElement(withAi), LinkJson.encodeToJsonElement(SettingsResponse.serializer(), settings))
        // A server older than Link AI sends no group: the page's controls hide.
        val older = JsonObject(LinkJson.parseToJsonElement(withAi).jsonObject - "ai")
        assertNull(LinkJson.decodeFromJsonElement(SettingsResponse.serializer(), older).ai)
        assertEquals(
            """{"version":4,"ai":{"retention_days":30}}""",
            LinkJson.encodeToString(SettingsPatchRequest.serializer(), SettingsPatchRequest(4, ai = AiSettingsPatch(retentionDays = 30))),
        )

        assertEquals("""{"query":"afspraak"}""", LinkJson.encodeToString(HistorySearchRequest.serializer(), HistorySearchRequest("afspraak")))
        assertEquals("""{"query":"afspraak","before":"c1"}""", LinkJson.encodeToString(HistorySearchRequest.serializer(), HistorySearchRequest("afspraak", "c1")))

        val custom = LinkJson.parseToJsonElement(RepoFiles.fixture("settings_response_ai.json"))
        val decoded = LinkJson.decodeFromJsonElement(SettingsResponse.serializer(), custom)
        assertEquals(
            AiSettings(favouritesBreakQuiet = true, knownNumbers = listOf("+31612345678"), knownRule = AiRule.RING,
                unknownRule = AiRule.ASSISTANT, retentionDays = 30, rateCentsPerMinute = 5, budgetCents = 1000),
            decoded.ai,
        )
        assertEquals(custom, LinkJson.encodeToJsonElement(SettingsResponse.serializer(), decoded))
    }

    @Test
    fun responsesDecode() {
        for ((name, serializer) in reads) {
            val value = runCatching { LinkJson.decodeFromString(serializer, RepoFiles.fixture(name)) }
                .getOrElse { throw AssertionError("$name: ${it.message}", it) }
            assertNotNull(name, value)
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun requestsEncodeLikeTheFixtures() {
        for ((name, serializer) in writes) {
            val s = serializer as KSerializer<Any>
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            val roundTrip = LinkJson.encodeToJsonElement(s, LinkJson.decodeFromString(s, RepoFiles.fixture(name)))
            assertEquals(name, fixture, roundTrip)
        }
    }

    @Test
    fun callQualityFixturesUseKnownValues() {
        // Connected, on this phone, waiting for the Pixel's audio.
        val pending = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_audio_pending.json"))
        assertEquals(true, pending.audioPending)
        assertEquals(CallState.CONNECTED, pending.stateValue)
        assertEquals(DeviceCallState.ANSWERED, pending.deviceValue)
        assertNotNull(pending.ownerDeviceId)
        assertEquals(CallPhase.CONNECTED, CallRules.phaseOf(pending))
        // Absent everywhere else: no wait.
        for (name in listOf("call_inbound_ringing.json", "call_inbound_answered_elsewhere.json", "call_inbound_assistant.json")) {
            assertNull(name, LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture(name)).audioPending)
        }

        // Every field of the report is modelled, and none is optional.
        val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture("call_quality.json")).jsonObject
        val report = LinkJson.decodeFromJsonElement(CallQualityReport.serializer(), fixture)
        assertEquals(fixture, LinkJson.encodeToJsonElement(CallQualityReport.serializer(), report))
        assertEquals(12, fixture.size)
        assertTrue(report.codec in CallQualityReport.CODECS)
        assertTrue(report.end in CallQualityReport.ENDS)
        assertEquals(CallQualityReport.OPUS, report.codec)
        assertEquals(CallQualityReport.NORMAL, report.end)
        for ((field, value) in fixture.filterKeys { it != "codec" && it != "end" }) {
            assertTrue(field, value.jsonPrimitive.content.toIntOrNull() != null)
        }

        val degraded = LinkJson.decodeFromString(HealthResponse.serializer(), RepoFiles.fixture("health_degraded.json"))
        assertEquals("degraded", degraded.status)
        assertEquals(LinkJson.decodeFromString(HealthResponse.serializer(), RepoFiles.fixture("health.json")).apiVersion, degraded.apiVersion)
    }

    @Test
    fun gatewayFixturesUseKnownValues() {
        val paired = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture("gateway_status_paired.json"))
        assertEquals(GatewayStatus.PAIRED, paired.state)
        assertEquals(GatewayStatus.ROUTE_NOT_READY, paired.calls)
        assertEquals(GatewayStatus.ROUTE_READY, paired.sms)
        assertEquals(4, paired.pixel!!.ageS)
        // When the Pixel last reached Link, and the Link Gateway version it reported.
        assertEquals("2033-05-18T03:33:16Z", paired.lastSeenAt)
        assertEquals("0.9.4", paired.appVersion)
        // The Pixel's reception, while its report is fresh.
        assertEquals(GatewayRadio(GatewayRadio.SERVICE_IN, 3, GatewayRadio.RAT_LTE, -98, -11, 9, roaming = false, ageS = 4), paired.radio)
        val invited = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture("gateway_status_invited.json"))
        assertEquals(GatewayStatus.INVITED, invited.state)
        assertNotNull(invited.invitationExpiresAt)
        assertNull(invited.pixel)
        val legacy = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture("gateway_status_legacy_trial.json"))
        assertEquals(GatewayStatus.LEGACY_TRIAL, legacy.state)
        assertEquals(GatewaySwitches(calls = false, sms = false), legacy.switches)
        assertEquals("2033-05-18T03:33:08Z", legacy.lastSeenAt)
        assertNull(legacy.appVersion)
        // Offline: no fresh report, but when it was last seen and its version stay.
        val offline = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture("gateway_status_offline.json"))
        assertEquals(GatewayStatus.PAIRED, offline.state)
        assertEquals(GatewayStatus.ROUTE_OFFLINE, offline.calls)
        assertEquals(GatewayStatus.ROUTE_OFFLINE, offline.sms)
        assertNull(offline.pixel)
        assertEquals("2033-05-18T03:30:16Z", offline.lastSeenAt)
        assertEquals("0.9.4", offline.appVersion)
        assertNull(invited.lastSeenAt)
        // A switch change sends only the switch it changes.
        assertEquals("""{"sms":false}""", LinkJson.encodeToString(GatewaySwitchesRequest.serializer(), GatewaySwitchesRequest(sms = false)))
        // The invitation's text is a secret: it never reaches a log through toString.
        val invitation = LinkJson.decodeFromString(GatewayInvitation.serializer(), RepoFiles.fixture("gateway_invitation_response.json"))
        assertTrue(invitation.invitation.startsWith("{\"version\":1,"))
        assertTrue("invite" !in invitation.toString())
        val lanOnly = LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_gateway_lan_only.json"))
        assertEquals("gateway_lan_only", lanOnly.error.code)

        // Claimed: the deadline and the claim, which no other state has.
        val claimed = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture("gateway_status_claimed.json"))
        assertEquals(GatewayStatus.CLAIMED, claimed.state)
        assertNotNull(claimed.invitationExpiresAt)
        assertEquals(GatewayClaim(code = "3f9a0c47b2e81d65", name = "Pixel 8"), claimed.claim)
        assertNull(claimed.pixel)
        listOf(paired, invited, legacy).forEach { assertNull(it.state, it.claim) }
        // Gateway 0.9 sends no name.
        assertNull(LinkJson.decodeFromString(GatewayClaim.serializer(), """{"code":"3f9a0c47b2e81d65"}""").name)
        // The confirmation sends the claim's code back.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_confirmation_request.json")),
            LinkJson.encodeToJsonElement(GatewayConfirmation.serializer(), GatewayConfirmation(claimed.claim!!.code)),
        )
        val notClaimed = LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_gateway_not_claimed.json"))
        assertEquals("gateway_not_claimed", notClaimed.error.code)

        listOf(invited, legacy, offline, claimed).forEach { assertNull(it.state, it.radio) }
        // Every field of every status is modelled: encoding the decoded status gives the fixture back.
        for (name in listOf("gateway_status_paired.json", "gateway_status_invited.json", "gateway_status_legacy_trial.json", "gateway_status_claimed.json", "gateway_status_offline.json")) {
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            val status = LinkJson.decodeFromJsonElement(GatewayStatus.serializer(), fixture)
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(GatewayStatus.serializer(), status))
        }
    }

    @Test
    fun pixelManagementUsesTheContractsWire() {
        val statusJson = RepoFiles.fixture("gateway_status_managed.json")
        val fixture = LinkJson.parseToJsonElement(statusJson)
        val status = LinkJson.decodeFromJsonElement(GatewayStatus.serializer(), fixture)
        // Every field is modelled: encoding the decoded status gives the JSON back.
        assertEquals(fixture, LinkJson.encodeToJsonElement(GatewayStatus.serializer(), status))
        assertEquals(GatewayStatus.PAIRED, status.state)
        assertNotNull("a fresh report comes with the settings report", status.pixel)
        val m = status.management!!
        assertEquals(
            GatewayManagement(
                revision = "0123456789abcdef",
                silent = true,
                screen = true,
                media = false,
                report = GatewayManagementReport(
                    revision = "0123456789abcdef",
                    silent = GatewayManagementReport.APPLIED,
                    screen = GatewayManagementReport.CHANGED,
                    media = GatewayManagementReport.OFF,
                    consent = true,
                    root = true,
                    unlocked = true,
                    spam = false,
                    standby = false,
                    display = GatewayManagementReport.DISPLAY_OFF,
                    screenOnS = 90,
                    wakes = 3,
                    power = GatewayManagementReport.POWER_OK,
                    tempDeciC = 264,
                ),
            ),
            m,
        )
        val r = m.report!!
        listOf(r.silent, r.screen, r.media).forEach { assertTrue(it, it in GatewayManagementReport.STATES) }
        assertTrue(r.display in GatewayManagementReport.DISPLAYS)
        assertTrue(r.power in GatewayManagementReport.POWERS)

        // The report comes only while fresh, and the temperature only when Android gave it.
        val bare = LinkJson.decodeFromString(GatewayManagement.serializer(), """{"revision":"0123456789abcdef","silent":false,"screen":false,"media":false}""")
        assertNull(bare.report)
        val noTemp = fixture.jsonObject.getValue("management").jsonObject.let { o ->
            val report = o.getValue("report").jsonObject
            JsonObject(o + ("report" to JsonObject(report - "temp_deci_c")))
        }
        val decoded = LinkJson.decodeFromJsonElement(GatewayManagement.serializer(), noTemp)
        assertNull(decoded.report!!.tempDeciC)
        assertEquals(noTemp, LinkJson.encodeToJsonElement(GatewayManagement.serializer(), decoded))

        // A Link without them, and every state but paired, send none: the group hides.
        for (name in listOf("gateway_status_paired.json", "gateway_status_offline.json", "gateway_status_invited.json", "gateway_status_claimed.json", "gateway_status_legacy_trial.json")) {
            assertNull(name, LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture(name)).management)
        }

        // A change: `management` is the only key, with the revision and the one setting.
        val one = GatewayManagementRequest(GatewayManagementChange("0123456789abcdef", silent = true))
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_management_request.json")),
            LinkJson.encodeToJsonElement(GatewayManagementRequest.serializer(), one),
        )
        // Apply again sends `reapply` alone; Restore sends all three off.
        assertEquals(
            """{"management":{"revision":"0123456789abcdef","reapply":true}}""",
            LinkJson.encodeToString(GatewayManagementRequest.serializer(), GatewayManagementRequest(GatewayManagementChange.reapply("0123456789abcdef"))),
        )
        assertEquals(
            """{"management":{"revision":"0123456789abcdef","silent":false,"screen":false,"media":false}}""",
            LinkJson.encodeToString(GatewayManagementRequest.serializer(), GatewayManagementRequest(GatewayManagementChange.restore("0123456789abcdef"))),
        )
        // The other change of PATCH /v1/gateway never carries them.
        assertEquals("""{"calls":true}""", LinkJson.encodeToString(GatewaySwitchesRequest.serializer(), GatewaySwitchesRequest(calls = true)))
    }

    @Test
    fun remoteControlFixturesUseKnownValues() {
        // Every field of every command is modelled: encoding the decoded command gives the fixture back.
        for (name in listOf("gateway_command_response.json", "gateway_command_answered.json", "gateway_command_expired.json")) {
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            val c = LinkJson.decodeFromJsonElement(GatewayCommand.serializer(), fixture)
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(GatewayCommand.serializer(), c))
            assertTrue(name, c.kind in GatewayCommand.KINDS)
            assertTrue(name, c.state in GatewayCommand.STATES)
            c.outcome?.let { assertTrue(name, it in GatewayCommand.OUTCOMES) }
            // An outcome exactly when done or failed; a finish time once it is over.
            assertEquals(name, c.state == GatewayCommand.DONE || c.state == GatewayCommand.FAILED, c.outcome != null)
            assertEquals(name, !c.open, c.finishedAt != null)
        }
        val sent = LinkJson.decodeFromString(GatewayCommand.serializer(), RepoFiles.fixture("gateway_command_response.json"))
        assertEquals(GatewayCommand(id = "7c2b9e4f1a0d3865", kind = GatewayCommand.TEST_CALL, state = GatewayCommand.SENT, requestedAt = "2033-05-18T03:34:02Z"), sent)
        assertTrue(sent.open)
        val answered = LinkJson.decodeFromString(GatewayCommand.serializer(), RepoFiles.fixture("gateway_command_answered.json"))
        assertEquals(GatewayCommand.OUTCOME_ANSWERED, answered.outcome)
        assertEquals(3120L, answered.answerMs)
        val expired = LinkJson.decodeFromString(GatewayCommand.serializer(), RepoFiles.fixture("gateway_command_expired.json"))
        assertEquals(GatewayCommand.EXPIRED, expired.state)
        assertNull(expired.outcome)
        // The paired status lists what the Pixel can do now, and its last command.
        val paired = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture("gateway_status_paired.json"))
        val commands = paired.commands!!
        assertEquals(listOf(GatewayCommand.RESTART, GatewayCommand.RECONNECT, GatewayCommand.CHECK_UPDATE, GatewayCommand.SEND_LOGS, GatewayCommand.TEST_TEXT), commands.supported)
        assertTrue(commands.supported.all { it in GatewayCommand.KINDS })
        assertEquals(GatewayCommand.OUTCOME_DELIVERED, commands.last?.outcome)
        assertEquals(8400L, commands.last?.roundTripMs)
        // Older states have no commands at all.
        listOf("gateway_status_invited.json", "gateway_status_claimed.json", "gateway_status_legacy_trial.json").forEach {
            assertNull(it, LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture(it)).commands)
        }
        // A command sends only its kind.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_command_request.json")),
            LinkJson.encodeToJsonElement(GatewayCommandRequest.serializer(), GatewayCommandRequest(GatewayCommand.TEST_CALL)),
        )

        val logsFixture = LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_logs_response.json"))
        val logs = LinkJson.decodeFromJsonElement(GatewayLogs.serializer(), logsFixture)
        assertEquals(logsFixture, LinkJson.encodeToJsonElement(GatewayLogs.serializer(), logs))
        assertEquals("2033-05-18T03:33:20Z", logs.receivedAt)
        assertEquals("0.15.0", logs.appVersion)
        assertEquals("command send_logs", logs.lines.last().text)
        // Fixed words: no run of more than 7 digits, so no phone number fits.
        assertTrue(logs.lines.none { Regex("[0-9]{8}").containsMatchIn(it.text) })

        val timingFixture = LinkJson.parseToJsonElement(RepoFiles.fixture("gateway_timing_response.json"))
        val timing = LinkJson.decodeFromJsonElement(GatewayTiming.serializer(), timingFixture)
        assertEquals(timingFixture, LinkJson.encodeToJsonElement(GatewayTiming.serializer(), timing))
        assertEquals(3, timing.calls.size)
        assertEquals(GatewayCallTiming("2033-05-18T03:12:44Z", "inbound", ringMs = 820, audioMs = 1400, jitterMs = 12, gaps = 2), timing.calls[0])
        assertEquals(GatewayCallTiming("2033-05-18T01:40:31Z", "inbound", ringMs = 1310), timing.calls[2])
        assertEquals(1250L to 10L, timing.medianAudioMs to timing.medianJitterMs)
        // No calls through the Pixel (also without a Gateway listener).
        assertEquals(GatewayTiming(), LinkJson.decodeFromString(GatewayTiming.serializer(), """{"calls": []}"""))

        assertEquals("gateway_busy", LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_gateway_busy.json")).error.code)
        assertEquals("gateway_logs_none", LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_gateway_logs_none.json")).error.code)
    }

    @Test
    fun serverPageFixturesUseKnownValues() {
        val activityFixture = LinkJson.parseToJsonElement(RepoFiles.fixture("activity_response.json"))
        val activity = LinkJson.decodeFromJsonElement(ActivityResponse.serializer(), activityFixture)
        // Every field is modelled: encoding the decoded page gives the fixture back.
        assertEquals(activityFixture, LinkJson.encodeToJsonElement(ActivityResponse.serializer(), activity))
        assertTrue(activity.more)
        assertEquals(11, activity.events.size)
        assertTrue(activity.events.all { it.kind in ActivityEvent.KINDS })
        // Newest first, ids falling.
        assertEquals(activity.events.map { it.id.toLong() }.sortedDescending(), activity.events.map { it.id.toLong() })
        assertEquals(ActivityEvent("212", "2026-12-15T09:41:07Z", ActivityEvent.SERVER_RESTART, by = "Galaxy Z Fold8", target = RestartTarget.ASTERISK), activity.events[0])
        assertEquals(ActivityEvent("210", "2026-12-15T08:47:30Z", ActivityEvent.GATEWAY_COMMAND, by = "Galaxy Z Fold8", outcome = GatewayCommand.OUTCOME_ANSWERED, command = GatewayCommand.TEST_CALL), activity.events[2])
        assertEquals(ActivityEvent("206", "2026-12-14T21:15:00Z", ActivityEvent.GATEWAY_UPDATED, version = "0.9.4", previousVersion = "0.9.3"), activity.events[6])
        assertEquals(ActivityEvent("205", "2026-12-14T21:14:12Z", ActivityEvent.GATEWAY_SMS_ON), activity.events[7])
        assertEquals(ActivityEvent("202", "2026-12-14T20:12:40Z", ActivityEvent.GATEWAY_CALL_MISSED), activity.events[10])
        activity.events.filter { it.issue != null }.forEach { assertTrue(it.issue in nl.digitalpals.link.domain.LineAlerts.ISSUES) }
        activity.events.filter { it.target != null }.forEach { assertTrue(it.target in RestartTarget.ALL) }
        activity.events.filter { it.command != null }.forEach { assertTrue(it.command in GatewayCommand.KINDS) }
        // Names and versions only: never a number, a text or a token.
        assertTrue(activity.toString(), "Galaxy" !in activity.events.first().toString())

        val releases = LinkJson.decodeFromString(ReleasesResponse.serializer(), RepoFiles.fixture("releases_response.json"))
        assertEquals(Release("0.3.0", 57, "2026-12-10T21:04:05Z", 48213504), releases.android)
        assertNull(releases.gateway)

        val backupsFixture = LinkJson.parseToJsonElement(RepoFiles.fixture("backups_response.json"))
        val backups = LinkJson.decodeFromJsonElement(BackupsResponse.serializer(), backupsFixture)
        assertEquals(backupsFixture, LinkJson.encodeToJsonElement(BackupsResponse.serializer(), backups))
        assertEquals(Backup("2026-12-15T03:02:19Z", Backup.OK, 2147483648, 94), backups.last)
        assertEquals(listOf(Backup.OK, Backup.FAILED, Backup.OK), backups.recent.map { it.outcome })
        assertNull(backups.recent[1].sizeBytes)
        // No backup recorded yet.
        assertEquals(BackupsResponse(), LinkJson.decodeFromString(BackupsResponse.serializer(), """{"last": null, "recent": []}"""))

        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("server_restart_request.json")),
            LinkJson.encodeToJsonElement(RestartRequest.serializer(), RestartRequest(RestartTarget.CALLSVC)),
        )
        assertEquals(RestartResponse(RestartTarget.CALLSVC, "2026-12-15T09:41:07Z"), LinkJson.decodeFromString(RestartResponse.serializer(), RepoFiles.fixture("server_restart_response.json")))
        assertEquals("calls_active", LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_calls_active.json")).error.code)
        val soon = LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_restart_too_soon.json")).error
        assertEquals("restart_too_soon" to 38, soon.code to soon.retryAfterS)

        val voices = LinkJson.decodeFromString(AssistantVoicesResponse.serializer(), RepoFiles.fixture("assistant_voices_response.json"))
        assertEquals(listOf(AssistantVoice("cedar", "Cedar", "Dutch")), voices.voices)
        assertEquals(Receptionist.DEFAULT_VOICE, voices.voices.first().id)
    }

    @Test
    fun historySummariesAreRead() {
        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json"))
        val withSummary = history.entries.filter { it.summary != null }
        assertEquals(listOf("De garage bevestigt dat de auto morgen na twaalf uur klaar is."), withSummary.map { it.summary })
        // Only with a ready transcript.
        assertTrue(withSummary.all { it.transcript == "ready" })
    }

    @Test
    fun statusFixturesUseKnownValues() {
        val known = mapOf(
            "service" to setOf("in", "out", "emergency", "off", "unknown"),
            "rat" to setOf("nr", "nr_nsa", "lte", "umts", "gsm", "none", "unknown"),
            "charge" to setOf(GatewayBattery.CHARGING, GatewayBattery.FULL, GatewayBattery.PAUSED, GatewayBattery.UNPLUGGED),
            // Calls reach Link only through the Pixel: also while no Gateway is paired.
            "route" to setOf(LineHealth.ROUTE_GATEWAY),
            "registration" to setOf(LineHealth.REGISTERED, LineHealth.UNREGISTERED, LineHealth.UNKNOWN),
        )
        for (name in listOf("status_response.json", "status_response_no_service.json", "status_response_no_gateway.json")) {
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            val status = LinkJson.decodeFromJsonElement(StatusResponse.serializer(), fixture)
            // Every field is modelled: encoding the decoded status gives the fixture back.
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(StatusResponse.serializer(), status))
            status.gateway.radio?.let {
                assertTrue(name, it.service in known.getValue("service"))
                assertTrue(name, it.rat in known.getValue("rat"))
            }
            status.gateway.radioHistory.forEach { assertTrue(name, it.rat in known.getValue("rat")) }
            status.gateway.battery?.let {
                assertTrue(name, it.charge in known.getValue("charge"))
                // health and care come together, the limit only while care is on.
                assertEquals(name, it.health == null, it.care == null)
                it.health?.let { h -> assertTrue(name, h in GatewayBattery.HEALTHS) }
                it.care?.let { c -> assertTrue(name, c in GatewayBattery.CARES) }
                assertEquals(name, it.care == GatewayBattery.CARE_ON, it.careLimitPercent != null)
            }
            assertTrue(name, status.line.route in known.getValue("route"))
            assertTrue(name, status.line.registration in known.getValue("registration"))
            assertTrue(name, status.line.issues.all { it in LineAlerts.ISSUES })
            assertEquals(name, 1, status.phones.count { it.thisDevice })
        }
        val good = LinkJson.decodeFromString(StatusResponse.serializer(), RepoFiles.fixture("status_response.json"))
        assertEquals(
            GatewayBattery(78, GatewayBattery.CHARGING, 304, health = GatewayBattery.HEALTH_GOOD, cycles = 312, care = GatewayBattery.CARE_ON, careLimitPercent = 80),
            good.gateway.battery,
        )
        assertEquals(4, good.gateway.radioHistory.size)
        val bare = LinkJson.decodeFromString(StatusResponse.serializer(), RepoFiles.fixture("status_response_no_gateway.json"))
        assertEquals(GatewayStatus.UNAVAILABLE, bare.gateway.state)
        assertNull(bare.gateway.radio)
        assertEquals(emptyList<GatewayRadioBucket>(), bare.gateway.radioHistory)
        assertNull(bare.phones.single().lastSeenAt)
    }

    @Test
    fun settingsFixturesUseKnownValues() {
        // Every field is modelled: encoding the decoded settings gives the fixture back.
        for (name in listOf("settings_response.json", "settings_response_default.json")) {
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            val settings = LinkJson.decodeFromJsonElement(SettingsResponse.serializer(), fixture)
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(SettingsResponse.serializer(), settings))
            assertTrue(name, settings.quietHours.mode in QuietHours.MODES)
            assertEquals(name, "Europe/Amsterdam", settings.timeZone)
        }
        val scheduled = LinkJson.decodeFromString(SettingsResponse.serializer(), RepoFiles.fixture("settings_response.json"))
        assertEquals(4L, scheduled.version)
        assertEquals(QuietHours(QuietHours.SCHEDULED, "22:30", "07:00", active = true, changesAt = "2033-05-18T05:00:00Z"), scheduled.quietHours)
        // A new server: version 0, off, the default hours, and no changes_at outside scheduled.
        val fresh = LinkJson.decodeFromString(SettingsResponse.serializer(), RepoFiles.fixture("settings_response_default.json"))
        assertEquals(0L, fresh.version)
        assertEquals(QuietHours(QuietHours.OFF, "22:00", "07:00", active = false), fresh.quietHours)
        // A later group this app doesn't know yet is ignored.
        val later = RepoFiles.fixture("settings_response.json").replaceFirst("{", "{\"voicemail\": {\"enabled\": true},")
        assertEquals(scheduled, LinkJson.decodeFromString(SettingsResponse.serializer(), later))

        // Turning quiet hours on from version 4 sends the version and only the mode.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("settings_patch_request.json")),
            LinkJson.encodeToJsonElement(SettingsPatchRequest.serializer(), SettingsPatchRequest(4, QuietHoursPatch(mode = QuietHours.ON))),
        )
        // A new start sends only the start: the server keeps the rest.
        assertEquals(
            """{"version":4,"quiet_hours":{"from":"23:15"}}""",
            LinkJson.encodeToString(SettingsPatchRequest.serializer(), SettingsPatchRequest(4, QuietHoursPatch(from = "23:15"))),
        )
        val changed = LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_settings_changed.json"))
        assertEquals("settings_changed", changed.error.code)
        assertEquals(5L, LinkJson.decodeFromString(SettingsEvent.serializer(), RepoFiles.fixture("settings_event.json")).version)

        // Battery care: on at 85 here, Link's default (on at 80) on a new server.
        assertEquals(BatteryCare(enabled = true, limitPercent = 85), scheduled.batteryCare)
        assertEquals(BatteryCare(enabled = true, limitPercent = 80), fresh.batteryCare)
        // A server older than battery care sends no group: the app hides its control.
        val older = LinkJson.parseToJsonElement(RepoFiles.fixture("settings_response.json")).jsonObject.filterKeys { it != "battery_care" }
        assertNull(LinkJson.decodeFromJsonElement(SettingsResponse.serializer(), JsonObject(older)).batteryCare)
        // A new limit from version 4 sends the version and only the limit.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("settings_patch_battery_care_request.json")),
            LinkJson.encodeToJsonElement(SettingsPatchRequest.serializer(), SettingsPatchRequest(4, batteryCare = BatteryCarePatch(limitPercent = 85))),
        )
        assertEquals(
            """{"version":4,"battery_care":{"enabled":false}}""",
            LinkJson.encodeToString(SettingsPatchRequest.serializer(), SettingsPatchRequest(4, batteryCare = BatteryCarePatch(enabled = false))),
        )

        // Transcripts: on here, off by default on a new server.
        assertEquals(Transcripts(enabled = true), scheduled.transcripts)
        assertEquals(Transcripts(enabled = false), fresh.transcripts)
        // A server older than transcripts sends no group: the app hides the switch.
        val beforeTranscripts = LinkJson.parseToJsonElement(RepoFiles.fixture("settings_response.json")).jsonObject.filterKeys { it != "transcripts" }
        assertNull(LinkJson.decodeFromJsonElement(SettingsResponse.serializer(), JsonObject(beforeTranscripts)).transcripts)
        // Turning them on from version 4 sends the version and only the switch.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("settings_patch_transcripts_request.json")),
            LinkJson.encodeToJsonElement(SettingsPatchRequest.serializer(), SettingsPatchRequest(4, transcripts = TranscriptsPatch(enabled = true))),
        )

        // The receptionist: on after 12 s but not in quiet hours here; off, 15 s, during quiet hours on a new server.
        // available: Link can run the assistant here, not on a new server without an OpenAI key.
        // spam_to_assistant: off here, on (the default) on a new server.
        assertEquals(Receptionist(enabled = true, answerAfterS = 12, duringQuietHours = false, available = true, spamToAssistant = false), scheduled.receptionist)
        assertEquals(Receptionist(enabled = false, answerAfterS = 15, duringQuietHours = true, available = false, spamToAssistant = true), fresh.receptionist)
        // A server older than sending calls to the assistant sends no available: the app hides that button.
        val beforeAvailable = RepoFiles.fixture("settings_response.json").replace(""""available": true""", """"x": 0""")
        assertFalse(LinkJson.decodeFromString(SettingsResponse.serializer(), beforeAvailable).receptionist!!.available)
        // A server older than the receptionist sends no group: the app hides the section.
        val beforeReceptionist = LinkJson.parseToJsonElement(RepoFiles.fixture("settings_response.json")).jsonObject.filterKeys { it != "receptionist" }
        assertNull(LinkJson.decodeFromJsonElement(SettingsResponse.serializer(), JsonObject(beforeReceptionist)).receptionist)
        // Turning it on with a delay from version 4 sends the version and only those fields.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("settings_patch_receptionist_request.json")),
            LinkJson.encodeToJsonElement(
                SettingsPatchRequest.serializer(),
                SettingsPatchRequest(4, receptionist = ReceptionistPatch(enabled = true, answerAfterS = 12)),
            ),
        )
        assertEquals(
            """{"version":4,"receptionist":{"during_quiet_hours":false}}""",
            LinkJson.encodeToString(SettingsPatchRequest.serializer(), SettingsPatchRequest(4, receptionist = ReceptionistPatch(duringQuietHours = false))),
        )
    }

    @Test
    fun assistantUnableToAnswerIsMissed() {
        val call = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_assistant_unanswered.json"))
        assertEquals(CallState.ENDED, call.stateValue)
        assertEquals(DeviceCallState.CLEARED, call.deviceValue)
        assertEquals(EndReason.ASSISTANT_FAILED, call.endReasonValue)
        assertNull(call.assistant)
        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response_assistant_unanswered.json"))
        val row = history.entries.single()
        assertEquals(HistoryOutcome.MISSED, row.outcomeValue)
        assertEquals(call.endReasonValue, row.endReasonValue)
        assertEquals(call.deviceValue, row.deviceValue)
        assertNull(row.assistant)
        assertNull(row.transcript)
    }

    @Test
    fun assistantFixturesUseKnownValues() {
        // Every field is modelled: encoding the decoded fixture gives it back.
        for ((name, s) in listOf(
            "call_inbound_assistant.json" to CallView.serializer(),
            "call_inbound_screening.json" to CallView.serializer(),
            "history_response_assistant.json" to HistoryResponse.serializer(),
            "transcript_response_assistant.json" to TranscriptResponse.serializer(),
        )) {
            @Suppress("UNCHECKED_CAST")
            val k = s as KSerializer<Any>
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(k, LinkJson.decodeFromJsonElement(k, fixture)))
        }
        // The assistant has the call: every phone sees it, none rings.
        val answering = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_assistant.json"))
        assertEquals(CallState.ASSISTANT, answering.stateValue)
        assertEquals(DeviceCallState.ASSISTANT, answering.deviceValue)
        assertNotNull(answering.assistant!!.answeredAt)
        assertNull(answering.assistant!!.screening)
        assertNull(answering.ringExpiresAt)
        // Put through: the phones ring again, with the caller's name and reason in the view only.
        val screening = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_screening.json"))
        assertEquals(CallState.SCREENING, screening.stateValue)
        assertEquals(DeviceCallState.RINGING, screening.deviceValue)
        assertEquals(AssistantScreening("Jan de Vries", "Wil de offerte voor de verbouwing bespreken."), screening.assistant!!.screening)
        assertNotNull(screening.ringExpiresAt)
        // Their toString never carries what the caller said.
        assertFalse("Jan" in screening.assistant!!.screening.toString())
        assertFalse("offerte" in screening.assistant!!.screening.toString())

        // History: a message (urgent) and a put-through a phone took.
        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response_assistant.json"))
        val (message, put) = history.entries
        assertEquals(HistoryOutcome.ASSISTANT, message.outcomeValue)
        assertEquals(EndReason.ASSISTANT, message.endReasonValue)
        assertEquals(DeviceCallState.ASSISTANT, message.deviceValue)
        assertEquals(TranscriptState.READY, message.transcript)
        assertEquals(AssistantOutcome.MESSAGE, message.assistant!!.outcome)
        assertEquals(AssistantMessage("Jan de Vries", "Wil de offerte voor de verbouwing bespreken.", "0612345678", urgent = true), message.assistant!!.message)
        assertFalse("0612345678" in message.assistant!!.message.toString() || "Jan" in message.assistant!!.message.toString())
        assertEquals(HistoryOutcome.ANSWERED, put.outcomeValue)
        assertEquals(AssistantOutcome.PUT_THROUGH, put.assistant!!.outcome)
        assertNull(put.assistant!!.message)
        assertNotNull(put.answeredAt)
        val outcomes = listOf(AssistantOutcome.MESSAGE, AssistantOutcome.PUT_THROUGH, AssistantOutcome.NO_MESSAGE, AssistantOutcome.FAILED)
        history.entries.forEach { assertTrue(it.callId, it.assistant!!.outcome in outcomes) }
        // A server older than the receptionist: no assistant part.
        assertNull(LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json")).entries.firstNotNullOfOrNull { it.assistant })

        // The assistant's transcript: speakers remote and assistant, no summary.
        val t = LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_assistant.json"))
        assertEquals(message.callId, t.callId)
        assertEquals(TranscriptState.READY, t.state)
        assertNull(t.summary)
        assertEquals(setOf(TranscriptSpeaker.ASSISTANT, TranscriptSpeaker.REMOTE), t.segments.map { it.speaker }.toSet())
        assertEquals(TranscriptSpeaker.ASSISTANT, t.segments.first().speaker)
    }

    @Test
    fun suspectedSpamFixturesUseKnownValues() {
        // Every field is modelled: encoding the decoded fixture gives it back.
        for ((name, s) in listOf(
            "call_inbound_spam_ringing.json" to CallView.serializer(),
            "call_inbound_spam_sent.json" to CallView.serializer(),
            "call_inbound_spam_assistant.json" to CallView.serializer(),
            "history_response_spam.json" to HistoryResponse.serializer(),
        )) {
            @Suppress("UNCHECKED_CAST")
            val k = s as KSerializer<Any>
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(k, LinkJson.decodeFromJsonElement(k, fixture)))
        }
        // Labelled while it rings: this phone still rings.
        val ringing = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_spam_ringing.json"))
        assertEquals(true, ringing.suspectedSpam)
        assertEquals(CallState.RINGING, ringing.stateValue)
        assertEquals(DeviceCallState.RINGING, ringing.deviceValue)
        // Link sent it to the assistant: the first view without a ring already has the label.
        val sent = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_spam_sent.json"))
        assertEquals(true, sent.suspectedSpam)
        assertEquals(CallState.RINGING, sent.stateValue)
        assertEquals(DeviceCallState.ASSISTANT, sent.deviceValue)
        assertTrue(CallRules.stopsRinging(sent))
        assertEquals(CallRules.ASSISTANT_ANSWERED, CallRules.endOf(sent))
        val answered = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_spam_assistant.json"))
        assertEquals(true, answered.suspectedSpam)
        assertEquals(CallState.ASSISTANT, answered.stateValue)
        // An older server's views and history entries carry no label: null, never false.
        assertNull(LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_ringing.json")).suspectedSpam)
        assertTrue(LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json")).entries.all { it.suspectedSpam == null })
        // Unlabelled views encode without the field.
        assertFalse("suspected_spam" in LinkJson.encodeToString(CallView.serializer(), sent.copy(suspectedSpam = null)))

        // History: the assistant answered one labelled call; the other was missed and labelled afterwards.
        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response_spam.json"))
        assertEquals(listOf(true, true), history.entries.map { it.suspectedSpam })
        assertEquals(listOf(HistoryOutcome.ASSISTANT, HistoryOutcome.MISSED), history.entries.map { it.outcomeValue })

        // The assistant answers a labelled call: the push says so; the same delivery id as the plain one.
        val stringMap = MapSerializer(String.serializer(), String.serializer())
        val data = Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_assistant_answered_spam.json"))
        val spam = PushMessage.parse(data)!!
        assertEquals(PushMessage.Kind.ASSISTANT_ANSWERED, spam.kind)
        assertEquals(sent.callId, spam.callId)
        assertTrue(spam.suspectedSpam)
        assertEquals("${spam.callId}|assistant.answered", spam.dedupeKey)
        assertEquals(PushAction.IGNORE, PushPolicy.decide(spam, firstTime = true, callKnown = false, nowMs = 0))
        assertFalse(PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_assistant_answered.json")))!!.suspectedSpam)
        // contract.ParseFCMData: only "1", and only on assistant.answered.
        assertNull(PushMessage.parse(data + ("suspected_spam" to "0")))
        assertNull(PushMessage.parse(data + ("suspected_spam" to "true")))
        val incoming = Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_incoming.json"))
        assertNull(PushMessage.parse(incoming + ("suspected_spam" to "1")))
        assertNotNull(PushMessage.parse(incoming))
        // Every other kind too, also those without a call (SMS, line, Gateway, server), as the Go contract does.
        for (name in listOf(
            "push_fcm_assistant_message.json", "push_fcm_ended_assistant.json", "push_fcm_gateway_changed.json",
            "push_fcm_line_status.json", "push_fcm_server_changed.json", "push_fcm_sms_received.json",
        )) {
            val other = Json.decodeFromString(stringMap, RepoFiles.fixture(name))
            assertNotNull(name, PushMessage.parse(other))
            assertNull(name, PushMessage.parse(other + ("suspected_spam" to "1")))
            assertNull(name, PushMessage.parse(other + ("suspected_spam" to "0")))
        }
        // The iPhone's APNs words are the ones Android shows.
        val apns = LinkJson.parseToJsonElement(RepoFiles.fixture("push_apns_assistant_answered_spam.json")).jsonObject
        val alert = apns.getValue("aps").jsonObject.getValue("alert").jsonObject
        assertEquals(
            alert.getValue("title").jsonPrimitive.content to alert.getValue("body").jsonPrimitive.content,
            ReceptionistRules.SPAM_ANSWERING_TITLE to ReceptionistRules.SPAM_ANSWERING_BODY,
        )

        // The setting: a PATCH with only spam_to_assistant, as Settings sends it.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("settings_patch_spam_request.json")),
            LinkJson.encodeToJsonElement(SettingsPatchRequest.serializer(), SettingsPatchRequest(4, receptionist = ReceptionistPatch(spamToAssistant = false))),
        )
        // A server older than the setting sends none: null, and the app never sends it.
        val beforeSpam = LinkJson.parseToJsonElement(RepoFiles.fixture("settings_response.json")).jsonObject.let { o ->
            JsonObject(o + ("receptionist" to JsonObject(o.getValue("receptionist").jsonObject.filterKeys { it != "spam_to_assistant" })))
        }
        assertNull(LinkJson.decodeFromJsonElement(SettingsResponse.serializer(), beforeSpam).receptionist!!.spamToAssistant)
    }

    @Test
    fun assistantHandOffFixturesUseKnownValues() {
        // Every field is modelled: encoding the decoded fixture gives it back.
        for ((name, s) in listOf(
            "assistant_response.json" to AssistantResponse.serializer(),
            "pickup_response.json" to AnswerResponse.serializer(),
            "transcribe_response.json" to TranscribeResponse.serializer(),
            "live_transcript_response.json" to LiveTranscript.serializer(),
            "live_transcript_event.json" to LiveTranscriptEvent.serializer(),
            "call_inbound_ringing.json" to CallView.serializer(),
            "answer_response.json" to AnswerResponse.serializer(),
        )) {
            @Suppress("UNCHECKED_CAST")
            val k = s as KSerializer<Any>
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(k, LinkJson.decodeFromJsonElement(k, fixture)))
        }

        // Sent to the assistant: no phone rings, the call still rings while the assistant connects.
        val sent = LinkJson.decodeFromString(AssistantResponse.serializer(), RepoFiles.fixture("assistant_response.json")).call
        assertEquals(CallState.RINGING, sent.stateValue)
        assertEquals(DeviceCallState.ASSISTANT, sent.deviceValue)
        assertNull(sent.assistant)
        assertEquals(true, sent.transcribe)
        // The first name goes in the request only, and never into a log; no name sends {}.
        assertEquals("Jan", LinkJson.decodeFromString(AssistantRequest.serializer(), RepoFiles.fixture("assistant_request.json")).firstName)
        assertEquals("{}", LinkJson.encodeToString(AssistantRequest.serializer(), AssistantRequest()))
        assertFalse("Jan" in AssistantRequest("Jan").toString())
        assertEquals("assistant_unavailable", LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_assistant_unavailable.json")).error.code)

        // Picked up: this phone owns the call and joins as after an answer; the assistant's part stays.
        val pickup = LinkJson.decodeFromString(AnswerResponse.serializer(), RepoFiles.fixture("pickup_response.json"))
        assertEquals(CallState.ANSWERING, pickup.call.stateValue)
        assertEquals(DeviceCallState.ANSWERED, pickup.call.deviceValue)
        assertNotNull(pickup.call.assistant)
        assertTrue(pickup.join!!.extension.matches(Regex("^attach[0-9a-f]{32}$")))

        // The live transcript: dense indexes, the event grows the open segment and adds the next.
        val live = LinkJson.decodeFromString(LiveTranscript.serializer(), RepoFiles.fixture("live_transcript_response.json"))
        assertEquals(live.segments.indices.toList(), live.segments.map { it.index })
        assertTrue(live.segments.all { it.speaker == TranscriptSpeaker.REMOTE || it.speaker == TranscriptSpeaker.ASSISTANT })
        val event = LinkJson.decodeFromString(LiveTranscriptEvent.serializer(), RepoFiles.fixture("live_transcript_event.json"))
        assertEquals(live.callId, event.callId)
        val open = live.segments.last()
        assertFalse(open.final)
        val grown = event.segments.first { it.index == open.index }
        assertTrue(grown.text.startsWith(open.text))
        assertTrue(grown.final)
        assertEquals(open.index + 1, event.segments.last().index)
        assertFalse("offerte" in grown.toString())
        // Its event decodes from the stream.
        val decoded = decodeLinkEvent(SseEvent("9", "live_transcript", RepoFiles.fixture("live_transcript_event.json")))
        assertEquals(LinkEvent.LiveTranscript(event), decoded)

        // Transcribe per call: what the app sends, the answer, and the 409 of a recorded call.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("transcribe_request.json")),
            LinkJson.encodeToJsonElement(TranscribeRequest.serializer(), TranscribeRequest(enabled = false)),
        )
        val transcribed = LinkJson.decodeFromString(TranscribeResponse.serializer(), RepoFiles.fixture("transcribe_response.json")).call
        assertEquals(Direction.OUTBOUND, transcribed.directionValue)
        assertEquals(false, transcribed.transcribe)
        assertEquals("transcribe_locked", LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_transcribe_locked.json")).error.code)
        // Every call view carries it; a server older than that sends none.
        assertEquals(false, LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_assistant.json")).transcribe)
        val older = LinkJson.parseToJsonElement(RepoFiles.fixture("call_inbound_ringing.json")).jsonObject.filterKeys { it != "transcribe" }
        assertNull(LinkJson.decodeFromJsonElement(CallView.serializer(), JsonObject(older)).transcribe)
    }

    @Test
    fun transcriptFixturesUseKnownValues() {
        // Every field is modelled: encoding the decoded transcript gives the fixture back.
        for (name in listOf("transcript_response_ready.json", "transcript_response_pending.json")) {
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            val t = LinkJson.decodeFromJsonElement(TranscriptResponse.serializer(), fixture)
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(TranscriptResponse.serializer(), t))
            assertTrue(name, t.state in listOf(TranscriptState.PENDING, TranscriptState.READY, TranscriptState.FAILED))
            assertTrue(name, t.callId.matches(Regex("^[0-9a-f-]{36}$")))
        }
        val ready = LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_ready.json"))
        assertEquals(TranscriptState.READY, ready.state)
        assertEquals("nl", ready.language)
        assertTrue(ready.summary!!.isNotBlank())
        assertTrue(ready.segments.isNotEmpty())
        assertEquals(ready.segments.sortedBy { it.startMs }, ready.segments)
        ready.segments.forEach {
            assertTrue(it.speaker in listOf(TranscriptSpeaker.OWNER, TranscriptSpeaker.REMOTE, TranscriptSpeaker.ASSISTANT))
            assertTrue(it.endMs >= it.startMs)
            assertTrue(it.text.isNotBlank())
        }
        assertEquals(setOf(TranscriptSpeaker.OWNER, TranscriptSpeaker.REMOTE), ready.segments.map { it.speaker }.toSet())
        // The toString of every transcript type leaves the text out.
        assertTrue(ready.segments.none { it.text in ready.toString() || it.text in it.toString() })
        assertFalse(ready.summary!! in ready.toString())

        val pending = LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_pending.json"))
        assertEquals(TranscriptState.PENDING, pending.state)
        assertNull(pending.language)
        assertNull(pending.summary)
        assertTrue(pending.segments.isEmpty())

        val event = LinkJson.decodeFromString(TranscriptEvent.serializer(), RepoFiles.fixture("transcript_event.json"))
        assertEquals(TranscriptEvent(ready.callId, TranscriptState.READY), event)
        // The stream hands it on as its own event.
        assertEquals(
            LinkEvent.Transcript(event),
            decodeLinkEvent(SseEvent(null, "transcript", RepoFiles.fixture("transcript_event.json"))),
        )

        val notFound = LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_transcript_not_found.json"))
        assertEquals("not_found", notFound.error.code)

        // The history marks the call that has one; the others have none.
        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json"))
        val marked = history.entries.filter { it.transcript != null }
        assertEquals(listOf(ready.callId), marked.map { it.callId })
        assertEquals(TranscriptState.READY, marked.single().transcript)
        // A server older than transcripts sends no field: no mark.
        val older = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json").replace(",\n      \"transcript\": \"ready\"", ""))
        assertTrue(older.entries.all { it.transcript == null })
    }

    @Test
    fun transcriptCorrectionFixturesUseKnownValues() {
        val ready = LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_ready.json"))
        // A Link that sends no `editable` (or false): read only, no summary being made.
        assertNull(ready.editable)
        assertFalse(ready.canEdit)
        assertFalse(ready.updatingSummary)
        assertFalse(ready.copy(editable = false).canEdit)

        // Every field is modelled: the answer after a correction encodes back to the fixture.
        val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture("transcript_response_editing.json"))
        val edited = LinkJson.decodeFromJsonElement(TranscriptResponse.serializer(), fixture)
        assertEquals(fixture, LinkJson.encodeToJsonElement(TranscriptResponse.serializer(), edited))
        assertEquals(TranscriptState.READY, edited.state)
        assertTrue(edited.canEdit)
        assertTrue(edited.updatingSummary)
        assertNull(edited.summary)
        assertFalse(edited.toString().contains("Linden"))

        // The request the app builds equals the fixture: the first segment, as shown, corrected.
        val patch = LinkJson.decodeFromString(TranscriptPatchRequest.serializer(), RepoFiles.fixture("transcript_patch_request.json"))
        val index = patch.index!!
        assertEquals(ready.segments[index].text, patch.expected)
        assertEquals(edited.segments[index].text, patch.text)
        assertEquals(ready.segments.drop(index + 1), edited.segments.drop(index + 1))
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("transcript_patch_request.json")),
            LinkJson.encodeToJsonElement(TranscriptPatchRequest.serializer(), TranscriptPatchRequest.correct(index, patch.expected!!, patch.text!!, patch.remember)),
        )
        // The spelling is a term the vocabulary takes, and what the editor suggests is part of it.
        assertEquals(VocabularyRules.Check.Ok(patch.remember!!), VocabularyRules.checkSpelling(patch.remember!!))
        assertTrue(patch.remember!!.endsWith(VocabularyRules.suggestSpelling(patch.expected!!, patch.text!!)!!))
        assertFalse(patch.toString().contains("Linden"))
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("transcript_regenerate_request.json")),
            LinkJson.encodeToJsonElement(TranscriptPatchRequest.serializer(), TranscriptPatchRequest.regenerate()),
        )

        // The vocabulary: the request is the list at the version read; the answer the next version.
        val request = LinkJson.decodeFromString(Vocabulary.serializer(), RepoFiles.fixture("vocabulary_request.json"))
        val response = LinkJson.decodeFromString(Vocabulary.serializer(), RepoFiles.fixture("vocabulary_response.json"))
        assertEquals(request.version + 1, response.version)
        assertEquals(request.terms, response.terms)
        assertEquals(listOf(patch.remember), response.terms)
        assertEquals(VocabularyRules.Change.Ok(response.terms), VocabularyRules.add(emptyList(), patch.remember!!))
        assertFalse(response.toString().contains("Linden"))
    }

    @Test
    fun phonesFixturesUseKnownValues() {
        // Every field is modelled: encoding the decoded answers gives the fixtures back.
        for ((name, s) in listOf("devices_response.json" to DevicesResponse.serializer(), "device_update_response.json" to PhoneView.serializer())) {
            @Suppress("UNCHECKED_CAST")
            val k = s as KSerializer<Any>
            val fixture = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
            assertEquals(name, fixture, LinkJson.encodeToJsonElement(k, LinkJson.decodeFromJsonElement(k, fixture)))
        }
        val list = LinkJson.decodeFromString(DevicesResponse.serializer(), RepoFiles.fixture("devices_response.json")).devices
        assertEquals(3, list.size)
        assertEquals(1, list.count { it.thisDevice })
        assertTrue(list.all { it.platform in setOf("android", "ios") })
        // A disabled phone can't ring, and may never have been seen.
        val old = list.single { !it.enabled }
        assertEquals("Old Pixel", old.name)
        assertEquals(false, old.pushReady)
        assertNull(old.lastSeenAt)
        val me = list.single { it.thisDevice }
        assertEquals("3f6c1d2e-8a4b-4c5d-9e6f-7a8b9c0d1e2f", me.deviceId)
        assertTrue(me.enabled)

        val updated = LinkJson.decodeFromString(PhoneView.serializer(), RepoFiles.fixture("device_update_response.json"))
        assertEquals(old.deviceId, updated.deviceId)
        assertEquals(false, updated.enabled)
        // Disabling sends only enabled; a rename only the name.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("device_update_request.json")),
            LinkJson.encodeToJsonElement(UpdateDeviceRequest.serializer(), UpdateDeviceRequest(enabled = false)),
        )
        assertEquals("""{"name":"Work phone"}""", LinkJson.encodeToString(UpdateDeviceRequest.serializer(), UpdateDeviceRequest(name = "Work phone")))

        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("enrollment_code_request.json")),
            LinkJson.encodeToJsonElement(AppEnrollmentCodeRequest.serializer(), AppEnrollmentCodeRequest("Work iPhone")),
        )
        val code = LinkJson.decodeFromString(EnrollmentCodeResponse.serializer(), RepoFiles.fixture("enrollment_code_response.json"))
        assertEquals("2033-05-18T03:43:16Z", code.expiresAt)
        // The code's own link is one the enroll screen reads, and the code never prints.
        assertTrue(EnrollLink.parse(code.enrollUri) is EnrollParse.Ok)
        assertEquals("H3RW8KXQPM4T", EnrollLink.normalizeCode(code.code))
        assertTrue(!code.toString().contains("H3RW"))

        val self = LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_device_self.json"))
        assertEquals("device_self", self.error.code)
        val home = LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_home_lan_only.json"))
        assertEquals("home_lan_only", home.error.code)
    }

    @Test
    fun serverAddressesComeWithThisDevice() {
        // The server's home network and Tailscale addresses (contract 3.1): in GET /v1/devices/self and the enrollment answer.
        val expected = listOf(
            "https://10.42.0.66:8443",
            "https://100.101.102.103:8443",
            "https://demo-pbx.tail1234.ts.net:8443",
        )
        val self = LinkJson.decodeFromString(DeviceView.serializer(), RepoFiles.fixture("device_self_response.json"))
        assertEquals(expected, self.serverAddresses)
        val enroll = LinkJson.decodeFromString(EnrollResponse.serializer(), RepoFiles.fixture("enroll_response.json"))
        assertEquals(expected, enroll.device.serverAddresses)
        // Device lists and an older server leave it out: no addresses.
        assertEquals(emptyList<String>(), LinkJson.decodeFromString(DeviceView.serializer(), RepoFiles.fixture("device_view.json")).serverAddresses)
        // Each one is an address the app may use, the app's form having a trailing slash.
        for (a in expected) assertEquals("$a/", EnrollLink.normalizeApi(a))
    }

    @Test
    fun typedValuesAreKnown() {
        val ringing = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_ringing.json"))
        assertEquals(Direction.INBOUND, ringing.directionValue)
        assertEquals(CallState.RINGING, ringing.stateValue)
        assertEquals(DeviceCallState.RINGING, ringing.deviceValue)
        assertEquals(Presentation.ALLOWED, ringing.remote.presentationValue)

        val elsewhere = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_answered_elsewhere.json"))
        assertEquals(DeviceCallState.ANSWERED_ELSEWHERE, elsewhere.deviceValue)

        val cancelled = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_caller_cancelled.json"))
        assertEquals(EndReason.CALLER_CANCELLED, cancelled.endReasonValue)

        val history = LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response.json"))
        assertTrue(history.entries.isNotEmpty())
        history.entries.forEach {
            assertTrue(it.callId, it.outcomeValue != HistoryOutcome.UNKNOWN)
            assertTrue(it.callId, it.directionValue != Direction.UNKNOWN)
            it.endReasonValue?.let { r -> assertTrue(it.callId, r != EndReason.UNKNOWN) }
            it.deviceValue?.let { d -> assertTrue(it.callId, d != DeviceCallState.UNKNOWN) }
        }

        val answer = LinkJson.decodeFromString(AnswerResponse.serializer(), RepoFiles.fixture("answer_response.json"))
        assertTrue(answer.join!!.extension.matches(Regex("^attach[0-9a-f]{32}$")))

        val err = LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_rate_limited.json"))
        assertEquals(42, err.error.retryAfterS)

        // Push keys (contract section 5.1): from enrollment, and from the one-time rotate of older installs.
        val enroll = LinkJson.decodeFromString(EnrollResponse.serializer(), RepoFiles.fixture("enroll_response.json"))
        assertTrue(CallerCrypto.validKey(enroll.credentials.pushKey))
        // Whether the server holds a key: a phone whose key it doesn't hold asks for a new one.
        assertEquals(true, LinkJson.decodeFromString(DeviceView.serializer(), RepoFiles.fixture("device_view.json")).pushKeySet)
        assertEquals(true, enroll.device.pushKeySet)
        val rotated = LinkJson.decodeFromString(RotateResponse.serializer(), RepoFiles.fixture("rotate_push_key_response.json"))
        assertTrue(CallerCrypto.validKey(rotated.credentials.pushKey))
        assertNull(rotated.credentials.apiToken)
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("rotate_push_key_request.json")),
            LinkJson.encodeToJsonElement(RotateRequest.serializer(), RotateRequest(apiToken = false, sipPassword = false, pushKey = true)),
        )
        // The ordinary rotate request doesn't mention push_key at all.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("rotate_request.json")),
            LinkJson.encodeToJsonElement(RotateRequest.serializer(), LinkJson.decodeFromString(RotateRequest.serializer(), RepoFiles.fixture("rotate_request.json"))),
        )
        // Favourites (contract 4.8): the list in order with its version, the 409 code, the event's version.
        val favourites = LinkJson.decodeFromString(FavouritesResponse.serializer(), RepoFiles.fixture("favourites_response.json"))
        assertEquals(listOf("+31612345678", "+31201234567", "+31687654321"), favourites.favourites.map { it.number })
        assertEquals(7L, favourites.version)
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("favourites_put_request.json")),
            LinkJson.encodeToJsonElement(
                FavouritesPutRequest.serializer(),
                FavouritesPutRequest(listOf("+31201234567", "+31612345678", "+31687654321").map(::Favourite), 7),
            ),
        )
        val changed = LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_favourites_changed.json"))
        assertEquals("favourites_changed", changed.error.code)
        assertEquals(8L, LinkJson.decodeFromString(FavouritesEvent.serializer(), RepoFiles.fixture("favourites_event.json")).version)

        // app_version goes with every push registration (contract section 1.4).
        val reg = LinkJson.decodeFromString(PushRegistration.serializer(), RepoFiles.fixture("push_registration_fcm.json"))
        assertEquals("0.2.0 (5)", reg.appVersion)
    }

    @Test
    fun deletesMatchTheFixtures() {
        // Swipe to delete (contract 4.6, 4.7): what the app sends, and the event it reads.
        val callIds = listOf("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d")
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("history_delete_request.json")),
            LinkJson.encodeToJsonElement(HistoryDeleteRequest.serializer(), HistoryDeleteRequest(callIds)),
        )
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("sms_delete_ids_request.json")),
            LinkJson.encodeToJsonElement(SmsDeleteRequest.serializer(), SmsDeleteRequest(messageIds = listOf("c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f"))),
        )
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("sms_delete_peer_request.json")),
            LinkJson.encodeToJsonElement(SmsDeleteRequest.serializer(), SmsDeleteRequest(peer = "+31612345678")),
        )
        val deleted = LinkJson.decodeFromString(DeletedEvent.serializer(), RepoFiles.fixture("deleted_event.json"))
        assertEquals("history", deleted.kind)
        assertEquals(callIds, deleted.ids)
    }

    @Test
    fun fcmPushesParse() {
        val stringMap = MapSerializer(String.serializer(), String.serializer())
        val incoming = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_incoming.json")))!!
        assertEquals(PushMessage.Kind.INCOMING, incoming.kind)
        assertEquals(1796936705L, incoming.expiresAtS)
        val ended = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_ended.json")))!!
        assertEquals(PushMessage.Kind.ENDED, ended.kind)
        assertEquals(EndReason.CALLER_CANCELLED, ended.reason)
        val smsPush = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_sms_received.json")))!!
        assertEquals(PushMessage.Kind.SMS_RECEIVED, smsPush.kind)
        assertEquals("c3d4e5f6-a7b8-4c9d-9e0f-1a2b3c4d5e6f", smsPush.messageId)

        // The caller decrypts with the enroll response's push key (the same device in the fixtures).
        val key = LinkJson.decodeFromString(EnrollResponse.serializer(), RepoFiles.fixture("enroll_response.json")).credentials.pushKey!!
        assertEquals("+31612345678", CallerCrypto.decrypt(key, incoming.callId, incoming.caller!!))

        val line = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_line_status.json")))!!
        assertEquals(PushMessage.Kind.LINE_STATUS, line.kind)
        assertEquals("trunk_unregistered", line.issue)
        assertEquals("down", line.status)
        assertEquals(1796936645123L, line.sentAtMs)
        assertEquals(1796940245L, line.expiresAtS)
        val (title, body) = LineAlerts.text(line.issue!!, line.status!!)!!
        assertEquals("Calls can't reach you", title)
        assertEquals("The Gateway isn't connected to Link for calls. Calls to your mobile number won't ring your phones.", body)

        val gateway = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_gateway_changed.json")))!!
        assertEquals(PushMessage.Kind.GATEWAY_CHANGED, gateway.kind)
        assertEquals(GatewayAlerts.PAIRED, gateway.change)
        assertEquals(1796936645123L, gateway.sentAtMs)
        assertEquals(1796940245L, gateway.expiresAtS)
        assertEquals("paired|1796936645123|gateway.changed", gateway.dedupeKey)
        // Android shows the words the iPhone gets in its APNs alert for the same push.
        val apns = LinkJson.parseToJsonElement(RepoFiles.fixture("push_apns_gateway_changed.json")).jsonObject
        val alert = apns.getValue("aps").jsonObject.getValue("alert").jsonObject
        assertEquals(gateway.change, apns.getValue("change").jsonPrimitive.content)
        assertEquals(
            alert.getValue("title").jsonPrimitive.content to alert.getValue("body").jsonPrimitive.content,
            GatewayAlerts.text(gateway.change!!),
        )
        val server = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_server_changed.json")))!!
        assertEquals(PushMessage.Kind.SERVER_CHANGED, server.kind)
        assertEquals(ServerAlerts.QUIET_HOURS_ON, server.serverChange)
        assertNull(server.change)
        assertEquals(1796936645123L, server.sentAtMs)
        assertEquals(1796940245L, server.expiresAtS)
        assertEquals("quiet_hours_on|1796936645123|server.changed", server.dedupeKey)
        // Android shows the words the iPhone gets in its APNs alert for the same push.
        val serverApns = LinkJson.parseToJsonElement(RepoFiles.fixture("push_apns_server_changed.json")).jsonObject
        val serverAlert = serverApns.getValue("aps").jsonObject.getValue("alert").jsonObject
        assertEquals(server.serverChange, serverApns.getValue("server_change").jsonPrimitive.content)
        assertEquals(
            serverAlert.getValue("title").jsonPrimitive.content to serverAlert.getValue("body").jsonPrimitive.content,
            ServerAlerts.text(server.serverChange!!),
        )
        // A phone notice: the same words as the iPhone's APNs alert.
        val removed = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_server_changed_phone_removed.json")))!!
        assertEquals(PushMessage.Kind.SERVER_CHANGED, removed.kind)
        assertEquals(ServerAlerts.PHONE_REMOVED, removed.serverChange)
        assertTrue(ServerAlerts.aboutPhones(removed.serverChange!!))
        val removedApns = LinkJson.parseToJsonElement(RepoFiles.fixture("push_apns_server_changed_phone_removed.json")).jsonObject
        val removedAlert = removedApns.getValue("aps").jsonObject.getValue("alert").jsonObject
        assertEquals(removed.serverChange, removedApns.getValue("server_change").jsonPrimitive.content)
        assertEquals(
            removedAlert.getValue("title").jsonPrimitive.content to removedAlert.getValue("body").jsonPrimitive.content,
            ServerAlerts.text(removed.serverChange!!),
        )
        // A screened ring: its own dedupe key, so the second ring of a call isn't taken for a repeat.
        val screened = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_incoming_screened.json")))!!
        assertEquals(PushMessage.Kind.INCOMING, screened.kind)
        assertTrue(screened.screened)
        assertFalse(incoming.screened)
        assertEquals("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70|screened|call.incoming", screened.dedupeKey)
        assertTrue(screened.dedupeKey != PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_incoming.json")))!!.dedupeKey)
        // It carries the encrypted number only: never a name or a reason.
        assertEquals(setOf("v", "kind", "call_id", "caller", "screened", "expires_at", "sent_at_ms"), Json.parseToJsonElement(RepoFiles.fixture("push_fcm_incoming_screened.json")).jsonObject.keys)
        assertEquals(PushAction.RING, PushPolicy.decide(screened, firstTime = true, callKnown = false, nowMs = screened.sentAtMs))
        val apnsScreened = LinkJson.parseToJsonElement(RepoFiles.fixture("push_apns_incoming_screened.json")).jsonObject
        assertEquals(true, apnsScreened.getValue("screened").jsonPrimitive.content.toBoolean())

        // The assistant answered: ringing stops, quietly.
        val toAssistant = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_ended_assistant.json")))!!
        assertEquals(PushMessage.Kind.ENDED, toAssistant.kind)
        assertEquals(EndReason.ASSISTANT, toAssistant.reason)
        assertEquals(PushAction.STOP_RINGING, PushPolicy.decide(toAssistant, firstTime = true, callKnown = true, nowMs = 0))
        assertFalse(CallRules.endOfPush(toAssistant.reason).missed)
        assertFalse(toAssistant.screened)

        // Nobody took the screened ring: its own call.ended, apart from the first ring's.
        val ringOff = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_ended_screened.json")))!!
        assertEquals(PushMessage.Kind.ENDED, ringOff.kind)
        assertEquals(EndReason.ASSISTANT, ringOff.reason)
        assertTrue(ringOff.screened)
        assertEquals(screened.callId, ringOff.callId)
        assertEquals("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70|screened|call.ended", ringOff.dedupeKey)
        assertEquals(PushMessage.screenedKey(screened.callId, PushMessage.Kind.ENDED), ringOff.dedupeKey)
        assertTrue(ringOff.sentAtMs > screened.sentAtMs)
        assertEquals(PushAction.STOP_RINGING, PushPolicy.decide(ringOff, firstTime = true, callKnown = true, nowMs = 0))

        // A message: only the call id; the app shows the iPhone's APNs words.
        val took = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_assistant_message.json")))!!
        assertEquals(PushMessage.Kind.ASSISTANT_MESSAGE, took.kind)
        assertEquals("7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f", took.callId)
        assertEquals(1797022841L, took.expiresAtS)
        assertEquals("7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f|assistant.message", took.dedupeKey)
        assertEquals(PushAction.IGNORE, PushPolicy.decide(took, firstTime = true, callKnown = false, nowMs = 0))
        val tookApns = LinkJson.parseToJsonElement(RepoFiles.fixture("push_apns_assistant_message.json")).jsonObject
        val tookAlert = tookApns.getValue("aps").jsonObject.getValue("alert").jsonObject
        assertEquals(took.callId, tookApns.getValue("call_id").jsonPrimitive.content)
        assertEquals(
            tookAlert.getValue("title").jsonPrimitive.content to tookAlert.getValue("body").jsonPrimitive.content,
            ReceptionistRules.ALERT_TITLE to ReceptionistRules.ALERT_BODY,
        )

        // The assistant answers a call: only the call id, its own dedupe key, never a ring.
        val answered = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_assistant_answered.json")))!!
        assertEquals(PushMessage.Kind.ASSISTANT_ANSWERED, answered.kind)
        assertEquals("7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f", answered.callId)
        assertEquals(1796936605L, answered.expiresAtS)
        assertEquals(1796936305412L, answered.sentAtMs)
        assertEquals("7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f|assistant.answered", answered.dedupeKey)
        assertTrue(answered.dedupeKey != took.dedupeKey)
        assertEquals(PushAction.IGNORE, PushPolicy.decide(answered, firstTime = true, callKnown = false, nowMs = 0))
        assertEquals(setOf("v", "kind", "call_id", "expires_at", "sent_at_ms"), Json.parseToJsonElement(RepoFiles.fixture("push_fcm_assistant_answered.json")).jsonObject.keys)
        val answeredApns = LinkJson.parseToJsonElement(RepoFiles.fixture("push_apns_assistant_answered.json")).jsonObject
        assertEquals(answered.callId, answeredApns.getValue("call_id").jsonPrimitive.content)

        // FCM data values are strings: the fixture must stay that way.
        for (name in pushes) {
            val raw = Json.parseToJsonElement(RepoFiles.fixture(name)).jsonObject
            raw.values.forEach { assertTrue(name, it.toString().startsWith("\"")) }
        }
    }

    @Test
    fun ringsReadAndWriteLikeTheContract() {
        // Views: the ring of the call, none from a Link before rings.
        assertEquals(1, LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_ringing_ring.json")).ring)
        assertEquals(2, LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_screening_ring.json")).ring)
        assertNull(LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_ringing.json")).ring)
        assertEquals("invalid_call_state", LinkJson.decodeFromString(ErrorResponse.serializer(), RepoFiles.fixture("error_stale_ring.json")).error.code)

        // The requests: exactly the fixtures, and {} without a ring, as before rings.
        fun json(name: String) = LinkJson.parseToJsonElement(RepoFiles.fixture(name))
        assertEquals(json("answer_request.json"), LinkJson.encodeToJsonElement(RingRequest.serializer(), RingRequest(2)))
        assertEquals(json("decline_request.json"), LinkJson.encodeToJsonElement(RingRequest.serializer(), RingRequest(1)))
        assertEquals("{}", LinkJson.encodeToString(RingRequest.serializer(), RingRequest()))
        assertEquals(json("assistant_request_ring.json"), LinkJson.encodeToJsonElement(AssistantRequest.serializer(), AssistantRequest("Jan", 1)))
        assertEquals(json("assistant_request.json"), LinkJson.encodeToJsonElement(AssistantRequest.serializer(), AssistantRequest("Jan")))
        assertEquals("{}", LinkJson.encodeToString(AssistantRequest.serializer(), AssistantRequest()))
        assertFalse("Jan" in AssistantRequest("Jan", 1).toString())

        // The pushes: the ring each starts or ends; the same delivery ids as without a ring.
        val stringMap = MapSerializer(String.serializer(), String.serializer())
        fun parse(name: String) = PushMessage.parse(Json.decodeFromString(stringMap, RepoFiles.fixture(name)))!!
        val first = parse("push_fcm_incoming_ring.json")
        assertEquals(1, first.ring)
        assertFalse(first.screened)
        assertEquals(parse("push_fcm_incoming.json").dedupeKey, first.dedupeKey)
        val putThrough = parse("push_fcm_incoming_screened_ring.json")
        assertEquals(2, putThrough.ring)
        assertTrue(putThrough.screened)
        assertEquals(parse("push_fcm_incoming_screened.json").dedupeKey, putThrough.dedupeKey)
        assertEquals(1, parse("push_fcm_ended_ring.json").ring)
        assertEquals(EndReason.CALLER_CANCELLED, parse("push_fcm_ended_ring.json").reason)
        val toAssistant = parse("push_fcm_ended_assistant_ring.json")
        assertEquals(1, toAssistant.ring)
        assertEquals(EndReason.ASSISTANT, toAssistant.reason)
        assertFalse(toAssistant.screened)
        val putThroughOver = parse("push_fcm_ended_screened_ring.json")
        assertEquals(2, putThroughOver.ring)
        assertTrue(putThroughOver.screened)
        assertEquals(parse("push_fcm_ended_screened.json").dedupeKey, putThroughOver.dedupeKey)
        for (name in listOf("push_fcm_incoming.json", "push_fcm_incoming_screened.json", "push_fcm_ended.json", "push_fcm_ended_screened.json")) {
            assertNull(name, parse(name).ring)
        }

        // contract.ParseFCMData: a whole number from 1, written plainly, only on call.incoming and
        // call.ended, 1 never screened and a later ring always; anything else is no valid push.
        val incoming = Json.decodeFromString(stringMap, RepoFiles.fixture("push_fcm_incoming_ring.json"))
        for (bad in listOf("0", "-1", "02", "+1", "1.0", "one", "", " 1")) {
            assertNull(bad, PushMessage.parse(incoming + ("ring" to bad)))
        }
        assertNull(PushMessage.parse(incoming + ("ring" to "2")))
        assertNull(PushMessage.parse(incoming + ("screened" to "1")))
        assertEquals(3, PushMessage.parse(incoming + ("ring" to "3") + ("screened" to "1"))!!.ring)
        for (name in listOf("push_fcm_assistant_answered.json", "push_fcm_assistant_message.json", "push_fcm_sms_received.json", "push_fcm_line_status.json")) {
            val other = Json.decodeFromString(stringMap, RepoFiles.fixture(name))
            assertNotNull(name, PushMessage.parse(other))
            assertNull(name, PushMessage.parse(other + ("ring" to "1")))
        }
    }
}
