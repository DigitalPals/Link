package contract

// CallQuality is the owner's numeric media summary. Pointers distinguish
// mandatory zero counters from missing fields. No free text or addresses.
type CallQuality struct {
	Codec          string `json:"codec"`
	End            string `json:"end"`
	RxLossPct      *int   `json:"rx_loss_pct"`
	TxLossPct      *int   `json:"tx_loss_pct"`
	RxJitterMs     *int   `json:"rx_jitter_ms"`
	TxJitterMs     *int   `json:"tx_jitter_ms"`
	JitterBufferMs *int   `json:"jitter_buffer_ms"`
	RTTMs          *int   `json:"rtt_ms"`
	LostPackets    *int   `json:"lost_packets"`
	LatePackets    *int   `json:"late_packets"`
	RouteChanges   *int   `json:"route_changes"`
	NetworkChanges *int   `json:"network_changes"`
}

func (q CallQuality) Validate() *FieldError {
	switch q.Codec {
	case "opus", "g722", "pcma", "unknown":
	default:
		return fieldErr(ErrInvalidField, "codec")
	}
	switch q.End {
	case "normal", "network", "audio", "unknown":
	default:
		return fieldErr(ErrInvalidField, "end")
	}
	for _, f := range []struct {
		name  string
		value *int
		max   int
	}{
		{"rx_loss_pct", q.RxLossPct, 100}, {"tx_loss_pct", q.TxLossPct, 100},
		{"rx_jitter_ms", q.RxJitterMs, 60000}, {"tx_jitter_ms", q.TxJitterMs, 60000},
		{"jitter_buffer_ms", q.JitterBufferMs, 60000}, {"rtt_ms", q.RTTMs, 60000},
		{"lost_packets", q.LostPackets, 9999999}, {"late_packets", q.LatePackets, 9999999},
		{"route_changes", q.RouteChanges, 9999}, {"network_changes", q.NetworkChanges, 9999},
	} {
		if f.value == nil || *f.value < 0 || *f.value > f.max {
			return fieldErr(ErrInvalidField, f.name)
		}
	}
	return nil
}
