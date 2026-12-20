import LinkKit
import XCTest
@testable import Link

/// Every VoIP push must be reported to CallKit before the PushKit handler returns,
/// whatever it says and whatever state the app is in (contract section 5). These run the
/// app's push delivery into the real call engine with CallKit recorded.
@MainActor
final class VoIPPushTests: XCTestCase {
    func payload(
        _ callId: String = Fixtures.callId, expiresIn: TimeInterval = 50, v: Int = 1, kind: String = "call.incoming", caller: String? = nil
    ) -> [AnyHashable: Any] {
        Fixtures.push(callId, expiresIn: expiresIn, v: v, kind: kind, caller: caller)
    }

    /// Delivers a push and checks the report happened before delivery returned and before
    /// PushKit's completion; returns once the completion ran.
    func deliver(_ payload: [AnyHashable: Any], _ rig: ModelRig, file: StaticString = #filePath, line: UInt = #line) async {
        let before = rig.system.reported.count
        var completions = 0
        VoIPPushDelivery.deliver(payload, to: rig.model) { completions += 1 }
        XCTAssertEqual(rig.system.reported.count, before + 1, "reported to CallKit before returning", file: file, line: line)
        XCTAssertEqual(completions, 0, "PushKit's completion waits for CallKit", file: file, line: line)
        await waitUntil(2, "PushKit completion", file: file, line: line) { completions == 1 }
    }

    var uuid: UUID { UUID(uuidString: Fixtures.callId)! }

    func testNewCallRings() async {
        let rig = ModelRig()
        await deliver(payload(), rig)
        XCTAssertEqual(rig.system.reported, [uuid])
        XCTAssertTrue(rig.system.ended.isEmpty)
        XCTAssertEqual(rig.model.engine.call?.phase, .ringing)
        XCTAssertEqual(rig.model.engine.call?.callerTitle, "Link")
    }

    /// The caller is opened with the push key (CryptoKit) before the report: CallKit gets a
    /// phone number handle, so a Focus that allows a contact lets the call ring.
    func testTheCallerInThePushIsReportedWithTheCall() async {
        let rig = ModelRig()
        await deliver(payload(caller: Fixtures.Caller.mobile), rig)
        XCTAssertEqual(rig.system.callers.first?.caller, DialingProfile.current.isDutch ? "06 1234 5678" : "+31612345678")
        XCTAssertEqual(rig.system.callers.first?.handle, "+31612345678")
        XCTAssertEqual(rig.model.engine.call?.number, "+31612345678")
    }

    /// Launched by the push: no index yet. The call is reported at once with the number
    /// (nothing slow before the report); the one number is then looked up off the main
    /// thread and CallKit gets the name.
    func testAContactsNameFollowsTheReport() async {
        let contacts = FakeContacts()
        let saved = DialingProfile.current.isDutch ? "06 12 34 56 78" : "+31 6 1234 5678"
        contacts.book = [ContactCard(id: "1", name: "Sanne Visser", phones: [ContactPhone(saved, label: "mobile")])]
        let rig = ModelRig(contacts: contacts)
        await deliver(payload(caller: Fixtures.Caller.mobile), rig)
        XCTAssertEqual(rig.system.callers.first?.caller, DialingProfile.current.isDutch ? "06 1234 5678" : "+31612345678")
        XCTAssertEqual(rig.system.callers.first?.handle, "+31612345678")
        await waitUntil(2, "the contact's name") { rig.system.updates.last?.caller == "Sanne Visser" }
        XCTAssertEqual(rig.system.updates.last?.handle, "+31612345678")
        XCTAssertEqual(rig.system.unreportedUpdates, 0)
        XCTAssertEqual(rig.model.engine.call?.callerTitle, "Sanne Visser")
    }

    /// An empty caller (withheld or unavailable, which the push can't tell apart) rings as
    /// "Unknown number" until the call service's view says which.
    func testAnEmptyCallerIsReportedAsUnknown() async {
        let rig = ModelRig()
        await deliver(payload(caller: Fixtures.Caller.withheld), rig)
        XCTAssertEqual(rig.system.callers.first?.caller, "Unknown number")
        XCTAssertNil(rig.system.callers.first?.handle)
    }

    /// A tampered caller, a push key this install doesn't have: "Link", as before push keys.
    func testACallerThatDoesntOpenRingsAsLink() async {
        let rig = ModelRig()
        await deliver(payload(caller: Fixtures.Caller.tampered), rig)
        XCTAssertEqual(rig.system.callers.first?.caller, "Link")
        XCTAssertNil(rig.system.callers.first?.handle)
        XCTAssertEqual(rig.model.engine.call?.phase, .ringing)

        var old = Fixtures.credentials
        old.pushKey = nil
        let noKey = ModelRig(credentials: old)
        await deliver(payload(caller: Fixtures.Caller.mobile), noKey)
        XCTAssertEqual(noKey.system.callers.first?.caller, "Link")
    }

    func testRepeatOfTheRingingCallIsReportedAgainAndNothingElse() async {
        let rig = ModelRig()
        await deliver(payload(), rig)
        rig.system.outcome = .alreadyExists
        await deliver(payload(), rig)
        XCTAssertEqual(rig.system.reported, [uuid, uuid])
        XCTAssertTrue(rig.system.ended.isEmpty)
        XCTAssertEqual(rig.model.engine.call?.phase, .ringing)
    }

    func testExpiredPushIsReportedAndEndedUnanswered() async {
        let rig = ModelRig()
        await deliver(payload(expiresIn: -5), rig)
        XCTAssertEqual(rig.system.ended.map(\.0), [uuid])
        XCTAssertEqual(rig.system.ended.map(\.1), [.unanswered])
        XCTAssertNil(rig.model.engine.call)
    }

    func testUnknownVersionIsReportedAndEnded() async {
        let rig = ModelRig()
        await deliver(payload(v: 2), rig)
        XCTAssertEqual(rig.system.reported, [uuid], "reported under the call id when there is one")
        XCTAssertEqual(rig.system.ended.map(\.1), [.failed])
    }

    func testGarbageIsReportedUnderSomeUUIDAndEnded() async {
        let rig = ModelRig()
        await deliver(["aps": ["alert": "hi"]], rig)
        XCTAssertEqual(rig.system.reported.count, 1)
        XCTAssertEqual(rig.system.ended.map(\.0), rig.system.reported)
        XCTAssertEqual(rig.system.ended.map(\.1), [.failed])
    }

    func testCallEndedKindIsReportedAndEnded() async {
        let rig = ModelRig()
        await deliver(payload(kind: "call.ended"), rig)
        XCTAssertEqual(rig.system.ended.map(\.1), [.failed])
    }

    /// After a restart, before the first unlock: the Keychain can't be read, so the call
    /// can't be followed; it's still reported (and ended).
    func testLockedCredentialsStillReport() async {
        let rig = ModelRig(locked: true)
        XCTAssertTrue(rig.model.credentialsLocked)
        await deliver(payload(), rig)
        XCTAssertEqual(rig.system.ended.map(\.1), [.failed])
        XCTAssertTrue(rig.model.credentialsLocked)
    }

    /// Locked at launch, unlocked by the time the push arrives (the notification hadn't
    /// reached the app yet): the credentials are read again and the call rings.
    func testCredentialsReadAgainWhenUnlockedSinceLaunch() async {
        let rig = ModelRig(locked: true)
        rig.store.locked = false
        await deliver(payload(), rig)
        XCTAssertFalse(rig.model.credentialsLocked)
        XCTAssertTrue(rig.system.ended.isEmpty)
        XCTAssertEqual(rig.model.engine.call?.phase, .ringing)
    }

    func testNotEnrolledStillReports() async {
        let rig = ModelRig(credentials: nil)
        await deliver(payload(), rig)
        XCTAssertEqual(rig.system.ended.map(\.1), [.failed])
    }

    /// Do Not Disturb or a block: nothing rings, the engine stops following the call.
    func testRefusedByCallKit() async {
        let rig = ModelRig()
        rig.system.outcome = .refused
        await deliver(payload(), rig)
        XCTAssertEqual(rig.model.engine.call?.phase, .ended)
        XCTAssertTrue(rig.system.ended.isEmpty, "a refused call isn't reported ended")
    }

    func testSecondCallWhileRingingIsReportedAndEnded() async {
        let rig = ModelRig()
        await deliver(payload(), rig)
        let other = "6b1e0c2d-3f4a-4b5c-8d6e-7f8091a2b3c4"
        await deliver(payload(other), rig)
        XCTAssertEqual(rig.system.ended.map(\.0), [UUID(uuidString: other)!])
        XCTAssertEqual(rig.model.engine.call?.callId, Fixtures.callId)
    }

    /// Launched before the first unlock: the model saw empty local state; once unlocked
    /// it reads it again, including the push dedupe list.
    func testLocalStateReadAgainAfterFirstUnlock() async {
        let local = MemoryLocalState()
        let rig = ModelRig(local: local)
        XCTAssertFalse(rig.model.onboarded)
        let seen = Date(timeIntervalSince1970: 1_796_936_705)
        local.onboarded = true
        local.recentsSeenUpTo = seen
        local.dedupe = [PushDedupe.key(callId: Fixtures.callId): rig.clock.now]
        rig.model.reloadLocalState()
        XCTAssertTrue(rig.model.onboarded)
        XCTAssertEqual(rig.model.recents.seenUpTo, seen)
        // A push for a call handled before is a repeat now: reported and ended at once.
        await deliver(payload(), rig)
        XCTAssertEqual(rig.system.ended.map(\.1), [.remoteEnded])
        XCTAssertNotNil(local.dedupe[PushDedupe.key(callId: Fixtures.callId)])
    }

    /// A screened push while the first ring still shows (the assistant's put-through came
    /// first): that ring ends quietly, as answered elsewhere, and the put-through rings as its
    /// own CallKit call, under the screened id.
    func testAScreenedPushDuringTheFirstRingRingsAsItsOwnCall() async {
        let rig = ModelRig()
        await deliver(payload(), rig)
        await deliver(Fixtures.push(screened: true), rig)
        XCTAssertEqual(rig.system.reported, [uuid, ScreenedRing.uuid(uuid)])
        XCTAssertEqual(rig.system.ended.map(\.0), [uuid])
        XCTAssertEqual(rig.system.ended.map(\.1), [.answeredElsewhere])
        XCTAssertEqual(rig.model.engine.call?.phase, .ringing)
        XCTAssertEqual(rig.model.engine.call?.screened, true)
    }

    /// A call the assistant puts through (contract 4.16) after the first ring ended rings under
    /// its own CallKit id, reported before the handler returns like every VoIP push.
    func testAScreenedPushAloneRingsUnderTheScreenedId() async {
        let rig = ModelRig()
        await deliver(Fixtures.push(screened: true), rig)
        XCTAssertEqual(rig.system.reported, [ScreenedRing.uuid(uuid)])
        XCTAssertTrue(rig.system.ended.isEmpty)
        XCTAssertEqual(rig.model.engine.call?.phase, .ringing)
        XCTAssertEqual(rig.model.engine.call?.screened, true)
    }

    func testStringKeys() {
        let mixed: [AnyHashable: Any] = ["v": 1, "call_id": "x", 7: "seven"]
        let keys = VoIPPushDelivery.stringKeys(mixed)
        XCTAssertEqual(Set(keys.keys), ["v", "call_id"])
    }
}
