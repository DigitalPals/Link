package contract

// RingReport is one observation from a phone, including phones that never
// answer. ReceivedAtMS is its wall clock at entry, ElapsedMS is monotonic.
type RingReport struct {
	Ring         int    `json:"ring"`
	Source       string `json:"source"`
	Event        string `json:"event"`
	ReceivedAtMS int64  `json:"received_at_ms"`
	ElapsedMS    *int   `json:"elapsed_ms"`
	SoundState   string `json:"sound_state,omitempty"`
	PushPriority string `json:"push_priority,omitempty"`
}

// AdminRingAttempt is made before dispatch. An empty Reports array means
// there is no evidence from the phone, even when the provider accepted a push.
type AdminRingAttempt struct {
	ProviderResult string       `json:"provider_result,omitempty"`
	ProviderAtMS   int64        `json:"provider_at_ms,omitempty"`
	DeviceID       DeviceID     `json:"device_id"`
	Ring           int          `json:"ring"`
	OfferedAtMS    int64        `json:"offered_at_ms"`
	Reports        []RingReport `json:"reports"`
}

func (r RingReport) Validate(platform Platform) *FieldError {
	if r.Ring < 1 {
		return fieldErr(ErrInvalidField, "ring")
	}
	if r.Source != "push" && r.Source != "view" {
		return fieldErr(ErrInvalidField, "source")
	}
	if r.ReceivedAtMS <= 0 || r.ReceivedAtMS > 253402300799999 {
		return fieldErr(ErrInvalidField, "received_at_ms")
	}
	if r.ElapsedMS == nil || *r.ElapsedMS < 0 || *r.ElapsedMS > 300000 {
		return fieldErr(ErrInvalidField, "elapsed_ms")
	}
	if r.SoundState != "" {
		if platform != PlatformAndroid || (r.Event != "notification_accepted" && r.Event != "notification_failed") {
			return fieldErr(ErrInvalidField, "sound_state")
		}
		switch r.SoundState {
		case "channel_off", "channel_silent", "dnd", "vibrate", "silent", "volume_zero", "normal":
		default:
			return fieldErr(ErrInvalidField, "sound_state")
		}
	}
	if r.PushPriority != "" && (platform != PlatformAndroid || r.Source != "push" || r.Event != "received" || (r.PushPriority != "normal" && r.PushPriority != "high")) {
		return fieldErr(ErrInvalidField, "push_priority")
	}
	switch r.Event {
	case "received", "skipped", "expired":
		return nil
	case "notification_accepted", "notification_failed", "telecom_accepted", "telecom_failed":
		if platform == PlatformAndroid {
			return nil
		}
	case "callkit_shown", "callkit_refused", "callkit_duplicate", "callkit_dnd", "callkit_blocked":
		if platform == PlatformIOS {
			return nil
		}
	}
	return fieldErr(ErrInvalidField, "event")
}
