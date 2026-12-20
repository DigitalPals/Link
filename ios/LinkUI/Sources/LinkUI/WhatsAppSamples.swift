#if DEBUG
import LinkKit
import SwiftUI
import UIKit

/// Design B's WhatsApp with made-up people, numbers and words, for previews and the screenshot
/// tests only: Anna is in the sample address book; Milo, the Texel group, Noor and Lotte are
/// names WhatsApp gave. The QR code is a dummy that no WhatsApp accepts.
extension Samples {
    public static let waAnna = "wc_a1b2c3d4e5f60718293a4b5c6d7e8f90"
    public static let waMilo = "wc_b2c3d4e5f60718293a4b5c6d7e8f90a1"
    public static let waTexel = "wc_c3d4e5f60718293a4b5c6d7e8f90a1b2"
    public static let waNoor = "wc_d4e5f60718293a4b5c6d7e8f90a1b2c3"
    public static let waLotte = "wc_e5f60718293a4b5c6d7e8f90a1b2c3d4"
    /// Anna de Vries' mobile in the sample address book.
    public static let annaNumber = "+31623456789"
    /// Not a real pairing code: it only fills the QR code's square.
    public static let dummyLinkCode = "2@SAMPLE-ONLY-NOT-A-WHATSAPP-CODE,0000000000000000,AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

    /// Link's status in one of the contract's states (`WhatsAppState`), as the server sends it:
    /// the account and counts only while linked.
    public static func whatsappStatus(
        _ state: String = "connected", syncing: Bool = false, readReceipts: Bool = true, unread: Int = 3
    ) -> WhatsAppStatus {
        let linked = WhatsAppState(rawValue: state)?.linked == true
        return WhatsAppStatus(
            state: state, readReceipts: readReceipts, syncing: syncing,
            account: linked ? WhatsAppAccount(numberRedacted: "+31*******78", linkedAt: "2026-11-02T09:12:00Z", shownAs: "Link server") : nil,
            lastConnectedAt: linked ? "2026-12-10T20:10:00Z" : nil, historySince: linked ? "2026-11-02T09:12:00Z" : nil,
            unreadChats: linked ? 2 : 0, unreadMessages: linked ? unread : 0
        )
    }

    /// What the screens show for a status in this state, as the model works it out.
    public static func whatsappConnection(_ state: String) -> WhatsAppConnection {
        WhatsAppText.connection(status: whatsappStatus(state), absent: false, unreachable: false)
    }

    static func waUnusable(_ state: String, mismatchHeld: Bool = false) -> WhatsAppUnusable? {
        WhatsAppText.unusable(whatsappStatus(state), connection: whatsappConnection(state), mismatchHeld: mismatchHeld)
    }

    static func waMessage(
        _ n: Int, _ chat: String, _ direction: String, _ text: String?, at: String, status: String? = nil, kind: String = "text",
        origin: String? = nil, sender: String? = nil, duration: Int? = nil
    ) -> WhatsAppMessage {
        WhatsAppMessage(
            messageId: String(format: "wm_7f00000000000000000000000000%04x", n), chatId: chat, version: Int64(n), direction: direction, kind: kind,
            text: text, durationS: duration, sender: sender.map { WhatsAppSender(name: $0) },
            status: status ?? (direction == "inbound" ? "received" : "sent"), origin: origin ?? (direction == "outbound" ? "link" : nil),
            createdAt: at
        )
    }

    /// Anna's chat: yesterday's plan made on the Fold, this morning from this phone.
    public static let whatsappAnna: [WhatsAppMessage] = [
        waMessage(1, waAnna, "inbound", "Still on for the boat tour tomorrow?", at: "2026-12-09T20:04:00Z"),
        waMessage(2, waAnna, "outbound", "Yes! 10:00 at the canal?", at: "2026-12-09T20:06:00Z", status: "read", origin: "primary"),
        waMessage(3, waAnna, "inbound", "Deal 👍", at: "2026-12-09T20:07:00Z"),
        waMessage(4, waAnna, "outbound", "Parking the bike, almost there", at: "2026-12-10T08:33:00Z", status: "read"),
        waMessage(5, waAnna, "inbound", "I’m by the canal entrance 🚲", at: "2026-12-10T08:41:00Z"),
    ]

    public static var whatsappChats: [WhatsAppChat] {
        [
            WhatsAppChat(
                chatId: waAnna, version: 5, kind: "direct", name: "Anna", phone: annaNumber, unread: 1, canSend: true,
                lastActivityAt: "2026-12-10T08:41:00Z", lastMessage: whatsappAnna.last
            ),
            WhatsAppChat(
                chatId: waMilo, version: 3, kind: "direct", name: "Milo Janssen", phone: "+31687650012", unread: 2, canSend: true,
                lastActivityAt: "2026-12-10T08:12:00Z",
                lastMessage: waMessage(12, waMilo, "inbound", "Can you send me the address?", at: "2026-12-10T08:12:00Z")
            ),
            WhatsAppChat(
                chatId: waTexel, version: 9, kind: "group", name: "Texel weekend", members: 4, unread: 0, muted: true, canSend: true,
                lastActivityAt: "2026-12-10T07:30:00Z",
                lastMessage: waMessage(21, waTexel, "inbound", "Ferry is booked for the 27th ⛴️", at: "2026-12-10T07:30:00Z", sender: "Noor")
            ),
            WhatsAppChat(
                chatId: waNoor, version: 4, kind: "direct", name: "Noor Bakker", phone: "+31687650034", unread: 0, canSend: true,
                lastActivityAt: "2026-12-09T17:45:00Z",
                lastMessage: waMessage(31, waNoor, "outbound", "Thanks for the photos!", at: "2026-12-09T17:45:00Z", status: "read")
            ),
            WhatsAppChat(
                chatId: waLotte, version: 2, kind: "direct", name: "Lotte Visser", phone: "+31687650056", unread: 0, canSend: true,
                lastActivityAt: "2026-12-07T11:20:00Z",
                lastMessage: waMessage(41, waLotte, "inbound", nil, at: "2026-12-07T11:20:00Z", kind: "voice", duration: 42)
            ),
        ]
    }

    public static func whatsappRows(names: ContactNames = contacts, typingIn: String? = nil) -> [WhatsAppChatRow] {
        let typing = typingIn.map { [$0: WhatsAppTypingEvent(chatId: $0, state: "typing", expiresAt: "2026-12-10T20:31:00Z")] } ?? [:]
        // The rows ask about typing at "now": the sample's event runs past Samples.now.
        return WhatsAppText.rows(whatsappChats, pending: [], typing: typing, names: names, calendar: smsCalendar)
    }

    /// Messages with WhatsApp's lane (design B), with Link's status in `state` (a contract
    /// state). `kept`: the chats read before stay while Link's WhatsApp is unavailable.
    public static func whatsappMessages(
        lane: MessagesLane = .whatsapp, state: String = "connected", selectedChat: String? = nil,
        selectedPeer: String? = nil, query: String = "", names: ContactNames = contacts, firstSends: [WhatsAppPending] = [],
        kept: Bool = false, resumeNote: String? = nil
    ) -> MessagesUiState {
        let connection = whatsappConnection(state)
        let unusable = waUnusable(state)
        var state = messages(selectedPeer: selectedPeer, names: names)
        let searching = !query.isEmpty
        state.query = query
        // As the app searches texts with WhatsApp around: names, numbers and the words in them.
        if searching {
            state.rows = state.rows.filter {
                $0.title.localizedCaseInsensitiveContains(query) || $0.preview.localizedCaseInsensitiveContains(query)
            }
        }
        let linked = connection.linked || connection == .unreachable || kept
        // As the model lists them: a first send to a number has its own row until Link answers it.
        var rows = whatsappRows(names: names)
        if !firstSends.isEmpty {
            rows = (rows + WhatsAppText.newChatRows(firstSends, names: names, calendar: smsCalendar))
                .sorted { $0.lastAt != $1.lastAt ? $0.lastAt > $1.lastAt : $0.chatId > $1.chatId }
        }
        state.whatsapp = WhatsAppLaneUiState(
            lane: lane,
            rows: linked && !searching ? rows : [],
            connection: connection,
            unread: connection.linked ? 3 : 0,
            textsUnread: smsUnread,
            selectedChat: selectedChat,
            searchRows: searching ? whatsappRows(names: names).filter { $0.title.localizedCaseInsensitiveContains(query) || $0.preview.localizedCaseInsensitiveContains(query) }
                .map { var r = $0; r.match = query; return r } : [],
            unusable: unusable,
            resumeNote: resumeNote
        )
        return state
    }

    /// Anna's WhatsApp chat, with Link's status in `state` (a contract state). `pending`: a send
    /// this phone made that Link hasn't answered. `suggestions`: Link's replies to her newest
    /// message (reply suggestions on). `photos`: her photo from the boat and one sent from here,
    /// as `photoState` has them.
    public static func whatsappChat(
        state: String = "connected", draft: String = "", pending: [WhatsAppPending] = [],
        typing: Bool = false, names: ContactNames = contacts, resumeNote: String? = nil, suggestions: [String] = [],
        photos: Bool = false, photoState: WhatsAppBubblePhoto.State? = nil
    ) -> WhatsAppChatUiState {
        let connection = whatsappConnection(state)
        let chat = whatsappChats[0]
        let messages = photos ? whatsappAnna + whatsappAnnaPhotos : whatsappAnna
        var items = WhatsAppText.thread(
            chat, messages: messages, pending: pending, checking: [], notes: [:], atStart: false, historySince: nil, names: names,
            calendar: smsCalendar
        ).filter { $0 != .more }
        // As the model fills them in: the photos it holds, in memory.
        for i in items.indices {
            guard case .bubble(var b) = items[i], let photo = b.photo else { continue }
            b.photo?.state = photoState ?? .ready(photo.id == whatsappAnnaPhotos[0].messageId ? sampleCanalPhoto : sampleBridgePhoto)
            items[i] = .bubble(b)
        }
        return WhatsAppChatUiState(
            chatId: waAnna,
            title: WhatsAppText.title(chat, names: names),
            firstName: WhatsAppText.firstName(chat, names: names),
            person: names.match(annaNumber)?.name,
            items: items,
            typing: typing ? WhatsAppText.typing : nil,
            draft: draft,
            connection: connection,
            quickReplies: connection.canSend && draft.isEmpty && pending.isEmpty ? suggestions : [],
            smsPeer: WhatsAppText.smsPeer(chat),
            textsUnread: false,
            callNumber: PhoneFormat.display(annaNumber),
            canLink: waUnusable(state)?.canLink == true,
            resumeNote: resumeNote,
            canSendPhotos: connection.canSend
        )
    }

    /// Anna's photo from the boat, then one sent from this phone, then her question: newer than
    /// `whatsappAnna`.
    public static let whatsappAnnaPhotos: [WhatsAppMessage] = {
        var boat = waMessage(6, waAnna, "inbound", "On the boat already! 🛶", at: "2026-12-10T08:52:00Z", kind: "photo")
        boat.photoAvailable = true
        var mine = waMessage(7, waAnna, "outbound", nil, at: "2026-12-10T08:55:00Z", status: "delivered", kind: "photo")
        mine.photoAvailable = true
        let ask = waMessage(8, waAnna, "inbound", "Is that the bridge by the café? Want to meet there after?", at: "2026-12-10T08:57:00Z")
        return [boat, mine, ask]
    }()

    /// Replies Link might suggest to Anna's question.
    public static let whatsappSuggestions = ["Yes, see you there!", "Which café?", "Can we make it 12:30?"]

    /// A made-up picture: a canal with houses and a boat, drawn here (landscape).
    public static let sampleCanalPhoto: Data = drawPhoto(size: CGSize(width: 1200, height: 900)) { ctx, size in
        let sky = CGGradient(colorsSpace: nil, colors: [UIColor(red: 0.55, green: 0.75, blue: 0.95, alpha: 1).cgColor, UIColor(red: 0.93, green: 0.95, blue: 0.98, alpha: 1).cgColor] as CFArray, locations: nil)!
        ctx.drawLinearGradient(sky, start: .zero, end: CGPoint(x: 0, y: size.height * 0.6), options: [])
        let colors: [UIColor] = [.systemBrown, .systemRed, .systemOrange, .systemTeal, .systemIndigo, .brown, .systemPink]
        var x: CGFloat = 0
        var n = 0
        while x < size.width {
            let w: CGFloat = 150 + CGFloat(n % 3) * 20
            let h: CGFloat = 260 + CGFloat((n * 37) % 90)
            let base = size.height * 0.6
            colors[n % colors.count].withAlphaComponent(0.85).setFill()
            ctx.fill(CGRect(x: x, y: base - h, width: w, height: h))
            ctx.move(to: CGPoint(x: x, y: base - h))
            ctx.addLine(to: CGPoint(x: x + w / 2, y: base - h - 60))
            ctx.addLine(to: CGPoint(x: x + w, y: base - h))
            ctx.fillPath()
            UIColor.white.withAlphaComponent(0.8).setFill()
            for row in 0..<3 {
                for col in 0..<2 {
                    ctx.fill(CGRect(x: x + 25 + CGFloat(col) * (w / 2 - 10), y: base - h + 40 + CGFloat(row) * 70, width: 30, height: 42))
                }
            }
            x += w + 6
            n += 1
        }
        UIColor(red: 0.12, green: 0.42, blue: 0.5, alpha: 1).setFill()
        ctx.fill(CGRect(x: 0, y: size.height * 0.6, width: size.width, height: size.height * 0.4))
        UIColor.white.withAlphaComponent(0.25).setFill()
        for i in 0..<14 { ctx.fill(CGRect(x: CGFloat(i * 97 % 1100), y: size.height * 0.66 + CGFloat(i * 23 % 240), width: 80, height: 5)) }
        UIColor(red: 0.95, green: 0.95, blue: 0.92, alpha: 1).setFill()
        ctx.move(to: CGPoint(x: 380, y: 700))
        ctx.addLine(to: CGPoint(x: 860, y: 700))
        ctx.addLine(to: CGPoint(x: 800, y: 770))
        ctx.addLine(to: CGPoint(x: 430, y: 770))
        ctx.fillPath()
        UIColor(red: 0.2, green: 0.25, blue: 0.3, alpha: 1).setFill()
        ctx.fill(CGRect(x: 500, y: 640, width: 220, height: 60))
    }

    /// A made-up picture: a bridge at golden hour, drawn here (portrait).
    public static let sampleBridgePhoto: Data = drawPhoto(size: CGSize(width: 900, height: 1200)) { ctx, size in
        let sky = CGGradient(colorsSpace: nil, colors: [UIColor(red: 0.98, green: 0.62, blue: 0.35, alpha: 1).cgColor, UIColor(red: 0.99, green: 0.86, blue: 0.6, alpha: 1).cgColor] as CFArray, locations: nil)!
        ctx.drawLinearGradient(sky, start: .zero, end: CGPoint(x: 0, y: size.height * 0.62), options: [])
        UIColor(red: 1, green: 0.95, blue: 0.75, alpha: 1).setFill()
        ctx.fillEllipse(in: CGRect(x: 560, y: 260, width: 160, height: 160))
        UIColor(red: 0.2, green: 0.36, blue: 0.45, alpha: 1).setFill()
        ctx.fill(CGRect(x: 0, y: size.height * 0.62, width: size.width, height: size.height * 0.38))
        UIColor(red: 0.45, green: 0.25, blue: 0.2, alpha: 1).setFill()
        ctx.fill(CGRect(x: 0, y: 640, width: size.width, height: 70))
        UIColor(red: 0.2, green: 0.36, blue: 0.45, alpha: 1).setFill()
        for i in 0..<3 {
            ctx.fillEllipse(in: CGRect(x: CGFloat(60 + i * 280), y: 690, width: 220, height: 160))
        }
        UIColor.white.withAlphaComponent(0.3).setFill()
        for i in 0..<10 { ctx.fill(CGRect(x: CGFloat(i * 89 % 800), y: 860 + CGFloat(i * 31 % 300), width: 70, height: 5)) }
    }

    static func drawPhoto(size: CGSize, _ draw: (CGContext, CGSize) -> Void) -> Data {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let image = UIGraphicsImageRenderer(size: size, format: format).image { draw($0.cgContext, size) }
        return image.jpegData(compressionQuality: 0.8) ?? Data()
    }

    /// Two photos picked to send to Anna, the first with a caption.
    public static var whatsappPicked: [WhatsAppPhotoDraft] {
        [
            WhatsAppPhotoDraft(id: "p1", jpeg: sampleBridgePhoto, caption: "The bridge by the café"),
            WhatsAppPhotoDraft(id: "p2", jpeg: sampleCanalPhoto),
        ]
    }

    /// The Texel group: several senders, no lane switch.
    public static func whatsappGroup(names: ContactNames = contacts) -> WhatsAppChatUiState {
        let chat = whatsappChats[2]
        let messages = [
            waMessage(18, waTexel, "inbound", "Who’s bringing the board games?", at: "2026-12-10T07:02:00Z", sender: "Milo Janssen"),
            waMessage(19, waTexel, "outbound", "I’ll bring two", at: "2026-12-10T07:05:00Z", status: "delivered"),
            waMessage(20, waTexel, "inbound", "Perfect", at: "2026-12-10T07:20:00Z", sender: "Noor"),
            waMessage(21, waTexel, "inbound", "Ferry is booked for the 27th ⛴️", at: "2026-12-10T07:30:00Z", sender: "Noor"),
        ]
        return WhatsAppChatUiState(
            chatId: waTexel, title: WhatsAppText.title(chat, names: names), firstName: WhatsAppText.firstName(chat, names: names), group: true,
            members: 4,
            items: WhatsAppText.thread(
                chat, messages: messages, pending: [], checking: [], notes: [:], atStart: true, historySince: "2026-11-02T09:12:00Z", names: names,
                calendar: smsCalendar
            ),
            connection: .connected(syncing: false), canSendPhotos: true
        )
    }

    /// A send from this phone that Link didn't answer: in doubt, never sent again by itself.
    public static let whatsappUnsure = WhatsAppPending(
        key: "3f2b8c1e-7a4d-4e6f-9b0c-1d2e3f4a5b6c", chatId: waAnna, to: nil, text: "Which side of the bridge?",
        startedAt: Timestamp.parse("2026-12-10T08:44:00Z")!, account: "2026-11-02T09:12:00Z", state: .unsure
    )

    /// A first send to a number Link had no chat with, in doubt: its own row in the lane, and
    /// on New message for that number, until Link answers it.
    public static let whatsappFirstSend = WhatsAppPending(
        key: "5c4b3a29-1807-4f6e-8d5c-4b3a29180716", chatId: nil, to: "+31687650078", text: "Hi! It’s Sam, from the climbing gym.",
        startedAt: Timestamp.parse("2026-12-10T08:50:00Z")!, account: "2026-11-02T09:12:00Z", state: .unsure
    )

    /// A chat Link removed (or whose store started anew) while it was on screen.
    public static func whatsappChatGone() -> WhatsAppChatUiState {
        WhatsAppChatUiState(
            chatId: waAnna, title: WhatsAppText.lane, firstName: WhatsAppText.lane, canSendHere: false, error: WhatsAppText.chatGone
        )
    }

    /// Anna's texts beside her WhatsApp (design B's Texts lane in a chat).
    public static func whatsappTexts(names: ContactNames = contacts, moved: Bool = false) -> ConversationUiState {
        let entries = [
            message(31, "outbound", peer: annaNumber, "Driving or train?", by: thisPhone, at: "2026-12-10T07:02:00Z"),
            message(32, "inbound", peer: annaNumber, "I’ll take the train.", at: "2026-12-10T07:15:00Z"),
        ].map(SMSEntry.init)
        return ConversationUiState(
            peer: annaNumber,
            contact: SMSRules.contact(peer: annaNumber, names: names),
            items: SMSRules.thread(peer: annaNumber, entries: entries, pending: [], notes: [:], selfDeviceId: selfDeviceId, calendar: smsCalendar),
            draft: moved ? "Which side of the bridge?" : "",
            lanes: true,
            whatsappChat: waAnna,
            whatsappUnread: true,
            movedNote: moved
        )
    }

    /// New message by WhatsApp. `sends`: this number's sends Link hasn't answered (opened from
    /// its row in the lane).
    public static func whatsappNew(
        lookup: WhatsAppLookup? = .onWhatsApp(chatId: nil), state: String = "connected", sends: [WhatsAppPending] = []
    ) -> WhatsAppNewUiState {
        WhatsAppNewUiState(
            to: "06 8765 0078", lookup: lookup, numberValid: true,
            draft: lookup == .notOnWhatsApp || !sends.isEmpty ? "" : "Hi! It’s Sam, from the climbing gym.", connection: whatsappConnection(state),
            sends: sends.map(WhatsAppText.bubble), canLink: waUnusable(state)?.canLink == true
        )
    }

    /// Settings › WhatsApp with Link's status in `state` (a contract state).
    public static func whatsappSettings(
        _ state: String = "connected", linking: Bool = false, code: String? = nil, error: String? = nil, unlinkAsked: Bool = false,
        toast: String? = nil, mismatchHeld: Bool = false
    ) -> WhatsAppSettingsUiState {
        WhatsAppSettingsUiState(
            connection: whatsappConnection(state), status: whatsappStatus(state), linkCode: code, linking: linking, error: error,
            unlinkAsked: unlinkAsked, toast: toast, mismatchHeld: mismatchHeld, timeZone: timeZone
        )
    }

    /// Settings with the WhatsApp row.
    public static func settingsWithWhatsApp(_ state: String = "connected") -> SettingsUiState {
        var s = settings
        s.whatsapp = WhatsAppRowState(whatsappConnection(state))
        return s
    }
}

#Preview("WhatsApp lane") {
    NavigationStack { MessagesScreen(state: Samples.whatsappMessages()) }
}

#Preview("WhatsApp chat") {
    NavigationStack { WhatsAppChatScreen(state: Samples.whatsappChat()) }
}

#Preview("WhatsApp photos") {
    NavigationStack { WhatsAppChatScreen(state: Samples.whatsappChat(suggestions: Samples.whatsappSuggestions, photos: true)) }
}

#Preview("WhatsApp send photos") {
    WhatsAppSendPhotosSheet(to: "Anna de Vries", drafts: Samples.whatsappPicked)
}

#Preview("WhatsApp settings") {
    NavigationStack { WhatsAppSettingsScreen(state: Samples.whatsappSettings()) }
}
#endif
