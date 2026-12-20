package httpapi

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"

	"github.com/DigitalPals/link/server/callsvc/contract"
)

// The phone learns every address of its server (home network and
// Tailscale) from the enrollment answer and GET /v1/devices/self, over the
// pinned connection it already trusts; device lists don't carry them.
func TestServerAddressesInEnrollmentAndSelf(t *testing.T) {
	addresses := []string{"https://10.42.0.40:8443", "https://100.101.102.103:8443", "https://demo-pbx.tail1234.ts.net:8443"}
	_, devH, admH := setupHTTPTest(t, WithServerAddresses(addresses))

	rec := doReq(admH, http.MethodPost, contract.PathAdminEnrollmentCodes, "", "", contract.CreateEnrollmentCodeRequest{DeviceName: "Fold"})
	var code contract.CreateEnrollmentCodeResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &code)
	rec = doReq(devH, http.MethodPost, contract.PathEnroll, "10.42.0.55:1234", "", contract.EnrollRequest{
		Code: code.Code, Platform: contract.PlatformAndroid, DeviceName: "Fold", AppVersion: "1.0.0",
	})
	if rec.Code != http.StatusCreated {
		t.Fatalf("enroll: %d %s", rec.Code, rec.Body.String())
	}
	var enr contract.EnrollResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &enr); err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(enr.Device.ServerAddresses, " "); got != strings.Join(addresses, " ") {
		t.Fatalf("enrollment server_addresses = %q", got)
	}

	// Over Tailscale too: the same answer from a 100.64/10 source.
	rec = doReq(devH, http.MethodGet, contract.PathDeviceSelf, "100.101.102.200:4000", enr.Credentials.APIToken, nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("self: %d %s", rec.Code, rec.Body.String())
	}
	var self contract.DeviceView
	if err := json.Unmarshal(rec.Body.Bytes(), &self); err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(self.ServerAddresses, " "); got != strings.Join(addresses, " ") {
		t.Fatalf("self server_addresses = %q", got)
	}

	rec = doReq(devH, http.MethodGet, contract.PathDevices, "10.42.0.55:1234", enr.Credentials.APIToken, nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("devices: %d %s", rec.Code, rec.Body.String())
	}
	if strings.Contains(rec.Body.String(), "server_addresses") {
		t.Fatalf("device list carries server_addresses: %s", rec.Body.String())
	}
}

// Without the option (an older setup) the field is left out, as from an
// older server.
func TestServerAddressesAbsentWithoutOption(t *testing.T) {
	_, devH, admH := setupHTTPTest(t)
	rec := doReq(admH, http.MethodPost, contract.PathAdminEnrollmentCodes, "", "", contract.CreateEnrollmentCodeRequest{DeviceName: "Fold"})
	var code contract.CreateEnrollmentCodeResponse
	_ = json.Unmarshal(rec.Body.Bytes(), &code)
	rec = doReq(devH, http.MethodPost, contract.PathEnroll, "10.42.0.55:1234", "", contract.EnrollRequest{
		Code: code.Code, Platform: contract.PlatformAndroid, DeviceName: "Fold", AppVersion: "1.0.0",
	})
	if rec.Code != http.StatusCreated || strings.Contains(rec.Body.String(), "server_addresses") {
		t.Fatalf("enroll: %d %s", rec.Code, rec.Body.String())
	}
}
