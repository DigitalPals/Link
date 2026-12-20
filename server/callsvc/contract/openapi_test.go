package contract

import (
	"encoding/json"
	"os"
	"reflect"
	"sort"
	"strconv"
	"strings"
	"testing"
	"time"
)

type oaSchema struct {
	Ref        string               `json:"$ref"`
	Type       string               `json:"type"`
	Format     string               `json:"format"`
	Enum       []any                `json:"enum"`
	Properties map[string]*oaSchema `json:"properties"`
	Required   []string             `json:"required"`
	Items      *oaSchema            `json:"items"`
	AddProps   *bool                `json:"additionalProperties"`
	AnyOf      []*oaSchema          `json:"anyOf"`
}

type oaDoc struct {
	Paths      map[string]map[string]json.RawMessage `json:"paths"`
	Components struct {
		Schemas map[string]*oaSchema `json:"schemas"`
	} `json:"components"`
}

func loadOpenAPI(t *testing.T) oaDoc {
	t.Helper()
	b, err := os.ReadFile("../api/openapi.json")
	if err != nil {
		t.Fatal(err)
	}
	var d oaDoc
	if err := json.Unmarshal(b, &d); err != nil {
		t.Fatalf("openapi.json: %v", err)
	}
	return d
}

// schemaTypes maps OpenAPI object schemas to the Go types that implement
// them.
var schemaTypes = map[string]reflect.Type{
	// Remote control of the Link Gateway (gateway_remote.go).
	"GatewayCommandRequest": reflect.TypeOf(GatewayCommandRequest{}),
	"GatewayCommand":        reflect.TypeOf(GatewayCommand{}),
	"GatewayCommands":       reflect.TypeOf(GatewayCommands{}),
	"GatewayLogs":           reflect.TypeOf(GatewayLogs{}),
	"GatewayLogLine":        reflect.TypeOf(GatewayLogLine{}),
	"GatewayTiming":         reflect.TypeOf(GatewayTiming{}),
	"GatewayCallTiming":     reflect.TypeOf(GatewayCallTiming{}),

	"RingReport":                   reflect.TypeOf(RingReport{}),
	"AdminRingAttempt":             reflect.TypeOf(AdminRingAttempt{}),
	"CallQuality":                  reflect.TypeOf(CallQuality{}),
	"HealthResponse":               reflect.TypeOf(HealthResponse{}),
	"PushRegistration":             reflect.TypeOf(PushRegistration{}),
	"PairingStatus":                reflect.TypeOf(PairingStatus{}),
	"PairingRequest":               reflect.TypeOf(PairingRequest{}),
	"PairingPINRequest":            reflect.TypeOf(PairingPINRequest{}),
	"EnrollRequest":                reflect.TypeOf(EnrollRequest{}),
	"PushStatus":                   reflect.TypeOf(PushStatus{}),
	"DeviceView":                   reflect.TypeOf(DeviceView{}),
	"DeviceCredentials":            reflect.TypeOf(DeviceCredentials{}),
	"SIPAccount":                   reflect.TypeOf(SIPAccount{}),
	"EnrollResponse":               reflect.TypeOf(EnrollResponse{}),
	"RotateRequest":                reflect.TypeOf(RotateRequest{}),
	"RotateResponse":               reflect.TypeOf(RotateResponse{}),
	"RemoteParty":                  reflect.TypeOf(RemoteParty{}),
	"CallView":                     reflect.TypeOf(CallView{}),
	"JoinInstructions":             reflect.TypeOf(JoinInstructions{}),
	"AnswerResponse":               reflect.TypeOf(AnswerResponse{}),
	"DeclineResponse":              reflect.TypeOf(DeclineResponse{}),
	"HangupResponse":               reflect.TypeOf(HangupResponse{}),
	"PlaceCallRequest":             reflect.TypeOf(PlaceCallRequest{}),
	"PlaceCallResponse":            reflect.TypeOf(PlaceCallResponse{}),
	"ActiveCallsResponse":          reflect.TypeOf(ActiveCallsResponse{}),
	"HelloEvent":                   reflect.TypeOf(HelloEvent{}),
	"HandledBy":                    reflect.TypeOf(HandledBy{}),
	"HistoryEntry":                 reflect.TypeOf(HistoryEntry{}),
	"HistoryResponse":              reflect.TypeOf(HistoryResponse{}),
	"FavouriteEntry":               reflect.TypeOf(FavouriteEntry{}),
	"FavouritesResponse":           reflect.TypeOf(FavouritesResponse{}),
	"PutFavouritesRequest":         reflect.TypeOf(PutFavouritesRequest{}),
	"FavouritesEvent":              reflect.TypeOf(FavouritesEvent{}),
	"HistoryDeleteRequest":         reflect.TypeOf(HistoryDeleteRequest{}),
	"HistorySearchRequest":         reflect.TypeOf(HistorySearchRequest{}),
	"SMSDeleteRequest":             reflect.TypeOf(SMSDeleteRequest{}),
	"DeletedEvent":                 reflect.TypeOf(DeletedEvent{}),
	"ErrorBody":                    reflect.TypeOf(ErrorBody{}),
	"ErrorResponse":                reflect.TypeOf(ErrorResponse{}),
	"PushMessage":                  reflect.TypeOf(PushMessage{}),
	"AdminHealthResponse":          reflect.TypeOf(AdminHealthResponse{}),
	"CreateEnrollmentCodeRequest":  reflect.TypeOf(CreateEnrollmentCodeRequest{}),
	"CreateEnrollmentCodeResponse": reflect.TypeOf(CreateEnrollmentCodeResponse{}),
	"AdminDevicesResponse":         reflect.TypeOf(AdminDevicesResponse{}),
	"AdminUpdateDeviceRequest":     reflect.TypeOf(AdminUpdateDeviceRequest{}),
	"AdminCallView":                reflect.TypeOf(AdminCallView{}),
	"AdminCallsResponse":           reflect.TypeOf(AdminCallsResponse{}),
	"SMSLimits":                    reflect.TypeOf(SMSLimits{}),
	"SMSMessage":                   reflect.TypeOf(SMSMessage{}),
	"SMSMessagesResponse":          reflect.TypeOf(SMSMessagesResponse{}),
	"SMSCheckRequest":              reflect.TypeOf(SMSCheckRequest{}),
	"SendSMSRequest":               reflect.TypeOf(SendSMSRequest{}),
	"SMSMessageResponse":           reflect.TypeOf(SMSMessageResponse{}),
	"SMSSyncResponse":              reflect.TypeOf(SMSSyncResponse{}),
	"AdminSMSView":                 reflect.TypeOf(AdminSMSView{}),
	"AdminSMSResponse":             reflect.TypeOf(AdminSMSResponse{}),
	"AndroidAppRelease":            reflect.TypeOf(AndroidAppRelease{}),
	"GatewaySwitches":              reflect.TypeOf(GatewaySwitches{}),
	"GatewayReport":                reflect.TypeOf(GatewayReport{}),
	"GatewayRadio":                 reflect.TypeOf(GatewayRadio{}),
	"StatusResponse":               reflect.TypeOf(StatusResponse{}),
	"ServerHealth":                 reflect.TypeOf(ServerHealth{}),
	"LineHealth":                   reflect.TypeOf(LineHealth{}),
	"GatewayHealth":                reflect.TypeOf(GatewayHealth{}),
	"GatewayRadioBucket":           reflect.TypeOf(GatewayRadioBucket{}),
	"GatewayBattery":               reflect.TypeOf(GatewayBattery{}),
	"PhoneHealth":                  reflect.TypeOf(PhoneHealth{}),
	"GatewayStatus":                reflect.TypeOf(GatewayStatus{}),
	"GatewayInvitation":            reflect.TypeOf(GatewayInvitation{}),
	"GatewaySwitchesRequest":       reflect.TypeOf(GatewaySwitchesRequest{}),
	"GatewayManagement":            reflect.TypeOf(GatewayManagement{}),
	"GatewayManagementReport":      reflect.TypeOf(GatewayManagementReport{}),
	"GatewayManagementPatch":       reflect.TypeOf(GatewayManagementPatch{}),
	"GatewayClaim":                 reflect.TypeOf(GatewayClaim{}),
	"GatewayConfirmation":          reflect.TypeOf(GatewayConfirmation{}),
	"AISettings":                   reflect.TypeOf(AISettings{}),
	"AISettingsPatch":              reflect.TypeOf(AISettingsPatch{}),
	"AIStatus":                     reflect.TypeOf(AIStatus{}),
	"SettingsResponse":             reflect.TypeOf(SettingsResponse{}),
	"QuietHoursView":               reflect.TypeOf(QuietHoursView{}),
	"PatchSettingsRequest":         reflect.TypeOf(PatchSettingsRequest{}),
	"QuietHoursPatch":              reflect.TypeOf(QuietHoursPatch{}),
	"SettingsEvent":                reflect.TypeOf(SettingsEvent{}),
	"BatteryCare":                  reflect.TypeOf(BatteryCare{}),
	"BatteryCarePatch":             reflect.TypeOf(BatteryCarePatch{}),
	"Transcripts":                  reflect.TypeOf(Transcripts{}),
	"TranscriptsPatch":             reflect.TypeOf(TranscriptsPatch{}),
	"Receptionist":                 reflect.TypeOf(Receptionist{}),
	"ReceptionistPatch":            reflect.TypeOf(ReceptionistPatch{}),
	"TranscriptSegment":            reflect.TypeOf(TranscriptSegment{}),
	"Vocabulary":                   reflect.TypeOf(Vocabulary{}),
	"PutVocabularyRequest":         reflect.TypeOf(PutVocabularyRequest{}),
	"TranscriptPatchRequest":       reflect.TypeOf(TranscriptPatchRequest{}),
	"TranscriptResponse":           reflect.TypeOf(TranscriptResponse{}),
	"TranscriptEvent":              reflect.TypeOf(TranscriptEvent{}),
	"PhoneView":                    reflect.TypeOf(PhoneView{}),
	"DevicesResponse":              reflect.TypeOf(DevicesResponse{}),
	"UpdateDeviceRequest":          reflect.TypeOf(UpdateDeviceRequest{}),
	"AppEnrollmentCodeRequest":     reflect.TypeOf(AppEnrollmentCodeRequest{}),
	"CallAssistant":                reflect.TypeOf(CallAssistant{}),
	"AssistantScreening":           reflect.TypeOf(AssistantScreening{}),
	"HistoryAssistant":             reflect.TypeOf(HistoryAssistant{}),
	"AssistantMessage":             reflect.TypeOf(AssistantMessage{}),
	"ReceptionistView":             reflect.TypeOf(ReceptionistView{}),
	"AssistantRequest":             reflect.TypeOf(AssistantRequest{}),
	"RingRequest":                  reflect.TypeOf(RingRequest{}),
	"AssistantResponse":            reflect.TypeOf(AssistantResponse{}),
	"TranscribeRequest":            reflect.TypeOf(TranscribeRequest{}),
	"TranscribeResponse":           reflect.TypeOf(TranscribeResponse{}),
	"LiveSegment":                  reflect.TypeOf(LiveSegment{}),
	"LiveTranscript":               reflect.TypeOf(LiveTranscript{}),
	"LiveTranscriptEvent":          reflect.TypeOf(LiveTranscriptEvent{}),
	// The server's own pages and the assistant's voices.
	"ActivityEvent":           reflect.TypeOf(ActivityEvent{}),
	"ActivityResponse":        reflect.TypeOf(ActivityResponse{}),
	"RestartRequest":          reflect.TypeOf(RestartRequest{}),
	"RestartResponse":         reflect.TypeOf(RestartResponse{}),
	"Release":                 reflect.TypeOf(Release{}),
	"ReleasesResponse":        reflect.TypeOf(ReleasesResponse{}),
	"Backup":                  reflect.TypeOf(Backup{}),
	"BackupsResponse":         reflect.TypeOf(BackupsResponse{}),
	"ReceptionistVoice":       reflect.TypeOf(ReceptionistVoice{}),
	"AssistantVoicesResponse": reflect.TypeOf(AssistantVoicesResponse{}),
	// WhatsApp (whatsapp.go).
	"WhatsAppStatus":             reflect.TypeOf(WhatsAppStatus{}),
	"WhatsAppAccount":            reflect.TypeOf(WhatsAppAccount{}),
	"WhatsAppLimits":             reflect.TypeOf(WhatsAppLimits{}),
	"WhatsAppSettingsPatch":      reflect.TypeOf(WhatsAppSettingsPatch{}),
	"WhatsAppLinkCode":           reflect.TypeOf(WhatsAppLinkCode{}),
	"WhatsAppUnlinkRequest":      reflect.TypeOf(WhatsAppUnlinkRequest{}),
	"WhatsAppUnlinkResponse":     reflect.TypeOf(WhatsAppUnlinkResponse{}),
	"WhatsAppChat":               reflect.TypeOf(WhatsAppChat{}),
	"WhatsAppChatsResponse":      reflect.TypeOf(WhatsAppChatsResponse{}),
	"WhatsAppChatResponse":       reflect.TypeOf(WhatsAppChatResponse{}),
	"WhatsAppSender":             reflect.TypeOf(WhatsAppSender{}),
	"WhatsAppMessage":            reflect.TypeOf(WhatsAppMessage{}),
	"WhatsAppMessagesResponse":   reflect.TypeOf(WhatsAppMessagesResponse{}),
	"WhatsAppMessageResponse":    reflect.TypeOf(WhatsAppMessageResponse{}),
	"WhatsAppPhoto":              reflect.TypeOf(WhatsAppPhoto{}),
	"SendWhatsAppPhotoRequest":   reflect.TypeOf(SendWhatsAppPhotoRequest{}),
	"WhatsAppSuggestionsRequest": reflect.TypeOf(WhatsAppSuggestionsRequest{}),
	"WhatsAppSuggestions":        reflect.TypeOf(WhatsAppSuggestions{}),
	"SendWhatsAppRequest":        reflect.TypeOf(SendWhatsAppTextRequest{}),
	"WhatsAppReadRequest":        reflect.TypeOf(WhatsAppReadRequest{}),
	"WhatsAppTypingRequest":      reflect.TypeOf(WhatsAppTypingRequest{}),
	"WhatsAppTypingEvent":        reflect.TypeOf(WhatsAppTypingEvent{}),
	"WhatsAppSearchRequest":      reflect.TypeOf(WhatsAppSearchRequest{}),
	"WhatsAppSearchHit":          reflect.TypeOf(WhatsAppSearchHit{}),
	"WhatsAppSearchResponse":     reflect.TypeOf(WhatsAppSearchResponse{}),
	"WhatsAppLookupRequest":      reflect.TypeOf(WhatsAppLookupRequest{}),
	"WhatsAppLookupResponse":     reflect.TypeOf(WhatsAppLookupResponse{}),
	"WhatsAppChanges":            reflect.TypeOf(WhatsAppChanges{}),
	"WhatsAppEvent":              reflect.TypeOf(WhatsAppEvent{}),
}

// enumSchemas maps OpenAPI string enums to the Go value lists.
func enumSchemas() map[string][]string {
	return map[string][]string{
		// Remote control of the Link Gateway (gateway_remote.go).
		"GatewayCommandKind":    stringsOf(AllGatewayCommandKinds),
		"GatewayCommandState":   stringsOf(AllGatewayCommandStates),
		"GatewayCommandOutcome": stringsOf(AllGatewayCommandOutcomes),

		"Direction":              stringsOf(AllDirections),
		"CallState":              stringsOf(AllCallStates),
		"EndReason":              stringsOf(AllEndReasons),
		"DeviceCallState":        stringsOf(AllDeviceCallStates),
		"Platform":               stringsOf(AllPlatforms),
		"PushProvider":           stringsOf(AllPushProviders),
		"APNsEnvironment":        stringsOf(AllAPNsEnvironments),
		"Presentation":           stringsOf(AllPresentations),
		"PushKind":               stringsOf(AllPushKinds),
		"PushEndReason":          stringsOf(AllPushEndReasons),
		"LineIssue":              stringsOf(AllLineIssues),
		"LineStatus":             stringsOf(AllLineStatuses),
		"EventType":              stringsOf(AllEventTypes),
		"ErrorCode":              stringsOf(AllErrorCodes),
		"HistoryOutcome":         stringsOf(AllHistoryOutcomes),
		"SMSStatus":              stringsOf(AllSMSStatuses),
		"SMSAvailability":        stringsOf(AllSMSAvailabilities),
		"DeletedKind":            stringsOf(AllDeletedKinds),
		"GatewayState":           stringsOf(AllGatewayStates),
		"GatewayRouteState":      stringsOf(AllGatewayRouteStates),
		"GatewaySelection":       stringsOf(AllGatewaySelections),
		"GatewaySignal":          stringsOf(AllGatewaySignals),
		"GatewayChange":          stringsOf(AllGatewayChanges),
		"GatewayService":         stringsOf(AllGatewayServices),
		"GatewayRAT":             stringsOf(AllGatewayRATs),
		"GatewayCharge":          stringsOf(AllGatewayCharges),
		"GatewayManagementState": stringsOf(AllGatewayManagementStates),
		"GatewayDisplayState":    stringsOf(AllGatewayDisplayStates),
		"GatewayPowerState":      stringsOf(AllGatewayPowerStates),
		"LineRoute":              stringsOf(AllLineRoutes),
		"LineRegistration":       stringsOf(AllLineRegistrations),
		"QuietHoursMode":         stringsOf(AllQuietHoursModes),
		"ServerChange":           stringsOf(AllServerChanges),
		"GatewayBatteryHealth":   stringsOf(AllGatewayBatteryHealths),
		"GatewayBatteryCare":     stringsOf(AllGatewayBatteryCares),
		"TranscriptState":        stringsOf(AllTranscriptStates),
		"TranscriptSpeaker":      stringsOf(AllTranscriptSpeakers),
		"AssistantOutcome":       stringsOf(AllAssistantOutcomes),
		"ActivityKind":           stringsOf(AllActivityKinds),
		"RestartTarget":          stringsOf(AllRestartTargets),
		"BackupOutcome":          stringsOf(AllBackupOutcomes),
		"ActivityOutcome":        stringsOf(AllActivityOutcomes),
		// WhatsApp (whatsapp.go).
		"WhatsAppState":         stringsOf(AllWhatsAppStates),
		"WhatsAppChatKind":      stringsOf(AllWhatsAppChatKinds),
		"WhatsAppMessageKind":   stringsOf(AllWhatsAppMessageKinds),
		"WhatsAppMessageStatus": stringsOf(AllWhatsAppMessageStatuses),
		"WhatsAppFailure":       stringsOf(AllWhatsAppFailures),
		"WhatsAppOrigin":        stringsOf(AllWhatsAppOrigins),
		"WhatsAppTypingState":   stringsOf(AllWhatsAppTypingStates),
		"WhatsAppEventKind":     stringsOf(AllWhatsAppEventKinds),
	}
}

func stringsOf[T ~string](in []T) []string {
	out := make([]string, len(in))
	for i, v := range in {
		out[i] = string(v)
	}
	return out
}

// enumGoTypes maps Go named string types to their enum schema.
var enumGoTypes = map[reflect.Type]string{
	// Remote control of the Link Gateway (gateway_remote.go).
	reflect.TypeOf(GatewayCommandKind("")):    "GatewayCommandKind",
	reflect.TypeOf(GatewayCommandState("")):   "GatewayCommandState",
	reflect.TypeOf(GatewayCommandOutcome("")): "GatewayCommandOutcome",

	reflect.TypeOf(Direction("")):              "Direction",
	reflect.TypeOf(CallState("")):              "CallState",
	reflect.TypeOf(EndReason("")):              "EndReason",
	reflect.TypeOf(DeviceCallState("")):        "DeviceCallState",
	reflect.TypeOf(Platform("")):               "Platform",
	reflect.TypeOf(PushProvider("")):           "PushProvider",
	reflect.TypeOf(APNsEnvironment("")):        "APNsEnvironment",
	reflect.TypeOf(Presentation("")):           "Presentation",
	reflect.TypeOf(PushKind("")):               "PushKind",
	reflect.TypeOf(PushEndReason("")):          "PushEndReason",
	reflect.TypeOf(LineIssue("")):              "LineIssue",
	reflect.TypeOf(LineStatus("")):             "LineStatus",
	reflect.TypeOf(ErrorCode("")):              "ErrorCode",
	reflect.TypeOf(HistoryOutcome("")):         "HistoryOutcome",
	reflect.TypeOf(SMSStatus("")):              "SMSStatus",
	reflect.TypeOf(SMSAvailability("")):        "SMSAvailability",
	reflect.TypeOf(DeletedKind("")):            "DeletedKind",
	reflect.TypeOf(GatewayState("")):           "GatewayState",
	reflect.TypeOf(GatewayRouteState("")):      "GatewayRouteState",
	reflect.TypeOf(GatewayChange("")):          "GatewayChange",
	reflect.TypeOf(GatewaySelection("")):       "GatewaySelection",
	reflect.TypeOf(GatewaySignal("")):          "GatewaySignal",
	reflect.TypeOf(GatewayService("")):         "GatewayService",
	reflect.TypeOf(GatewayRAT("")):             "GatewayRAT",
	reflect.TypeOf(GatewayCharge("")):          "GatewayCharge",
	reflect.TypeOf(GatewayManagementState("")): "GatewayManagementState",
	reflect.TypeOf(GatewayDisplayState("")):    "GatewayDisplayState",
	reflect.TypeOf(GatewayPowerState("")):      "GatewayPowerState",
	reflect.TypeOf(LineRoute("")):              "LineRoute",
	reflect.TypeOf(LineRegistration("")):       "LineRegistration",
	reflect.TypeOf(QuietHoursMode("")):         "QuietHoursMode",
	reflect.TypeOf(ServerChange("")):           "ServerChange",
	reflect.TypeOf(GatewayBatteryHealth("")):   "GatewayBatteryHealth",
	reflect.TypeOf(GatewayBatteryCare("")):     "GatewayBatteryCare",
	reflect.TypeOf(TranscriptState("")):        "TranscriptState",
	reflect.TypeOf(TranscriptSpeaker("")):      "TranscriptSpeaker",
	reflect.TypeOf(AssistantOutcome("")):       "AssistantOutcome",
	reflect.TypeOf(ActivityKind("")):           "ActivityKind",
	reflect.TypeOf(RestartTarget("")):          "RestartTarget",
	reflect.TypeOf(BackupOutcome("")):          "BackupOutcome",
	reflect.TypeOf(ActivityOutcome("")):        "ActivityOutcome",
	// WhatsApp (whatsapp.go).
	reflect.TypeOf(WhatsAppState("")):         "WhatsAppState",
	reflect.TypeOf(WhatsAppChatKind("")):      "WhatsAppChatKind",
	reflect.TypeOf(WhatsAppMessageKind("")):   "WhatsAppMessageKind",
	reflect.TypeOf(WhatsAppMessageStatus("")): "WhatsAppMessageStatus",
	reflect.TypeOf(WhatsAppFailure("")):       "WhatsAppFailure",
	reflect.TypeOf(WhatsAppOrigin("")):        "WhatsAppOrigin",
	reflect.TypeOf(WhatsAppTypingState("")):   "WhatsAppTypingState",
	reflect.TypeOf(WhatsAppEventKind("")):     "WhatsAppEventKind",
}

func TestOpenAPIEnumsMatchGo(t *testing.T) {
	doc := loadOpenAPI(t)
	for name, want := range enumSchemas() {
		s := doc.Components.Schemas[name]
		if s == nil {
			t.Errorf("schema %s missing", name)
			continue
		}
		var got []string
		for _, v := range s.Enum {
			got = append(got, v.(string))
		}
		if !reflect.DeepEqual(got, want) {
			t.Errorf("enum %s: openapi %v, go %v", name, got, want)
		}
	}
}

func TestOpenAPISchemasMatchGoTypes(t *testing.T) {
	doc := loadOpenAPI(t)
	enums := enumSchemas()
	for name, s := range doc.Components.Schemas {
		if _, isEnum := enums[name]; isEnum || name == "FCMData" || name == "APNsAlertPayload" {
			continue
		}
		if _, ok := schemaTypes[name]; !ok {
			t.Errorf("schema %s has no Go type in schemaTypes", name)
		}
		_ = s
	}
	for name, typ := range schemaTypes {
		s := doc.Components.Schemas[name]
		if s == nil {
			t.Errorf("Go type %s has no schema", name)
			continue
		}
		if s.AddProps == nil || *s.AddProps {
			t.Errorf("%s: additionalProperties must be false", name)
		}
		compareStruct(t, name, s, typ)
	}
}

func compareStruct(t *testing.T, name string, s *oaSchema, typ reflect.Type) {
	t.Helper()
	goFields := map[string]reflect.StructField{}
	var goRequired []string
	for i := 0; i < typ.NumField(); i++ {
		f := typ.Field(i)
		tag := f.Tag.Get("json")
		jsonName, opts, _ := strings.Cut(tag, ",")
		if jsonName == "" || jsonName == "-" {
			t.Errorf("%s.%s: missing json tag", name, f.Name)
			continue
		}
		goFields[jsonName] = f
		if !strings.Contains(opts, "omitempty") {
			goRequired = append(goRequired, jsonName)
		}
	}
	for prop := range s.Properties {
		if _, ok := goFields[prop]; !ok {
			t.Errorf("%s: openapi property %q not in Go type", name, prop)
		}
	}
	for jsonName, f := range goFields {
		p, ok := s.Properties[jsonName]
		if !ok {
			t.Errorf("%s: Go field %q not in openapi", name, jsonName)
			continue
		}
		compareFieldType(t, name+"."+jsonName, p, f.Type)
	}
	sort.Strings(goRequired)
	req := append([]string(nil), s.Required...)
	sort.Strings(req)
	if !reflect.DeepEqual(goRequired, req) && !(len(goRequired) == 0 && len(req) == 0) {
		t.Errorf("%s: required openapi %v, Go (no omitempty) %v", name, req, goRequired)
	}
}

func compareFieldType(t *testing.T, where string, p *oaSchema, ft reflect.Type) {
	t.Helper()
	if len(p.AnyOf) > 0 {
		// A nullable object: {"anyOf": [{"$ref": …}, {"type": "null"}]},
		// only for a pointer field without omitempty.
		if len(p.AnyOf) != 2 || p.AnyOf[1].Type != "null" || ft.Kind() != reflect.Pointer {
			t.Errorf("%s: anyOf must be [schema, null] on a pointer", where)
			return
		}
		p = p.AnyOf[0]
	}
	if ft.Kind() == reflect.Pointer {
		ft = ft.Elem()
	}
	if enumName, ok := enumGoTypes[ft]; ok {
		if p.Ref != "#/components/schemas/"+enumName {
			t.Errorf("%s: want $ref to %s, got %q", where, enumName, p.Ref)
		}
		return
	}
	switch {
	case ft == reflect.TypeOf(time.Time{}):
		if p.Type != "string" || p.Format != "date-time" {
			t.Errorf("%s: time.Time must be string/date-time", where)
		}
	case ft == reflect.TypeOf(CallID("")) || ft == reflect.TypeOf(DeviceID("")) || ft == reflect.TypeOf(MessageID("")):
		if p.Type != "string" || p.Format != "uuid" {
			t.Errorf("%s: id must be string/uuid", where)
		}
	case ft.Kind() == reflect.String:
		if p.Type != "string" {
			t.Errorf("%s: want string, got %q", where, p.Type)
		}
	case ft.Kind() == reflect.Int || ft.Kind() == reflect.Int64:
		if p.Type != "integer" {
			t.Errorf("%s: want integer, got %q", where, p.Type)
		}
	case ft.Kind() == reflect.Bool:
		if p.Type != "boolean" {
			t.Errorf("%s: want boolean, got %q", where, p.Type)
		}
	case ft.Kind() == reflect.Slice && ft.Elem().Kind() == reflect.Uint8:
		if p.Type != "string" || p.Format != "byte" {
			t.Errorf("%s: []byte must be string/byte", where)
		}
	case ft.Kind() == reflect.Slice:
		if p.Type != "array" || p.Items == nil {
			t.Errorf("%s: want array", where)
			return
		}
		compareFieldType(t, where+"[]", p.Items, ft.Elem())
	case ft.Kind() == reflect.Struct:
		var want string
		for n, typ := range schemaTypes {
			if typ == ft {
				want = n
			}
		}
		if want == "" || p.Ref != "#/components/schemas/"+want {
			t.Errorf("%s: want $ref to schema of %s, got %q", where, ft.Name(), p.Ref)
		}
	default:
		t.Errorf("%s: unhandled Go kind %s", where, ft.Kind())
	}
}

func TestOpenAPIPathsMatchGo(t *testing.T) {
	doc := loadOpenAPI(t)
	var got, want []string
	for p := range doc.Paths {
		got = append(got, p)
	}
	want = append(want, DevicePaths...)
	want = append(want, AdminPaths...)
	sort.Strings(got)
	sort.Strings(want)
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("openapi paths %v\nGo paths %v", got, want)
	}
}

// TestOpenAPIErrorStatusesMatchGo checks every error code an OpenAPI
// response lists is returned with that HTTP status by ErrorCode.HTTPStatus,
// and that every code is documented on at least one operation.
func TestOpenAPIErrorStatusesMatchGo(t *testing.T) {
	doc := loadOpenAPI(t)
	documented := map[ErrorCode]bool{}
	for path, ops := range doc.Paths {
		for method, raw := range ops {
			var op struct {
				Responses map[string]struct {
					Description string `json:"description"`
				} `json:"responses"`
			}
			if err := json.Unmarshal(raw, &op); err != nil {
				t.Fatal(err)
			}
			for status, r := range op.Responses {
				_, list, ok := strings.Cut(r.Description, "Codes: ")
				if !ok {
					continue
				}
				code, _ := strconv.Atoi(status)
				for _, c := range strings.Split(strings.TrimSuffix(list, "."), ", ") {
					ec := ErrorCode(c)
					documented[ec] = true
					if !containsValue(AllErrorCodes, ec) {
						t.Errorf("%s %s: unknown code %q", method, path, c)
					} else if ec.HTTPStatus() != code {
						t.Errorf("%s %s: %s listed under %d, HTTPStatus() is %d", method, path, c, code, ec.HTTPStatus())
					}
				}
			}
		}
	}
	// Codes any endpoint may return are described in the prose contract only.
	generic := map[ErrorCode]bool{ErrBadRequest: true, ErrPayloadTooLarge: true, ErrMethodNotAllowed: true, ErrInternal: true}
	for _, c := range AllErrorCodes {
		if !documented[c] && !generic[c] {
			t.Errorf("error code %s is not listed on any operation", c)
		}
	}
}

// TestOpenAPIPushEncodingsMatchPushMessage: FCMData has the PushMessage
// fields (as strings), and APNsAlertPayload the PushMessage fields other
// than caller plus "aps", like APNsAlertBody.
func TestOpenAPIPushEncodingsMatchPushMessage(t *testing.T) {
	doc := loadOpenAPI(t)
	names := func(s *oaSchema) []string {
		var out []string
		for k := range s.Properties {
			out = append(out, k)
		}
		sort.Strings(out)
		return out
	}
	pm := names(doc.Components.Schemas["PushMessage"])
	if got := names(doc.Components.Schemas["FCMData"]); !reflect.DeepEqual(got, pm) {
		t.Errorf("FCMData properties %v, PushMessage %v", got, pm)
	}
	var want []string
	for _, k := range pm {
		if k != "caller" && k != "screened" && k != "ring" { // call.incoming only: never in an alert push
			want = append(want, k)
		}
	}
	want = append(want, "aps")
	sort.Strings(want)
	alert := doc.Components.Schemas["APNsAlertPayload"]
	if alert == nil || alert.AddProps == nil || *alert.AddProps {
		t.Fatal("APNsAlertPayload missing or open")
	}
	if got := names(alert); !reflect.DeepEqual(got, want) {
		t.Errorf("APNsAlertPayload properties %v, want %v", got, want)
	}
	aps := alert.Properties["aps"]
	if got := names(aps); !reflect.DeepEqual(got, []string{"alert", "sound", "thread-id"}) {
		t.Errorf("aps properties %v", got)
	}
}
