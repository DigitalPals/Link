package nl.digitalpals.link.gateway

import java.util.concurrent.atomic.AtomicBoolean
import nl.digitalpals.link.gateway.contract.Spam
import nl.digitalpals.link.gateway.contract.sipCallId

/**
 * The one incoming cellular call this Gateway took over that rings now. [key] is an opaque number,
 * the same at every look at the same call and never another call's: no label holds on to the call
 * itself. [since] is when it started ringing, in wall-clock milliseconds like a notification's post
 * time. [onPixel]: the call still rings or is active on the Pixel. [sipCallId] reads the Call-ID of
 * the INVITE this Gateway sent to Link for it: null until that INVITE exists.
 */
class RingingCall(val key: Long, val since: Long, val onPixel: () -> Boolean = { true }, val sipCallId: () -> String?)

/** How one exchange that took a label ended (contract README, "When Gateway sends it"). */
enum class SpamOutcome {
    /** Link answered the report that carried it with 200. */
    reported,
    /** Link's poll answer didn't list `spam`: an older Link. */
    notAccepted,
    /** 400 or 401, a 202 poll, another refusal, or the pairing ended. */
    refused,
    /** A transport error, a timeout, 5xx, 429 or 409: try again with a fresh poll. */
    retry,
}

/** How a label fares when Link answers with [status]; null is no answer at all. */
fun spamOutcome(status: Int?): SpamOutcome = when {
    status == 200 -> SpamOutcome.reported
    status == null || status == 409 || status == 429 || status in 500..599 -> SpamOutcome.retry
    else -> SpamOutcome.refused
}

/** One label taken for one exchange. The first [settle] counts; later ones do nothing. */
class SpamTry internal constructor(val spam: Spam, private val onSettle: (SpamOutcome) -> Unit) {
    private val settled = AtomicBoolean()

    fun settle(outcome: SpamOutcome) {
        if (settled.compareAndSet(false, true)) onSettle(outcome)
    }

    /** Never the Call-ID. */
    override fun toString() = "SpamTry"
}

/**
 * Suspected spam labels on their way to Link (contract README, "Suspected spam"). Memory only: a
 * restart forgets them. Thread-safe.
 *
 * [seen] starts a label for the ringing call. It waits at most [CALL_ID_WAIT_MILLIS] for the
 * INVITE's Call-ID, checks its form, then asks the poll loop for an exchange at once ([wake]). Each
 * exchange [take]s at most one label and settles it. A retry waits 1, 2, then 4 seconds: four tries
 * at most, none once [WINDOW_MILLIS] have passed since the label was seen, and none once the call
 * has left the Pixel (only a first try already due still goes). One label per call, and a
 * notification speaks for one call only ([claim]).
 *
 * Logs fixed words only ([SEEN], [REPORTED], [DROPPED] and a fixed reason): never a Call-ID, text,
 * number or name.
 */
class SpamReports(
    private val elapsed: () -> Long,
    /** Runs the task once after the delay in milliseconds, on one thread. */
    private val later: (Long, () -> Unit) -> Unit,
    private val log: (String) -> Unit = {},
) {
    /** Asks the one poll loop for an exchange after this many milliseconds. Null while no loop runs. */
    @Volatile var wake: ((Long) -> Unit)? = null

    private class Label(val call: Long, var callId: (() -> String?)?, var onPixel: (() -> Boolean)?, val seenAt: Long) {
        var spam: Spam? = null
        var tries = 0
        var dueAt = 0L
        var taken = false
    }

    private val labels = ArrayList<Label>()
    /**
     * The keys of calls labelled lately and when, newest last: an update of the notification sends
     * nothing again. Only the opaque key, for [HANDLED_MILLIS] at most.
     */
    private val handled = ArrayDeque<Pair<Long, Long>>()

    /** A notification read for a call: an opaque id of its key, when it was posted, and when read. */
    private class Shown(val notification: Long, val call: Long, val postedAt: Long, val readAt: Long)

    /** The notifications read for calls lately, newest last; [MAX_SHOWN] and [HANDLED_MILLIS] at most. */
    private val shown = ArrayDeque<Shown>()

    /**
     * May this notification, as posted at [postedAt], speak for [call]? Not when it was read for
     * another call, unless Google Phone posted it again since: later than any post time remembered
     * for it. True records it for [call].
     */
    @Synchronized fun claim(notification: Long, postedAt: Long, call: Long): Boolean {
        val now = elapsed()
        forgetOld(now)
        val last = shown.lastOrNull { it.notification == notification }
        if (last != null && last.call != call && postedAt <= last.postedAt) return false
        // Only ever forward: an older callback that arrives after a newer look never moves it back.
        val newest = maxOf(postedAt, last?.postedAt ?: postedAt)
        shown.removeAll { it.notification == notification }
        shown.addLast(Shown(notification, call, newest, now))
        while (shown.size > MAX_SHOWN) shown.removeFirst()
        forgetLater()
        return true
    }

    /** This call already had its label. */
    @Synchronized fun knows(call: Long): Boolean {
        forgetOld(elapsed())
        return handled.any { it.first == call }
    }

    /** Calls and notifications remembered now (tests). */
    @Synchronized internal fun remembered(): Int = handled.size + shown.size

    /** Forgets calls and notifications remembered for [HANDLED_MILLIS]. */
    private fun forgetOld(now: Long) {
        while (handled.firstOrNull()?.let { now - it.second >= HANDLED_MILLIS } == true) handled.removeFirst()
        while (shown.firstOrNull()?.let { now - it.readAt >= HANDLED_MILLIS } == true) shown.removeFirst()
    }

    /** A timer runs while anything is remembered: forgotten in time, even when nothing else happens. */
    private var forgetting = false

    /** Under the lock, after remembering something. */
    private fun forgetLater() {
        if (forgetting) return
        forgetting = true
        later(HANDLED_MILLIS) { forgetDue() }
    }

    private fun forgetDue() {
        val next = synchronized(this) {
            forgetting = false
            val now = elapsed()
            forgetOld(now)
            val oldest = listOfNotNull(handled.firstOrNull()?.second, shown.firstOrNull()?.readAt).minOrNull() ?: return
            forgetting = true
            (HANDLED_MILLIS - (now - oldest)).coerceAtLeast(1)
        }
        later(next) { forgetDue() }
    }

    /** Labels not yet reported or dropped. */
    @Synchronized fun waiting(): Int = labels.size

    /** The listener saw a label for [call]. False when the call already had one: once per call. */
    fun seen(call: RingingCall): Boolean {
        val label = synchronized(this) {
            if (knows(call.key)) return false
            handled.addLast(call.key to elapsed())
            while (handled.size > MAX_CALLS) handled.removeFirst()
            forgetLater()
            if (labels.size >= MAX_CALLS) finish(labels.first(), TIMED_OUT)
            log(SEEN)
            Label(call.key, call.sipCallId, call.onPixel, elapsed()).also { labels += it }
        }
        later(WINDOW_MILLIS) { expire() }
        resolve(label)
        return true
    }

    /** Takes the INVITE's Call-ID when it exists, asking again every [CALL_ID_STEP_MILLIS] up to the wait. */
    private fun resolve(label: Label) {
        val due = synchronized(this) {
            if (label !in labels || label.spam != null) return
            val waited = elapsed() - label.seenAt
            // A late look, whatever it would find, is too late.
            if (waited > CALL_ID_WAIT_MILLIS) {
                finish(label, NO_CALL_ID)
                return
            }
            val id = try { label.callId?.invoke() } catch (_: RuntimeException) { null }
            when {
                id != null && sipCallId(id) -> {
                    label.spam = Spam(id)
                    label.callId = null
                    label.dueAt = elapsed()
                    0L
                }
                // Another shape is never reported; without an INVITE in time there is nothing to name.
                id != null || waited >= CALL_ID_WAIT_MILLIS -> {
                    finish(label, NO_CALL_ID)
                    null
                }
                else -> {
                    later(CALL_ID_STEP_MILLIS) { resolve(label) }
                    null
                }
            }
        }
        due?.let { wake?.invoke(it) }
    }

    /** The label due now, for the exchange about to start; null for none. At most one per exchange. */
    @Synchronized fun take(): SpamTry? {
        val now = elapsed()
        prune(now)
        val label = labels.firstOrNull { it.spam != null && !it.taken && now >= it.dueAt } ?: return null
        label.taken = true
        label.tries++
        return SpamTry(checkNotNull(label.spam)) { settle(label, it) }
    }

    private fun settle(label: Label, outcome: SpamOutcome) {
        val due = synchronized(this) {
            if (label !in labels || !label.taken) return
            label.taken = false
            when (outcome) {
                SpamOutcome.reported -> finish(label, REPORTED)
                SpamOutcome.notAccepted -> finish(label, NOT_ACCEPTED)
                SpamOutcome.refused -> finish(label, REFUSED)
                SpamOutcome.retry -> {
                    val now = elapsed()
                    val delay = RETRY_MILLIS.getOrNull(label.tries - 1)
                    if (!onPixel(label)) finish(label, CALL_ENDED)
                    else if (delay == null || now + delay - label.seenAt >= WINDOW_MILLIS) finish(label, TIMED_OUT)
                    else {
                        label.dueAt = now + delay
                        return@synchronized delay
                    }
                }
            }
            null
        }
        due?.let { wake?.invoke(it) }
    }

    /** Unpairing: every waiting label goes, and every call remembered as labelled. */
    @Synchronized fun clear() {
        labels.toList().forEach { finish(it, REFUSED) }
        handled.clear()
        shown.clear()
    }

    /** A label waits for an exchange now: the poll loop runs again at once ([take]). */
    @Synchronized fun due(): Boolean {
        val now = elapsed()
        prune(now)
        return labels.any { it.spam != null && !it.taken && now >= it.dueAt }
    }

    /** Drops labels past their window, and retries for a call that left the Pixel. */
    private fun prune(now: Long) {
        expire(now)
        labels.filter { !it.taken && it.tries > 0 && !onPixel(it) }.forEach { finish(it, CALL_ENDED) }
    }

    private fun onPixel(label: Label): Boolean = try { label.onPixel?.invoke() == true } catch (_: RuntimeException) { false }

    /** Drops labels no exchange holds whose window has passed. */
    @Synchronized fun expire() = expire(elapsed())

    private fun expire(now: Long) {
        labels.filter { !it.taken && now - it.seenAt >= WINDOW_MILLIS }.forEach { finish(it, TIMED_OUT) }
    }

    private fun finish(label: Label, line: String) {
        labels.remove(label)
        label.callId = null
        label.onPixel = null
        log(line)
    }

    companion object {
        const val CALL_ID_WAIT_MILLIS = 5_000L
        const val CALL_ID_STEP_MILLIS = 100L
        /** The waits before the second, third and fourth try. */
        val RETRY_MILLIS = listOf(1_000L, 2_000L, 4_000L)
        const val WINDOW_MILLIS = 30_000L
        /** Labels kept at once, and calls remembered as labelled. */
        const val MAX_CALLS = 4
        /** How long a call is remembered as labelled: longer than any ring (Gateway gives up after 65 s). */
        const val HANDLED_MILLIS = 120_000L
        /** Notifications remembered as read for a call. */
        const val MAX_SHOWN = 8

        const val SEEN = "spam label seen"
        const val REPORTED = "spam label reported"
        const val DROPPED = "spam label dropped: "
        const val NO_CALL_ID = DROPPED + "no call id"
        const val NOT_ACCEPTED = DROPPED + "not accepted"
        const val REFUSED = DROPPED + "refused"
        const val TIMED_OUT = DROPPED + "timed out"
        const val CALL_ENDED = DROPPED + "call ended"
    }
}
