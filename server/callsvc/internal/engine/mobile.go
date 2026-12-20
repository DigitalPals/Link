package engine

import (
	"context"
	"strings"
	"time"

	"github.com/DigitalPals/link/server/callsvc/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/ari"
	"github.com/DigitalPals/link/server/callsvc/internal/gateway"
	voice "github.com/DigitalPals/link/server/callsvc/internal/gateway/contract"
	"github.com/DigitalPals/link/server/callsvc/internal/store"
)

// MobileVoice is immutable after startup. Do not select a route from a
// registration, reported readiness, incoming channel or a device request.
type MobileVoice interface {
	TrunkProbe
	VoiceHealthy() bool
	Account() string
	Admit() (gateway.Line, bool)
	Alive(gateway.Line) bool
}

func (e *Engine) sameLineLocked() bool {
	if e.cfg.Mobile == nil {
		return false
	}
	line, ok := e.cfg.Mobile.Admit()
	return ok && line == e.mobileLine && e.ariConnected
}

func (e *Engine) mobileInbound(ch *ari.Channel) bool {
	if e.cfg.Mobile == nil || ch.Dialplan.Context != "from-link-gateway" ||
		ch.Dialplan.Exten != voice.IncomingTarget || ch.ChannelVars["LINK_CALLER_COUNT"] != "1" {
		return false
	}
	account := e.cfg.Mobile.Account()
	return account != "" && endpointFromChannelName(ch.Name) == account
}

func (e *Engine) admitInboundLocked(ch *ari.Channel) bool {
	if e.cfg.Mobile == nil {
		return false
	}
	line, ok := e.cfg.Mobile.Admit()
	if !ok || !e.ariConnected || line.Account != endpointFromChannelName(ch.Name) ||
		line.Peer != ch.ChannelVars["LINK_PEER"] || line.Local != ch.ChannelVars["LINK_LOCAL"] {
		return false
	}
	e.mobileLine = line
	return true
}

func (e *Engine) bridgeType() string {
	return "mixing,proxy_media"
}

// A setup request and its asynchronous teardown may overlap. Hold the
// line until both have returned, including cancellation during originate.
func (e *Engine) finishMobileWork() {
	e.mu.Lock()
	e.mobileWork--
	e.mu.Unlock()
}

// Keep one reservation for the whole retry queue. Only repeat cancellation,
// never originate. Asterisk treats an already absent channel as success.
func (e *Engine) retryMobileHangup(h hangupJob) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if len(e.mobileHangups) == 0 {
		e.mobileWork++
	}
	e.mobileHangups = append(e.mobileHangups, h)
}

func (e *Engine) watchMobile() {
	defer e.wg.Done()
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for {
		select {
		case <-e.baseCtx.Done():
			return
		case <-tick.C:
			e.checkMobile(e.baseCtx)
		}
	}
}

func (e *Engine) checkMobile(ctx context.Context) {
	// Keep sampling even between reports to detect a stalled OPTIONS stream.
	_, _ = e.cfg.Mobile.TrunkRegistered(ctx)
	e.mu.Lock()
	var fx postEffects
	if e.ariConnected && len(e.mobileHangups) > 0 {
		fx.hangups, e.mobileHangups = e.mobileHangups, nil
		fx.mobileRelease = true
	}
	// Saved calls have no current line. Only ARI recovery can clean them up.
	if call := e.activeCallLocked(); call != nil && e.mobileLine.Account != "" && !e.cfg.Mobile.Alive(e.mobileLine) {
		reason := contract.EndServiceRestart
		if call.State == contract.StateConnected {
			reason = contract.EndCompleted
		}
		if tr := e.callTraces[call.ID]; tr != nil {
			tr.termination = "gateway"
		}
		e.endCallLocked(call, reason, e.now(), &fx)
		e.saveAsyncLocked("mobileClosed", store.DomainState)
	}
	e.mu.Unlock()
	e.runEffects(ctx, fx)
}

func mobileDial(line gateway.Line, user string, p *ari.OriginateParams) {
	p.Endpoint = "PJSIP/" + user + "@" + line.Account
	p.CallerID = ""
	p.Formats = strings.Split(voice.VoiceCodecs, ",")
}
