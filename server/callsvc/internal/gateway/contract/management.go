package contract

import client "github.com/DigitalPals/link/server/callsvc/contract"

// Pixel device management on the private Gateway wire: Link sends the pairing's
// management preferences in the challenge only when the poll's
// Link-Gateway-Reads header lists ReadsManagement (and never for a legacy
// pairing), and advertises AcceptsManagement in Link-Gateway-Accepts so the
// Pixel can append its management report last in the report, after missed.
// Fixed words, booleans, revision hex and bounded numbers only; never affects
// call or SMS route eligibility.

const (
	// ReadsManagement covers Challenge.Management.
	ReadsManagement = "management"
	// AcceptsManagement covers Report.Management.
	AcceptsManagement = "management"
)

// Management is the challenge's last optional field, after command, only for a
// non-legacy pairing whose poll listed ReadsManagement.
type Management struct {
	Revision string `json:"revision"`
	Silent   bool   `json:"silent"`
	Screen   bool   `json:"screen"`
	Media    bool   `json:"media"`
	Reapply  bool   `json:"reapply,omitempty"`
}

func (m *Management) valid() bool {
	return m == nil || client.GatewayManagementRevision(m.Revision)
}

// ManagementReport is the report's last optional field, after missed, only for
// a Link whose poll answer listed AcceptsManagement. Its schema and key order
// match client.GatewayManagementReport exactly.
type ManagementReport client.GatewayManagementReport

// Client converts the wire management report to the device API type, cloning
// optional pointer fields so callers cannot mutate the retained report.
func (m *ManagementReport) Client() *client.GatewayManagementReport {
	if m == nil {
		return nil
	}
	out := client.GatewayManagementReport(*m)
	if m.TempDeciC != nil {
		v := *m.TempDeciC
		out.TempDeciC = &v
	}
	return &out
}

func (m *ManagementReport) valid() bool {
	return m == nil || client.GatewayManagementReport(*m).Validate() == nil
}
