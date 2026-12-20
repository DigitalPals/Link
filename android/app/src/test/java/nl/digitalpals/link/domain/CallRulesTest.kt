package nl.digitalpals.link.domain

import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.EndReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallRulesTest {
    private fun view(version: Long, state: String, device: String, direction: String = "inbound", reason: String? = null) =
        CallView("c", version, direction, state, reason, device, createdAt = "2026-12-10T21:04:05Z")

    @Test
    fun highestVersionWins() {
        assertTrue(CallRules.newer(null, view(1, "ringing", "ringing")))
        assertTrue(CallRules.newer(view(1, "ringing", "ringing"), view(2, "ended", "cleared")))
        assertFalse(CallRules.newer(view(2, "ended", "cleared"), view(1, "ringing", "ringing")))
        assertFalse(CallRules.newer(view(2, "ended", "cleared"), view(2, "ended", "cleared")))
    }

    @Test
    fun phases() {
        assertEquals(CallPhase.RINGING, CallRules.phaseOf(view(1, "ringing", "ringing")))
        assertEquals(CallPhase.ANSWERING, CallRules.phaseOf(view(2, "answering", "answered")))
        assertEquals(CallPhase.CONNECTED, CallRules.phaseOf(view(3, "connected", "answered")))
        assertEquals(CallPhase.ENDED, CallRules.phaseOf(view(3, "answering", "answered_elsewhere")))
        assertEquals(CallPhase.CALLING, CallRules.phaseOf(view(1, "dialing", "originator", "outbound")))
        assertEquals(CallPhase.CONNECTED, CallRules.phaseOf(view(2, "connected", "originator", "outbound")))
        assertEquals(CallPhase.ENDED, CallRules.phaseOf(view(3, "ended", "originator", "outbound", "remote_busy")))
    }

    @Test
    fun stopsRingingAndSaysWhy() {
        assertFalse(CallRules.stopsRinging(view(1, "ringing", "ringing")))
        assertTrue(CallRules.stopsRinging(view(2, "answering", "answered_elsewhere")))
        assertEquals("Answered on another phone", CallRules.endOf(view(2, "answering", "answered_elsewhere")).title)
        val missed = CallRules.endOf(view(3, "ended", "cleared", reason = "caller_cancelled"))
        assertEquals(CallEnd("Missed call", "the caller hung up", missed = true), missed)
        assertEquals("Declined", CallRules.endOf(view(2, "ringing", "declined")).title)
        assertEquals("Busy", CallRules.endOf(view(3, "ended", "originator", "outbound", "remote_busy")).title)
        assertEquals("No answer", CallRules.endedCall(Direction.OUTBOUND, EndReason.TIMEOUT).title)
        assertEquals(CallRules.ANSWERED_ELSEWHERE, CallRules.endOfPush(EndReason.ANSWERED_ELSEWHERE))
        assertTrue(CallRules.endOfPush(EndReason.TIMEOUT).missed)
        assertFalse(CallRules.ANSWERED_ELSEWHERE.missed)
    }

    @Test
    fun liveScreensNeverNameAnotherPhone() {
        // Design README 2.1: the contract carries no device names for live calls.
        for (r in EndReason.entries) {
            val texts = listOfNotNull(CallRules.endOfPush(r).title, CallRules.endOfPush(r).detail, CallRules.reasonText(r))
            texts.forEach { assertFalse(it, it.contains("iPhone") || it.contains("Galaxy")) }
        }
    }

    @Test
    fun codecAndTimer() {
        assertEquals("HD voice · G.722", CallRules.codecLabel("G722"))
        assertEquals("HD voice · Opus", CallRules.codecLabel("opus"))
        assertEquals("G.711", CallRules.codecLabel("PCMA"))
        assertNull(CallRules.codecLabel(null))
        assertTrue(CallRules.isHd("g722"))
        assertFalse(CallRules.isHd("pcma"))
        assertEquals("00:00", CallRules.timer(0))
        assertEquals("03:12", CallRules.timer(192_000))
        assertEquals("1:02:03", CallRules.timer(3_723_000))
    }
}
