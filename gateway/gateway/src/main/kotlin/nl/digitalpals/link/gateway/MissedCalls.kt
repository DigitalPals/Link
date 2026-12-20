package nl.digitalpals.link.gateway

import java.util.ArrayDeque
import nl.digitalpals.link.gateway.contract.*

/**
 * Why the Gateway didn't hand an incoming call to Link: one fixed word each, the same in the Pixel's
 * logs, its diagnostic log and a report's [MissedCall.reason]. A [passing] one can clear while the call
 * still rings, so the call is offered again (within its window and attempts); the others are final.
 */
enum class Unforwarded(val passing: Boolean = false) {
    /** No call side ran when the call arrived: calling off, or its runtime restarting. */
    no_endpoint(true),
    /** The call side was closing when the call arrived. */
    endpoint_closed(true),
    /** The paired SIM's phone account wasn't known yet. */
    sim_unknown(true),
    /** On another SIM than the paired one. */
    wrong_sim,
    /** On a slot the owner keeps for the phone app. */
    slot_excluded,
    /** Not a SIM call: a VoIP app's or an external one. */
    not_cellular,
    /** An emergency number. */
    emergency,
    /** A Link call already held the line. */
    line_busy,
    /** Another call was already on the Pixel. */
    foreign_call,
    /** The call bridge wasn't listening yet. */
    no_handler(true),
    /** Call control or audio wasn't ready. */
    not_ready(true),
    /** It wasn't ringing yet. */
    not_ringing(true),
    /** No fresh acknowledgement from Link, SIP not registered or the helper not running. */
    not_admitted(true),
    /** The bridge was still finishing its last call. */
    bridge_busy(true),
    /** The bridge's own check (Link's routes, SIP, the helper) refused it before dialing Link. */
    bridge_not_ready(true),
    /** The bridge was stopping. */
    bridge_stopping(true),
    /** The bridge had no route to Link. */
    no_route,
    /** Link was dialed, but its side never rang. */
    sip_failed,
}

/**
 * Where the cellular side tells what became of each incoming call it didn't hand to Link. Called on
 * Android's main thread; each must return at once.
 */
interface IncomingCalls {
    /** A fixed line: words from [Unforwarded] and small counts, never a number, name or identifier. */
    fun note(line: String) = Unit
    /** An incoming call on the selected SIM rang and ended at [endedElapsedMs] without Link taking it. */
    fun unforwarded(end: MissedEnd, reason: Unforwarded, ringMs: Long, endedElapsedMs: Long) = Unit
    /** A call waits for calling to come back: a poll now may let it through. At most once per call. */
    fun waiting() = Unit

    companion object {
        val NONE = object : IncomingCalls {}
    }
}

/**
 * Whether [line] is a fixed call note ([IncomingCalls.note]) the diagnostic log takes: `call`, a word
 * and one `key=value` with a fixed word or a count below 100, so no number, name or free text fits.
 * The call side's free-form lines (endpoint, leg and bridge, exception texts too) stay in logcat.
 */
fun callNote(line: String): Boolean = CALL_NOTE.matches(line) && logText(line)

private val CALL_NOTE = Regex("^call [a-z]{1,16} [a-z]{1,16}=([a-z][a-z_]{0,31}|[0-9]{1,2})$")

/** One unforwarded call as the Pixel keeps it: its end (wall clock, Unix ms), how it ended, why and how long it rang. */
data class MissedEntry(val at: Long, val end: MissedEnd, val reason: Unforwarded, val ringMs: Long) {
    init { require(at in 1..MAX_LOG_AT && ringMs in 0..MAX_MISSED_RING_MS) }

    /** Its diagnostic line: fixed words and its ring in milliseconds. */
    fun line() = "call unforwarded end=${end.name} reason=${reason.name} ringMs=$ringMs"

    /** One line of the persisted ring. */
    internal fun record() = "$at ${end.name} ${reason.name} $ringMs"

    internal companion object {
        fun parse(record: String): MissedEntry? = try {
            val (at, end, reason, ring) = record.split(' ').also { require(it.size == 4) }
            MissedEntry(at.toLong(), MissedEnd.valueOf(end), Unforwarded.valueOf(reason), ring.toLong())
        } catch (_: Exception) { null }
    }
}

/** Where the last unforwarded calls outlive this process: storage readable before the first unlock. */
interface MissedLines {
    fun read(): String?
    fun write(text: String)
}

/**
 * The last [MAX_ENTRIES] unforwarded calls, persisted so a restart still shows them in the diagnostic
 * log Link fetches with send_logs. Fixed words, times and durations only.
 */
class MissedLog(private val lines: MissedLines) {
    private val entries = ArrayDeque<MissedEntry>()

    init {
        val saved = try { lines.read() } catch (_: Exception) { null }
        saved?.lineSequence()?.mapNotNull(MissedEntry::parse)?.forEach(entries::addLast)
        while (entries.size > MAX_ENTRIES) entries.removeFirst()
    }

    @Synchronized fun add(entry: MissedEntry) {
        entries.addLast(entry)
        while (entries.size > MAX_ENTRIES) entries.removeFirst()
        try { lines.write(entries.joinToString("\n") { it.record() }) } catch (_: Exception) {}
    }

    @Synchronized fun entries(): List<MissedEntry> = entries.toList()

    companion object {
        const val MAX_ENTRIES = 20
    }
}

/**
 * The unforwarded calls waiting for a report to a Link that accepts [MISSED_FIELD]: oldest first, one
 * per report, each until a report carrying it is answered and at most an hour after it ended. Memory
 * only, like the calls' timing summaries. Each belongs to the [pairing] it was recorded for.
 */
class MissedCallStore {
    private class Pending(val seq: Int, val end: MissedEnd, val reason: Unforwarded, val ringMs: Long, val endedElapsedMs: Long)

    private var nextSeq = 1
    private val pending = ArrayDeque<Pending>()

    /** The pairing now: [clear] starts the next one. */
    @Volatile var pairing = 0L
        private set

    /**
     * Queues one call for [pairing], the one its sink was made for, and gives its seq. A call recorded
     * for a pairing since forgotten (a call that rang across an unpairing) is dropped: null.
     */
    @Synchronized fun record(end: MissedEnd, reason: Unforwarded, ringMs: Long, endedElapsedMs: Long,
                             pairing: Long = this.pairing): Int? {
        if (pairing != this.pairing) return null
        val seq = nextSeq
        nextSeq = if (nextSeq >= MAX_CALL_SEQ) 1 else nextSeq + 1
        pending.addLast(Pending(seq, end, reason, ringMs.coerceIn(0L, MAX_MISSED_RING_MS), endedElapsedMs))
        while (pending.size > MAX_PENDING) pending.removeFirst()
        return seq
    }

    /** The oldest one that ended within [MAX_CALL_AGO_MS] of [nowElapsedMs], dropping older ones first. */
    @Synchronized fun peekForReport(nowElapsedMs: Long): MissedCall? {
        while (pending.isNotEmpty()) {
            val head = pending.first()
            val ago = nowElapsedMs - head.endedElapsedMs
            if (ago in 0..MAX_CALL_AGO_MS) return MissedCall(head.seq, head.end, head.reason.name, head.ringMs, ago)
            pending.removeFirst()
        }
        return null
    }

    @Synchronized fun acknowledge(seq: Int) {
        pending.removeIf { it.seq == seq }
    }

    /** Forgets the queue, and ends its pairing: later calls recorded for it are dropped. */
    @Synchronized fun clear() {
        pending.clear()
        pairing++
    }

    companion object {
        const val MAX_PENDING = 8
    }
}

/**
 * This process's unforwarded calls: the report queue, the persisted ring and their diagnostic lines.
 * [start] once at process start, before any call, so earlier processes' lines come first.
 */
object PixelMissedCalls {
    private val store = MissedCallStore()
    @Volatile private var log: MissedLog? = null

    /** Loads the ring and puts its lines in [DiagnosticLog] at their own times. Once per process. */
    @Synchronized fun start(lines: MissedLines) {
        if (log != null) return
        val loaded = MissedLog(lines)
        log = loaded
        DiagnosticLog.addAll(loaded.entries().map { LogLine(it.at, it.line()) })
    }

    /** The pairing now, for a sink made for it: see [record]. */
    fun pairing(): Long = store.pairing

    /**
     * One unforwarded call ended now: kept in the ring and logged, and queued for Link unless it was
     * recorded for a pairing since forgotten ([pairing] when its sink was made).
     */
    fun record(end: MissedEnd, reason: Unforwarded, ringMs: Long, endedElapsedMs: Long,
               at: Long = System.currentTimeMillis(), pairing: Long = store.pairing) {
        store.record(end, reason, ringMs, endedElapsedMs, pairing)
        val entry = try { MissedEntry(at, end, reason, ringMs.coerceIn(0L, MAX_MISSED_RING_MS)) } catch (_: Exception) { return }
        log?.add(entry)
        DiagnosticLog.add(entry.line(), at)
    }

    fun peekForReport(nowElapsedMs: Long): MissedCall? = store.peekForReport(nowElapsedMs)
    fun acknowledge(seq: Int) = store.acknowledge(seq)
    /** Forgets the report queue when the pairing goes, and calls still recorded for it; the ring stays for the diagnostic log. */
    fun clear() = store.clear()
    fun recent(): List<MissedEntry> = log?.entries().orEmpty()
}
