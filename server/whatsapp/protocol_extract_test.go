package main

import (
	"context"
	"slices"
	"testing"
	"time"

	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/proto/waSyncAction"
	"go.mau.fi/whatsmeow/proto/waVnameCert"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
)

func TestExtractEventNeverNetworksAndNeverMutates(t *testing.T) {
	clock := newFakeClock(time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC))
	messenger := newFakeWAMessenger(testOwnADPN, testOwnLID)
	messenger.forbidNetworkCalls(t)
	messenger.addLIDMapping(testPeerLID, testPeerPN)

	adapter := newProtocolAdapter(protocolAdapterOptions{
		client: messenger,
		now:    clock.Now,
	})

	// Un-unwrapped RawMessage with DeviceSentMessage + EphemeralMessage.
	rawEvt := &events.Message{
		Info: types.MessageInfo{
			MessageSource: types.MessageSource{
				Chat:         testOwnPN,
				Sender:       testOwnPN,
				IsFromMe:     true,
				RecipientAlt: testPeerLID,
			},
			ID:        "3EB0NOMUTATE1",
			Timestamp: time.Date(2026, 12, 19, 11, 59, 0, 0, time.UTC),
		},
		RawMessage: &waE2E.Message{
			DeviceSentMessage: &waE2E.DeviceSentMessage{
				DestinationJID: proto.String(testPeerPN.String()),
				Message: &waE2E.Message{
					EphemeralMessage: &waE2E.FutureProofMessage{
						Message: &waE2E.Message{
							Conversation: proto.String("hello from fold"),
						},
					},
				},
			},
		},
	}

	extracted, ok := adapter.ExtractEvent(context.Background(), rawEvt)
	if !ok {
		t.Fatal("expected event to be extracted")
	}
	msgEvt, ok := extracted.(*ProtocolMessageEvent)
	if !ok {
		t.Fatalf("expected *ProtocolMessageEvent, got %T", extracted)
	}
	if msgEvt.Content.Text != "hello from fold" || !msgEvt.Content.IsEphemeral {
		t.Fatalf("unexpected extracted content: %+v", msgEvt.Content)
	}
	if msgEvt.Chat.Peer.PN != testPeerPN || msgEvt.Chat.Peer.LID != testPeerLID {
		t.Fatalf("expected resolved peer PN+LID chat, got %+v", msgEvt.Chat)
	}
	if !msgEvt.IsFromMe || !msgEvt.IsCompanionSync || msgEvt.FromThisDevice {
		t.Fatalf("expected companion sync flags, got fromMe=%v thisDev=%v companion=%v",
			msgEvt.IsFromMe, msgEvt.FromThisDevice, msgEvt.IsCompanionSync)
	}

	// Verify caller's *events.Message was NOT mutated (critical for race safety).
	if rawEvt.Message != nil || rawEvt.IsEphemeral || rawEvt.Info.DeviceSentMeta != nil {
		t.Fatalf("ExtractEvent must not mutate input *events.Message: %+v", rawEvt)
	}
}

func TestDeviceSentDestinationRequiresOwnSenderAndConsistentChat(t *testing.T) {
	lookup := newFakeLocalLookup(testOwnADPN, testOwnLID)
	for _, tc := range []struct {
		name      string
		source    types.MessageSource
		wantGroup bool
	}{
		{"peer claiming group", types.MessageSource{Chat: testPeerPN, Sender: testPeerPN}, false},
		{"peer flagged as self", types.MessageSource{Chat: testPeerPN, Sender: testPeerPN, IsFromMe: true}, false},
		{"different direct target", types.MessageSource{Chat: testPeerPN, Sender: testOwnPN, IsFromMe: true}, false},
		{"different group target", types.MessageSource{Chat: testLegacyGroup, Sender: testOwnPN, IsFromMe: true, IsGroup: true}, false},
		{"own device envelope", types.MessageSource{Chat: testOwnPN, Sender: testOwnPN, IsFromMe: true}, true},
		{"consistent group", types.MessageSource{Chat: testGroupJID, Sender: testOwnPN, IsFromMe: true, IsGroup: true}, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			evt := &events.Message{
				Info: types.MessageInfo{MessageSource: tc.source, ID: "SYNTHETIC-DEVICE-SENT"},
				RawMessage: &waE2E.Message{DeviceSentMessage: &waE2E.DeviceSentMessage{
					DestinationJID: proto.String(testGroupJID.String()),
					Message:        &waE2E.Message{Conversation: proto.String("synthetic")},
				}},
			}
			evt.UnwrapRaw()
			got, ok := extractMessageEvent(context.Background(), lookup, evt)
			if ok != tc.wantGroup {
				t.Fatalf("accepted = %v, want %v", ok, tc.wantGroup)
			}
			if ok && !got.(*ProtocolMessageEvent).IsFromMe {
				t.Fatal("account's own message must not be incoming")
			}
		})
	}
}

func TestExtractIncomingDirectAndGroupMessages(t *testing.T) {
	lookup := newFakeLocalLookup(testOwnADPN, testOwnLID)
	lookup.addLIDMapping(testPeerLID, testPeerPN)
	now := newFakeClock(time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC)).Now
	ts := time.Date(2026, 12, 19, 11, 30, 0, 0, time.UTC)

	t.Run("direct LID message resolved to PN and E164", func(t *testing.T) {
		raw := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{
					Chat:      testPeerLID,
					Sender:    types.JID{User: testPeerLIDUser, Device: 2, Server: types.HiddenUserServer},
					SenderAlt: testPeerPN,
				},
				ID:        "MSG-DIRECT-1",
				PushName:  "Alice",
				Timestamp: ts,
				StanzaTag: "message",
				VerifiedName: &types.VerifiedName{
					Details: &waVnameCert.VerifiedNameCertificate_Details{
						VerifiedName: proto.String("Alice Bakery"),
					},
				},
			},
			Message: &waE2E.Message{
				ExtendedTextMessage: &waE2E.ExtendedTextMessage{
					Text: proto.String("See you at 5"),
					ContextInfo: &waE2E.ContextInfo{
						StanzaID:        proto.String("PREV-1"),
						Participant:     proto.String(testOwnLID.String()),
						IsForwarded:     proto.Bool(true),
						Expiration:      proto.Uint32(86400),
						ForwardingScore: proto.Uint32(1),
					},
				},
			},
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, raw)
		if !ok {
			t.Fatal("expected extracted message")
		}
		m := got.(*ProtocolMessageEvent)
		if m.Chat.Kind != ProtocolChatDirect || m.Chat.Peer.E164 != testPeerE164 || m.Chat.Peer.LID != testPeerLID {
			t.Fatalf("unexpected direct chat identity: %+v", m.Chat)
		}
		if m.SenderDevice != 2 || m.IsFromMe || m.PushName != "Alice" || m.VerifiedBusinessName != "Alice Bakery" {
			t.Fatalf("unexpected sender/meta: %+v", m)
		}
		if m.Content.Kind != ProtocolContentText || m.Content.Text != "See you at 5" || m.Content.IsPlaceholder() {
			t.Fatalf("unexpected text content: %+v", m.Content)
		}
		if !m.Content.IsEphemeral || m.Content.EphemeralExpirationSeconds != 86400 || !m.Content.IsForwarded {
			t.Fatalf("unexpected ephemeral/forwarded metadata: %+v", m.Content)
		}
		if m.Content.ReplyToMessageID != "PREV-1" || !m.Content.ReplyToSender.IsSelf {
			t.Fatalf("unexpected reply metadata: %+v", m.Content)
		}
		if len(m.IdentityMappings) == 0 || m.IdentityMappings[0].LID != testPeerLID || m.IdentityMappings[0].PN != testPeerPN {
			t.Fatalf("expected PN<->LID mapping, got %+v", m.IdentityMappings)
		}
	})

	t.Run("group message keeps group chat separate from sender and ignores SKDM-only", func(t *testing.T) {
		skdmOnly := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{
					Chat:    testGroupJID,
					Sender:  testOtherLID,
					IsGroup: true,
				},
				ID:        "MSG-SKDM-ONLY",
				Timestamp: ts,
			},
			Message: &waE2E.Message{
				SenderKeyDistributionMessage: &waE2E.SenderKeyDistributionMessage{
					GroupID: proto.String(testGroupJID.String()),
				},
			},
		}
		if _, ok := extractProtocolEvent(context.Background(), lookup, now, skdmOnly); ok {
			t.Fatal("SKDM-only message must be ignored")
		}

		// Group message with BOTH SKDM and text must still extract the text,
		// and an unmapped lookalike LID must NEVER be mistaken for a phone number.
		groupWithText := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{
					Chat:    testGroupJID,
					Sender:  testLookalikeLID,
					IsGroup: true,
				},
				ID:        "MSG-GRP-1",
				PushName:  "-",
				Timestamp: ts,
			},
			Message: &waE2E.Message{
				SenderKeyDistributionMessage: &waE2E.SenderKeyDistributionMessage{
					GroupID: proto.String(testGroupJID.String()),
				},
				Conversation: proto.String("Hello group"),
			},
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, groupWithText)
		if !ok {
			t.Fatal("expected group message to extract")
		}
		m := got.(*ProtocolMessageEvent)
		if m.Chat.Kind != ProtocolChatGroup || m.Chat.GroupJID != testGroupJID {
			t.Fatalf("unexpected group chat: %+v", m.Chat)
		}
		if m.Sender.LID != testLookalikeLID || !m.Sender.PN.IsEmpty() || m.Sender.E164 != "" {
			t.Fatalf("lookalike LID must not produce PN/E164: %+v", m.Sender)
		}
		if m.PushName != "" {
			t.Fatalf("'-' pushname must be sanitized, got %q", m.PushName)
		}
		if m.Content.Text != "Hello group" {
			t.Fatalf("unexpected text: %q", m.Content.Text)
		}
	})

	t.Run("own message from this device vs companion device vs self chat", func(t *testing.T) {
		thisDeviceMsg := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{
					Chat:     testPeerLID,
					Sender:   testOwnADPN,
					IsFromMe: true,
				},
				ID:        "MSG-THIS-DEV",
				Timestamp: ts,
			},
			Message: &waE2E.Message{Conversation: proto.String("sent from Link")},
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, thisDeviceMsg)
		if !ok {
			t.Fatal("expected own message")
		}
		m := got.(*ProtocolMessageEvent)
		if !m.IsFromMe || !m.FromThisDevice || m.IsCompanionSync {
			t.Fatalf("expected FromThisDevice=true, got %+v", m)
		}

		selfChatMsg := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{
					Chat:     testOwnPN,
					Sender:   testOwnPN,
					IsFromMe: true,
				},
				ID:        "MSG-SELF-CHAT",
				Timestamp: ts,
			},
			Message: &waE2E.Message{Conversation: proto.String("note to self")},
		}
		got, ok = extractProtocolEvent(context.Background(), lookup, now, selfChatMsg)
		if !ok {
			t.Fatal("expected self-chat message")
		}
		m = got.(*ProtocolMessageEvent)
		if !m.Chat.IsSelfChat || !m.IsFromMe || !m.IsCompanionSync {
			t.Fatalf("expected self-chat companion sync, got chat=%+v fromMe=%v comp=%v", m.Chat, m.IsFromMe, m.IsCompanionSync)
		}
	})

	t.Run("spoofed direct sender mismatched with chat rejected", func(t *testing.T) {
		spoof := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{
					Chat:   testPeerPN,
					Sender: testOtherPN,
				},
				ID:        "MSG-SPOOF",
				Timestamp: ts,
			},
			Message: &waE2E.Message{Conversation: proto.String("spoofed")},
		}
		if _, ok := extractProtocolEvent(context.Background(), lookup, now, spoof); ok {
			t.Fatal("direct message with mismatched sender and chat must be rejected")
		}
	})
}

func TestExtractPlaceholdersAndViewOncePrivacy(t *testing.T) {
	lookup := newFakeLocalLookup(testOwnADPN, testOwnLID)
	now := newFakeClock(time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC)).Now
	baseInfo := types.MessageInfo{
		MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
		ID:            "MSG-PLACEHOLDER",
		Timestamp:     time.Date(2026, 12, 19, 11, 0, 0, 0, time.UTC),
	}

	cases := []struct {
		name         string
		evt          *events.Message
		wantKind     ProtocolContentKind
		wantCaption  string
		wantFileName string
		wantMime     string
		wantDur      uint32
		wantViewOnce bool
		wantEphem    bool
		wantSpoiler  bool
	}{
		{
			name: "image with caption",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					ImageMessage: &waE2E.ImageMessage{
						Caption:       proto.String("Sunset"),
						URL:           proto.String("https://mmg.whatsapp.net/secret"),
						JPEGThumbnail: []byte("thumb"),
					},
				},
			},
			wantKind:    ProtocolContentImage,
			wantCaption: "Sunset",
		},
		{
			name: "video with duration and caption",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					VideoMessage: &waE2E.VideoMessage{
						Caption: proto.String("Clip"),
						Seconds: proto.Uint32(42),
					},
				},
			},
			wantKind:    ProtocolContentVideo,
			wantCaption: "Clip",
			wantDur:     42,
		},
		{
			name: "gif playback video",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					VideoMessage: &waE2E.VideoMessage{
						GifPlayback: proto.Bool(true),
						Caption:     proto.String("haha"),
					},
				},
			},
			wantKind:    ProtocolContentGIF,
			wantCaption: "haha",
		},
		{
			name: "circular video note ptv",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					PtvMessage: &waE2E.VideoMessage{Seconds: proto.Uint32(15)},
				},
			},
			wantKind: ProtocolContentVideoNote,
			wantDur:  15,
		},
		{
			name: "voice note PTT",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					AudioMessage: &waE2E.AudioMessage{
						PTT:     proto.Bool(true),
						Seconds: proto.Uint32(19),
					},
				},
			},
			wantKind: ProtocolContentVoiceNote,
			wantDur:  19,
		},
		{
			name: "regular audio file",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					AudioMessage: &waE2E.AudioMessage{
						PTT:     proto.Bool(false),
						Seconds: proto.Uint32(120),
					},
				},
			},
			wantKind: ProtocolContentAudio,
			wantDur:  120,
		},
		{
			name: "document with caption wrapper",
			evt: &events.Message{
				Info: baseInfo,
				RawMessage: &waE2E.Message{
					DocumentWithCaptionMessage: &waE2E.FutureProofMessage{
						Message: &waE2E.Message{
							DocumentMessage: &waE2E.DocumentMessage{
								FileName: proto.String("invoice.pdf"),
								Mimetype: proto.String("application/pdf"),
								Caption:  proto.String("Please review"),
							},
						},
					},
				},
			},
			wantKind:     ProtocolContentDocument,
			wantCaption:  "Please review",
			wantFileName: "invoice.pdf",
			wantMime:     "application/pdf",
		},
		{
			name: "sticker and lottie sticker",
			evt: &events.Message{
				Info: baseInfo,
				RawMessage: &waE2E.Message{
					LottieStickerMessage: &waE2E.FutureProofMessage{
						Message: &waE2E.Message{StickerMessage: &waE2E.StickerMessage{}},
					},
				},
			},
			wantKind: ProtocolContentSticker,
		},
		{
			name: "location with comment only",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					LocationMessage: &waE2E.LocationMessage{
						DegreesLatitude:  proto.Float64(52.3676),
						DegreesLongitude: proto.Float64(4.9041),
						Comment:          proto.String("Meet here"),
					},
				},
			},
			wantKind:    ProtocolContentLocation,
			wantCaption: "Meet here",
		},
		{
			name: "contact card",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					ContactMessage: &waE2E.ContactMessage{
						DisplayName: proto.String("Secret Contact"),
						Vcard:       proto.String("BEGIN:VCARD\nTEL:+31699999999\nEND:VCARD"),
					},
				},
			},
			wantKind: ProtocolContentContact,
		},
		{
			name: "poll creation",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					PollCreationMessageV3: &waE2E.PollCreationMessage{Name: proto.String("Dinner?")},
				},
			},
			wantKind: ProtocolContentPoll,
		},
		{
			name: "calendar event",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					EventMessage: &waE2E.EventMessage{Name: proto.String("Lunch")},
				},
			},
			wantKind: ProtocolContentEvent,
		},
		{
			name: "album and associated child image",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					AlbumMessage: &waE2E.AlbumMessage{ExpectedImageCount: proto.Uint32(3)},
				},
			},
			wantKind: ProtocolContentAlbum,
		},
		{
			name: "associated child image unwrapped cleanly",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					AssociatedChildMessage: &waE2E.FutureProofMessage{
						Message: &waE2E.Message{
							ImageMessage: &waE2E.ImageMessage{Caption: proto.String("Photo 1")},
						},
					},
				},
			},
			wantKind:    ProtocolContentImage,
			wantCaption: "Photo 1",
		},
		{
			name: "call log entry",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					CallLogMesssage: &waE2E.CallLogMessage{IsVideo: proto.Bool(false)},
				},
			},
			wantKind: ProtocolContentCall,
		},
		{
			name: "unsupported group invite",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					GroupInviteMessage: &waE2E.GroupInviteMessage{GroupName: proto.String("Club")},
				},
			},
			wantKind: ProtocolContentUnsupported,
		},
		{
			name: "spoiler hides inner text",
			evt: &events.Message{
				Info: baseInfo,
				RawMessage: &waE2E.Message{
					SpoilerMessage: &waE2E.FutureProofMessage{
						Message: &waE2E.Message{Conversation: proto.String("hidden spoiler")},
					},
				},
			},
			wantKind:    ProtocolContentUnsupported,
			wantSpoiler: true,
		},
		{
			name: "view-once v2 wrapper already unwrapped by whatsmeow NEVER extracts caption",
			evt: &events.Message{
				Info:       baseInfo,
				IsViewOnce: true,
				Message: &waE2E.Message{
					ImageMessage: &waE2E.ImageMessage{
						Caption: proto.String("TOP SECRET VIEW ONCE"),
					},
				},
				RawMessage: &waE2E.Message{
					ViewOnceMessageV2: &waE2E.FutureProofMessage{
						Message: &waE2E.Message{
							ImageMessage: &waE2E.ImageMessage{
								Caption: proto.String("TOP SECRET VIEW ONCE"),
							},
						},
					},
				},
			},
			wantKind:     ProtocolContentViewOnce,
			wantViewOnce: true,
		},
		{
			name: "ephemeral wrapping view-once v2 extension NEVER extracts voice duration or caption",
			evt: &events.Message{
				Info: baseInfo,
				RawMessage: &waE2E.Message{
					EphemeralMessage: &waE2E.FutureProofMessage{
						Message: &waE2E.Message{
							ViewOnceMessageV2Extension: &waE2E.FutureProofMessage{
								Message: &waE2E.Message{
									AudioMessage: &waE2E.AudioMessage{
										PTT:     proto.Bool(true),
										Seconds: proto.Uint32(33),
										Caption: proto.String("NEVER EXTRACT"),
									},
								},
							},
						},
					},
				},
			},
			wantKind:     ProtocolContentViewOnce,
			wantViewOnce: true,
			wantEphem:    true,
		},
		{
			name: "inner ImageMessage ViewOnce flag without wrapper NEVER extracts caption",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					ImageMessage: &waE2E.ImageMessage{
						ViewOnce: proto.Bool(true),
						Caption:  proto.String("SECRET CAPTION"),
					},
				},
			},
			wantKind:     ProtocolContentViewOnce,
			wantViewOnce: true,
		},
		{
			name: "inner ExtendedTextMessage ViewOnce flag NEVER extracts text",
			evt: &events.Message{
				Info: baseInfo,
				Message: &waE2E.Message{
					ExtendedTextMessage: &waE2E.ExtendedTextMessage{
						ViewOnce: proto.Bool(true),
						Text:     proto.String("SECRET TEXT"),
					},
				},
			},
			wantKind:     ProtocolContentViewOnce,
			wantViewOnce: true,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got, ok := extractProtocolEvent(context.Background(), lookup, now, tc.evt)
			if !ok {
				t.Fatal("expected event to be extracted")
			}
			m := got.(*ProtocolMessageEvent)
			if m.Content.Kind != tc.wantKind {
				t.Fatalf("Kind = %q, want %q", m.Content.Kind, tc.wantKind)
			}
			if m.Content.Text != "" {
				t.Fatalf("expected empty Text for placeholder/view-once, got %q", m.Content.Text)
			}
			if m.Content.Caption != tc.wantCaption {
				t.Fatalf("Caption = %q, want %q", m.Content.Caption, tc.wantCaption)
			}
			if m.Content.FileName != tc.wantFileName {
				t.Fatalf("FileName = %q, want %q", m.Content.FileName, tc.wantFileName)
			}
			if m.Content.MimeType != tc.wantMime {
				t.Fatalf("MimeType = %q, want %q", m.Content.MimeType, tc.wantMime)
			}
			if m.Content.DurationSeconds != tc.wantDur {
				t.Fatalf("DurationSeconds = %d, want %d", m.Content.DurationSeconds, tc.wantDur)
			}
			if m.Content.IsViewOnce != tc.wantViewOnce {
				t.Fatalf("IsViewOnce = %v, want %v", m.Content.IsViewOnce, tc.wantViewOnce)
			}
			if m.Content.IsEphemeral != tc.wantEphem {
				t.Fatalf("IsEphemeral = %v, want %v", m.Content.IsEphemeral, tc.wantEphem)
			}
			if m.Content.IsSpoiler != tc.wantSpoiler {
				t.Fatalf("IsSpoiler = %v, want %v", m.Content.IsSpoiler, tc.wantSpoiler)
			}
			if !m.Content.IsPlaceholder() {
				t.Fatal("expected IsPlaceholder() == true")
			}
		})
	}
}

func TestExtractEditsRevokesReactionsAndDeleteForMe(t *testing.T) {
	lookup := newFakeLocalLookup(testOwnADPN, testOwnLID)
	lookup.addLIDMapping(testPeerLID, testPeerPN)
	lookup.addLIDMapping(testOtherLID, testOtherPN)
	now := newFakeClock(time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC)).Now
	ts := time.Date(2026, 12, 19, 11, 45, 0, 0, time.UTC)

	t.Run("text edit with LID chat and PN key RemoteJID alias", func(t *testing.T) {
		editEvt := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testPeerLID, Sender: testPeerLID},
				ID:            "EDIT-ENV-1",
				Edit:          types.EditAttributeMessageEdit,
				Timestamp:     ts,
			},
			IsEdit: true,
			Message: &waE2E.Message{
				ProtocolMessage: &waE2E.ProtocolMessage{
					Type: waE2E.ProtocolMessage_MESSAGE_EDIT.Enum(),
					Key: &waCommon.MessageKey{
						RemoteJID: proto.String(testPeerPN.String()),
						FromMe:    proto.Bool(true),
						ID:        proto.String("ORIG-1"),
					},
					TimestampMS: proto.Int64(1797680000123),
					EditedMessage: &waE2E.Message{
						Conversation: proto.String("corrected text"),
					},
				},
			},
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, editEvt)
		if !ok {
			t.Fatal("expected edit event")
		}
		ed := got.(*ProtocolEditEvent)
		if ed.TargetMessageID != "ORIG-1" || ed.EnvelopeMessageID != "EDIT-ENV-1" {
			t.Fatalf("unexpected edit IDs: %+v", ed)
		}
		if ed.Content.Kind != ProtocolContentText || ed.Content.Text != "corrected text" {
			t.Fatalf("unexpected edit content: %+v", ed.Content)
		}
		if ed.EditTimestamp.UnixMilli() != 1797680000123 {
			t.Fatalf("unexpected edit timestamp: %v", ed.EditTimestamp)
		}
	})

	t.Run("caption edit on image", func(t *testing.T) {
		editEvt := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
				ID:            "EDIT-CAP-1",
				Timestamp:     ts,
			},
			Message: &waE2E.Message{
				EditedMessage: &waE2E.FutureProofMessage{
					Message: &waE2E.Message{
						ProtocolMessage: &waE2E.ProtocolMessage{
							Type: waE2E.ProtocolMessage_MESSAGE_EDIT.Enum(),
							Key: &waCommon.MessageKey{
								RemoteJID: proto.String(testPeerPN.String()),
								ID:        proto.String("IMG-1"),
							},
							EditedMessage: &waE2E.Message{
								ImageMessage: &waE2E.ImageMessage{Caption: proto.String("new caption")},
							},
						},
					},
				},
			},
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, editEvt)
		if !ok {
			t.Fatal("expected caption edit event")
		}
		ed := got.(*ProtocolEditEvent)
		if ed.Content.Kind != ProtocolContentImage || ed.Content.Caption != "new caption" {
			t.Fatalf("unexpected caption edit: %+v", ed.Content)
		}
	})

	t.Run("cross-chat spoofed edit and revoke rejected", func(t *testing.T) {
		spoofEdit := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
				ID:            "SPOOF-EDIT",
				Timestamp:     ts,
			},
			Message: &waE2E.Message{
				ProtocolMessage: &waE2E.ProtocolMessage{
					Type: waE2E.ProtocolMessage_MESSAGE_EDIT.Enum(),
					Key: &waCommon.MessageKey{
						RemoteJID: proto.String(testOtherPN.String()),
						ID:        proto.String("VICTIM-MSG"),
					},
					EditedMessage: &waE2E.Message{Conversation: proto.String("hijacked")},
				},
			},
		}
		if _, ok := extractProtocolEvent(context.Background(), lookup, now, spoofEdit); ok {
			t.Fatal("cross-chat spoofed edit must be rejected")
		}

		spoofRevoke := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
				ID:            "SPOOF-REVOKE",
				Timestamp:     ts,
			},
			Message: &waE2E.Message{
				ProtocolMessage: &waE2E.ProtocolMessage{
					Type: waE2E.ProtocolMessage_REVOKE.Enum(),
					Key: &waCommon.MessageKey{
						RemoteJID: proto.String(testGroupJID.String()),
						ID:        proto.String("GROUP-MSG"),
					},
				},
			},
		}
		if _, ok := extractProtocolEvent(context.Background(), lookup, now, spoofRevoke); ok {
			t.Fatal("cross-chat spoofed revoke must be rejected")
		}
	})

	t.Run("sender revoke and group admin revoke", func(t *testing.T) {
		senderRevoke := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
				ID:            "REV-ENV-1",
				Edit:          types.EditAttributeSenderRevoke,
				Timestamp:     ts,
			},
			Message: &waE2E.Message{
				ProtocolMessage: &waE2E.ProtocolMessage{
					Type: waE2E.ProtocolMessage_REVOKE.Enum(),
					Key: &waCommon.MessageKey{
						RemoteJID: proto.String(testPeerPN.String()),
						FromMe:    proto.Bool(true),
						ID:        proto.String("ORIG-2"),
					},
				},
			},
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, senderRevoke)
		if !ok {
			t.Fatal("expected sender revoke")
		}
		rev := got.(*ProtocolRevokeEvent)
		if rev.RevokeKind != ProtocolRevokeSender || rev.TargetMessageID != "ORIG-2" || rev.Actor.PN != testPeerPN {
			t.Fatalf("unexpected sender revoke: %+v", rev)
		}

		adminRevoke := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{
					Chat:    testGroupJID,
					Sender:  testPeerLID,
					IsGroup: true,
				},
				ID:        "REV-ENV-2",
				Edit:      types.EditAttributeAdminRevoke,
				Timestamp: ts,
			},
			Message: &waE2E.Message{
				ProtocolMessage: &waE2E.ProtocolMessage{
					Type: waE2E.ProtocolMessage_REVOKE.Enum(),
					Key: &waCommon.MessageKey{
						RemoteJID:   proto.String(testGroupJID.String()),
						FromMe:      proto.Bool(false),
						ID:          proto.String("ORIG-3"),
						Participant: proto.String(testOtherLID.String()),
					},
				},
			},
		}
		got, ok = extractProtocolEvent(context.Background(), lookup, now, adminRevoke)
		if !ok {
			t.Fatal("expected admin revoke")
		}
		rev = got.(*ProtocolRevokeEvent)
		if rev.RevokeKind != ProtocolRevokeAdmin || rev.TargetMessageID != "ORIG-3" ||
			rev.Actor.PN != testPeerPN || rev.TargetSender.PN != testOtherPN {
			t.Fatalf("unexpected admin revoke: %+v", rev)
		}

		// Admin revoke without Key.Participant must leave TargetSender empty, not copy Actor.
		adminRevokeNoPart := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{
					Chat:    testGroupJID,
					Sender:  testPeerLID,
					IsGroup: true,
				},
				ID:        "REV-ENV-3",
				Edit:      types.EditAttributeAdminRevoke,
				Timestamp: ts,
			},
			Message: &waE2E.Message{
				ProtocolMessage: &waE2E.ProtocolMessage{
					Type: waE2E.ProtocolMessage_REVOKE.Enum(),
					Key: &waCommon.MessageKey{
						RemoteJID: proto.String(testGroupJID.String()),
						FromMe:    proto.Bool(false),
						ID:        proto.String("ORIG-3B"),
					},
				},
			},
		}
		got, ok = extractProtocolEvent(context.Background(), lookup, now, adminRevokeNoPart)
		if !ok {
			t.Fatal("expected admin revoke without participant")
		}
		rev = got.(*ProtocolRevokeEvent)
		if rev.RevokeKind != ProtocolRevokeAdmin || !rev.TargetSender.RawJID.IsEmpty() {
			t.Fatalf("expected empty TargetSender when participant absent, got %+v", rev)
		}
	})

	t.Run("reaction add and remove", func(t *testing.T) {
		addReact := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testGroupJID, Sender: testPeerLID, IsGroup: true},
				ID:            "REACT-1",
				Timestamp:     ts,
			},
			Message: &waE2E.Message{
				ReactionMessage: &waE2E.ReactionMessage{
					Key: &waCommon.MessageKey{
						RemoteJID:   proto.String(testGroupJID.String()),
						ID:          proto.String("ORIG-4"),
						Participant: proto.String(testOtherLID.String()),
					},
					Text: proto.String("👍"),
				},
			},
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, addReact)
		if !ok {
			t.Fatal("expected reaction event")
		}
		re := got.(*ProtocolReactionEvent)
		if re.Emoji != "👍" || re.IsRemoval || re.TargetMessageID != "ORIG-4" || re.TargetSender.PN != testOtherPN {
			t.Fatalf("unexpected reaction: %+v", re)
		}

		remReact := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testGroupJID, Sender: testPeerLID, IsGroup: true},
				ID:            "REACT-2",
				Timestamp:     ts,
			},
			Message: &waE2E.Message{
				ReactionMessage: &waE2E.ReactionMessage{
					Key: &waCommon.MessageKey{
						RemoteJID: proto.String(testGroupJID.String()),
						ID:        proto.String("ORIG-4"),
					},
					Text: proto.String(""),
				},
			},
		}
		got, ok = extractProtocolEvent(context.Background(), lookup, now, remReact)
		if !ok {
			t.Fatal("expected reaction removal")
		}
		if !got.(*ProtocolReactionEvent).IsRemoval {
			t.Fatal("expected IsRemoval=true")
		}

		// Peer reacting to OUR message in a DM sets Key.FromMe=false from peer's perspective -> TargetSender is self.
		dmReactToUs := &events.Message{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testPeerLID, Sender: testPeerLID},
				ID:            "REACT-DM-1",
				Timestamp:     ts,
			},
			Message: &waE2E.Message{
				ReactionMessage: &waE2E.ReactionMessage{
					Key: &waCommon.MessageKey{
						RemoteJID: proto.String(testPeerLID.String()),
						FromMe:    proto.Bool(false),
						ID:        proto.String("OUR-MSG-1"),
					},
					Text: proto.String("❤️"),
				},
			},
		}
		got, ok = extractProtocolEvent(context.Background(), lookup, now, dmReactToUs)
		if !ok {
			t.Fatal("expected DM reaction event")
		}
		re = got.(*ProtocolReactionEvent)
		if !re.TargetSender.IsSelf || re.TargetSender.PN != testOwnPN {
			t.Fatalf("peer reaction with Key.FromMe=false should target our own message, got %+v", re.TargetSender)
		}
	})

	t.Run("delete for me appstate sync", func(t *testing.T) {
		dfm := &events.DeleteForMe{
			ChatJID:      testPeerPN,
			MessageID:    "DEL-1",
			IsFromMe:     true,
			Timestamp:    ts,
			FromFullSync: false,
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, dfm)
		if !ok {
			t.Fatal("expected DeleteForMe event")
		}
		ev := got.(*ProtocolDeleteForMeEvent)
		if ev.MessageID != "DEL-1" || ev.Chat.Peer.PN != testPeerPN {
			t.Fatalf("unexpected DeleteForMe: %+v", ev)
		}
	})
}

func TestExtractReceiptOriginsAndSemantics(t *testing.T) {
	lookup := newFakeLocalLookup(testOwnADPN, testOwnLID)
	lookup.addLIDMapping(testPeerLID, testPeerPN)
	now := newFakeClock(time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC)).Now
	ts := time.Date(2026, 12, 19, 11, 50, 0, 0, time.UTC)

	t.Run("direct peer delivered and read", func(t *testing.T) {
		evt := &events.Receipt{
			MessageSource: types.MessageSource{
				Chat:      testPeerLID,
				Sender:    types.JID{User: testPeerLIDUser, Device: 1, Server: types.HiddenUserServer},
				SenderAlt: testPeerPN,
			},
			MessageIDs: []types.MessageID{"M1", "M2", "M1", ""},
			Timestamp:  ts,
			Type:       types.ReceiptTypeDelivered,
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, evt)
		if !ok {
			t.Fatal("expected direct peer receipt")
		}
		rc := got.(*ProtocolReceiptEvent)
		if rc.Origin != ProtocolReceiptOriginPeer || rc.Kind != ProtocolReceiptDelivered {
			t.Fatalf("unexpected origin/kind: %+v", rc)
		}
		if !slices.Equal(rc.MessageIDs, []types.MessageID{"M1", "M2"}) {
			t.Fatalf("expected deduplicated non-empty IDs, got %+v", rc.MessageIDs)
		}
		if rc.Chat.Peer.PN != testPeerPN || rc.Chat.Peer.LID != testPeerLID {
			t.Fatalf("unexpected peer aliases: %+v", rc.Chat.Peer)
		}
	})

	t.Run("direct own-device read clears unread and never looks like peer receipt", func(t *testing.T) {
		for _, rt := range []types.ReceiptType{types.ReceiptTypeRead, types.ReceiptTypeReadSelf} {
			evt := &events.Receipt{
				MessageSource: types.MessageSource{
					Chat:         testPeerLID,
					Sender:       testOwnPN,
					IsFromMe:     true,
					RecipientAlt: testPeerPN,
				},
				MessageIDs: []types.MessageID{"IN-1"},
				Timestamp:  ts,
				Type:       rt,
			}
			got, ok := extractProtocolEvent(context.Background(), lookup, now, evt)
			if !ok {
				t.Fatalf("expected own-device read receipt for %q", rt)
			}
			rc := got.(*ProtocolReceiptEvent)
			if rc.Origin != ProtocolReceiptOriginOwnDevice || rc.Kind != ProtocolReceiptReadBySelf {
				t.Fatalf("for %q got origin=%q kind=%q", rt, rc.Origin, rc.Kind)
			}
			if rc.Chat.Peer.PN != testPeerPN || !rc.Actor.IsSelf || rc.MessageSender.PN != testPeerPN {
				t.Fatalf("unexpected own-device receipt fields: %+v", rc)
			}
		}
	})

	t.Run("own-device sender echo and delivered ignored", func(t *testing.T) {
		for _, rt := range []types.ReceiptType{types.ReceiptTypeSender, types.ReceiptTypeDelivered} {
			evt := &events.Receipt{
				MessageSource: types.MessageSource{
					Chat:     testPeerPN,
					Sender:   testOwnPN,
					IsFromMe: true,
				},
				MessageIDs: []types.MessageID{"OUT-1"},
				Timestamp:  ts,
				Type:       rt,
			}
			if _, ok := extractProtocolEvent(context.Background(), lookup, now, evt); ok {
				t.Fatalf("own-device receipt type %q on direct peer chat must be ignored", rt)
			}
		}
	})

	t.Run("self-chat delivered and read-self", func(t *testing.T) {
		evt := &events.Receipt{
			MessageSource: types.MessageSource{
				Chat:     testOwnPN,
				Sender:   testOwnPN,
				IsFromMe: true,
			},
			MessageIDs: []types.MessageID{"SELF-1"},
			Timestamp:  ts,
			Type:       types.ReceiptTypeReadSelf,
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, evt)
		if !ok {
			t.Fatal("expected self-chat read-self receipt")
		}
		rc := got.(*ProtocolReceiptEvent)
		if rc.Origin != ProtocolReceiptOriginSelfChat || rc.Kind != ProtocolReceiptRead || !rc.Chat.IsSelfChat {
			t.Fatalf("unexpected self-chat receipt: %+v", rc)
		}
	})

	t.Run("direct receipt with mismatched sender rejected", func(t *testing.T) {
		spoof := &events.Receipt{
			MessageSource: types.MessageSource{
				Chat:   testPeerPN,
				Sender: testOtherPN,
			},
			MessageIDs: []types.MessageID{"OUT-1"},
			Timestamp:  ts,
			Type:       types.ReceiptTypeRead,
		}
		if _, ok := extractProtocolEvent(context.Background(), lookup, now, spoof); ok {
			t.Fatal("mismatched direct receipt sender must be rejected")
		}
	})

	t.Run("group peer receipt vs group own-device read vs grouped own LID", func(t *testing.T) {
		peerGrp := &events.Receipt{
			MessageSource: types.MessageSource{
				Chat:    testGroupJID,
				Sender:  testPeerLID,
				IsGroup: true,
			},
			MessageIDs: []types.MessageID{"G1"},
			Timestamp:  ts,
			Type:       types.ReceiptTypeRead,
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, now, peerGrp)
		if !ok {
			t.Fatal("expected group peer receipt")
		}
		rc := got.(*ProtocolReceiptEvent)
		if rc.Origin != ProtocolReceiptOriginPeer || rc.Kind != ProtocolReceiptRead || rc.Actor.PN != testPeerPN {
			t.Fatalf("unexpected group peer receipt: %+v", rc)
		}

		// Grouped receipt where IsFromMe wasn't set by whatsmeow, but Sender is ownLID!
		ownGrpDelivered := &events.Receipt{
			MessageSource: types.MessageSource{
				Chat:     testGroupJID,
				Sender:   testOwnLID,
				IsGroup:  true,
				IsFromMe: false,
			},
			MessageIDs: []types.MessageID{"G1"},
			Timestamp:  ts,
			Type:       types.ReceiptTypeDelivered,
		}
		if _, ok := extractProtocolEvent(context.Background(), lookup, now, ownGrpDelivered); ok {
			t.Fatal("own LID in group delivered receipt must never be treated as peer delivery")
		}

		ownGrpRead := &events.Receipt{
			MessageSource: types.MessageSource{
				Chat:     testGroupJID,
				Sender:   testOwnLID,
				IsGroup:  true,
				IsFromMe: true,
			},
			MessageSender: testPeerLID,
			MessageIDs:    []types.MessageID{"G2"},
			Timestamp:     ts,
			Type:          types.ReceiptTypeReadSelf,
		}
		got, ok = extractProtocolEvent(context.Background(), lookup, now, ownGrpRead)
		if !ok {
			t.Fatal("expected group own-device read receipt")
		}
		rc = got.(*ProtocolReceiptEvent)
		if rc.Origin != ProtocolReceiptOriginOwnDevice || rc.Kind != ProtocolReceiptReadBySelf || rc.MessageSender.PN != testPeerPN {
			t.Fatalf("unexpected group own-device read receipt: %+v", rc)
		}
	})

	t.Run("internal receipt types ignored", func(t *testing.T) {
		for _, rt := range []types.ReceiptType{
			types.ReceiptTypeRetry,
			types.ReceiptTypeInactive,
			types.ReceiptTypeServerError,
			types.ReceiptTypePeerMsg,
			types.ReceiptTypeHistorySync,
			types.ReceiptType("unknown"),
		} {
			evt := &events.Receipt{
				MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
				MessageIDs:    []types.MessageID{"X1"},
				Timestamp:     ts,
				Type:          rt,
			}
			if _, ok := extractProtocolEvent(context.Background(), lookup, now, evt); ok {
				t.Fatalf("internal receipt type %q must be ignored", rt)
			}
		}
	})
}

func TestExtractTypingAppStateGroupsContactsAndExclusions(t *testing.T) {
	clock := newFakeClock(time.Date(2026, 12, 19, 12, 34, 56, 0, time.UTC))
	lookup := newFakeLocalLookup(testOwnADPN, testOwnLID)
	lookup.addLIDMapping(testPeerLID, testPeerPN)

	t.Run("typing direct and group, excluding self", func(t *testing.T) {
		directTyping := &events.ChatPresence{
			MessageSource: types.MessageSource{Chat: testPeerLID, Sender: testPeerLID},
			State:         types.ChatPresenceComposing,
			Media:         types.ChatPresenceMediaAudio,
		}
		got, ok := extractProtocolEvent(context.Background(), lookup, clock.Now, directTyping)
		if !ok {
			t.Fatal("expected direct typing")
		}
		ty := got.(*ProtocolTypingEvent)
		if ty.State != ProtocolTypingComposing || ty.Media != ProtocolTypingMediaAudio || !ty.ObservedAt.Equal(clock.Now()) {
			t.Fatalf("unexpected typing event: %+v", ty)
		}

		groupTyping := &events.ChatPresence{
			MessageSource: types.MessageSource{Chat: testGroupJID, Sender: testPeerLID, IsGroup: true},
			State:         types.ChatPresencePaused,
			Media:         types.ChatPresenceMediaText,
		}
		got, ok = extractProtocolEvent(context.Background(), lookup, clock.Now, groupTyping)
		if !ok {
			t.Fatal("expected group typing")
		}
		ty = got.(*ProtocolTypingEvent)
		if ty.Chat.Kind != ProtocolChatGroup || ty.Sender.PN != testPeerPN || ty.State != ProtocolTypingPaused {
			t.Fatalf("unexpected group typing: %+v", ty)
		}

		ownTyping := &events.ChatPresence{
			MessageSource: types.MessageSource{Chat: testGroupJID, Sender: testOwnLID, IsGroup: true},
			State:         types.ChatPresenceComposing,
		}
		if _, ok := extractProtocolEvent(context.Background(), lookup, clock.Now, ownTyping); ok {
			t.Fatal("own typing event must be ignored")
		}
	})

	t.Run("MarkChatAsRead, JoinedGroup, GroupInfo, Contact, PushName, BusinessName, IdentityChange, Undecryptable", func(t *testing.T) {
		ts := time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC)

		got, ok := extractProtocolEvent(context.Background(), lookup, clock.Now, &events.MarkChatAsRead{
			JID:       testPeerLID,
			Timestamp: ts,
			Action: &waSyncAction.MarkChatAsReadAction{
				Read: proto.Bool(true),
				MessageRange: &waSyncAction.SyncActionMessageRange{
					LastMessageTimestamp: proto.Int64(1797681000),
				},
			},
		})
		if !ok {
			t.Fatal("expected MarkChatAsRead")
		}
		mrs := got.(*ProtocolChatReadStateEvent)
		if !mrs.Read || mrs.Chat.Peer.PN != testPeerPN || mrs.LastMessageTimestamp.Unix() != 1797681000 {
			t.Fatalf("unexpected MarkChatAsRead: %+v", mrs)
		}

		got, ok = extractProtocolEvent(context.Background(), lookup, clock.Now, &events.JoinedGroup{
			Reason: "invite",
			GroupInfo: types.GroupInfo{
				JID:       testGroupJID,
				GroupName: types.GroupName{Name: "Family"},
				Participants: []types.GroupParticipant{
					{JID: testOwnLID, LID: testOwnLID, PhoneNumber: testOwnPN},
					{JID: testPeerLID, LID: testPeerLID, PhoneNumber: testPeerPN, IsAdmin: true},
				},
			},
		})
		if !ok {
			t.Fatal("expected JoinedGroup")
		}
		jg := got.(*ProtocolGroupJoinedEvent)
		if jg.Group.Name != "Family" || !jg.Group.CanSend || !jg.Group.SelfIsMember {
			t.Fatalf("unexpected JoinedGroup: %+v", jg)
		}

		got, ok = extractProtocolEvent(context.Background(), lookup, clock.Now, &events.GroupInfo{
			JID:       testGroupJID,
			Timestamp: ts,
			Announce:  &types.GroupAnnounce{IsAnnounce: true},
			Leave:     []types.JID{testOwnLID},
			Demote:    []types.JID{testPeerLID},
		})
		if !ok {
			t.Fatal("expected GroupInfo")
		}
		gu := got.(*ProtocolGroupUpdateEvent)
		if !gu.AnnounceChanged || !gu.IsAnnounceOnly || !gu.SelfLeft || len(gu.Demoted) != 1 {
			t.Fatalf("unexpected GroupUpdate: %+v", gu)
		}

		got, ok = extractProtocolEvent(context.Background(), lookup, clock.Now, &events.Contact{
			JID:       testOtherPN,
			Timestamp: ts,
			Action: &waSyncAction.ContactAction{
				FullName:  proto.String("Bob Example"),
				FirstName: proto.String("Bob"),
				LidJID:    proto.String(testOtherLID.String()),
				PnJID:     proto.String(testOtherPN.String()),
			},
		})
		if !ok {
			t.Fatal("expected Contact update")
		}
		cu := got.(*ProtocolContactUpdateEvent)
		if cu.FullName != "Bob Example" || len(cu.IdentityMappings) != 1 || cu.IdentityMappings[0].LID != testOtherLID {
			t.Fatalf("unexpected ContactUpdate: %+v", cu)
		}

		got, ok = extractProtocolEvent(context.Background(), lookup, clock.Now, &events.PushName{
			JID:         testPeerLID,
			JIDAlt:      testPeerPN,
			NewPushName: "Alice New",
		})
		if !ok || got.(*ProtocolPushNameEvent).PushName != "Alice New" {
			t.Fatalf("unexpected PushName: %+v ok=%v", got, ok)
		}

		got, ok = extractProtocolEvent(context.Background(), lookup, clock.Now, &events.BusinessName{
			JID:             testPeerPN,
			NewBusinessName: "Alice Shop",
		})
		if !ok || got.(*ProtocolBusinessNameEvent).BusinessName != "Alice Shop" {
			t.Fatalf("unexpected BusinessName: %+v ok=%v", got, ok)
		}

		got, ok = extractProtocolEvent(context.Background(), lookup, clock.Now, &events.IdentityChange{
			JID:       types.JID{User: testPeerPhoneDigits, Device: 3, Server: types.DefaultUserServer},
			Timestamp: ts,
			Implicit:  true,
		})
		if !ok {
			t.Fatal("expected IdentityChange")
		}
		ic := got.(*ProtocolIdentityChangeEvent)
		if ic.Peer.PN != testPeerPN || ic.Device != 3 || !ic.Implicit {
			t.Fatalf("unexpected IdentityChange: %+v", ic)
		}

		// Undecryptable: view_once -> view_once placeholder; hide -> ignored; normal -> unavailable.
		got, ok = extractProtocolEvent(context.Background(), lookup, clock.Now, &events.UndecryptableMessage{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
				ID:            "UND-VO",
				Timestamp:     ts,
			},
			IsUnavailable:   true,
			UnavailableType: events.UnavailableTypeViewOnce,
		})
		if !ok || got.(*ProtocolMessageEvent).Content.Kind != ProtocolContentViewOnce {
			t.Fatalf("expected view_once for view-once unavailable message, got %+v", got)
		}
		if _, ok := extractProtocolEvent(context.Background(), lookup, clock.Now, &events.UndecryptableMessage{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
				ID:            "UND-HIDE",
				Timestamp:     ts,
			},
			DecryptFailMode: events.DecryptFailHide,
		}); ok {
			t.Fatal("DecryptFailHide undecryptable event must be ignored")
		}
		got, ok = extractProtocolEvent(context.Background(), lookup, clock.Now, &events.UndecryptableMessage{
			Info: types.MessageInfo{
				MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
				ID:            "UND-DROP",
				Timestamp:     ts,
			},
			IsUnavailable:   true,
			UnavailableType: events.UnavailableTypeSenderDrop,
		})
		if !ok || got.(*ProtocolMessageEvent).Content.Kind != ProtocolContentUnavailable ||
			got.(*ProtocolMessageEvent).Content.UnavailableReason != string(events.UnavailableTypeSenderDrop) {
			t.Fatalf("expected unavailable placeholder, got %+v", got)
		}
	})

	t.Run("excluded chats, newsletters, statuses, broadcasts, bots, and control events", func(t *testing.T) {
		ts := time.Date(2026, 12, 19, 12, 0, 0, 0, time.UTC)
		excludedEvents := []any{
			// Status broadcast
			&events.Message{
				Info: types.MessageInfo{
					MessageSource: types.MessageSource{Chat: types.StatusBroadcastJID, Sender: testPeerPN, IsGroup: true},
					ID:            "EX-1",
					Timestamp:     ts,
				},
				Message: &waE2E.Message{Conversation: proto.String("my status")},
			},
			// Broadcast list
			&events.Message{
				Info: types.MessageInfo{
					MessageSource: types.MessageSource{Chat: types.NewJID("1700000000", types.BroadcastServer), Sender: testPeerPN, IsGroup: true},
					ID:            "EX-2",
					Timestamp:     ts,
				},
				Message: &waE2E.Message{Conversation: proto.String("broadcast")},
			},
			// Newsletter
			&events.Message{
				Info: types.MessageInfo{
					MessageSource: types.MessageSource{Chat: types.NewJID("120363000000000099", types.NewsletterServer), Sender: types.NewJID("120363000000000099", types.NewsletterServer)},
					ID:            "EX-3",
					Timestamp:     ts,
				},
				Message: &waE2E.Message{Conversation: proto.String("channel post")},
			},
			// Bot target / Meta AI
			&events.Message{
				Info: types.MessageInfo{
					MessageSource: types.MessageSource{Chat: types.MetaAIJID, Sender: types.MetaAIJID},
					ID:            "EX-4",
					Timestamp:     ts,
				},
				Message: &waE2E.Message{Conversation: proto.String("hi from bot")},
			},
			// Companion DeviceSentMessage to status@broadcast
			&events.Message{
				Info: types.MessageInfo{
					MessageSource: types.MessageSource{Chat: testOwnPN, Sender: testOwnPN, IsFromMe: true},
					ID:            "EX-5",
					Timestamp:     ts,
				},
				RawMessage: &waE2E.Message{
					DeviceSentMessage: &waE2E.DeviceSentMessage{
						DestinationJID: proto.String(types.StatusBroadcastJID.String()),
						Message:        &waE2E.Message{Conversation: proto.String("status post")},
					},
				},
			},
			// Peer control message
			&events.Message{
				Info: types.MessageInfo{
					MessageSource: types.MessageSource{Chat: testOwnPN, Sender: testOwnPN, IsFromMe: true},
					ID:            "EX-6",
					Category:      "peer",
					Timestamp:     ts,
				},
				Message: &waE2E.Message{
					ProtocolMessage: &waE2E.ProtocolMessage{
						Type: waE2E.ProtocolMessage_HISTORY_SYNC_NOTIFICATION.Enum(),
					},
				},
			},
			// StanzaTag status
			&events.Message{
				Info: types.MessageInfo{
					MessageSource: types.MessageSource{Chat: testPeerPN, Sender: testPeerPN},
					ID:            "EX-7",
					StanzaTag:     "status",
					Timestamp:     ts,
				},
				Message: &waE2E.Message{Conversation: proto.String("status stanza")},
			},
			// BotInvokeMessage
			&events.Message{
				Info: types.MessageInfo{
					MessageSource: types.MessageSource{Chat: testGroupJID, Sender: testPeerPN, IsGroup: true},
					ID:            "EX-8",
					Timestamp:     ts,
				},
				IsBotInvoke: true,
				Message:     &waE2E.Message{Conversation: proto.String("@Meta AI hi")},
			},
			// HistorySync, MediaRetry, NewsletterLiveUpdate, CallOffer, Connected, LoggedOut
			&events.HistorySync{Data: &waHistorySync.HistorySync{}},
			&events.MediaRetry{MessageID: "MR-1"},
			&events.NewsletterLiveUpdate{JID: types.NewJID("120363000000000099", types.NewsletterServer)},
			&events.CallOffer{},
			&events.Connected{},
			&events.LoggedOut{},
			&events.Contact{JID: types.MetaAIJID, Action: &waSyncAction.ContactAction{FullName: proto.String("Meta AI")}},
			&events.MarkChatAsRead{JID: types.StatusBroadcastJID, Action: &waSyncAction.MarkChatAsReadAction{Read: proto.Bool(true)}},
			&events.ChatPresence{MessageSource: types.MessageSource{Chat: types.MetaAIJID, Sender: types.MetaAIJID}, State: types.ChatPresenceComposing},
		}

		for i, evt := range excludedEvents {
			if got, ok := extractProtocolEvent(context.Background(), lookup, clock.Now, evt); ok {
				t.Errorf("case %d (%T): expected excluded event to be ignored, got %#v", i, evt, got)
			}
		}
	})
}
