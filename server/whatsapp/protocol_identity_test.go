package main

import (
	"context"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"testing"

	"go.mau.fi/whatsmeow/proto/waAdv"
	"go.mau.fi/whatsmeow/types"
)

const (
	testOwnPhoneDigits  = "31610000001"
	testOwnE164         = "+31610000001"
	testOwnLIDUser      = "100000000000001"
	testPeerPhoneDigits = "31612345678"
	testPeerE164        = "+31612345678"
	testPeerLIDUser     = "200000000000002"
	testOtherPhone      = "31687654321"
	testOtherE164       = "+31687654321"
	testOtherLIDUser    = "300000000000003"
	testGroupUser       = "120363000000000001"
	testLegacyGroupUser = "31612345678-1600000000"
)

var (
	testOwnPN        = types.NewJID(testOwnPhoneDigits, types.DefaultUserServer)
	testOwnADPN      = types.JID{User: testOwnPhoneDigits, Device: 4, Server: types.DefaultUserServer}
	testOwnLID       = types.NewJID(testOwnLIDUser, types.HiddenUserServer)
	testPeerPN       = types.NewJID(testPeerPhoneDigits, types.DefaultUserServer)
	testPeerLID      = types.NewJID(testPeerLIDUser, types.HiddenUserServer)
	testOtherPN      = types.NewJID(testOtherPhone, types.DefaultUserServer)
	testOtherLID     = types.NewJID(testOtherLIDUser, types.HiddenUserServer)
	testGroupJID     = types.NewJID(testGroupUser, types.GroupServer)
	testLegacyGroup  = types.NewJID(testLegacyGroupUser, types.GroupServer)
	testLookalikeLID = types.NewJID("31699998888", types.HiddenUserServer) // 11 digits like a phone number, but @lid!
)

type fakeLocalLookup struct {
	mu       sync.RWMutex
	ownJID   types.JID
	ownLID   types.JID
	lidToPN  map[types.JID]types.JID
	pnToLID  map[types.JID]types.JID
	contacts map[types.JID]types.ContactInfo
	lidErr   error
	contErr  error
}

func newFakeLocalLookup(ownJID, ownLID types.JID) *fakeLocalLookup {
	return &fakeLocalLookup{
		ownJID:   ownJID,
		ownLID:   ownLID,
		lidToPN:  make(map[types.JID]types.JID),
		pnToLID:  make(map[types.JID]types.JID),
		contacts: make(map[types.JID]types.ContactInfo),
	}
}

func (f *fakeLocalLookup) addLIDMapping(lid, pn types.JID) {
	f.mu.Lock()
	defer f.mu.Unlock()
	lid = lid.ToNonAD()
	pn = pn.ToNonAD()
	f.lidToPN[lid] = pn
	f.pnToLID[pn] = lid
}

func (f *fakeLocalLookup) setContact(jid types.JID, info types.ContactInfo) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.contacts[jid.ToNonAD()] = info
}

func (f *fakeLocalLookup) GetJID() types.JID {
	f.mu.RLock()
	defer f.mu.RUnlock()
	return f.ownJID
}

func (f *fakeLocalLookup) GetLID() types.JID {
	f.mu.RLock()
	defer f.mu.RUnlock()
	return f.ownLID
}

func (f *fakeLocalLookup) GetPNForLID(_ context.Context, lid types.JID) (types.JID, error) {
	f.mu.RLock()
	defer f.mu.RUnlock()
	if f.lidErr != nil {
		return types.EmptyJID, f.lidErr
	}
	return f.lidToPN[lid.ToNonAD()], nil
}

func (f *fakeLocalLookup) GetLIDForPN(_ context.Context, pn types.JID) (types.JID, error) {
	f.mu.RLock()
	defer f.mu.RUnlock()
	if f.lidErr != nil {
		return types.EmptyJID, f.lidErr
	}
	return f.pnToLID[pn.ToNonAD()], nil
}

func (f *fakeLocalLookup) GetContact(_ context.Context, user types.JID) (types.ContactInfo, error) {
	f.mu.RLock()
	defer f.mu.RUnlock()
	if f.contErr != nil {
		return types.ContactInfo{}, f.contErr
	}
	return f.contacts[user.ToNonAD()], nil
}

func TestJIDValidationAndExclusions(t *testing.T) {
	validDirectInbound := []types.JID{
		testPeerPN,
		{User: testPeerPhoneDigits, Device: 2, Server: types.DefaultUserServer},
		testPeerLID,
		{User: testPeerLIDUser, Device: 1, Server: types.HiddenUserServer},
		testLookalikeLID,
	}
	for _, jid := range validDirectInbound {
		if !isValidDirectUserJID(jid) {
			t.Errorf("expected %s to be valid direct user JID", jid)
		}
		if !isValidChatJID(jid) {
			t.Errorf("expected %s to be valid chat JID", jid)
		}
	}

	if !isValidOutboundDirectJID(testPeerPN) || !isValidOutboundDirectJID(testPeerLID) {
		t.Fatal("expected non-AD PN and LID to be valid outbound direct targets")
	}
	if isValidOutboundDirectJID(types.JID{User: testPeerPhoneDigits, Device: 1, Server: types.DefaultUserServer}) {
		t.Fatal("AD-JID with Device > 0 must be rejected as outbound target")
	}
	if isValidOutboundDirectJID(types.JID{User: testPeerLIDUser, Device: 2, Server: types.HiddenUserServer}) {
		t.Fatal("LID AD-JID with Device > 0 must be rejected as outbound target")
	}

	if !isValidGroupJID(testGroupJID) || !isValidGroupJID(testLegacyGroup) {
		t.Fatal("expected modern and legacy group JIDs to be valid")
	}
	if isValidGroupJID(types.GroupServerJID) {
		t.Fatal("bare GroupServerJID must be rejected")
	}
	if isValidGroupJID(types.JID{User: testGroupUser, Device: 1, Server: types.GroupServer}) {
		t.Fatal("group JID with Device > 0 must be rejected")
	}
	if isValidGroupJID(types.NewJID("bad group!", types.GroupServer)) {
		t.Fatal("malformed group JID must be rejected")
	}

	excluded := []types.JID{
		types.EmptyJID,
		types.ServerJID,
		types.GroupServerJID,
		types.BroadcastServerJID,
		types.StatusBroadcastJID,
		types.NewJID("1700000000", types.BroadcastServer),
		types.NewJID("120363000000000099", types.NewsletterServer),
		types.PSAJID,
		types.LegacyPSAJID,
		types.OfficialBusinessJID,
		types.MetaAIJID,
		{User: types.MetaAIJID.User, Device: 3, Server: types.DefaultUserServer},
		types.NewJID("13165550042", types.DefaultUserServer),
		types.NewMetaAIJID,
		types.MuseJID,
		types.MetaAISideChatJID,
		types.NewJID("31612345678", types.LegacyUserServer),
		types.NewJID("31612345678", types.MessengerServer),
		types.NewJID("31612345678", types.InteropServer),
		types.NewJID("31612345678", types.HostedServer),
		types.NewJID("100000000001", types.HostedLIDServer),
		types.NewJID("0", types.HiddenUserServer),
		types.NewJID("abc", types.HiddenUserServer),
		types.NewJID("0123456789", types.DefaultUserServer),
		types.NewJID("123456", types.DefaultUserServer),
		{User: testPeerPhoneDigits, RawAgent: 1, Server: types.DefaultUserServer},
		{User: testPeerPhoneDigits, Integrator: 1, Server: types.DefaultUserServer},
	}
	for _, jid := range excluded {
		if isValidChatJID(jid) {
			t.Errorf("expected excluded JID %q (%+v) to be rejected", jid.String(), jid)
		}
		if isValidDirectUserJID(jid) {
			t.Errorf("expected excluded JID %q to fail direct user check", jid.String())
		}
		if isValidGroupJID(jid) {
			t.Errorf("expected excluded JID %q to fail group check", jid.String())
		}
	}
}

func TestNeverMistakeLIDForPhoneNumber(t *testing.T) {
	// Even when a LID's numeric user has the exact length and format of an E.164
	// phone number (e.g., 31699998888@lid), E164 must stay empty unless a real
	// DefaultUserServer PN mapping exists.
	if e164, ok := e164FromPNJID(testLookalikeLID); ok || e164 != "" {
		t.Fatalf("LID JID must never produce an E.164 phone number, got %q", e164)
	}

	lookup := newFakeLocalLookup(testOwnADPN, testOwnLID)
	peer, mappings, ok := resolvePeerIdentity(context.Background(), lookup, testOwnPN, testOwnLID, testLookalikeLID)
	if !ok {
		t.Fatal("expected valid LID peer resolution")
	}
	if !peer.PN.IsEmpty() {
		t.Fatalf("expected empty PN for unmapped LID, got %s", peer.PN)
	}
	if peer.E164 != "" {
		t.Fatalf("expected empty E164 for unmapped LID, got %q", peer.E164)
	}
	if peer.LID != testLookalikeLID {
		t.Fatalf("expected LID %s, got %s", testLookalikeLID, peer.LID)
	}
	if len(mappings) != 0 {
		t.Fatalf("expected no PN<->LID mappings without PN, got %+v", mappings)
	}
	if !slices.Equal(peer.Aliases, []types.JID{testLookalikeLID}) {
		t.Fatalf("unexpected aliases: %+v", peer.Aliases)
	}

	// Once a real PN mapping exists locally, E164 comes strictly from PN (NOT LID digits!).
	lookup.addLIDMapping(testLookalikeLID, testPeerPN)
	peer, mappings, ok = resolvePeerIdentity(context.Background(), lookup, testOwnPN, testOwnLID, testLookalikeLID)
	if !ok {
		t.Fatal("expected valid mapped LID peer resolution")
	}
	if peer.PN != testPeerPN || peer.E164 != testPeerE164 || peer.LID != testLookalikeLID {
		t.Fatalf("unexpected mapped peer: %+v", peer)
	}
	if !slices.Equal(peer.Aliases, []types.JID{testPeerPN, testLookalikeLID}) {
		t.Fatalf("expected deterministic [PN, LID] aliases, got %+v", peer.Aliases)
	}
	if len(mappings) != 1 || mappings[0].LID != testLookalikeLID || mappings[0].PN != testPeerPN {
		t.Fatalf("unexpected mappings: %+v", mappings)
	}
}

func TestParseDirectTargetE164(t *testing.T) {
	jid, e164, ok := parseDirectTargetE164(testPeerE164)
	if !ok || jid != testPeerPN || e164 != testPeerE164 {
		t.Fatalf("unexpected valid E.164 parse: ok=%v jid=%s e164=%q", ok, jid, e164)
	}

	invalid := []string{
		"",
		"31612345678",
		"+0123456789",
		"+31612345678 ",
		" +31612345678",
		"+31-6-12345678",
		"+123456",
		"+1234567890123456",
		"+13135550002", // Meta AI bot number
		"+13165550001", // WhatsApp bot range
	}
	for _, raw := range invalid {
		if _, _, ok := parseDirectTargetE164(raw); ok {
			t.Errorf("expected %q to be rejected as strict E.164 target", raw)
		}
	}
}

func TestLookupLocalContactNameMergesPNAndLID(t *testing.T) {
	lookup := newFakeLocalLookup(testOwnADPN, testOwnLID)
	lookup.addLIDMapping(testPeerLID, testPeerPN)
	lookup.setContact(testPeerPN, types.ContactInfo{
		Found:     true,
		FirstName: "Alice",
		FullName:  "Alice Example",
	})
	lookup.setContact(testPeerLID, types.ContactInfo{
		Found:         true,
		PushName:      "Ali",
		BusinessName:  "Example Studio",
		RedactedPhone: "+31·······78",
	})

	peer, _, ok := resolvePeerIdentity(context.Background(), lookup, testOwnPN, testOwnLID, testPeerLID)
	if !ok {
		t.Fatal("failed to resolve peer")
	}
	name, err := lookupLocalContactName(context.Background(), lookup, peer)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if !name.Found || name.DisplayName != "Alice Example" || name.FirstName != "Alice" ||
		name.BusinessName != "Example Studio" || name.PushName != "Ali" || name.RedactedPhone != "+31·······78" {
		t.Fatalf("unexpected merged contact name: %+v", name)
	}

	// PushName "-" placeholder is ignored and falls through cleanly.
	lookup2 := newFakeLocalLookup(testOwnADPN, testOwnLID)
	lookup2.setContact(testOtherLID, types.ContactInfo{Found: true, PushName: "-"})
	otherPeer, _, _ := resolvePeerIdentity(context.Background(), lookup2, testOwnPN, testOwnLID, testOtherLID)
	name2, err := lookupLocalContactName(context.Background(), lookup2, otherPeer)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if name2.PushName != "" || name2.DisplayName != "" {
		t.Fatalf("expected '-' push name to normalize empty, got %+v", name2)
	}
}

func TestEvaluateGroupSendPermissions(t *testing.T) {
	tests := []struct {
		name       string
		group      *types.GroupInfo
		wantMember bool
		wantAdmin  bool
		wantSend   bool
		wantReason ProtocolGroupSendDenyReason
	}{
		{
			name: "open group member matched by LID",
			group: &types.GroupInfo{
				JID: testGroupJID,
				Participants: []types.GroupParticipant{
					{JID: testOwnLID, LID: testOwnLID},
					{JID: testPeerLID, LID: testPeerLID, PhoneNumber: testPeerPN},
				},
			},
			wantMember: true,
			wantAdmin:  false,
			wantSend:   true,
			wantReason: ProtocolGroupSendAllowed,
		},
		{
			name: "open group member matched by PhoneNumber field",
			group: &types.GroupInfo{
				JID: testGroupJID,
				Participants: []types.GroupParticipant{
					{JID: types.NewJID("999000111", types.HiddenUserServer), PhoneNumber: testOwnPN},
				},
			},
			wantMember: true,
			wantAdmin:  false,
			wantSend:   true,
			wantReason: ProtocolGroupSendAllowed,
		},
		{
			name: "not a member",
			group: &types.GroupInfo{
				JID: testGroupJID,
				Participants: []types.GroupParticipant{
					{JID: testPeerLID, LID: testPeerLID},
				},
			},
			wantMember: false,
			wantAdmin:  false,
			wantSend:   false,
			wantReason: ProtocolGroupDenyNotMember,
		},
		{
			name: "announce-only group non-admin denied",
			group: &types.GroupInfo{
				JID:           testGroupJID,
				GroupAnnounce: types.GroupAnnounce{IsAnnounce: true},
				Participants: []types.GroupParticipant{
					{JID: testOwnLID, LID: testOwnLID, IsAdmin: false},
					{JID: testPeerLID, LID: testPeerLID, IsAdmin: true},
				},
			},
			wantMember: true,
			wantAdmin:  false,
			wantSend:   false,
			wantReason: ProtocolGroupDenyAnnounceOnly,
		},
		{
			name: "announce-only group admin allowed",
			group: &types.GroupInfo{
				JID:           testGroupJID,
				GroupAnnounce: types.GroupAnnounce{IsAnnounce: true},
				Participants: []types.GroupParticipant{
					{JID: testOwnLID, LID: testOwnLID, IsAdmin: true},
				},
			},
			wantMember: true,
			wantAdmin:  true,
			wantSend:   true,
			wantReason: ProtocolGroupSendAllowed,
		},
		{
			name: "announce-only group superadmin allowed",
			group: &types.GroupInfo{
				JID:           testGroupJID,
				GroupAnnounce: types.GroupAnnounce{IsAnnounce: true},
				Participants: []types.GroupParticipant{
					{JID: testOwnPN, PhoneNumber: testOwnPN, IsSuperAdmin: true},
				},
			},
			wantMember: true,
			wantAdmin:  true,
			wantSend:   true,
			wantReason: ProtocolGroupSendAllowed,
		},
		{
			name: "suspended group denied even for admin",
			group: &types.GroupInfo{
				JID:       testGroupJID,
				Suspended: true,
				Participants: []types.GroupParticipant{
					{JID: testOwnLID, LID: testOwnLID, IsAdmin: true},
				},
			},
			wantMember: true,
			wantAdmin:  true,
			wantSend:   false,
			wantReason: ProtocolGroupDenySuspended,
		},
		{
			name: "community parent denied even for admin",
			group: &types.GroupInfo{
				JID:         testGroupJID,
				GroupParent: types.GroupParent{IsParent: true},
				Participants: []types.GroupParticipant{
					{JID: testOwnLID, LID: testOwnLID, IsAdmin: true},
				},
			},
			wantMember: true,
			wantAdmin:  true,
			wantSend:   false,
			wantReason: ProtocolGroupDenyCommunityParent,
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			member, admin, canSend, reason := evaluateGroupSendPermission(tc.group, testOwnPN, testOwnLID)
			if member != tc.wantMember || admin != tc.wantAdmin || canSend != tc.wantSend || reason != tc.wantReason {
				t.Fatalf("got (member=%v, admin=%v, canSend=%v, reason=%q), want (%v, %v, %v, %q)",
					member, admin, canSend, reason, tc.wantMember, tc.wantAdmin, tc.wantSend, tc.wantReason)
			}
		})
	}
}

func TestRealWAClientOptionalMessengerAndOfflineStoreLookups(t *testing.T) {
	// Verify minimal existing fakeWAClient does NOT implement waMessenger.
	minimalFake := newFakeWAClient(nil)
	if _, ok := asProtocolMessenger(minimalFake); ok {
		t.Fatal("existing minimal fakeWAClient should not be forced to implement waMessenger")
	}
	if _, err := newProtocolAdapterFromClient(minimalFake, accountIdentity{}, false, nil); !asProtocolErrorCode(err, protoErrUnsupportedClient) {
		t.Fatalf("expected unsupported_client error for minimal fake, got %v", err)
	}

	// Open a real offline encrypted sessionStore and verify realWAClient's
	// local LID & contact methods work completely offline.
	dbDir := filepath.Join(t.TempDir(), "state")
	if err := os.Mkdir(dbDir, 0o700); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	if err := os.Chmod(dbDir, 0o700); err != nil {
		t.Fatalf("chmod: %v", err)
	}
	dbPath := filepath.Join(dbDir, "session.db")
	dbKeyHex := "1111111111111111111111111111111111111111111111111111111111111111"
	ctx := context.Background()
	st, err := openSessionStore(ctx, dbPath, dbKeyHex)
	if err != nil {
		t.Fatalf("openSessionStore: %v", err)
	}
	defer st.Close()

	dev := st.NewDevice()
	ownID := testOwnADPN
	dev.ID = &ownID
	dev.LID = testOwnLID
	dev.Account = &waAdv.ADVSignedDeviceIdentity{
		Details:             []byte("synthetic-adv-details"),
		AccountSignatureKey: make([]byte, 32),
		AccountSignature:    make([]byte, 64),
		DeviceSignature:     make([]byte, 64),
	}
	if err := dev.Save(ctx); err != nil {
		t.Fatalf("dev.Save: %v", err)
	}

	cli := newRealWAClient(dev)
	messenger, ok := asProtocolMessenger(cli)
	if !ok {
		t.Fatal("*realWAClient must implement waMessenger")
	}
	if messenger.GetJID() != testOwnADPN {
		t.Fatalf("GetJID = %s, want %s", messenger.GetJID(), testOwnADPN)
	}
	if messenger.GetLID() != testOwnLID {
		t.Fatalf("GetLID = %s, want %s", messenger.GetLID(), testOwnLID)
	}

	adapter, err := newProtocolAdapterFromClient(cli, accountIdentity{}, false, nil)
	if err != nil {
		t.Fatalf("newProtocolAdapterFromClient: %v", err)
	}

	if err := adapter.StoreLIDMapping(ctx, testPeerLID, testPeerPN); err != nil {
		t.Fatalf("StoreLIDMapping: %v", err)
	}
	resolved, err := adapter.ResolveLocalIdentity(ctx, testPeerLID)
	if err != nil {
		t.Fatalf("ResolveLocalIdentity: %v", err)
	}
	if resolved.PN != testPeerPN || resolved.E164 != testPeerE164 || resolved.LID != testPeerLID {
		t.Fatalf("unexpected resolved identity from real SQLite store: %+v", resolved)
	}

	// Seed contact name directly in whatsmeow's local store and verify offline lookup.
	if err := dev.Contacts.PutContactName(ctx, testPeerPN, "Alice", "Alice Offline"); err != nil {
		t.Fatalf("PutContactName: %v", err)
	}
	contact, err := adapter.LookupLocalContact(ctx, testPeerLID)
	if err != nil {
		t.Fatalf("LookupLocalContact: %v", err)
	}
	if !contact.Found || contact.DisplayName != "Alice Offline" {
		t.Fatalf("unexpected contact lookup from real SQLite store: %+v", contact)
	}
}

func asProtocolErrorCode(err error, want protocolErrorCode) bool {
	pe, ok := asProtocolError(err)
	return ok && pe.Code == want
}
