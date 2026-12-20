package nl.digitalpals.link.gateway.contract

import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val CLAIM_PATH = "/gateway/v1/claim"
const val POLL_PATH = "/gateway/v1/poll"
const val REPORT_PATH = "/gateway/v1/report"
const val MAX_BYTES = 1024
const val INVITE_SECONDS = 300L
/** How far this Pixel's clock may run behind Link's when it checks an invitation. */
const val CLOCK_SLACK_SECONDS = 15L
/** The longest name this Pixel sends with its claim. Link accepts up to 40 characters. */
const val MAX_NAME_CHARS = 40
const val REPORT_MILLIS = 30_000L
/** The longest span a [Clock] counts: ten 365-day years in milliseconds. */
const val MAX_CLOCK_MILLIS = 315_360_000_000L
/**
 * On Link's 200 answer to a poll: the extra report fields that Link decodes, separated by commas.
 * Without it (an older Link) the report carries none of them.
 */
const val ACCEPTS_HEADER = "Link-Gateway-Accepts"
/** The [ACCEPTS_HEADER] token for [Report.clock]. */
const val CLOCK_FIELD = "clock"
/** The [ACCEPTS_HEADER] token for [Report.call]. */
const val CALL_FIELD = "call"
/** The [ACCEPTS_HEADER] token for [CallReport.flow], inside [Report.call]: nothing without [CALL_FIELD]. */
const val FLOW_FIELD = "flow"
/** The [ACCEPTS_HEADER] token for [Report.radio]. */
const val RADIO_FIELD = "radio"
/** The [ACCEPTS_HEADER] token for [Report.battery]. */
const val BATTERY_FIELD = "battery"
/** The [ACCEPTS_HEADER] token for [Report.spam]. */
const val SPAM_FIELD = "spam"
/** The length of a [Spam.sipCallId]: a UUID in its text form. */
const val SIP_CALL_ID_CHARS = 36
/** The [ACCEPTS_HEADER] token for [Report.missed]. */
const val MISSED_FIELD = "missed"
/** The longest ring a [MissedCall] reports: ten minutes in milliseconds. */
const val MAX_MISSED_RING_MS = 600_000L
/**
 * On every poll this Pixel sends: the optional challenge fields it decodes, the mirror of
 * [ACCEPTS_HEADER]. Gateway 0.13.4 and older refuse a challenge with an unknown field, so Link sends
 * [Challenge.chargeLimit] only to a poll that lists [CHARGE_LIMIT_READ].
 */
const val READS_HEADER = "Link-Gateway-Reads"
/** The [READS_HEADER] token for [Challenge.chargeLimit]. */
const val CHARGE_LIMIT_READ = "charge-limit"
/** [Challenge.chargeLimit] for no limit: battery care off. */
const val NO_CHARGE_LIMIT = 100
/** The limit a Gateway that was never told applies: battery care on at 80%. */
const val DEFAULT_CHARGE_LIMIT = 80
/** The most charge cycles a [Battery] reports. */
const val MAX_CYCLES = 100_000
/** The ranges of a [Radio]: Android's bars, and the 4G or 5G signal in whole dBm and dB (3GPP TS 36.133 and 38.133). */
const val MAX_LEVEL = 4
val RSRP_RANGE = -156..-31
val RSRQ_RANGE = -43..20
val SINR_RANGE = -23..40
const val MAX_CALL_SEQ = 999_999
const val MAX_CALL_AGO_MS = 3_600_000L
const val MAX_CALL_MS = 86_400_000L
const val MAX_AUDIO_MS = 600_000L
const val MAX_AUDIO_COUNT = 9_999_999L

// No generated toString for messages containing setup or authentication material.
sealed interface Message

@Serializable
class Invitation(
    val version: Int,
    val host: String,
    val port: Int,
    val pin: String,
    val invite: String,
    val expires: Long,
) : Message {
    init {
        require(version == 1 && privateIPv4(host) && port in 1..65535)
        require(token(pin) && token(invite) && pin != invite && expires > 0)
    }

    /** Link's own clock decides expiry. Accept a fresh invitation even when this Pixel's clock runs a few seconds behind. */
    fun current(nowSeconds: Long) = nowSeconds >= 0 && expires - nowSeconds in 1..(INVITE_SECONDS + CLOCK_SLACK_SECONDS)
}

/**
 * The invitation as typed on this Pixel: every whitespace character dropped (the
 * Link app shows it in short groups), nothing else changed. A canonical invitation
 * never contains whitespace, and [decode] still demands its exact bytes.
 */
fun typedInvitation(text: CharSequence): ByteArray =
    text.filterNot { it.isWhitespace() }.toString().encodeToByteArray()

// Parse only canonical dotted decimal. Never submit untrusted setup input to DNS.
internal fun privateIPv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map {
        val n = it.toIntOrNull() ?: return false
        if (n !in 0..255 || it != n.toString()) return false
        n
    }
    return when (octets[0]) {
        10 -> true
        172 -> octets[1] in 16..31
        192 -> octets[1] == 168
        else -> false
    }
}

internal fun token(value: String): Boolean {
    if (value.length != 43) return false
    val bytes = try {
        Base64.getUrlDecoder().decode(value)
    } catch (_: IllegalArgumentException) {
        return false
    }
    return bytes.size == 32 && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == value
}

@Serializable
class Claim(val credential: String, val binding: String) : Message {
    init { require(token(credential) && token(binding) && credential != binding) }

    fun confirmation(pin: String): String {
        require(token(pin))
        val input = "Link Gateway v1\n$pin\n$credential\n$binding"
        return MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            .take(8).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}

/**
 * The Pixel's name for the owner's confirmation screen in the Link app, or null.
 * Display only. Link accepts more, but this Pixel sends only plain ASCII, so the
 * name encodes the same in Kotlin and Go: letters, digits, single inner spaces
 * and -._'()+#, at most 40 characters.
 */
fun pixelName(value: String?): String? = value?.takeIf { name ->
    name.length in 1..MAX_NAME_CHARS && !name.startsWith(' ') && !name.endsWith(' ') && "  " !in name &&
        name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in " -._'()+#" }
}

/**
 * What the Pixel sends to claim an invitation: its claim, then its name when it has
 * one. Never saved: the stored [Claim] keeps the 0.8.0 form, and the confirmation
 * code never depends on the name.
 */
@Serializable
class ClaimRequest(val credential: String, val binding: String, val name: String? = null) : Message {
    init {
        require(token(credential) && token(binding) && credential != binding)
        require(name == null || pixelName(name) == name)
    }

    constructor(claim: Claim, name: String?) : this(claim.credential, claim.binding, name)
}

@Serializable
class Poll(val binding: String) : Message {
    init { require(token(binding)) }
}

@Serializable
data class Routes(val calls: Boolean, val sms: Boolean) : Message {
    companion object { val OFF = Routes(calls = false, sms = false) }
}

/** A battery care level: charging stops at this percentage, 60 to 95 in steps of 5. */
fun validCareLimit(percent: Int): Boolean = percent in 60..95 && percent % 5 == 0

/** A challenge's charge limit: a [validCareLimit] or [NO_CHARGE_LIMIT]. */
fun validChargeLimit(percent: Int): Boolean = percent == NO_CHARGE_LIMIT || validCareLimit(percent)

/**
 * Link's routes for this pairing and the nonce the next report answers. The supervised trial's window
 * is retired. [chargeLimit] is battery care's instruction ([validChargeLimit]), only from a Link that
 * reads [READS_HEADER]; without it this Pixel keeps the limit it was last told. [command] is a
 * remote command to run once, only for a poll that listed [COMMAND_READ].
 */
@Serializable
class Challenge(
    val nonce: String,
    val enabled: Routes,
    val chargeLimit: Int? = null,
    val command: Command? = null,
    val management: Management? = null,
) : Message {
    init { require(token(nonce) && (chargeLimit == null || validChargeLimit(chargeLimit))) }

    /** Upper bound only. Also require Link's acknowledgement and current local access. */
    fun eligible(confirmed: Boolean, report: Report?, ageMillis: Long): Routes {
        if (!confirmed || ageMillis !in 0 until REPORT_MILLIS || report == null ||
            report.nonce != nonce || report.selection != Selection.matched || report.network != Signal.ready
        ) return Routes.OFF
        return Routes(
            calls = enabled.calls && report.incomingSip == Signal.ready && report.audio == Signal.ready,
            sms = enabled.sms && report.sms == Signal.ready,
        )
    }
}

@Serializable
enum class Selection { matched, missing, changed, unverified }

@Serializable
enum class Signal { ready, unknown, unavailable, needs_permission, needs_unlock }

@Serializable
enum class Charge { charging, full, paused, unplugged }

/** Optional background evidence. It never grants or withdraws a route. */
@Serializable
class Observation(
    val charge: Charge,
    val percent: Int,
    val deciC: Int,
    val exchanged: Boolean,
    val saved: Boolean,
    val continued: Boolean,
) {
    init { require(percent in 0..100 && deciC in -500..1000) }
}

/**
 * Link Gateway's own versionName as a report carries it, or null: three numbers of
 * 1–3 ASCII digits and an optional suffix of 1–8 lowercase ASCII letters and digits
 * after a hyphen ("0.9.4", "0.9.4-dev"). The same rule as Link's
 * GatewayAppVersion, so Link never refuses a report for its version.
 */
fun gatewayVersion(value: String?): String? = value?.takeIf { VERSION.matches(it) }

private val VERSION = Regex("[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}(-[a-z0-9]{1,8})?")

/**
 * Milliseconds since this Gateway process started counting: all of them ([elapsedMs], deep sleep
 * included), those awake ([awakeMs]) and those off home Wi-Fi ([offWifiMs]). Diagnostic only: it
 * never grants or withdraws a route.
 */
@Serializable
class Clock(val elapsedMs: Long, val awakeMs: Long, val offWifiMs: Long) {
    init { require(elapsedMs in 0..MAX_CLOCK_MILLIS && awakeMs in 0..elapsedMs && offWifiMs in 0..elapsedMs) }
}

/** Direction of a call as the Pixel observed it. */
@Serializable
enum class CallDirection {
    @SerialName("in") inbound,
    @SerialName("out") outbound,
}

/** Fixed outcome word of a call on the Pixel. */
@Serializable
enum class CallEnd {
    normal, busy, rejected, no_answer, cancelled, forbidden, not_found, unavailable, network, internal,
}

/**
 * Numeric-only audio gap (> 40 ms) and jitter counters observed on the Pixel during one call:
 * privileged tap downlink/uplink/write, app-process MediaBridge cadence/starvation, and SIP/RTP + FIFO.
 */
@Serializable
class CallAudioReport(
    val dnMax: Long,
    val dn40: Long,
    val dnJit: Long,
    val upMax: Long,
    val up40: Long,
    val upJit: Long,
    val wrMax: Long,
    val wr40: Long,
    val brMax: Long,
    val br40: Long,
    val brJit: Long,
    val brStv: Long,
    val rtpJit: Long,
    val rtpMax: Long,
    val rtpLoss: Long,
    val jbMax: Long,
    val jbEmpty: Long,
    val rtt: Long,
    val fDrop: Long,
    val fUnder: Long,
) {
    init {
        require(dnMax in 0..MAX_AUDIO_MS && dn40 in 0..MAX_AUDIO_COUNT && dnJit in 0..MAX_AUDIO_MS)
        require(upMax in 0..MAX_AUDIO_MS && up40 in 0..MAX_AUDIO_COUNT && upJit in 0..MAX_AUDIO_MS)
        require(wrMax in 0..MAX_AUDIO_MS && wr40 in 0..MAX_AUDIO_COUNT)
        require(brMax in 0..MAX_AUDIO_MS && br40 in 0..MAX_AUDIO_COUNT && brJit in 0..MAX_AUDIO_MS && brStv in 0..MAX_AUDIO_COUNT)
        require(rtpJit in 0..MAX_AUDIO_MS && rtpMax in 0..MAX_AUDIO_MS && rtpLoss in 0..MAX_AUDIO_COUNT)
        require(jbMax in 0..MAX_AUDIO_MS && jbEmpty in 0..MAX_AUDIO_COUNT && rtt in 0..MAX_AUDIO_MS)
        require(fDrop in 0..MAX_AUDIO_COUNT && fUnder in 0..MAX_AUDIO_COUNT)
    }
}

/**
 * Numeric-only counters of the two audio directions through the Pixel during one call: to Link (the
 * mobile caller toward SIP) and to the phone (SIP toward the mobile caller). `Under` counts underruns
 * while the call is active after two-way audio was verified, `Drop` dropped frames while it is active,
 * `Depth` the deepest queue in frames and `Gap` the ms from two-way verification to that direction's
 * first gap (0 for none, at most the call's duration). [peerLoss] is the far end's reported RTP loss,
 * [gainCuts] and [gainPeak] the frames with gain reduction and the peak input magnitude.
 * [pumpMax] is the longest interval between mixer requests in ms.
 * Sent only to a Link whose poll answer lists [FLOW_FIELD].
 */
@Serializable
class CallFlowReport(
    val lkUnder: Long,
    val phUnder: Long,
    val lkDrop: Long,
    val phDrop: Long,
    val lkDepth: Long,
    val phDepth: Long,
    val lkGap: Long,
    val phGap: Long,
    val peerLoss: Long,
    val gainCuts: Long,
    val gainPeak: Long,
    val pumpMax: Long,
) {
    init {
        require(lkUnder in 0..MAX_AUDIO_COUNT && phUnder in 0..MAX_AUDIO_COUNT)
        require(lkDrop in 0..MAX_AUDIO_COUNT && phDrop in 0..MAX_AUDIO_COUNT)
        require(lkDepth in 0..MAX_AUDIO_COUNT && phDepth in 0..MAX_AUDIO_COUNT)
        require(lkGap in 0..MAX_CALL_MS && phGap in 0..MAX_CALL_MS)
        require(peerLoss in 0..MAX_AUDIO_COUNT && gainCuts in 0..MAX_AUDIO_COUNT && gainPeak in 0..32768)
        require(pumpMax in 0..MAX_AUDIO_MS)
    }
}

/**
 * One completed call's privacy-safe timing and audio quality summary, measured strictly on the
 * Pixel's monotonic clocks (elapsedRealtime and uptimeMillis). Diagnostic only: it never grants
 * or withdraws a route.
 */
@Serializable
class CallReport(
    val seq: Int,
    val dir: CallDirection,
    val end: CallEnd,
    val agoMs: Long,
    val durMs: Long,
    val sleepMs: Long,
    val dialMs: Long? = null,
    val ringMs: Long? = null,
    val rSleepMs: Long? = null,
    val ansMs: Long? = null,
    val actMs: Long? = null,
    val medMs: Long? = null,
    val twoWayMs: Long? = null,
    val audio: CallAudioReport? = null,
    val flow: CallFlowReport? = null,
    val fault: String? = null,
) {
    init {
        require(fault == null || fault == "audio" || fault == "network")
        require(seq in 1..MAX_CALL_SEQ && agoMs in 0..MAX_CALL_AGO_MS && durMs in 0..MAX_CALL_MS && sleepMs in 0..durMs)
        require(flow == null || flow.lkGap <= durMs && flow.phGap <= durMs)
        require(dialMs == null || dialMs in 0..durMs)
        require(ringMs == null || ringMs in 0..durMs)
        require(rSleepMs == null || rSleepMs in 0..sleepMs)
        require(ansMs == null || ansMs in 0..durMs)
        require(actMs == null || actMs in 0..durMs)
        require(medMs == null || medMs in 0..durMs)
        require(twoWayMs == null || twoWayMs in 0..durMs)
    }

    /** The same call without [flow], for a Link that doesn't list [FLOW_FIELD] or a report that would be too long. */
    fun withoutFlow(): CallReport = if (flow == null) this else
        CallReport(seq, dir, end, agoMs, durMs, sleepMs, dialMs, ringMs, rSleepMs, ansMs, actMs, medMs, twoWayMs, audio, fault = fault)

    fun withoutFault(): CallReport = if (fault == null) this else
        CallReport(seq, dir, end, agoMs, durMs, sleepMs, dialMs, ringMs, rSleepMs, ansMs, actMs, medMs, twoWayMs, audio, flow)
}

/** The selected subscription's mobile service: on a network, none, emergency calls only, radio off, or no answer. */
@Serializable
enum class Service {
    @SerialName("in") inService,
    out, emergency, off, unknown,
}

/** The kind of mobile network: 5G standalone, 5G on a 4G anchor, 4G, 3G, 2G, none, or one Android didn't name. */
@Serializable
enum class Rat { nr, nr_nsa, lte, umts, gsm, none, unknown }

/**
 * The selected subscription's mobile reception, sampled after the challenge: the service, Android's
 * bars ([level], 0–4), the network kind and, for 4G or 5G only, its signal in dBm and dB. Fixed words
 * and numbers only, never a cell, band, operator, location or any other identifier. It never grants
 * or withdraws a route.
 */
@Serializable
class Radio(
    val service: Service,
    val level: Int,
    val rat: Rat,
    val rsrp: Int? = null,
    val rsrq: Int? = null,
    val sinr: Int? = null,
    val roaming: Boolean,
) {
    init {
        require(level in 0..MAX_LEVEL)
        require(rsrp == null && rsrq == null && sinr == null || rat == Rat.lte || rat == Rat.nr_nsa || rat == Rat.nr)
        require(rsrp == null || rsrp in RSRP_RANGE)
        require(rsrq == null || rsrq in RSRQ_RANGE)
        require(sinr == null || sinr in SINR_RANGE)
    }
}

/** Android's battery health ([android.os.BatteryManager] EXTRA_HEALTH): [failure] is its unspecified failure. */
@Serializable
enum class BatteryHealth { good, overheat, dead, over_voltage, cold, failure, unknown }

/** Whether battery care limits the charge now; [unavailable] without the charge nodes or root. */
@Serializable
enum class Care { on, off, unavailable }

/**
 * The Pixel's battery after the challenge: Android's health word, its charge cycle count when it gives
 * one, whether battery care limits the charge, and the limit while it does. Fixed words and numbers
 * only, never a serial number or other identifier. It never grants or withdraws a route.
 */
@Serializable
class Battery(
    val health: BatteryHealth,
    val cycles: Int? = null,
    val care: Care,
    val limit: Int? = null,
) {
    init {
        require(cycles == null || cycles in 0..MAX_CYCLES)
        require(if (care == Care.on) limit != null && validCareLimit(limit) else limit == null)
    }
}

/** How an incoming call Link never took ended on the Pixel: rang out or hung up, answered there, or declined there. */
@Serializable
enum class MissedEnd { missed, answered, declined }

/** A fixed reason word in a [MissedCall]: a lowercase letter, then up to 31 lowercase letters or underscores. */
fun missedReason(word: String): Boolean =
    word.length in 1..32 && word[0] in 'a'..'z' && word.all { it in 'a'..'z' || it == '_' }

/**
 * One incoming call on the selected SIM that rang on the Pixel and ended without Link taking it: never
 * offered, offered but refused before Link was dialed, or dialed but Link's side never rang. [seq]
 * counts per Gateway process, [reason] is the last fixed word the Gateway had for not taking it,
 * [ringMs] runs from its arrival to its end on the Pixel and [agoMs] since that end, both on the
 * Pixel's monotonic clock. Never a number, name, contact or other identifier.
 */
@Serializable
class MissedCall(val seq: Int, val end: MissedEnd, val reason: String, val ringMs: Long, val agoMs: Long) {
    init {
        require(seq in 1..MAX_CALL_SEQ && missedReason(reason))
        require(ringMs in 0..MAX_MISSED_RING_MS && agoMs in 0..MAX_CALL_AGO_MS)
    }
}

/**
 * The Call-ID a [Spam] may name: a lowercase UUID in its 36-character text form, 8-4-4-4-12 hex
 * digits, any version. pjproject's Android GUID (Java's `UUID.randomUUID().toString()`) gives every
 * INVITE this Gateway sends one. Nothing else, so nothing about a caller can ride along.
 */
fun sipCallId(value: String): Boolean =
    value.length == SIP_CALL_ID_CHARS && value.withIndex().all { (i, c) ->
        if (i == 8 || i == 13 || i == 18 || i == 23) c == '-' else c in '0'..'9' || c in 'a'..'f'
    }

/**
 * Google Phone labels a ringing incoming call as suspected spam ([SpamLabel]): [sipCallId] is the
 * Call-ID of the INVITE this Gateway sent to Link for that cellular call. Nothing about the caller,
 * never logged; it never grants or withdraws a route.
 */
@Serializable
class Spam(val sipCallId: String) {
    init { require(sipCallId(sipCallId)) }

    /** Never the Call-ID. */
    override fun toString() = "Spam"
}

/**
 * [version] follows the other fields: Gateway 0.9.4 sends it in every report for the Link app's
 * Settings › Gateway. [clock], [call], [radio], [battery], [command], [spam] and [missed] are sent
 * only to a Link whose poll answer accepts each, and the call's [CallReport.flow] only to one that
 * also accepts [FLOW_FIELD]. A report with [spam] carries no [call]. [management] comes last and is the first field dropped for space.
 */
@Serializable
class Report(
    val nonce: String,
    val selection: Selection,
    val network: Signal,
    val incomingSip: Signal,
    val audio: Signal, // AudioPreflight only. Media verification belongs to an active call.
    val sms: Signal,
    val observation: Observation? = null,
    val version: String? = null,
    val clock: Clock? = null,
    val call: CallReport? = null,
    val radio: Radio? = null,
    val battery: Battery? = null,
    val command: CommandResult? = null,
    val spam: Spam? = null,
    val missed: MissedCall? = null,
    val management: ManagementReport? = null,
) : Message {
    init { require(token(nonce) && (version == null || gatewayVersion(version) == version) && (spam == null || call == null)) }
}

// Compact v1 has one representation. Reject duplicates, extra or missing
// fields and alternative spellings. Never propagate JSON errors with input.
inline fun <reified T : Message> decode(raw: ByteArray): T? {
    val limit = when (T::class) {
        SmsCommand::class, SmsIncoming::class -> MAX_SMS_BYTES
        Logs::class -> MAX_LOGS_BYTES
        else -> MAX_BYTES
    }
    if (raw.size > limit) return null
    return try {
        val msg = Json.decodeFromString<T>(raw.decodeToString())
        msg.takeIf { encode(it).contentEquals(raw) }
    } catch (_: IllegalArgumentException) {
        null
    }
}

inline fun <reified T : Message> encode(message: T): ByteArray =
    Json.encodeToString(message).encodeToByteArray()
