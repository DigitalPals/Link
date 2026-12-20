package nl.digitalpals.link.gateway

import java.util.concurrent.atomic.AtomicBoolean
import nl.digitalpals.link.gateway.contract.*

/**
 * The last command this Pixel took: its id, its outcome (null while it runs) and whether a report
 * carrying that outcome was answered. Fixed words and a random id only.
 */
data class CommandMark(val id: String, val outcome: CommandOutcome?, val reported: Boolean = false) {
    init { require(commandId(id)) }
}

/** Where [CommandMark] outlives this process: storage readable before the first unlock. Writes are synchronous. */
interface CommandMarks {
    fun read(): CommandMark?
    fun write(mark: CommandMark)
}

/** Runs one command kind. Returns at once and calls [done] once, on any thread, with how it went. */
fun interface CommandRunner {
    fun run(kind: CommandKind, done: (CommandOutcome) -> Unit)
}

/**
 * Link's remote control on this Pixel (contract README, "Remote control"). Each command id runs at
 * most once: its mark is saved before it runs, so even a restart of this process never runs it
 * twice. A repeat in a later challenge gets the outcome it has. The outcome goes in each report
 * until one carrying it is answered. A command still running when this process ended failed.
 */
class RemoteControl(
    private val marks: CommandMarks,
    /** Fixed words for the diagnostic log. */
    private val log: (String) -> Unit = DiagnosticLog::add,
) {
    /** Runs the commands. Without one, each command fails at once. */
    @Volatile var runner: CommandRunner? = null

    private var mark: CommandMark? = null
    private var loaded = false

    /** The mark, read once per process. */
    private fun current(): CommandMark? {
        if (!loaded) {
            loaded = true
            mark = try { marks.read() } catch (_: Exception) { null }
            mark?.takeIf { it.outcome == null }?.let { save(it.copy(outcome = CommandOutcome.failed)) }
        }
        return mark
    }

    /** Saves [next] for this process and the next. False when storage refused it. */
    private fun save(next: CommandMark): Boolean {
        mark = next
        return try {
            marks.write(next)
            true
        } catch (_: Exception) { false }
    }

    /** Link's command from a challenge. A new id runs; a repeat changes nothing. */
    fun take(command: Command) {
        val runner = synchronized(this) {
            if (current()?.id == command.id) return
            val runner = runner
            // Saved first: without that mark a restart could run it again, so it doesn't run.
            if (!save(CommandMark(command.id, null)) || runner == null) {
                save(CommandMark(command.id, CommandOutcome.failed))
                log("command kind=${command.kind.name} outcome=failed")
                return
            }
            runner
        }
        log("command kind=${command.kind.name}")
        val once = AtomicBoolean()
        val done = { outcome: CommandOutcome ->
            if (once.compareAndSet(false, true)) finish(command, outcome)
        }
        try {
            runner.run(command.kind, done)
        } catch (_: Exception) {
            done(CommandOutcome.failed)
        }
    }

    private fun finish(command: Command, outcome: CommandOutcome) {
        synchronized(this) {
            if (current()?.id != command.id) return
            save(CommandMark(command.id, outcome))
        }
        log("command kind=${command.kind.name} outcome=${outcome.name}")
    }

    /** The outcome for the next report: one not yet answered. Null while it runs, or for none. */
    @Synchronized fun result(): CommandResult? =
        current()?.takeIf { it.outcome != null && !it.reported }?.let { CommandResult(it.id, it.outcome!!) }

    /** Link answered a report carrying [id]'s outcome. */
    @Synchronized fun reported(id: String) {
        val now = current() ?: return
        if (now.id == id && now.outcome != null && !now.reported) save(now.copy(reported = true))
    }
}

/**
 * This process's recent diagnostic lines, in memory only, for Link's send_logs: fixed words from
 * the Gateway's own lists, each checked against [logText] so no number, text, name or address
 * fits. The newest [MAX_LOG_LINES] are kept; a restart of the process starts again, with only the
 * last unforwarded calls ([PixelMissedCalls]) carried over.
 */
object DiagnosticLog {
    private val lines = ArrayDeque<LogLine>()

    /** Adds [text] at [at] (wall clock). A line that isn't fixed words is dropped, never trimmed into one. */
    @Synchronized fun add(text: String, at: Long = System.currentTimeMillis()) {
        if (!logText(text) || at !in 1..MAX_LOG_AT) return
        lines.addLast(LogLine(at, text))
        while (lines.size > MAX_LOG_LINES) lines.removeFirst()
    }

    /**
     * Adds lines kept from before this process (the last unforwarded calls), each at its own time:
     * merged by time with what is here, the newest [MAX_LOG_LINES] kept.
     */
    @Synchronized fun addAll(earlier: List<LogLine>) {
        if (earlier.isEmpty()) return
        val merged = (earlier.filter { logText(it.text) } + lines).sortedBy { it.at }
        lines.clear()
        merged.takeLast(MAX_LOG_LINES).forEach(lines::addLast)
    }

    /** The lines now, oldest first. */
    @Synchronized fun snapshot(): List<LogLine> = lines.toList()

    @Synchronized fun clear() = lines.clear()
}
