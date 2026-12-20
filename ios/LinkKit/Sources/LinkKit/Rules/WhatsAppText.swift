import Foundation

// What the WhatsApp screens say and show (design B, docs/ios-app.md 8w), worked out from the
// server's data only: no seen times, phone models, self names or delivery claims Link didn't
// get from WhatsApp. The primary phone runs WhatsApp. Calls and texts use the Gateway.
// Nothing here logs. Texts and names only reach the screen.

/// Where an outbound bubble stands, as its line under it says.
public enum WhatsAppMeta: Sendable, Equatable {
    /// An inbound message's time.
    case time(String)
    /// On its way from this phone ("Sending…" with a spinner).
    case sending
    /// "Checking with WhatsApp…": Check now is running.
    case checking
    /// "21:06 · From your primary phone · ✓ Sent, not delivered yet".
    case sent(time: String, fromFold: Bool)
    case delivered(time: String, fromFold: Bool)
    case read(time: String, fromFold: Bool)
    /// "Not sure it was delivered" with Check now, and "Link won't send it again by itself."
    case unsure
    /// "Not sent" and why; Send again only by a tap, with a new key.
    case notSent(String)
    /// An outbound message whose status this app doesn't know: its time only.
    case plain(String)
}

/// What a bubble's button does.
public enum WhatsAppBubbleAction: Sendable, Equatable {
    /// Asks Link what became of it; never sends.
    case checkNow
    /// Sends the same text again as a new message (a new key): only after Link said the
    /// first never went.
    case sendAgain
    /// Drops a send Link refused.
    case discard
}

/// A photo Link holds, in a bubble: fetched when it shows, kept in memory only.
public struct WhatsAppBubblePhoto: Sendable, Equatable {
    public enum State: Sendable, Equatable {
        /// Not asked for yet: the bubble asks when it shows.
        case idle
        case loading
        /// The JPEG, checked against Link's limits.
        case ready(Data)
        /// Link didn't answer: tap to try again.
        case failed
        /// Link no longer has it (expired, deleted): only on your primary phone now.
        case gone
        /// This phone's own send after Link restarted: the picture isn't kept on the phone.
        case notKept
    }

    /// The message id, or `pending:<key>` for a send Link hasn't answered.
    public var id: String
    public var state: State

    public init(id: String, state: State = .idle) {
        self.id = id
        self.state = state
    }

    public var data: Data? { if case .ready(let d) = state { d } else { nil } }
}

/// Media that Link can’t display can be opened on the primary phone.
public struct WhatsAppMedia: Sendable, Equatable {
    public var kind: WhatsAppMessageKind
    /// "Voice message · 0:14", "Photo", "Document".
    public var title: String
    /// "Play it on your primary phone", "Open it on your primary phone".
    public var note: String
}

public struct WhatsAppBubble: Sendable, Equatable, Identifiable {
    /// The message id, or `pending:<key>` for a send Link hasn't answered.
    public var id: String
    public var outgoing: Bool
    /// The text (or a caption); nil for media without one and a deleted message.
    public var text: String?
    public var media: WhatsAppMedia?
    /// A photo Link holds: drawn in the bubble, with the caption in `text`.
    public var photo: WhatsAppBubblePhoto?
    /// "This message was deleted.": shown in italics.
    public var revoked: Bool
    public var edited: Bool
    /// Longer than Link keeps: "The rest is on your primary phone."
    public var truncated: Bool
    /// A group's sender over the first bubble of a run.
    public var sender: String?
    /// First of a run from the same side and sender (the tail and the name go here).
    public var first: Bool
    /// Shown under the last bubble of a run, and under every outbound one still in doubt.
    public var meta: WhatsAppMeta?
    public var actions: [WhatsAppBubbleAction]
    /// What came of Check now ("Still not sure. Link checks again when you open the chat.").
    public var note: String?

    public init(
        id: String, outgoing: Bool, text: String?, media: WhatsAppMedia? = nil, photo: WhatsAppBubblePhoto? = nil, revoked: Bool = false,
        edited: Bool = false, truncated: Bool = false, sender: String? = nil, first: Bool = true, meta: WhatsAppMeta? = nil,
        actions: [WhatsAppBubbleAction] = [], note: String? = nil
    ) {
        self.id = id
        self.outgoing = outgoing
        self.text = text
        self.media = media
        self.photo = photo
        self.revoked = revoked
        self.edited = edited
        self.truncated = truncated
        self.sender = sender
        self.first = first
        self.meta = meta
        self.actions = actions
        self.note = note
    }
}

public enum WhatsAppThreadItem: Sendable, Equatable, Identifiable {
    case day(String)
    case bubble(WhatsAppBubble)
    /// Link's history starts here: older messages are only on your primary phone.
    case historyStart(String)
    /// More messages before these: loaded when scrolled to.
    case more
    case loadingOlder(String)
    case retryOlder

    public var id: String {
        switch self {
        case .day(let label): "day:" + label
        case .bubble(let b): b.id
        case .historyStart: "history-start"
        case .more: "more"
        case .loadingOlder(let cursor): "older:" + cursor
        case .retryOlder: "retry-older"
        }
    }
}

/// The ticks in front of a row's preview.
public enum WhatsAppTicks: Sendable, Equatable { case sent, delivered, read }

/// One WhatsApp row of Messages.
public struct WhatsAppChatRow: Sendable, Equatable, Identifiable {
    /// The chat's id, or for a search hit in a message the chat's and the message's: one chat
    /// can have several hits.
    public var id: String
    public var chatId: String
    public var title: String
    public var group: Bool
    /// Whose face: the contact's name for a direct chat, nil for a group or a bare number.
    public var person: String?
    public var preview: String
    /// Someone types now: the preview says so in the accent.
    public var typing: Bool
    /// The last message is in doubt or wasn't sent: the preview is orange.
    public var warn: Bool
    public var ticks: WhatsAppTicks?
    /// A photo or voice message: its icon in front of the preview.
    public var mediaKind: WhatsAppMessageKind?
    public var time: String
    public var unread: Int
    public var muted: Bool
    /// The words of a search hit to mark.
    public var match: String?
    /// For sorting: the last activity.
    public var lastAt: Date

    public init(
        chatId: String, title: String, group: Bool, person: String? = nil, preview: String, typing: Bool = false, warn: Bool = false,
        ticks: WhatsAppTicks? = nil, mediaKind: WhatsAppMessageKind? = nil, time: String, unread: Int = 0, muted: Bool = false,
        match: String? = nil, lastAt: Date = Date(timeIntervalSince1970: 0), id: String? = nil
    ) {
        self.id = id ?? chatId
        self.chatId = chatId
        self.title = title
        self.group = group
        self.person = person
        self.preview = preview
        self.typing = typing
        self.warn = warn
        self.ticks = ticks
        self.mediaKind = mediaKind
        self.time = time
        self.unread = unread
        self.muted = muted
        self.match = match
        self.lastAt = lastAt
    }
}

/// How WhatsApp is on Link, as the lane's header, the composer and the settings say it.
public enum WhatsAppConnection: Sendable, Equatable {
    /// The server has no WhatsApp (404), or it wasn't read yet: Messages looks as before.
    case absent
    /// Not linked (or WhatsApp removed it, or another account scanned): Link WhatsApp, where
    /// the state allows it (`WhatsAppText.unusable`).
    case notLinked
    /// Link's WhatsApp service doesn't answer (`unavailable`, or a state this app doesn't
    /// know): nothing is linked or unlinked from here, and what was read stays.
    case unavailable
    case connecting
    /// Connected; `syncing` while it catches up.
    case connected(syncing: Bool)
    /// Linked but not connected now (WhatsApp offline, or it blocked Link for a while).
    case offline
    case paused
    /// The Link server didn't answer the last read.
    case unreachable

    public var linked: Bool {
        switch self {
        case .connecting, .connected, .offline, .paused: true
        default: false
        }
    }

    public var canSend: Bool { if case .connected = self { true } else { false } }
}

/// Why WhatsApp can't be used here (`WhatsAppText.unusable`): the lane's card, Settings'
/// hero, and whether Link WhatsApp is offered.
public struct WhatsAppUnusable: Sendable, Equatable {
    /// The lane's card: "WhatsApp isn’t linked".
    public var title: String
    /// Settings › WhatsApp's card: "Not linked".
    public var hero: String
    public var body: String
    /// Link WhatsApp is offered: the state is one Link links from.
    public var canLink: Bool

    public init(title: String, hero: String, body: String, canLink: Bool) {
        self.title = title
        self.hero = hero
        self.body = body
        self.canLink = canLink
    }
}

/// A send kept in the phone's protected outbox until its outcome is known or the user
/// discards it. A status check uses the saved key and never sends the text again.
public struct WhatsAppPending: Sendable, Equatable {
    public enum State: Sendable, Equatable {
        case sending
        /// No answer: Link may have it. Only `GET /v1/whatsapp/sends/{key}` says.
        case unsure
        case checking
        /// Link said it never went (a refusal, or the key fenced): Send again or discard.
        case notSent(String)
    }

    /// The `Idempotency-Key`, a lowercase UUID, used once.
    public var key: String
    /// The chat, or the number of a new direct chat (`to`).
    public var chatId: String?
    public var to: String?
    /// The text, or a photo's caption ("" for none).
    public var text: String
    /// A photo (`POST /v1/whatsapp/photos`): its JPEG stays in memory only, so after a restart
    /// it can be asked about but never sent again.
    public var photo: Bool
    public var startedAt: Date
    /// The linked account's `linked_at` when it started: another account never answers for it.
    public var account: String?
    /// The enrollment (device id) that sent it: keys are per phone.
    public var deviceId: String?
    public var state: State
    /// After Check now: what came of it.
    public var note: String?
    /// Too old for Link to answer for its key (`keyLifetime`): it is never asked about again,
    /// only discarded by the person.
    public var expired: Bool

    public init(
        key: String, chatId: String?, to: String?, text: String, startedAt: Date, account: String?, deviceId: String? = nil, state: State = .sending,
        note: String? = nil, expired: Bool = false, photo: Bool = false
    ) {
        self.key = key
        self.chatId = chatId
        self.to = to
        self.text = text
        self.photo = photo
        self.startedAt = startedAt
        self.account = account
        self.deviceId = deviceId
        self.state = state
        self.note = note
        self.expired = expired
    }

    public var id: String { WhatsAppText.pendingPrefix + key }
}

extension WhatsAppPending: CustomStringConvertible {
    /// Never the text or the number.
    public var description: String { "WhatsAppPending(\(key), chat: \(chatId ?? "new"), \(state)\(photo ? ", photo" : ""))" }

    /// One line for a row: the text, or "Photo" and its caption.
    var preview: String {
        let text = text.replacingOccurrences(of: "\n", with: " ")
        guard photo else { return text }
        return text.isEmpty ? WhatsAppText.photo : "\(WhatsAppText.photo) · \(text)"
    }
}

public enum WhatsAppText {
    public static let pendingPrefix = "pending:"
    /// A send by number Link hasn't answered, as its own row in the WhatsApp lane:
    /// `to:<E.164>` (never a chat id).
    public static let newChatPrefix = "to:"
    /// Keys Link answers for: older ones may be gone (contract.WhatsAppIdempotencyTTL).
    public static let keyLifetime: TimeInterval = 7 * 24 * 3600
    /// How long this phone asks Link about a key: a day less than Link keeps it, so a clock
    /// that is off never makes an answer about a forgotten key look like proof.
    public static let checkWindow: TimeInterval = keyLifetime - 24 * 3600

    /// A send started at `startedAt` may still be asked about (`GET /v1/whatsapp/sends/{key}`).
    /// One from the future (the clock was changed) can't be trusted either.
    public static func checkable(startedAt: Date, now: Date) -> Bool {
        let age = now.timeIntervalSince(startedAt)
        return age > -300 && age < checkWindow
    }
    /// How often this phone tells a chat it's typing, at most.
    public static let typingEvery: TimeInterval = 5

    // MARK: Words

    public static let lane = "WhatsApp"
    public static let textsLane = "Texts"
    public static let laneFooter = "WhatsApp only. Swipe left for texts."
    public static let textsFooter = "Texts only, from your mobile number. Swipe right for WhatsApp."
    public static let textsHeader = "Mobile line · through the Gateway"
    public static let searchPrompt = "Search WhatsApp and texts"
    public static let searchHint = "Search names and words in WhatsApp and texts. Each result stays in its own lane."
    public static func noResults(_ q: String) -> String { "No results for “\(q)”." }
    public static let notLinkedTitle = "WhatsApp isn’t linked"
    public static let notLinkedBody = "Link your primary phone to read and send WhatsApp messages here. Texts keep working."
    public static let linkWhatsApp = "Link WhatsApp"
    public static let resume = "Resume"
    public static let manage = "Manage"
    public static let placeholder = "WhatsApp message"
    public static let sendLabel = "Send with WhatsApp"
    public static let checkNow = "Check now"
    public static let sendAgain = "Send again"
    public static let discard = "Discard"
    public static let wontResend = "Link won’t send it again by itself."
    public static let notSure = "Not sure it was delivered"
    public static let notSent = "Not sent"
    public static let sending = "Sending…"
    public static let checking = "Checking with WhatsApp…"
    public static let sentNotDelivered = "Sent, not delivered yet"
    public static let delivered = "Delivered"
    public static let read = "Read"
    public static let fromPrimaryPhone = "From your primary phone"
    public static let deleted = "This message was deleted."
    public static let edited = "Edited"
    public static let truncatedNote = "The rest is on your primary phone."
    public static let typing = "typing…"
    public static let textInstead = "Text instead"
    public static let movedToTexts = "Draft moved to Texts. It goes as an SMS only when you tap Send."
    public static let olderOnPrimary = "Older messages are on your primary phone."
    public static let loadingOlder = "Loading older messages…"
    public static let cantSendHere = "You can’t send to this chat from Link."
    public static let unreachable = "Can’t reach the Link server. At home on Wi-Fi, or Tailscale on?"
    public static let homeOnly = "Only on your home Wi-Fi. Linking and WhatsApp settings can’t change from away."
    public static let setScreenLock = "Set a screen lock to change WhatsApp on Link."
    public static let checkReason = "Change WhatsApp on Link"
    public static let newTitle = "New message"
    public static let newFooter = "Link is one of your WhatsApp linked devices, like WhatsApp on a computer. Calls and texts still go through the Gateway."
    public static let goesWithWhatsApp = "WhatsApp · linked to your primary phone"
    public static let notAvailableNow = "WhatsApp isn’t available on Link right now."
    public static let goesAsText = "Goes as a text from the Gateway’s mobile number."
    /// Under the Texts composer when WhatsApp shows too.
    public static let textRoute = "Text from the Gateway"
    public static let notOnWhatsApp = "Not on WhatsApp. Send a text instead."
    public static let lookingUp = "Checking WhatsApp…"
    public static let lookupFailed = "Couldn’t check WhatsApp. Try again."
    public static let invalidNumber = "Check the number: a mobile number like 06 1234 5678 or +31 6 1234 5678."
    public static let checkFirst = "Link checks the number with WhatsApp first. Try again in a moment."
    public static let notKept = "Link couldn’t keep this message safely on the phone, so it wasn’t sent. Your text is still here."
    public static let tooOldToCheck = "Too old for Link to check. Check your primary phone. Link won’t send it again."
    public static let goneFromLink = "Link no longer has this message. Check your primary phone. Link won’t send it again."
    public static let chatGone = "This chat isn’t on Link any more."

    // Photos
    public static let photo = "Photo"
    public static let photoLoadFailed = "Couldn’t load the photo. Tap to try again."
    public static let photoGone = "This photo isn’t on Link any more. It may still be on your primary phone."
    public static let photoNotKept = "Link doesn’t keep sent photos on the phone."
    public static let photoDeleted = "This photo was deleted."
    public static let addPhoto = "Add photo"
    public static let photoLibrary = "Photo Library"
    public static let camera = "Camera"
    public static let captionPlaceholder = "Add a caption"
    public static let sendPhotosTitle = "Send photos"
    public static func sendPhotos(_ n: Int) -> String { n == 1 ? "Send photo" : "Send \(n) photos" }
    public static let photosEachAlone = "Each photo goes as its own WhatsApp message, with its own caption."
    public static let photoCantPrepare = "Link couldn’t use this photo. Try another one."
    public static let photoTooBig = "This photo is too big to send from Link."
    public static let photosUnsupported = "This Link server can’t send photos yet."
    public static let savePhoto = "Save to Photos"
    public static let sharePhoto = "Share"
    public static let savedPhoto = "Saved to Photos."
    public static let saveRefused = "Link can’t save to Photos. Allow it in Settings › Link › Photos."
    public static let photoViewerTitle = "Photo"

    // Reply suggestions
    public static let suggestionsTitle = "Reply suggestions"
    public static let suggestionsSubtitle = "Short replies to the latest message, made by OpenAI"
    public static let suggestionsFooter = "Off by default, and only on this iPhone. When it’s on and you open a chat, Link sends up to eight recent texts from it to OpenAI, including yours, to suggest up to three replies. It leaves out photos and contact records, but texts can still contain private details. A suggestion only fills the message field; nothing is sent until you tap Send."
    /// Above the footer while a choice made for Google Gemini waits for a new one.
    public static let suggestionsAskAgain = "Reply suggestions now use OpenAI instead of Google Gemini, so they were turned off. Turn them on again if you want them."
    public static let suggestionsConfirmTitle = "Send recent messages to OpenAI?"
    public static let suggestionsConfirmBody = "Link sends up to eight recent texts from the open chat to OpenAI, including yours. It leaves out photos and contact records. Texts can still contain private details. You can turn this off on this phone at any time."
    public static let suggestionsTurnOn = "Turn On"
    public static let suggestedLabel = "Suggested replies"
    public static let suggestionHint = "Puts it in the message, without sending"

    // Settings
    public static let settingsTitle = "WhatsApp"
    public static let settingsSubtitle = "A linked device on the Link server"
    public static let linkedTitle = "Linked"
    public static let linkedBody = "WhatsApp works on both phones with Link."
    public static let pausedTitle = "Paused"
    public static let pausedBody = "Nothing is sent or received here. WhatsApp still works on your primary phone."
    public static let notLinkedHero = "Not linked"
    public static let linkFooter = "You’ll scan a code with WhatsApp on your primary phone. It takes one of its linked-device slots."
    public static let scanTitle = "Scan with your primary phone"
    public static let scanBody = "The code renews every 20 seconds."
    public static let scanSteps = [
        "On your primary phone, open WhatsApp and go to Linked devices.", "Tap Link a device.", "Scan this code.",
    ]
    public static let waitingForScan = "Waiting for scan…"
    public static let readReceipts = "Read receipts"
    public static let readReceiptsBody = "Others see when you’ve read it in Link"
    public static let ifOffline = "If WhatsApp is offline"
    public static let ifOfflineBody = "Link holds your message. It never sends a text instead."
    public static let pauseTitle = "Pause on Link"
    public static let pauseOff = "Stop sending and receiving here. WhatsApp still works on your primary phone."
    public static let pauseOn = "Paused. Turn off to catch up."
    public static let unlink = "Unlink this device"
    public static let unlinkTitle = "Unlink Link from WhatsApp?"
    public static let unlinkBody = "Link stops getting WhatsApp messages. Remove it on your primary phone too, in WhatsApp › Linked devices. Texts keep working."
    public static let unlinked = "Unlinked."
    public static let unlinkedCheckPrimary = "Unlinked. Check Linked devices on your primary phone."
    public static let settingsFooter = newFooter
    public static let lockedTitle = "Unlock to change WhatsApp"
    public static let lockedBody = "Linking, pausing and read receipts need your Face ID, Touch ID or passcode, on your home Wi-Fi."
    public static let unlockAction = "Unlock"

    /// The lane's header line.
    public static func header(_ c: WhatsAppConnection) -> (text: String, warn: Bool)? {
        switch c {
        case .absent, .notLinked: nil
        case .unavailable: ("WhatsApp on Link isn’t available · nothing sent", true)
        case .connected(let syncing): ("Linked to your primary phone · " + (syncing ? "catching up" : "up to date"), false)
        case .connecting: ("Connecting to WhatsApp…", false)
        case .offline: ("WhatsApp is offline on Link · nothing sent", true)
        case .paused: ("Paused on Link · nothing sent or received", true)
        case .unreachable: ("Can’t reach Link · showing what was loaded", true)
        }
    }

    /// The line under the composer of a WhatsApp chat.
    public static func cap(_ c: WhatsAppConnection) -> (text: String, off: Bool) {
        switch c {
        case .connected: (goesWithWhatsApp, false)
        case .paused: ("WhatsApp · paused on Link", true)
        case .notLinked, .absent: ("WhatsApp · not linked", true)
        case .unavailable: ("WhatsApp · not available on Link", true)
        case .connecting: ("WhatsApp · connecting", true)
        case .offline: ("WhatsApp · offline on Link", true)
        case .unreachable: ("WhatsApp · Link not reachable", true)
        }
    }

    /// The banner over a composer that can't send now; nil when it can.
    public static func banner(_ c: WhatsAppConnection) -> String? {
        switch c {
        case .connected: nil
        case .paused: "WhatsApp is paused on Link. Nothing will be sent."
        case .notLinked, .absent: "WhatsApp isn’t linked. Nothing will be sent."
        case .unavailable: "WhatsApp isn’t available on Link right now. Nothing will be sent."
        case .connecting: "WhatsApp is connecting on Link. Nothing is sent until it’s back."
        case .offline: "WhatsApp is offline on Link. Nothing is sent until it’s back."
        case .unreachable: "Can’t reach the Link server. Nothing will be sent."
        }
    }

    /// The node under WhatsApp in the settings' route.
    public static func stateWord(_ c: WhatsAppConnection) -> String {
        switch c {
        case .connected: "Connected"
        case .connecting: "Connecting"
        case .offline: "Offline"
        case .paused: "Connected"
        case .notLinked, .absent: "Not linked"
        case .unavailable: "Not available"
        case .unreachable: "Not reachable"
        }
    }

    public static func intro(_ title: String, group: Bool) -> String {
        (group ? "Your group chat" : "With \(title)") + ", linked to your primary phone. Link never sends these as texts."
    }

    public static func textsIntro(_ title: String) -> String { "With \(title), from the Gateway’s mobile number." }
    public static func noMessages(_ first: String) -> String { "No WhatsApp messages with \(first) yet." }
    public static func groupTag(_ members: Int?) -> String { members.map { "WhatsApp group · \($0)" } ?? "WhatsApp group" }
    public static func textInstead(_ first: String) -> String { "Text \(first) instead" }
    public static func typingName(_ name: String) -> String { "\(name) is typing…" }
    public static func historySince(_ date: String) -> String { "Link has messages from \(date). Older ones are on your primary phone." }

    /// The connection from what was last read.
    public static func connection(status: WhatsAppStatus?, absent: Bool, unreachable: Bool) -> WhatsAppConnection {
        if absent { return .absent }
        guard let status else { return unreachable ? .unreachable : .absent }
        if unreachable { return .unreachable }
        switch status.stateValue {
        case .connected: return .connected(syncing: status.syncing == true)
        case .connecting: return .connecting
        case .disconnected, .blocked: return .offline
        case .paused: return .paused
        // A state this app doesn't know reads as `unavailable` (contract 4.20).
        case .unavailable: return .unavailable
        case .unlinked, .linking, .accountMismatch, .loggedOut: return .notLinked
        }
    }

    /// Why WhatsApp can't be used here, for the lane (without chats to show), New message and
    /// Settings › WhatsApp; nil while it is linked or the server can't be reached. `canLink`
    /// only in a state Link links from (`unlinked`, `linking`, `account_mismatch`,
    /// `logged_out`), never while its service is unavailable, and not once Link refused a code
    /// because it holds another account (`mismatchHeld`).
    public static func unusable(_ status: WhatsAppStatus?, connection: WhatsAppConnection, mismatchHeld: Bool = false) -> WhatsAppUnusable? {
        switch connection {
        case .unavailable:
            return WhatsAppUnusable(
                title: "WhatsApp isn’t available", hero: "Not available",
                body: "Link can’t reach its WhatsApp service right now. Calls and texts keep working.", canLink: false
            )
        case .notLinked:
            break
        default:
            return nil
        }
        let canLink = status?.stateValue.canLink == true
        switch status?.stateValue {
        case .loggedOut?:
            return WhatsAppUnusable(
                title: "WhatsApp removed Link", hero: "Removed",
                body: "Link isn’t one of your linked devices any more. Link your primary phone again to use WhatsApp here. Texts keep working.", canLink: canLink
            )
        case .accountMismatch? where mismatchHeld:
            return WhatsAppUnusable(
                title: "Link holds another WhatsApp account", hero: "Another account",
                body: "Link keeps another account’s link and can’t show a code. It needs a look on the Link server. Calls and texts keep working.",
                canLink: false
            )
        case .accountMismatch?:
            return WhatsAppUnusable(
                title: "Another account scanned the code", hero: "Another account",
                body: "Use the WhatsApp account set up for Link. Scan the code with your primary phone. Texts keep working.", canLink: canLink
            )
        case .linking?:
            return WhatsAppUnusable(
                title: notLinkedTitle, hero: "Linking",
                body: "Tap \(linkWhatsApp) to show the code. Scan it with your primary phone. Texts keep working.", canLink: canLink
            )
        default:
            return WhatsAppUnusable(title: notLinkedTitle, hero: notLinkedHero, body: notLinkedBody, canLink: canLink)
        }
    }

    /// Why a send was refused, for its bubble (only for answers that prove it wasn't sent).
    public static func reason(_ e: APIError) -> String {
        switch e.code {
        case "whatsapp_paused": "WhatsApp is paused on Link."
        case "whatsapp_cannot_send": "WhatsApp couldn’t send it from Link."
        case "whatsapp_not_on_whatsapp": "This number isn’t on WhatsApp."
        case "whatsapp_send_abandoned": "Link never got it."
        case "invalid_field", "bad_request", "payload_too_large": "Link can’t send this text."
        case "rate_limited": "Too many messages. Wait a moment."
        case "not_found": "Link doesn’t have this chat."
        default: "Link refused it."
        }
    }

    /// An answer to `POST /v1/whatsapp/messages` that proves nothing was sent with that key:
    /// refused before anything was saved or dispatched, whatever else happened to the request
    /// on its way (contract 4.20, the bridge's `send`). Everything else — `409
    /// whatsapp_not_linked` and `410 whatsapp_resync_required` (answers for a known key too),
    /// `422 idempotency_key_reused`, `408`, `403`, any 5xx, a code this app doesn't know — leaves
    /// the send in doubt. `httpStatus` 0 is a request this phone refused to send.
    public static func provesNotSent(_ e: APIError) -> Bool {
        switch (e.httpStatus, e.code) {
        case (0, _): true
        case (409, "whatsapp_paused"), (409, "whatsapp_cannot_send"), (409, "whatsapp_send_abandoned"): true
        case (422, "whatsapp_not_on_whatsapp"), (422, "invalid_field"), (400, "invalid_field"): true
        case (400, "bad_request"), (400, "idempotency_key_required"), (413, "payload_too_large"): true
        case (429, "rate_limited"): true
        case (404, "not_found"): true
        default: false
        }
    }

    /// The error codes of the contract a log line may name; anything else is logged by its
    /// HTTP status only, so nothing an answer carries goes into a log as it came.
    static let loggableCodes: Set<String> = [
        "bad_request", "payload_too_large", "unauthorized", "device_disabled", "forbidden", "not_found", "invalid_field", "rate_limited",
        "idempotency_key_required", "idempotency_key_reused", "home_lan_only", "internal", "whatsapp_unavailable", "whatsapp_not_linked",
        "whatsapp_already_linked", "whatsapp_paused", "whatsapp_cannot_send", "whatsapp_not_on_whatsapp", "whatsapp_send_abandoned",
        "whatsapp_resync_required",
    ]

    /// An error for a log line: a code of the contract, else `http_<status>`.
    public static func logCode(_ e: APIError) -> String {
        loggableCodes.contains(e.code) ? e.code : "http_\(e.httpStatus)"
    }

    /// A send's own failure, as Link recorded it.
    public static func failure(_ f: WhatsAppFailure?) -> String {
        switch f {
        case .paused: "Not sent: WhatsApp was paused on Link."
        case .unlinked: "Not sent: WhatsApp was unlinked."
        case .offlineTooLong: "Not sent: WhatsApp was offline too long."
        case .rejected: "Not sent: WhatsApp refused it."
        case .unknown, nil: "Not sent."
        }
    }

    public static func textProblem(_ p: WhatsAppRules.TextProblem) -> String {
        switch p {
        case .empty: "Type a message first."
        case .tooLong: "Too long for one WhatsApp message from Link: up to \(WhatsAppRules.maxTextChars) characters."
        case .unsupported: "This text has a character Link can’t send."
        }
    }

    // MARK: Keys and cursors

    /// A lowercase UUID (contract: the `Idempotency-Key` of a WhatsApp send).
    public static func validKey(_ s: String) -> Bool {
        let u = Array(s.utf8)
        guard u.count == 36 else { return false }
        for (i, c) in u.enumerated() {
            if [8, 13, 18, 23].contains(i) {
                guard c == 0x2d else { return false }
            } else {
                guard (c >= 0x30 && c <= 0x39) || (c >= 0x61 && c <= 0x66) else { return false }
            }
        }
        return true
    }

    /// A cursor as Link gives them: 1 to 96 base64url characters, nothing else in a URL.
    public static func validCursor(_ s: String) -> Bool {
        let u = Array(s.utf8)
        guard (1...96).contains(u.count) else { return false }
        return u.allSatisfy { ($0 >= 0x30 && $0 <= 0x39) || ($0 >= 0x41 && $0 <= 0x5a) || ($0 >= 0x61 && $0 <= 0x7a) || $0 == 0x2d || $0 == 0x5f }
    }

    /// The store a changes cursor belongs to ("<epoch hex>.<seq>" in base64url): another one
    /// means Link's WhatsApp store was made anew (relinked): everything read before goes.
    /// Nil for anything else.
    public static func epoch(ofCursor cursor: String) -> String? {
        guard validCursor(cursor) else { return nil }
        var b64 = cursor.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while b64.count % 4 != 0 { b64 += "=" }
        guard let data = Data(base64Encoded: b64), let text = String(data: data, encoding: .utf8) else { return nil }
        let parts = text.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 2, !parts[0].isEmpty, parts[0].allSatisfy(\.isHexDigit) else { return nil }
        return String(parts[0])
    }

    // MARK: Names

    /// A direct chat's title: the phone's own contact for its number first, then WhatsApp's
    /// name, then the number; a group's name, else "WhatsApp group".
    public static func title(_ chat: WhatsAppChat, names: ContactNames) -> String {
        if chat.kindValue == .group { return nonEmpty(chat.name) ?? "WhatsApp group" }
        if let phone = chat.phone, let match = names.match(phone) { return match.name }
        if let name = nonEmpty(chat.name) { return name }
        if let phone = chat.phone { return ContactText.number(phone) }
        return "WhatsApp chat"
    }

    /// The first name for "Text Anna instead", "No WhatsApp messages with Anna yet.".
    public static func firstName(_ chat: WhatsAppChat, names: ContactNames) -> String {
        if chat.kindValue == .direct, let phone = chat.phone, let person = names.person(for: phone) { return person.shortName }
        if chat.kindValue == .direct, let name = nonEmpty(chat.name) { return name.split(separator: " ").first.map(String.init) ?? name }
        return title(chat, names: names)
    }

    /// A group sender's name: the phone's contact, WhatsApp's name, the number.
    public static func sender(_ s: WhatsAppSender?, names: ContactNames) -> String? {
        guard let s else { return nil }
        if let phone = s.phone, let match = names.match(phone) { return match.name }
        if let name = nonEmpty(s.name) { return name }
        return s.phone.map(ContactText.number)
    }

    static func nonEmpty(_ s: String?) -> String? {
        guard let s, !s.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return s
    }

    /// The SMS peer that is this direct chat's number, when texting it is allowed: groups,
    /// chats without a number and numbers SMS refuses (short codes, foreign premium) never
    /// become a text or a call target.
    public static func smsPeer(_ chat: WhatsAppChat) -> String? {
        guard chat.kindValue == .direct, let phone = chat.phone, WhatsAppRules.validE164(phone) else { return nil }
        if case .allowed(let n) = SMSRules.recipient(phone) { return n }
        return nil
    }

    /// A WhatsApp draft moved to Texts joins what is typed there already: never replaces it.
    public static func appendDraft(_ existing: String, _ moving: String) -> String {
        if existing.allSatisfy(\.isWhitespace) { return moving.isEmpty ? existing : moving }
        if moving.allSatisfy(\.isWhitespace) { return existing }
        let joiner = existing.last.map { $0.isWhitespace } == true ? "" : " "
        return existing + joiner + moving
    }

    // MARK: Media and previews

    private static let playOnPrimary = "Play it on your primary phone"
    private static let openOnPrimary = "Open it on your primary phone"

    static func media(_ m: WhatsAppMessage) -> WhatsAppMedia? {
        switch m.kindValue {
        case .text: return nil
        case .voice: return WhatsAppMedia(kind: .voice, title: "Voice message" + (m.durationS.map { " · " + duration($0) } ?? ""), note: playOnPrimary)
        case .audio: return WhatsAppMedia(kind: .audio, title: "Audio" + (m.durationS.map { " · " + duration($0) } ?? ""), note: playOnPrimary)
        case .video: return WhatsAppMedia(kind: .video, title: "Video" + (m.durationS.map { " · " + duration($0) } ?? ""), note: playOnPrimary)
        case .photo: return WhatsAppMedia(kind: .photo, title: "Photo", note: openOnPrimary)
        case .document: return WhatsAppMedia(kind: .document, title: "Document", note: openOnPrimary)
        case .sticker: return WhatsAppMedia(kind: .sticker, title: "Sticker", note: "See it on your primary phone")
        case .location: return WhatsAppMedia(kind: .location, title: "Location", note: openOnPrimary)
        case .contact: return WhatsAppMedia(kind: .contact, title: "Contact card", note: openOnPrimary)
        case .poll: return WhatsAppMedia(kind: .poll, title: "Poll", note: openOnPrimary)
        case .other: return WhatsAppMedia(kind: .other, title: "Message Link can’t show", note: openOnPrimary)
        }
    }

    static func duration(_ s: Int) -> String { "\(max(0, s) / 60):" + String(format: "%02d", max(0, s) % 60) }

    /// One line of a message for a row (a single line, so line breaks become spaces).
    static func previewText(_ m: WhatsAppMessage) -> String {
        if m.revoked == true { return deleted }
        let mediaTitle = media(m).map { $0.kind == .voice || $0.kind == .audio || $0.kind == .video ? $0.title.components(separatedBy: " · ")[0] : $0.title }
        let text = m.text.map { $0.replacingOccurrences(of: "\n", with: " ") }
        switch (mediaTitle, text) {
        case (let t?, let c?) where !c.isEmpty: return "\(t) · \(c)"
        case (let t?, _): return t
        case (nil, let c?): return c
        default: return ""
        }
    }

    static func ticks(_ s: WhatsAppMessageStatus) -> WhatsAppTicks? {
        switch s {
        case .sent: .sent
        case .delivered: .delivered
        case .read: .read
        default: nil
        }
    }

    /// The rows of the WhatsApp lane, newest first. A send of this phone not yet answered is
    /// the chat's last line; someone typing replaces the preview.
    public static func rows(
        _ chats: [WhatsAppChat], pending: [WhatsAppPending], typing: [String: WhatsAppTypingEvent], names: ContactNames, calendar: SMSCalendar
    ) -> [WhatsAppChatRow] {
        let rows: [WhatsAppChatRow] = chats.map { (chat: WhatsAppChat) -> WhatsAppChatRow in
            row(chat, mine: pending.last { $0.chatId == chat.chatId }, typing: typing[chat.chatId], names: names, calendar: calendar)
        }
        return rows.sorted { (a: WhatsAppChatRow, b: WhatsAppChatRow) -> Bool in a.lastAt != b.lastAt ? a.lastAt > b.lastAt : a.chatId > b.chatId }
    }

    /// Sends by number to someone Link had no chat with, one row per number until Link
    /// answers them (`to:<number>`): New message for that number shows them, in doubt too.
    public static func newChatRows(_ pending: [WhatsAppPending], names: ContactNames, calendar: SMSCalendar) -> [WhatsAppChatRow] {
        var latest: [String: WhatsAppPending] = [:]
        for p in pending where p.chatId == nil {
            guard let to = p.to, WhatsAppRules.validE164(to) else { continue }
            if let held = latest[to], held.startedAt > p.startedAt { continue }
            latest[to] = p
        }
        return latest.map { to, p in
            let person = names.match(to)?.name
            var row = WhatsAppChatRow(
                chatId: newChatPrefix + to, title: person ?? ContactText.number(to), group: false, person: person,
                preview: p.preview, time: calendar.listTime(p.startedAt), lastAt: p.startedAt
            )
            switch p.state {
            case .sending, .checking: break
            case .unsure:
                row.preview = notSure
                row.warn = true
            case .notSent:
                row.preview = notSent
                row.warn = true
            }
            return row
        }
    }

    /// The number of a `to:<number>` row, else nil.
    public static func newChatNumber(_ rowChatId: String) -> String? {
        guard rowChatId.hasPrefix(newChatPrefix) else { return nil }
        let n = String(rowChatId.dropFirst(newChatPrefix.count))
        return WhatsAppRules.validE164(n) ? n : nil
    }

    static func row(_ chat: WhatsAppChat, mine: WhatsAppPending?, typing: WhatsAppTypingEvent?, names: ContactNames, calendar: SMSCalendar) -> WhatsAppChatRow {
            let last: WhatsAppMessage? = chat.lastMessage
            let epoch = Date(timeIntervalSince1970: 0)
            let activity: Date = Timestamp.parse(chat.lastActivityAt) ?? epoch
            let lastAt: Date = last.flatMap { Timestamp.parse($0.createdAt) } ?? activity
            let shownAt: Date = max(lastAt, mine?.startedAt ?? lastAt)
            let group = chat.kindValue == .group
            var person: String?
            if !group, let phone = chat.phone { person = names.match(phone)?.name }
            var row = WhatsAppChatRow(
                chatId: chat.chatId, title: title(chat, names: names), group: group, person: person,
                preview: "", time: calendar.listTime(shownAt), unread: chat.unread, muted: chat.muted == true, lastAt: shownAt
            )
            if let mine, mine.startedAt >= lastAt {
                switch mine.state {
                case .sending, .checking: row.preview = mine.preview
                case .unsure:
                    row.preview = notSure
                    row.warn = true
                case .notSent:
                    row.preview = notSent
                    row.warn = true
                }
            } else if let last {
                if last.directionValue == .outbound {
                    switch last.statusValue {
                    case .uncertain:
                        row.preview = notSure
                        row.warn = true
                    case .failed:
                        row.preview = notSent
                        row.warn = true
                    default:
                        row.ticks = ticks(last.statusValue)
                        row.preview = previewText(last)
                    }
                } else {
                    var who = ""
                    if group, let name = sender(last.sender, names: names) {
                        who = (name.split(separator: " ").first.map(String.init) ?? name) + ": "
                    }
                    row.preview = who + previewText(last)
                }
                if last.revoked != true, last.kindValue != .text { row.mediaKind = last.kindValue }
            }
            if let t = typing, t.stateValue == .typing || t.stateValue == .recording {
                row.typing = true
                if group {
                    let name: String? = nonEmpty(t.senderName)
                    row.preview = name.map(typingName) ?? "Someone is typing…"
                } else {
                    row.preview = Self.typing
                }
                row.warn = false
                row.ticks = nil
                row.mediaKind = nil
            }
            return row
    }

    // MARK: A chat

    /// A chat's bubbles and day headers, oldest first, then this phone's sends Link hasn't
    /// answered. `atStart`: Link has nothing older (its history starts here).
    public static func thread(
        _ chat: WhatsAppChat, messages: [WhatsAppMessage], pending: [WhatsAppPending], checking: Set<String>, notes: [String: String],
        atStart: Bool, historySince: String?, names: ContactNames, calendar: SMSCalendar
    ) -> [WhatsAppThreadItem] {
        var items: [WhatsAppThreadItem] = []
        if atStart {
            let since = Timestamp.parse(historySince).map { calendar.header($0) }
            items.append(.historyStart(since.map { Self.historySince($0.lowercasedFirstWord) } ?? olderOnPrimary))
        } else if !messages.isEmpty {
            items.append(.more)
        }
        let group = chat.kindValue == .group
        struct Line {
            var at: Date
            var bubble: WhatsAppBubble
            var key: String
            var sequence: Int64 = .max
        }
        var lines: [Line] = messages.map { m in
            let at = Timestamp.parse(m.createdAt) ?? Date(timeIntervalSince1970: 0)
            let out = m.directionValue == .outbound
            var b = WhatsAppBubble(
                id: m.messageId, outgoing: out, text: m.revoked == true ? nil : m.text, media: m.revoked == true || m.hasPhoto ? nil : media(m),
                photo: m.hasPhoto ? WhatsAppBubblePhoto(id: m.messageId) : nil,
                revoked: m.revoked == true, edited: m.editedAt != nil && m.revoked != true, truncated: m.truncated == true
            )
            if group && !out { b.sender = sender(m.sender, names: names) }
            let time = calendar.time(at)
            if out {
                let fold = m.originValue == .primary
                switch m.statusValue {
                case .queued, .sending: b.meta = .sending
                case .sent: b.meta = .sent(time: time, fromFold: fold)
                case .delivered: b.meta = .delivered(time: time, fromFold: fold)
                case .read: b.meta = .read(time: time, fromFold: fold)
                case .uncertain:
                    b.meta = checking.contains(m.messageId) ? .checking : .unsure
                    if !checking.contains(m.messageId) { b.actions = [.checkNow] }
                case .failed: b.meta = .notSent(failure(m.failureValue))
                case .received: b.meta = .plain(time)
                }
            } else {
                b.meta = .time(time)
            }
            b.note = notes[m.messageId]
            return Line(at: at, bubble: b, key: b.sender ?? "", sequence: m.createdSeq ?? 0)
        }
        for p in pending {
            lines.append(Line(at: p.startedAt, bubble: bubble(p), key: ""))
        }
        lines.sort { ($0.at, $0.sequence, $0.bubble.id) < ($1.at, $1.sequence, $1.bubble.id) }
        var lastDay: String?
        for (i, line) in lines.enumerated() {
            let day = calendar.header(line.at)
            if day != lastDay {
                items.append(.day(day))
                lastDay = day
            }
            var b = line.bubble
            let prev = i > 0 ? lines[i - 1] : nil
            let next = i + 1 < lines.count ? lines[i + 1] : nil
            let sameAsPrev = prev.map { $0.bubble.outgoing == b.outgoing && $0.key == line.key && calendar.header($0.at) == day } ?? false
            let sameAsNext = next.map { $0.bubble.outgoing == b.outgoing && $0.key == line.key && calendar.header($0.at) == day } ?? false
            b.first = !sameAsPrev
            if sameAsPrev { b.sender = nil }
            // The time goes under the last of a run; an outbound one in doubt always says so.
            if sameAsNext {
                switch b.meta {
                case .time, .sent, .delivered, .read, .plain: b.meta = nil
                default: break
                }
            }
            items.append(.bubble(b))
        }
        return items
    }
}

extension WhatsAppText {
    /// A send Link hasn't answered, as its bubble: in doubt it offers Check now, refused Send
    /// again and Discard.
    public static func bubble(_ p: WhatsAppPending) -> WhatsAppBubble {
        var b = WhatsAppBubble(
            id: p.id, outgoing: true, text: p.photo && p.text.isEmpty ? nil : p.text,
            photo: p.photo ? WhatsAppBubblePhoto(id: p.id, state: .notKept) : nil
        )
        switch p.state {
        case .sending: b.meta = .sending
        case .checking: b.meta = .checking
        case .unsure:
            b.meta = .unsure
            // Too old to ask Link about: only taken off this phone, never sent again.
            b.actions = p.expired ? [.discard] : [.checkNow]
        case .notSent(let why):
            b.meta = .notSent(why)
            // A photo whose picture isn't on the phone any more (after a restart) can only go:
            // the model takes Send again off it.
            b.actions = [.sendAgain, .discard]
        }
        b.note = p.note
        return b
    }
}

extension String {
    /// "Today" → "today", "Tue 8 Dec" stays.
    fileprivate var lowercasedFirstWord: String {
        self == "Today" || self == "Yesterday" ? lowercased() : self
    }
}
