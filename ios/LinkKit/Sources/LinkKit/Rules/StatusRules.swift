import Foundation

/// The line alerts' words (contract.LineAlertText): the APNs alert brings them, and the
/// Status screen shows the issues that are down in the same words.
public enum LineIssueText {
    /// contract.AllLineIssues, in the same order.
    public static let issues = ["trunk_unregistered", "asterisk_unreachable", "sms_unavailable", "gateway_no_service"]

    /// Title and body for `issue` going `down` or `restored`; nil for one this app doesn't know.
    public static func text(_ issue: String, _ status: String) -> (title: String, body: String)? {
        switch (status, issue) {
        case ("down", "trunk_unregistered"):
            ("Calls can't reach you", "The Gateway isn't connected to Link for calls. Calls to your mobile number won't ring your phones.")
        case ("down", "asterisk_unreachable"):
            ("Calls can't reach you", "The call service lost Asterisk. Calls won't ring your phones.")
        case ("down", "sms_unavailable"):
            ("Texts aren't working", "Link can't send or receive texts through the Pixel.")
        case ("down", "gateway_no_service"):
            ("Calls can't reach you", "The Pixel has no mobile signal. Calls to your number go to voicemail.")
        case ("restored", "trunk_unregistered"):
            ("Pixel reconnected for calls", "The Pixel is connected to Link for calls again.")
        case ("restored", "asterisk_unreachable"):
            ("Asterisk reconnected", "The call service reaches Asterisk again.")
        case ("restored", "sms_unavailable"):
            ("Texts work again", "Link can send and receive texts again.")
        case ("restored", "gateway_no_service"):
            ("Mobile signal restored", "The Pixel has mobile signal again.")
        default:
            nil
        }
    }
}

/// The Status screen and the signal bars in the lists' toolbars (contract 4.11): what
/// `GET /v1/status` means, in words and colours. Green is fine, amber needs a look, red
/// means calls or texts can't get through, grey is not known. The same rules as Android's.
public enum StatusRules {
    /// `GET /v1/status` every 5 s while the Status screen shows.
    public static let pollSeconds: TimeInterval = 5
    /// The bars in the lists' toolbars: every 30 s while a list shows.
    public static let barsPollSeconds: TimeInterval = 30
    /// An answer older than this is stale: the bars dim and the screen says when it last heard.
    public static let staleSeconds: TimeInterval = 2 * barsPollSeconds + 15
    /// One history bucket, and how many make the 24-hour strip.
    public static let bucketSeconds: TimeInterval = 300
    public static let slots = 288
    /// Above this the Pixel's battery is warm enough to slow it down.
    public static let hotDeciC = 450

    public enum Tone: Sendable, Equatable { case good, warn, bad, none }

    /// A line of a section: its title, value and colour.
    public struct Row: Sendable, Equatable {
        public var title: String
        public var value: String
        public var tone: Tone

        public init(_ title: String, _ value: String, _ tone: Tone = .none) {
            self.title = title
            self.value = value
            self.tone = tone
        }
    }

    /// The toolbar's signal: `bars` of 4, a `label` such as 5G, crossed out for no service,
    /// dimmed when not current.
    public struct Bars: Sendable, Equatable {
        public var bars: Int
        public var label: String?
        public var noService: Bool
        public var dim: Bool

        public init(bars: Int, label: String?, noService: Bool, dim: Bool) {
            self.bars = bars
            self.label = label
            self.noService = noService
            self.dim = dim
        }

        /// What VoiceOver reads.
        public var description: String {
            if noService { return "Pixel: no mobile service" }
            if label == nil, bars == 0, dim { return "Pixel signal not known" }
            return "Pixel signal: \(bars) of 4 bars" + (label.map { ", \($0)" } ?? "") + (dim ? ", not current" : "")
        }
    }

    /// The toolbar's signal, or nil to hide it: no Gateway paired. Without a fresh sample
    /// the bars show empty and dimmed; `stale` dims the last ones.
    public static func bars(_ gateway: GatewayHealth?, stale: Bool) -> Bars? {
        guard let gateway, gateway.stateValue.paired else { return nil }
        guard let radio = gateway.radio else { return Bars(bars: 0, label: nil, noService: false, dim: true) }
        let noService = radio.serviceValue != .inService
        return Bars(
            bars: noService ? 0 : min(max(radio.level, 0), GatewayRadio.maxLevel),
            label: noService ? nil : shortName(radio.ratValue),
            noService: noService,
            dim: stale || !gateway.online
        )
    }

    /// The label beside the bars: 5G (also on 4G), 4G, 3G, 2G; nil for none or unknown.
    public static func shortName(_ rat: RadioTech) -> String? {
        switch rat {
        case .nr, .nrNsa: "5G"
        case .lte: "4G"
        case .umts: "3G"
        case .gsm: "2G"
        case .none, .unknown: nil
        }
    }

    public static func networkName(_ rat: RadioTech) -> String {
        switch rat {
        case .nr: "5G"
        case .nrNsa: "5G with 4G"
        case .lte: "4G"
        case .umts: "3G"
        case .gsm: "2G"
        case .none: "No network"
        case .unknown: "Not known"
        }
    }

    private static func strength(_ level: Int) -> String {
        switch level {
        case ...0: "No signal"
        case 1: "Weak signal"
        case 2: "Fair signal"
        case 3: "Good signal"
        default: "Excellent signal"
        }
    }

    /// Mobile line's headline: "Good signal · 4G", "No service", or why it isn't known.
    public static func mobile(_ gateway: GatewayHealth) -> Row {
        let title = "Mobile line"
        guard gateway.stateValue.paired else { return Row(title, "No Gateway paired", .bad) }
        guard let radio = gateway.radio else {
            return Row(title, gateway.online ? "Not reported. Update Link Gateway on the Pixel." : "Not known while the Pixel is offline")
        }
        switch radio.serviceValue {
        case .out: return Row(title, "No service", .bad)
        case .emergency: return Row(title, "Emergency calls only", .bad)
        case .off: return Row(title, "Mobile radio off", .bad)
        case .unknown: return Row(title, "Service not known", .warn)
        case .inService:
            let text = strength(radio.level) + " · " + networkName(radio.ratValue) + (radio.roaming ? " · Roaming" : "")
            return Row(title, text, radio.level <= 1 || radio.roaming ? .warn : .good)
        }
    }

    /// The numbers behind the bars, each kept on one line: "RSRP −98 dBm · RSRQ −11 dB ·
    /// SINR 9 dB"; nil when Android gave none.
    public static func details(_ radio: GatewayRadio?) -> String? {
        guard let radio else { return nil }
        let parts = [
            radio.rsrp.map { "RSRP\u{a0}\(signed($0))\u{a0}dBm" },
            radio.rsrq.map { "RSRQ\u{a0}\(signed($0))\u{a0}dB" },
            radio.sinr.map { "SINR\u{a0}\(signed($0))\u{a0}dB" },
        ].compactMap { $0 }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    /// A real minus sign.
    static func signed(_ n: Int) -> String { n < 0 ? "\u{2212}\(-n)" : "\(n)" }

    /// The 24-hour strip: `slots` five-minute slots ending at `serverNow`, oldest first. Nil
    /// where Link has no sample; red for no service, amber for one bar or none, else green.
    public static func strip(_ history: [GatewayRadioBucket], serverNow: Date) -> [Tone?] {
        var out = [Tone?](repeating: nil, count: slots)
        let now = Int64(serverNow.timeIntervalSince1970.rounded(.down))
        let bucket = Int64(bucketSeconds)
        let end = now - ((now % bucket) + bucket) % bucket
        let start = end - Int64(slots - 1) * bucket
        for b in history {
            guard let at = Timestamp.parse(b.at).map({ Int64($0.timeIntervalSince1970.rounded(.down)) }), at >= start else { continue }
            let i = Int((at - start) / bucket)
            guard i < slots else { continue }
            out[i] = b.noService ? .bad : (b.low <= 1 ? .warn : .good)
        }
        return out
    }

    /// Under the strip: how much of the last 24 hours had no service. When the history starts
    /// later than the strip, it says since when: "In service since 13:07", "No service for
    /// 10 minutes since yesterday 21:40".
    public static func stripSummary(_ history: [GatewayRadioBucket], serverNow: Date, timeZone: TimeZone) -> String {
        if history.isEmpty { return "No history yet. Link keeps the last 24 hours." }
        let gaps = history.filter(\.noService).count
        let head = gaps == 0 ? "In service" : "No service for \(gaps * Int(bucketSeconds / 60)) minutes"
        let now = Int64(serverNow.timeIntervalSince1970.rounded(.down))
        let bucket = Int64(bucketSeconds)
        let stripStart = now - ((now % bucket) + bucket) % bucket - Int64(slots - 1) * bucket
        guard let oldest = Timestamp.parse(history[0].at),
              Int64(oldest.timeIntervalSince1970.rounded(.down)) > stripStart else {
            return gaps == 0 ? "\(head) the whole time" : head
        }
        return "\(head) \(since(oldest, serverNow: serverNow, timeZone: timeZone))"
    }

    /// The Pixel: online, or when it was last seen.
    public static func connection(_ gateway: GatewayHealth, serverNow: Date, timeZone: TimeZone) -> Row {
        guard gateway.stateValue.paired else { return Row("Connection", "No Gateway paired", .bad) }
        if gateway.online { return Row("Connection", "Online", .good) }
        return Row("Connection", "Offline · last seen " + lastSeen(gateway.lastSeenAt, serverNow: serverNow, timeZone: timeZone), .bad)
    }

    /// "just now", "25 s ago", "13:56 · 8 min ago", "yesterday 22:10", "3 Dec 22:10".
    public static func lastSeen(_ iso: String?, serverNow: Date, timeZone: TimeZone) -> String {
        guard let at = Timestamp.parse(iso) else { return "not since Link started" }
        let age = Int(serverNow.timeIntervalSince(at))
        if age < 10 { return "just now" }
        if age < 60 { return "\(age) s ago" }
        let clock = format(at, "HH:mm", timeZone)
        switch day(at, relativeTo: serverNow, timeZone) {
        case 0: return age < 3600 ? "\(clock) · \(age / 60) min ago" : "\(clock) · \(age / 3600) h ago"
        case -1: return "yesterday \(clock)"
        default: return format(at, "d MMM HH:mm", timeZone)
        }
    }

    /// When Link started: "since 21:00", "since yesterday 21:00", "since 3 Dec 21:00".
    public static func upSince(_ server: ServerHealth, serverNow: Date, timeZone: TimeZone) -> String {
        guard let at = Timestamp.parse(server.startedAt) else { return "start not known" }
        return since(at, serverNow: serverNow, timeZone: timeZone)
    }

    /// "since 21:00", "since yesterday 21:00", "since 3 Dec 21:00".
    static func since(_ at: Date, serverNow: Date, timeZone: TimeZone) -> String {
        let clock = format(at, "HH:mm", timeZone)
        switch day(at, relativeTo: serverNow, timeZone) {
        case 0: return "since \(clock)"
        case -1: return "since yesterday \(clock)"
        default: return "since " + format(at, "d MMM HH:mm", timeZone)
        }
    }

    /// Calls or texts through the Pixel.
    public static func route(_ title: String, _ state: GatewayRoute) -> Row {
        switch state {
        case .ready: Row(title, "Ready", .good)
        case .off: Row(title, "Off")
        case .notReady: Row(title, "Not ready", .warn)
        case .offline: Row(title, "Offline", .bad)
        case .unavailable, .unknown: Row(title, "Unavailable")
        }
    }

    public static func battery(_ b: GatewayBattery?) -> Row {
        guard let b else { return Row("Battery", "Not reported") }
        let charge: String? = switch b.chargeValue {
        case .charging: "Charging"
        case .full: "Full"
        case .paused: "Plugged in, not charging"
        case .unplugged: "On battery"
        case .unknown: nil
        }
        let low = b.percent < 20 && b.chargeValue == .unplugged
        let parts = ["\(b.percent) %", charge, health(b.healthValue), b.cycles.map(cycles), care(b)]
        return Row("Battery", parts.compactMap { $0 }.joined(separator: " · "), low || batteryNeedsLook(b) ? .warn : .good)
    }

    /// The battery in amber: health other than good, or a Pixel that can't limit its charge
    /// (`care: unavailable`). Android uses the same rule (`BatteryCareRules.needsLook`).
    public static func batteryNeedsLook(_ b: GatewayBattery) -> Bool {
        let unwell = b.healthValue.map { $0 != .good && $0 != .unknown } ?? false
        return unwell || b.careValue == .unavailable
    }

    /// The battery's health in a word; nil when the Gateway doesn't say or Android doesn't know.
    static func health(_ h: GatewayBatteryHealth?) -> String? {
        switch h {
        case .good?: "Good"
        case .overheat?: "Overheating"
        case .dead?: "Worn out"
        case .overVoltage?: "Over voltage"
        case .cold?: "Too cold"
        case .failure?: "Failing"
        case .unknown?, nil: nil
        }
    }

    static func cycles(_ n: Int) -> String { n == 1 ? "1 cycle" : "\(n) cycles" }

    /// Battery care as the Pixel applies it: "Limited to 80%", "Charges to 100%" or
    /// "Can't limit charging"; nil from a Gateway that doesn't report it.
    static func care(_ b: GatewayBattery) -> String? {
        switch b.careValue {
        case .on?: b.careLimitPercent.map { "Limited to \($0)%" } ?? "Limited"
        case .off?: "Charges to 100%"
        case .unavailable?: "Can't limit charging"
        case .unknown?, nil: nil
        }
    }

    public static func temperature(_ b: GatewayBattery?) -> Row {
        guard let b else { return Row("Temperature", "Not reported") }
        let whole = b.deciC / 10
        let tenth = abs(b.deciC % 10)
        let text = (b.deciC < 0 && whole == 0 ? "\u{2212}0" : signed(whole)) + ".\(tenth) °C"
        return Row("Temperature", text, b.deciC >= hotDeciC ? .warn : .good)
    }

    public static func asterisk(_ server: ServerHealth) -> Row {
        server.ariConnected ? Row("Asterisk", "Connected", .good) : Row("Asterisk", "Not connected", .bad)
    }

    public static func storage(_ server: ServerHealth) -> Row {
        server.storageWritable ? Row("Storage", "Saving works", .good) : Row("Storage", "Can't save", .bad)
    }

    /// How calls reach Link (only through the Pixel), and its registration.
    public static func line(_ line: LineHealth) -> Row {
        let route = switch line.routeValue {
        case .gateway: "Through the Pixel"
        case .unknown: "Route not known"
        }
        return switch line.registrationValue {
        case .registered: Row("Calls", "\(route) · registered", .good)
        case .unregistered: Row("Calls", "\(route) · not registered", .bad)
        case .unknown: Row("Calls", "\(route) · not checked")
        }
    }

    public static func texts(_ line: LineHealth) -> Row {
        switch line.smsValue {
        case .ready: Row("Texts", "Ready", .good)
        case .unavailable: Row("Texts", "Not working", .bad)
        case .unsupported: Row("Texts", "Not supported")
        case .unconfigured, .unknown: Row("Texts", "Not set up")
        }
    }

    /// The line issues announced to the phones, in the alert's own words.
    public static func issues(_ line: LineHealth) -> [String] {
        line.issues.map { LineIssueText.text($0, "down")?.body ?? "Something is wrong with the line." }
    }

    public static func phone(_ p: PhoneHealth) -> Row {
        let name = p.thisDevice ? "\(p.name) (this phone)" : p.name
        let platform = switch p.platform {
        case "android": "Android"
        case "ios": "iPhone"
        default: p.platform
        }
        let push = p.pushReady ? "Can ring" : "Can't ring: push not set up"
        return Row(name, [platform, p.appVersion, push].filter { !$0.isEmpty }.joined(separator: " · "), p.pushReady ? .good : .warn)
    }

    // MARK: Each section's colour

    public static func pixelTone(_ gateway: GatewayHealth) -> Tone {
        guard gateway.stateValue.paired else { return .bad }
        if !gateway.online { return .bad }
        if gateway.callsValue == .notReady || gateway.smsValue == .notReady { return .warn }
        if battery(gateway.battery).tone == .warn || temperature(gateway.battery).tone == .warn { return .warn }
        return .good
    }

    public static func serverTone(_ server: ServerHealth, _ line: LineHealth) -> Tone {
        if !server.ariConnected || !server.storageWritable || line.registrationValue == .unregistered { return .bad }
        if !line.issues.isEmpty || line.smsValue == .unavailable { return .warn }
        return .good
    }

    public static func phonesTone(_ phones: [PhoneHealth]) -> Tone {
        if phones.isEmpty { return .none }
        return phones.allSatisfy(\.pushReady) ? .good : .warn
    }

    /// A section's colour in words, beside its dot.
    public static func word(_ tone: Tone) -> String? {
        switch tone {
        case .good: "OK"
        case .warn: "Check"
        case .bad: "Problem"
        case .none: nil
        }
    }

    // MARK: Dates

    /// Days from `now`'s day to `date`'s, in `timeZone` (0 today, -1 yesterday).
    private static func day(_ date: Date, relativeTo now: Date, _ timeZone: TimeZone) -> Int {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let a = calendar.startOfDay(for: date)
        let b = calendar.startOfDay(for: now)
        return calendar.dateComponents([.day], from: b, to: a).day ?? 0
    }

    private static func format(_ date: Date, _ pattern: String, _ timeZone: TimeZone) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_GB")
        f.timeZone = timeZone
        f.dateFormat = pattern
        return f.string(from: date)
    }
}
