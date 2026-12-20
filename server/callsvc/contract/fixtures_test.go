package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"testing"
	"time"
)

const fixturesDir = "../api/fixtures"

// fixtureTypes maps every file in api/fixtures to the Go type it encodes.
// The Swift and Kotlin apps decode the same files in their own tests.
var fixtureTypes = map[string]any{
	// Remote control of the Link Gateway (gateway_remote.go).
	"gateway_command_request.json":  GatewayCommandRequest{},
	"gateway_command_response.json": GatewayCommand{},
	"gateway_command_answered.json": GatewayCommand{},
	"gateway_command_expired.json":  GatewayCommand{},
	"gateway_logs_response.json":    GatewayLogs{},
	"gateway_timing_response.json":  GatewayTiming{},
	"error_gateway_busy.json":       ErrorResponse{},
	"error_gateway_logs_none.json":  ErrorResponse{},

	"call_audio_pending.json":                     CallView{},
	"ring_report.json":                            RingReport{},
	"call_quality.json":                           CallQuality{},
	"health_degraded.json":                        HealthResponse{},
	"health.json":                                 HealthResponse{},
	"pairing_status.json":                         PairingStatus{},
	"pairing_request.json":                        PairingRequest{},
	"pairing_pin_request.json":                    PairingPINRequest{},
	"enroll_request.json":                         EnrollRequest{},
	"enroll_response.json":                        EnrollResponse{},
	"device_view.json":                            DeviceView{},
	"device_self_response.json":                   DeviceView{},
	"push_registration_fcm.json":                  PushRegistration{},
	"push_registration_apns.json":                 PushRegistration{},
	"rotate_request.json":                         RotateRequest{},
	"rotate_response.json":                        RotateResponse{},
	"rotate_push_key_request.json":                RotateRequest{},
	"rotate_push_key_response.json":               RotateResponse{},
	"call_inbound_ringing.json":                   CallView{},
	"call_inbound_ringing_be.json":                CallView{},
	"call_inbound_answered_elsewhere.json":        CallView{},
	"call_inbound_caller_cancelled.json":          CallView{},
	"answer_response.json":                        AnswerResponse{},
	"decline_response.json":                       DeclineResponse{},
	"place_call_request.json":                     PlaceCallRequest{},
	"place_call_response.json":                    PlaceCallResponse{},
	"place_call_response_be.json":                 PlaceCallResponse{},
	"active_calls_response.json":                  ActiveCallsResponse{},
	"hello_event.json":                            HelloEvent{},
	"history_response.json":                       HistoryResponse{},
	"favourites_response.json":                    FavouritesResponse{},
	"favourites_put_request.json":                 PutFavouritesRequest{},
	"favourites_event.json":                       FavouritesEvent{},
	"history_delete_request.json":                 HistoryDeleteRequest{},
	"history_search_request.json":                 HistorySearchRequest{},
	"sms_delete_ids_request.json":                 SMSDeleteRequest{},
	"sms_delete_peer_request.json":                SMSDeleteRequest{},
	"deleted_event.json":                          DeletedEvent{},
	"error_rate_limited.json":                     ErrorResponse{},
	"error_answered_elsewhere.json":               ErrorResponse{},
	"error_number_premium.json":                   ErrorResponse{},
	"error_favourites_changed.json":               ErrorResponse{},
	"push_apns_incoming.json":                     PushMessage{},
	"push_fcm_incoming.json":                      map[string]string{},
	"push_fcm_ended.json":                         map[string]string{},
	"push_fcm_sms_received.json":                  map[string]string{},
	"push_fcm_line_status.json":                   map[string]string{},
	"push_apns_sms_received.json":                 APNsAlertBody{},
	"push_apns_line_status.json":                  APNsAlertBody{},
	"push_fcm_gateway_changed.json":               map[string]string{},
	"push_apns_gateway_changed.json":              APNsAlertBody{},
	"sms_check_request.json":                      SMSCheckRequest{},
	"sms_send_request.json":                       SendSMSRequest{},
	"sms_inbound_response_be.json":                SMSMessageResponse{},
	"sms_message_response.json":                   SMSMessageResponse{},
	"sms_message_response_be.json":                SMSMessageResponse{},
	"sms_messages_response.json":                  SMSMessagesResponse{},
	"sms_sync_response.json":                      SMSSyncResponse{},
	"admin_create_code_request.json":              CreateEnrollmentCodeRequest{},
	"admin_create_code_response.json":             CreateEnrollmentCodeResponse{},
	"admin_health.json":                           AdminHealthResponse{},
	"admin_update_device_request.json":            AdminUpdateDeviceRequest{},
	"app_android_response.json":                   AndroidAppRelease{},
	"gateway_status_paired.json":                  GatewayStatus{},
	"gateway_status_managed.json":                 GatewayStatus{},
	"gateway_status_invited.json":                 GatewayStatus{},
	"gateway_status_legacy_trial.json":            GatewayStatus{},
	"gateway_status_claimed.json":                 GatewayStatus{},
	"gateway_status_offline.json":                 GatewayStatus{},
	"gateway_confirmation_request.json":           GatewayConfirmation{},
	"gateway_invitation_response.json":            GatewayInvitation{},
	"gateway_switches_request.json":               GatewaySwitchesRequest{},
	"gateway_management_request.json":             GatewaySwitchesRequest{},
	"error_gateway_lan_only.json":                 ErrorResponse{},
	"error_gateway_not_claimed.json":              ErrorResponse{},
	"status_response.json":                        StatusResponse{},
	"status_response_no_service.json":             StatusResponse{},
	"status_response_no_gateway.json":             StatusResponse{},
	"settings_response_ai.json":                   SettingsResponse{},
	"ai_status.json":                              AIStatus{},
	"settings_response.json":                      SettingsResponse{},
	"settings_response_default.json":              SettingsResponse{},
	"settings_patch_request.json":                 PatchSettingsRequest{},
	"settings_event.json":                         SettingsEvent{},
	"error_settings_changed.json":                 ErrorResponse{},
	"push_fcm_server_changed.json":                map[string]string{},
	"push_apns_server_changed.json":               APNsAlertBody{},
	"settings_patch_battery_care_request.json":    PatchSettingsRequest{},
	"settings_patch_transcripts_request.json":     PatchSettingsRequest{},
	"settings_patch_receptionist_request.json":    PatchSettingsRequest{},
	"vocabulary_request.json":                     PutVocabularyRequest{},
	"vocabulary_response.json":                    Vocabulary{},
	"transcript_patch_request.json":               TranscriptPatchRequest{},
	"transcript_regenerate_request.json":          TranscriptPatchRequest{},
	"transcript_response_editing.json":            TranscriptResponse{},
	"transcript_response_ready.json":              TranscriptResponse{},
	"transcript_response_pending.json":            TranscriptResponse{},
	"transcript_event.json":                       TranscriptEvent{},
	"error_transcript_not_found.json":             ErrorResponse{},
	"devices_response.json":                       DevicesResponse{},
	"device_update_request.json":                  UpdateDeviceRequest{},
	"device_update_response.json":                 PhoneView{},
	"enrollment_code_request.json":                AppEnrollmentCodeRequest{},
	"enrollment_code_response.json":               CreateEnrollmentCodeResponse{},
	"error_device_self.json":                      ErrorResponse{},
	"error_home_lan_only.json":                    ErrorResponse{},
	"push_fcm_server_changed_phone_removed.json":  map[string]string{},
	"push_apns_server_changed_phone_removed.json": APNsAlertBody{},
	"history_response_assistant.json":             HistoryResponse{},
	"call_inbound_assistant_unanswered.json":      CallView{},
	"history_response_assistant_unanswered.json":  HistoryResponse{},
	"call_inbound_assistant.json":                 CallView{},
	"call_inbound_screening.json":                 CallView{},
	"push_fcm_incoming_screened.json":             map[string]string{},
	"push_apns_incoming_screened.json":            PushMessage{},
	"push_fcm_ended_assistant.json":               map[string]string{},
	"push_fcm_ended_screened.json":                map[string]string{},
	"push_fcm_assistant_message.json":             map[string]string{},
	"push_apns_assistant_message.json":            APNsAlertBody{},
	"transcript_response_assistant.json":          TranscriptResponse{},
	"assistant_request.json":                      AssistantRequest{},
	"assistant_response.json":                     AssistantResponse{},
	"error_assistant_unavailable.json":            ErrorResponse{},
	"push_fcm_assistant_answered.json":            map[string]string{},
	"push_apns_assistant_answered.json":           APNsAlertBody{},
	"live_transcript_response.json":               LiveTranscript{},
	"live_transcript_event.json":                  LiveTranscriptEvent{},
	"pickup_response.json":                        AnswerResponse{},
	"transcribe_request.json":                     TranscribeRequest{},
	"transcribe_response.json":                    TranscribeResponse{},
	"error_transcribe_locked.json":                ErrorResponse{},
	// The server's own pages and the assistant's voices.
	"activity_response.json":                 ActivityResponse{},
	"releases_response.json":                 ReleasesResponse{},
	"backups_response.json":                  BackupsResponse{},
	"server_restart_request.json":            RestartRequest{},
	"server_restart_response.json":           RestartResponse{},
	"error_calls_active.json":                ErrorResponse{},
	"error_restart_too_soon.json":            ErrorResponse{},
	"assistant_voices_response.json":         AssistantVoicesResponse{},
	"call_inbound_spam_ringing.json":         CallView{},
	"call_inbound_spam_sent.json":            CallView{},
	"call_inbound_spam_assistant.json":       CallView{},
	"history_response_spam.json":             HistoryResponse{},
	"push_fcm_assistant_answered_spam.json":  map[string]string{},
	"push_apns_assistant_answered_spam.json": APNsAlertBody{},
	"settings_patch_spam_request.json":       PatchSettingsRequest{},
	// Rings (ring.go): what a service with rings sends, and the requests
	// that name a ring. The fixtures without ring are from a service
	// before rings.
	"call_inbound_ringing_ring.json":        CallView{},
	"call_inbound_screening_ring.json":      CallView{},
	"push_apns_incoming_ring.json":          PushMessage{},
	"push_fcm_incoming_ring.json":           map[string]string{},
	"push_apns_incoming_screened_ring.json": PushMessage{},
	"push_fcm_incoming_screened_ring.json":  map[string]string{},
	"answer_request.json":                   RingRequest{},
	"decline_request.json":                  RingRequest{},
	"assistant_request_ring.json":           AssistantRequest{},
	"error_stale_ring.json":                 ErrorResponse{},
	"push_fcm_ended_ring.json":              map[string]string{},
	"push_fcm_ended_assistant_ring.json":    map[string]string{},
	"push_fcm_ended_screened_ring.json":     map[string]string{},
	// WhatsApp (whatsapp.go).
	"whatsapp_status.json":                 WhatsAppStatus{},
	"whatsapp_status_unlinked.json":        WhatsAppStatus{},
	"whatsapp_settings_request.json":       WhatsAppSettingsPatch{},
	"whatsapp_link_code.json":              WhatsAppLinkCode{},
	"whatsapp_unlink_request.json":         WhatsAppUnlinkRequest{},
	"whatsapp_unlink_response.json":        WhatsAppUnlinkResponse{},
	"whatsapp_chats_response.json":         WhatsAppChatsResponse{},
	"whatsapp_chat_response.json":          WhatsAppChatResponse{},
	"whatsapp_messages_response.json":      WhatsAppMessagesResponse{},
	"whatsapp_history_page.json":           WhatsAppMessagesResponse{},
	"whatsapp_message_response.json":       WhatsAppMessageResponse{},
	"whatsapp_send_response_queued.json":   WhatsAppMessageResponse{},
	"whatsapp_photo.json":                  WhatsAppPhoto{},
	"whatsapp_send_photo.json":             SendWhatsAppPhotoRequest{},
	"whatsapp_suggestions_request.json":    WhatsAppSuggestionsRequest{},
	"whatsapp_suggestions.json":            WhatsAppSuggestions{},
	"whatsapp_send_request.json":           SendWhatsAppRequest{},
	"whatsapp_send_number_request.json":    SendWhatsAppRequest{},
	"whatsapp_read_request.json":           WhatsAppReadRequest{},
	"whatsapp_typing_request.json":         WhatsAppTypingRequest{},
	"whatsapp_search_request.json":         WhatsAppSearchRequest{},
	"whatsapp_search_response.json":        WhatsAppSearchResponse{},
	"whatsapp_lookup_request.json":         WhatsAppLookupRequest{},
	"whatsapp_lookup_response.json":        WhatsAppLookupResponse{},
	"whatsapp_changes_response.json":       WhatsAppChanges{},
	"whatsapp_event_status.json":           WhatsAppEvent{},
	"whatsapp_event_chat.json":             WhatsAppEvent{},
	"whatsapp_event_message.json":          WhatsAppEvent{},
	"whatsapp_event_removed.json":          WhatsAppEvent{},
	"whatsapp_event_typing.json":           WhatsAppEvent{},
	"push_fcm_whatsapp_received.json":      map[string]string{},
	"push_apns_whatsapp_received.json":     APNsAlertBody{},
	"push_registration_fcm_whatsapp.json":  PushRegistration{},
	"push_registration_apns_whatsapp.json": PushRegistration{},
	"error_whatsapp_paused.json":           ErrorResponse{},
	"error_whatsapp_send_abandoned.json":   ErrorResponse{},
	"error_whatsapp_resync_required.json":  ErrorResponse{},
	"error_whatsapp_not_on_whatsapp.json":  ErrorResponse{},
	"error_whatsapp_unavailable.json":      ErrorResponse{},
}

func readFixture(t *testing.T, name string) []byte {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(fixturesDir, name))
	if err != nil {
		t.Fatalf("read fixture: %v", err)
	}
	return b
}

func TestEveryFixtureHasAType(t *testing.T) {
	entries, err := os.ReadDir(fixturesDir)
	if err != nil {
		t.Fatal(err)
	}
	var onDisk []string
	for _, e := range entries {
		onDisk = append(onDisk, e.Name())
		if _, ok := fixtureTypes[e.Name()]; !ok {
			t.Errorf("fixture %s has no entry in fixtureTypes", e.Name())
		}
	}
	sort.Strings(onDisk)
	for name := range fixtureTypes {
		if i := sort.SearchStrings(onDisk, name); i == len(onDisk) || onDisk[i] != name {
			t.Errorf("fixtureTypes names missing file %s", name)
		}
	}
}

// TestFixturesRoundTrip decodes every fixture strictly into its Go type,
// re-encodes it and checks nothing was lost, added or renamed.
func TestFixturesRoundTrip(t *testing.T) {
	for name, proto := range fixtureTypes {
		t.Run(name, func(t *testing.T) {
			raw := readFixture(t, name)
			ptr := reflect.New(reflect.TypeOf(proto))
			dec := json.NewDecoder(bytes.NewReader(raw))
			dec.DisallowUnknownFields()
			if err := dec.Decode(ptr.Interface()); err != nil {
				t.Fatalf("strict decode: %v", err)
			}
			again, err := json.Marshal(ptr.Interface())
			if err != nil {
				t.Fatal(err)
			}
			var want, got any
			if err := json.Unmarshal(raw, &want); err != nil {
				t.Fatal(err)
			}
			if err := json.Unmarshal(again, &got); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(want, got) {
				t.Fatalf("round trip changed the document\nfixture: %s\nre-encoded: %s", raw, again)
			}
			validateFixture(t, ptr.Elem().Interface())
		})
	}
}

func validateFixture(t *testing.T, v any) {
	t.Helper()
	checkView := func(c CallView) {
		if fe := c.Validate(); fe != nil {
			t.Errorf("call view invalid: %v", fe)
		}
	}
	switch x := v.(type) {
	case CallView:
		checkView(x)
	case AnswerResponse:
		checkView(x.Call)
		if x.Join != nil {
			if _, ok := ParseJoinExtension(x.Join.Extension); !ok {
				t.Errorf("bad join extension %q", x.Join.Extension)
			}
		}
	case DeclineResponse:
		checkView(x.Call)
	case AssistantResponse:
		checkView(x.Call)
	case TranscribeResponse:
		checkView(x.Call)
	case AssistantRequest:
		if _, fe := x.Validate(); fe != nil {
			t.Errorf("assistant request invalid: %v", fe)
		}
	case RingRequest:
		if fe := x.Validate(); fe != nil || x.SentRing() < FirstRing {
			t.Errorf("ring request invalid: %v", fe)
		}
	case TranscribeRequest:
		if _, fe := x.Validate(); fe != nil {
			t.Errorf("transcribe request invalid: %v", fe)
		}
	case LiveTranscript:
		if fe := x.Validate(); fe != nil {
			t.Errorf("live transcript invalid: %v", fe)
		}
	case LiveTranscriptEvent:
		if fe := x.Validate(); fe != nil {
			t.Errorf("live transcript event invalid: %v", fe)
		}
	case PlaceCallResponse:
		checkView(x.Call)
		if _, ok := ParseJoinExtension(x.Join.Extension); !ok {
			t.Errorf("bad join extension %q", x.Join.Extension)
		}
	case ActiveCallsResponse:
		for _, c := range x.Calls {
			checkView(c)
		}
	case HelloEvent:
		for _, c := range x.ActiveCalls {
			checkView(c)
		}
	case HistoryResponse:
		for i, h := range x.Entries {
			if fe := h.Validate(); fe != nil {
				t.Errorf("history entry %d invalid: %v", i, fe)
			}
			if i > 0 {
				prev := x.Entries[i-1]
				if !HistoryNewer(prev.StartedAt, prev.CallID, h.StartedAt, h.CallID) {
					t.Errorf("history entries %d and %d are not in the history order", i-1, i)
				}
			}
		}
		if x.NextBefore != "" {
			c, ok := ParseHistoryCursor(x.NextBefore)
			last := x.Entries[len(x.Entries)-1]
			if !ok || c.CallID != last.CallID || !c.StartedAt.Equal(last.StartedAt) {
				t.Errorf("next_before %q is not the cursor of the last entry", x.NextBefore)
			}
		}
	case FavouritesResponse:
		// A stored list is already in its normal form.
		got, fe := ValidateFavourites(x.Favourites)
		if fe != nil || !SameFavourites(got, x.Favourites) || x.Version < 0 {
			t.Errorf("favourites response is not a stored list: %v, %v", got, fe)
		}
	case PutFavouritesRequest:
		if _, fe := x.Validate(); fe != nil || x.Version < 0 {
			t.Errorf("favourites request invalid: %v", fe)
		}
	case FavouritesEvent:
		if x.Version < 1 {
			t.Errorf("a favourites event follows a change: version %d", x.Version)
		}
	case AIStatus:
		if x.Month != "2026-12" || x.Seconds != 120 || x.EstimatedCents != 10 || len(x.Issues) != 4 {
			t.Error("wrong AI status")
		}
	case SettingsResponse:
		if fe := x.Validate(); fe != nil {
			t.Errorf("settings response invalid: %v", fe)
		}
	case PatchSettingsRequest:
		if x.Version == nil || *x.Version < 0 {
			t.Errorf("settings request has no version")
		}
		if _, fe := MergeSettings(DefaultSettings(), x); fe != nil {
			t.Errorf("settings request invalid: %v", fe)
		}
	case Vocabulary:
		if fe := x.Validate(); fe != nil {
			t.Errorf("vocabulary: %v", fe)
		}
	case PutVocabularyRequest:
		if x.Version == nil || (Vocabulary{Version: *x.Version, Terms: x.Terms}).Validate() != nil {
			t.Error("invalid vocabulary request")
		}
	case TranscriptPatchRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("transcript correction: %v", fe)
		}
	case TranscriptResponse:
		if fe := x.Validate(); fe != nil {
			t.Errorf("transcript invalid: %v", fe)
		}
	case TranscriptEvent:
		if fe := x.Validate(); fe != nil {
			t.Errorf("transcript event invalid: %v", fe)
		}
	case SettingsEvent:
		if x.Version < 1 {
			t.Errorf("a settings event follows a change: version %d", x.Version)
		}
	case HistoryDeleteRequest:
		if _, fe := x.Validate(); fe != nil {
			t.Errorf("history delete request invalid: %v", fe)
		}
	case SMSDeleteRequest:
		if _, _, fe := x.Validate(); fe != nil {
			t.Errorf("sms delete request invalid: %v", fe)
		}
	case DeletedEvent:
		if !containsValue(AllDeletedKinds, x.Kind) || len(x.IDs) == 0 {
			t.Errorf("deleted event invalid: %+v", x)
		}
		for _, id := range x.IDs {
			if !validUUIDv4(id) {
				t.Errorf("deleted event id %q is not a lowercase uuid", id)
			}
		}
	case PairingStatus:
		if x.Mode != PairingJoin {
			t.Error("expected join mode")
		}
	case PairingRequest:
		if fe := x.Validate(); fe != nil {
			t.Error(fe)
		}
	case PairingPINRequest:
		if fe := x.Validate(); fe != nil {
			t.Error(fe)
		}
	case EnrollRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("enroll request invalid: %v", fe)
		}
	case EnrollResponse:
		if !ValidAPITokenFormat(x.Credentials.APIToken) || !ValidSIPPasswordFormat(x.Credentials.SIPPassword) ||
			!ValidPushKeyFormat(x.Credentials.PushKey) {
			t.Errorf("example credentials do not have the real formats")
		}
		if !x.Device.PushKeySet {
			t.Errorf("enrollment issued a push key, but the device view says push_key_set=false")
		}
		if x.SIP.Username != SIPUsername(x.Device.DeviceID) || x.Device.SIPUsername != x.SIP.Username {
			t.Errorf("sip username does not follow SIPUsername(device_id)")
		}
		if x.SIP.Realm != SIPRealm || x.SIP.Port != SIPPort {
			t.Errorf("sip realm/port differ from the contract constants")
		}
		if len(x.Device.ServerAddresses) == 0 {
			t.Errorf("enrollment answer names no server addresses")
		}
		checkServerAddresses(t, x.Device.ServerAddresses)
	case DeviceView:
		if x.SIPUsername != SIPUsername(x.DeviceID) {
			t.Errorf("sip username does not follow SIPUsername(device_id)")
		}
		checkServerAddresses(t, x.ServerAddresses)
	case PushRegistration:
		platform := PlatformAndroid
		if x.Provider == PushAPNsVoIP {
			platform = PlatformIOS
		}
		if fe := x.Validate(platform); fe != nil {
			t.Errorf("push registration invalid: %v", fe)
		}
	case RotateResponse:
		c := x.Credentials
		if (c.APIToken != "" && !ValidAPITokenFormat(c.APIToken)) || (c.SIPPassword != "" && !ValidSIPPasswordFormat(c.SIPPassword)) ||
			(c.PushKey != "" && !ValidPushKeyFormat(c.PushKey)) {
			t.Errorf("example credentials do not have the real formats")
		}
	case RotateRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("rotate request invalid: %v", fe)
		}
	case PlaceCallRequest:
		if _, fe := x.Validate(); fe != nil {
			t.Errorf("place call request invalid: %v", fe)
		}
	case GatewayStatus:
		if fe := x.Validate(); fe != nil {
			t.Errorf("gateway status invalid: %v", fe)
		}
	case StatusResponse:
		if fe := x.Validate(); fe != nil {
			t.Errorf("status invalid: %v", fe)
		}
	case DevicesResponse:
		if fe := x.Validate(); fe != nil {
			t.Errorf("devices invalid: %v", fe)
		}
	case PhoneView:
		// A phone changed from an app is never the phone that asked; next
		// to that phone it makes a valid list.
		asking := PhoneView{DeviceID: "0d8f1f9e-6a2b-4c3d-8e4f-5a6b7c8d9e0f", Name: "Asking", Platform: PlatformIOS,
			Enabled: true, ThisDevice: true, CreatedAt: x.CreatedAt.Add(-time.Hour)}
		if fe := (DevicesResponse{Devices: []PhoneView{asking, x}}).Validate(); x.ThisDevice || fe != nil {
			t.Errorf("phone view invalid: %v", fe)
		}
	case UpdateDeviceRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("device update request invalid: %v", fe)
		}
	case AppEnrollmentCodeRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("enrollment code request invalid: %v", fe)
		}
	case GatewaySwitchesRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("gateway switches request invalid: %v", fe)
		}
	case GatewayConfirmation:
		if fe := x.Validate(); fe != nil {
			t.Errorf("gateway confirmation invalid: %v", fe)
		}
	case GatewayInvitation:
		// The invitation itself is checked against the Gateway contract's
		// fixture in internal/gateway/contract.
		if x.Invitation == "" || x.ExpiresAt.IsZero() || x.ExpiresAt.Location() != time.UTC {
			t.Errorf("gateway invitation incomplete")
		}
	case GatewayCommandRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("gateway command request invalid: %v", fe)
		}
	case GatewayCommand:
		if fe := x.Validate(); fe != nil {
			t.Errorf("gateway command invalid: %v", fe)
		}
	case GatewayLogs:
		if fe := x.Validate(); fe != nil {
			t.Errorf("gateway logs invalid: %v", fe)
		}
	case GatewayTiming:
		if fe := x.Validate(); fe != nil {
			t.Errorf("gateway timing invalid: %v", fe)
		}
	case ErrorResponse:
		if !containsValue(AllErrorCodes, x.Error.Code) {
			t.Errorf("unknown error code %q", x.Error.Code)
		}
		if x.Error.Code == ErrRestartTooSoon && (x.Error.RetryAfterSeconds < 1 || x.Error.RetryAfterSeconds > int(RestartMinInterval/time.Second)) {
			t.Errorf("restart_too_soon with retry_after_s %d", x.Error.RetryAfterSeconds)
		}
	case ActivityResponse:
		if fe := x.Validate(); fe != nil {
			t.Errorf("activity invalid: %v", fe)
		}
		// The apps read a finished Gateway command from it: its kind, its
		// outcome and the phone that asked.
		command := false
		for _, ev := range x.Events {
			command = command || ev.Kind == ActivityGatewayCommand && ev.Command != "" && ev.Outcome != "" && ev.By != ""
		}
		if !command {
			t.Error("activity has no gateway_command with command, outcome and by")
		}
	case ReleasesResponse:
		if fe := x.Validate(); fe != nil {
			t.Errorf("releases invalid: %v", fe)
		}
	case BackupsResponse:
		if fe := x.Validate(); fe != nil {
			t.Errorf("backups invalid: %v", fe)
		}
	case RestartRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("restart request invalid: %v", fe)
		}
	case RestartResponse:
		if !containsValue(AllRestartTargets, x.Target) || x.At.IsZero() || x.At.Location() != time.UTC {
			t.Errorf("restart response invalid: %+v", x)
		}
	case AssistantVoicesResponse:
		if fe := x.Validate(); fe != nil || !reflect.DeepEqual(x.Voices, ReceptionistVoices) {
			t.Errorf("voices %+v (%v) are not ReceptionistVoices", x.Voices, fe)
		}
	case PushMessage:
		if err := x.Validate(); err != nil {
			t.Errorf("push invalid: %v", err)
		}
	case APNsAlertBody:
		want, err := x.PushMessage.AlertBody()
		if err != nil {
			t.Errorf("alert push invalid: %v", err)
		} else if want != x {
			t.Errorf("alert push text %+v, want %+v", x.APS, want.APS)
		}
	case map[string]string:
		if _, err := ParseFCMData(x); err != nil {
			t.Errorf("fcm data invalid: %v", err)
		}
	case CreateEnrollmentCodeRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("create code request invalid: %v", fe)
		}
	case CreateEnrollmentCodeResponse:
		info, err := ParseEnrollURI(x.EnrollURI)
		if err != nil {
			t.Errorf("enroll uri: %v", err)
		} else if FormatEnrollmentCode(info.Code) != x.Code {
			t.Errorf("enroll uri code %q does not match code %q", info.Code, x.Code)
		}
	case AdminUpdateDeviceRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("update request invalid: %v", fe)
		}
	case AndroidAppRelease:
		if err := x.Validate(); err != nil {
			t.Errorf("android release invalid: %v", err)
		}
	case SMSCheckRequest:
		if fe := x.Validate(); fe != nil {
			t.Errorf("sms check request invalid: %v", fe)
		}
	case SendSMSRequest:
		if _, _, fe := x.Validate(); fe != nil {
			t.Errorf("send sms request invalid: %v", fe)
		}
	case SMSMessageResponse:
		if fe := x.Message.Validate(); fe != nil {
			t.Errorf("sms message invalid: %v", fe)
		}
	case WhatsAppStatus, WhatsAppSettingsPatch, WhatsAppLinkCode, WhatsAppUnlinkRequest, WhatsAppUnlinkResponse,
		WhatsAppChatsResponse, WhatsAppChatResponse, WhatsAppMessagesResponse, WhatsAppMessageResponse,
		WhatsAppPhoto, SendWhatsAppPhotoRequest, WhatsAppSuggestionsRequest, WhatsAppSuggestions,
		SendWhatsAppRequest, WhatsAppReadRequest, WhatsAppTypingRequest, WhatsAppSearchRequest,
		WhatsAppSearchResponse, WhatsAppLookupRequest, WhatsAppLookupResponse, WhatsAppChanges, WhatsAppEvent:
		validateWhatsAppFixture(t, x)
	case SMSMessagesResponse:
		for i, m := range x.Messages {
			if fe := m.Validate(); fe != nil {
				t.Errorf("sms message %d invalid: %v", i, fe)
			}
			if i > 0 {
				prev := x.Messages[i-1]
				if !SMSNewer(prev.CreatedAt, prev.MessageID, m.CreatedAt, m.MessageID) {
					t.Errorf("sms messages %d and %d are not in newest-first order", i-1, i)
				}
			}
		}
		if x.NextBefore != "" {
			c, ok := ParseSMSCursor(x.NextBefore)
			last := x.Messages[len(x.Messages)-1]
			if !ok || c.MessageID != last.MessageID || !c.CreatedAt.Equal(last.CreatedAt) {
				t.Errorf("next_before %q is not the cursor of the last message", x.NextBefore)
			}
		}
	}
}

// TestPushFixturesAgree checks the APNs and FCM fixtures for the incoming
// call carry the same message, so both apps see one payload.
func TestPushFixturesAgree(t *testing.T) {
	apns, err := ParseAPNsPayload(readFixture(t, "push_apns_incoming.json"))
	if err != nil {
		t.Fatal(err)
	}
	var data map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_incoming.json"), &data); err != nil {
		t.Fatal(err)
	}
	fcm, err := ParseFCMData(data)
	if err != nil {
		t.Fatal(err)
	}
	if apns != fcm {
		t.Fatalf("APNs %+v and FCM %+v fixtures differ", apns, fcm)
	}
	encoded, err := fcm.FCMData()
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(encoded, data) {
		t.Fatalf("FCMData() = %v, fixture %v", encoded, data)
	}
	// The same push from a service with rings: the first ring.
	apnsRing, err := ParseAPNsPayload(readFixture(t, "push_apns_incoming_ring.json"))
	if err != nil {
		t.Fatal(err)
	}
	var ringData map[string]string
	if err := json.Unmarshal(readFixture(t, "push_fcm_incoming_ring.json"), &ringData); err != nil {
		t.Fatal(err)
	}
	fcmRing, err := ParseFCMData(ringData)
	if err != nil {
		t.Fatal(err)
	}
	if apnsRing != fcmRing || fcmRing.Ring != FirstRing {
		t.Fatalf("APNs %+v and FCM %+v ring fixtures differ", apnsRing, fcmRing)
	}
	fcmRing.Ring = 0
	if fcmRing != fcm {
		t.Fatalf("the ring fixtures differ from the others in more than ring: %+v %+v", fcmRing, fcm)
	}
}

// checkServerAddresses: canonical, home or Tailscale, each once, at most
// MaxServerAddresses (DeviceView.ServerAddresses).
func checkServerAddresses(t *testing.T, addresses []string) {
	t.Helper()
	if len(addresses) > MaxServerAddresses {
		t.Errorf("%d server addresses, at most %d", len(addresses), MaxServerAddresses)
	}
	seen := map[string]bool{}
	for _, a := range addresses {
		if n, err := NormalizeServerAddress(a); err != nil || n != a || seen[a] {
			t.Errorf("server address %q is not canonical, allowed and unique (%q, %v)", a, n, err)
		}
		seen[a] = true
	}
}
