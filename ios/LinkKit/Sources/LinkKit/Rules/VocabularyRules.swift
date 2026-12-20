import Foundation

/// A change to the vocabulary: one term added or removed.
public enum VocabularyChange: Sendable, Equatable, CustomStringConvertible {
    case add(String)
    case remove(String)

    /// Never the term.
    public var description: String {
        switch self {
        case .add: "add"
        case .remove: "remove"
        }
    }
}

/// the owner's vocabulary (`/v1/vocabulary`): the names and words transcripts at home spell his way.
/// The same rules as the server's: a term is trimmed, one line, 1 to 80 characters (Unicode
/// code points, as Go counts them), unique ignoring case, and the list holds at most 128.
/// Pure, and never logs a term.
public enum VocabularyRules {
    public static let maxTerms = 128
    public static let maxLength = 80

    /// The term as it is stored: without the spaces around it.
    public static func clean(_ term: String) -> String {
        term.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// The key two terms are the same by: ignoring case.
    public static func key(_ term: String) -> String {
        clean(term).lowercased()
    }

    /// The list has `term` already, written any way.
    public static func contains(_ terms: [String], _ term: String) -> Bool {
        let k = key(term)
        return terms.contains { key($0) == k }
    }

    /// Why `term` (as typed) can't be a term on its own, or nil.
    public static func refusal(_ term: String) -> String? {
        let t = clean(term)
        if t.isEmpty { return empty }
        if t.unicodeScalars.contains(where: { CharacterSet.newlines.contains($0) || CharacterSet.controlCharacters.contains($0) }) {
            return oneLine
        }
        if t.unicodeScalars.count > maxLength { return tooLong }
        return nil
    }

    /// The list after `change`, or why it can't be made. Adding a term the list has is
    /// refused; removing one it hasn't leaves the list as it is.
    public static func apply(_ change: VocabularyChange, to terms: [String]) -> Result<[String], VocabularyRefusal> {
        switch change {
        case .add(let raw):
            if let refusal = refusal(raw) { return .failure(VocabularyRefusal(message: refusal)) }
            let t = clean(raw)
            if contains(terms, t) { return .failure(VocabularyRefusal(message: duplicate)) }
            if terms.count >= maxTerms { return .failure(VocabularyRefusal(message: full)) }
            return .success(terms + [t])
        case .remove(let raw):
            let k = key(raw)
            return .success(terms.filter { key($0) != k })
        }
    }

    /// Sorted as the screen shows them: alphabetically, ignoring case and accents.
    public static func sorted(_ terms: [String]) -> [String] {
        terms.sorted { $0.compare($1, options: [.caseInsensitive, .diacriticInsensitive], locale: Locale(identifier: "nl_NL")) == .orderedAscending }
    }

    // MARK: Words

    public static let title = "Vocabulary"
    public static let row = "Vocabulary"
    public static let lead = "Names and words that transcripts should spell your way, such as a street, a company or a person's name."
    public static let footer = "Kept on Link at home and used only to make your transcripts. It stays when you delete calls."
    public static let addPlaceholder = "Add a name or word"
    public static let add = "Add"
    public static let remove = "Remove"
    public static let none = "No names or words yet"
    public static let noneLine = "Add them here, or when you correct a transcript."
    public static let notFound = "Link at home doesn't have a vocabulary yet. Update the Link server first."
    public static let unreachable = "Can't reach the Link server."
    public static let busy = "The vocabulary keeps changing on another phone. Try again."
    public static let refused = "Link didn't accept that name or word."
    public static let empty = "Type a name or word."
    public static let oneLine = "Keep it to one line."
    public static let tooLong = "Keep it to \(maxLength) characters or fewer."
    public static let duplicate = "That's in your vocabulary already."
    public static let full = "The vocabulary is full (\(maxTerms)). Remove one first."

    /// Settings' row: how many there are, or what it is for before Link has answered.
    public static func summary(_ count: Int?) -> String {
        switch count {
        case nil: "Names and words spelt your way"
        case 0?: "None yet"
        case 1?: "1 name or word"
        case let n?: "\(n) names and words"
        }
    }

    /// "3 of 128", under the list.
    public static func count(_ n: Int) -> String { "\(n) of \(maxTerms)" }
}

/// Why a vocabulary change can't be made, in the words the screen shows.
public struct VocabularyRefusal: Error, Sendable, Equatable {
    public var message: String
}

/// Correcting a segment of a transcript (`PATCH /v1/calls/{call_id}/transcript`): the checks
/// before it is sent, the spelling to suggest, and the words. Pure; never logs the text.
public enum TranscriptEditRules {
    /// The most words a spelling to remember may have: a name, not a sentence.
    public static let maxSpellingWords = 6

    /// What a segment's correction is, after its checks: nil `remember` when none is asked for.
    public struct Edit: Sendable, Equatable, CustomStringConvertible {
        public var index: Int
        public var expected: String
        public var text: String
        public var remember: String?

        public var request: TranscriptEditRequest { .segment(index: index, expected: expected, text: text, remember: remember) }

        /// Never the text.
        public var description: String { "Edit(segment \(index), remember: \(remember != nil))" }
    }

    /// The correction of segment `index`, from `original` to `typed`, with `remember` when
    /// the switch is on; or why it can't be sent.
    public static func edit(index: Int, original: String, typed: String, remember: String?) -> Result<Edit, VocabularyRefusal> {
        let text = typed.split(whereSeparator: \.isNewline).joined(separator: " ").trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty { return .failure(VocabularyRefusal(message: emptyText)) }
        var spelling: String?
        if let remember {
            if let refusal = spellingRefusal(remember, in: text) { return .failure(VocabularyRefusal(message: refusal)) }
            spelling = VocabularyRules.clean(remember)
        }
        if text == original && spelling == nil { return .failure(VocabularyRefusal(message: unchanged)) }
        return .success(Edit(index: index, expected: original, text: text, remember: spelling))
    }

    /// Why `spelling` can't be remembered with the corrected `text`: a term's own rules, a
    /// name or a few words rather than a sentence, and found in the corrected text.
    public static func spellingRefusal(_ spelling: String, in text: String) -> String? {
        if let refusal = VocabularyRules.refusal(spelling) { return refusal }
        let s = VocabularyRules.clean(spelling)
        if s.split(whereSeparator: \.isWhitespace).count > maxSpellingWords { return notASentence }
        if text.range(of: s, options: [.caseInsensitive, .diacriticInsensitive]) == nil { return notInText }
        return nil
    }

    /// The words that changed, to offer as the spelling to remember: the changed run of words,
    /// with the capitalised words of a name next to it ("De" in "De Linden"), without the
    /// punctuation at its ends; nil when nothing changed or it is more than a few words.
    public static func suggestedSpelling(original: String, corrected: String) -> String? {
        let a = original.split(whereSeparator: \.isWhitespace).map(String.init)
        let b = corrected.split(whereSeparator: \.isWhitespace).map(String.init)
        guard a != b, !b.isEmpty else { return nil }
        var start = 0
        while start < a.count, start < b.count, a[start] == b[start] { start += 1 }
        var endA = a.count
        var endB = b.count
        while endA > start, endB > start, a[endA - 1] == b[endB - 1] {
            endA -= 1
            endB -= 1
        }
        guard endB > start else { return nil }
        // A name's other capitalised words, but not a sentence's first word.
        func capitalised(_ w: String) -> Bool { w.first?.isUppercase == true }
        func endsSentence(_ w: String) -> Bool { w.last.map { ".!?:".contains($0) } == true }
        while start > 1, capitalised(b[start - 1]), !endsSentence(b[start - 2]), !endsSentence(b[start - 1]) { start -= 1 }
        while endB < b.count, capitalised(b[endB]), !endsSentence(b[endB - 1]) { endB += 1 }
        let words = b[start..<endB]
        guard words.count <= maxSpellingWords else { return nil }
        let joined = words.joined(separator: " ").trimmingCharacters(in: .punctuationCharacters.union(.whitespaces))
        guard !joined.isEmpty, VocabularyRules.refusal(joined) == nil else { return nil }
        return joined
    }

    // MARK: Words

    public static let correct = "Correct"
    public static let tapToCorrect = "Tap a line to correct a word or name."
    public static let notNow = "Not now"
    public static let correctHint = "Opens this part of the conversation to correct it"
    public static let sheetTitle = "Correct transcript"
    public static let textLabel = "What was said"
    public static let rememberSwitch = "Remember a spelling"
    public static let rememberLine = "Save a name or a few words as a spelling hint for later calls."
    public static let rememberLabel = "Name or word"
    public static let save = "Save"
    public static let cancel = "Cancel"
    public static let emptyText = "Type what was said."
    public static let unchanged = "Nothing changed."
    public static let notASentence = "Remember a name or a few words, not a whole sentence."
    public static let notInText = "Use a name or word from the corrected text."
    public static let changedElsewhere = "This transcript changed on another phone. It's shown again: make your correction again."
    public static let unreachable = "Can't reach the Link server. Your correction wasn't saved."
    public static let refused = "Link didn't accept this correction."
    public static let notEditable = "This transcript can't be corrected any more."
    public static let editedNote = "Corrections are kept with the call on Link at home."

    public static let regenerate = "Regenerate summary"
    public static let regenerateHint = "Makes the summary again from the corrected conversation"
    public static let updating = "Updating the summary…"
    public static let updatingLine = "The conversation is up to date. The summary follows in a moment."
    public static let regenerateFailed = "Can't reach the Link server. Try again."

    /// The opt-in offer for a contact's name: only the name, sent only when the owner taps Add.
    public static func addCallerTitle(_ name: String) -> String { "Spell \(name) this way?" }
    public static let addCallerLine = "Use this spelling as a hint for future calls. Your other contacts stay on this phone."
    public static let addCaller = "Add to vocabulary"
    public static let addedCaller = "Added to your vocabulary"
}
