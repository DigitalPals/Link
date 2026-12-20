import LinkKit
import Observation

/// What's typed on the home's screens (memory only): each search, the drafts and New
/// message's fields. An observable box apart from the root view's state, so a keystroke
/// updates only the screen that shows what was typed, not the root and every list.
@MainActor @Observable
final class Typing {
    /// Unsent text per conversation.
    var drafts: [String: String] = [:]
    var newTo = ""
    var newDraft = ""
    var newToError: String?
    var contactsQuery = ""
    var recentsQuery = ""
    var messagesQuery = ""
    var addQuery = ""
    /// Messages' lane while WhatsApp shows (design B): WhatsApp first.
    var messagesLane: MessagesLane = .whatsapp
    /// New message by WhatsApp: "To" and the text (drafts stay apart from texts').
    var newWhatsAppTo = ""
    var newWhatsAppDraft = ""
    /// New message by WhatsApp: what was typed for another number, by its E.164, until that
    /// number is "To" again. A draft never follows "To" to someone else.
    var newWhatsAppDrafts: [String: String] = [:]
    var newWhatsAppProblem: String?
    /// Why a chat's last Send didn't send, until the text changes.
    var whatsappProblems: [String: String] = [:]
    /// Texts' conversations a WhatsApp draft just moved to: they say it goes only on Send.
    var movedToTexts: Set<String> = []
}

/// New message's two sides (design B): each keeps its own person and text, and a text never
/// moves to someone it wasn't written for.
extension Typing {
    /// New message › WhatsApp gets another person (a contact picked, a number's row in the
    /// lane, "To" carried from the Text side): the text typed for the number before stays with
    /// that number, and this one's comes back. A text typed before any number was chosen goes
    /// with the first one.
    func retargetNewWhatsApp(_ value: String) {
        let old = WhatsAppRules.normalizeNumber(newWhatsAppTo)
        let new = WhatsAppRules.normalizeNumber(value)
        if old != new {
            if let old {
                if !newWhatsAppDraft.isEmpty { newWhatsAppDrafts[old] = newWhatsAppDraft }
                newWhatsAppDraft = new.flatMap { newWhatsAppDrafts.removeValue(forKey: $0) } ?? ""
            } else if newWhatsAppDraft.isEmpty, let new {
                newWhatsAppDraft = newWhatsAppDrafts.removeValue(forKey: new) ?? ""
            }
        }
        newWhatsAppTo = value
        newWhatsAppProblem = nil
    }

    /// Text › WhatsApp: "To" goes along only to an empty WhatsApp side.
    func carryToWhatsApp() {
        if newWhatsAppTo.isEmpty, newWhatsAppDraft.isEmpty { retargetNewWhatsApp(newTo) }
    }

    /// WhatsApp › Text: "To" goes along only to an empty Text side.
    func carryToTexts() {
        if newTo.isEmpty, newDraft.isEmpty { newTo = newWhatsAppTo }
    }

    /// Not on WhatsApp › Text instead: the text moves to the texts with that same number (after
    /// what is typed there), never to Text's New message and its own person. The conversation
    /// to open, or nil when SMS refuses the number (the reason shows; the text stays).
    func moveNewWhatsAppToTexts() -> String? {
        guard let number = WhatsAppRules.normalizeNumber(newWhatsAppTo) else { return nil }
        let peer: String
        switch SMSRules.recipient(number) {
        case .allowed(let e164): peer = e164
        case .refused(let why):
            newWhatsAppProblem = SMSRules.recipientMessage(why)
            return nil
        }
        let moving = newWhatsAppDraft
        drafts[peer] = WhatsAppText.appendDraft(drafts[peer] ?? "", moving)
        if !moving.isEmpty { movedToTexts.insert(peer) }
        newWhatsAppDraft = ""
        newWhatsAppDrafts[number] = nil
        newWhatsAppTo = ""
        newWhatsAppProblem = nil
        messagesLane = .texts
        return peer
    }

    /// Link answered a send by number: New message follows it to its chat only while "To"
    /// still shows that number. Then "To" and that number's kept text go.
    func followStartedChat(_ started: WhatsAppStartedChat) -> Bool {
        // A follow-up draft typed while the first message was in flight
        // must stay with this recipient, including when a lookup finishes late.
        guard newWhatsAppDraft.isEmpty, WhatsAppRules.normalizeNumber(newWhatsAppTo) == started.to else { return false }
        newWhatsAppTo = ""
        newWhatsAppDrafts[started.to] = nil
        return true
    }

    /// WhatsApp's session ended: New message by WhatsApp, its texts per number, its problems
    /// and the search go.
    func forgetWhatsApp() {
        newWhatsAppTo = ""
        newWhatsAppDraft = ""
        newWhatsAppDrafts = [:]
        newWhatsAppProblem = nil
        whatsappProblems = [:]
        messagesQuery = ""
    }
}
