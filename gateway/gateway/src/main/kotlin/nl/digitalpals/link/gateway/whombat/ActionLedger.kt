package nl.digitalpals.link.gateway.whombat

import java.security.SecureRandom

/**
 * The running or last Whombat action, for the report's `last_action`, and the rule that only one
 * runs at a time. In memory: a restart of this process starts without one (the report's uptime
 * shows a reboot). An action still running after [RUNNING_LIMIT_MS] counts as failed, so a lost
 * completion never blocks the next one. Safe on any thread.
 */
internal class ActionLedger(private val elapsed: () -> Long, private val random: SecureRandom) {
    private class Entry(val id: String, val kind: ActionKind, val startedAt: Long, var end: ActionEnd? = null)

    private var reserved = false
    private var entry: Entry? = null

    /** Takes the one action slot. False while another action runs or is being decided. */
    @Synchronized fun reserve(): Boolean {
        expire()
        val running = entry?.let { it.end == null } ?: false
        if (reserved || running) return false
        reserved = true
        return true
    }

    /** Gives the slot back: the action didn't start. */
    @Synchronized fun cancel() {
        reserved = false
    }

    /** Starts [kind] in the reserved slot: its new random id. */
    @Synchronized fun start(kind: ActionKind): String {
        check(reserved)
        reserved = false
        val id = ByteArray(8).also(random::nextBytes).let(::hex)
        entry = Entry(id, kind, elapsed())
        return id
    }

    /**
     * Ends action [id] with [end], once: a later end, or one for an action that is no longer the
     * last, changes nothing. An update end for another action counts as failed. True when recorded
     * as given.
     */
    @Synchronized fun finish(id: String, end: ActionEnd): Boolean {
        val e = entry ?: return false
        if (e.id != id || e.end != null) return false
        val fits = !end.updateOnly || e.kind == ActionKind.UPDATE_CHECK
        e.end = if (fits) end else ActionEnd.FAILED
        return fits
    }

    @Synchronized fun last(): LastAction? {
        expire()
        val e = entry ?: return null
        val age = ((elapsed() - e.startedAt) / 1000).coerceIn(0, Int.MAX_VALUE.toLong())
        val end = e.end
        return LastAction(e.id, e.kind, end?.state ?: ActionState.RUNNING, end, age)
    }

    @Synchronized fun clear() {
        entry = null
    }

    private fun expire() {
        val e = entry ?: return
        if (e.end == null && elapsed() - e.startedAt > RUNNING_LIMIT_MS) e.end = ActionEnd.FAILED
    }

    companion object {
        /** The longest an action counts as running. */
        const val RUNNING_LIMIT_MS = 15 * 60_000L
    }
}
