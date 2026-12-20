import Foundation
import XCTest
@testable import LinkKit

/// The app reads every response fixture the call service's tests produce, and writes
/// its requests exactly like the request fixtures.
final class WireTests: XCTestCase {
    func testEveryFixtureIsReadOrDeliberatelySkipped() throws {
        var read: [String: (Data) throws -> Void] = [
            "active_calls_response.json": { _ = try LinkJSON.decode(ActiveCallsResponse.self, from: $0) },
            "answer_response.json": { _ = try LinkJSON.decode(AnswerResponse.self, from: $0) },
            "assistant_request.json": { XCTAssertEqual(try LinkJSON.decode(AssistantRequest.self, from: $0), AssistantRequest(firstName: "Jan")) },
            "assistant_response.json": { json in
                // Sent to the assistant: no phone rings; still ringing while it connects.
                let v = try LinkJSON.decode(AssistantResponse.self, from: json).call
                XCTAssertEqual(v.stateValue, .ringing)
                XCTAssertEqual(v.deviceValue, .assistant)
                XCTAssertNil(v.assistant)
                XCTAssertEqual(v.transcribe, true)
            },
            "error_assistant_unavailable.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "assistant_unavailable") },
            "error_transcribe_locked.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "transcribe_locked") },
            "live_transcript_event.json": { json in
                let e = try LinkJSON.decode(LiveTranscriptEvent.self, from: json)
                XCTAssertEqual(e.segments.map(\.index), [1, 2])
                XCTAssertEqual(e.segments.map(\.final), [true, false])
            },
            "live_transcript_response.json": { json in
                let t = try LinkJSON.decode(LiveTranscript.self, from: json)
                XCTAssertEqual(t.segments.map(\.index), [0, 1])
                XCTAssertEqual(t.segments.map(\.speakerValue), [.assistant, .remote])
            },
            "pickup_response.json": { json in
                // Picked up: this phone owns the call and joins as after an answer.
                let r = try LinkJSON.decode(AnswerResponse.self, from: json)
                XCTAssertEqual(r.call.stateValue, .answering)
                XCTAssertEqual(r.call.deviceValue, .answered)
                XCTAssertNotNil(r.call.assistant)
                XCTAssertNotNil(r.join)
            },
            "push_apns_assistant_answered.json": {
                XCTAssertEqual(AlertPush.parse(json: $0), .assistantAnswered(callId: "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f"))
            },
            // Suspected spam (contract 4.19): the label on the call and in history, and its push.
            "push_apns_assistant_answered_spam.json": {
                XCTAssertEqual(AlertPush.parse(json: $0), .assistantAnswered(callId: "9e0f1a2b-3c4d-4e5f-8a6b-7c8d9e0f1a2b"))
            },
            "call_inbound_spam_ringing.json": { json in
                let v = try LinkJSON.decode(CallView.self, from: json)
                XCTAssertEqual(v.stateValue, .ringing)
                XCTAssertEqual(v.deviceValue, .ringing)
                XCTAssertTrue(v.suspectedSpam)
            },
            "call_inbound_spam_sent.json": { json in
                let v = try LinkJSON.decode(CallView.self, from: json)
                XCTAssertEqual(v.stateValue, .ringing)
                XCTAssertEqual(v.deviceValue, .assistant)
                XCTAssertTrue(v.suspectedSpam)
            },
            "call_inbound_spam_assistant.json": { json in
                let v = try LinkJSON.decode(CallView.self, from: json)
                XCTAssertEqual(v.stateValue, .assistant)
                XCTAssertTrue(v.suspectedSpam)
            },
            "history_response_spam.json": { json in
                let entries = try LinkJSON.decode(HistoryResponse.self, from: json).entries
                XCTAssertEqual(entries.map(\.outcomeValue), [.assistant, .missed])
                XCTAssertEqual(entries.map(\.suspectedSpam), [true, true])
            },
            "settings_patch_spam_request.json": {
                XCTAssertEqual(try LinkJSON.decode(SettingsPatchRequest.self, from: $0).receptionist, ReceptionistPatch(spamToAssistant: false))
            },
            "transcribe_request.json": { XCTAssertEqual(try LinkJSON.decode(TranscribeRequest.self, from: $0), TranscribeRequest(enabled: false)) },
            "transcribe_response.json": { json in
                let v = try LinkJSON.decode(TranscribeResponse.self, from: json).call
                XCTAssertEqual(v.directionValue, .outbound)
                XCTAssertEqual(v.transcribe, false)
            },
            "call_inbound_answered_elsewhere.json": { _ = try LinkJSON.decode(CallView.self, from: $0) },
            "call_inbound_assistant_unanswered.json": { json in
                let v = try LinkJSON.decode(CallView.self, from: json)
                XCTAssertEqual(v.stateValue, .ended)
                XCTAssertEqual(v.deviceValue, .cleared)
                XCTAssertEqual(v.endReasonValue, .assistantFailed)
                XCTAssertNil(v.assistant)
            },
            "history_response_assistant_unanswered.json": { json in
                let entries = try LinkJSON.decode(HistoryResponse.self, from: json).entries
                XCTAssertEqual(entries.map(\.outcomeValue), [.missed])
                XCTAssertEqual(entries.map(\.endReasonValue), [.assistantFailed])
                XCTAssertEqual(entries.map(\.deviceValue), [.cleared])
                XCTAssertEqual(entries.map(\.assistant), [nil])
                XCTAssertEqual(entries.map(\.transcriptValue), [nil])
            },
            "call_inbound_assistant.json": { json in
                let v = try LinkJSON.decode(CallView.self, from: json)
                XCTAssertEqual(v.stateValue, .assistant)
                XCTAssertEqual(v.deviceValue, .assistant)
                XCTAssertEqual(v.assistant, CallAssistant(answeredAt: "2026-12-10T20:58:25Z"))
                XCTAssertNil(v.ringExpiresAt)
            },
            "call_inbound_screening.json": { json in
                let v = try LinkJSON.decode(CallView.self, from: json)
                XCTAssertEqual(v.stateValue, .screening)
                XCTAssertEqual(v.deviceValue, .ringing)
                XCTAssertEqual(v.assistant?.screening?.callerName, "Jan de Vries")
                XCTAssertEqual(v.assistant?.screening?.reason, "Wil de offerte voor de verbouwing bespreken.")
                XCTAssertNotNil(v.ringExpiresAt)
            },
            "call_inbound_caller_cancelled.json": { _ = try LinkJSON.decode(CallView.self, from: $0) },
            "call_inbound_ringing.json": { _ = try LinkJSON.decode(CallView.self, from: $0) },
            "call_inbound_ringing_be.json": { _ = try LinkJSON.decode(CallView.self, from: $0) },
            // Rings (contract 4.2): what a server with rings sends, the requests that name a ring,
            // and the refusal of another ring.
            "call_inbound_ringing_ring.json": { json in
                let v = try LinkJSON.decode(CallView.self, from: json)
                XCTAssertEqual(v.stateValue, .ringing)
                XCTAssertEqual(v.ring, 1)
            },
            "call_inbound_screening_ring.json": { json in
                let v = try LinkJSON.decode(CallView.self, from: json)
                XCTAssertEqual(v.stateValue, .screening)
                XCTAssertEqual(v.ring, 2)
            },
            "error_stale_ring.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "invalid_call_state") },
            "push_apns_incoming_ring.json": { json in
                guard case .ok(let push) = VoIPPushParser.parse(json: json) else { return XCTFail("APNs push with a ring unusable") }
                XCTAssertFalse(push.screened)
                XCTAssertEqual(push.ring, 1)
                XCTAssertEqual(push.uuid, UUID(uuidString: push.callId))
            },
            "push_apns_incoming_screened_ring.json": { json in
                guard case .ok(let push) = VoIPPushParser.parse(json: json) else { return XCTFail("screened push with a ring unusable") }
                XCTAssertTrue(push.screened)
                XCTAssertEqual(push.ring, 2)
                XCTAssertEqual(push.uuid, ScreenedRing.uuid(UUID(uuidString: push.callId)!))
            },
            "answer_request.json": { XCTAssertEqual(try LinkJSON.decode(RingRequest.self, from: $0), RingRequest(ring: 2)) },
            "decline_request.json": { XCTAssertEqual(try LinkJSON.decode(RingRequest.self, from: $0), RingRequest(ring: 1)) },
            "assistant_request_ring.json": {
                XCTAssertEqual(try LinkJSON.decode(AssistantRequest.self, from: $0), AssistantRequest(firstName: "Jan", ring: 1))
            },
            "decline_response.json": { _ = try LinkJSON.decode(DeclineResponse.self, from: $0) },
            "deleted_event.json": { json in
                let event = try LinkJSON.decode(DeletedEvent.self, from: json)
                XCTAssertTrue(["history", "sms"].contains(event.kind))
                XCTAssertFalse(event.ids.isEmpty)
            },
            "device_update_request.json": { XCTAssertEqual(try LinkJSON.decode(DeviceUpdateRequest.self, from: $0), DeviceUpdateRequest(enabled: false)) },
            "device_update_response.json": { XCTAssertFalse(try LinkJSON.decode(PhoneView.self, from: $0).enabled) },
            "device_view.json": { XCTAssertEqual(try LinkJSON.decode(DeviceView.self, from: $0).serverAddresses, [], "a device list's view has none") },
            "device_self_response.json": { json in
                XCTAssertEqual(
                    try LinkJSON.decode(DeviceView.self, from: json).serverAddresses,
                    ["https://10.42.0.66:8443", "https://100.101.102.103:8443", "https://demo-pbx.tail1234.ts.net:8443"]
                )
            },
            "devices_response.json": { XCTAssertEqual(try LinkJSON.decode(DevicesResponse.self, from: $0).devices.count, 3) },
            "enroll_request.json": { _ = try LinkJSON.decode(EnrollRequest.self, from: $0) },
            "enroll_response.json": { XCTAssertEqual(try LinkJSON.decode(EnrollResponse.self, from: $0).device.serverAddresses.count, 3) },
            "enrollment_code_request.json": { _ = try LinkJSON.decode(EnrollmentCodeRequest.self, from: $0) },
            "enrollment_code_response.json": { _ = try LinkJSON.decode(EnrollmentCodeResponse.self, from: $0) },
            // Joining with a PIN on the home Wi-Fi (contract 3.2; PairingTests checks them too).
            "pairing_status.json": { XCTAssertEqual(try LinkJSON.decode(PairingStatus.self, from: $0).modeValue, .join) },
            "pairing_request.json": { XCTAssertEqual(try LinkJSON.decode(PairingRequest.self, from: $0).mode, "join") },
            "pairing_pin_request.json": { XCTAssertEqual(try LinkJSON.decode(PairingPinRequest.self, from: $0).currentPin, "654321") },
            "error_device_self.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "device_self") },
            "error_home_lan_only.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "home_lan_only") },
            "error_answered_elsewhere.json": { _ = try LinkJSON.decode(ErrorResponse.self, from: $0) },
            "error_favourites_changed.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "favourites_changed") },
            "favourites_event.json": { _ = try LinkJSON.decode(FavouritesEvent.self, from: $0) },
            "favourites_put_request.json": { _ = try LinkJSON.decode(FavouritesPutRequest.self, from: $0) },
            "favourites_response.json": { _ = try LinkJSON.decode(FavouritesResponse.self, from: $0) },
            "error_number_premium.json": { _ = try LinkJSON.decode(ErrorResponse.self, from: $0) },
            "error_rate_limited.json": { _ = try LinkJSON.decode(ErrorResponse.self, from: $0) },
            "error_transcript_not_found.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "not_found") },
            "error_settings_changed.json": { XCTAssertEqual(try LinkJSON.decode(ErrorResponse.self, from: $0).error.code, "settings_changed") },
            "health.json": { XCTAssertEqual(try LinkJSON.decode(HealthResponse.self, from: $0).statusValue, .ok) },
            // Call quality: Link answers but part of it is unwell; a connected call still waiting
            // for the Pixel's audio; the owner's quality report of a leg (its body, as sent).
            "health_degraded.json": { XCTAssertEqual(try LinkJSON.decode(HealthResponse.self, from: $0).statusValue, .degraded) },
            "call_audio_pending.json": { json in
                let v = try LinkJSON.decode(CallView.self, from: json)
                XCTAssertEqual(v.stateValue, .connected)
                XCTAssertEqual(v.deviceValue, .answered)
                XCTAssertTrue(v.audioPending)
                XCTAssertTrue(CallRules.audioPending(v))
            },
            "ring_report.json": { json in
                let sample = RingReport(ring: 1, source: "push", event: "received", receivedAtMs: 1796936645123, elapsedMs: 0)
                XCTAssertEqual(try LinkJSON.decode(RingReport.self, from: json), sample)
                try assertSameJSON(try LinkJSON.encode(sample), json, "ring report")
            },
            "call_quality.json": { json in
                XCTAssertEqual(try LinkJSON.decode(CallQualityReport.self, from: json), CallQualityReportTests.sample)
                try assertSameJSON(try LinkJSON.encode(CallQualityReportTests.sample), json, "quality report")
            },
            "hello_event.json": { _ = try LinkJSON.decode(HelloEvent.self, from: $0) },
            "history_delete_request.json": { XCTAssertFalse(try LinkJSON.decode(HistoryDeleteRequest.self, from: $0).callIds.isEmpty) },
            "history_response.json": { json in
                let entries = try LinkJSON.decode(HistoryResponse.self, from: json).entries
                XCTAssertEqual(entries.map(\.transcriptValue), [nil, .ready], "only the second call has a transcript")
                XCTAssertEqual(entries.map(\.assistant), [nil, nil])
            },
            "history_response_assistant.json": { json in
                let entries = try LinkJSON.decode(HistoryResponse.self, from: json).entries
                XCTAssertEqual(entries.map(\.outcomeValue), [.assistant, .answered])
                XCTAssertEqual(entries.map(\.endReasonValue), [.assistant, .completed])
                XCTAssertEqual(entries.map(\.deviceValue), [.assistant, .answered])
                XCTAssertEqual(entries.map { $0.assistant?.outcomeValue }, [.message, .putThrough])
                XCTAssertEqual(
                    entries[0].assistant?.message,
                    AssistantMessage(callerName: "Jan de Vries", reason: "Wil de offerte voor de verbouwing bespreken.", callbackNumber: "0612345678", urgent: true)
                )
                XCTAssertNil(entries[1].assistant?.message)
                XCTAssertEqual(entries.map(\.transcriptValue), [.ready, nil])
            },
            "place_call_request.json": { _ = try LinkJSON.decode(PlaceCallRequest.self, from: $0) },
            "place_call_response.json": { _ = try LinkJSON.decode(PlaceCallResponse.self, from: $0) },
            "place_call_response_be.json": { _ = try LinkJSON.decode(PlaceCallResponse.self, from: $0) },
            "push_apns_assistant_message.json": {
                XCTAssertEqual(AlertPush.parse(json: $0), .assistantMessage(callId: "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f"))
            },
            "push_apns_gateway_changed.json": { XCTAssertEqual(AlertPush.parse(json: $0), .gateway(change: .paired)) },
            "push_apns_incoming.json": { json in
                guard case .ok(let push) = VoIPPushParser.parse(json: json) else { return XCTFail("APNs push unusable") }
                XCTAssertFalse(push.screened)
            },
            "push_apns_incoming_screened.json": { json in
                guard case .ok(let push) = VoIPPushParser.parse(json: json) else { return XCTFail("screened push unusable") }
                XCTAssertTrue(push.screened)
                XCTAssertEqual(push.callId, "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70")
                XCTAssertNotNil(push.caller)
            },
            "push_apns_line_status.json": { XCTAssertNotNil(AlertPush.parse(json: $0)) },
            "push_apns_server_changed.json": { XCTAssertEqual(AlertPush.parse(json: $0), .server(change: .quietHoursOn)) },
            "push_apns_server_changed_phone_removed.json": { XCTAssertEqual(AlertPush.parse(json: $0), .server(change: .phoneRemoved)) },
            "push_apns_sms_received.json": { XCTAssertNotNil(AlertPush.parse(json: $0)) },
            "push_registration_apns.json": { _ = try LinkJSON.decode(PushRegistration.self, from: $0) },
            "rotate_push_key_request.json": { _ = try LinkJSON.decode(RotateRequest.self, from: $0) },
            "rotate_push_key_response.json": { _ = try LinkJSON.decode(RotateResponse.self, from: $0) },
            "rotate_request.json": { _ = try LinkJSON.decode(RotateRequest.self, from: $0) },
            "rotate_response.json": { _ = try LinkJSON.decode(RotateResponse.self, from: $0) },
            "settings_event.json": { XCTAssertEqual(try LinkJSON.decode(SettingsEvent.self, from: $0).version, 5) },
            "settings_patch_battery_care_request.json": { XCTAssertNotNil(try LinkJSON.decode(SettingsPatchRequest.self, from: $0).batteryCare) },
            "settings_patch_receptionist_request.json": {
                XCTAssertEqual(try LinkJSON.decode(SettingsPatchRequest.self, from: $0).receptionist, ReceptionistPatch(enabled: true, answerAfterS: 12))
            },
            "settings_patch_request.json": { _ = try LinkJSON.decode(SettingsPatchRequest.self, from: $0) },
            "settings_patch_transcripts_request.json": {
                XCTAssertEqual(try LinkJSON.decode(SettingsPatchRequest.self, from: $0).transcripts, TranscriptsPatch(enabled: true))
            },
            "settings_response.json": {
                XCTAssertEqual(
                    try LinkJSON.decode(SettingsResponse.self, from: $0).receptionist,
                    Receptionist(enabled: true, answerAfterS: 12, duringQuietHours: false, available: true, spamToAssistant: false)
                )
            },
            "settings_response_default.json": {
                XCTAssertEqual(try LinkJSON.decode(SettingsResponse.self, from: $0).receptionist, ReceptionistRules.defaultReceptionist)
            },
            "sms_delete_ids_request.json": { XCTAssertFalse(try LinkJSON.decode(SMSDeleteRequest.self, from: $0).messageIds?.isEmpty ?? true) },
            "sms_delete_peer_request.json": { XCTAssertNotNil(try LinkJSON.decode(SMSDeleteRequest.self, from: $0).peer) },
            "sms_inbound_response_be.json": { _ = try LinkJSON.decode(SMSMessageResponse.self, from: $0) },
            "sms_message_response.json": { _ = try LinkJSON.decode(SMSMessageResponse.self, from: $0) },
            "sms_message_response_be.json": { _ = try LinkJSON.decode(SMSMessageResponse.self, from: $0) },
            "sms_messages_response.json": { _ = try LinkJSON.decode(SMSMessagesResponse.self, from: $0) },
            "sms_check_request.json": { _ = try LinkJSON.decode(SMSCheckRequest.self, from: $0) },
            "sms_send_request.json": { _ = try LinkJSON.decode(SendSMSRequest.self, from: $0) },
            "sms_sync_response.json": { _ = try LinkJSON.decode(SMSSyncResponse.self, from: $0) },
            "status_response.json": { _ = try LinkJSON.decode(StatusResponse.self, from: $0) },
            "status_response_no_service.json": { _ = try LinkJSON.decode(StatusResponse.self, from: $0) },
            "status_response_no_gateway.json": { _ = try LinkJSON.decode(StatusResponse.self, from: $0) },
            "transcript_event.json": { XCTAssertEqual(try LinkJSON.decode(TranscriptEvent.self, from: $0).stateValue, .ready) },
            "transcript_response_assistant.json": { json in
                let t = try LinkJSON.decode(TranscriptResponse.self, from: json)
                XCTAssertEqual(t.stateValue, .ready)
                XCTAssertNil(t.summary, "the message stands in for a summary")
                XCTAssertEqual(Set(t.segments.map(\.speakerValue)), [.assistant, .remote])
            },
            "transcript_response_pending.json": { XCTAssertEqual(try LinkJSON.decode(TranscriptResponse.self, from: $0).stateValue, .pending) },
            "transcript_response_ready.json": { XCTAssertEqual(try LinkJSON.decode(TranscriptResponse.self, from: $0).stateValue, .ready) },
            "transcript_response_editing.json": { json in
                let t = try LinkJSON.decode(TranscriptResponse.self, from: json)
                XCTAssertTrue(t.canEdit)
                XCTAssertTrue(t.summaryUpdating)
            },
            "transcript_patch_request.json": { _ = try JSONSerialization.jsonObject(with: $0) },
            "transcript_regenerate_request.json": { _ = try JSONSerialization.jsonObject(with: $0) },
            "ai_status.json": { XCTAssertEqual(try LinkJSON.decode(AIStatus.self, from: $0).issueValues.count, 4) },
            "settings_response_ai.json": { XCTAssertEqual(try LinkJSON.decode(SettingsResponse.self, from: $0).ai?.knownRule, "ring") },
            "history_search_request.json": { XCTAssertEqual(try LinkJSON.decode(HistorySearchRequest.self, from: $0).query, "afspraak") },
            "vocabulary_response.json": { XCTAssertEqual(try LinkJSON.decode(Vocabulary.self, from: $0).version, 1) },
            "vocabulary_request.json": { XCTAssertEqual(try LinkJSON.decode(Vocabulary.self, from: $0).version, 0) },
            // Settings › Gateway › This Pixel reads GET /v1/gateway (contract 4.10): only a paired
            // Pixel on a Link with `management` has it; pairing itself stays Android's.
            "gateway_status_claimed.json": { XCTAssertNil(try LinkJSON.decode(GatewayStatus.self, from: $0).managed) },
            "gateway_status_invited.json": { XCTAssertNil(try LinkJSON.decode(GatewayStatus.self, from: $0).managed) },
            "gateway_status_legacy_trial.json": { json in
                let g = try LinkJSON.decode(GatewayStatus.self, from: json)
                XCTAssertEqual(g.stateValue, .legacyTrial)
                XCTAssertNil(g.managed, "the old trial's pairing has nothing to manage")
            },
            "gateway_status_offline.json": { json in
                let g = try LinkJSON.decode(GatewayStatus.self, from: json)
                XCTAssertEqual(g.stateValue, .paired)
                XCTAssertNil(g.pixel)
                XCTAssertNil(g.managed, "a Link from before This Pixel")
            },
            "gateway_status_paired.json": { json in
                let g = try LinkJSON.decode(GatewayStatus.self, from: json)
                XCTAssertEqual(g.pixel?.ageS, 4)
                XCTAssertEqual(g.appVersion, "0.9.4")
                XCTAssertNil(g.managed, "a Link from before This Pixel")
            },
            "gateway_status_managed.json": { json in
                let m = try XCTUnwrap(try LinkJSON.decode(GatewayStatus.self, from: json).managed)
                XCTAssertEqual(m.revision, "0123456789abcdef")
                XCTAssertEqual([m.silent, m.screen, m.media], [true, true, false])
                let r = try XCTUnwrap(m.report)
                XCTAssertEqual(r.revision, m.revision)
                XCTAssertEqual(PixelSetting.allCases.map(r.state), [.applied, .changed, .off])
                XCTAssertEqual(r.displayValue, .off)
                XCTAssertEqual(r.powerValue, .ok)
                XCTAssertEqual([r.screenOnS, r.wakes], [90, 3])
                XCTAssertEqual(r.tempDeciC, 264)
            },
            "gateway_management_request.json": { json in
                XCTAssertEqual(
                    try LinkJSON.decode(GatewayManagementRequest.self, from: json),
                    GatewayManagementRequest(management: PixelManagementPatch(revision: "0123456789abcdef", silent: true))
                )
            },
        ]
        // The admin API is for the server's CLI; FCM and in-app updates are Android's
        // (the iPhone app comes from TestFlight), and so are Gateway pairing and routing.
        let skipped: Set<String> = [
            // Remote control of the Link Gateway is Android's too.
            "error_gateway_busy.json", "error_gateway_logs_none.json", "gateway_command_answered.json",
            "gateway_command_expired.json", "gateway_command_request.json", "gateway_command_response.json",
            "gateway_logs_response.json", "gateway_timing_response.json",
            "admin_create_code_request.json", "admin_create_code_response.json", "admin_health.json",
            "admin_update_device_request.json", "app_android_response.json", "push_fcm_ended.json", "push_fcm_incoming.json",
            "push_fcm_line_status.json", "push_fcm_sms_received.json", "push_registration_fcm.json", "push_fcm_gateway_changed.json",
            "error_gateway_lan_only.json", "gateway_invitation_response.json", "gateway_switches_request.json",
            "gateway_confirmation_request.json", "error_gateway_not_claimed.json",
            "push_fcm_server_changed.json", "push_fcm_server_changed_phone_removed.json",
            "push_fcm_assistant_message.json", "push_fcm_ended_assistant.json", "push_fcm_ended_screened.json",
            "push_fcm_incoming_screened.json", "push_fcm_assistant_answered.json", "push_fcm_assistant_answered_spam.json",
            // The server's own pages and the assistant's voices: read by the redesign's Android step.
            "activity_response.json", "releases_response.json", "backups_response.json", "server_restart_request.json",
            "server_restart_response.json", "error_calls_active.json", "error_restart_too_soon.json",
            "assistant_voices_response.json",
            // Rings: Android's pushes.
            "push_fcm_incoming_ring.json", "push_fcm_incoming_screened_ring.json", "push_fcm_ended_ring.json",
            "push_fcm_ended_assistant_ring.json", "push_fcm_ended_screened_ring.json",
            // WhatsApp's FCM push and registration: Android's.
            "push_fcm_whatsapp_received.json", "push_registration_fcm_whatsapp.json",
        ]
        // WhatsApp (contract 4.20): each fixture round-trips through its wire type (WhatsAppTests).
        read.merge(WhatsAppTests.fixtureReads) { here, _ in here }
        for name in try Repo.fixtureNames() {
            if skipped.contains(name) { continue }
            guard let decode = read[name] else {
                XCTFail("new fixture \(name): read it here (or skip it on purpose)")
                continue
            }
            XCTAssertNoThrow(try decode(try Repo.fixture(name)), name)
        }
    }

    func testRequestsMatchTheFixtures() throws {
        let enroll = EnrollRequest(
            code: "7KQ4-MZ2X-9TPH", deviceName: "iPhone Duo", appVersion: "0.1.0 (1)",
            push: .voip(token: "7c1d2e3f4a5b6c7d8e9f0a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1d", environment: .production)
        )
        try assertSameJSON(try LinkJSON.encode(enroll), try Repo.fixture("enroll_request.json"), "enroll")
        try assertSameJSON(try LinkJSON.encode(PlaceCallRequest(to: "06 1234 5678")), try Repo.fixture("place_call_request.json"), "place call")
        try assertSameJSON(try LinkJSON.encode(RotateRequest(apiToken: false, sipPassword: true)), try Repo.fixture("rotate_request.json"), "rotate")
        try assertSameJSON(try LinkJSON.encode(RotateRequest.pushKeyOnly), try Repo.fixture("rotate_push_key_request.json"), "rotate push key")
        let push = PushRegistration.voip(
            token: "7c1d2e3f4a5b6c7d8e9f0a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1d", environment: .production,
            alertToken: "0a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f9", appVersion: "0.2.0 (5)"
        )
        try assertSameJSON(try LinkJSON.encode(push), try Repo.fixture("push_registration_apns.json"), "push registration")
        try assertSameJSON(try LinkJSON.encode(SendSMSRequest(to: "06 1234 5678", body: "On my way!")), try Repo.fixture("sms_send_request.json"), "send sms")
        // The fixtures' story: version 7 seen, the landline moved to the top.
        let seen = try LinkJSON.decode(FavouritesResponse.self, from: try Repo.fixture("favourites_response.json"))
        let moved = try FavouritesRules.apply(.move("+31201234567", to: 0), to: seen.numbers).get()
        try assertSameJSON(
            try LinkJSON.encode(FavouritesPutRequest(numbers: moved, version: seen.version)), try Repo.fixture("favourites_put_request.json"), "put favourites"
        )
        // The settings at version 4, quiet hours turned on: only the mode is sent.
        let settings = try LinkJSON.decode(SettingsResponse.self, from: try Repo.fixture("settings_response.json"))
        try assertSameJSON(
            try LinkJSON.encode(SettingsPatchRequest(version: settings.version, quietHours: QuietHoursChange.mode(.on).patch)),
            try Repo.fixture("settings_patch_request.json"), "patch settings"
        )
        // The same version, the Pixel's battery limit set to 85: only the limit is sent.
        try assertSameJSON(
            try LinkJSON.encode(SettingsChange.batteryCare(.limit(85)).request(version: settings.version)),
            try Repo.fixture("settings_patch_battery_care_request.json"), "patch battery care"
        )
        try assertSameJSON(
            try LinkJSON.encode(SettingsChange.transcripts(true).request(version: settings.version)),
            try Repo.fixture("settings_patch_transcripts_request.json"), "patch transcripts"
        )
        // This Pixel silenced from the managed fixture's revision: only that field (contract 4.10).
        let silence = try LinkJSON.encode(PixelChange.set(.silent, true).request(revision: "0123456789abcdef"))
        try assertSameJSON(silence, try Repo.fixture("gateway_management_request.json"), "gateway management")
        // The assistant turned on with a 12 s delay (the fixture sends both fields at once).
        try assertSameJSON(
            try LinkJSON.encode(SettingsPatchRequest(version: settings.version, receptionist: ReceptionistPatch(enabled: true, answerAfterS: 12))),
            try Repo.fixture("settings_patch_receptionist_request.json"), "patch receptionist"
        )
        try assertSameJSON(
            try LinkJSON.encode(SettingsChange.receptionist(.answerAfter(12)).request(version: 4)),
            Data(#"{"version":4,"receptionist":{"answer_after_s":12}}"#.utf8), "one receptionist field"
        )
        // Suspected spam to the assistant turned off: only that field (contract 4.19).
        try assertSameJSON(
            try LinkJSON.encode(SettingsChange.receptionist(.spamToAssistant(false)).request(version: settings.version)),
            try Repo.fixture("settings_patch_spam_request.json"), "patch suspected spam"
        )
        // A call sent to the assistant with the contact's first name; without one the body is {}.
        try assertSameJSON(try LinkJSON.encode(AssistantRequest(firstName: "Jan")), try Repo.fixture("assistant_request.json"), "send to assistant")
        try assertSameJSON(try LinkJSON.encode(AssistantRequest()), Data("{}".utf8), "send to assistant without a name")
        // Rings (contract 4.2): the put-through answered, the first ring declined, the first ring
        // sent to the assistant. Without a ring the bodies are {} (and the name alone), as before.
        try assertSameJSON(try LinkJSON.encode(RingRequest(ring: 2)), try Repo.fixture("answer_request.json"), "answer a ring")
        try assertSameJSON(try LinkJSON.encode(RingRequest(ring: 1)), try Repo.fixture("decline_request.json"), "decline a ring")
        try assertSameJSON(
            try LinkJSON.encode(AssistantRequest(firstName: "Jan", ring: 1)), try Repo.fixture("assistant_request_ring.json"), "send a ring to the assistant"
        )
        try assertSameJSON(try LinkJSON.encode(RingRequest()), Data("{}".utf8), "no ring")
        try assertSameJSON(try LinkJSON.encode(AssistantRequest(ring: 1)), Data(#"{"ring":1}"#.utf8), "a ring without a name")
        XCTAssertFalse(String(describing: AssistantRequest(firstName: "Jan")).contains("Jan"), "never the name in a description")
        // This call not recorded.
        try assertSameJSON(try LinkJSON.encode(TranscribeRequest(enabled: false)), try Repo.fixture("transcribe_request.json"), "transcribe")
        // Phones: the old Pixel disabled, and a code to add a work iPhone.
        try assertSameJSON(try LinkJSON.encode(DeviceUpdateRequest(enabled: false)), try Repo.fixture("device_update_request.json"), "update device")
        try assertSameJSON(
            try LinkJSON.encode(EnrollmentCodeRequest(deviceName: "Work iPhone")), try Repo.fixture("enrollment_code_request.json"), "enrollment code"
        )
    }

    func testEnrollmentResponse() throws {
        let r = try LinkJSON.decode(EnrollResponse.self, from: try Repo.fixture("enroll_response.json"))
        XCTAssertEqual(r.device.deviceId, "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d")
        XCTAssertEqual(r.sip.port, 5060)
        XCTAssertEqual(r.sip.transports, ["tcp", "udp"])
        XCTAssertTrue(r.device.push.registered)
        XCTAssertFalse(r.device.push.alertRegistered)
        XCTAssertNotNil(r.credentials.apiToken)
        XCTAssertEqual(r.credentials.pushKey, "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        let rotated = try LinkJSON.decode(RotateResponse.self, from: try Repo.fixture("rotate_push_key_response.json"))
        XCTAssertEqual(rotated.credentials.pushKey, "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8")
        XCTAssertNil(rotated.credentials.apiToken)
        let device = try LinkJSON.decode(DeviceView.self, from: try Repo.fixture("device_view.json"))
        XCTAssertTrue(device.push.alertRegistered)
        XCTAssertTrue(device.pushKeySet)
        XCTAssertTrue(r.device.pushKeySet)
        // A server that lost the key says so; one from before the field can't say.
        var json = try XCTUnwrap(try JSONSerialization.jsonObject(with: try Repo.fixture("device_view.json")) as? [String: Any])
        json["push_key_set"] = false
        XCTAssertFalse(try LinkJSON.decode(DeviceView.self, from: try JSONSerialization.data(withJSONObject: json)).pushKeySet)
        json["push_key_set"] = nil
        XCTAssertTrue(try LinkJSON.decode(DeviceView.self, from: try JSONSerialization.data(withJSONObject: json)).pushKeySet)
    }

    func testCallViewsAndTypedAccessors() throws {
        let ringing = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_ringing.json"))
        XCTAssertEqual(ringing.directionValue, .inbound)
        XCTAssertEqual(ringing.stateValue, .ringing)
        XCTAssertEqual(ringing.deviceValue, .ringing)
        XCTAssertEqual(ringing.remote.presentationValue, .allowed)
        let elsewhere = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_answered_elsewhere.json"))
        XCTAssertEqual(elsewhere.deviceValue, .answeredElsewhere)
        let cancelled = try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_caller_cancelled.json"))
        XCTAssertEqual(cancelled.endReasonValue, .callerCancelled)
        // Values a newer server might send don't break decoding.
        let future = try LinkJSON.decode(CallView.self, from: Data("""
            {"call_id":"c","version":1,"direction":"sideways","state":"teleporting","device":"hovering","end_reason":"aliens",
             "remote":{"presentation":"psychic"},"created_at":"2026-12-10T21:04:05Z"}
            """.utf8))
        XCTAssertEqual(future.directionValue, .unknown)
        XCTAssertEqual(future.stateValue, .unknown)
        XCTAssertEqual(future.endReasonValue, .unknown)
        XCTAssertEqual(future.remote.presentationValue, .unknown)
        // transcribe: every call view carries it; a server older than that sends none.
        XCTAssertEqual(ringing.transcribe, true)
        XCTAssertEqual(try LinkJSON.decode(CallView.self, from: try Repo.fixture("call_inbound_assistant.json")).transcribe, false)
        XCTAssertNil(future.transcribe)
        // suspected_spam: sent only when true; absent (every older view) is no label.
        XCTAssertFalse(ringing.suspectedSpam)
        XCTAssertFalse(future.suspectedSpam)
        // audio_pending: sent only while true; absent (every older view) is not waiting.
        XCTAssertFalse(ringing.audioPending)
        XCTAssertFalse(future.audioPending)
        let pending = try LinkJSON.decode(CallView.self, from: Data("""
            {"call_id":"c","version":3,"direction":"outbound","state":"connected","device":"originator",
             "created_at":"2026-12-10T21:04:05Z","audio_pending":true}
            """.utf8))
        XCTAssertTrue(pending.audioPending)
        XCTAssertTrue(CallRules.audioPending(pending))
        // A health that isn't one of Link's words is still an answer.
        XCTAssertEqual(try LinkJSON.decode(HealthResponse.self, from: Data(#"{"status":"busy","api_version":"v1"}"#.utf8)).statusValue, .unknown)
    }

    func testTheLiveTranscript() throws {
        // The event grows the open segment of the answer and adds the next one.
        let live = try LinkJSON.decode(LiveTranscript.self, from: try Repo.fixture("live_transcript_response.json"))
        let event = try LinkJSON.decode(LiveTranscriptEvent.self, from: try Repo.fixture("live_transcript_event.json"))
        XCTAssertEqual(live.callId, event.callId)
        let open = try XCTUnwrap(live.segments.last)
        XCTAssertFalse(open.final)
        let grown = try XCTUnwrap(event.segments.first { $0.index == open.index })
        XCTAssertTrue(grown.text.hasPrefix(open.text))
        XCTAssertTrue(grown.final)
        XCTAssertFalse(String(describing: grown).contains("offerte"), "never the text in a description")
        // It decodes from the event stream.
        let sse = SSEEvent(id: "9", event: "live_transcript", data: String(decoding: try Repo.fixture("live_transcript_event.json"), as: UTF8.self))
        XCTAssertEqual(LinkEvent.decode(sse), .liveTranscript(event))
        // Nothing said yet: no segments.
        XCTAssertEqual(try LinkJSON.decode(LiveTranscript.self, from: Data(#"{"call_id":"c","segments":[]}"#.utf8)).segments, [])
    }

    func testErrorBodies() throws {
        let e = try LinkJSON.decode(ErrorResponse.self, from: try Repo.fixture("error_answered_elsewhere.json"))
        XCTAssertEqual(e.error.code, "call_answered_elsewhere")
        let premium = try LinkJSON.decode(ErrorResponse.self, from: try Repo.fixture("error_number_premium.json"))
        XCTAssertEqual(NumberRefusal(code: premium.error.code), .premium)
    }

    func testTimestamps() {
        let d = Timestamp.parse("2026-12-10T21:04:05Z")
        XCTAssertEqual(d?.timeIntervalSince1970, 1_796_936_645)
        XCTAssertNotNil(Timestamp.parse("2026-12-10T21:04:05.123Z"))
        XCTAssertNil(Timestamp.parse("yesterday"))
        XCTAssertNil(Timestamp.parse(nil))
        XCTAssertEqual(Timestamp.format(date("2026-12-10T21:04:05Z")), "2026-12-10T21:04:05Z")
    }
}

final class FavouritesWireTests: XCTestCase {
    func testTheFavouritesFixtures() throws {
        let r = try LinkJSON.decode(FavouritesResponse.self, from: try Repo.fixture("favourites_response.json"))
        XCTAssertEqual(r.numbers, ["+31612345678", "+31201234567", "+31687654321"])
        XCTAssertEqual(r.version, 7)
        let event = try XCTUnwrap(String(data: try Repo.fixture("favourites_event.json"), encoding: .utf8))
        XCTAssertEqual(LinkEvent.decode(SSEEvent(id: "9", event: "favourites", data: event)), .favourites(FavouritesEvent(version: 8)))
        let changed = APIError.from(status: 409, headers: [:], body: try Repo.fixture("error_favourites_changed.json"))
        XCTAssertEqual(changed.code, "favourites_changed")
        XCTAssertNil(changed.field)
        // An empty list is a list, not a missing one.
        XCTAssertEqual(try LinkJSON.decode(FavouritesResponse.self, from: Data(#"{"favourites":[],"version":0}"#.utf8)).numbers, [])
    }
}
