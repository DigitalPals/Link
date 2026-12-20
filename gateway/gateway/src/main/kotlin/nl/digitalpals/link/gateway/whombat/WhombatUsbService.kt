package nl.digitalpals.link.gateway.whombat

/**
 * What the endpoint needs from the Android side. The endpoint calls these on the connection's
 * thread: keep each quick (read cached values) and never block on the network or a person. Work
 * that runs after the reply ([ActionStart.Accept.run], [guardChanged], [unpaired]) runs once the
 * reply has been written, still on that thread: hand anything slow to your own executor.
 * Nothing here may log, show or send the secret, a key id or a request's contents.
 */
interface WhombatUsbService {
    /** Only the owner can allow one encrypted handoff. */
    fun handoff(wrap: (ByteArray) -> ByteArray): ByteArray? = null

    /**
     * The pairing while *Whombat over USB* is on, null while it is off. Read for every request.
     * Turning it off or making a new code ends the pairing at once; call [WhombatEndpoint.reset] then.
     */
    fun pairing(): PairingSecret?

    /**
     * This Pixel's readings now, for a status: each value clamped to its range ([Clamp]), `unknown`
     * where it can't be read, an optional one left out. Throwing leaves the request unanswered.
     */
    fun readings(): Readings

    /** Whether the line is idle (`link.line` is idle): every action is idle-only. */
    fun lineIdle(): Boolean

    /**
     * This Pixel's own rules for [action], before anything starts: [ActionStart.Accept] with the
     * work to start once the reply is sent, or [ActionStart.Refuse]. The endpoint has already
     * checked that the line is idle, that the failover guard allows it and that no other Whombat
     * action runs. Refuse with [ActionOutcome.BUSY_ACTION] while one of Link's own commands runs.
     */
    fun action(action: Action): ActionStart

    /** The box set the guard (after the reply). [FailoverGuard.remainingMs] says when it ends by itself. */
    fun guardChanged(state: GuardState) {}

    /**
     * The box asked this Pixel to forget the pairing, and the reply has been sent: forget the
     * secret and turn *Whombat over USB* off. The endpoint already refuses the old key.
     */
    fun unpaired(authenticated: PairingSecret)

    /** A reply to this pairing went out. Ignore callbacks for codes the owner already replaced. */
    fun exchanged(authenticated: PairingSecret) {}

    /** A fixed-word event, for the diagnostic log. Only [exchanged] identifies a pairing. */
    fun event(event: WhombatEvent) {}
}

/** The Android side's answer to an action. */
sealed interface ActionStart {
    /**
     * Started: [run] is called once, after the reply, with the action's [ActionCompletion]. It must
     * return quickly and call [ActionCompletion.finish] once, from any thread, when the action ends
     * (before a reboot or a restart of this process, if it causes one). Check [FailoverGuard.held]
     * again right before cutting mobile data.
     */
    class Accept(val run: (ActionCompletion) -> Unit) : ActionStart

    /** Not started, with why: anything but [ActionOutcome.ACCEPTED]. */
    class Refuse(val outcome: ActionOutcome) : ActionStart {
        init { require(outcome != ActionOutcome.ACCEPTED) }
    }
}

/** Ends one accepted action. */
fun interface ActionCompletion {
    /** How it ended. Only the first call counts; an update end for another action counts as failed. */
    fun finish(end: ActionEnd)
}

/** What happened, in fixed words only: never a key, an id or a value from a request. */
enum class WhombatEvent {
    /** A challenge was given out. */
    CHALLENGE,
    /** A box opened and was answered: the box is connected. */
    EXCHANGE,
    /** A request wasn't valid. */
    BAD_REQUEST,
    /** A request in another version. */
    UNSUPPORTED_VERSION,
    /** A request while *Whombat over USB* is off. */
    NOT_ENABLED,
    /** A request for another pairing (a typo, an old code). */
    UNKNOWN_KEY,
    /** An exchange named an unknown, used or old challenge. */
    STALE_CHALLENGE,
    /** A box didn't open. */
    BAD_BOX,
    /** A request was refused to slow the box down. */
    SLOW_DOWN,
    /** Too many boxes didn't open: every request waits a minute. */
    PAUSED,
    /** The box asked this Pixel to forget the pairing. */
    UNPAIRED,
    /** A fifth connection at once was closed. */
    TOO_MANY_CONNECTIONS,
}
