package nl.digitalpals.link.gateway

import java.io.IOException
import nl.digitalpals.link.gateway.contract.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The unforwarded calls: their fixed words, the persisted ring, the report queue and the `missed` field. */
class MissedCallsTest {
    @After fun forget() = DiagnosticLog.clear()

    private class Lines(var text: String? = null) : MissedLines {
        var failRead = false
        var failWrite = false
        var writes = 0
        override fun read(): String? {
            if (failRead) throw IOException("private")
            return text
        }
        override fun write(text: String) {
            writes++
            if (failWrite) throw IOException("private")
            this.text = text
        }
    }

    @Test fun everyReasonIsAFixedWordWithoutDigits() {
        val word = Regex("^[a-z][a-z_]{0,31}$")
        for (reason in Unforwarded.entries) {
            assertTrue(reason.name, word.matches(reason.name))
            assertTrue(reason.name, missedReason(reason.name))
        }
        // What can pass while the call rings is offered again; the rest is final.
        assertEquals(setOf(Unforwarded.no_endpoint, Unforwarded.endpoint_closed, Unforwarded.sim_unknown,
            Unforwarded.no_handler, Unforwarded.not_ready, Unforwarded.not_ringing, Unforwarded.not_admitted,
            Unforwarded.bridge_busy, Unforwarded.bridge_not_ready, Unforwarded.bridge_stopping), Unforwarded.entries.filter { it.passing }.toSet())
        for (refused in listOf("", "Not_admitted", "_x", "x1", "not admitted", "not-admitted", "a".repeat(33))) {
            assertFalse(refused, missedReason(refused))
        }
        assertTrue(missedReason("a".repeat(32)))
    }

    @Test fun onlyFixedCallNotesReachTheDiagnosticLog() {
        for (kept in listOf("call waiting reason=not_admitted", "call left reason=sip_failed", "call offered attempt=3",
            "call adopted reason=no_endpoint", "call rejected reason=line_busy", "call emergency check=failed")) {
            assertTrue(kept, callNote(kept))
        }
        // The call side's free-form lines stay in logcat, even redacted, and no number fits a note.
        for (refused in listOf("refusing cellular call before dialing: bridge_not_ready",
            "cell c1234 releasing without rejecting: no answer", "s1: cellular <none> -> sip [redacted]",
            "gateway unavailable: Connection refused", "call left reason=+31612345678", "call offered attempt=123",
            "call from 06-1234 5678", "call left reason=Not_ready", "call left reason=not ready",
            "call left reason=" + "a".repeat(33), "call left", "+31612345678", "")) {
            assertFalse(refused, callNote(refused))
        }
    }

    @Test fun anUnforwardedCallsLineHoldsFixedWordsAndItsRing() {
        assertEquals("call unforwarded end=missed reason=not_admitted ringMs=24300",
            MissedEntry(1_765_000_000_000, MissedEnd.missed, Unforwarded.not_admitted, 24_300).line())
        for (end in MissedEnd.entries) for (reason in Unforwarded.entries) for (ring in listOf(0L, MAX_MISSED_RING_MS)) {
            val line = MissedEntry(MAX_LOG_AT, end, reason, ring).line()
            assertTrue(line, logText(line))
            // The only digits are its ring: the reason part never carries any.
            assertFalse(line, line.substringBefore(" ringMs=").any(Char::isDigit))
            assertEquals(line, LogLine(MAX_LOG_AT, line).text)
        }
        assertThrows(IllegalArgumentException::class.java) { MissedEntry(0, MissedEnd.missed, Unforwarded.no_route, 0) }
        assertThrows(IllegalArgumentException::class.java) {
            MissedEntry(1, MissedEnd.missed, Unforwarded.no_route, MAX_MISSED_RING_MS + 1)
        }
    }

    @Test fun theRingKeepsTheLastTwentyAcrossRestarts() {
        val lines = Lines()
        val log = MissedLog(lines)
        assertTrue(log.entries().isEmpty())
        val all = (1..25).map {
            MissedEntry(1_765_000_000_000 + it, MissedEnd.entries[it % 3], Unforwarded.entries[it % Unforwarded.entries.size], it * 1000L)
        }
        all.forEach(log::add)
        assertEquals(all.takeLast(MissedLog.MAX_ENTRIES), log.entries())
        assertEquals(25, lines.writes)
        // Fixed words, times and durations only, one call a line.
        assertEquals(MissedLog.MAX_ENTRIES, checkNotNull(lines.text).lines().size)
        assertTrue(checkNotNull(lines.text).lines().all { Regex("^[0-9]+ [a-z]+ [a-z_]+ [0-9]+$").matches(it) })
        // The next process reads them back, oldest first; a damaged line is skipped, never guessed.
        assertEquals(all.takeLast(MissedLog.MAX_ENTRIES), MissedLog(lines).entries())
        lines.text = "1765000000001 missed not_admitted 24300\ngarbage\n1765000000002 rang not_admitted 1\n" +
            "1765000000003 missed made_up 1\n1765000000004 answered sip_failed 700000\n1765000000005 declined no_route 5"
        assertEquals(listOf(MissedEntry(1_765_000_000_001, MissedEnd.missed, Unforwarded.not_admitted, 24_300),
            MissedEntry(1_765_000_000_005, MissedEnd.declined, Unforwarded.no_route, 5)), MissedLog(lines).entries())
        // Storage that fails loses the ring, never a call's report or the process.
        lines.failRead = true
        assertTrue(MissedLog(lines).entries().isEmpty())
        val failing = MissedLog(Lines().apply { failWrite = true })
        failing.add(all.first())
        assertEquals(listOf(all.first()), failing.entries())
    }

    @Test fun theDiagnosticLogTakesEarlierLinesInTimeOrder() {
        DiagnosticLog.add("now one", at = 1_765_000_000_500)
        DiagnosticLog.add("now two", at = 1_765_000_000_900)
        DiagnosticLog.addAll(listOf(LogLine(1_765_000_000_100, "call unforwarded end=missed reason=no_endpoint ringMs=25000"),
            LogLine(1_765_000_000_700, "call unforwarded end=answered reason=not_admitted ringMs=4000")))
        assertEquals(listOf("call unforwarded end=missed reason=no_endpoint ringMs=25000", "now one",
            "call unforwarded end=answered reason=not_admitted ringMs=4000", "now two"), DiagnosticLog.snapshot().map { it.text })
        // Never more than the newest MAX_LOG_LINES.
        repeat(MAX_LOG_LINES) { DiagnosticLog.add("line", at = 1_765_000_001_000 + it) }
        DiagnosticLog.addAll(listOf(LogLine(1_765_000_000_000, "too old to keep")))
        assertEquals(MAX_LOG_LINES, DiagnosticLog.snapshot().size)
        assertTrue(DiagnosticLog.snapshot().all { it.text == "line" })
    }

    /** One process start: the ring's calls come first in the diagnostic log; a new call joins both and the report queue. */
    @Test fun theLastUnforwardedCallsOutliveTheProcess() {
        val earlier = MissedEntry(1_765_000_000_000, MissedEnd.missed, Unforwarded.no_endpoint, 25_000)
        val lines = Lines(earlier.record())
        DiagnosticLog.add("gateway started", at = 1_765_000_100_000)
        PixelMissedCalls.start(lines)
        PixelMissedCalls.start(Lines("1765000000001 declined no_route 1")) // Once per process.
        assertEquals(listOf(earlier.line(), "gateway started"), DiagnosticLog.snapshot().map { it.text })
        assertEquals(listOf(earlier), PixelMissedCalls.recent())

        PixelMissedCalls.record(MissedEnd.answered, Unforwarded.not_admitted, 4_000, endedElapsedMs = 50_000, at = 1_765_000_200_000)
        assertEquals("call unforwarded end=answered reason=not_admitted ringMs=4000", DiagnosticLog.snapshot().last().text)
        assertEquals(2, checkNotNull(lines.text).lines().size)
        val pending = checkNotNull(PixelMissedCalls.peekForReport(55_000))
        assertEquals(MissedEnd.answered, pending.end)
        assertEquals("not_admitted", pending.reason)
        assertEquals(4_000, pending.ringMs)
        assertEquals(5_000, pending.agoMs)
        // Answered, it goes; forgetting the pairing empties the queue but keeps the ring.
        PixelMissedCalls.acknowledge(pending.seq)
        assertNull(PixelMissedCalls.peekForReport(55_000))
        PixelMissedCalls.record(MissedEnd.missed, Unforwarded.bridge_not_ready, 9_000, endedElapsedMs = 60_000, at = 1_765_000_300_000)
        PixelMissedCalls.clear()
        assertNull(PixelMissedCalls.peekForReport(61_000))
        assertEquals(3, PixelMissedCalls.recent().size)
    }

    /** A call that rang across an unpairing, recorded for the old pairing, never reaches the new one's queue. */
    @Test fun aCallRecordedForAnOldPairingIsDropped() {
        val store = MissedCallStore()
        val old = store.pairing
        assertEquals(1, store.record(MissedEnd.missed, Unforwarded.not_admitted, 1_000, endedElapsedMs = 10_000, pairing = old))
        store.clear()
        val current = store.pairing
        assertNotEquals(old, current)
        assertNull(store.record(MissedEnd.missed, Unforwarded.not_admitted, 2_000, endedElapsedMs = 11_000, pairing = old))
        assertNull(store.peekForReport(12_000))
        // The new pairing's own calls queue as before.
        assertNotNull(store.record(MissedEnd.missed, Unforwarded.no_endpoint, 3_000, endedElapsedMs = 11_500, pairing = current))
        assertEquals(3_000L, checkNotNull(store.peekForReport(12_000)).ringMs)
    }

    @Test fun theReportQueueSendsOldestFirstForAnHourAtMost() {
        val store = MissedCallStore()
        assertNull(store.peekForReport(0))
        assertEquals(1, store.record(MissedEnd.missed, Unforwarded.not_admitted, 24_300, endedElapsedMs = 10_000))
        assertEquals(2, store.record(MissedEnd.declined, Unforwarded.sip_failed, MAX_MISSED_RING_MS + 5, endedElapsedMs = 20_000))
        val first = checkNotNull(store.peekForReport(15_200))
        assertEquals(1, first.seq)
        assertEquals(MissedEnd.missed, first.end)
        assertEquals("not_admitted", first.reason)
        assertEquals(24_300, first.ringMs)
        assertEquals(5_200, first.agoMs)
        // Still unanswered, the same one goes again; answered, the next one.
        assertEquals(1, checkNotNull(store.peekForReport(15_300)).seq)
        store.acknowledge(1)
        val second = checkNotNull(store.peekForReport(20_000 + MAX_CALL_AGO_MS))
        assertEquals(2, second.seq)
        assertEquals(MAX_MISSED_RING_MS, second.ringMs)
        assertEquals(MAX_CALL_AGO_MS, second.agoMs)
        // An hour after it ended it is dropped unsent, as is one dated after now.
        assertNull(store.peekForReport(20_001 + MAX_CALL_AGO_MS))
        assertEquals(3, store.record(MissedEnd.missed, Unforwarded.no_endpoint, 1, endedElapsedMs = 50_000))
        assertNull(store.peekForReport(40_000))
        assertNull(store.peekForReport(50_000))
        // Only the newest few wait.
        repeat(MissedCallStore.MAX_PENDING + 3) { store.record(MissedEnd.missed, Unforwarded.no_endpoint, 1, endedElapsedMs = 100_000) }
        assertEquals(7, checkNotNull(store.peekForReport(100_000)).seq)
        store.clear()
        assertNull(store.peekForReport(100_000))
        // The sequence wraps within the contract's range.
        val wrapping = MissedCallStore()
        repeat(MAX_CALL_SEQ - 1) { wrapping.record(MissedEnd.missed, Unforwarded.no_endpoint, 1, 0) }
        assertEquals(MAX_CALL_SEQ, wrapping.record(MissedEnd.missed, Unforwarded.no_endpoint, 1, 0))
        assertEquals(1, wrapping.record(MissedEnd.missed, Unforwarded.no_endpoint, 1, 0))
    }

    /** A report with [missed] (its JSON) as its last field, as a Gateway sends it. */
    private fun reportWith(missed: String): ByteArray {
        val nonce = checkNotNull(decode<Challenge>(checkNotNull(javaClass.getResource("/challenge.json")).readText().trimEnd()
            .encodeToByteArray())).nonce
        val base = Readiness(Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready).report(nonce)
        return (encode(base).decodeToString().dropLast(1) + ""","missed":$missed}""").encodeToByteArray()
    }

    @Test fun theMissedFieldHasOneExactForm() {
        val wire = """{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}"""
        val missed = checkNotNull(decode<Report>(reportWith(wire))).missed
        assertEquals(3, missed?.seq)
        assertEquals(MissedEnd.missed, missed?.end)
        assertEquals("not_admitted", missed?.reason)
        assertEquals(24_300L, missed?.ringMs)
        assertEquals(5_200L, missed?.agoMs)
        val nonce = checkNotNull(decode<Report>(reportWith(wire))).nonce
        val made = Readiness(Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready)
            .report(nonce, missed = MissedCall(3, MissedEnd.missed, "not_admitted", 24_300, 5_200))
        assertTrue(encode(made).decodeToString().endsWith(""","missed":$wire}"""))
        assertTrue(reportWith(wire).contentEquals(encode(made)))
        for (end in MissedEnd.entries) {
            assertEquals(end, decode<Report>(reportWith(wire.replace("\"missed\"", "\"${end.name}\"")))?.missed?.end)
        }
        for (bad in listOf(
            wire.replace("\"seq\":3", "\"seq\":0"), wire.replace("\"seq\":3", "\"seq\":1000000"),
            wire.replace("\"end\":\"missed\"", "\"end\":\"rang\""), wire.replace("not_admitted", "Not_admitted"),
            wire.replace("not_admitted", "x1"), wire.replace("not_admitted", "a".repeat(33)),
            wire.replace("24300", "600001"), wire.replace("24300", "-1"), wire.replace("5200", "3600001"),
            wire.replace("5200", "-1"), wire.dropLast(1) + ""","number":"+31612345678"}""",
            wire.replace("\"agoMs\":5200", "\"agoMs\":5200.0"), """{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300}""",
            """{"end":"missed","seq":3,"reason":"not_admitted","ringMs":24300,"agoMs":5200}""", "null",
        )) {
            assertNull(bad, decode<Report>(reportWith(bad)))
        }
        val widest = MissedCall(MAX_CALL_SEQ, MissedEnd.declined, "a".repeat(32), MAX_MISSED_RING_MS, MAX_CALL_AGO_MS)
        assertNotNull(decode<Report>(encode(made.let {
            Readiness(Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready).report(nonce, missed = widest)
        })))
    }
}
