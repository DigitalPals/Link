import Foundation

// WhatsApp on Link (docs/call-service-api.md 4.20): the device API's routes. Every path holds
// only Link's own opaque ids (`wc_…`, `wm_…`) or this phone's idempotency key, never a number,
// a name, a query or a QR code: those go in bodies. Nothing here retries: a send, a link and an
// unlink go out once, and what happened after no answer is asked with `whatsappSend(key:)`.

extension LinkAPI {
    /// A send waits for WhatsApp's acknowledgement (up to 10 s on the server, and the bridge's
    /// own 10 s more): well past that, so a slow send isn't taken for one without an answer.
    public static let whatsappSendTimeout: TimeInterval = 35

    /// `GET /v1/whatsapp/status`. `404` from a server without WhatsApp: the app then hides it.
    public func whatsappStatus() async throws -> WhatsAppStatus { try await get("v1/whatsapp/status") }

    /// `PATCH /v1/whatsapp/settings` (home LAN only, `403 home_lan_only` elsewhere).
    public func whatsappSettings(_ patch: WhatsAppSettingsPatch) async throws -> WhatsAppStatus {
        try await send("PATCH", "v1/whatsapp/settings", body: patch)
    }

    /// `POST /v1/whatsapp/link` (home LAN only): the current QR code. Never logged, never kept.
    public func whatsappLink() async throws -> WhatsAppLinkCode {
        let r = try await raw("POST", path: "v1/whatsapp/link", query: [], body: nil, auth: true, headers: [:])
        return try LinkJSON.decode(WhatsAppLinkCode.self, from: r.body)
    }

    /// `POST /v1/whatsapp/unlink` (home LAN only), sent only after the person confirmed.
    public func whatsappUnlink() async throws -> WhatsAppUnlinkResponse {
        try await send("POST", "v1/whatsapp/unlink", body: WhatsAppUnlinkRequest())
    }

    public func whatsappChats(limit: Int = 50, before: String? = nil) async throws -> WhatsAppChatsResponse {
        let r = try await raw("GET", path: "v1/whatsapp/chats", query: try Self.page(limit, before: before), body: nil, auth: true, headers: [:])
        return try LinkJSON.decode(WhatsAppChatsResponse.self, from: r.body)
    }

    public func whatsappChat(_ chatId: String) async throws -> WhatsAppChat {
        let r: WhatsAppChatResponse = try await get("v1/whatsapp/chats/\(try Self.chatSegment(chatId))")
        return r.chat
    }

    public func whatsappMessages(_ chatId: String, limit: Int = 50, before: String? = nil) async throws -> WhatsAppMessagesResponse {
        let r = try await raw(
            "GET", path: "v1/whatsapp/chats/\(try Self.chatSegment(chatId))/messages", query: try Self.page(limit, before: before), body: nil,
            auth: true, headers: [:]
        )
        return try LinkJSON.decode(WhatsAppMessagesResponse.self, from: r.body)
    }

    /// Marks the chat's received messages read up to and including `through`.
    public func whatsappRead(_ chatId: String, through: String, throughSeq: Int64? = nil) async throws -> WhatsAppChat {
        guard WhatsAppRules.isMessageId(through) else { throw APIError(httpStatus: 0, code: "invalid_message_id") }
        let r: WhatsAppChatResponse = try await send("POST", "v1/whatsapp/chats/\(try Self.chatSegment(chatId))/read", body: WhatsAppReadRequest(through: through, throughSeq: throughSeq))
        return r.chat
    }

    /// `typing` or `stopped`; always `204`. Best effort: a short wait.
    public func whatsappTyping(_ chatId: String, _ request: WhatsAppTypingRequest) async throws {
        _ = try await raw(
            "PUT", path: "v1/whatsapp/chats/\(try Self.chatSegment(chatId))/typing", query: [], body: try LinkJSON.encode(request), auth: true,
            headers: [:], timeout: 10
        )
    }

    /// `POST /v1/whatsapp/messages`, once, with the message's own key. `acknowledged` is a `201`
    /// (WhatsApp has it); a `202` is queued, sending or uncertain, and follows by changes.
    public func sendWhatsApp(_ request: SendWhatsAppRequest, idempotencyKey: String) async throws -> (message: WhatsAppMessage, acknowledged: Bool) {
        guard WhatsAppText.validKey(idempotencyKey) else { throw APIError(httpStatus: 0, code: "invalid_idempotency_key") }
        let r = try await raw(
            "POST", path: "v1/whatsapp/messages", query: [], body: try LinkJSON.encode(request), auth: true,
            headers: ["Idempotency-Key": idempotencyKey], timeout: Self.whatsappSendTimeout
        )
        return (try LinkJSON.decode(WhatsAppMessageResponse.self, from: r.body).message, r.status == 201)
    }

    /// `POST /v1/whatsapp/photos`: one photo to a chat Link holds, once, with the photo's own
    /// key; answered as a text is (`201` acknowledged, `202` follows by changes).
    public func sendWhatsAppPhoto(_ request: SendWhatsAppPhotoRequest, idempotencyKey: String) async throws -> (message: WhatsAppMessage, acknowledged: Bool) {
        guard WhatsAppText.validKey(idempotencyKey) else { throw APIError(httpStatus: 0, code: "invalid_idempotency_key") }
        guard WhatsAppRules.isChatId(request.chatId) else { throw APIError(httpStatus: 0, code: "invalid_chat_id") }
        let r = try await raw(
            "POST", path: "v1/whatsapp/photos", query: [], body: try LinkJSON.encode(request), auth: true,
            headers: ["Idempotency-Key": idempotencyKey], timeout: Self.whatsappPhotoTimeout
        )
        return (try LinkJSON.decode(WhatsAppMessageResponse.self, from: r.body).message, r.status == 201)
    }

    /// A photo's upload takes longer than a text's on a slow line: well past the server's wait.
    public static let whatsappPhotoTimeout: TimeInterval = 90

    /// `GET /v1/whatsapp/messages/{id}/photo`: the JPEG, checked against Link's limits before
    /// anything decodes it. `404` when it's gone (or from an older server).
    public func whatsappPhoto(_ messageId: String) async throws -> Data {
        guard WhatsAppRules.isMessageId(messageId) else { throw APIError(httpStatus: 0, code: "invalid_message_id") }
        let r = try await raw("GET", path: "v1/whatsapp/messages/\(messageId)/photo", query: [], body: nil, auth: true, headers: [:], timeout: 60)
        guard let data = WhatsAppPhotoRules.decode(try LinkJSON.decode(WhatsAppPhoto.self, from: r.body)) else {
            throw APIError(httpStatus: 0, code: "invalid_photo")
        }
        return data
    }

    /// `POST /v1/whatsapp/chats/{chat_id}/suggestions`: replies for the newest inbound text
    /// (`[]` when none fit), cleaned up for the screen. Only asked while the person turned
    /// reply suggestions on for this phone. A short wait: a late answer is no use.
    public func whatsappSuggestions(_ chatId: String, messageId: String) async throws -> [String] {
        guard WhatsAppRules.isMessageId(messageId) else { throw APIError(httpStatus: 0, code: "invalid_message_id") }
        let r = try await raw(
            "POST", path: "v1/whatsapp/chats/\(try Self.chatSegment(chatId))/suggestions", query: [],
            body: try LinkJSON.encode(WhatsAppSuggestionsRequest(messageId: messageId)), auth: true, headers: [:], timeout: 15
        )
        return WhatsAppPhotoRules.replies(try LinkJSON.decode(WhatsAppSuggestions.self, from: r.body).replies)
    }

    /// One message as it is now (Check now on an uncertain one). Never sends.
    public func whatsappMessage(_ messageId: String) async throws -> WhatsAppMessage {
        guard WhatsAppRules.isMessageId(messageId) else { throw APIError(httpStatus: 0, code: "invalid_message_id") }
        let r: WhatsAppMessageResponse = try await get("v1/whatsapp/messages/\(messageId)")
        return r.message
    }

    /// This phone's send with `key`, after it got no answer. Never sends: `404 not_found` means
    /// Link never got it and never will (the key is fenced).
    public func whatsappSend(key: String) async throws -> WhatsAppMessage {
        guard WhatsAppText.validKey(key) else { throw APIError(httpStatus: 0, code: "invalid_idempotency_key") }
        let r: WhatsAppMessageResponse = try await get("v1/whatsapp/sends/\(key)")
        return r.message
    }

    /// The query in the body, never in a URL.
    public func whatsappSearch(_ request: WhatsAppSearchRequest) async throws -> WhatsAppSearchResponse {
        try await send("POST", "v1/whatsapp/search", body: request)
    }

    /// One number the person typed or picked, in the body.
    public func whatsappLookup(_ e164: String) async throws -> WhatsAppLookupResponse {
        try await send("POST", "v1/whatsapp/lookup", body: WhatsAppLookupRequest(to: e164))
    }

    /// What changed since `since`. `410 whatsapp_resync_required`: start again from the chats.
    public func whatsappChanges(since: String, limit: Int = 200) async throws -> WhatsAppChanges {
        guard WhatsAppText.validCursor(since) else { throw APIError(httpStatus: 0, code: "invalid_cursor") }
        let query = [URLQueryItem(name: "since", value: since), URLQueryItem(name: "limit", value: String(limit))]
        let r = try await raw("GET", path: "v1/whatsapp/changes", query: query, body: nil, auth: true, headers: [:])
        return try LinkJSON.decode(WhatsAppChanges.self, from: r.body)
    }

    static func chatSegment(_ chatId: String) throws -> String {
        guard WhatsAppRules.isChatId(chatId) else { throw APIError(httpStatus: 0, code: "invalid_chat_id") }
        return chatId
    }

    static func page(_ limit: Int, before: String?) throws -> [URLQueryItem] {
        var query = [URLQueryItem(name: "limit", value: String(limit))]
        if let before {
            guard WhatsAppText.validCursor(before) else { throw APIError(httpStatus: 0, code: "invalid_cursor") }
            query.append(URLQueryItem(name: "before", value: before))
        }
        return query
    }
}
