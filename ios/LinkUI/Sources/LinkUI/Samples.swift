#if DEBUG
import LinkKit
import SwiftUI
import UIKit

/// Made-up but realistic states for Xcode previews and the screenshot tests: fictional
/// numbers, fixed dates, and no real person's data.
public enum Samples {
    public static let timeZone = TimeZone(identifier: "Europe/Amsterdam")!
    /// Thursday 10 December 2026, 21:30 in Amsterdam.
    public static let now = Timestamp.parse("2026-12-10T20:30:00Z")!
    public static let selfDeviceId = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
    public static let otherPhone = HandledBy(deviceId: "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f", name: "Galaxy Z Fold8")
    static let thisPhone = HandledBy(deviceId: selfDeviceId, name: "iPhone Duo")

    public static let history: [HistoryEntry] = [
        entry("a1", "inbound", "missed", reason: "caller_cancelled", number: "+31201234567", start: "2026-12-10T20:11:40Z", end: "2026-12-10T20:12:05Z"),
        // Two missed calls in a row from one number: one row, "Anna de Vries (2)".
        entry("b1", "inbound", "missed", reason: "caller_cancelled", number: "+31623456789", start: "2026-12-10T20:04:00Z", end: "2026-12-10T20:04:24Z"),
        entry("b2", "inbound", "missed", reason: "timeout", number: "+31623456789", start: "2026-12-10T20:02:00Z", end: "2026-12-10T20:02:30Z"),
        // Transcripts: Sanne's call has one, Daan's is being transcribed, and one failed (a7).
        entry("a2", "inbound", "answered", device: "answered", by: thisPhone, number: "+31612345678", start: "2026-12-10T18:47:02Z", answered: "2026-12-10T18:47:09Z", end: "2026-12-10T18:59:31Z", transcript: "ready"),
        entry("a3", "outbound", "completed", by: otherPhone, number: "+31301234567", start: "2026-12-10T16:05:00Z", answered: "2026-12-10T16:05:12Z", end: "2026-12-10T16:08:20Z", transcript: "pending"),
        entry("a4", "inbound", "missed", reason: "timeout", presentation: "restricted", start: "2026-12-09T17:20:00Z", end: "2026-12-09T17:20:45Z"),
        entry("a8", "outbound", "completed", by: thisPhone, number: "1233", start: "2026-12-09T12:30:00Z", answered: "2026-12-09T12:30:02Z", end: "2026-12-09T12:31:10Z"),
        entry("a5", "outbound", "not_connected", reason: "remote_busy", by: thisPhone, number: "+31651234567", start: "2026-12-09T08:15:00Z", end: "2026-12-09T08:15:09Z"),
        entry("a6", "inbound", "missed", reason: "declined", device: "declined", number: "+31101234567", start: "2026-12-07T13:02:00Z", end: "2026-12-07T13:02:06Z"),
        entry("a7", "inbound", "answered", by: otherPhone, number: "+31701234567", start: "2026-12-07T10:30:00Z", answered: "2026-12-07T10:30:08Z", end: "2026-12-07T10:41:30Z", transcript: "failed"),
    ]

    /// Missed calls after this are unseen: the first one is.
    public static let seenUpTo = Timestamp.parse("2026-12-10T19:00:00Z")!

    public static var calendar: RecentsCalendar { RecentsCalendar(timeZone: timeZone, today: now) }

    /// A made-up address book: invented names for the sample numbers (no real person).
    public static let addressBook: [ContactCard] = [
        card("sample-1", "Sanne Visser", "Sanne", ("06 12 34 56 78", "Mobile"), ("020 555 0123", "Work")),
        card("sample-2", "Daan Jansen", "Daan", ("+31 30 123 4567", "Work")),
        card("sample-3", "Anna de Vries", "Anna", ("06 2345 6789", "Mobile"), ("020 555 0188", "Work")),
        card("sample-4", "Anouk Meijer", "Anouk", ("06 4455 6677", "Mobile")),
        card("sample-5", "Arjen Bos", "Arjen", ("06 5511 2233", "Mobile")),
        card("sample-6", "Bakkerij Anker", nil, ("020 765 4321", "Work")),
        card("sample-7", "Bram Jansen", "Bram", ("+31 (0)6 1288 4410", "Mobile")),
        card("sample-8", "Eva Mulder", "Eva", ("06 5566 7788", "Mobile"), ("030 234 5678", "Work")),
        card("sample-9", "Huisarts De Linde", nil, ("010 123 4567", "Work")),
        card("sample-10", "Mam", "Mam", ("06 2345 9876", "Mobile")),
        card("sample-11", "Tom Becker", "Tom", ("+49 151 2345 6789", "Mobile")),
        card("sample-12", "Zoë Smit", "Zoë", ("06 3456 7890", "Mobile")),
    ]

    public static let contacts = ContactNames(addressBook)

    /// The favourites as the server keeps them: Anna, Mam, Bram, Sanne and the GP.
    public static let favourites = ["+31623456789", "+31623459876", "+31612884410", "+31612345678", "+31101234567"]

    static func card(_ id: String, _ name: String, _ given: String?, _ phones: (String, String)...) -> ContactCard {
        ContactCard(id: id, name: name, givenName: given, phones: phones.map { ContactPhone($0.0, label: $0.1) })
    }

    /// A call quiet hours sent to voicemail a few minutes ago (Eva Mulder's mobile).
    public static let quietHoursCall = entry(
        "q1", "inbound", "missed", reason: "quiet_hours", number: "+31655667788", start: "2026-12-10T20:25:00Z", end: "2026-12-10T20:25:00Z"
    )

    /// Calls the assistant answered (contract 4.16), newest first: Eva's urgent message a few
    /// minutes ago, Bram put through and taken on this phone, an unknown number that left no
    /// message, and once the assistant stopped working. Made-up names, numbers and words.
    public static let assistantHistory: [HistoryEntry] = [
        entry(
            "r1", "inbound", "assistant", reason: "assistant", number: "+31655667788", start: "2026-12-10T20:21:00Z", end: "2026-12-10T20:22:10Z",
            transcript: "ready",
            assistant: HistoryAssistant(
                answeredAt: "2026-12-10T20:21:15Z", outcome: "message",
                message: AssistantMessage(
                    callerName: "Eva Mulder", reason: "Wil de afspraak van morgen om 10:30 verzetten naar later in de week.",
                    callbackNumber: "+31655667788", urgent: true
                )
            )
        ),
        entry(
            "r2", "inbound", "answered", device: "answered", by: thisPhone, number: "+31612884410", start: "2026-12-10T19:40:00Z",
            answered: "2026-12-10T19:40:52Z", end: "2026-12-10T19:46:03Z",
            assistant: HistoryAssistant(answeredAt: "2026-12-10T19:40:15Z", outcome: "put_through")
        ),
        entry(
            "r3", "inbound", "assistant", reason: "assistant", number: "+31851234567", start: "2026-12-10T19:12:00Z", end: "2026-12-10T19:12:40Z",
            assistant: HistoryAssistant(answeredAt: "2026-12-10T19:12:15Z", outcome: "no_message")
        ),
        entry(
            "r4", "inbound", "assistant", reason: "assistant_failed", number: "+31201234567", start: "2026-12-10T19:01:00Z", end: "2026-12-10T19:01:30Z",
            assistant: HistoryAssistant(answeredAt: "2026-12-10T19:01:15Z", outcome: "failed")
        ),
    ]

    /// A withheld number's call the assistant couldn't answer (`assistant_failed` before it
    /// answered): missed after 14 seconds, with no assistant part, as the contract's
    /// `history_response_assistant_unanswered.json` has it, earlier this evening.
    public static let assistantUnansweredCall = entry(
        "u1", "inbound", "missed", reason: "assistant_failed", device: "cleared", presentation: "restricted",
        start: "2026-12-10T20:14:05Z", end: "2026-12-10T20:14:19Z"
    )

    /// Calls Google Phone on the Pixel labelled suspected spam (contract 4.19), newest first: one
    /// Link sent to the assistant (no message), then two missed calls in a row from one number,
    /// only the newer labelled, folded into one row that shows the label. Made-up numbers.
    public static let spamHistory: [HistoryEntry] = [
        entry(
            "s1", "inbound", "assistant", reason: "assistant", device: "assistant", number: spamNumber, start: "2026-12-10T20:27:00Z",
            end: "2026-12-10T20:27:41Z", transcript: "ready", assistant: HistoryAssistant(answeredAt: "2026-12-10T20:27:04Z", outcome: "no_message"),
            suspectedSpam: true
        ),
        entry(
            "s2", "inbound", "missed", reason: "caller_cancelled", number: "+31207654321", start: "2026-12-10T20:24:00Z", end: "2026-12-10T20:24:18Z",
            suspectedSpam: true
        ),
        entry("s3", "inbound", "missed", reason: "caller_cancelled", number: "+31207654321", start: "2026-12-10T20:23:00Z", end: "2026-12-10T20:23:09Z"),
    ]

    /// The suspected spam caller the assistant talks with now: not a contact.
    public static let spamNumber = "+31858765432"

    /// `quietHours`: the newest call is one quiet hours sent to voicemail. `assistant`: the
    /// assistant's calls come first. `assistantCall`: the assistant has a call now. `spam`: the
    /// calls labelled suspected spam come first, and the assistant's call now is one; without
    /// `spamLabels` the same calls as an app from before the label shows them. `unanswered`: a
    /// call the assistant couldn't answer, in its place by time.
    public static func recents(
        missedOnly: Bool = false, expandedId: String? = nil, selectedId: String? = nil, offline: Bool = false, names: ContactNames = .none,
        fold: Bool = true, line: LineStatus = .ready, query: String = "", quietHours: Bool = false, assistant: Bool = false,
        assistantCall: String? = nil, spam: Bool = false, spamLabels: Bool = true, unanswered: Bool = false,
        conversations: ConversationResultsUiState? = nil
    ) -> RecentsUiState {
        var history = quietHours ? [quietHoursCall] + history : history
        if assistant { history = assistantHistory + history }
        if unanswered { history = (history + [assistantUnansweredCall]).sorted { $0.startedAt > $1.startedAt } }
        if spam {
            history = spamHistory.map { e in
                var e = e
                e.suspectedSpam = e.suspectedSpam && spamLabels
                return e
            } + history
        }
        let sections = RecentsRules.sections(
            history, selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, calendar: calendar, missedOnly: missedOnly, names: names, fold: fold
        )
        return RecentsUiState(
            sections: RecentsRules.search(sections, query),
            missedOnly: missedOnly,
            unseenMissed: RecentsRules.unseenCount(history, seenUpTo: seenUpTo),
            offline: offline,
            expandedId: expandedId,
            selectedId: selectedId,
            line: line,
            query: query,
            favouriteKeys: Set(favourites.compactMap(ContactNumber.key)),
            assistantCall: assistantCall,
            assistantCallSpam: spam && spamLabels && assistantCall != nil,
            conversations: conversations
        )
    }

    /// Recents' Conversations for "afspraak": Eva's message about her appointment and Sanne's
    /// call about Sunday, with another page waiting. `searching`: the first page is on its way;
    /// `error`: it failed; `none`: Link found nothing.
    public static func conversationResults(
        query: String = "afspraak", searching: Bool = false, error: String? = nil, none: Bool = false, tooLong: Bool = false
    ) -> ConversationResultsUiState {
        let found = none || searching || error != nil || tooLong ? [] : Array(assistantHistory.prefix(1)) + history.filter { $0.callId == "a2" }
        return ConversationResultsUiState(
            query: query,
            rows: found.map { RecentsRules.row($0, selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, calendar: calendar, names: contacts) },
            searching: searching, canLoadMore: !found.isEmpty, error: error, tooLong: tooLong, answered: !searching && error == nil
        )
    }

    /// The assistant answering a suspected spam call now: "The assistant is answering · 085 876 5432".
    public static var spamAssistantCall: String {
        AssistantCallUi(callId: "s9", number: spamNumber, suspectedSpam: true).text
    }

    /// The assistant answering a call from Anna now: "The assistant is answering · Anna de Vries".
    public static var assistantCall: String {
        AssistantCallUi(callId: "r9", number: "+31623456789", contact: contacts.match("+31623456789")).text
    }

    // MARK: Contacts and favourites

    public static func contactsState(
        access: ContactsAccess = .all, loading: Bool = false, favourites: [String] = Samples.favourites, line: LineStatus = .ready,
        query: String = "", selectedId: String? = nil, editable: Bool = true, offline: Bool = false, people: ContactNames = Samples.contacts
    ) -> ContactsUiState {
        let canRead = access == .all || access == .limited
        let names = canRead ? people : .none
        return ContactsUiState(
            access: access,
            loading: loading,
            people: canRead && !loading ? names.people : [],
            favourites: FavouritesRules.tiles(favourites, names: names),
            favouritesEditable: editable,
            favouritesOffline: offline,
            line: line,
            query: query,
            results: query.isEmpty ? [] : ContactSearch.search(query, favourites: favourites, names: names, recent: recentNumbers),
            selectedId: selectedId
        )
    }

    public static var recentNumbers: [RecentNumber] { ContactSearch.recentNumbers(history: history, messages: sms) }

    public static func editFavourites(editable: Bool = true) -> EditFavouritesUiState {
        var list = favourites
        // One the other phone added, of a number this phone has no contact for.
        list.append("+31698765432")
        return EditFavouritesUiState(tiles: FavouritesRules.tiles(list, names: contacts), editable: editable)
    }

    public static var addFavourite: AddFavouriteUiState {
        let suggested = FavouritesRules.suggested(history: history, messages: sms, favourites: favourites, now: now)
            .map { AddFavouriteRow.suggestion($0, names: contacts) }
        let keys = Set(favourites.compactMap(ContactNumber.key))
        let rows = contacts.people.flatMap { person in
            person.phones.map { ContactResult(kind: .contact, number: $0.number, name: person.name, label: $0.label, contactId: person.id) }
        }
        .filter { FavouritesRules.canStar($0.dialable) }
        .map { AddFavouriteRow.contact($0, favourite: ContactNumber.key($0.dialable).map(keys.contains) ?? false) }
        return AddFavouriteUiState(suggested: suggested, contacts: rows)
    }

    /// A person page: Sanne (a contact with two numbers, one a favourite, calls and texts),
    /// a number that isn't a contact, or Tom (a German number Link can't call).
    public static func person(_ ref: PersonRef) -> PersonUiState {
        let info = PersonRules.info(
            ref, names: contacts, favourites: favourites, history: history, messages: sms, selfDeviceId: selfDeviceId, calendar: calendar
        ) ?? PersonInfo(ref: ref, numbers: [])
        return PersonUiState(info: info)
    }

    public static let sanne = PersonRef.contact("sample-1")
    public static let stranger = PersonRef.number("+31651234567")
    public static let tom = PersonRef.contact("sample-11")

    /// The keypad while "06 12" is typed: two favourites have it.
    public static var keypadSuggesting: KeypadState {
        keypad(input: "0612")
    }

    public static func keypad(input: String, status: LineStatus = .ready) -> KeypadState {
        let suggestions = input.filter(\.isNumber).count >= 2
            ? Array(ContactSearch.search(input, favourites: favourites, names: contacts, recent: recentNumbers, byName: false, perNumber: true).prefix(3))
            : []
        return KeypadState(
            input: input, status: status, contact: contacts.match(input), suggestions: suggestions,
            favourite: favourites.contains { ContactNumber.key($0) == ContactNumber.key(input) }
        )
    }

    public static let settings = SettingsUiState(
        deviceName: "iPhone Duo",
        deviceId: selfDeviceId,
        enrolledOn: "10 Dec 2026",
        serverHost: "10.42.0.40",
        reachable: true,
        pushRegistered: true,
        alertsRegistered: true,
        contacts: .limited,
        sipLine: SettingsText.sipLine(checkedAt: Timestamp.parse("2026-12-10T20:02:00Z"), ok: true, now: now, timeZone: timeZone),
        sipOk: true,
        quietHours: SettingsRules.summary(quietHoursSettings.quietHours),
        batteryCare: BatteryCareUiState(care: quietHoursSettings.batteryCare ?? BatteryCareRules.defaultCare),
        transcripts: TranscriptsUiState(
            transcripts: quietHoursSettings.transcripts ?? TranscriptRules.defaultTranscripts, vocabulary: VocabularyRules.summary(vocabulary.terms.count)
        ),
        receptionist: ReceptionistUiState(receptionist: quietHoursSettings.receptionist ?? ReceptionistRules.defaultReceptionist),
        phones: PhonesRowState(),
        linkAI: LinkAIRowState(summary: AIRules.rowSummary(status: aiStatus, settings: aiSettings)),
        version: "0.1.0 (1)"
    )

    // MARK: Link AI

    /// The `ai` group: favourites ring through quiet hours, known numbers (Daan and a made-up
    /// number, Anna who is also a favourite) ring without the assistant, everyone else as
    /// usual; transcripts kept 30 days, a $10 budget at $0.04 a minute.
    public static let aiSettings = AISettings(
        favouritesBreakQuiet: true, knownNumbers: ["+31301234567", "+31687654321", "+31623456789"], favouritesRule: "normal", knownRule: "ring",
        unknownRule: "normal", retentionDays: 30, budgetCents: 1000, rateCentsPerMinute: 4
    )

    /// December's use: 42 minutes, about $1.68, all well.
    public static let aiStatus = AIStatus(month: "2026-12", seconds: 2520, estimatedCents: 168, issues: [])

    /// Settings › Link AI. `issues`: what the status says needs a look; `estimatedCents`: this
    /// month's estimate.
    public static func linkAI(
        settings: AISettings? = aiSettings, issues: [String] = [], estimatedCents: Int = 168, statusNotFound: Bool = false,
        statusFailed: Bool = false, error: String? = nil
    ) -> LinkAIUiState {
        var status = aiStatus
        status.issues = issues
        status.estimatedCents = estimatedCents
        return LinkAIUiState(
            settings: settings, status: statusNotFound || statusFailed ? nil : status, statusNotFound: statusNotFound,
            statusFailed: statusFailed, error: error, favourites: Set(favourites),
            names: Dictionary(uniqueKeysWithValues: (settings?.knownNumbers ?? []).compactMap { n in contacts.match(n).map { (n, $0.name) } }),
            spamToAssistant: true
        )
    }

    /// Settings › Server address, typing a Tailscale address; the home address used before
    /// is offered. Made-up addresses.
    public static let addressEdit = AddressChangeState(input: "100.101.102.103", previous: "10.42.0.66")

    public static let addressConfirm = AddressChangeState(
        step: .confirm, input: "100.101.102.103", candidate: "https://100.101.102.103:8443/", display: "100.101.102.103",
        kind: .tailscale, pinPrefix: "q3Vx Tz8L Ka2M", previous: "10.42.0.66"
    )

    public static let keypad = KeypadState(input: "0201234567", status: .ready)

    /// The keypad while Link has transcripts: the next call's Transcribe switch, on.
    public static let keypadTranscribe = KeypadState(input: "0201234567", status: .ready, transcribe: true)

    public static let enterCode = EnterCodeState(address: "192.168.30.5", code: "7KQ4-MZ2X-9TPH", pinPrefix: "q3Vx Tz8L Ka2M")

    public static let permissions = PermissionsUiState(
        permissions: LinkPermissions(microphone: .granted, notifications: .undetermined, contacts: .undetermined),
        enrolledAs: "iPhone Duo",
        pushReady: true,
        sipChecked: true
    )

    public static let ringing = CallUi(
        callId: "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", direction: .inbound, phase: .ringing,
        number: "+31612345678", numberLoaded: true
    )

    /// A call the assistant put through: Eva's number, what she told the assistant.
    public static let ringingScreened = CallUi(
        callId: "7a8b9c0d-1e2f-4a3b-8c4d-5e6f7a8b9c0d", direction: .inbound, phase: .ringing,
        number: "+31655667788", numberLoaded: true, screened: true, screenedName: "Eva Mulder",
        screenedReason: "Wil de afspraak van morgen om 10:30 verzetten naar later in de week."
    )

    /// The ringing stopped because the assistant answered.
    public static let assistantAnswered = CallUi(
        callId: "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", direction: .inbound, phase: .ended,
        number: "+31612345678", numberLoaded: true, end: CallRules.assistantAnswered
    )

    /// The ringing stopped because this phone's Decline sent the call to the assistant.
    public static let sentToAssistant = CallUi(
        callId: "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", direction: .inbound, phase: .ended,
        number: "+31612345678", numberLoaded: true, end: CallEnd(ReceptionistRules.sent, ReceptionistRules.answeredLine)
    )

    /// A withheld number's ring the assistant couldn't answer: a missed call, as the contract's
    /// `call_inbound_assistant_unanswered.json` ends it.
    public static let assistantUnanswered = CallUi(
        callId: "4f8e71bc-91c3-46d0-81d4-c7d82b0c9541", direction: .inbound, phase: .ended, withheld: true, numberLoaded: true,
        end: CallRules.missed(.assistantFailed)
    )

    /// Anna's call, picked up from the assistant: joining, Transcribe off.
    public static let pickingUp = CallUi(
        callId: "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f", direction: .inbound, phase: .answering,
        number: "+31623456789", contact: contacts.match("+31623456789"), numberLoaded: true, pickup: true, transcribe: false
    )

    /// A call placed with Transcribe turned off on the keypad that Link didn't take in time: the
    /// switch shows what Link has, and says so.
    public static let callingTranscribeNotOff = CallUi(
        callId: "9b8a7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d", direction: .outbound, phase: .calling,
        number: "+31201234567", numberLoaded: true, transcribe: true,
        transcribeError: TranscribeRules.couldntChange(to: false)
    )

    /// A pick-up whose join didn't come up: the caller stays with the assistant.
    public static let pickupBack = CallUi(
        callId: "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f", direction: .inbound, phase: .ended,
        number: "+31623456789", contact: contacts.match("+31623456789"), numberLoaded: true,
        end: CallEnd(ReceptionistRules.couldntPickUp, ReceptionistRules.carriesOn), pickup: true
    )

    // MARK: The call the assistant has

    /// What Anna and the assistant said so far (made up); the last turn is still being said.
    public static let liveSegments: [LiveSegment] = [
        LiveSegment(index: 0, speaker: "assistant", startMs: 700, text: "Goedenavond, u spreekt met de assistent. Waarmee kan ik u helpen?", final: true),
        LiveSegment(index: 1, speaker: "remote", startMs: 5600, text: "Hallo, met Anna. Ik bel over zaterdag.", final: true),
        LiveSegment(index: 2, speaker: "remote", startMs: 8100, text: "Kan hij de taart ophalen bij de bakker?", final: true),
        LiveSegment(index: 3, speaker: "assistant", startMs: 11200, text: "Dat geef ik door. Hoe laat kan de taart worden opgehaald?", final: true),
        LiveSegment(index: 4, speaker: "remote", startMs: 15800, text: "Vanaf twee uur, en de bakker is tot", final: false),
    ]

    /// The view of Anna's call with the assistant: `turns` of what is said so far.
    public static func liveCall(
        _ phase: LiveCallPhase = .assistant, turns: Int = 5, transcriptMissing: Bool = false, canPickUp: Bool? = nil, pickupError: String? = nil,
        pickUpOffered: Bool = true
    ) -> AssistantCallUiState {
        let anna = AssistantCallUi(callId: "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f", number: "+31623456789", contact: contacts.match("+31623456789"))
        return AssistantCallUiState(
            who: anna.who,
            numberLine: [PhoneFormat.display("+31623456789"), anna.contact?.label].compactMap { $0 }.joined(separator: " · "),
            phase: phase,
            turns: LiveTranscriptRules.turns(Array(liveSegments.prefix(turns)), remoteName: anna.who),
            transcriptMissing: transcriptMissing,
            canPickUp: canPickUp ?? (phase == .assistant && pickUpOffered),
            pickupError: pickupError,
            pickUpOffered: pickUpOffered
        )
    }

    /// What a suspected spam caller and the assistant say (made up): a sales call.
    public static let spamSegments: [LiveSegment] = [
        LiveSegment(index: 0, speaker: "assistant", startMs: 700, text: "Goedenavond, u spreekt met de assistent. Waarmee kan ik u helpen?", final: true),
        LiveSegment(index: 1, speaker: "remote", startMs: 5200, text: "Goedenavond! U komt in aanmerking voor een gratis scan van uw energierekening.", final: true),
        LiveSegment(index: 2, speaker: "assistant", startMs: 10400, text: "Van welk bedrijf belt u, en waar gaat het precies over?", final: true),
        LiveSegment(index: 3, speaker: "remote", startMs: 14900, text: "Wij werken samen met diverse leveranciers en het duurt maar", final: false),
    ]

    /// The view of a suspected spam call with the assistant (contract 4.19): Link sent it there.
    public static func spamLiveCall() -> AssistantCallUiState {
        let caller = AssistantCallUi(callId: "9e0f1a2b-3c4d-4e5f-8a6b-7c8d9e0f1a2b", number: spamNumber, suspectedSpam: true)
        return AssistantCallUiState(
            who: caller.who, phase: .assistant, turns: LiveTranscriptRules.turns(spamSegments, remoteName: caller.who), canPickUp: true,
            suspectedSpam: caller.suspectedSpam
        )
    }

    /// Ringing with the label: Google Phone on the Pixel flagged it, Link still rings (the
    /// setting is off, or the assistant isn't available).
    public static let ringingSpam = CallUi(
        callId: "9e0f1a2b-3c4d-4e5f-8a6b-7c8d9e0f1a2b", direction: .inbound, phase: .ringing,
        number: spamNumber, numberLoaded: true, suspectedSpam: true
    )

    /// The ring Link took to the assistant itself: it ends as when another phone sent it.
    public static let spamAssistantAnswered = CallUi(
        callId: "9e0f1a2b-3c4d-4e5f-8a6b-7c8d9e0f1a2b", direction: .inbound, phase: .ended,
        number: spamNumber, numberLoaded: true, end: CallRules.assistantAnswered, suspectedSpam: true
    )

    /// Settings with the Assistant section: suspected spam to the assistant `on` (contract
    /// 4.19), or nil as from a Link that doesn't send it (no switch).
    public static func spamSettings(_ on: Bool? = true) -> SettingsUiState {
        var s = settings
        var r = quietHoursSettings.receptionist ?? ReceptionistRules.defaultReceptionist
        r.spamToAssistant = on
        s.receptionist = ReceptionistUiState(receptionist: r)
        return s
    }

    /// Ringing from a contact: the name, with the number under it.
    public static let ringingContact = CallUi(
        callId: "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", direction: .inbound, phase: .ringing,
        number: "+31612345678", contact: contacts.match("+31612345678"), numberLoaded: true
    )

    /// A call with only the phone's earpiece and speaker, the speaker on: the one-tap
    /// Speaker button.
    public static let connectedSpeaker = CallUi(
        callId: "6b7c8d9e-0f1a-4b2c-8d3e-4f5a6b7c8d9e", direction: .outbound, phase: .connected,
        number: "+31612345678", contact: contacts.match("+31612345678"), numberLoaded: true, connectedAt: now.addingTimeInterval(-75),
        route: AudioRoute(id: "speaker", type: .speaker, name: "Speaker"),
        routes: [
            AudioRoute(id: "earpiece", type: .earpiece, name: "iPhone"),
            AudioRoute(id: "speaker", type: .speaker, name: "Speaker"),
        ],
        codec: CallRules.codecLabel("opus")
    )

    /// Made-up contact photos (drawn shapes, no real person) for Sanne and Bram; everyone
    /// else keeps the initials.
    @MainActor public static func photos() -> ContactPhotos {
        ContactPhotos { id in samplePhoto(id) }
    }

    static func samplePhoto(_ id: String) -> Data? {
        let tints: [String: (UIColor, UIColor)] = [
            "sample-1": (.systemTeal, .systemIndigo),
            "sample-7": (.systemOrange, .systemPink),
        ]
        guard let tint = tints[id] else { return nil }
        let (from, to) = tint
        let image = UIGraphicsImageRenderer(size: CGSize(width: 240, height: 240)).image { context in
            let cg = context.cgContext
            if let gradient = CGGradient(colorsSpace: nil, colors: [from.cgColor, to.cgColor] as CFArray, locations: [0, 1]) {
                cg.drawLinearGradient(gradient, start: .zero, end: CGPoint(x: 240, y: 240), options: [])
            }
            UIColor.white.withAlphaComponent(0.85).setFill()
            cg.fillEllipse(in: CGRect(x: 82, y: 46, width: 76, height: 76))
            cg.fillEllipse(in: CGRect(x: 36, y: 138, width: 168, height: 168))
        }
        return image.jpegData(compressionQuality: 0.8)
    }

    public static let connected = CallUi(
        callId: "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d", direction: .outbound, phase: .connected,
        number: "+31201234567", numberLoaded: true, connectedAt: now.addingTimeInterval(-192),
        route: AudioRoute(id: "earpiece", type: .earpiece, name: "iPhone"),
        routes: [
            AudioRoute(id: "earpiece", type: .earpiece, name: "iPhone"),
            AudioRoute(id: "speaker", type: .speaker, name: "Speaker"),
            AudioRoute(id: "bt", type: .bluetooth, name: "AirPods Pro"),
        ],
        codec: CallRules.codecLabel("g722")
    )

    /// `connected` two seconds in, Link still waiting for the Pixel's audio: "Connecting…", the
    /// call's buttons on.
    public static let connectedAudioPending: CallUi = {
        var c = connected
        c.connectedAt = now.addingTimeInterval(-2)
        c.audioPending = true
        return c
    }()

    // MARK: Status

    /// Link's clock for the Status samples: 05:33:20 on 18 May 2033 in Amsterdam, as in the
    /// contract's fixtures.
    public static let statusNow = Timestamp.parse("2033-05-18T03:33:20Z")!

    /// `status_response.json`: the Pixel on 4G with three bars, both phones ready.
    public static let status = statusSample(#"""
        {
          "server": {
            "version": "0.1.0",
            "started_at": "2033-05-17T19:00:00Z",
            "ari_connected": true,
            "storage_writable": true,
            "active_calls": 0
          },
          "line": {
            "route": "gateway",
            "registration": "registered",
            "sms": "ready",
            "issues": []
          },
          "gateway": {
            "state": "paired",
            "online": true,
            "calls": "ready",
            "sms": "ready",
            "last_seen_at": "2033-05-18T03:33:16Z",
            "app_version": "0.13.4",
            "radio": {
              "service": "in",
              "level": 3,
              "rat": "lte",
              "rsrp": -98,
              "rsrq": -11,
              "sinr": 9,
              "roaming": false,
              "age_s": 4
            },
            "radio_history": [
              {
                "at": "2033-05-18T03:10:00Z",
                "low": 3,
                "high": 4,
                "rat": "lte",
                "no_service": false
              },
              {
                "at": "2033-05-18T03:15:00Z",
                "low": 2,
                "high": 3,
                "rat": "nr_nsa",
                "no_service": false
              },
              {
                "at": "2033-05-18T03:20:00Z",
                "low": 0,
                "high": 2,
                "rat": "lte",
                "no_service": true
              },
              {
                "at": "2033-05-18T03:30:00Z",
                "low": 3,
                "high": 3,
                "rat": "lte",
                "no_service": false
              }
            ],
            "battery": {
              "percent": 78,
              "charge": "charging",
              "deci_c": 304,
              "health": "good",
              "cycles": 312,
              "care": "on",
              "care_limit_percent": 80
            }
          },
          "phones": [
            {
              "name": "Pixel 9",
              "platform": "android",
              "app_version": "0.13.0 (13)",
              "push_ready": true,
              "this_device": true,
              "last_seen_at": "2033-05-18T03:33:10Z"
            },
            {
              "name": "iPhone Duo",
              "platform": "ios",
              "app_version": "0.1.0 (1)",
              "push_ready": true,
              "this_device": false,
              "last_seen_at": "2033-05-18T02:58:41Z"
            }
          ]
        }
        """#)

    /// `status_response_no_service.json`: the Pixel has no mobile service; the line is down.
    public static let statusNoService = statusSample(#"""
        {
          "server": {
            "version": "0.1.0",
            "started_at": "2033-05-17T19:00:00Z",
            "ari_connected": true,
            "storage_writable": true,
            "active_calls": 0
          },
          "line": {
            "route": "gateway",
            "registration": "unregistered",
            "sms": "ready",
            "issues": [
              "gateway_no_service"
            ]
          },
          "gateway": {
            "state": "paired",
            "online": true,
            "calls": "not_ready",
            "sms": "not_ready",
            "last_seen_at": "2033-05-18T03:33:16Z",
            "app_version": "0.13.4",
            "radio": {
              "service": "out",
              "level": 0,
              "rat": "none",
              "roaming": false,
              "age_s": 2
            },
            "radio_history": [
              {
                "at": "2033-05-18T03:25:00Z",
                "low": 1,
                "high": 2,
                "rat": "lte",
                "no_service": true
              },
              {
                "at": "2033-05-18T03:30:00Z",
                "low": 0,
                "high": 0,
                "rat": "none",
                "no_service": true
              }
            ]
          },
          "phones": [
            {
              "name": "Pixel 9",
              "platform": "android",
              "app_version": "0.13.0 (13)",
              "push_ready": true,
              "this_device": true,
              "last_seen_at": "2033-05-18T03:33:10Z"
            },
            {
              "name": "iPhone Duo",
              "platform": "ios",
              "app_version": "0.1.0 (1)",
              "push_ready": false,
              "this_device": false,
              "last_seen_at": "2033-05-18T02:58:41Z"
            }
          ]
        }
        """#)

    /// `status_response_no_gateway.json`: no Gateway, Asterisk not answering.
    public static let statusNoGateway = statusSample(#"""
        {
          "server": {
            "version": "0.1.0",
            "started_at": "2033-05-17T19:00:00Z",
            "ari_connected": false,
            "storage_writable": true,
            "active_calls": 0
          },
          "line": {
            "route": "gateway",
            "registration": "unknown",
            "sms": "unconfigured",
            "issues": [
              "asterisk_unreachable"
            ]
          },
          "gateway": {
            "state": "unavailable",
            "online": false,
            "calls": "off",
            "sms": "off",
            "radio_history": []
          },
          "phones": [
            {
              "name": "iPhone Duo",
              "platform": "ios",
              "app_version": "0.1.0 (1)",
              "push_ready": true,
              "this_device": true
            }
          ]
        }
        """#)

    /// The Status screen with `status`, answered `ageS` seconds ago on Link's clock.
    public static func statusState(
        _ status: StatusResponse? = Samples.status, ageS: TimeInterval = 2, stale: Bool = false, notFound: Bool = false,
        unreachable: Bool = false
    ) -> StatusUiState {
        StatusUiState(
            status: status, notFound: notFound, unreachable: unreachable, stale: stale,
            answeredAt: status == nil ? nil : statusNow.addingTimeInterval(-ageS), serverNow: statusNow, timeZone: timeZone
        )
    }

    /// The toolbar's bars for `status`.
    public static func bars(_ status: StatusResponse = Samples.status, stale: Bool = false) -> StatusRules.Bars? {
        StatusRules.bars(status.gateway, stale: stale)
    }

    private static func statusSample(_ json: String) -> StatusResponse {
        try! LinkJSON.decode(StatusResponse.self, from: Data(json.utf8))
    }

    // MARK: This Pixel

    /// `management` as the contract's `gateway_status_managed.json` has it: silenced and fewer
    /// screen wakes saved, media not muted; the Pixel applied the silence, someone changed its
    /// screen settings by hand, and it reports 90 s of screen and 3 wakes at 26.4 °C.
    public static let pixelManaged = pixelManagementSample(#"""
        {
          "revision": "0123456789abcdef",
          "silent": true,
          "screen": true,
          "media": false,
          "report": {
            "revision": "0123456789abcdef",
            "silent": "applied",
            "screen": "changed",
            "media": "off",
            "consent": true,
            "root": true,
            "unlocked": true,
            "spam": false,
            "standby": false,
            "display": "off",
            "screen_on_s": 90,
            "wakes": 3,
            "power": "ok",
            "temp_deci_c": 264
          }
        }
        """#)

    /// Both saved choices applied as asked.
    public static var pixelApplied: PixelManagement {
        var m = pixelManaged
        m.report?.screen = "applied"
        return m
    }

    /// Mute media turned on a moment ago: the Pixel still reports the revision before.
    public static var pixelPending: PixelManagement {
        var m = pixelApplied
        m.revision = "fedcba9876543210"
        m.media = true
        return m
    }

    /// Silence saved on, but the owner hasn't allowed it on the Pixel; it was restarted and not
    /// unlocked since, its root helper isn't running, and it is hot.
    public static var pixelNeedsConsent: PixelManagement {
        PixelManagement(
            revision: "0123456789abcdef", silent: true,
            report: PixelManagementReport(
                revision: "0123456789abcdef", silent: "unavailable", consent: false, root: false, unlocked: false, spam: true, standby: true,
                display: "doze", screenOnS: 4_520, wakes: 41, power: "hot", tempDeciC: 452
            )
        )
    }

    /// Mute media saved on but this Pixel can't do it, and a screen state this app doesn't know.
    public static var pixelUnavailable: PixelManagement {
        var m = pixelApplied
        m.media = true
        m.report?.media = "unavailable"
        m.report?.screen = "sleepy"
        m.report?.power = "draining"
        return m
    }

    /// Nothing saved on: the Pixel's own settings.
    public static var pixelOff: PixelManagement {
        PixelManagement(revision: "0123456789abcdef", report: PixelManagementReport(revision: "0123456789abcdef", display: "on", screenOnS: 30, wakes: 1))
    }

    /// `GET /v1/gateway` for a paired Pixel: its report 4 s old (`fresh`), or offline since
    /// 03:31 on Link's clock.
    public static func gatewayStatus(_ m: PixelManagement? = pixelManaged, fresh: Bool = true, appVersion: String = "0.19.0") -> GatewayStatus {
        GatewayStatus(
            state: "paired", pixel: fresh ? GatewayPixel(ageS: 4) : nil, lastSeenAt: "2033-05-18T03:31:02Z", appVersion: appVersion, management: m
        )
    }

    /// This Pixel with `status`, answered `ageS` seconds ago on Link's clock.
    public static func thisPixel(
        _ status: GatewayStatus? = gatewayStatus(), pending: PixelChange? = nil, error: String? = nil, stale: Bool = false,
        notFound: Bool = false, unreachable: Bool = false, ageS: TimeInterval = 1
    ) -> ThisPixelUiState {
        let shown = status?.managed.map { pending?.applied(to: $0) ?? $0 }
        return ThisPixelUiState(
            status: status, shown: shown, saving: pending != nil, pending: pending, error: error, notFound: notFound,
            unreachable: unreachable, stale: stale, sinceAnswer: ageS,
            answeredAt: status == nil ? nil : statusNow.addingTimeInterval(-ageS), serverNow: statusNow, timeZone: timeZone
        )
    }

    /// Settings with its Gateway section's This Pixel row for `m`.
    public static func pixelSettings(_ m: PixelManagement = pixelManaged, fresh: Bool = true) -> SettingsUiState {
        var s = settings
        let summary = PixelRules.summary(m, pixelFresh: fresh)
        s.pixel = PixelRowState(summary: summary.text, attention: summary.attention)
        return s
    }

    private static func pixelManagementSample(_ json: String) -> PixelManagement {
        try! LinkJSON.decode(PixelManagement.self, from: Data(json.utf8))
    }

    // MARK: Quiet hours

    /// `settings_response.json`: every day from 22:30 until 07:00, on now (until 07:00 in
    /// Amsterdam on 18 May 2033); the Pixel's charge limited to 85%; transcripts on; the
    /// assistant on after 12 s, not during quiet hours, and available.
    public static let quietHoursSettings = settingsSample(#"""
        {
          "version": 4,
          "time_zone": "Europe/Amsterdam",
          "quiet_hours": {
            "mode": "scheduled",
            "from": "22:30",
            "until": "07:00",
            "active": true,
            "changes_at": "2033-05-18T05:00:00Z"
          },
          "battery_care": {
            "enabled": true,
            "limit_percent": 85
          },
          "transcripts": {
            "enabled": true
          },
          "ai": {
            "favourites_break_quiet": false,
            "known_numbers": [],
            "favourites_rule": "normal",
            "known_rule": "normal",
            "unknown_rule": "normal",
            "retention_days": 90,
            "budget_cents": 0,
            "rate_cents_per_minute": 0
          },
          "receptionist": {
            "enabled": true,
            "answer_after_s": 12,
            "during_quiet_hours": false,
            "available": true,
            "spam_to_assistant": false
          }
        }
        """#)

    /// The Quiet hours screen for `mode` (the fixture's hours): scheduled is on until 07:00,
    /// on is on now, off says nothing.
    public static func quietHours(
        _ mode: QuietHoursMode = .scheduled, active: Bool = true, saving: QuietHoursChange? = nil, error: String? = nil
    ) -> QuietHoursUiState {
        var s = quietHoursSettings
        s.quietHours.mode = mode.rawValue
        s.quietHours.active = mode == .on || (mode == .scheduled && active)
        // Not on yet: it starts at 22:30 in Amsterdam (20:30 UTC in summer).
        s.quietHours.changesAt = mode != .scheduled ? nil : active ? "2033-05-18T05:00:00Z" : "2033-05-18T20:30:00Z"
        var shown = s.quietHours.group
        if let saving, case .success(let next) = SettingsRules.merge(shown, saving.patch) { shown = next }
        return QuietHoursUiState(
            settings: s, shown: shown, saving: saving != nil, pending: saving, error: error,
            assistantAnswers: s.receptionist.flatMap { $0.enabled ? $0.duringQuietHours : nil }, favouritesRing: s.ai?.favouritesBreakQuiet
        )
    }

    // MARK: Phones

    /// `devices_response.json`: the iPhone Duo, the Galaxy Z Fold8 (the phone asking) and an
    /// old Pixel that is disabled.
    public static let devices = try! LinkJSON.decode(DevicesResponse.self, from: Data(#"""
        {
          "devices": [
            {
              "device_id": "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d",
              "name": "iPhone Duo",
              "platform": "ios",
              "enabled": true,
              "app_version": "0.1.0 (1)",
              "push_ready": true,
              "this_device": false,
              "created_at": "2026-12-10T20:15:00Z",
              "last_seen_at": "2033-05-18T02:58:41Z"
            },
            {
              "device_id": "3f6c1d2e-8a4b-4c5d-9e6f-7a8b9c0d1e2f",
              "name": "Galaxy Z Fold8",
              "platform": "android",
              "enabled": true,
              "app_version": "0.13.0 (13)",
              "push_ready": true,
              "this_device": true,
              "created_at": "2026-12-11T09:30:00Z",
              "last_seen_at": "2033-05-18T03:33:10Z"
            },
            {
              "device_id": "c4d5e6f7-0a1b-4c2d-8e3f-405162738495",
              "name": "Old Pixel",
              "platform": "android",
              "enabled": false,
              "app_version": "0.9.0 (9)",
              "push_ready": false,
              "this_device": false,
              "created_at": "2027-02-01T12:00:00Z"
            }
          ]
        }
        """#.utf8))

    /// `enrollment_code_response.json`: a code to add a phone, with its made-up pin.
    public static let enrollmentCode = try! LinkJSON.decode(EnrollmentCodeResponse.self, from: Data(#"""
        {
          "code": "H3RW-8KXQ-PM4T",
          "enroll_uri": "link://enroll?api=https%3A%2F%2F10.42.0.66%3A8443&code=H3RW8KXQPM4T&pin=EXAMPLEonlyEXAMPLEonlyEXAMPLEonlyEXAMPLEonl&v=1",
          "expires_at": "2033-05-18T03:43:16Z"
        }
        """#.utf8))

    /// Link's clock in the phones' and Status's fixtures.
    public static let phonesNow = Timestamp.parse("2033-05-18T03:33:20Z")!

    /// Phones, open with the fixture's list unless `unlocked` is false.
    public static func phones(
        unlocked: Bool = true, checking: Bool = false, lockMessage: String? = nil, busy: String? = nil, error: String? = nil,
        notFound: Bool = false, code: Bool = false, codeError: String? = nil, pin: PairingPinStatus = .notSet,
        serverKey: String? = Samples.sampleKey, pinChange: PinChangeState? = nil
    ) -> PhonesUiState {
        PhonesUiState(
            unlocked: unlocked, checking: checking, lockMessage: lockMessage,
            phones: unlocked && !notFound ? devices.devices.map { PhoneRow($0, now: phonesNow, timeZone: timeZone) } : nil,
            notFound: notFound, busy: busy, error: error, code: code ? EnrollmentCodeUiState(enrollmentCode, expiresAt: Timestamp.parse(enrollmentCode.expiresAt), timeZone: timeZone) : nil,
            codeError: codeError, serverKey: serverKey, pin: pin, pinChange: pinChange
        )
    }

    // MARK: Connect at home

    /// Fictional keys for the comparison screens.
    public static let sampleKey = "q3VxTz8LKa2MbP0uYc7Wd1Ne5Rf9Gh3Jk6Lm2Np4Qs8"
    public static let otherKey = "Yh5N7wD4Rf2BbN7pQr4sTu6vWx8yZa1bC3dE5fG7hI9"

    /// Connect at home's page: Link at its home address with its own key, unless said otherwise.
    public static func pair(
        _ page: PairUiState.Page, key: String = Samples.sampleKey, digits: Int = 0, sending: Bool = false, error: String? = nil
    ) -> PairUiState {
        let shown: Bool = ![.searching, .notFound, .older].contains(page)
        return PairUiState(
            page: page, host: shown ? "192.168.30.5" : nil, key: shown ? key : nil, digits: digits, sending: sending,
            error: error
        )
    }

    private static func settingsSample(_ json: String) -> SettingsResponse {
        try! LinkJSON.decode(SettingsResponse.self, from: Data(json.utf8))
    }

    // MARK: Transcripts

    /// Sanne's call (a2) as Link transcribed it: a made-up conversation, in Dutch like the
    /// contract's fixture.
    public static let transcript = TranscriptResponse(
        callId: "a2", state: "ready", language: "nl",
        summary: "Sanne belde om het etentje van zaterdag te verzetten naar zondag, omdat haar zus dan jarig is. Alex vond zondag prima.\n\nAfspraak: zondag om 18:00 uur bij Sanne. Alex neemt het toetje mee.",
        segments: [
            TranscriptSegment(speaker: "owner", startMs: 700, endMs: 1900, text: "Hoi Sanne, met Alex."),
            TranscriptSegment(speaker: "remote", startMs: 2300, endMs: 7400, text: "Hé Alex! Ik bel even over zaterdag. Mijn zus is dan jarig, kunnen we het etentje naar zondag verzetten?"),
            TranscriptSegment(speaker: "owner", startMs: 7900, endMs: 9800, text: "Zondag is prima. Hoe laat?"),
            TranscriptSegment(speaker: "remote", startMs: 10_200, endMs: 12_600, text: "Zes uur bij mij?"),
            TranscriptSegment(speaker: "remote", startMs: 12_900, endMs: 14_100, text: "Neem jij het toetje mee?"),
            TranscriptSegment(speaker: "owner", startMs: 14_600, endMs: 17_000, text: "Doe ik. Tot zondag!"),
        ]
    )

    /// Follow up's sheet for Sanne's call: from the sample summary (its day has no date, so the
    /// sheet says to check it), or, `dated`, from a summary with a clear date and time.
    /// `summary`: the call's summary goes into the notes.
    /// `from`: another summary instead, such as `clockChangeSummary`.
    public static func followUpDraft(_ kind: FollowUpRules.Kind, dated: Bool = false, summary: Bool = false, from text: String? = nil) -> FollowUpRules.Draft {
        var d = FollowUpRules.draft(
            kind, caller: "Sanne Visser", summary: text ?? (dated ? datedSummary : transcript.summary ?? ""), when: "Today, 19:47", now: now,
            zone: timeZone
        )
        d.includeSummary = summary
        return d
    }

    /// The sample summary with its date written out.
    public static let datedSummary =
        "Sanne belde om het etentje te verzetten, omdat haar zus jarig is.\n\nAfspraak: zondag 13 december 2026 van 18:00 tot 20:00 bij Sanne. Alex neemt het toetje mee."

    /// A summary whose time Amsterdam's clocks pass twice: 02:30 on the night they go back.
    public static let clockChangeSummary =
        "Sanne brengt Alex naar Schiphol voor de vroege vlucht.\n\nAfspraak: zondag 27 oktober 2030 om 02:30 bij Alex voor de deur."

    /// A summary that names a date and time for an appointment there isn't.
    public static let noAppointmentSummary =
        "Sanne belde over de verbouwing.\n\nGeen afspraak op 18 maart 2030 om 14:30: Sanne belt nog voor een nieuwe datum."

    /// The call's detail for Sanne's call, in `phase`; ready shows the sample above.
    /// `editable`: Link takes corrections, and offers Sanne's name for the vocabulary unless
    /// `caller` is false. `updating`: a correction was saved and the summary is made again.
    public static func transcriptState(
        _ phase: TranscriptModel.Phase = .ready, refreshing: Bool = false, silent: Bool = false, editable: Bool = false, updating: Bool = false,
        caller: Bool = true, followUp: Bool = true
    ) -> TranscriptUiState {
        let entry = history.first { $0.callId == "a2" }!
        let row = RecentsRules.row(entry, selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, calendar: calendar, names: contacts)
        let ready = phase == .ready
        var shown = transcript
        // Just corrected: the new summary is on its way.
        if updating { shown.summary = nil }
        return TranscriptUiState(
            title: row.title,
            subtitle: RecentRowView.capitalizedFirst(row.detail),
            phase: phase,
            summary: ready && !silent ? shown.summary : nil,
            turns: ready && !silent ? TranscriptRules.turns(shown, remoteName: TranscriptRules.remoteName(entry, names: contacts)) : [],
            refreshing: refreshing,
            editable: ready && (editable || updating),
            summaryUpdating: ready && updating,
            callerSpelling: ready && editable && caller && !updating ? TranscriptRules.remoteName(entry, names: contacts) : nil,
            followUp: followUp
                ? FollowUpUiState(caller: row.title, callBack: FollowUpRules.suggestedCallBack(entry), when: RecentRowView.capitalizedFirst(row.detail))
                : nil
        )
    }

    /// Correct transcript on Sanne's line, "tochtje" corrected to "toetje", with the
    /// spelling to remember on.
    public static let editTurn = TranscriptTurn(id: 4, who: .remote, name: "Sanne Visser", time: "0:12", text: "Neem jij het tochtje mee?")

    /// The vocabulary: a few names and words, alphabetically.
    public static let vocabulary = VocabularyUiState(terms: ["De Linden", "Lindenlaan", "Odido", "Sanne Visser", "Zuidplaspolder"])

    /// Eva's call with the assistant (r1): the message, then the conversation, in Dutch. No
    /// summary: an assistant's transcript has none unless a phone took the put-through
    /// (contract 4.16); the message stands in for it.
    public static let assistantTranscript = TranscriptResponse(
        callId: "r1", state: "ready", language: "nl",
        segments: [
            TranscriptSegment(speaker: "assistant", startMs: 400, endMs: 5200, text: "Goedenavond, u spreekt met de assistent van Alex. Hij kan nu niet opnemen. Waarmee kan ik u helpen?"),
            TranscriptSegment(speaker: "remote", startMs: 5900, endMs: 11_300, text: "Hoi, met Eva Mulder. Ik wil de afspraak van morgen om half elf graag verzetten."),
            TranscriptSegment(speaker: "assistant", startMs: 11_800, endMs: 14_600, text: "Dat geef ik door. Is het dringend?"),
            TranscriptSegment(speaker: "remote", startMs: 15_000, endMs: 18_200, text: "Ja, wel een beetje. Hij kan me op dit nummer terugbellen."),
            TranscriptSegment(speaker: "assistant", startMs: 18_700, endMs: 21_900, text: "Duidelijk. Ik zorg dat Alex het bericht krijgt. Fijne avond!"),
        ]
    )

    /// The call's detail for Eva's call with the assistant: the message first, then the
    /// transcript in `phase`.
    public static func assistantDetailState(_ phase: TranscriptModel.Phase = .ready, entryId: String = "r1", callback: String? = nil) -> TranscriptUiState {
        var entry = assistantHistory.first { $0.callId == entryId }!
        // `callback`: the number Eva left instead, such as one Link won't call ("0900 1234567"), or none ("").
        if let callback { entry.assistant?.message?.callbackNumber = callback }
        let row = RecentsRules.row(entry, selfDeviceId: selfDeviceId, seenUpTo: seenUpTo, calendar: calendar, names: contacts)
        let ready = phase == .ready && entryId == "r1"
        return TranscriptUiState(
            title: row.title,
            subtitle: RecentRowView.capitalizedFirst(row.detail),
            phase: entryId == "r1" ? phase : .notFound,
            summary: ready ? assistantTranscript.summary : nil,
            turns: ready ? TranscriptRules.turns(assistantTranscript, remoteName: TranscriptRules.remoteName(entry, names: contacts)) : [],
            assistant: entry.assistant.map(AssistantDetail.init),
            // As the app builds it: the call's one call back, whether or not there is a summary.
            followUp: FollowUpUiState(
                caller: row.title, callBack: FollowUpRules.suggestedCallBack(entry), when: RecentRowView.capitalizedFirst(row.detail)
            )
        )
    }

    // MARK: Messages

    /// The conversation the shots open: received, sent here, sent from the other phone,
    /// not sure it was sent, not sent.
    public static let smsPeer = "+31612345678"

    public static let sms: [SMSMessage] = [
        message(1, "inbound", peer: smsPeer, "Are you still coming tonight?", at: "2026-12-09T18:12:00Z"),
        message(2, "outbound", peer: smsPeer, "Yes! Around eight, I'll bring dessert.", by: thisPhone, at: "2026-12-09T18:15:00Z"),
        message(3, "inbound", peer: smsPeer, "Great. Can you pick up the charger from the office too?", at: "2026-12-10T18:40:00Z"),
        message(4, "outbound", peer: smsPeer, "Sure, it's on my desk.", by: otherPhone, at: "2026-12-10T18:52:00Z"),
        message(5, "outbound", "uncertain", peer: smsPeer, "On my way now.", by: thisPhone, at: "2026-12-10T20:21:00Z"),
        message(6, "outbound", "failed", peer: smsPeer, "Running ten minutes late, sorry!", by: thisPhone, at: "2026-12-10T20:24:00Z"),
        message(7, "inbound", peer: "+31201234567", "Reminder: your appointment is tomorrow at 10:30.", at: "2026-12-10T16:02:00Z"),
        message(8, "inbound", peer: "Odido", "Je hebt 80% van je data verbruikt. Bekijk je verbruik in de Odido app.", at: "2026-12-09T09:00:00Z"),
        message(9, "outbound", peer: "+31651234567", "Thanks, see you Monday!", by: otherPhone, at: "2026-12-07T15:30:00Z"),
        message(10, "inbound", peer: "+31301234567", "Happy birthday! Have a great day.", at: "2026-11-28T10:00:00Z"),
        message(11, "inbound", peer: "+31701234567", "Fijne kerstdagen!", at: "2025-12-24T11:00:00Z"),
    ]

    public static var smsCalendar: SMSCalendar { SMSCalendar(timeZone: timeZone, today: now) }
    /// This phone's first load: older received messages are never unread.
    static let smsBaseline = Timestamp.parse("2026-12-01T00:00:00Z")!
    /// The open conversation is read; the appointment reminder and Odido's text aren't.
    static let smsReadUpTo = [smsPeer: Timestamp.parse("2026-12-10T18:40:00Z")!]

    static var smsEntries: [SMSEntry] { sms.map(SMSEntry.init) }

    public static func messages(
        selectedPeer: String? = nil, banner: String? = nil, names: ContactNames = .none, line: LineStatus = .ready, query: String = ""
    ) -> MessagesUiState {
        MessagesUiState(
            rows: SMSRules.conversations(smsEntries, pending: [], readUpTo: smsReadUpTo, baseline: smsBaseline, calendar: smsCalendar, names: names)
                .filter { ContactSearch.find(query, name: $0.title, number: $0.peer) },
            banner: banner,
            selectedPeer: selectedPeer,
            line: line,
            query: query,
            favouriteKeys: Set(favourites.compactMap(ContactNumber.key))
        )
    }

    public static var smsUnread: Int { SMSRules.unreadCount(smsEntries, readUpTo: smsReadUpTo, baseline: smsBaseline) }

    public static func conversation(
        peer: String = smsPeer, draft: String = "See you at the station", composerOn: Bool = true, banner: String? = nil, names: ContactNames = .none,
        pending: [SMSPending] = []
    ) -> ConversationUiState {
        ConversationUiState(
            peer: peer,
            contact: SMSRules.contact(peer: peer, names: names),
            items: SMSRules.thread(peer: peer, entries: smsEntries, pending: pending, notes: [:], selfDeviceId: selfDeviceId, calendar: smsCalendar),
            draft: draft,
            banner: banner,
            composerOn: composerOn
        )
    }

    public static let newMessage = NewMessageUiState(to: "06 5123 4567", draft: "Hi! This is my new number for texts.")

    /// "an" in To: Anna's two numbers, Anouk, Bakkerij Anker.
    public static var newMessageSuggesting: NewMessageUiState {
        NewMessageUiState(to: "an", suggestions: ContactSearch.search("an", favourites: [], names: contacts, recent: [], perNumber: true))
    }

    static func message(
        _ n: Int, _ direction: String, _ status: String? = nil, peer: String, _ body: String, by: HandledBy? = nil, at: String
    ) -> SMSMessage {
        SMSMessage(
            messageId: String(format: "5e1d0c2b-3a4f-4b6c-8d7e-%012ld", n), direction: direction,
            status: status ?? (direction == "inbound" ? "received" : "sent"), peer: peer, body: body, sentBy: by,
            createdAt: at, updatedAt: at
        )
    }

    static func entry(
        _ id: String, _ direction: String, _ outcome: String, reason: String? = nil, device: String? = nil,
        by: HandledBy? = nil, number: String? = nil, presentation: String = "allowed",
        start: String, answered: String? = nil, end: String, transcript: String? = nil, assistant: HistoryAssistant? = nil,
        suspectedSpam: Bool = false
    ) -> HistoryEntry {
        HistoryEntry(
            callId: id, direction: direction, outcome: outcome, endReason: reason, device: device, handledBy: by,
            remote: RemoteParty(number: number, presentation: number == nil && presentation == "allowed" ? "unavailable" : presentation),
            startedAt: start, answeredAt: answered, endedAt: end, transcript: transcript, assistant: assistant, suspectedSpam: suspectedSpam
        )
    }
}

#Preview("Keypad") {
    KeypadScreen(state: Samples.keypad)
}

#Preview("Contacts") {
    NavigationStack { ContactsScreen(state: Samples.contactsState()) }
}

#Preview("Person") {
    NavigationStack { PersonScreen(state: Samples.person(Samples.sanne)) }
}

#Preview("Edit favourites") {
    NavigationStack { EditFavouritesScreen(state: Samples.editFavourites()) }
}

#Preview("Recents") {
    NavigationStack { RecentsScreen(state: Samples.recents(expandedId: "a2")) }
}

#Preview("Settings") {
    NavigationStack { SettingsScreen(state: Samples.settings) }
}

#Preview("Quiet hours") {
    NavigationStack { QuietHoursScreen(state: Samples.quietHours()) }
}

#Preview("Status") {
    NavigationStack { StatusScreen(state: Samples.statusState()) }
}

#Preview("This Pixel") {
    NavigationStack { ThisPixelScreen(state: Samples.thisPixel()) }
}

#Preview("Server address") {
    ServerAddressSheet(state: Samples.addressEdit)
}

#Preview("Messages") {
    NavigationStack { MessagesScreen(state: Samples.messages()) }
}

#Preview("Conversation") {
    NavigationStack { ConversationScreen(state: Samples.conversation()) }
}

#Preview("New message") {
    NavigationStack { NewMessageScreen(state: Samples.newMessage) }
}

#Preview("In call") {
    CallScreen(call: Samples.connected, now: Samples.now)
}

#Preview("Incoming") {
    CallScreen(call: Samples.ringing, now: Samples.now)
}
#endif
