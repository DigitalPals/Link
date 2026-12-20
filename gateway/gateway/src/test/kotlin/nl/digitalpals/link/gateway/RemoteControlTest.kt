package nl.digitalpals.link.gateway

import nl.digitalpals.link.gateway.contract.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Link's remote control on the Pixel (contract README, "Remote control"), without Android or Link. */
class RemoteControlTest {
    /** Storage that outlives a [RemoteControl], like the Pixel's across a restart of its process. */
    private class Disk : CommandMarks {
        var saved: CommandMark? = null
        var fail = false
        override fun read() = saved
        override fun write(mark: CommandMark) {
            if (fail) error("disk")
            saved = mark
        }
    }

    private val disk = Disk()
    private val lines = mutableListOf<String>()
    private val ran = mutableListOf<CommandKind>()
    /** Answers each run with this outcome; null keeps it running until [finish] is called. */
    private var answer: CommandOutcome? = CommandOutcome.done
    private var finish: (CommandOutcome) -> Unit = {}
    private val runner = CommandRunner { kind, done ->
        ran += kind
        finish = done
        answer?.let(done)
    }

    private fun control() = RemoteControl(disk) { lines += it }.also { it.runner = runner }

    private val restart = Command("0f1e2d3c4b5a6978", CommandKind.restart)
    private val logs = Command("1a2b3c4d5e6f7081", CommandKind.send_logs)

    @After fun forget() = DiagnosticLog.clear()

    @Test fun eachIdRunsOnceAndItsOutcomeGoesUntilAnswered() {
        val remote = control()
        assertNull(remote.result())
        remote.take(restart)
        remote.take(restart) // Link repeats it in each challenge until the outcome arrives.
        assertEquals(listOf(CommandKind.restart), ran)
        val result = checkNotNull(remote.result())
        assertEquals(restart.id, result.id)
        assertEquals(CommandOutcome.done, result.outcome)
        // Sent in each report until one is answered; another id's answer changes nothing.
        remote.reported(logs.id)
        assertNotNull(remote.result())
        remote.reported(restart.id)
        assertNull(remote.result())
        remote.take(restart)
        assertEquals(1, ran.size)
        assertEquals(listOf("command kind=restart", "command kind=restart outcome=done"), lines)
    }

    @Test fun aRestartOfTheProcessNeverRunsACommandTwice() {
        answer = null
        control().take(restart)
        assertEquals(CommandMark(restart.id, null), disk.saved)
        // The process ended while it ran: the next one fails it, sends that, and never runs it again.
        val next = control()
        assertEquals(CommandOutcome.failed, next.result()?.outcome)
        next.take(restart)
        assertEquals(1, ran.size)
        next.reported(restart.id)
        assertEquals(CommandMark(restart.id, CommandOutcome.failed, reported = true), disk.saved)
        // An outcome saved before the process ended still goes, once.
        answer = CommandOutcome.update_installing
        next.take(Command("2b3c4d5e6f708192", CommandKind.check_update))
        val third = control()
        assertEquals(CommandOutcome.update_installing, third.result()?.outcome)
        third.reported("2b3c4d5e6f708192")
        assertNull(control().result())
    }

    @Test fun anOutcomeArrivesLaterFromAnyThread() {
        answer = null
        val remote = control()
        remote.take(logs)
        assertNull("running", remote.result())
        val worker = Thread { finish(CommandOutcome.failed) }
        worker.start()
        worker.join()
        finish(CommandOutcome.done) // Only the first answer counts.
        assertEquals(CommandOutcome.failed, remote.result()?.outcome)
        // A newer id replaces one still running; a late answer for the old one changes nothing.
        remote.take(restart)
        val old = finish
        remote.take(Command("2b3c4d5e6f708192", CommandKind.check_update))
        old(CommandOutcome.done)
        assertNull(remote.result())
        finish(CommandOutcome.update_waiting)
        assertEquals("2b3c4d5e6f708192", remote.result()?.id)
        assertEquals(CommandOutcome.update_waiting, remote.result()?.outcome)
    }

    @Test fun withoutARunnerOrStorageACommandFailsWithoutRunning() {
        val remote = RemoteControl(disk) { lines += it }
        remote.take(restart)
        assertEquals(CommandOutcome.failed, remote.result()?.outcome)
        disk.fail = true
        val failing = control()
        failing.take(logs)
        assertTrue(ran.isEmpty())
        assertEquals(CommandResult(logs.id, CommandOutcome.failed).id, failing.result()?.id)
        assertEquals(CommandOutcome.failed, failing.result()?.outcome)
        // A runner that throws fails its command.
        disk.fail = false
        val throwing = RemoteControl(disk).apply { this.runner = CommandRunner { _, _ -> error("private") } }
        throwing.take(restart)
        assertEquals(CommandOutcome.failed, throwing.result()?.outcome)
    }

    @Test fun theDiagnosticLogKeepsFixedWordsOnly() {
        DiagnosticLog.add("link=paired calls=eligible texts=eligible", at = 1_765_000_000_000)
        DiagnosticLog.add("Link asked for 80%")
        for (refused in listOf("", "x".repeat(MAX_LOG_TEXT + 1), "from +31612345678", "café", "tab\there")) {
            DiagnosticLog.add(refused)
        }
        DiagnosticLog.add("too early", at = 0)
        assertEquals(listOf("link=paired calls=eligible texts=eligible", "Link asked for 80%"), DiagnosticLog.snapshot().map { it.text })
        assertEquals(1_765_000_000_000, DiagnosticLog.snapshot().first().at)
        repeat(MAX_LOG_LINES + 5) { DiagnosticLog.add("line $it") }
        val kept = DiagnosticLog.snapshot()
        assertEquals(MAX_LOG_LINES, kept.size)
        assertEquals("line 5", kept.first().text)
        // RemoteControl writes there by default.
        RemoteControl(disk).apply { runner = this@RemoteControlTest.runner }.take(restart)
        assertEquals("command kind=restart outcome=done", DiagnosticLog.snapshot().last().text)
    }
}
