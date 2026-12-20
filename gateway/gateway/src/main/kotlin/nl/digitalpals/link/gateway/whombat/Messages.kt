package nl.digitalpals.link.gateway.whombat

import java.util.Base64

/*
 * The messages: the plain envelopes on the wire, and the requests and replies sealed inside their
 * boxes. Every reader is strict (StrictJson, Fields), and every model checks its own rules when it
 * is made, so a message this Pixel sends is valid by construction. Fields are written in the order
 * Whombat's Go side writes them, so the same message is the same bytes on both sides.
 */

/** The four requests a box can hold. */
internal enum class RequestOp : WireValue { STATUS, GUARD, ACTION, UNPAIR }

/** A request from the daemon, as opened from its box. */
internal sealed class Request(val op: RequestOp) {
    /** Read the report. Changes nothing. */
    data object Status : Request(RequestOp.STATUS)

    /** Hold the failover guard for [holdS] seconds from now; `0` releases it. */
    data class Guard(val holdS: Int) : Request(RequestOp.GUARD) {
        init { require(holdS in 0..WhombatUsb.MAX_GUARD_S) }
    }

    /** Start one fixed action. */
    data class RunAction(val action: Action) : Request(RequestOp.ACTION)

    /** Forget the pairing after the reply and turn *Whombat over USB* off. */
    data object Unpair : Request(RequestOp.UNPAIR)

    fun encode(): ByteArray = json {
        field("op", op)
        when (this@Request) {
            is Guard -> field("hold_s", holdS)
            is RunAction -> field("action", action.writer())
            Status, Unpair -> {}
        }
    }

    companion object {
        /** A request from its plaintext. [UnsupportedOp] for an op this Pixel doesn't run, [Invalid] for anything else. */
        fun decode(plain: ByteArray): Request {
            val f = Fields(StrictJson.parse(plain))
            val op = wireOf<RequestOp>(f.string("op")) ?: throw UnsupportedOp()
            return f.read {
                when (op) {
                    RequestOp.STATUS -> Status
                    RequestOp.GUARD -> Guard(int("hold_s", 0..WhombatUsb.MAX_GUARD_S))
                    RequestOp.ACTION -> RunAction(Action.read(obj("action")))
                    RequestOp.UNPAIR -> Unpair
                }
            }
        }
    }
}

/** A request whose op this Pixel doesn't run: answered `unsupported_op`. */
internal class UnsupportedOp : Invalid("not an op")

/** The actions, nothing else. [cutsMobileData]: refused while the failover guard is held. */
enum class ActionKind(val cutsMobileData: Boolean) : WireValue {
    GATEWAY_RESTART(false),
    PHONE_REBOOT(true),
    UPDATE_CHECK(false),
    CHARGE_LIMIT(false),
    SWITCHES(false),
    MOBILE_RECONNECT(true),
    TETHER_REPAIR(true),
}

/** One action with its own fields only. */
sealed class Action(val kind: ActionKind) {
    /** Restart the Gateway's call side, as Link's restart. */
    data object GatewayRestart : Action(ActionKind.GATEWAY_RESTART)

    /** Restart the Pixel 2 s after answering. */
    data object PhoneReboot : Action(ActionKind.PHONE_REBOOT)

    /** Check for a Gateway update now and read Android's update state again. Never installs Android updates. */
    data object UpdateCheck : Action(ActionKind.UPDATE_CHECK)

    /** Battery care on at [limitPercent] (60–95, steps of 5), or off without a limit. */
    data class ChargeLimit(val care: Boolean, val limitPercent: Int? = null) : Action(ActionKind.CHARGE_LIMIT) {
        init {
            require(care == (limitPercent != null))
            if (limitPercent != null) require(validChargeLimit(limitPercent))
        }
    }

    /** Link's device switches; null leaves one as it is, at least one is set. */
    data class Switches(val silent: Boolean? = null, val reduceWakes: Boolean? = null, val muteMedia: Boolean? = null) :
        Action(ActionKind.SWITCHES) {
        init { require(silent != null || reduceWakes != null || muteMedia != null) }
    }

    /** Airplane mode on for about 3 s and off again, so the SIM registers afresh. */
    data object MobileReconnect : Action(ActionKind.MOBILE_RECONNECT)

    /** USB tethering off and on again: the USB link drops for a few seconds. */
    data object TetherRepair : Action(ActionKind.TETHER_REPAIR)

    val cutsMobileData get() = kind.cutsMobileData

    internal fun writer(): JsonWriter.() -> Unit = {
        field("action", kind)
        when (val a = this@Action) {
            is ChargeLimit -> {
                field("care", a.care)
                field("limit_percent", a.limitPercent)
            }
            is Switches -> {
                field("silent", a.silent)
                field("reduce_wakes", a.reduceWakes)
                field("mute_media", a.muteMedia)
            }
            else -> {}
        }
    }

    internal companion object {
        fun read(f: Fields): Action = f.read {
            when (wire<ActionKind>("action")) {
                ActionKind.GATEWAY_RESTART -> GatewayRestart
                ActionKind.PHONE_REBOOT -> PhoneReboot
                ActionKind.UPDATE_CHECK -> UpdateCheck
                ActionKind.CHARGE_LIMIT -> ChargeLimit(bool("care"), intOrNull("limit_percent", Int.MIN_VALUE..Int.MAX_VALUE))
                ActionKind.SWITCHES -> Switches(boolOrNull("silent"), boolOrNull("reduce_wakes"), boolOrNull("mute_media"))
                ActionKind.MOBILE_RECONNECT -> MobileReconnect
                ActionKind.TETHER_REPAIR -> TetherRepair
            }
        }
    }
}

internal fun validChargeLimit(percent: Int) = percent in 60..95 && percent % 5 == 0

/** An action's immediate answer. */
enum class ActionOutcome : WireValue {
    /** Started; its id names it in `last_action`. */
    ACCEPTED,
    /** The line isn't idle: every action is idle-only. */
    BUSY_CALL,
    /** The failover guard is held and the action would cut mobile data. */
    BUSY_GUARD,
    /** Another action still runs. */
    BUSY_ACTION,
    /** This Pixel or Gateway can't do it. */
    UNSUPPORTED,
    /** It needs the root helper, which doesn't run. */
    NO_ROOT,
    /** Something else stopped it before it started. */
    FAILED,
}

/** The answer to an action: [id] (16 hex) with [ActionOutcome.ACCEPTED], and only then. */
data class ActionResult(val outcome: ActionOutcome, val id: String? = null) {
    init {
        require((outcome == ActionOutcome.ACCEPTED) == (id != null))
        if (id != null) require(isHex(id, 8))
    }

    internal fun writer(): JsonWriter.() -> Unit = {
        field("outcome", outcome)
        field("id", id)
    }

    internal companion object {
        fun read(f: Fields) = f.read { ActionResult(wire("outcome"), stringOrNull("id")) }
    }
}

/** Whether the failover guard is held, and for how many seconds more (0–900, 0 when not held). */
data class GuardState(val held: Boolean, val remainingS: Int) {
    init {
        require(remainingS in 0..WhombatUsb.MAX_GUARD_S)
        require(held || remainingS == 0)
    }

    internal fun writer(): JsonWriter.() -> Unit = {
        field("held", held)
        field("remaining_s", remainingS)
    }

    companion object {
        val RELEASED = GuardState(false, 0)

        internal fun read(f: Fields) = f.read {
            GuardState(bool("held"), int("remaining_s", 0..WhombatUsb.MAX_GUARD_S))
        }
    }
}

/** The errors a sealed reply may carry. */
internal enum class SealedError : WireValue { UNSUPPORTED_OP, BAD_REQUEST }

/** The answer inside a reply box: the request's own op, or op `error`. */
internal sealed class Reply {
    data class OfStatus(val report: Report) : Reply()
    data class OfGuard(val guard: GuardState) : Reply()
    data class OfAction(val result: ActionResult) : Reply()
    data object OfUnpair : Reply()
    data class Refused(val error: SealedError) : Reply()

    fun encode(): ByteArray = json {
        when (val r = this@Reply) {
            is OfStatus -> {
                field("op", RequestOp.STATUS)
                field("report", r.report.writer())
            }
            is OfGuard -> {
                field("op", RequestOp.GUARD)
                field("guard", r.guard.writer())
            }
            is OfAction -> {
                field("op", RequestOp.ACTION)
                field("result", r.result.writer())
            }
            OfUnpair -> {
                field("op", RequestOp.UNPAIR)
                field("done", true)
            }
            is Refused -> {
                field("op", "error")
                field("error", r.error)
            }
        }
    }

    companion object {
        private val ANSWERS = listOf("report", "guard", "result", "done", "error")

        /** The daemon's reading of a reply to a request with [op]. */
        fun decode(plain: ByteArray, op: RequestOp): Reply {
            val f = Fields(StrictJson.parse(plain))
            val got = f.string("op")
            if (ANSWERS.count(f::has) != 1) throw Invalid("not exactly one answer")
            if (got == "error") return f.read { Refused(wire("error")) }
            if (got != op.wire) throw Invalid("op answers another request")
            return f.read {
                when (op) {
                    RequestOp.STATUS -> OfStatus(Report.read(obj("report")))
                    RequestOp.GUARD -> OfGuard(GuardState.read(obj("guard")))
                    RequestOp.ACTION -> OfAction(ActionResult.read(obj("result")))
                    RequestOp.UNPAIR -> if (bool("done")) OfUnpair else throw Invalid("done isn't true")
                }
            }
        }
    }
}

/** The plain refusals, with their HTTP status. Never sealed: anyone on the USB link could send one. */
internal enum class PhoneError(val status: Int) : WireValue {
    BAD_REQUEST(400),
    UNSUPPORTED_VERSION(400),
    NOT_ENABLED(403),
    UNKNOWN_KEY(403),
    STALE_CHALLENGE(409),
    BAD_BOX(401),
    SLOW_DOWN(429),
}

/** The envelopes outside the boxes. */
internal object Envelopes {
    private fun versioned(bytes: ByteArray): Fields {
        val f = Fields(StrictJson.parse(bytes))
        // The version first: a request in another version may have another shape.
        if (f.long("v", Long.MIN_VALUE..Long.MAX_VALUE) != WhombatUsb.VERSION.toLong()) throw UnsupportedVersion()
        return f
    }

    private fun Fields.hex(name: String, bytes: Int): String =
        string(name).also { if (!isHex(it, bytes)) throw Invalid("${at(name)} isn't ${2 * bytes} lower-case hex") }

    class ChallengeRequest(val keyId: String)

    fun readChallengeRequest(bytes: ByteArray) = versioned(bytes).read { ChallengeRequest(hex("key_id", 8)) }

    fun writeChallengeRequest(keyId: String) = json {
        field("v", WhombatUsb.VERSION)
        field("key_id", keyId)
    }

    fun readChallengeReply(bytes: ByteArray): ByteArray = versioned(bytes).read { unhex(hex("challenge", 16), 16)!! }

    fun writeChallengeReply(challenge: ByteArray) = json {
        field("v", WhombatUsb.VERSION)
        field("challenge", hex(challenge))
    }

    class ExchangeRequest(val keyId: String, val exchange: Exchange, val box: ByteArray)

    fun readExchangeRequest(bytes: ByteArray) = versioned(bytes).read {
        val keyId = hex("key_id", 8)
        val challenge = unhex(hex("challenge", 16), 16)!!
        val nonce = unhex(hex("nonce", 16), 16)!!
        ExchangeRequest(keyId, Exchange(challenge, nonce), box(string("box"), WhombatUsb.MAX_REQUEST_PLAIN))
    }

    fun writeExchangeRequest(keyId: String, exchange: Exchange, box: ByteArray) = json {
        field("v", WhombatUsb.VERSION)
        field("key_id", keyId)
        field("challenge", hex(exchange.challenge))
        field("nonce", hex(exchange.nonce))
        field("box", Base64.getEncoder().encodeToString(box))
    }

    fun readExchangeReply(bytes: ByteArray): ByteArray =
        versioned(bytes).read { box(string("box"), WhombatUsb.MAX_REPLY_PLAIN) }

    fun writeExchangeReply(box: ByteArray) = json {
        field("v", WhombatUsb.VERSION)
        field("box", Base64.getEncoder().encodeToString(box))
    }

    class ErrorReply(val error: PhoneError, val retryAfterS: Int?)

    fun readErrorReply(bytes: ByteArray) = versioned(bytes).read {
        val error = wire<PhoneError>("error")
        val retry = intOrNull("retry_after_s", 1..WhombatUsb.MAX_RETRY_AFTER_S)
        if (retry != null && error != PhoneError.SLOW_DOWN) throw Invalid("retry_after_s is only for slow_down")
        ErrorReply(error, retry)
    }

    fun writeErrorReply(error: PhoneError, retryAfterS: Int? = null): ByteArray {
        require(retryAfterS == null || error == PhoneError.SLOW_DOWN && retryAfterS in 1..WhombatUsb.MAX_RETRY_AFTER_S)
        return json {
            field("v", WhombatUsb.VERSION)
            field("error", error)
            field("retry_after_s", retryAfterS)
        }
    }

    /** A box's base64: the one canonical spelling, standard alphabet with padding, a tag and at most [maxPlain] more. */
    fun box(text: String, maxPlain: Int): ByteArray {
        if (text.length > (maxPlain + Boxes.TAG_BYTES + 2) / 3 * 4) throw Invalid("box is too large")
        val bytes = try {
            Base64.getDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            throw Invalid("box isn't base64")
        }
        // The decoder takes a missing padding and stray bits; only the canonical form encodes back the same.
        if (Base64.getEncoder().encodeToString(bytes) != text) throw Invalid("box isn't canonical base64")
        if (bytes.size < Boxes.TAG_BYTES) throw Invalid("box is shorter than a tag")
        return bytes
    }
}
