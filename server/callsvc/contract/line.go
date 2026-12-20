package contract

import "time"

// ---------------------------------------------------------------------------
// Line alerts (line.status pushes)

// LineIssue is something that stops the mobile line from working through
// Link. link-callsvc watches for each one and pushes a line.status to every
// enabled phone when it goes down and when it is restored.
type LineIssue string

const (
	// LineTrunkUnregistered retains the published wire name for a missing
	// Pixel SIP contact while calls are enabled.
	LineTrunkUnregistered LineIssue = "trunk_unregistered"
	// LineAsteriskUnreachable: link-callsvc has no ARI connection to
	// Asterisk, so it cannot ring the phones.
	LineAsteriskUnreachable LineIssue = "asterisk_unreachable"
	// LineSMSUnavailable: Link cannot exchange texts with the Pixel.
	// Never raised for unconfigured or unsupported SMS.
	LineSMSUnavailable LineIssue = "sms_unavailable"
	// LineGatewayNoService: a Gateway is paired and its fresh reports say
	// its SIM has no mobile service (radio.service out, emergency or off),
	// so calls to the number can't reach the Pixel. Never raised while no
	// Gateway is paired, or while its reports have stopped or carry no
	// radio: other checks cover those. A service Android reports as unknown
	// counts as no answer, not as bad.
	LineGatewayNoService LineIssue = "gateway_no_service"
)

// AllLineIssues lists every LineIssue, in the order health reports them.
var AllLineIssues = []LineIssue{LineTrunkUnregistered, LineAsteriskUnreachable, LineSMSUnavailable, LineGatewayNoService}

// LineStatus is the transition a line.status push announces.
type LineStatus string

const (
	LineDown     LineStatus = "down"
	LineRestored LineStatus = "restored"
)

// AllLineStatuses lists every LineStatus.
var AllLineStatuses = []LineStatus{LineDown, LineRestored}

// Line watch defaults (configurable in link-callsvc).
const (
	// LineCheckInterval is how often the line is checked.
	LineCheckInterval = 30 * time.Second
	// LineDownAfter is how long an issue must be seen continuously before
	// it is announced down.
	LineDownAfter = 3 * time.Minute
	// LineRestoredAfter is how long an issue that was announced down must be
	// seen gone, continuously, before it is announced restored.
	LineRestoredAfter = time.Minute
	// LinePushTTL is how long a line.status push may wait for an offline
	// phone (its expires_at is sent + LinePushTTL).
	LinePushTTL = time.Hour
)

// LineAlertText is the notification text for a line.status push: the server
// puts it in the APNs alert, and the Android app shows the same words for
// the FCM data push. Both apps must keep these strings identical.
func LineAlertText(issue LineIssue, status LineStatus) (title, body string) {
	switch status {
	case LineDown:
		switch issue {
		case LineTrunkUnregistered:
			return "Calls can't reach you", "The Gateway isn't connected to Link for calls. Calls to your mobile number won't ring your phones."
		case LineAsteriskUnreachable:
			return "Calls can't reach you", "The call service lost Asterisk. Calls won't ring your phones."
		case LineSMSUnavailable:
			return "Texts aren't working", "Link can't send or receive texts through the Pixel."
		case LineGatewayNoService:
			return "Calls can't reach you", "The Pixel has no mobile signal. Calls to your number go to voicemail."
		}
	case LineRestored:
		switch issue {
		case LineTrunkUnregistered:
			return "Pixel reconnected for calls", "The Pixel is connected to Link for calls again."
		case LineAsteriskUnreachable:
			return "Asterisk reconnected", "The call service reaches Asterisk again."
		case LineSMSUnavailable:
			return "Texts work again", "Link can send and receive texts again."
		case LineGatewayNoService:
			return "Mobile signal restored", "The Pixel has mobile signal again."
		}
	}
	return "", ""
}

// SMSAlertTitle and SMSAlertBody are the APNs alert of an sms.received push
// to an iPhone: never the sender or the text.
const (
	SMSAlertTitle = "New message"
	SMSAlertBody  = "Open Link to read it."
)
