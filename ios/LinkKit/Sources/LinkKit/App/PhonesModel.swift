import Foundation
import Observation

/// Whether Link has a PIN for new phones, as `GET /v1/pairing` said while Phones was open.
public enum PairingPinStatus: Sendable, Equatable {
    /// Not read yet, or an answer this build doesn't understand.
    case unknown
    /// A PIN is set: new phones join with it, and Add a phone's codes are hidden.
    case set
    /// No PIN: one can be set here.
    case notSet
    /// An older Link without PINs (`404`): codes only.
    case older
    /// Away from home (`403 home_lan_only`): the PIN is managed on the home Wi-Fi only.
    case homeOnly
    /// Link didn't answer.
    case unreachable
}

/// Settings › Phones › PIN: set a PIN, or change it with the current one. The digits stay in
/// `PhonesModel` (memory only, never logged); this is what the sheet shows.
public struct PinChangeState: Sendable, Equatable {
    public enum Step: Sendable, Equatable {
        /// The PIN Link has now (changing only).
        case current
        /// The new PIN, then again.
        case new, again
        /// Saved.
        case done
    }

    public var step: Step
    /// A PIN was set before: the sheet says Change, not Set.
    public var changing: Bool
    /// Digits typed on this step (the dots).
    public var digits = 0
    public var busy = false
    public var error: String?

    public init(step: Step, changing: Bool, digits: Int = 0, busy: Bool = false, error: String? = nil) {
        self.step = step
        self.changing = changing
        self.digits = digits
        self.busy = busy
        self.error = error
    }
}

/// Settings › Phones (contract 4.13, docs/server-settings.md B): the enrolled phones, renamed,
/// disabled or enabled, removed, and a code made to add one.
///
/// Shut until the person passes the check (`OwnerCheck`): a fingerprint, face or the phone's
/// passcode; a phone without a screen lock can't open it. Access ends when the app goes to the
/// background or the phone locks (`lock()`): the list and any code are forgotten. The code is
/// held here only, never stored or logged, and only until it is closed or access ends. The
/// phone asking can't be disabled or removed here (Link answers `409 device_self` anyway).
@MainActor
@Observable
public final class PhonesModel {
    /// The check passed and access hasn't ended since.
    public private(set) var unlocked = false
    /// The check is on screen.
    public private(set) var checking = false
    /// Why Phones is shut ("Set a screen lock to manage phones"); nil when there's nothing to say.
    public private(set) var lockMessage: String?

    /// Link's list; nil before its first answer since access began.
    public private(set) var phones: [PhoneView]?
    /// 404: an older Link without phones.
    public private(set) var notFound = false
    public private(set) var loading = false
    /// Why the last read failed (the last list stays).
    public private(set) var loadError: String?
    /// The phone a change is on its way for: its controls are off.
    public private(set) var busy: String?
    /// Why the last change didn't happen; cleared by the next one.
    public private(set) var error: String?

    /// The code made on this phone, until it is closed or access ends. Memory only.
    public private(set) var code: EnrollmentCodeResponse?
    /// When `code` runs out, on this phone's clock (`PhonesRules.codeExpiresAt`).
    public private(set) var codeExpiresAt: Date?
    public private(set) var makingCode = false
    /// Why the code couldn't be made ("Only on home Wi-Fi…").
    public private(set) var codeError: String?

    /// Link's PIN for new phones (read with the list).
    public private(set) var pin: PairingPinStatus = .unknown
    /// The PIN sheet while it is open.
    public private(set) var pinChange: PinChangeState?
    /// Add a phone's codes are offered: not once a PIN is set (new phones join with it).
    public var codesOffered: Bool { pin != .set }
    /// A PIN can be set or changed here now.
    public var pinEditable: Bool { pin == .set || pin == .notSet }

    @ObservationIgnored var api: @MainActor () -> LinkAPI? = { nil }
    @ObservationIgnored var onUnauthorized: @MainActor () -> Void = {}
    /// Waits before Link is asked again (busy with another PIN); tests make it instant.
    @ObservationIgnored public var wait: @Sendable (TimeInterval) async -> Void = { try? await Task.sleep(nanoseconds: UInt64($0 * 1e9)) }
    /// The phone's own check. Until the app sets it, Phones stays shut (fails closed).
    @ObservationIgnored public var ownerCheck: @MainActor (String) async -> OwnerCheck = { _ in .noScreenLock }
    @ObservationIgnored private let log: LinkLogger
    @ObservationIgnored private let now: @MainActor () -> Date
    /// Bumped when access ends and at sign-out: a late answer is dropped.
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var tasks: [UUID: Task<Void, Never>] = [:]
    /// The PIN typed on the sheet's steps: memory only, overwritten when done or closed.
    @ObservationIgnored private var currentEntry = PinEntry()
    @ObservationIgnored private var newEntry = PinEntry()
    @ObservationIgnored private var againEntry = PinEntry()
    /// A read is on its way: another waits for it instead of racing it.
    @ObservationIgnored private var reading = false
    /// Asked for while a read was on its way (a notice, a change that landed): that read's
    /// answer may be older than the change, so it is dropped and the list read once more.
    @ObservationIgnored private var readAgain = false

    public init(log: @escaping LinkLogger = { _ in }, now: @escaping @MainActor () -> Date = { Date() }) {
        self.log = log
        self.now = now
    }

    // MARK: Access

    /// Phones was asked for: the check, then the list. Already open: the list again.
    public func unlock() async {
        if unlocked {
            await reload()
            return
        }
        guard !checking else { return }
        checking = true
        lockMessage = nil
        let gen = generation
        let answer = await ownerCheck(PhonesRules.checkReason)
        // Access ended (background, lock, sign-out) while the check was on screen.
        guard gen == generation else { return }
        checking = false
        guard answer == .passed else {
            lockMessage = PhonesRules.message(answer)
            log("phones check not passed (\(answer))")
            return
        }
        unlocked = true
        await reload()
    }

    /// Access ends: the app went to the background or the phone locked. The list, the code and
    /// any answer on its way are dropped; Phones asks again next time.
    public func lock() {
        guard unlocked || checking || code != nil || phones != nil else { return }
        reset()
        if unlocked { log("phones locked") }
        unlocked = false
        checking = false
        lockMessage = nil
    }

    private func reset() {
        generation += 1
        reading = false
        readAgain = false
        for t in tasks.values { t.cancel() }
        tasks = [:]
        phones = nil
        loading = false
        loadError = nil
        busy = nil
        error = nil
        code = nil
        codeExpiresAt = nil
        makingCode = false
        codeError = nil
        pin = .unknown
        clearPinEntries()
        pinChange = nil
    }

    // MARK: Reading

    /// Reads the list. One read at a time: asked for while one is on its way, it reads once more
    /// after it, and the answer that was on its way is dropped (it may predate a change).
    public func reload() async {
        guard unlocked, api() != nil else { return }
        if reading {
            readAgain = true
            return
        }
        reading = true
        let gen = generation
        loading = true
        repeat {
            readAgain = false
            await read(gen)
        } while readAgain && gen == generation
        guard gen == generation else { return }
        reading = false
        loading = false
    }

    private func read(_ gen: Int) async {
        guard let api = api() else { return }
        do {
            let answer = try await api.devices()
            // Access ended, or the list changed while the answer was on its way: read again.
            guard gen == generation, !readAgain else { return }
            phones = answer.devices
            notFound = false
            loadError = nil
            await readPin()
        } catch {
            guard gen == generation else { return }
            if let e = error as? APIError, e.httpStatus == 401 { return onUnauthorized() }
            guard !readAgain else { return }
            if let e = error as? APIError {
                if e.httpStatus == 404 {
                    notFound = true
                    phones = nil
                    loadError = nil
                    return
                }
                log("phones read failed status=\(e.httpStatus) code=\(e.code)")
                loadError = e.code == "device_disabled" ? PhonesRules.paused : e.httpStatus >= 500 ? PhonesRules.serverProblem : PhonesRules.readRefused
            } else if !(error is CancellationError) {
                loadError = PhonesRules.unreachable
            }
        }
    }

    /// Phones is on screen: whether Link has a PIN for new phones (`GET /v1/pairing`, without
    /// the token, over the enrolled key). Refresh with every successful list read, including retries and notices.
    func readPin() async {
        guard unlocked, let api = api() else { return }
        let gen = generation
        do {
            let status = try await api.pairing(timeout: 8)
            guard gen == generation, !readAgain else { return }
            switch status.modeValue {
            case .join:
                pin = .set
                closeCode()
            case .setup, .locked: pin = .notSet
            case nil: pin = .unknown
            }
        } catch {
            guard gen == generation, !readAgain else { return }
            if let e = error as? APIError {
                pin = e.httpStatus == 404 ? .older : e.code == "home_lan_only" ? .homeOnly : .unknown
            } else if !(error is CancellationError) {
                pin = .unreachable
            }
        }
    }

    /// The phones changed (a notice, the event stream): read again while Phones is open.
    public func changed() {
        guard unlocked else { return }
        spawn { await self.reload() }
    }

    // MARK: Changing

    private func phone(_ id: String) -> PhoneView? { phones?.first { $0.deviceId == id } }

    /// Renames a phone. Returns why it can't (and sets `error`), or nil.
    @discardableResult
    public func rename(_ id: String, to raw: String) -> String? {
        guard let name = PhonesRules.name(raw) else { return refuse(PhonesRules.badName) }
        guard let p = phone(id), p.name != name else { return nil }
        return update(id, DeviceUpdateRequest(name: name), what: "rename")
    }

    /// Disables or enables a phone; never the one asking.
    @discardableResult
    public func setEnabled(_ id: String, _ on: Bool) -> String? {
        guard let p = phone(id) else { return nil }
        if p.thisDevice, !on { return refuse(PhonesRules.thisPhone) }
        guard p.enabled != on else { return nil }
        return update(id, DeviceUpdateRequest(enabled: on), what: on ? "enable" : "disable")
    }

    private func update(_ id: String, _ request: DeviceUpdateRequest, what: String) -> String? {
        guard unlocked, busy == nil, let api = api() else { return nil }
        error = nil
        busy = id
        let gen = generation
        spawn {
            do {
                let answer = try await api.updateDevice(id, request)
                guard gen == self.generation else { return }
                self.log("phone changed (\(what)) device=\(id)")
                if let i = self.phones?.firstIndex(where: { $0.deviceId == id }) { self.phones?[i] = answer }
                self.landed()
            } catch {
                guard gen == self.generation else { return }
                self.failed(error, what: what)
            }
            if gen == self.generation { self.busy = nil }
        }
        return nil
    }

    /// Removes a phone (after the screen's confirm); never the one asking.
    @discardableResult
    public func remove(_ id: String) -> String? {
        guard let p = phone(id) else { return nil }
        if p.thisDevice { return refuse(PhonesRules.thisPhone) }
        guard unlocked, busy == nil, let api = api() else { return nil }
        error = nil
        busy = id
        let gen = generation
        spawn {
            do {
                try await api.revokeDevice(id)
                guard gen == self.generation else { return }
                self.log("phone removed device=\(id)")
                self.phones?.removeAll { $0.deviceId == id }
                self.landed()
            } catch {
                guard gen == self.generation else { return }
                self.failed(error, what: "remove")
            }
            if gen == self.generation { self.busy = nil }
        }
        return nil
    }

    /// A change landed: a read on its way may carry the list from before it, so it is dropped
    /// and the list read again after it.
    private func landed() {
        if reading { readAgain = true }
    }

    private func failed(_ failure: Error, what: String) {
        guard let e = failure as? APIError else {
            if !(failure is CancellationError) { error = PhonesRules.unreachable }
            return
        }
        if e.httpStatus == 401 { return onUnauthorized() }
        log("phone change refused (\(what)) status=\(e.httpStatus) code=\(e.code)\(e.field.map { " field=\($0)" } ?? "")")
        error = PhonesRules.message(e)
        // Gone already (another phone removed it), or a list that changed: read it again.
        if e.code == "not_found" || e.code == "device_limit_reached" { spawn { await self.reload() } }
    }

    private func refuse(_ message: String) -> String {
        error = message
        return message
    }

    // MARK: Adding a phone

    /// Asks Link for a code to add a phone with this name (home Wi-Fi only). Returns why it
    /// can't (and sets `codeError`), or nil.
    @discardableResult
    public func makeCode(name raw: String) -> String? {
        guard let name = PhonesRules.name(raw) else {
            codeError = PhonesRules.badName
            return PhonesRules.badName
        }
        guard unlocked, codesOffered, !makingCode, let api = api() else { return nil }
        codeError = nil
        makingCode = true
        let gen = generation
        spawn {
            do {
                let answer = try await api.createEnrollmentCode(EnrollmentCodeRequest(deviceName: name))
                guard gen == self.generation else { return }
                guard self.codesOffered else {
                    self.makingCode = false
                    return
                }
                // Never the code itself in the log.
                self.log("enrollment code made")
                self.code = answer.code
                self.codeExpiresAt = PhonesRules.codeExpiresAt(answer.code.expiresAt, answeredAt: self.now(), serverDate: answer.date)
            } catch {
                guard gen == self.generation else { return }
                if let e = error as? APIError {
                    if e.httpStatus == 401 { return self.onUnauthorized() }
                    self.log("enrollment code refused status=\(e.httpStatus) code=\(e.code)")
                    self.codeError = e.httpStatus == 404 ? PhonesRules.newer : PhonesRules.codeMessage(e)
                } else if !(error is CancellationError) {
                    self.codeError = PhonesRules.unreachable
                }
            }
            if gen == self.generation { self.makingCode = false }
        }
        return nil
    }

    /// The code was closed: it is forgotten here (it still works on Link until used or expired).
    public func closeCode() {
        code = nil
        codeExpiresAt = nil
        codeError = nil
    }

    /// The person saw the error.
    public func dismissError() {
        error = nil
    }

    // MARK: The PIN for new phones

    /// Set PIN or Change PIN: changing asks for the current PIN first.
    public func startPinChange() {
        guard unlocked, pinEditable, pinChange == nil else { return }
        clearPinEntries()
        pinChange = PinChangeState(step: pin == .set ? .current : .new, changing: pin == .set)
    }

    public func pinType(_ c: Character) {
        guard var p = pinChange, !p.busy, p.step != .done else { return }
        let added: Bool
        switch p.step {
        case .current: added = currentEntry.type(c)
        case .new: added = newEntry.type(c)
        case .again: added = againEntry.type(c)
        case .done: return
        }
        guard added else { return }
        p.error = nil
        p.digits += 1
        pinChange = p
        guard p.digits == PinEntry.length else { return }
        switch p.step {
        case .current:
            p.step = .new
            p.digits = 0
            pinChange = p
        case .new:
            p.step = .again
            p.digits = 0
            pinChange = p
        case .again:
            if againEntry == newEntry {
                savePin()
            } else {
                newEntry.clear()
                againEntry.clear()
                p.step = .new
                p.digits = 0
                p.error = PairingText.noMatchNew
                pinChange = p
            }
        case .done:
            break
        }
    }

    public func pinDelete() {
        guard var p = pinChange, !p.busy, p.digits > 0 else { return }
        switch p.step {
        case .current: currentEntry.delete()
        case .new: newEntry.delete()
        case .again: againEntry.delete()
        case .done: return
        }
        p.digits -= 1
        pinChange = p
    }

    /// The sheet closed (Cancel, Done, swiped away): the digits are forgotten.
    public func closePinChange() {
        guard pinChange?.busy != true else { return }
        clearPinEntries()
        pinChange = nil
    }

    private func savePin() {
        guard var p = pinChange, let api = api() else { return }
        let request = PairingPinRequest(pin: newEntry.value, currentPin: p.changing ? currentEntry.value : nil)
        p.busy = true
        pinChange = p
        let gen = generation
        spawn {
            do {
                do {
                    try await api.setPairingPin(request)
                } catch let e as APIError where PairingText.isBusy(e) {
                    // Busy with another PIN: Link asks for a second's wait; once.
                    await self.wait(1)
                    guard gen == self.generation else { return }
                    try await api.setPairingPin(request)
                }
                guard gen == self.generation else { return }
                self.log(p.changing ? "pairing pin changed" : "pairing pin set")
                self.clearPinEntries()
                self.pin = .set
                self.closeCode()
                self.landed()
                self.pinChange = PinChangeState(step: .done, changing: p.changing)
            } catch {
                guard gen == self.generation else { return }
                await self.pinFailed(error, changing: p.changing, gen: gen)
            }
        }
    }

    private func pinFailed(_ failure: Error, changing: Bool, gen: Int) async {
        clearPinEntries()
        var next = PinChangeState(step: changing ? .current : .new, changing: changing)
        guard let e = failure as? APIError else {
            if failure is CancellationError { return }
            next.error = PhonesRules.unreachable
            pinChange = next
            return
        }
        if e.httpStatus == 401 { return onUnauthorized() }
        log("pairing pin refused status=\(e.httpStatus) code=\(e.code)\(e.field.map { " field=\($0)" } ?? "")")
        if e.httpStatus == 404 {
            // An older Link: codes only.
            pin = .older
            pinChange = nil
            return
        }
        switch e.code {
        case "device_disabled":
            pinChange = nil
            pin = .unknown
            error = PhonesRules.paused
            return
        case "home_lan_only", "rate_limited", "invalid_field": next.error = PairingText.problem(e)
        default:
            if e.httpStatus == 429 || e.httpStatus == 422 {
                next.error = PairingText.problem(e)
            } else if e.httpStatus == 403 {
                if changing {
                    next.error = PairingText.wrongCurrent
                } else {
                    // Set on another phone meanwhile: the current PIN is needed now.
                    if let api = api(), let mode = try? await api.pairing(timeout: 8).modeValue {
                        guard gen == generation else { return }
                        if mode == .join {
                            pin = .set
                            next = PinChangeState(step: .current, changing: true, error: PairingText.setMeanwhile)
                            pinChange = next
                            return
                        }
                    }
                    guard gen == generation else { return }
                    next.error = PhonesRules.changeRefused
                }
            } else {
                next.error = e.httpStatus >= 500 ? PhonesRules.serverProblem : PhonesRules.changeRefused
            }
        }
        pinChange = next
    }

    private func clearPinEntries() {
        currentEntry.clear()
        newEntry.clear()
        againEntry.clear()
    }

    // MARK: Account

    /// Sign-out: everything goes, and an older Link is asked again next time.
    func clear() {
        lock()
        reset()
        notFound = false
        lockMessage = nil
    }

    // MARK: Plumbing

    private func spawn(_ work: @escaping @MainActor () async -> Void) {
        let id = UUID()
        tasks[id] = Task { @MainActor [weak self] in
            await work()
            self?.tasks[id] = nil
        }
    }

    /// Waits for every request this model started (tests).
    public func settle() async {
        for _ in 0..<50 {
            for _ in 0..<10 { await Task.yield() }
            let pending = Array(tasks.values)
            if pending.isEmpty { return }
            for t in pending { await t.value }
        }
    }
}
