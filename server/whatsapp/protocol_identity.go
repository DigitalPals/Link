package main

import (
	"context"
	"strings"

	"go.mau.fi/whatsmeow/types"
)

func isCanonicalLIDUser(s string) bool {
	if len(s) == 0 || len(s) > 20 {
		return false
	}
	allZero := true
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
		if s[i] != '0' {
			allZero = false
		}
	}
	return !allZero
}

func isCanonicalGroupUser(s string) bool {
	if len(s) < 5 || len(s) > 45 {
		return false
	}
	if dash := strings.IndexByte(s, '-'); dash >= 0 {
		left, right := s[:dash], s[dash+1:]
		if len(left) == 0 || len(left) > 20 || len(right) == 0 || len(right) > 20 {
			return false
		}
		return isAllASCIIDigits(left) && isAllASCIIDigits(right)
	}
	if len(s) > 30 {
		return false
	}
	return isAllASCIIDigits(s)
}

func isAllASCIIDigits(s string) bool {
	if len(s) == 0 {
		return false
	}
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

// isValidDirectPNJID checks whether jid is a non-bot, non-PSA direct WhatsApp
// phone-number JID (allowing companion AD Device > 0 for inbound sources).
func isValidDirectPNJID(jid types.JID) bool {
	if jid.Server != types.DefaultUserServer {
		return false
	}
	if jid.RawAgent != 0 || jid.Integrator != 0 {
		return false
	}
	if !isCanonicalDigits(jid.User) {
		return false
	}
	return !jid.ToNonAD().IsBot()
}

// isValidDirectLIDJID checks whether jid is a direct WhatsApp opaque LID JID
// (allowing companion AD Device > 0 for inbound sources).
func isValidDirectLIDJID(jid types.JID) bool {
	if jid.Server != types.HiddenUserServer {
		return false
	}
	if jid.RawAgent != 0 || jid.Integrator != 0 {
		return false
	}
	if !isCanonicalLIDUser(jid.User) {
		return false
	}
	return !jid.ToNonAD().IsBot()
}

// isValidDirectUserJID accepts canonical PN or LID direct user JIDs and
// excludes bots, PSA, status, broadcasts, newsletters, hosted, legacy, etc.
func isValidDirectUserJID(jid types.JID) bool {
	return isValidDirectPNJID(jid) || isValidDirectLIDJID(jid)
}

// isValidOutboundDirectJID requires a non-AD direct PN or LID JID for outbound
// targets.
func isValidOutboundDirectJID(jid types.JID) bool {
	return jid.Device == 0 && isValidDirectUserJID(jid)
}

// isValidGroupJID accepts canonical non-AD WhatsApp group JIDs (@g.us) and
// excludes the bare GroupServerJID endpoint.
func isValidGroupJID(jid types.JID) bool {
	if jid.Server != types.GroupServer {
		return false
	}
	if jid.Device != 0 || jid.RawAgent != 0 || jid.Integrator != 0 {
		return false
	}
	return isCanonicalGroupUser(jid.User)
}

// isValidChatJID accepts canonical direct user or group JIDs and rejects
// statuses, newsletters, broadcasts, bots, PSA, legacy, hosted, and empty JIDs.
func isValidChatJID(jid types.JID) bool {
	return isValidDirectUserJID(jid) || isValidGroupJID(jid)
}

// e164FromPNJID derives "+digits" strictly from a verified DefaultUserServer
// PN JID. It intentionally returns ("", false) for LID JIDs so an opaque LID
// is never mistaken for a phone number.
func e164FromPNJID(jid types.JID) (string, bool) {
	if !isValidDirectPNJID(jid) {
		return "", false
	}
	return "+" + jid.User, true
}

// parseDirectTargetE164 validates a strict international E.164 phone number
// and returns the canonical DefaultUserServer JID and "+digits" string.
func parseDirectTargetE164(raw string) (types.JID, string, bool) {
	digits, ok := parseE164(raw)
	if !ok {
		return types.EmptyJID, "", false
	}
	jid := types.NewJID(digits, types.DefaultUserServer)
	if !isValidOutboundDirectJID(jid) {
		return types.EmptyJID, "", false
	}
	return jid, "+" + digits, true
}

func sanitizePushName(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" || s == "-" {
		return ""
	}
	return s
}

func ownAccountJIDs(ctx context.Context, lookup waLocalLookup) (ownPN, ownLID types.JID, ownDevice uint16) {
	if lookup == nil {
		return types.EmptyJID, types.EmptyJID, 0
	}
	rawPN := lookup.GetJID()
	if isValidDirectPNJID(rawPN) {
		ownPN = rawPN.ToNonAD()
		ownDevice = rawPN.Device
	}
	rawLID := lookup.GetLID()
	if isValidDirectLIDJID(rawLID) {
		ownLID = rawLID.ToNonAD()
	}
	if ownLID.IsEmpty() && !ownPN.IsEmpty() {
		if resolved, err := lookup.GetLIDForPN(ctx, ownPN); err == nil && isValidDirectLIDJID(resolved) {
			ownLID = resolved.ToNonAD()
		}
	}
	if ownPN.IsEmpty() && !ownLID.IsEmpty() {
		if resolved, err := lookup.GetPNForLID(ctx, ownLID); err == nil && isValidDirectPNJID(resolved) {
			ownPN = resolved.ToNonAD()
		}
	}
	return ownPN, ownLID, ownDevice
}

func isOwnUserJID(jid, ownPN, ownLID types.JID) bool {
	if !isValidDirectUserJID(jid) {
		return false
	}
	nonAD := jid.ToNonAD()
	if !ownPN.IsEmpty() && nonAD == ownPN {
		return true
	}
	if !ownLID.IsEmpty() && nonAD == ownLID {
		return true
	}
	return false
}

// resolvePeerIdentity normalizes a direct user JID and optional alternate JIDs
// using strictly local PN<->LID lookups (never networking).
func resolvePeerIdentity(
	ctx context.Context,
	lookup waLocalLookup,
	ownPN, ownLID types.JID,
	primary types.JID,
	alts ...types.JID,
) (ProtocolPeerIdentity, []ProtocolIdentityMapping, bool) {
	if !isValidDirectUserJID(primary) {
		return ProtocolPeerIdentity{}, nil, false
	}
	raw := primary.ToNonAD()
	var pn, lid types.JID
	switch raw.Server {
	case types.DefaultUserServer:
		pn = raw
	case types.HiddenUserServer:
		lid = raw
	default:
		return ProtocolPeerIdentity{}, nil, false
	}

	// Only fill the complementary identity side from alts so a conflicting
	// same-server JID can never overwrite the primary identity.
	for _, alt := range alts {
		if !isValidDirectUserJID(alt) {
			continue
		}
		nonAD := alt.ToNonAD()
		if nonAD.Server == types.DefaultUserServer && pn.IsEmpty() {
			pn = nonAD
		} else if nonAD.Server == types.HiddenUserServer && lid.IsEmpty() {
			lid = nonAD
		}
	}

	// If this peer is already known to be own account, pair ownPN and ownLID
	// directly before consulting the store.
	if (!ownPN.IsEmpty() && pn == ownPN) || (!ownLID.IsEmpty() && lid == ownLID) {
		if pn.IsEmpty() && !ownPN.IsEmpty() {
			pn = ownPN
		}
		if lid.IsEmpty() && !ownLID.IsEmpty() {
			lid = ownLID
		}
	}

	if lookup != nil {
		if pn.IsEmpty() && !lid.IsEmpty() {
			if resolved, err := lookup.GetPNForLID(ctx, lid); err == nil && isValidDirectPNJID(resolved) {
				pn = resolved.ToNonAD()
			}
		} else if lid.IsEmpty() && !pn.IsEmpty() {
			if resolved, err := lookup.GetLIDForPN(ctx, pn); err == nil && isValidDirectLIDJID(resolved) {
				lid = resolved.ToNonAD()
			}
		}
	}

	e164, _ := e164FromPNJID(pn)
	aliases := buildPeerAliases(raw, pn, lid)
	isSelf := (!ownPN.IsEmpty() && pn == ownPN) || (!ownLID.IsEmpty() && lid == ownLID)

	var mappings []ProtocolIdentityMapping
	if !pn.IsEmpty() && !lid.IsEmpty() {
		mappings = []ProtocolIdentityMapping{{LID: lid, PN: pn}}
	}

	return ProtocolPeerIdentity{
		RawJID:  raw,
		PN:      pn,
		LID:     lid,
		E164:    e164,
		Aliases: aliases,
		IsSelf:  isSelf,
	}, mappings, true
}

func buildPeerAliases(raw, pn, lid types.JID) []types.JID {
	aliases := make([]types.JID, 0, 2)
	add := func(j types.JID) {
		if j.IsEmpty() {
			return
		}
		for _, existing := range aliases {
			if existing == j {
				return
			}
		}
		aliases = append(aliases, j)
	}
	add(pn)
	add(lid)
	add(raw)
	return aliases
}

func buildDirectChatIdentity(peer ProtocolPeerIdentity) ProtocolChatIdentity {
	aliases := make([]types.JID, len(peer.Aliases))
	copy(aliases, peer.Aliases)
	return ProtocolChatIdentity{
		Kind:       ProtocolChatDirect,
		RawJID:     peer.RawJID,
		Peer:       peer,
		Aliases:    aliases,
		IsSelfChat: peer.IsSelf,
	}
}

func buildGroupChatIdentity(groupJID types.JID) (ProtocolChatIdentity, bool) {
	groupJID = groupJID.ToNonAD()
	if !isValidGroupJID(groupJID) {
		return ProtocolChatIdentity{}, false
	}
	return ProtocolChatIdentity{
		Kind:     ProtocolChatGroup,
		RawJID:   groupJID,
		GroupJID: groupJID,
		Aliases:  []types.JID{groupJID},
	}, true
}

func resolveChatIdentity(
	ctx context.Context,
	lookup waLocalLookup,
	ownPN, ownLID types.JID,
	chatJID types.JID,
	alts ...types.JID,
) (ProtocolChatIdentity, []ProtocolIdentityMapping, bool) {
	if isValidGroupJID(chatJID) {
		chat, ok := buildGroupChatIdentity(chatJID)
		return chat, nil, ok
	}
	peer, mappings, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, chatJID, alts...)
	if !ok {
		return ProtocolChatIdentity{}, nil, false
	}
	return buildDirectChatIdentity(peer), mappings, true
}

// peersMatch reports whether two resolved peer identities refer to the same
// WhatsApp user without any PN or LID conflict.
func peersMatch(a, b ProtocolPeerIdentity) bool {
	if !a.PN.IsEmpty() && !b.PN.IsEmpty() && a.PN != b.PN {
		return false
	}
	if !a.LID.IsEmpty() && !b.LID.IsEmpty() && a.LID != b.LID {
		return false
	}
	if !a.PN.IsEmpty() && a.PN == b.PN {
		return true
	}
	if !a.LID.IsEmpty() && a.LID == b.LID {
		return true
	}
	return !a.RawJID.IsEmpty() && a.RawJID == b.RawJID
}

// chatMatchesJID reports whether candidate matches the resolved chat or any of
// its known aliases (including locally resolved PN/LID alias when lookup is set).
func chatMatchesJID(ctx context.Context, lookup waLocalLookup, ownPN, ownLID types.JID, chat ProtocolChatIdentity, candidate types.JID) bool {
	if candidate.IsEmpty() {
		return false
	}
	candNonAD := candidate.ToNonAD()
	for _, alias := range chat.Aliases {
		if alias == candNonAD {
			return true
		}
	}
	if chat.Kind != ProtocolChatDirect || !isValidDirectUserJID(candNonAD) {
		return false
	}
	candPeer, _, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, candNonAD)
	if !ok {
		return false
	}
	return peersMatch(chat.Peer, candPeer)
}

func appendUniqueMappings(dst []ProtocolIdentityMapping, more ...ProtocolIdentityMapping) []ProtocolIdentityMapping {
	for _, m := range more {
		if !isValidDirectLIDJID(m.LID) || !isValidDirectPNJID(m.PN) {
			continue
		}
		m.LID = m.LID.ToNonAD()
		m.PN = m.PN.ToNonAD()
		dup := false
		for _, existing := range dst {
			if existing.LID == m.LID && existing.PN == m.PN {
				dup = true
				break
			}
		}
		if !dup {
			dst = append(dst, m)
		}
	}
	return dst
}

// lookupLocalContactName merges local whatsmeow ContactStore entries across all
// known aliases of peer (PN first, then LID) without ever touching the network.
func lookupLocalContactName(ctx context.Context, lookup waLocalLookup, peer ProtocolPeerIdentity) (ProtocolContactName, error) {
	if lookup == nil {
		return ProtocolContactName{}, nil
	}
	var out ProtocolContactName
	var firstErr error
	for _, alias := range peer.Aliases {
		info, err := lookup.GetContact(ctx, alias)
		if err != nil {
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		if !info.Found {
			continue
		}
		out.Found = true
		if out.FullName == "" {
			out.FullName = strings.TrimSpace(info.FullName)
		}
		if out.FirstName == "" {
			out.FirstName = strings.TrimSpace(info.FirstName)
		}
		if out.BusinessName == "" {
			out.BusinessName = strings.TrimSpace(info.BusinessName)
		}
		if out.PushName == "" {
			out.PushName = sanitizePushName(info.PushName)
		}
		if out.RedactedPhone == "" {
			out.RedactedPhone = strings.TrimSpace(info.RedactedPhone)
		}
	}
	out.DisplayName = bestContactDisplayName(out)
	if !out.Found && firstErr != nil {
		return ProtocolContactName{}, newProtocolError(protoErrStoreFailed, true)
	}
	return out, nil
}

func bestContactDisplayName(c ProtocolContactName) string {
	switch {
	case c.FullName != "":
		return c.FullName
	case c.FirstName != "":
		return c.FirstName
	case c.BusinessName != "":
		return c.BusinessName
	case c.PushName != "":
		return c.PushName
	default:
		return ""
	}
}

// evaluateGroupSendPermission checks whether ownPN/ownLID is an active member
// with permission to send a normal text message in group.
func evaluateGroupSendPermission(group *types.GroupInfo, ownPN, ownLID types.JID) (selfIsMember, selfIsAdmin, canSend bool, reason ProtocolGroupSendDenyReason) {
	if group == nil || !isValidGroupJID(group.JID) {
		return false, false, false, ProtocolGroupDenyInvalidTarget
	}
	for _, p := range group.Participants {
		if isOwnUserJID(p.JID, ownPN, ownLID) ||
			isOwnUserJID(p.PhoneNumber, ownPN, ownLID) ||
			isOwnUserJID(p.LID, ownPN, ownLID) {
			selfIsMember = true
			if p.IsAdmin || p.IsSuperAdmin {
				selfIsAdmin = true
			}
			break
		}
	}
	if group.IsParent {
		return selfIsMember, selfIsAdmin, false, ProtocolGroupDenyCommunityParent
	}
	if group.Suspended {
		return selfIsMember, selfIsAdmin, false, ProtocolGroupDenySuspended
	}
	if !selfIsMember {
		return false, false, false, ProtocolGroupDenyNotMember
	}
	if group.IsAnnounce && !selfIsAdmin {
		return true, false, false, ProtocolGroupDenyAnnounceOnly
	}
	return true, selfIsAdmin, true, ProtocolGroupSendAllowed
}

func extractGroupMetadata(
	ctx context.Context,
	lookup waLocalLookup,
	ownPN, ownLID types.JID,
	info *types.GroupInfo,
) (ProtocolGroupMetadata, bool) {
	if info == nil || !isValidGroupJID(info.JID) {
		return ProtocolGroupMetadata{}, false
	}
	participants := make([]ProtocolGroupParticipant, 0, len(info.Participants))
	var mappings []ProtocolIdentityMapping
	for _, p := range info.Participants {
		primary := p.JID
		if !isValidDirectUserJID(primary) {
			if isValidDirectUserJID(p.LID) {
				primary = p.LID
			} else if isValidDirectUserJID(p.PhoneNumber) {
				primary = p.PhoneNumber
			}
		}
		peer, pMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, primary, p.PhoneNumber, p.LID)
		if !ok {
			continue
		}
		mappings = appendUniqueMappings(mappings, pMaps...)
		participants = append(participants, ProtocolGroupParticipant{
			Identity:      peer,
			IsAdmin:       p.IsAdmin || p.IsSuperAdmin,
			IsSuperAdmin:  p.IsSuperAdmin,
			RedactedPhone: strings.TrimSpace(p.DisplayName),
		})
	}
	selfIsMember, selfIsAdmin, canSend, denyReason := evaluateGroupSendPermission(info, ownPN, ownLID)
	participantCount := info.ParticipantCount
	if participantCount <= 0 {
		participantCount = len(participants)
	}
	rosterComplete := len(participants) == len(info.Participants) &&
		(info.ParticipantCount <= 0 || info.ParticipantCount == len(info.Participants)) &&
		distinctParticipantAliases(participants)
	return ProtocolGroupMetadata{
		JID:                   info.JID.ToNonAD(),
		Name:                  strings.TrimSpace(info.Name),
		Topic:                 strings.TrimSpace(info.Topic),
		AddressingMode:        info.AddressingMode,
		IsAnnounceOnly:        info.IsAnnounce,
		IsLocked:              info.IsLocked,
		IsEphemeral:           info.IsEphemeral,
		DisappearingTimerSecs: info.DisappearingTimer,
		IsSuspended:           info.Suspended,
		IsCommunityParent:     info.IsParent,
		IsDefaultSubGroup:     info.IsDefaultSubGroup,
		ParticipantCount:      participantCount,
		Participants:          participants,
		RosterComplete:        rosterComplete,
		SelfIsMember:          selfIsMember,
		SelfIsAdmin:           selfIsAdmin,
		CanSend:               canSend,
		CannotSendReason:      denyReason,
		IdentityMappings:      mappings,
	}, true
}

// distinctParticipantAliases reports whether every participant has an
// address and no two share one (PN or LID).
func distinctParticipantAliases(ps []ProtocolGroupParticipant) bool {
	seen := map[types.JID]bool{}
	for _, p := range ps {
		n := 0
		for _, j := range []types.JID{p.Identity.PN, p.Identity.LID} {
			if j.IsEmpty() {
				continue
			}
			j = j.ToNonAD()
			if seen[j] {
				return false
			}
			seen[j] = true
			n++
		}
		if n == 0 {
			return false
		}
	}
	return true
}
