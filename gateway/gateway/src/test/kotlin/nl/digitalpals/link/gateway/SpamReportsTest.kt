package nl.digitalpals.link.gateway

import nl.digitalpals.link.gateway.contract.sipCallId
import org.junit.Assert.*
import org.junit.Test

/**
 * Suspected spam labels on their way to Link (contract README, "When Gateway sends it"), with a fake
 * clock and timer: the wait for the INVITE's Call-ID, its form, once per call, and the retry and drop
 * schedule.
 */
class SpamReportsTest {
    private var now = 0L
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()
    private val lines = mutableListOf<String>()
    private val wakes = mutableListOf<Long>()
    private val reports = SpamReports({ now }, { delay, task -> timers += now + delay to task }) { lines += it }.apply {
        wake = { wakes += it }
    }

    /** Moves the clock on, running each timer when its time comes. */
    private fun advance(millis: Long) {
        val end = now + millis
        while (true) {
            val next = timers.filter { it.first <= end }.minByOrNull { it.first } ?: break
            timers.remove(next)
            now = maxOf(now, next.first)
            next.second()
        }
        now = end
    }

    private var callId: String? = null
    private var keys = 0L
    private fun call(key: Long = ++keys, onPixel: () -> Boolean = { true }, id: () -> String? = { callId }) =
        RingingCall(key, 0L, onPixel, id)

    @Test fun waitsForTheInvitesCallIdThenAsksForAnExchangeAtOnce() {
        assertTrue(reports.seen(call()))
        assertEquals(listOf(SpamReports.SEEN), lines)
        // No INVITE yet: nothing to send, and no exchange asked for.
        assertNull(reports.take())
        advance(300)
        assertTrue(wakes.isEmpty())
        callId = ID
        advance(SpamReports.CALL_ID_STEP_MILLIS)
        assertEquals(listOf(0L), wakes)
        val taken = checkNotNull(reports.take())
        assertEquals(ID, taken.spam.sipCallId)
        // One exchange takes it; the next sees nothing while it is out.
        assertNull(reports.take())
        taken.settle(SpamOutcome.reported)
        assertEquals(listOf(SpamReports.SEEN, SpamReports.REPORTED), lines)
        assertEquals(0, reports.waiting())
        assertNull(reports.take())
        // Never the Call-ID in a line or a message.
        assertEquals("SpamTry", taken.toString())
        lines.forEach { assertFalse(it, it.contains(ID)) }
    }

    @Test fun aCallIdAlreadyThereIsTakenRightAway() {
        callId = ID
        reports.seen(call())
        assertEquals(listOf(0L), wakes)
        assertEquals(ID, reports.take()?.spam?.sipCallId)
    }

    @Test fun withoutAnInviteWithinFiveSecondsTheLabelGoes() {
        reports.seen(call())
        advance(SpamReports.CALL_ID_WAIT_MILLIS - 1)
        assertEquals(1, reports.waiting())
        advance(1)
        assertEquals(listOf(SpamReports.SEEN, SpamReports.NO_CALL_ID), lines)
        assertEquals(0, reports.waiting())
        // A Call-ID that turns up later changes nothing.
        callId = ID
        advance(1_000)
        assertNull(reports.take())
        assertTrue(wakes.isEmpty())
    }

    /** The shared Call-ID vectors, through the real wiring: a valid one is sent, any other dropped at once. */
    @Test fun aCallIdOfAnotherShapeIsNeverSent() {
        val rows = checkNotNull(javaClass.getResource("/spam-call-ids.csv")).readText().lines().drop(1).filter { it.isNotEmpty() }
        assertTrue(rows.size > 20)
        for (row in rows) {
            val value = row.substringBeforeLast(',')
            val valid = row.substringAfterLast(',') == "true"
            assertEquals(row, valid, sipCallId(value))
            lines.clear()
            wakes.clear()
            val fresh = SpamReports({ now }, { delay, task -> timers += now + delay to task }) { lines += it }.apply {
                wake = { wakes += it }
            }
            fresh.seen(call { value })
            if (valid) {
                assertEquals(row, listOf(0L), wakes)
                assertEquals(row, value, fresh.take()?.spam?.sipCallId)
            } else {
                assertEquals(row, listOf(SpamReports.SEEN, SpamReports.NO_CALL_ID), lines)
                assertNull(row, fresh.take())
                assertTrue(row, wakes.isEmpty())
            }
        }
        // A failing read is no Call-ID yet: it waits.
        reports.seen(call { error("gone") })
        assertEquals(1, reports.waiting())
    }

    @Test fun oneLabelPerCall() {
        callId = ID
        val key = ++keys
        assertTrue(reports.seen(call(key)))
        // An update of the same notification sends nothing again, before or after the report.
        assertFalse(reports.seen(call(key)))
        assertTrue(reports.knows(key))
        reports.take()!!.settle(SpamOutcome.reported)
        assertFalse(reports.seen(call(key)))
        assertEquals(listOf(SpamReports.SEEN, SpamReports.REPORTED), lines)
        // The next call gets its own.
        assertTrue(reports.seen(call()))
        assertEquals(1, reports.waiting())
    }

    /** A fresh poll after 1, 2 and 4 seconds: four tries in all. */
    @Test fun retriesAfterOneTwoAndFourSecondsThenGivesUp() {
        callId = ID
        reports.seen(call())
        wakes.clear()
        for ((i, delay) in listOf(1_000L, 2_000L, 4_000L).withIndex()) {
            val taken = checkNotNull(reports.take()) { "try ${i + 1}" }
            advance(200)
            taken.settle(SpamOutcome.retry)
            assertEquals(delay, wakes.last())
            // Not before its time, whatever exchange runs meanwhile.
            advance(delay - 1)
            assertNull(reports.take())
            advance(1)
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L), wakes)
        checkNotNull(reports.take()).settle(SpamOutcome.retry)
        assertEquals(SpamReports.TIMED_OUT, lines.last())
        assertEquals(3, wakes.size)
        assertNull(reports.take())
        assertEquals(0, reports.waiting())
    }

    @Test fun noTryOnceThirtySecondsHavePassed() {
        callId = ID
        reports.seen(call())
        val slow = checkNotNull(reports.take())
        // A try that hung for most of the window: the next one would start too late.
        advance(29_500)
        slow.settle(SpamOutcome.retry)
        assertEquals(SpamReports.TIMED_OUT, lines.last())
        assertNull(reports.take())

        // A label no exchange took in time goes by itself.
        lines.clear()
        reports.seen(call())
        advance(SpamReports.WINDOW_MILLIS - 1)
        assertEquals(1, reports.waiting())
        advance(1)
        assertEquals(listOf(SpamReports.SEEN, SpamReports.TIMED_OUT), lines)
        assertNull(reports.take())
    }

    @Test fun refusalsAndAnOlderLinkDropTheLabel() {
        callId = ID
        for ((outcome, line) in listOf(SpamOutcome.refused to SpamReports.REFUSED, SpamOutcome.notAccepted to SpamReports.NOT_ACCEPTED)) {
            reports.seen(call())
            val taken = checkNotNull(reports.take())
            taken.settle(outcome)
            assertEquals(line, lines.last())
            assertNull(reports.take())
            // Settling again changes nothing.
            taken.settle(SpamOutcome.retry)
            assertNull(reports.take())
        }
        assertEquals(1, wakes.distinct().size)
    }

    @Test fun unpairingDropsEveryLabelEvenOneOut() {
        callId = ID
        reports.seen(call())
        val out = checkNotNull(reports.take())
        callId = null
        reports.seen(call())
        assertEquals(2, reports.waiting())
        reports.clear()
        assertEquals(0, reports.waiting())
        assertEquals(listOf(SpamReports.REFUSED, SpamReports.REFUSED), lines.takeLast(2))
        // The exchange that held one ends later: nothing comes back.
        out.settle(SpamOutcome.retry)
        callId = ID
        advance(SpamReports.WINDOW_MILLIS)
        assertNull(reports.take())
        assertEquals(listOf(0L), wakes)
    }

    /** The 5 s count from the label, even for a look that comes late: a busy thread is no excuse. */
    @Test fun aLateLookAfterFiveSecondsDropsTheLabel() {
        reports.seen(call())
        // The thread was busy: the next look runs at 6.1 s, when the INVITE's Call-ID is there.
        val look = timers.single { it.first == SpamReports.CALL_ID_STEP_MILLIS }
        timers.remove(look)
        now = 6_100
        callId = ID
        look.second()
        assertEquals(listOf(SpamReports.SEEN, SpamReports.NO_CALL_ID), lines)
        assertNull(reports.take())
        assertTrue(wakes.isEmpty())
        // At exactly 5 s it still counts.
        lines.clear()
        callId = null
        reports.seen(call())
        advance(SpamReports.CALL_ID_WAIT_MILLIS - SpamReports.CALL_ID_STEP_MILLIS)
        callId = ID
        advance(SpamReports.CALL_ID_STEP_MILLIS)
        assertEquals(listOf(SpamReports.SEEN), lines)
        assertEquals(ID, reports.take()?.spam?.sipCallId)
    }

    /**
     * Only an opaque number per call, and only as long as a call can ring: no label keeps the call,
     * its number or its runtime. Unpairing forgets them all.
     */
    @Test fun keepsNothingOfTheCall() {
        callId = ID
        var reads = 0
        val key = ++keys
        reports.seen(call(key) { reads++; callId })
        assertEquals(1, reads)
        // Once named, the Call-ID reader is let go: nothing asks it again.
        advance(SpamReports.WINDOW_MILLIS)
        assertEquals(1, reads)
        assertTrue(reports.knows(key))
        advance(SpamReports.HANDLED_MILLIS - SpamReports.WINDOW_MILLIS - 1)
        assertTrue(reports.knows(key))
        advance(1)
        assertFalse(reports.knows(key))
        // A label dropped without a Call-ID lets go of its reader too.
        callId = null
        reports.seen(call { reads++; callId })
        advance(SpamReports.CALL_ID_WAIT_MILLIS)
        val after = reads
        advance(SpamReports.WINDOW_MILLIS)
        assertEquals(after, reads)
        // Unpairing.
        val other = ++keys
        reports.seen(call(other))
        reports.clear()
        assertFalse(reports.knows(other))
        assertTrue(reports.seen(call(other)))
    }

    /** One label due and another's retry due: the loop learns there is more ([SpamReports.due]). */
    @Test fun saysWhenALabelIsDue() {
        assertFalse(reports.due())
        callId = ID
        reports.seen(call())
        reports.seen(call())
        assertTrue(reports.due())
        val first = checkNotNull(reports.take())
        assertTrue(reports.due())
        val second = checkNotNull(reports.take())
        assertFalse(reports.due())
        first.settle(SpamOutcome.retry)
        second.settle(SpamOutcome.reported)
        assertFalse(reports.due())
        advance(1_000)
        assertTrue(reports.due())
    }

    /**
     * Retries only while the call still rings or is active on the Pixel. For a call that has left
     * it, only the first try already due goes: never a retry that could cost the next call.
     */
    @Test fun retriesOnlyWhileTheCallIsOnThePixel() {
        callId = ID
        var onPixel = true
        reports.seen(call(onPixel = { onPixel }))
        checkNotNull(reports.take()).settle(SpamOutcome.retry)
        assertEquals(listOf(0L, 1_000L), wakes)
        // The call ends before the retry is due: no retry, and the loop isn't asked again.
        onPixel = false
        advance(1_000)
        assertFalse(reports.due())
        assertNull(reports.take())
        assertEquals(SpamReports.CALL_ENDED, lines.last())
        assertEquals(0, reports.waiting())
        // Ended during the try itself: no retry either.
        lines.clear()
        wakes.clear()
        var during = true
        reports.seen(call(onPixel = { during }))
        val taken = checkNotNull(reports.take())
        during = false
        taken.settle(SpamOutcome.retry)
        assertEquals(listOf(SpamReports.SEEN, SpamReports.CALL_ENDED), lines)
        assertEquals(listOf(0L), wakes)
        // Ended before the first try: that one try still goes, once.
        lines.clear()
        reports.seen(call(onPixel = { false }))
        assertTrue(reports.due())
        val first = checkNotNull(reports.take())
        assertEquals(ID, first.spam.sipCallId)
        first.settle(SpamOutcome.retry)
        assertEquals(listOf(SpamReports.SEEN, SpamReports.CALL_ENDED), lines)
        // When the check itself fails, the call counts as gone.
        lines.clear()
        reports.seen(call(onPixel = { error("closed") }))
        checkNotNull(reports.take()).settle(SpamOutcome.retry)
        assertEquals(SpamReports.CALL_ENDED, lines.last())
        // A reported label is done whatever the call does.
        reports.seen(call(onPixel = { false }))
        checkNotNull(reports.take()).settle(SpamOutcome.reported)
        assertEquals(SpamReports.REPORTED, lines.last())
    }

    /**
     * A notification speaks for one call: once read for a call, never for another, unless Google
     * Phone posted it again since. Bounded, forgotten after two minutes and on unpairing.
     */
    @Test fun aNotificationSpeaksForOneCall() {
        val first = 1L
        val second = 2L
        val note = 77L
        assertTrue(reports.claim(note, 1_000, first))
        assertTrue(reports.claim(note, 1_000, first))
        // Still on show, unchanged, as the next call rings: the first call's.
        assertFalse(reports.claim(note, 1_000, second))
        assertFalse(reports.claim(note, 900, second))
        // Another notification is free.
        assertTrue(reports.claim(78L, 1_000, second))
        // Posted again since: now the second call's, and no longer the first's.
        assertTrue(reports.claim(note, 2_800, second))
        assertFalse(reports.claim(note, 2_800, first))
        // Unpairing forgets them.
        reports.clear()
        assertTrue(reports.claim(note, 1_000, first))
        // Two minutes on, forgotten too.
        now += SpamReports.HANDLED_MILLIS
        assertTrue(reports.claim(note, 1_000, second))
        // At most a few remembered: the oldest go first.
        for (other in 100L until 100L + SpamReports.MAX_SHOWN) assertTrue(reports.claim(other, 1_000, first))
        assertTrue(reports.claim(note, 1_000, first))
    }

    /**
     * A notification's remembered post time only moves forward: an older callback that arrives after
     * a newer look never lets the newer one speak for the next call.
     */
    @Test fun aNotificationsPostTimeOnlyMovesForward() {
        assertTrue(reports.claim(77L, 500, 1L))
        // The queued callback for its earlier version arrives later.
        assertTrue(reports.claim(77L, 100, 1L))
        // The next call, the updated notification still on show: still the first call's.
        assertFalse(reports.claim(77L, 500, 2L))
        assertFalse(reports.claim(77L, 101, 2L))
        // Only one posted after everything remembered speaks for it.
        assertTrue(reports.claim(77L, 501, 2L))
        assertFalse(reports.claim(77L, 501, 1L))
    }

    /** Remembered calls and notifications go after two minutes, also while nothing else happens. */
    @Test fun forgetsOnATimerWhileIdle() {
        callId = ID
        reports.seen(call())
        assertTrue(reports.claim(77L, 100, 1L))
        assertEquals(2, reports.remembered())
        advance(SpamReports.HANDLED_MILLIS - 1)
        assertEquals(2, reports.remembered())
        advance(1)
        assertEquals(0, reports.remembered())
        // Something remembered later starts it again, each thing two minutes after its own time.
        assertTrue(reports.claim(78L, 100, 2L))
        advance(30_000)
        assertTrue(reports.claim(79L, 100, 3L))
        advance(SpamReports.HANDLED_MILLIS - 30_000)
        assertEquals(1, reports.remembered())
        advance(30_000)
        assertEquals(0, reports.remembered())
        // Nothing left: the timer stops.
        assertTrue(timers.isEmpty())
    }

    @Test fun howLinksAnswersCount() {
        assertEquals(SpamOutcome.reported, spamOutcome(200))
        for (status in listOf(null, 409, 429, 500, 502, 503, 599)) assertEquals("$status", SpamOutcome.retry, spamOutcome(status))
        for (status in listOf(400, 401, 403, 404, 413, 202, 204, 301)) assertEquals("$status", SpamOutcome.refused, spamOutcome(status))
    }

    @Test fun onlyFixedWords() {
        assertEquals("spam label seen", SpamReports.SEEN)
        assertEquals("spam label reported", SpamReports.REPORTED)
        assertEquals(
            listOf("no call id", "not accepted", "refused", "timed out", "call ended").map { "spam label dropped: $it" },
            listOf(SpamReports.NO_CALL_ID, SpamReports.NOT_ACCEPTED, SpamReports.REFUSED, SpamReports.TIMED_OUT,
                SpamReports.CALL_ENDED),
        )
    }

    private companion object {
        const val ID = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
    }
}
