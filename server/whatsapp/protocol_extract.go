package main

import (
	"context"
	"strings"
	"time"

	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
)

// extractProtocolEvent extracts a typed internal protocol event from a raw
// whatsmeow event using strictly local (non-network) identity lookups.
//
// It never mutates rawEvt, never spawns goroutines, and never performs network
// I/O, so it is safe to call synchronously from whatsmeow event handlers.
func extractProtocolEvent(
	ctx context.Context,
	lookup waLocalLookup,
	now func() time.Time,
	rawEvt any,
) (ProtocolEvent, bool) {
	if rawEvt == nil {
		return nil, false
	}
	if ctx == nil {
		ctx = context.Background()
	}
	if now == nil {
		now = time.Now
	}

	switch evt := rawEvt.(type) {
	case *events.Message:
		return extractMessageEvent(ctx, lookup, evt)
	case *events.UndecryptableMessage:
		return extractUndecryptableMessageEvent(ctx, lookup, evt)
	case *events.Receipt:
		return extractReceiptEvent(ctx, lookup, evt)
	case *events.ChatPresence:
		return extractTypingEvent(ctx, lookup, now, evt)
	case *events.MarkChatAsRead:
		return extractMarkChatAsReadEvent(ctx, lookup, evt)
	case *events.DeleteForMe:
		return extractDeleteForMeEvent(ctx, lookup, evt)
	case *events.JoinedGroup:
		return extractJoinedGroupEvent(ctx, lookup, evt)
	case *events.GroupInfo:
		return extractGroupUpdateEvent(ctx, lookup, evt)
	case *events.Contact:
		return extractContactUpdateEvent(ctx, lookup, evt)
	case *events.PushName:
		return extractPushNameEvent(ctx, lookup, evt)
	case *events.BusinessName:
		return extractBusinessNameEvent(ctx, lookup, evt)
	case *events.IdentityChange:
		return extractIdentityChangeEvent(ctx, lookup, evt)
	default:
		// Connection/pairing/history/newsletter/call-signaling events are either
		// owned by service.go or intentionally excluded.
		return nil, false
	}
}

func utcOrZero(t time.Time) time.Time {
	if t.IsZero() {
		return time.Time{}
	}
	return t.UTC()
}

func isExcludedMessageInfo(info types.MessageInfo) bool {
	if info.ID == "" {
		return true
	}
	if info.StanzaTag != "" && info.StanzaTag != "message" {
		return true
	}
	if info.Category == "peer" {
		return true
	}
	if info.MsgBotInfo.EditType != "" || info.MsgBotInfo.ClientThreadID != "" {
		return true
	}
	if info.Edit == types.EditAttributeAdminEdit {
		return true
	}
	if !info.Chat.IsEmpty() {
		switch info.Chat.Server {
		case types.BroadcastServer, types.NewsletterServer, types.BotServer:
			return true
		}
		if info.Chat.ToNonAD().IsBot() {
			return true
		}
	}
	if !info.Sender.IsEmpty() {
		switch info.Sender.Server {
		case types.BroadcastServer, types.NewsletterServer, types.BotServer:
			return true
		}
		if info.Sender.ToNonAD().IsBot() {
			return true
		}
	}
	return false
}

type unwrappedEnvelope struct {
	inner          *waE2E.Message
	destinationJID string
	isViewOnce     bool
	isEphemeral    bool
	isSpoiler      bool
	isEdit         bool
	isBotInvoke    bool
}

// inspectMessageEnvelope walks FutureProofMessage wrappers read-only without
// mutating evt or evt.RawMessage/evt.Message. As soon as any view-once wrapper
// is encountered, traversal stops so no view-once payload is inspected.
func inspectMessageEnvelope(evt *events.Message) unwrappedEnvelope {
	out := unwrappedEnvelope{
		isViewOnce:  evt.IsViewOnce || evt.IsViewOnceV2 || evt.IsViewOnceV2Extension,
		isEphemeral: evt.IsEphemeral,
		isSpoiler:   evt.IsSpoiler,
		isEdit:      evt.IsEdit,
		isBotInvoke: evt.IsBotInvoke,
	}
	if evt.Info.DeviceSentMeta != nil {
		out.destinationJID = strings.TrimSpace(evt.Info.DeviceSentMeta.DestinationJID)
	}

	// Scan RawMessage first when present so wrapper flags and DestinationJID
	// are preserved even if the caller did not invoke evt.UnwrapRaw().
	if evt.RawMessage != nil {
		rawUnwrapped := unwrapMessageReadOnly(evt.RawMessage)
		if out.destinationJID == "" {
			out.destinationJID = rawUnwrapped.destinationJID
		}
		out.isViewOnce = out.isViewOnce || rawUnwrapped.isViewOnce
		out.isEphemeral = out.isEphemeral || rawUnwrapped.isEphemeral
		out.isSpoiler = out.isSpoiler || rawUnwrapped.isSpoiler
		out.isEdit = out.isEdit || rawUnwrapped.isEdit
		out.isBotInvoke = out.isBotInvoke || rawUnwrapped.isBotInvoke
		if out.isViewOnce {
			return out
		}
		if evt.Message == nil {
			out.inner = rawUnwrapped.inner
			return out
		}
	}

	if out.isViewOnce {
		return out
	}

	if evt.Message != nil {
		msgUnwrapped := unwrapMessageReadOnly(evt.Message)
		if out.destinationJID == "" {
			out.destinationJID = msgUnwrapped.destinationJID
		}
		out.isViewOnce = out.isViewOnce || msgUnwrapped.isViewOnce
		out.isEphemeral = out.isEphemeral || msgUnwrapped.isEphemeral
		out.isSpoiler = out.isSpoiler || msgUnwrapped.isSpoiler
		out.isEdit = out.isEdit || msgUnwrapped.isEdit
		out.isBotInvoke = out.isBotInvoke || msgUnwrapped.isBotInvoke
		if out.isViewOnce {
			return out
		}
		out.inner = msgUnwrapped.inner
	}
	return out
}

func unwrapMessageReadOnly(msg *waE2E.Message) unwrappedEnvelope {
	var out unwrappedEnvelope
	cur := msg
	for depth := 0; depth < maxMessageUnwrapDepth && cur != nil; depth++ {
		if dsm := cur.GetDeviceSentMessage(); dsm != nil && dsm.GetMessage() != nil {
			if out.destinationJID == "" {
				out.destinationJID = strings.TrimSpace(dsm.GetDestinationJID())
			}
			cur = dsm.GetMessage()
			continue
		}
		if cur.GetViewOnceMessage() != nil ||
			cur.GetViewOnceMessageV2() != nil ||
			cur.GetViewOnceMessageV2Extension() != nil {
			out.isViewOnce = true
			out.inner = nil
			return out
		}
		if eph := cur.GetEphemeralMessage(); eph != nil && eph.GetMessage() != nil {
			out.isEphemeral = true
			cur = eph.GetMessage()
			continue
		}
		if sp := cur.GetSpoilerMessage(); sp != nil {
			out.isSpoiler = true
			out.inner = cur
			return out
		}
		if bi := cur.GetBotInvokeMessage(); bi != nil && bi.GetMessage() != nil {
			out.isBotInvoke = true
			cur = bi.GetMessage()
			continue
		}
		if bf := cur.GetBotForwardedMessage(); bf != nil && bf.GetMessage() != nil {
			cur = bf.GetMessage()
			continue
		}
		if gm := cur.GetGroupMentionedMessage(); gm != nil && gm.GetMessage() != nil {
			cur = gm.GetMessage()
			continue
		}
		if dwc := cur.GetDocumentWithCaptionMessage(); dwc != nil && dwc.GetMessage() != nil {
			cur = dwc.GetMessage()
			continue
		}
		if ls := cur.GetLottieStickerMessage(); ls != nil && ls.GetMessage() != nil {
			cur = ls.GetMessage()
			continue
		}
		if as := cur.GetAudioStickerMessage(); as != nil && as.GetMessage() != nil {
			cur = as.GetMessage()
			continue
		}
		if ac := cur.GetAssociatedChildMessage(); ac != nil && ac.GetMessage() != nil {
			cur = ac.GetMessage()
			continue
		}
		if ed := cur.GetEditedMessage(); ed != nil && ed.GetMessage() != nil {
			out.isEdit = true
			cur = ed.GetMessage()
			continue
		}
		break
	}
	out.inner = cur
	return out
}

type resolvedMessageParticipants struct {
	chat            ProtocolChatIdentity
	sender          ProtocolPeerIdentity
	senderDevice    uint16
	isFromMe        bool
	fromThisDevice  bool
	isCompanionSync bool
	mappings        []ProtocolIdentityMapping
}

func resolveMessageParticipants(
	ctx context.Context,
	lookup waLocalLookup,
	info types.MessageInfo,
	destinationJIDRaw string,
) (resolvedMessageParticipants, bool) {
	ownPN, ownLID, ownDevice := ownAccountJIDs(ctx, lookup)

	var destJID types.JID
	if destinationJIDRaw != "" {
		// DeviceSentMessage comes from the decrypted body. Only a message
		// from our own account can supply a companion destination.
		if !info.IsFromMe || !isOwnUserJID(info.Sender, ownPN, ownLID) {
			return resolvedMessageParticipants{}, false
		}
		parsed, err := types.ParseJID(destinationJIDRaw)
		if err != nil {
			return resolvedMessageParticipants{}, false
		}
		destJID = parsed.ToNonAD()
		if !isValidChatJID(destJID) {
			return resolvedMessageParticipants{}, false
		}
		if info.IsGroup || info.Chat.Server == types.GroupServer {
			if destJID != info.Chat {
				return resolvedMessageParticipants{}, false
			}
		} else if destJID.Server == types.GroupServer && !info.Chat.IsEmpty() && !isOwnUserJID(info.Chat, ownPN, ownLID) {
			return resolvedMessageParticipants{}, false
		}
	}

	isGroup := info.IsGroup || info.Chat.Server == types.GroupServer || (!destJID.IsEmpty() && destJID.Server == types.GroupServer)

	if isGroup {
		groupJID := info.Chat
		if !isValidGroupJID(groupJID) && isValidGroupJID(destJID) {
			groupJID = destJID
		}
		chat, ok := buildGroupChatIdentity(groupJID)
		if !ok {
			return resolvedMessageParticipants{}, false
		}
		sender, senderMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, info.Sender, info.SenderAlt)
		if !ok {
			return resolvedMessageParticipants{}, false
		}
		isFromMe := info.IsFromMe || sender.IsSelf
		senderDevice := info.Sender.Device
		fromThisDevice := isFromMe && ownDevice != 0 && senderDevice == ownDevice
		return resolvedMessageParticipants{
			chat:            chat,
			sender:          sender,
			senderDevice:    senderDevice,
			isFromMe:        isFromMe,
			fromThisDevice:  fromThisDevice,
			isCompanionSync: isFromMe && !fromThisDevice,
			mappings:        appendUniqueMappings(nil, senderMaps...),
		}, true
	}

	isFromMe := info.IsFromMe || isOwnUserJID(info.Sender, ownPN, ownLID)
	if isFromMe {
		senderPrimary := info.Sender
		if !isValidDirectUserJID(senderPrimary) {
			if !ownPN.IsEmpty() {
				senderPrimary = ownPN
			} else if !ownLID.IsEmpty() {
				senderPrimary = ownLID
			}
		}
		sender, senderMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, senderPrimary, info.SenderAlt)
		if !ok {
			return resolvedMessageParticipants{}, false
		}

		chatPrimary := info.Chat
		chatAlts := make([]types.JID, 0, 2)
		if !info.RecipientAlt.IsEmpty() {
			chatAlts = append(chatAlts, info.RecipientAlt)
		}
		if !destJID.IsEmpty() {
			if !isValidDirectUserJID(destJID) {
				return resolvedMessageParticipants{}, false
			}
			if (chatPrimary.IsEmpty() || isOwnUserJID(chatPrimary, ownPN, ownLID)) && !isOwnUserJID(destJID, ownPN, ownLID) {
				chatPrimary = destJID
			} else if isOwnUserJID(destJID, ownPN, ownLID) {
				if !chatPrimary.IsEmpty() && !isOwnUserJID(chatPrimary, ownPN, ownLID) {
					return resolvedMessageParticipants{}, false
				}
			} else {
				if chatPrimary.ToNonAD().Server == destJID.Server && chatPrimary.ToNonAD() != destJID {
					return resolvedMessageParticipants{}, false
				}
				if !info.RecipientAlt.IsEmpty() && info.RecipientAlt.ToNonAD().Server == destJID.Server && info.RecipientAlt.ToNonAD() != destJID {
					return resolvedMessageParticipants{}, false
				}
				if chatPrimary.ToNonAD().Server != destJID.Server {
					chatAlts = append(chatAlts, destJID)
				}
			}
		}

		chatPeer, chatMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, chatPrimary, chatAlts...)
		if !ok {
			return resolvedMessageParticipants{}, false
		}
		senderDevice := info.Sender.Device
		fromThisDevice := ownDevice != 0 && senderDevice == ownDevice
		mappings := appendUniqueMappings(nil, senderMaps...)
		mappings = appendUniqueMappings(mappings, chatMaps...)
		return resolvedMessageParticipants{
			chat:            buildDirectChatIdentity(chatPeer),
			sender:          sender,
			senderDevice:    senderDevice,
			isFromMe:        true,
			fromThisDevice:  fromThisDevice,
			isCompanionSync: !fromThisDevice,
			mappings:        mappings,
		}, true
	}

	// Incoming direct message from another user.
	chatPrimary := info.Chat
	senderPrimary := info.Sender
	if chatPrimary.IsEmpty() {
		chatPrimary = senderPrimary
	}
	if senderPrimary.IsEmpty() {
		senderPrimary = chatPrimary
	}
	sender, senderMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, senderPrimary, info.SenderAlt)
	if !ok {
		return resolvedMessageParticipants{}, false
	}
	chatPeer, chatMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, chatPrimary, info.SenderAlt)
	if !ok {
		return resolvedMessageParticipants{}, false
	}
	if !peersMatch(chatPeer, sender) {
		return resolvedMessageParticipants{}, false
	}
	// Combine complementary aliases when chat and sender came on opposite sides (PN vs LID).
	combinedPeer, combinedMaps := mergeMatchingPeers(chatPeer, sender)
	mappings := appendUniqueMappings(nil, senderMaps...)
	mappings = appendUniqueMappings(mappings, chatMaps...)
	mappings = appendUniqueMappings(mappings, combinedMaps...)
	return resolvedMessageParticipants{
		chat:         buildDirectChatIdentity(combinedPeer),
		sender:       combinedPeer,
		senderDevice: info.Sender.Device,
		isFromMe:     false,
		mappings:     mappings,
	}, true
}

func mergeMatchingPeers(a, b ProtocolPeerIdentity) (ProtocolPeerIdentity, []ProtocolIdentityMapping) {
	merged := a
	if merged.PN.IsEmpty() {
		merged.PN = b.PN
	}
	if merged.LID.IsEmpty() {
		merged.LID = b.LID
	}
	if merged.RawJID.IsEmpty() {
		merged.RawJID = b.RawJID
	}
	merged.E164, _ = e164FromPNJID(merged.PN)
	merged.Aliases = buildPeerAliases(merged.RawJID, merged.PN, merged.LID)
	merged.IsSelf = a.IsSelf || b.IsSelf
	var mappings []ProtocolIdentityMapping
	if !merged.PN.IsEmpty() && !merged.LID.IsEmpty() {
		mappings = []ProtocolIdentityMapping{{LID: merged.LID, PN: merged.PN}}
	}
	return merged, mappings
}

func extractMessageEvent(ctx context.Context, lookup waLocalLookup, evt *events.Message) (ProtocolEvent, bool) {
	if evt == nil || isExcludedMessageInfo(evt.Info) {
		return nil, false
	}
	if evt.Message == nil && evt.RawMessage == nil {
		return nil, false
	}

	env := inspectMessageEnvelope(evt)
	if env.isBotInvoke {
		return nil, false
	}

	parts, ok := resolveMessageParticipants(ctx, lookup, evt.Info, env.destinationJID)
	if !ok {
		return nil, false
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)

	// View-once privacy: NEVER inspect or extract inner content/captions.
	if env.isViewOnce {
		return &ProtocolMessageEvent{
			Chat:                 parts.chat,
			Sender:               parts.sender,
			SenderDevice:         parts.senderDevice,
			IsFromMe:             parts.isFromMe,
			FromThisDevice:       parts.fromThisDevice,
			IsCompanionSync:      parts.isCompanionSync,
			MessageID:            evt.Info.ID,
			Timestamp:            utcOrZero(evt.Info.Timestamp),
			PushName:             sanitizePushName(evt.Info.PushName),
			VerifiedBusinessName: verifiedBusinessNameFromInfo(evt.Info),
			Content: ProtocolMessageContent{
				Kind:        ProtocolContentViewOnce,
				IsViewOnce:  true,
				IsEphemeral: env.isEphemeral,
			},
			RetryCount:       evt.RetryCount,
			IdentityMappings: parts.mappings,
		}, true
	}

	inner := env.inner
	if inner == nil {
		return nil, false
	}

	// Handle ProtocolMessage edits, revocations, and ephemeral settings.
	if protoMsg := inner.GetProtocolMessage(); protoMsg != nil {
		return extractProtocolMessageEvent(ctx, lookup, ownPN, ownLID, evt, parts, env, protoMsg)
	}

	// Handle ReactionMessage separately so reactions never become message bubbles.
	if react := inner.GetReactionMessage(); react != nil {
		return extractReactionEvent(ctx, lookup, ownPN, ownLID, evt, parts, react)
	}

	content, extraMaps, ok := extractContentFromMessage(ctx, lookup, ownPN, ownLID, inner, env.isEphemeral, env.isSpoiler)
	if !ok {
		return nil, false
	}
	mappings := appendUniqueMappings(parts.mappings, extraMaps...)

	return &ProtocolMessageEvent{
		Chat:                 parts.chat,
		Sender:               parts.sender,
		SenderDevice:         parts.senderDevice,
		IsFromMe:             parts.isFromMe,
		FromThisDevice:       parts.fromThisDevice,
		IsCompanionSync:      parts.isCompanionSync,
		MessageID:            evt.Info.ID,
		Timestamp:            utcOrZero(evt.Info.Timestamp),
		PushName:             sanitizePushName(evt.Info.PushName),
		VerifiedBusinessName: verifiedBusinessNameFromInfo(evt.Info),
		Content:              content,
		RetryCount:           evt.RetryCount,
		IdentityMappings:     mappings,
	}, true
}

func verifiedBusinessNameFromInfo(info types.MessageInfo) string {
	if info.VerifiedName == nil || info.VerifiedName.Details == nil {
		return ""
	}
	return strings.TrimSpace(info.VerifiedName.Details.GetVerifiedName())
}

func validateMessageKeyChat(
	ctx context.Context,
	lookup waLocalLookup,
	ownPN, ownLID types.JID,
	chat ProtocolChatIdentity,
	key *waCommon.MessageKey,
) bool {
	if key == nil {
		return false
	}
	remoteRaw := strings.TrimSpace(key.GetRemoteJID())
	if remoteRaw == "" {
		return true
	}
	remoteJID, err := types.ParseJID(remoteRaw)
	if err != nil {
		return false
	}
	return chatMatchesJID(ctx, lookup, ownPN, ownLID, chat, remoteJID)
}

func extractProtocolMessageEvent(
	ctx context.Context,
	lookup waLocalLookup,
	ownPN, ownLID types.JID,
	evt *events.Message,
	parts resolvedMessageParticipants,
	env unwrappedEnvelope,
	protoMsg *waE2E.ProtocolMessage,
) (ProtocolEvent, bool) {
	switch protoMsg.GetType() {
	case waE2E.ProtocolMessage_MESSAGE_EDIT:
		key := protoMsg.GetKey()
		if key == nil || strings.TrimSpace(key.GetID()) == "" {
			return nil, false
		}
		if !validateMessageKeyChat(ctx, lookup, ownPN, ownLID, parts.chat, key) {
			return nil, false
		}
		editedRaw := protoMsg.GetEditedMessage()
		if editedRaw == nil {
			return nil, false
		}
		editedEnv := unwrapMessageReadOnly(editedRaw)
		var content ProtocolMessageContent
		var extraMaps []ProtocolIdentityMapping
		if editedEnv.isViewOnce {
			content = ProtocolMessageContent{
				Kind:        ProtocolContentViewOnce,
				IsViewOnce:  true,
				IsEphemeral: env.isEphemeral || editedEnv.isEphemeral,
			}
		} else {
			var ok bool
			content, extraMaps, ok = extractContentFromMessage(
				ctx, lookup, ownPN, ownLID,
				editedEnv.inner,
				env.isEphemeral || editedEnv.isEphemeral,
				env.isSpoiler || editedEnv.isSpoiler,
			)
			if !ok {
				return nil, false
			}
		}
		editTS := utcOrZero(evt.Info.Timestamp)
		if tsMS := protoMsg.GetTimestampMS(); tsMS > 0 {
			editTS = time.UnixMilli(tsMS).UTC()
		}
		mappings := appendUniqueMappings(parts.mappings, extraMaps...)
		return &ProtocolEditEvent{
			Chat:              parts.chat,
			Editor:            parts.sender,
			EditorDevice:      parts.senderDevice,
			IsFromMe:          parts.isFromMe,
			FromThisDevice:    parts.fromThisDevice,
			IsCompanionSync:   parts.isCompanionSync,
			EnvelopeMessageID: evt.Info.ID,
			TargetMessageID:   key.GetID(),
			EditTimestamp:     editTS,
			Content:           content,
			IdentityMappings:  mappings,
		}, true

	case waE2E.ProtocolMessage_REVOKE:
		key := protoMsg.GetKey()
		if key == nil || strings.TrimSpace(key.GetID()) == "" {
			return nil, false
		}
		if !validateMessageKeyChat(ctx, lookup, ownPN, ownLID, parts.chat, key) {
			return nil, false
		}
		revokeKind := ProtocolRevokeSender
		targetSender := parts.sender
		mappings := parts.mappings

		if parts.chat.Kind == ProtocolChatGroup {
			hasParticipant := false
			if rawPart := strings.TrimSpace(key.GetParticipant()); rawPart != "" {
				if parsedPart, err := types.ParseJID(rawPart); err == nil {
					if resolvedPart, pMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, parsedPart); ok {
						targetSender = resolvedPart
						hasParticipant = true
						mappings = appendUniqueMappings(mappings, pMaps...)
					}
				}
			}
			if evt.Info.Edit == types.EditAttributeAdminRevoke || (!key.GetFromMe() && hasParticipant && !peersMatch(parts.sender, targetSender)) {
				revokeKind = ProtocolRevokeAdmin
				if !hasParticipant {
					targetSender = ProtocolPeerIdentity{}
				}
			}
		}
		return &ProtocolRevokeEvent{
			Chat:              parts.chat,
			Actor:             parts.sender,
			ActorDevice:       parts.senderDevice,
			IsFromMe:          parts.isFromMe,
			FromThisDevice:    parts.fromThisDevice,
			IsCompanionSync:   parts.isCompanionSync,
			RevokeKind:        revokeKind,
			EnvelopeMessageID: evt.Info.ID,
			TargetMessageID:   key.GetID(),
			TargetSender:      targetSender,
			Timestamp:         utcOrZero(evt.Info.Timestamp),
			IdentityMappings:  mappings,
		}, true

	case waE2E.ProtocolMessage_EPHEMERAL_SETTING:
		ts := utcOrZero(evt.Info.Timestamp)
		if setTS := protoMsg.GetEphemeralSettingTimestamp(); setTS > 0 {
			ts = time.Unix(setTS, 0).UTC()
		}
		return &ProtocolChatEphemeralEvent{
			Chat:              parts.chat,
			Actor:             parts.sender,
			IsFromMe:          parts.isFromMe,
			ExpirationSeconds: protoMsg.GetEphemeralExpiration(),
			Timestamp:         ts,
			IdentityMappings:  parts.mappings,
		}, true

	default:
		// Ignore history sync notifications, app-state key shares, LID sync,
		// peer data operations, and other internal protocol control messages.
		return nil, false
	}
}

func extractReactionEvent(
	ctx context.Context,
	lookup waLocalLookup,
	ownPN, ownLID types.JID,
	evt *events.Message,
	parts resolvedMessageParticipants,
	react *waE2E.ReactionMessage,
) (ProtocolEvent, bool) {
	key := react.GetKey()
	if key == nil || strings.TrimSpace(key.GetID()) == "" {
		return nil, false
	}
	if !validateMessageKeyChat(ctx, lookup, ownPN, ownLID, parts.chat, key) {
		return nil, false
	}
	mappings := parts.mappings
	var targetSender ProtocolPeerIdentity
	if rawPart := strings.TrimSpace(key.GetParticipant()); rawPart != "" {
		if parsedPart, err := types.ParseJID(rawPart); err == nil {
			if resolvedPart, pMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, parsedPart); ok {
				targetSender = resolvedPart
				mappings = appendUniqueMappings(mappings, pMaps...)
			}
		}
	} else if parts.chat.Kind == ProtocolChatDirect {
		if key.GetFromMe() {
			targetSender = parts.sender
		} else if parts.isFromMe {
			targetSender = parts.chat.Peer
		} else {
			ownPrimary := ownPN
			if ownPrimary.IsEmpty() {
				ownPrimary = ownLID
			}
			if resolvedOwn, _, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, ownPrimary, ownPN, ownLID); ok {
				targetSender = resolvedOwn
			}
		}
	}

	ts := utcOrZero(evt.Info.Timestamp)
	if tsMS := react.GetSenderTimestampMS(); tsMS > 0 {
		ts = time.UnixMilli(tsMS).UTC()
	}
	emoji := react.GetText()
	return &ProtocolReactionEvent{
		Chat:             parts.chat,
		Sender:           parts.sender,
		SenderDevice:     parts.senderDevice,
		IsFromMe:         parts.isFromMe,
		FromThisDevice:   parts.fromThisDevice,
		IsCompanionSync:  parts.isCompanionSync,
		MessageID:        evt.Info.ID,
		TargetMessageID:  key.GetID(),
		TargetSender:     targetSender,
		Emoji:            emoji,
		IsRemoval:        emoji == "",
		Timestamp:        ts,
		IdentityMappings: mappings,
	}, true
}

func hasInnerViewOnceFlag(msg *waE2E.Message) bool {
	if msg == nil {
		return false
	}
	return msg.GetExtendedTextMessage().GetViewOnce() ||
		msg.GetImageMessage().GetViewOnce() ||
		msg.GetVideoMessage().GetViewOnce() ||
		msg.GetAudioMessage().GetViewOnce() ||
		msg.GetInstantImageMessage().GetViewOnce() ||
		msg.GetInstantVideoMessage().GetViewOnce()
}

func extractContextInfo(msg *waE2E.Message) *waE2E.ContextInfo {
	if msg == nil {
		return nil
	}
	switch {
	case msg.GetExtendedTextMessage() != nil:
		return msg.GetExtendedTextMessage().GetContextInfo()
	case msg.GetImageMessage() != nil:
		return msg.GetImageMessage().GetContextInfo()
	case msg.GetInstantImageMessage() != nil:
		return msg.GetInstantImageMessage().GetContextInfo()
	case msg.GetVideoMessage() != nil:
		return msg.GetVideoMessage().GetContextInfo()
	case msg.GetInstantVideoMessage() != nil:
		return msg.GetInstantVideoMessage().GetContextInfo()
	case msg.GetPtvMessage() != nil:
		return msg.GetPtvMessage().GetContextInfo()
	case msg.GetAudioMessage() != nil:
		return msg.GetAudioMessage().GetContextInfo()
	case msg.GetDocumentMessage() != nil:
		return msg.GetDocumentMessage().GetContextInfo()
	case msg.GetStickerMessage() != nil:
		return msg.GetStickerMessage().GetContextInfo()
	case msg.GetLocationMessage() != nil:
		return msg.GetLocationMessage().GetContextInfo()
	case msg.GetLiveLocationMessage() != nil:
		return msg.GetLiveLocationMessage().GetContextInfo()
	case msg.GetContactMessage() != nil:
		return msg.GetContactMessage().GetContextInfo()
	case msg.GetContactsArrayMessage() != nil:
		return msg.GetContactsArrayMessage().GetContextInfo()
	case msg.GetPollCreationMessage() != nil:
		return msg.GetPollCreationMessage().GetContextInfo()
	case msg.GetPollCreationMessageV2() != nil:
		return msg.GetPollCreationMessageV2().GetContextInfo()
	case msg.GetPollCreationMessageV3() != nil:
		return msg.GetPollCreationMessageV3().GetContextInfo()
	case msg.GetPollCreationMessageV5() != nil:
		return msg.GetPollCreationMessageV5().GetContextInfo()
	case msg.GetPollCreationMessageV6() != nil:
		return msg.GetPollCreationMessageV6().GetContextInfo()
	case msg.GetEventMessage() != nil:
		return msg.GetEventMessage().GetContextInfo()
	case msg.GetAlbumMessage() != nil:
		return msg.GetAlbumMessage().GetContextInfo()
	case msg.GetGroupInviteMessage() != nil:
		return msg.GetGroupInviteMessage().GetContextInfo()
	default:
		return nil
	}
}

func applyContextMetadata(
	ctx context.Context,
	lookup waLocalLookup,
	ownPN, ownLID types.JID,
	ci *waE2E.ContextInfo,
	content *ProtocolMessageContent,
) []ProtocolIdentityMapping {
	if ci == nil {
		return nil
	}
	if exp := ci.GetExpiration(); exp > 0 {
		content.IsEphemeral = true
		content.EphemeralExpirationSeconds = exp
	}
	if ci.GetIsForwarded() || ci.GetForwardingScore() > 0 {
		content.IsForwarded = true
	}
	if stanzaID := strings.TrimSpace(ci.GetStanzaID()); stanzaID != "" {
		content.ReplyToMessageID = stanzaID
		if rawPart := strings.TrimSpace(ci.GetParticipant()); rawPart != "" {
			if parsedPart, err := types.ParseJID(rawPart); err == nil {
				if peer, pMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, parsedPart); ok {
					content.ReplyToSender = peer
					return pMaps
				}
			}
		}
	}
	return nil
}

func extractContentFromMessage(
	ctx context.Context,
	lookup waLocalLookup,
	ownPN, ownLID types.JID,
	msg *waE2E.Message,
	isEphemeral bool,
	isSpoiler bool,
) (ProtocolMessageContent, []ProtocolIdentityMapping, bool) {
	if msg == nil {
		return ProtocolMessageContent{}, nil, false
	}

	// Enforce view-once privacy before inspecting any text, caption, or file metadata.
	if hasInnerViewOnceFlag(msg) {
		out := ProtocolMessageContent{
			Kind:        ProtocolContentViewOnce,
			IsViewOnce:  true,
			IsEphemeral: isEphemeral,
		}
		if ci := extractContextInfo(msg); ci != nil && ci.GetExpiration() > 0 {
			out.IsEphemeral = true
			out.EphemeralExpirationSeconds = ci.GetExpiration()
		}
		return out, nil, true
	}

	if isSpoiler {
		return ProtocolMessageContent{
			Kind:        ProtocolContentUnsupported,
			IsEphemeral: isEphemeral,
			IsSpoiler:   true,
		}, nil, true
	}

	base := ProtocolMessageContent{
		IsEphemeral: isEphemeral,
	}
	extraMaps := applyContextMetadata(ctx, lookup, ownPN, ownLID, extractContextInfo(msg), &base)

	switch {
	case msg.Conversation != nil && msg.GetConversation() != "":
		base.Kind = ProtocolContentText
		base.Text = msg.GetConversation()
		return base, extraMaps, true

	case msg.GetExtendedTextMessage() != nil:
		text := msg.GetExtendedTextMessage().GetText()
		if text == "" {
			return ProtocolMessageContent{}, nil, false
		}
		base.Kind = ProtocolContentText
		base.Text = text
		return base, extraMaps, true

	case msg.GetImageMessage() != nil:
		base.Kind = ProtocolContentImage
		base.Caption = msg.GetImageMessage().GetCaption()
		// View-once and spoiler photos returned above: only an ordinary
		// photo keeps its download reference.
		base.Photo = photoRefFrom(msg.GetImageMessage())
		return base, extraMaps, true

	case msg.GetInstantImageMessage() != nil:
		base.Kind = ProtocolContentImage
		base.Caption = msg.GetInstantImageMessage().GetCaption()
		return base, extraMaps, true

	case msg.GetPtvMessage() != nil:
		ptv := msg.GetPtvMessage()
		base.Kind = ProtocolContentVideoNote
		base.Caption = ptv.GetCaption()
		base.DurationSeconds = ptv.GetSeconds()
		return base, extraMaps, true

	case msg.GetVideoMessage() != nil:
		vid := msg.GetVideoMessage()
		if vid.GetGifPlayback() {
			base.Kind = ProtocolContentGIF
		} else {
			base.Kind = ProtocolContentVideo
			base.DurationSeconds = vid.GetSeconds()
		}
		base.Caption = vid.GetCaption()
		return base, extraMaps, true

	case msg.GetInstantVideoMessage() != nil:
		vid := msg.GetInstantVideoMessage()
		if vid.GetGifPlayback() {
			base.Kind = ProtocolContentGIF
		} else {
			base.Kind = ProtocolContentVideo
			base.DurationSeconds = vid.GetSeconds()
		}
		base.Caption = vid.GetCaption()
		return base, extraMaps, true

	case msg.GetAudioMessage() != nil:
		aud := msg.GetAudioMessage()
		if aud.GetPTT() {
			base.Kind = ProtocolContentVoiceNote
		} else {
			base.Kind = ProtocolContentAudio
		}
		base.DurationSeconds = aud.GetSeconds()
		base.Caption = aud.GetCaption()
		return base, extraMaps, true

	case msg.GetDocumentMessage() != nil:
		doc := msg.GetDocumentMessage()
		base.Kind = ProtocolContentDocument
		base.Caption = doc.GetCaption()
		base.FileName = strings.TrimSpace(doc.GetFileName())
		if base.FileName == "" {
			base.FileName = strings.TrimSpace(doc.GetTitle())
		}
		base.MimeType = strings.TrimSpace(doc.GetMimetype())
		return base, extraMaps, true

	case msg.GetStickerMessage() != nil || msg.GetStickerPackMessage() != nil || msg.GetAudioStickerPackMessage() != nil:
		base.Kind = ProtocolContentSticker
		return base, extraMaps, true

	case msg.GetLocationMessage() != nil:
		base.Kind = ProtocolContentLocation
		base.Caption = msg.GetLocationMessage().GetComment()
		return base, extraMaps, true

	case msg.GetLiveLocationMessage() != nil:
		base.Kind = ProtocolContentLocation
		base.Caption = msg.GetLiveLocationMessage().GetCaption()
		return base, extraMaps, true

	case msg.GetContactMessage() != nil || msg.GetContactsArrayMessage() != nil:
		base.Kind = ProtocolContentContact
		return base, extraMaps, true

	case msg.GetPollCreationMessage() != nil ||
		msg.GetPollCreationMessageV2() != nil ||
		msg.GetPollCreationMessageV3() != nil ||
		msg.GetPollCreationMessageV4() != nil ||
		msg.GetPollCreationMessageV5() != nil ||
		msg.GetPollCreationMessageV6() != nil ||
		msg.GetPollResultSnapshotMessage() != nil ||
		msg.GetPollResultSnapshotMessageV3() != nil:
		base.Kind = ProtocolContentPoll
		return base, extraMaps, true

	case msg.GetEventMessage() != nil || msg.GetEventInviteMessage() != nil || msg.GetEventCoverImage() != nil:
		base.Kind = ProtocolContentEvent
		return base, extraMaps, true

	case msg.GetAlbumMessage() != nil:
		base.Kind = ProtocolContentAlbum
		return base, extraMaps, true

	case msg.GetCall() != nil ||
		msg.GetCallLogMesssage() != nil ||
		msg.GetScheduledCallCreationMessage() != nil ||
		msg.GetScheduledCallEditMessage() != nil ||
		msg.GetBcallMessage() != nil:
		base.Kind = ProtocolContentCall
		return base, extraMaps, true

	case msg.GetPlaceholderMessage() != nil:
		base.Kind = ProtocolContentUnavailable
		return base, extraMaps, true

	case hasUnsupportedUserContent(msg):
		base.Kind = ProtocolContentUnsupported
		return base, extraMaps, true

	case isNonMessageControlPayload(msg):
		return ProtocolMessageContent{}, nil, false

	default:
		// Future WhatsApp message types carrying unrecognized protobuf fields
		// surface as a safe unsupported placeholder instead of silently vanishing.
		if len(msg.ProtoReflect().GetUnknown()) > 0 {
			base.Kind = ProtocolContentUnsupported
			return base, extraMaps, true
		}
		return ProtocolMessageContent{}, nil, false
	}
}

func hasUnsupportedUserContent(msg *waE2E.Message) bool {
	return msg.GetGroupInviteMessage() != nil ||
		msg.GetOrderMessage() != nil ||
		msg.GetProductMessage() != nil ||
		msg.GetInvoiceMessage() != nil ||
		msg.GetSendPaymentMessage() != nil ||
		msg.GetRequestPaymentMessage() != nil ||
		msg.GetDeclinePaymentRequestMessage() != nil ||
		msg.GetCancelPaymentRequestMessage() != nil ||
		msg.GetPaymentInviteMessage() != nil ||
		msg.GetPaymentReminderMessage() != nil ||
		msg.GetSplitPaymentMessage() != nil ||
		msg.GetSplitPaymentUpdateMessage() != nil ||
		msg.GetPaymentDetailsMessage() != nil ||
		msg.GetInteractiveMessage() != nil ||
		msg.GetInteractiveResponseMessage() != nil ||
		msg.GetButtonsMessage() != nil ||
		msg.GetButtonsResponseMessage() != nil ||
		msg.GetListMessage() != nil ||
		msg.GetListResponseMessage() != nil ||
		msg.GetTemplateMessage() != nil ||
		msg.GetTemplateButtonReplyMessage() != nil ||
		msg.GetHighlyStructuredMessage() != nil ||
		msg.GetMusicMessage() != nil ||
		msg.GetRichResponseMessage() != nil ||
		msg.GetConditionalRevealMessage() != nil ||
		msg.GetRequestLocationMessage() != nil ||
		msg.GetRequestLocationUpdateMessage() != nil ||
		msg.GetQuestionMessage() != nil ||
		msg.GetQuestionReplyMessage() != nil ||
		msg.GetQuestionResponseMessage() != nil ||
		msg.GetCommentMessage() != nil ||
		msg.GetPollCreationOptionImageMessage() != nil
}

func isNonMessageControlPayload(msg *waE2E.Message) bool {
	return msg.GetSenderKeyDistributionMessage() != nil ||
		msg.GetFastRatchetKeySenderKeyDistributionMessage() != nil ||
		msg.GetChat() != nil ||
		msg.GetStickerSyncRmrMessage() != nil ||
		msg.GetKeepInChatMessage() != nil ||
		msg.GetPinInChatMessage() != nil ||
		msg.GetEncReactionMessage() != nil ||
		msg.GetEncCommentMessage() != nil ||
		msg.GetEncEventResponseMessage() != nil ||
		msg.GetSecretEncryptedMessage() != nil ||
		msg.GetPollUpdateMessage() != nil ||
		msg.GetPollAddOptionMessage() != nil ||
		msg.GetRequestPhoneNumberMessage() != nil ||
		msg.GetMessageHistoryBundle() != nil ||
		msg.GetMessageHistoryNotice() != nil ||
		msg.GetGroupRootKeyShare() != nil ||
		msg.GetRootSecretDistributeMessage() != nil ||
		msg.GetAcp2SettingMessage() != nil ||
		msg.GetLimitSharingMessage() != nil ||
		msg.GetNewsletterAdminInviteMessage() != nil ||
		msg.GetNewsletterFollowerInviteMessageV2() != nil ||
		msg.GetNewsletterAdminProfileMessage() != nil ||
		msg.GetNewsletterAdminProfileStatusMessage() != nil ||
		msg.GetNewsletterScheduledMessage() != nil ||
		msg.GetStatusMentionMessage() != nil ||
		msg.GetGroupStatusMentionMessage() != nil ||
		msg.GetStatusAddYours() != nil ||
		msg.GetGroupStatusMessage() != nil ||
		msg.GetGroupStatusMessageV2() != nil ||
		msg.GetStatusNotificationMessage() != nil ||
		msg.GetStatusQuestionAnswerMessage() != nil ||
		msg.GetStatusQuotedMessage() != nil ||
		msg.GetStatusStickerInteractionMessage() != nil ||
		msg.GetStatusLinkPreviewMetadata() != nil ||
		msg.GetBotTaskMessage() != nil ||
		msg.GetBotPlatformRegistrationSuccessMessage() != nil ||
		msg.GetBotGroupParticipantMessage() != nil ||
		msg.GetVpcRequestMessage() != nil
}

func extractUndecryptableMessageEvent(ctx context.Context, lookup waLocalLookup, evt *events.UndecryptableMessage) (ProtocolEvent, bool) {
	if evt == nil || isExcludedMessageInfo(evt.Info) {
		return nil, false
	}
	if evt.DecryptFailMode == events.DecryptFailHide {
		return nil, false
	}
	parts, ok := resolveMessageParticipants(ctx, lookup, evt.Info, "")
	if !ok {
		return nil, false
	}

	content := ProtocolMessageContent{
		Kind:              ProtocolContentUnavailable,
		UnavailableReason: string(evt.UnavailableType),
	}
	if evt.UnavailableType == events.UnavailableTypeViewOnce {
		content = ProtocolMessageContent{
			Kind:       ProtocolContentViewOnce,
			IsViewOnce: true,
		}
	}

	return &ProtocolMessageEvent{
		Chat:                 parts.chat,
		Sender:               parts.sender,
		SenderDevice:         parts.senderDevice,
		IsFromMe:             parts.isFromMe,
		FromThisDevice:       parts.fromThisDevice,
		IsCompanionSync:      parts.isCompanionSync,
		MessageID:            evt.Info.ID,
		Timestamp:            utcOrZero(evt.Info.Timestamp),
		PushName:             sanitizePushName(evt.Info.PushName),
		VerifiedBusinessName: verifiedBusinessNameFromInfo(evt.Info),
		Content:              content,
		IdentityMappings:     parts.mappings,
	}, true
}

func deduplicateMessageIDs(ids []types.MessageID) []types.MessageID {
	out := make([]types.MessageID, 0, len(ids))
	seen := make(map[types.MessageID]struct{}, len(ids))
	for _, id := range ids {
		id = strings.TrimSpace(id)
		if id == "" {
			continue
		}
		if _, dup := seen[id]; dup {
			continue
		}
		seen[id] = struct{}{}
		out = append(out, id)
	}
	return out
}

func extractReceiptEvent(ctx context.Context, lookup waLocalLookup, evt *events.Receipt) (ProtocolEvent, bool) {
	if evt == nil || len(evt.MessageIDs) == 0 {
		return nil, false
	}
	// Filter out protocol/internal receipt types early.
	switch evt.Type {
	case types.ReceiptTypeDelivered,
		types.ReceiptTypeRead,
		types.ReceiptTypeReadSelf,
		types.ReceiptTypePlayed,
		types.ReceiptTypePlayedSelf:
	default:
		// ReceiptTypeSender (own-device delivery echo), Retry, Inactive,
		// ServerError, PeerMsg, HistorySync, and unknown types are excluded.
		return nil, false
	}

	msgIDs := deduplicateMessageIDs(evt.MessageIDs)
	if len(msgIDs) == 0 {
		return nil, false
	}

	if evt.Chat.Server == types.BroadcastServer ||
		evt.Chat.Server == types.NewsletterServer ||
		evt.Chat.Server == types.BotServer ||
		evt.Chat.ToNonAD().IsBot() ||
		evt.Sender.ToNonAD().IsBot() {
		return nil, false
	}

	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	isGroup := evt.IsGroup || evt.Chat.Server == types.GroupServer

	if isGroup {
		chat, ok := buildGroupChatIdentity(evt.Chat)
		if !ok {
			return nil, false
		}
		actor, actorMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.Sender, evt.SenderAlt)
		if !ok {
			return nil, false
		}
		mappings := appendUniqueMappings(nil, actorMaps...)
		fromSelf := evt.IsFromMe || actor.IsSelf

		if fromSelf {
			var kind ProtocolReceiptKind
			switch evt.Type {
			case types.ReceiptTypeRead, types.ReceiptTypeReadSelf:
				kind = ProtocolReceiptReadBySelf
			case types.ReceiptTypePlayed, types.ReceiptTypePlayedSelf:
				kind = ProtocolReceiptPlayedBySelf
			default:
				// Never treat own-device delivered echoes as peer delivery.
				return nil, false
			}
			var msgSender ProtocolPeerIdentity
			if !evt.MessageSender.IsEmpty() {
				if resolvedMS, msMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.MessageSender); ok {
					msgSender = resolvedMS
					mappings = appendUniqueMappings(mappings, msMaps...)
				}
			}
			return &ProtocolReceiptEvent{
				Chat:             chat,
				Origin:           ProtocolReceiptOriginOwnDevice,
				Kind:             kind,
				Actor:            actor,
				ActorDevice:      evt.Sender.Device,
				MessageSender:    msgSender,
				MessageIDs:       msgIDs,
				Timestamp:        utcOrZero(evt.Timestamp),
				IdentityMappings: mappings,
			}, true
		}

		// Peer participant acknowledged our outgoing group message.
		var kind ProtocolReceiptKind
		switch evt.Type {
		case types.ReceiptTypeDelivered:
			kind = ProtocolReceiptDelivered
		case types.ReceiptTypeRead:
			kind = ProtocolReceiptRead
		case types.ReceiptTypePlayed:
			kind = ProtocolReceiptPlayed
		default:
			return nil, false
		}
		return &ProtocolReceiptEvent{
			Chat:             chat,
			Origin:           ProtocolReceiptOriginPeer,
			Kind:             kind,
			Actor:            actor,
			ActorDevice:      evt.Sender.Device,
			MessageIDs:       msgIDs,
			Timestamp:        utcOrZero(evt.Timestamp),
			IdentityMappings: mappings,
		}, true
	}

	// Direct chat receipt.
	var chatAlt types.JID
	if evt.IsFromMe || isOwnUserJID(evt.Sender, ownPN, ownLID) {
		chatAlt = evt.RecipientAlt
	} else {
		chatAlt = evt.SenderAlt
	}
	chatPeer, chatMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.Chat, chatAlt)
	if !ok {
		return nil, false
	}
	actorPrimary := evt.Sender
	if actorPrimary.IsEmpty() {
		actorPrimary = evt.Chat
	}
	actor, actorMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, actorPrimary, evt.SenderAlt)
	if !ok {
		return nil, false
	}
	mappings := appendUniqueMappings(nil, chatMaps...)
	mappings = appendUniqueMappings(mappings, actorMaps...)

	// Self-chat ("Message Yourself") receipts.
	if chatPeer.IsSelf {
		if !actor.IsSelf {
			return nil, false
		}
		var kind ProtocolReceiptKind
		switch evt.Type {
		case types.ReceiptTypeDelivered:
			kind = ProtocolReceiptDelivered
		case types.ReceiptTypeRead, types.ReceiptTypeReadSelf:
			kind = ProtocolReceiptRead
		case types.ReceiptTypePlayed, types.ReceiptTypePlayedSelf:
			kind = ProtocolReceiptPlayed
		default:
			return nil, false
		}
		return &ProtocolReceiptEvent{
			Chat:             buildDirectChatIdentity(chatPeer),
			Origin:           ProtocolReceiptOriginSelfChat,
			Kind:             kind,
			Actor:            actor,
			ActorDevice:      evt.Sender.Device,
			MessageIDs:       msgIDs,
			Timestamp:        utcOrZero(evt.Timestamp),
			IdentityMappings: mappings,
		}, true
	}

	// Own other device read/played an incoming direct message from chatPeer.
	if evt.IsFromMe || actor.IsSelf {
		var kind ProtocolReceiptKind
		switch evt.Type {
		case types.ReceiptTypeRead, types.ReceiptTypeReadSelf:
			kind = ProtocolReceiptReadBySelf
		case types.ReceiptTypePlayed, types.ReceiptTypePlayedSelf:
			kind = ProtocolReceiptPlayedBySelf
		default:
			// Never promote own-device delivery echo to peer delivery.
			return nil, false
		}
		return &ProtocolReceiptEvent{
			Chat:             buildDirectChatIdentity(chatPeer),
			Origin:           ProtocolReceiptOriginOwnDevice,
			Kind:             kind,
			Actor:            actor,
			ActorDevice:      evt.Sender.Device,
			MessageSender:    chatPeer,
			MessageIDs:       msgIDs,
			Timestamp:        utcOrZero(evt.Timestamp),
			IdentityMappings: mappings,
		}, true
	}

	// Direct peer receipt: sender MUST match the direct chat peer.
	if !peersMatch(chatPeer, actor) {
		return nil, false
	}
	combinedPeer, combinedMaps := mergeMatchingPeers(chatPeer, actor)
	mappings = appendUniqueMappings(mappings, combinedMaps...)

	var kind ProtocolReceiptKind
	switch evt.Type {
	case types.ReceiptTypeDelivered:
		kind = ProtocolReceiptDelivered
	case types.ReceiptTypeRead:
		kind = ProtocolReceiptRead
	case types.ReceiptTypePlayed:
		kind = ProtocolReceiptPlayed
	default:
		// Never accept read-self/played-self from a non-self peer.
		return nil, false
	}
	return &ProtocolReceiptEvent{
		Chat:             buildDirectChatIdentity(combinedPeer),
		Origin:           ProtocolReceiptOriginPeer,
		Kind:             kind,
		Actor:            combinedPeer,
		ActorDevice:      evt.Sender.Device,
		MessageIDs:       msgIDs,
		Timestamp:        utcOrZero(evt.Timestamp),
		IdentityMappings: mappings,
	}, true
}

func extractTypingEvent(
	ctx context.Context,
	lookup waLocalLookup,
	now func() time.Time,
	evt *events.ChatPresence,
) (ProtocolEvent, bool) {
	if evt == nil || evt.IsFromMe {
		return nil, false
	}
	var state ProtocolTypingState
	switch evt.State {
	case types.ChatPresenceComposing:
		state = ProtocolTypingComposing
	case types.ChatPresencePaused:
		state = ProtocolTypingPaused
	default:
		return nil, false
	}
	media := ProtocolTypingMediaText
	if evt.Media == types.ChatPresenceMediaAudio {
		media = ProtocolTypingMediaAudio
	}

	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	isGroup := evt.IsGroup || evt.Chat.Server == types.GroupServer
	if isGroup {
		chat, ok := buildGroupChatIdentity(evt.Chat)
		if !ok {
			return nil, false
		}
		sender, senderMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.Sender, evt.SenderAlt)
		if !ok || sender.IsSelf {
			return nil, false
		}
		return &ProtocolTypingEvent{
			Chat:             chat,
			Sender:           sender,
			State:            state,
			Media:            media,
			ObservedAt:       now().UTC(),
			IdentityMappings: senderMaps,
		}, true
	}

	chatPeer, chatMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.Chat, evt.SenderAlt)
	if !ok || chatPeer.IsSelf {
		return nil, false
	}
	senderPrimary := evt.Sender
	if senderPrimary.IsEmpty() {
		senderPrimary = evt.Chat
	}
	sender, senderMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, senderPrimary, evt.SenderAlt)
	if !ok || sender.IsSelf || !peersMatch(chatPeer, sender) {
		return nil, false
	}
	combinedPeer, combinedMaps := mergeMatchingPeers(chatPeer, sender)
	mappings := appendUniqueMappings(nil, chatMaps...)
	mappings = appendUniqueMappings(mappings, senderMaps...)
	mappings = appendUniqueMappings(mappings, combinedMaps...)
	return &ProtocolTypingEvent{
		Chat:             buildDirectChatIdentity(combinedPeer),
		Sender:           combinedPeer,
		State:            state,
		Media:            media,
		ObservedAt:       now().UTC(),
		IdentityMappings: mappings,
	}, true
}

func extractMarkChatAsReadEvent(ctx context.Context, lookup waLocalLookup, evt *events.MarkChatAsRead) (ProtocolEvent, bool) {
	if evt == nil || evt.Action == nil {
		return nil, false
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	chat, _, ok := resolveChatIdentity(ctx, lookup, ownPN, ownLID, evt.JID)
	if !ok {
		return nil, false
	}
	var lastMsgTS time.Time
	if mr := evt.Action.GetMessageRange(); mr != nil && mr.GetLastMessageTimestamp() > 0 {
		lastMsgTS = time.Unix(mr.GetLastMessageTimestamp(), 0).UTC()
	}
	return &ProtocolChatReadStateEvent{
		Chat:                 chat,
		Read:                 evt.Action.GetRead(),
		Timestamp:            utcOrZero(evt.Timestamp),
		LastMessageTimestamp: lastMsgTS,
		FromFullSync:         evt.FromFullSync,
	}, true
}

func extractDeleteForMeEvent(ctx context.Context, lookup waLocalLookup, evt *events.DeleteForMe) (ProtocolEvent, bool) {
	if evt == nil || strings.TrimSpace(evt.MessageID) == "" {
		return nil, false
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	chat, _, ok := resolveChatIdentity(ctx, lookup, ownPN, ownLID, evt.ChatJID)
	if !ok {
		return nil, false
	}
	var sender ProtocolPeerIdentity
	if !evt.SenderJID.IsEmpty() {
		if resolved, _, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.SenderJID); ok {
			sender = resolved
		}
	}
	return &ProtocolDeleteForMeEvent{
		Chat:         chat,
		Sender:       sender,
		IsFromMe:     evt.IsFromMe,
		MessageID:    evt.MessageID,
		Timestamp:    utcOrZero(evt.Timestamp),
		FromFullSync: evt.FromFullSync,
	}, true
}

func extractJoinedGroupEvent(ctx context.Context, lookup waLocalLookup, evt *events.JoinedGroup) (ProtocolEvent, bool) {
	if evt == nil {
		return nil, false
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	meta, ok := extractGroupMetadata(ctx, lookup, ownPN, ownLID, &evt.GroupInfo)
	if !ok {
		return nil, false
	}
	mappings := appendUniqueMappings(nil, meta.IdentityMappings...)
	var actor ProtocolPeerIdentity
	if evt.Sender != nil {
		var senderAlt types.JID
		if evt.SenderPN != nil {
			senderAlt = *evt.SenderPN
		}
		if resolved, aMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, *evt.Sender, senderAlt); ok {
			actor = resolved
			mappings = appendUniqueMappings(mappings, aMaps...)
		}
	}
	return &ProtocolGroupJoinedEvent{
		Group:            meta,
		Actor:            actor,
		Reason:           strings.TrimSpace(evt.Reason),
		Type:             strings.TrimSpace(evt.Type),
		IdentityMappings: mappings,
	}, true
}

func extractGroupUpdateEvent(ctx context.Context, lookup waLocalLookup, evt *events.GroupInfo) (ProtocolEvent, bool) {
	if evt == nil || !isValidGroupJID(evt.JID) {
		return nil, false
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	out := &ProtocolGroupUpdateEvent{
		GroupJID:    evt.JID.ToNonAD(),
		Timestamp:   utcOrZero(evt.Timestamp),
		Suspended:   evt.Suspended,
		Unsuspended: evt.Unsuspended,
	}

	var mappings []ProtocolIdentityMapping
	if evt.Sender != nil {
		var senderAlt types.JID
		if evt.SenderPN != nil {
			senderAlt = *evt.SenderPN
		}
		if resolved, aMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, *evt.Sender, senderAlt); ok {
			out.Actor = resolved
			mappings = appendUniqueMappings(mappings, aMaps...)
		}
	}

	changed := evt.Suspended || evt.Unsuspended

	if evt.Name != nil {
		out.NameChanged = true
		out.NewName = strings.TrimSpace(evt.Name.Name)
		changed = true
		if isValidDirectUserJID(evt.Name.NameSetBy) && isValidDirectUserJID(evt.Name.NameSetByPN) {
			if _, m, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.Name.NameSetBy, evt.Name.NameSetByPN); ok {
				mappings = appendUniqueMappings(mappings, m...)
			}
		}
	}
	if evt.Topic != nil {
		out.TopicChanged = true
		out.NewTopic = strings.TrimSpace(evt.Topic.Topic)
		out.TopicDeleted = evt.Topic.TopicDeleted
		changed = true
	}
	if evt.Announce != nil {
		out.AnnounceChanged = true
		out.IsAnnounceOnly = evt.Announce.IsAnnounce
		changed = true
	}
	if evt.Locked != nil {
		out.LockedChanged = true
		out.IsLocked = evt.Locked.IsLocked
		changed = true
	}
	if evt.Ephemeral != nil {
		out.EphemeralChanged = true
		out.IsEphemeral = evt.Ephemeral.IsEphemeral
		out.DisappearingTimerSecs = evt.Ephemeral.DisappearingTimer
		changed = true
	}
	if evt.Delete != nil && evt.Delete.Deleted {
		out.Deleted = true
		changed = true
	}

	resolveList := func(jids []types.JID) ([]ProtocolPeerIdentity, bool) {
		if len(jids) == 0 {
			return nil, false
		}
		res := make([]ProtocolPeerIdentity, 0, len(jids))
		selfMatched := false
		for _, j := range jids {
			peer, pMaps, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, j)
			if !ok {
				continue
			}
			mappings = appendUniqueMappings(mappings, pMaps...)
			if peer.IsSelf {
				selfMatched = true
			}
			res = append(res, peer)
		}
		return res, selfMatched
	}

	if len(evt.Join) > 0 {
		out.Joined, out.SelfJoined = resolveList(evt.Join)
		changed = changed || len(out.Joined) > 0
	}
	if len(evt.Leave) > 0 {
		out.Left, out.SelfLeft = resolveList(evt.Leave)
		changed = changed || len(out.Left) > 0
	}
	if len(evt.Promote) > 0 {
		out.Promoted, out.SelfPromoted = resolveList(evt.Promote)
		changed = changed || len(out.Promoted) > 0
	}
	if len(evt.Demote) > 0 {
		out.Demoted, out.SelfDemoted = resolveList(evt.Demote)
		changed = changed || len(out.Demoted) > 0
	}

	if !changed {
		return nil, false
	}
	out.IdentityMappings = mappings
	return out, true
}

func extractContactUpdateEvent(ctx context.Context, lookup waLocalLookup, evt *events.Contact) (ProtocolEvent, bool) {
	if evt == nil || !isValidDirectUserJID(evt.JID) {
		return nil, false
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	var alts []types.JID
	if evt.Action != nil {
		if rawLID := strings.TrimSpace(evt.Action.GetLidJID()); rawLID != "" {
			if parsed, err := types.ParseJID(rawLID); err == nil && isValidDirectLIDJID(parsed) {
				alts = append(alts, parsed)
			}
		}
		if rawPN := strings.TrimSpace(evt.Action.GetPnJID()); rawPN != "" {
			if parsed, err := types.ParseJID(rawPN); err == nil && isValidDirectPNJID(parsed) {
				alts = append(alts, parsed)
			}
		}
	}
	peer, mappings, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.JID, alts...)
	if !ok {
		return nil, false
	}
	if evt.Action == nil {
		return &ProtocolContactUpdateEvent{
			Peer:             peer,
			Removed:          true,
			FromFullSync:     evt.FromFullSync,
			Timestamp:        utcOrZero(evt.Timestamp),
			IdentityMappings: mappings,
		}, true
	}
	return &ProtocolContactUpdateEvent{
		Peer:             peer,
		FullName:         strings.TrimSpace(evt.Action.GetFullName()),
		FirstName:        strings.TrimSpace(evt.Action.GetFirstName()),
		Removed:          false,
		FromFullSync:     evt.FromFullSync,
		Timestamp:        utcOrZero(evt.Timestamp),
		IdentityMappings: mappings,
	}, true
}

func extractPushNameEvent(ctx context.Context, lookup waLocalLookup, evt *events.PushName) (ProtocolEvent, bool) {
	if evt == nil || !isValidDirectUserJID(evt.JID) {
		return nil, false
	}
	name := sanitizePushName(evt.NewPushName)
	if name == "" {
		return nil, false
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	peer, mappings, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.JID, evt.JIDAlt)
	if !ok {
		return nil, false
	}
	return &ProtocolPushNameEvent{
		Peer:             peer,
		PushName:         name,
		IdentityMappings: mappings,
	}, true
}

func extractBusinessNameEvent(ctx context.Context, lookup waLocalLookup, evt *events.BusinessName) (ProtocolEvent, bool) {
	if evt == nil || !isValidDirectUserJID(evt.JID) {
		return nil, false
	}
	name := strings.TrimSpace(evt.NewBusinessName)
	if name == "" {
		return nil, false
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	peer, _, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.JID)
	if !ok {
		return nil, false
	}
	return &ProtocolBusinessNameEvent{
		Peer:         peer,
		BusinessName: name,
	}, true
}

func extractIdentityChangeEvent(ctx context.Context, lookup waLocalLookup, evt *events.IdentityChange) (ProtocolEvent, bool) {
	if evt == nil || !isValidDirectUserJID(evt.JID) {
		return nil, false
	}
	ownPN, ownLID, _ := ownAccountJIDs(ctx, lookup)
	peer, _, ok := resolvePeerIdentity(ctx, lookup, ownPN, ownLID, evt.JID)
	if !ok {
		return nil, false
	}
	return &ProtocolIdentityChangeEvent{
		Peer:      peer,
		Device:    evt.JID.Device,
		Timestamp: utcOrZero(evt.Timestamp),
		Implicit:  evt.Implicit,
	}, true
}
