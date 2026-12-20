package contract

import "testing"

// The Pixel requires byte-for-byte canonical fields in declaration order.
func TestPixelManagementSharedMessages(t *testing.T) {
	message[Challenge](t, "challenge-management")
	message[Report](t, "report-management")
}
