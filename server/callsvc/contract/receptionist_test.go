package contract

import (
	"bytes"
	"encoding/json"
	"os"
	"testing"
)

// receptionistVectorsFile holds the MergeReceptionist and
// ReceptionistNotice vectors. The Kotlin and Swift ports read its
// patch_cases.
const receptionistVectorsFile = "testdata/receptionist_rules.json"

type receptionistPatchCase struct {
	About  string                 `json:"about"`
	Stored Receptionist           `json:"stored"`
	Patch  *ReceptionistPatch     `json:"patch"`
	Want   *Receptionist          `json:"want"`
	Error  *favouritesVectorError `json:"error"`
	Notice *ServerChange          `json:"notice"`
}

func TestReceptionistPatchRules(t *testing.T) {
	b, err := os.ReadFile(receptionistVectorsFile)
	if err != nil {
		t.Fatal(err)
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var file struct {
		Description string                  `json:"description"`
		PatchCases  []receptionistPatchCase `json:"patch_cases"`
	}
	if err := dec.Decode(&file); err != nil || file.Description == "" {
		t.Fatalf("%s: %v", receptionistVectorsFile, err)
	}
	fields := map[string]bool{}
	notices := map[ServerChange]bool{}
	seen := map[string]bool{}
	for _, v := range file.PatchCases {
		if v.About == "" || seen[v.About] {
			t.Errorf("vector %q: about missing or repeated", v.About)
		}
		seen[v.About] = true
		if (v.Want == nil) == (v.Error == nil) {
			t.Errorf("%s: needs exactly one of \"want\" and \"error\"", v.About)
			continue
		}
		if !v.Stored.Valid() {
			t.Errorf("%s: the stored group %+v is not one the server could hold", v.About, v.Stored)
		}
		got, fe := MergeReceptionist(v.Stored, v.Patch)
		if v.Error != nil {
			fields[v.Error.Field] = true
			if v.Error.Status != 422 || v.Error.Code != ErrInvalidField || v.Error.Code.HTTPStatus() != v.Error.Status {
				t.Errorf("%s: error %+v is not a 422 invalid_field", v.About, *v.Error)
			}
			if fe == nil || fe.Code != v.Error.Code || fe.Field != v.Error.Field {
				t.Errorf("%s: MergeReceptionist = %+v, %v; want %s on %s", v.About, got, fe, v.Error.Code, v.Error.Field)
			}
			if v.Notice != nil {
				t.Errorf("%s: a refused patch has a notice", v.About)
			}
			// The same patch inside a whole request fails the same way.
			if v.Patch != nil {
				version := int64(1)
				stored := DefaultSettings()
				stored.Receptionist = v.Stored
				if _, fe := MergeSettings(stored, PatchSettingsRequest{Version: &version, Receptionist: v.Patch}); fe == nil || fe.Field != v.Error.Field {
					t.Errorf("%s: MergeSettings gave %v", v.About, fe)
				}
			}
			continue
		}
		if fe != nil || got != *v.Want || !got.Valid() {
			t.Errorf("%s: MergeReceptionist = %+v, %v; want %+v", v.About, got, fe, *v.Want)
			continue
		}
		want := ServerChange("")
		if v.Notice != nil {
			want = *v.Notice
			notices[want] = true
		}
		if n := ReceptionistNotice(v.Stored, got); n != want {
			t.Errorf("%s: ReceptionistNotice = %q, want %q", v.About, n, want)
		}
		if n := ReceptionistNotice(got, got); n != "" {
			t.Errorf("%s: no change gave notice %q", v.About, n)
		}
	}
	if len(file.PatchCases) < 15 {
		t.Errorf("%d patch vectors: the file lost coverage", len(file.PatchCases))
	}
	for _, f := range []string{ReceptionistField, ReceptionistAnswerAfterSField, ReceptionistVoiceField} {
		if !fields[f] {
			t.Errorf("no vector for field %s", f)
		}
	}
	for _, c := range []ServerChange{ServerChangeReceptionistOn, ServerChangeReceptionistOff} {
		if !notices[c] {
			t.Errorf("no vector gives notice %s", c)
		}
	}
}

func TestReceptionistRules(t *testing.T) {
	if d := DefaultReceptionist(); !d.Valid() || d.Enabled || d.AnswerAfterS != 15 || !d.DuringQuietHours || d.Voice != "cedar" {
		t.Errorf("default %+v", d)
	}
	if DefaultSettings().Receptionist != DefaultReceptionist() {
		t.Error("the settings must start with the default receptionist")
	}
	var valid []int
	for s := -5; s <= 40; s++ {
		if ReceptionistAnswerAfterValid(s) {
			valid = append(valid, s)
		}
	}
	if want := []int{10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20}; !equalInts(valid, want) {
		t.Errorf("valid delays %v, want %v", valid, want)
	}
	// The voices: the default first, every id once and valid, and a stored
	// group needs one of them.
	if r := (AssistantVoicesResponse{Voices: ReceptionistVoices}); r.Validate() != nil || ReceptionistVoices[0].ID != DefaultReceptionistVoice {
		t.Errorf("voices %+v", ReceptionistVoices)
	}
	for _, id := range []string{"", "cedar ", "CEDAR", "nl-nl-other"} {
		if ReceptionistVoiceValid(id) {
			t.Errorf("voice %q valid", id)
		}
		if r := (Receptionist{AnswerAfterS: 15, Voice: id}); r.Valid() {
			t.Errorf("group with voice %q valid", id)
		}
	}
	// The JSON decode itself refuses what isn't a whole number or a bool.
	// So is a null field, of any of the five: none has an "unset". Read as
	// absent, a null alone would be a 422 and a null beside a real change
	// would let that change through. An unknown field is refused here too.
	for _, body := range []string{`{"answer_after_s":15.5}`, `{"answer_after_s":"15"}`, `{"enabled":"true"}`, `{"during_quiet_hours":1}`, `{"voice":1}`,
		`{"enabled":null}`, `{"answer_after_s":null}`, `{"during_quiet_hours":null}`, `{"voice":null}`, `{"spam_to_assistant":null}`,
		`{"enabled":true,"spam_to_assistant":null}`, `{"spam_to_assistant":false,"voice":null}`, `{"enabled":true,"spam":true}`} {
		var p ReceptionistPatch
		if json.Unmarshal([]byte(body), &p) == nil {
			t.Errorf("%s decoded", body)
		}
		var req PatchSettingsRequest
		if json.Unmarshal([]byte(`{"version":1,"receptionist":`+body+`}`), &req) == nil {
			t.Errorf("%s decoded in a request", body)
		}
	}
	// What is sent is decoded as sent; no receptionist at all stays nil.
	var p ReceptionistPatch
	if err := json.Unmarshal([]byte(`{"enabled":false,"spam_to_assistant":false}`), &p); err != nil || p.Enabled == nil || *p.Enabled ||
		p.SpamToAssistant == nil || *p.SpamToAssistant || p.AnswerAfterS != nil || p.Voice != nil || p.DuringQuietHours != nil {
		t.Errorf("decoded %+v, %v", p, err)
	}
	// A null receptionist is refused like its null fields, alone or beside
	// another group; so is a field sent twice (encoding/json would keep the
	// last one), whatever its case, also as a name encoding/json takes for
	// the same field ("ſ" for "s").
	for _, body := range []string{`{"version":1,"receptionist":null}`, `{"version":1,"quiet_hours":{"mode":"on"},"receptionist":null}`,
		`{"version":1,"receptionist":{"spam_to_assistant":null,"spam_to_assistant":false}}`,
		`{"version":1,"receptionist":{"spam_to_assistant":true,"SPAM_TO_ASSISTANT":false}}`,
		`{"version":1,"receptionist":{"spam_to_assistant":true,"ſpam_to_assistant":false}}`,
		`{"version":1,"receptionist":{"enabled":true},"receptionist":{"enabled":false}}`} {
		var req PatchSettingsRequest
		if json.Unmarshal([]byte(body), &req) == nil {
			t.Errorf("%s decoded", body)
		}
	}
	// What the apps send still decodes, and a null quiet_hours is absent as
	// before.
	var req PatchSettingsRequest
	if err := json.Unmarshal([]byte(`{"version":1,"quiet_hours":null,"receptionist":{"spam_to_assistant":false}}`), &req); err != nil ||
		req.Version == nil || *req.Version != 1 || req.QuietHours != nil || req.Receptionist == nil || *req.Receptionist.SpamToAssistant {
		t.Errorf("decoded %+v, %v", req, err)
	}
	if json.Unmarshal([]byte(`{"version":1,"quiet_hours":{"mode":"on"},"time_zone":"UTC"}`), &req) == nil {
		t.Error("an unknown field decoded")
	}
}
