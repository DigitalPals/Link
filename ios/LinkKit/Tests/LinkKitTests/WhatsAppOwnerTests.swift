import Foundation
import XCTest
@testable import LinkKit

/// Resume from Messages or a chat, and what WhatsApp offers in each of Link's states. Resume is
/// one change after its own check: it never unlocks Settings, says why it didn't resume where it
/// was tapped, and a check that answers after its place, the session or the foreground is gone
/// does nothing. Link WhatsApp, settings, unlink and lookups are asked for only where Link's
/// state allows them, and nothing kept goes while Link's WhatsApp is only unavailable. Every
/// answer comes from the shared fixtures or made-up values.
extension WhatsAppModelTests {
    static let away = #"{"error":{"code":"home_lan_only","message":"x"}}"#

    func paused(_ r: ModelRig) async {
        await linked(r, status: Self.status("paused"))
        XCTAssertEqual(r.model.whatsapp.connection, .paused)
    }

    func patches(_ r: ModelRig) -> [[String: Bool]] {
        r.transport.requests.filter { $0.method == "PATCH" }.compactMap { try? JSONSerialization.jsonObject(with: $0.body ?? Data()) as? [String: Bool] }
    }

    // MARK: Resume from Messages or a chat

    func testResumeFromMessagesAsksEveryTimeAndUnlocksNothing() async throws {
        let r = rig()
        await paused(r)
        let wa = r.model.whatsapp
        var checks = 0
        wa.ownerCheck = { _ in checks += 1; return .passed }
        r.transport.answer("PATCH /v1/whatsapp/settings", body: Self.status("connected"))
        wa.resume()
        XCTAssertTrue(wa.resuming)
        await r.settle()
        XCTAssertEqual(checks, 1)
        XCTAssertEqual(patches(r), [["paused": false]])
        XCTAssertEqual(wa.connection, .connected(syncing: false))
        XCTAssertFalse(wa.resuming)
        XCTAssertFalse(wa.unlocked, "the check was for this Resume only")

        // Paused again: the next Resume asks again, and so does Settings.
        r.model.whatsappChanged(try statusEvent(Self.status("paused")))
        r.transport.answer("PATCH /v1/whatsapp/settings", body: Self.status("connected"))
        wa.resume()
        await r.settle()
        XCTAssertEqual(checks, 2, "never reused")
        r.transport.answer("PATCH /v1/whatsapp/settings", body: Self.status("connected"))
        wa.setReadReceipts(false)
        await r.settle()
        XCTAssertEqual(checks, 3, "Settings asks for its own check")
        XCTAssertTrue(wa.unlocked, "Settings' own check holds for its visit")
    }

    func testResumeAwayFromHomeSaysWhyWhereItWasTapped() async throws {
        let r = rig()
        await paused(r)
        let wa = r.model.whatsapp
        r.transport.answer("PATCH /v1/whatsapp/settings", status: 403, body: Self.away)
        wa.resume()
        await r.settle()
        XCTAssertEqual(wa.resumeNote, PhonesRules.homeOnly)
        XCTAssertNil(wa.error, "Settings' own line is apart")
        XCTAssertFalse(wa.resuming)
        XCTAssertFalse(wa.unlocked)
        XCTAssertEqual(wa.connection, .paused)
        wa.endResume()
        XCTAssertNil(wa.resumeNote, "gone with the screen it was for")
    }

    func testResumeWithoutAScreenLockOrCancelledSendsNothing() async throws {
        let r = rig()
        await paused(r)
        let wa = r.model.whatsapp
        wa.ownerCheck = { _ in .noScreenLock }
        wa.resume()
        await r.settle()
        XCTAssertEqual(wa.resumeNote, WhatsAppText.setScreenLock)
        XCTAssertNil(wa.lockMessage, "Settings' own line is apart")
        wa.ownerCheck = { _ in .failed }
        wa.resume()
        await r.settle()
        XCTAssertEqual(wa.resumeNote, PhonesRules.checkFailed)
        wa.ownerCheck = { _ in .cancelled }
        wa.resume()
        await r.settle()
        XCTAssertNil(wa.resumeNote, "a cancel says nothing")
        XCTAssertEqual(patches(r), [])
        XCTAssertFalse(wa.resuming)
    }

    func testALateCheckDoesNothingOnceItsPlaceIsLeft() async throws {
        for leave in ["navigation", "still", "background", "phone locked", "settings left"] {
            let r = rig()
            await paused(r)
            let wa = r.model.whatsapp
            let gate = Gate()
            wa.ownerCheck = { _ in await gate.wait(); return .passed }
            var shown = true
            r.transport.answer("PATCH /v1/whatsapp/settings", body: Self.status("connected"))
            wa.resume(still: { shown })
            await yields()
            XCTAssertTrue(wa.resuming, leave)
            switch leave {
            case "navigation": wa.endResume()
            case "still": shown = false
            case "background": r.model.foreground(false)
            default: wa.lock()
            }
            gate.release()
            await r.settle()
            XCTAssertEqual(patches(r), [], "\(leave): nothing changed")
            XCTAssertFalse(wa.unlocked, leave)
            XCTAssertFalse(wa.resuming, leave)
            XCTAssertEqual(wa.connection, .paused, leave)
        }
    }

    func testALateCheckDoesNothingForAnotherAccountOrOnceResumedElsewhere() async throws {
        for change in ["another account", "resumed elsewhere", "unlinked", "signed out"] {
            let r = rig()
            await paused(r)
            let wa = r.model.whatsapp
            let gate = Gate()
            wa.ownerCheck = { _ in await gate.wait(); return .passed }
            wa.resume()
            await yields()
            r.transport.answer("GET /v1/whatsapp/chats", fixture: "whatsapp_chats_response.json")
            r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
            switch change {
            case "another account": r.model.whatsappChanged(try statusEvent(Self.status("paused", linkedAt: "2026-12-19T11:00:00Z")))
            case "resumed elsewhere": r.model.whatsappChanged(try statusEvent(Self.status("connected")))
            case "unlinked": r.model.whatsappChanged(try statusEvent(Self.status("unlinked")))
            default: wa.clear()
            }
            gate.release()
            await r.settle()
            XCTAssertEqual(patches(r), [], "\(change): nothing changed")
            XCTAssertFalse(wa.unlocked, change)
            XCTAssertFalse(wa.resuming, change)
        }
    }

    func testResumeOnlyWhilePausedAndNotBesideSettingsCheck() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        var checks = 0
        wa.ownerCheck = { _ in checks += 1; return .passed }
        wa.resume()
        await r.settle()
        XCTAssertEqual(checks, 0, "connected: nothing to resume")
        XCTAssertFalse(wa.resuming)

        r.model.whatsappChanged(try statusEvent(Self.status("paused")))
        let gate = Gate()
        wa.ownerCheck = { _ in checks += 1; await gate.wait(); return .passed }
        wa.resume()
        await yields()
        wa.setPaused(false)
        wa.startLinking()
        wa.askUnlink()
        wa.resume()
        await yields()
        XCTAssertEqual(checks, 1, "one check at a time")
        r.transport.answer("PATCH /v1/whatsapp/settings", body: Self.status("connected"))
        gate.release()
        await r.settle()
        XCTAssertEqual(patches(r), [["paused": false]], "once")
        XCTAssertFalse(wa.unlinkAsked)
    }

    // MARK: What each state offers

    func testUnavailableKeepsWhatWasReadAndOffersNoLinkActions() async throws {
        for state in ["unavailable", "migrating"] {
            let r = rig()
            await linked(r)
            let wa = r.model.whatsapp
            wa.setDraft("Still here", for: Self.anna)
            r.transport.answer("POST /v1/whatsapp/messages", status: 503, body: #"{"error":{"code":"whatsapp_unavailable","message":"x"}}"#)
            wa.setDraft("In doubt", for: Self.milo)
            wa.send(chatId: Self.milo)
            await r.settle()
            let chats = wa.chats.count
            let session = wa.session
            r.model.whatsappChanged(try statusEvent(Self.status(state)))
            XCTAssertEqual(wa.connection, .unavailable, "\(state): a state this app doesn't know reads as unavailable")
            XCTAssertEqual(wa.unusable?.title, "WhatsApp isn’t available")
            XCTAssertFalse(wa.canLink, state)
            XCTAssertEqual(wa.session, session, "\(state): the session goes on")
            XCTAssertEqual(wa.chats.count, chats, "\(state): the chats stay")
            XCTAssertEqual(wa.draft(Self.anna), "Still here")
            XCTAssertEqual(wa.pending.map(\.state), [.unsure], "\(state): the send in doubt stays")
            XCTAssertEqual(r.outbox.held.count, 1)

            let before = r.transport.requests.count
            wa.startLinking()
            wa.setPaused(true)
            wa.setReadReceipts(false)
            wa.askUnlink()
            wa.resume()
            wa.lookUpNumber("06 4567 8901")
            XCTAssertEqual(wa.send(chatId: Self.anna), .unavailable(WhatsAppText.banner(.unavailable)!))
            await r.settle()
            XCTAssertEqual(r.transport.requests.count, before, "\(state): nothing asked of Link")
            XCTAssertFalse(wa.unlocked)
            XCTAssertNil(wa.lookup("06 4567 8901"))
            XCTAssertEqual(wa.draft(Self.anna), "Still here", "the draft stays unsent")

            // Back: what was kept is read again, nothing is sent by itself.
            r.transport.answer("GET /v1/whatsapp/changes", body: Self.changes())
            r.transport.answer("GET /v1/whatsapp/sends/", fixture: "whatsapp_send_response_queued.json")
            r.model.whatsappChanged(try statusEvent(Self.status("connected")))
            await r.settle()
            XCTAssertEqual(wa.connection, .connected(syncing: false))
            XCTAssertEqual(count(r, "POST /v1/whatsapp/messages"), 1, "\(state): never sent again")
        }
    }

    func testLinkWhatsAppOnlyInStatesLinkLinksFrom() async throws {
        let expected: [(String, Bool)] = [
            ("unlinked", true), ("linking", true), ("account_mismatch", true), ("logged_out", true), ("unavailable", false), ("migrating", false),
            ("connected", false), ("connecting", false), ("disconnected", false), ("blocked", false), ("paused", false),
        ]
        for (state, canLink) in expected {
            let r = rig()
            await linked(r, status: Self.status(state))
            let wa = r.model.whatsapp
            XCTAssertEqual(wa.canLink, canLink, state)
            XCTAssertEqual(wa.unusable?.canLink ?? false, canLink, state)
            r.transport.answer("POST /v1/whatsapp/link", fixture: "whatsapp_link_code.json")
            let hold = Gate()
            wa.wait = { _ in await hold.wait() }
            wa.startLinking()
            await yields()
            XCTAssertEqual(count(r, "POST /v1/whatsapp/link"), canLink ? 1 : 0, state)
            wa.lock()
            hold.release()
            await r.settle()
        }
    }

    func testSettingsAndUnlinkOnlyWhereLinkCanChangeThem() async throws {
        for state in ["unlinked", "linking", "account_mismatch", "logged_out", "unavailable", "migrating"] {
            let r = rig()
            await linked(r, status: Self.status(state))
            let wa = r.model.whatsapp
            var checks = 0
            wa.ownerCheck = { _ in checks += 1; return .passed }
            wa.setPaused(true)
            wa.setPaused(false)
            wa.setReadReceipts(false)
            wa.resume()
            await r.settle()
            XCTAssertEqual(checks, 0, "\(state): no check for a change Link can't make")
            XCTAssertEqual(patches(r), [], state)
            wa.askUnlink()
            await r.settle()
            // Unlink clears what WhatsApp left of a removed link (contract 4.20: `logged_out`).
            XCTAssertEqual(wa.unlinkAsked, state == "logged_out", state)
        }
    }

    func testASettingsCheckThatAnswersOnceLinkCantChangeItChangesNothing() async throws {
        let r = rig()
        await linked(r)
        let wa = r.model.whatsapp
        let gate = Gate()
        wa.ownerCheck = { _ in await gate.wait(); return .passed }
        wa.setPaused(true)
        await yields()
        // The session goes on (nothing says the account changed), but Link can't change it now.
        r.model.whatsappChanged(try statusEvent(Self.status("unavailable")))
        gate.release()
        await r.settle()
        XCTAssertEqual(patches(r), [])
        XCTAssertFalse(wa.busy)
    }

    func testAnotherAccountsLinkHeldOnLinkStopsLinkWhatsApp() async throws {
        let r = rig()
        await linked(r, status: Self.status("account_mismatch"))
        let wa = r.model.whatsapp
        XCTAssertEqual(wa.unusable?.title, "Another account scanned the code")
        XCTAssertTrue(wa.canLink, "a refused scan: scan again with your primary phone")
        r.transport.answer("POST /v1/whatsapp/link", status: 409, body: #"{"error":{"code":"whatsapp_already_linked","message":"x"}}"#)
        r.transport.answer("GET /v1/whatsapp/status", body: Self.status("account_mismatch"))
        wa.startLinking()
        await r.settle()
        XCTAssertTrue(wa.mismatchHeld)
        XCTAssertFalse(wa.canLink, "Link holds that account: no code until it's looked at")
        XCTAssertNil(wa.error, "the screen's own words say why, once")
        XCTAssertEqual(wa.unusable?.title, "Link holds another WhatsApp account")
        XCTAssertNil(wa.linkCode)
        wa.startLinking()
        await r.settle()
        XCTAssertEqual(count(r, "POST /v1/whatsapp/link"), 1, "not asked again")

        r.model.whatsappChanged(try statusEvent(Self.status("unlinked")))
        XCTAssertFalse(wa.mismatchHeld, "cleared on the server: Link WhatsApp again")
        XCTAssertTrue(wa.canLink)
    }

    func testTheWordsForEachState() throws {
        func unusable(_ state: String) throws -> WhatsAppUnusable? {
            let s = try LinkJSON.decode(WhatsAppStatus.self, from: Data(Self.status(state).utf8))
            return WhatsAppText.unusable(s, connection: WhatsAppText.connection(status: s, absent: false, unreachable: false))
        }
        XCTAssertEqual(try unusable("unlinked")?.title, WhatsAppText.notLinkedTitle)
        XCTAssertEqual(WhatsAppText.linkWhatsApp, "Link WhatsApp")
        XCTAssertEqual(WhatsAppText.scanTitle, "Scan with your primary phone")
        XCTAssertEqual(WhatsAppText.scanSteps.first, "On your primary phone, open WhatsApp and go to Linked devices.")
        XCTAssertEqual(WhatsAppText.cap(.connected(syncing: false)).text, "WhatsApp · linked to your primary phone")
        XCTAssertEqual(WhatsAppText.fromPrimaryPhone, "From your primary phone")
        for state in ["unlinked", "linking", "logged_out", "account_mismatch"] {
            XCTAssertTrue(try XCTUnwrap(unusable(state)).body.contains("your primary phone"), state)
        }
        XCTAssertEqual(try unusable("linking")?.hero, "Linking")
        XCTAssertEqual(try unusable("logged_out")?.title, "WhatsApp removed Link")
        XCTAssertEqual(try unusable("unavailable")?.hero, "Not available")
        XCTAssertEqual(try unusable("something_new")?.hero, "Not available")
        for linked in ["connected", "connecting", "disconnected", "blocked", "paused"] {
            XCTAssertNil(try unusable(linked), linked)
        }
        XCTAssertNil(WhatsAppText.unusable(nil, connection: .unreachable), "no answer: nothing is said about the state")
        XCTAssertNil(WhatsAppText.header(.notLinked), "the card says it")
        XCTAssertEqual(WhatsAppText.header(.unavailable)?.warn, true)
        XCTAssertEqual(WhatsAppText.stateWord(.unavailable), "Not available")
        XCTAssertFalse(WhatsAppConnection.unavailable.linked)
        XCTAssertFalse(WhatsAppConnection.unavailable.canSend)
    }
}
