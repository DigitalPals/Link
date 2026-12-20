import Foundation
import XCTest
@testable import LinkKit

/// Correcting a transcript and the vocabulary (`PATCH /v1/calls/{call_id}/transcript`,
/// `/v1/vocabulary`): the fixtures, the rules, and both models against a scripted server.
final class TranscriptEditingRulesTests: XCTestCase {
    static let original = "Tandartspraktijk De Linde, goedemiddag."
    static let corrected = "Tandartspraktijk De Linden, goedemiddag."

    /// The requests this phone sends are the fixtures, byte for byte as JSON values.
    func testRequestsMatchTheFixtures() throws {
        let edit = try TranscriptEditRules.edit(index: 0, original: Self.original, typed: Self.corrected, remember: "De Linden").get()
        try assertSameJSON(try LinkJSON.encode(edit.request), try Repo.fixture("transcript_patch_request.json"), "correct a segment")
        try assertSameJSON(try LinkJSON.encode(TranscriptEditRequest.regenerate), try Repo.fixture("transcript_regenerate_request.json"), "regenerate")
        // No spelling to remember: `remember` is left out, not null.
        let plain = try TranscriptEditRules.edit(index: 2, original: "a", typed: "b", remember: nil).get()
        XCTAssertEqual(String(decoding: try LinkJSON.encode(plain.request), as: UTF8.self), #"{"expected":"a","index":2,"text":"b"}"#)

        let seen = try LinkJSON.decode(Vocabulary.self, from: try Repo.fixture("vocabulary_request.json"))
        XCTAssertEqual(seen, Vocabulary(version: 0, terms: ["De Linden"]))
        let put = Vocabulary(version: 0, terms: try VocabularyRules.apply(.add(" De Linden "), to: []).get())
        try assertSameJSON(try LinkJSON.encode(put), try Repo.fixture("vocabulary_request.json"), "put vocabulary")
    }

    func testTheResponseFixtures() throws {
        let editing = try LinkJSON.decode(TranscriptResponse.self, from: try Repo.fixture("transcript_response_editing.json"))
        XCTAssertEqual(editing.stateValue, .ready, "still ready while the summary is made again")
        XCTAssertEqual(editing.editable, true)
        XCTAssertEqual(editing.summaryPending, true)
        XCTAssertNil(editing.summary)
        XCTAssertEqual(editing.segments.first?.text, Self.corrected)
        XCTAssertFalse(String(describing: editing).contains("Linden"), "never the text in a description")

        // An older server sends neither field: nothing can be corrected.
        let ready = try LinkJSON.decode(TranscriptResponse.self, from: try Repo.fixture("transcript_response_ready.json"))
        XCTAssertNil(ready.editable)
        XCTAssertFalse(ready.canEdit)
        XCTAssertFalse(ready.summaryUpdating)
        XCTAssertFalse(String(decoding: try LinkJSON.encode(ready), as: UTF8.self).contains("editable"))
        var off = editing
        off.editable = false
        XCTAssertFalse(off.canEdit)

        let vocabulary = try LinkJSON.decode(Vocabulary.self, from: try Repo.fixture("vocabulary_response.json"))
        XCTAssertEqual(vocabulary, Vocabulary(version: 1, terms: ["De Linden"]))
        XCTAssertFalse(String(describing: vocabulary).contains("Linden"), "never the terms in a description")
        XCTAssertEqual(try LinkJSON.decode(Vocabulary.self, from: Data(#"{"version":3}"#.utf8)).terms, [])
    }

    func testTermRules() {
        XCTAssertEqual(VocabularyRules.clean("  De Linden \n"), "De Linden")
        XCTAssertEqual(VocabularyRules.refusal("   "), VocabularyRules.empty)
        XCTAssertEqual(VocabularyRules.refusal("De\nLinden"), VocabularyRules.oneLine)
        XCTAssertEqual(VocabularyRules.refusal("De\tLinden"), VocabularyRules.oneLine)
        XCTAssertNil(VocabularyRules.refusal(String(repeating: "é", count: 80)), "80 characters, not 80 bytes")
        XCTAssertEqual(VocabularyRules.refusal(String(repeating: "a", count: 81)), VocabularyRules.tooLong)

        XCTAssertEqual(try VocabularyRules.apply(.add("Linden"), to: ["De Linde"]).get(), ["De Linde", "Linden"])
        XCTAssertEqual(VocabularyRules.apply(.add(" de linden "), to: ["De Linden"]), .failure(VocabularyRefusal(message: VocabularyRules.duplicate)))
        XCTAssertEqual(try VocabularyRules.apply(.remove("DE LINDEN"), to: ["De Linden", "Odido"]).get(), ["Odido"])
        XCTAssertEqual(try VocabularyRules.apply(.remove("missing"), to: ["Odido"]).get(), ["Odido"])
        let full = (0..<128).map { "term \($0)" }
        XCTAssertEqual(VocabularyRules.apply(.add("one more"), to: full), .failure(VocabularyRefusal(message: VocabularyRules.full)))
        XCTAssertEqual(VocabularyRules.sorted(["zeeland", "Émile", "Anna", "eva"]), ["Anna", "Émile", "eva", "zeeland"])
        XCTAssertEqual(VocabularyRules.summary(nil), "Names and words spelt your way")
        XCTAssertEqual(VocabularyRules.summary(0), "None yet")
        XCTAssertEqual(VocabularyRules.summary(1), "1 name or word")
        XCTAssertEqual(VocabularyRules.summary(3), "3 names and words")
        XCTAssertEqual(VocabularyRules.count(3), "3 of 128")
    }

    func testEditRules() {
        XCTAssertEqual(try TranscriptEditRules.edit(index: 0, original: "a", typed: "Met\nJansen.", remember: nil).get().text, "Met Jansen.")
        XCTAssertEqual(
            TranscriptEditRules.edit(index: 0, original: "a", typed: "  ", remember: nil),
            .failure(VocabularyRefusal(message: TranscriptEditRules.emptyText))
        )
        XCTAssertEqual(
            TranscriptEditRules.edit(index: 0, original: "Hallo daar.", typed: " Hallo daar. ", remember: nil),
            .failure(VocabularyRefusal(message: TranscriptEditRules.unchanged))
        )
        // The text as it was, with only a spelling to remember, is still a change.
        XCTAssertNoThrow(try TranscriptEditRules.edit(index: 0, original: Self.corrected, typed: Self.corrected, remember: "De Linden").get())
        XCTAssertEqual(
            TranscriptEditRules.spellingRefusal("Ik wil mijn afspraak van donderdag graag verzetten", in: "Ik wil mijn afspraak van donderdag graag verzetten."),
            TranscriptEditRules.notASentence
        )
        XCTAssertEqual(TranscriptEditRules.spellingRefusal("Odido", in: Self.corrected), TranscriptEditRules.notInText)
        XCTAssertNil(TranscriptEditRules.spellingRefusal("de linden", in: Self.corrected), "any case")
        XCTAssertEqual(TranscriptEditRules.spellingRefusal(" ", in: Self.corrected), VocabularyRules.empty)
    }

    /// The spelling offered is the changed name, with its capitalised words, without punctuation.
    func testTheSuggestedSpelling() {
        XCTAssertEqual(TranscriptEditRules.suggestedSpelling(original: Self.original, corrected: Self.corrected), "De Linden")
        XCTAssertEqual(TranscriptEditRules.suggestedSpelling(original: "Ik woon in de lindelaan.", corrected: "Ik woon in de Lindenlaan."), "Lindenlaan")
        XCTAssertEqual(TranscriptEditRules.suggestedSpelling(original: "Met jan de vries.", corrected: "Met Jan de Vries."), "Jan de Vries")
        XCTAssertEqual(TranscriptEditRules.suggestedSpelling(original: "Goed. Zondag dan.", corrected: "Goed. Zaterdag dan."), "Zaterdag", "not past a sentence's end")
        XCTAssertNil(TranscriptEditRules.suggestedSpelling(original: "Hallo.", corrected: "Hallo."))
        XCTAssertNil(TranscriptEditRules.suggestedSpelling(original: "a b c", corrected: "a b"), "only words taken away")
        XCTAssertNil(
            TranscriptEditRules.suggestedSpelling(original: "x", corrected: "een twee drie vier vijf zes zeven"),
            "a whole sentence is not a spelling"
        )
    }
}

@MainActor
final class TranscriptEditingModelTests: XCTestCase {
    static let callId = "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d"
    static let get = "GET /v1/calls/\(callId)/transcript"
    static let patch = "PATCH /v1/calls/\(callId)/transcript"
    static let editable = #"{"call_id":"\#(callId)","state":"ready","language":"nl","summary":"Oud.","editable":true,"segments":[{"speaker":"remote","start_ms":600,"end_ms":2100,"text":"Tandartspraktijk De Linde, goedemiddag."}]}"#

    private func opened(_ body: String = editable) async -> ModelRig {
        let r = ModelRig(enrolled: true)
        r.transport.answer(Self.get, body: body)
        r.model.transcript.open(Self.callId)
        await r.settle()
        return r
    }

    private var edit: TranscriptEditRules.Edit {
        try! TranscriptEditRules.edit(
            index: 0, original: TranscriptEditingRulesTests.original, typed: TranscriptEditingRulesTests.corrected, remember: "De Linden"
        ).get()
    }

    func testACorrectionShowsItsAnswerAndTheSummaryFollows() async throws {
        let r = await opened()
        let t = r.model.transcript
        XCTAssertTrue(t.transcript?.canEdit == true)
        r.transport.answer(Self.patch, fixture: "transcript_response_editing.json")
        let outcome = await t.edit(edit)
        XCTAssertEqual(outcome, .saved)
        XCTAssertEqual(r.paths().last, Self.patch)
        try assertSameJSON(r.transport.requests.last?.body ?? Data(), try Repo.fixture("transcript_patch_request.json"))
        XCTAssertEqual(t.phase, .ready)
        XCTAssertEqual(t.transcript?.segments.first?.text, TranscriptEditingRulesTests.corrected)
        XCTAssertTrue(t.transcript?.summaryUpdating == true)
        XCTAssertFalse(t.saving)

        // The event when the summary is made: ready to ready, read again.
        r.transport.answer(Self.get, fixture: "transcript_response_ready.json")
        r.model.transcriptChanged(TranscriptEvent(callId: Self.callId, state: "ready"))
        await r.settle()
        XCTAssertEqual(r.paths().filter { $0 == Self.get }.count, 2)
        XCTAssertNotNil(t.transcript?.summary)
        XCTAssertFalse(t.transcript?.summaryUpdating == true)

        let logs = r.logs.all.joined(separator: "\n")
        XCTAssertTrue(logs.contains("transcript call=\(Self.callId) edit saved summary_pending=true"))
        XCTAssertFalse(logs.contains("Linde"), "never the text or the spelling")
    }

    func testEditableTranscriptMayChangeWhileDisconnected() async {
        let r = await opened()
        r.transport.answer(Self.get, fixture: "transcript_response_editing.json")
        r.model.transcript.streamConnected()
        await r.settle()
        XCTAssertTrue(r.model.transcript.transcript?.summaryUpdating == true)
    }

    func testLatePatchCannotBringBackDeletedText() async {
        let r = await opened()
        let t = r.model.transcript
        let gate = Gate()
        r.transport.hold(Self.patch, until: gate)
        r.transport.answer(Self.patch, fixture: "transcript_response_editing.json")
        let request = Task { await t.regenerate() }
        for _ in 0..<100 where !t.saving { await Task.yield() }
        XCTAssertTrue(t.saving)
        t.deleted([Self.callId])
        gate.release()
        _ = await request.value
        XCTAssertEqual(t.phase, .notFound)
        XCTAssertNil(t.transcript)
        XCTAssertFalse(t.saving)
    }

    func testEventDuringPatchRefreshesAfterSave() async {
        let r = await opened()
        let t = r.model.transcript
        let gate = Gate()
        r.transport.hold(Self.patch, until: gate)
        r.transport.answer(Self.patch, fixture: "transcript_response_editing.json")
        let request = Task { await t.regenerate() }
        for _ in 0..<100 where !t.saving { await Task.yield() }
        XCTAssertTrue(t.saving)
        r.transport.answer(Self.get, fixture: "transcript_response_ready.json")
        t.changed(TranscriptEvent(callId: Self.callId, state: "ready"))
        gate.release()
        _ = await request.value
        await r.settle()
        XCTAssertNotNil(t.transcript?.summary)
        XCTAssertFalse(t.transcript?.summaryUpdating == true)
    }

    /// A reconnect reads again while the summary is being made, and skips read-only results.
    func testTheStreamReconnectingReadsAnUpdatingSummary() async throws {
        let r = await opened()
        let t = r.model.transcript
        r.transport.answer(Self.patch, fixture: "transcript_response_editing.json")
        let outcome = await t.regenerate()
        XCTAssertEqual(outcome, .saved)
        try assertSameJSON(r.transport.requests.last?.body ?? Data(), try Repo.fixture("transcript_regenerate_request.json"))
        r.transport.answer(Self.get, fixture: "transcript_response_ready.json")
        t.streamConnected()
        await r.settle()
        XCTAssertEqual(r.paths().filter { $0 == Self.get }.count, 2)
        t.streamConnected()
        await r.settle()
        XCTAssertEqual(r.paths().filter { $0 == Self.get }.count, 2, "settled: not read again")
    }

    func testAChangeOnAnotherPhoneReadsItAgain() async {
        let r = await opened()
        let t = r.model.transcript
        r.transport.answer(Self.patch, status: 409, body: #"{"error":{"code":"transcript_changed","message":"x"}}"#)
        r.transport.answer(Self.get, fixture: "transcript_response_editing.json")
        let outcome = await t.edit(edit)
        XCTAssertEqual(outcome, .changed(TranscriptEditRules.changedElsewhere))
        await r.settle()
        XCTAssertEqual(t.transcript?.segments.first?.text, TranscriptEditingRulesTests.corrected, "Link's text now")
        XCTAssertTrue(r.logs.all.contains("transcript call=\(Self.callId) edit failed status=409 code=transcript_changed"))
    }

    func testNoAnswerKeepsTheTextAndSaysSo() async {
        let r = await opened()
        let t = r.model.transcript
        let outcome = await t.edit(edit)
        XCTAssertEqual(outcome, .failed(TranscriptEditRules.unreachable))
        XCTAssertEqual(t.transcript?.segments.first?.text, TranscriptEditingRulesTests.original)
        XCTAssertEqual(t.phase, .ready)
        r.transport.answer(Self.patch, status: 422, body: #"{"error":{"code":"invalid_field","field":"remember","message":"x"}}"#)
        let refused = await t.edit(edit)
        XCTAssertEqual(refused, .failed(TranscriptEditRules.refused))
        let regenerate = await t.regenerate()
        XCTAssertEqual(regenerate, .failed(TranscriptEditRules.regenerateFailed))
    }

    /// Without `editable` (an older server) nothing is sent.
    func testAnOlderServerTakesNoCorrections() async {
        let r = await opened(#"{"call_id":"\#(Self.callId)","state":"ready","segments":[{"speaker":"owner","start_ms":0,"end_ms":1,"text":"x"}]}"#)
        let outcome = await r.model.transcript.edit(edit)
        XCTAssertEqual(outcome, .failed(TranscriptEditRules.notEditable))
        XCTAssertEqual(r.paths(), [Self.get])
    }

    /// A remembered spelling reads the vocabulary again once it has been read.
    func testARememberedSpellingReadsTheVocabulary() async {
        let r = await opened()
        r.transport.answer("GET /v1/vocabulary", body: #"{"version":0,"terms":[]}"#)
        await r.model.vocabulary.reload()
        r.transport.answer(Self.patch, fixture: "transcript_response_editing.json")
        r.transport.answer("GET /v1/vocabulary", fixture: "vocabulary_response.json")
        let outcome = await r.model.transcript.edit(edit)
        XCTAssertEqual(outcome, .saved)
        await r.settle()
        XCTAssertEqual(r.model.vocabulary.terms, ["De Linden"])
        XCTAssertEqual(r.model.vocabulary.version, 1)
    }
}

@MainActor
final class VocabularyModelTests: XCTestCase {
    func testReadAddAndRemove() async throws {
        let r = ModelRig(enrolled: true)
        let v = r.model.vocabulary
        XCTAssertFalse(v.editable)
        r.transport.answer("GET /v1/vocabulary", body: #"{"version":0,"terms":[]}"#)
        await v.reload()
        XCTAssertTrue(v.editable)
        XCTAssertEqual(v.terms, [])

        r.transport.answer("PUT /v1/vocabulary", fixture: "vocabulary_response.json")
        XCTAssertNil(v.change(.add("  De Linden ")))
        XCTAssertEqual(v.terms, ["De Linden"], "shown at once")
        XCTAssertTrue(v.saving)
        await r.settle()
        XCTAssertFalse(v.saving)
        XCTAssertEqual(v.version, 1)
        try assertSameJSON(r.transport.requests.last?.body ?? Data(), try Repo.fixture("vocabulary_request.json"))

        XCTAssertEqual(v.change(.add("de linden")), VocabularyRules.duplicate)
        XCTAssertEqual(v.error, VocabularyRules.duplicate)

        r.transport.answer("PUT /v1/vocabulary", body: #"{"version":2,"terms":[]}"#)
        XCTAssertNil(v.change(.remove("De Linden")))
        await r.settle()
        XCTAssertEqual(v.terms, [])
        XCTAssertEqual(try r.body(r.transport.requests.count - 1)["version"] as? Int, 1)
        let logs = r.logs.all.joined(separator: "\n")
        XCTAssertTrue(logs.contains("vocabulary saved add count=1 version=1"))
        XCTAssertFalse(logs.contains("Linden"), "never a term")
    }

    /// Changed on another phone: read again, the same change made on it, sent again.
    func testA409ReadsAgainAndSendsTheChangeAgain() async throws {
        let r = ModelRig(enrolled: true)
        let v = r.model.vocabulary
        r.transport.answer("GET /v1/vocabulary", body: #"{"version":0,"terms":[]}"#)
        await v.reload()
        r.transport.answer("PUT /v1/vocabulary", status: 409, body: #"{"error":{"code":"vocabulary_changed","message":"x"}}"#)
        r.transport.answer("GET /v1/vocabulary", body: #"{"version":4,"terms":["Odido"]}"#)
        r.transport.answer("PUT /v1/vocabulary", body: #"{"version":5,"terms":["Odido","De Linden"]}"#)
        let error = await v.add("De Linden")
        XCTAssertNil(error)
        XCTAssertEqual(v.terms, ["Odido", "De Linden"])
        let last = try r.body(r.transport.requests.count - 1)
        XCTAssertEqual(last["version"] as? Int, 4)
        XCTAssertEqual(last["terms"] as? [String], ["Odido", "De Linden"])
    }

    func testOfflineOlderServerAndSignOut() async {
        let r = ModelRig(enrolled: true)
        let v = r.model.vocabulary
        await v.reload()
        XCTAssertTrue(v.offline)
        XCTAssertEqual(v.change(.add("Odido")), VocabularyRules.unreachable)

        r.transport.answer("GET /v1/vocabulary", status: 404, body: #"{"error":{"code":"not_found","message":"x"}}"#)
        await v.reload()
        XCTAssertTrue(v.notFound)
        XCTAssertEqual(v.change(.add("Odido")), VocabularyRules.notFound)

        r.transport.answer("GET /v1/vocabulary", fixture: "vocabulary_response.json")
        await v.reload()
        XCTAssertEqual(v.terms, ["De Linden"])
        r.transport.answer("PUT /v1/vocabulary", status: 422, body: #"{"error":{"code":"invalid_field","field":"terms","message":"x"}}"#)
        let refused = await v.add("Odido")
        XCTAssertEqual(refused, VocabularyRules.refused)
        XCTAssertEqual(v.terms, ["De Linden"], "back to Link's list")

        v.clear()
        XCTAssertEqual(v.terms, [])
        XCTAssertNil(v.version)
    }
}
