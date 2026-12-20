package nl.digitalpals.link.domain

import nl.digitalpals.link.api.EndReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PushTest {
    private val id = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70"
    private fun incoming(vararg extra: Pair<String, String>) =
        mapOf("v" to "1", "kind" to "call.incoming", "call_id" to id, "expires_at" to "1000", "sent_at_ms" to "940000") + extra

    @Test
    fun parsesAndRejects() {
        assertEquals(PushMessage(PushMessage.Kind.INCOMING, id, 1000, 940000, null), PushMessage.parse(incoming()))
        assertNull(PushMessage.parse(incoming("v" to "2")))
        assertNull(PushMessage.parse(incoming("kind" to "sms.incoming")))
        assertNull(PushMessage.parse(incoming("call_id" to "not-a-uuid")))
        assertNull(PushMessage.parse(incoming("call_id" to id.uppercase())))
        assertNull(PushMessage.parse(incoming("expires_at" to "soon")))
        // call.ended needs a reason; an unknown reason is kept as UNKNOWN.
        assertNull(PushMessage.parse(incoming("kind" to "call.ended")))
        assertEquals(EndReason.UNKNOWN, PushMessage.parse(incoming("kind" to "call.ended", "reason" to "new_reason"))!!.reason)
        assertEquals(EndReason.ANSWERED_ELSEWHERE, PushMessage.parse(incoming("kind" to "call.ended", "reason" to "answered_elsewhere"))!!.reason)
    }

    @Test
    fun dedupeOncePerCallAndKind() {
        val d = PushDedupe(keepMs = 1000)
        assertTrue(d.firstTime("$id|call.incoming", 0))
        assertFalse(d.firstTime("$id|call.incoming", 10))
        assertTrue(d.firstTime("$id|call.ended", 20))
        // Survives a restart through snapshot/restore, and forgets after keepMs.
        val restored = PushDedupe(keepMs = 1000).apply { restore(d.snapshot(), 500) }
        assertFalse(restored.firstTime("$id|call.incoming", 600))
        assertTrue(restored.firstTime("$id|call.incoming", 2000))
    }

    @Test
    fun incomingKeepsItsEncryptedCaller() {
        val caller = "QEFCQ0RFRkdISUpLyYqfFRcOtDf48iAOm2QTW7G0CdN6mxI1xaqy-5_63qI"
        assertEquals(caller, PushMessage.parse(incoming("caller" to caller))!!.caller)
        // Absent or empty: the number loads from the server as before.
        assertNull(PushMessage.parse(incoming())!!.caller)
        assertNull(PushMessage.parse(incoming("caller" to ""))!!.caller)
        // Only call.incoming carries one.
        assertNull(PushMessage.parse(incoming("kind" to "call.ended", "reason" to "caller_cancelled", "caller" to caller))!!.caller)
        // The encrypted caller never reaches a log line.
        assertFalse(PushMessage.parse(incoming("caller" to caller))!!.toString().contains(caller))
    }

    private fun line(vararg extra: Pair<String, String>) =
        mapOf("v" to "1", "kind" to "line.status", "issue" to "trunk_unregistered", "status" to "down", "expires_at" to "1000", "sent_at_ms" to "940000") + extra

    @Test
    fun lineStatusParses() {
        val msg = PushMessage.parse(line())!!
        assertEquals(PushMessage.Kind.LINE_STATUS, msg.kind)
        assertEquals("trunk_unregistered", msg.issue)
        assertEquals("down", msg.status)
        assertEquals("trunk_unregistered|down|940000|line.status", msg.dedupeKey)
        assertEquals("restored", PushMessage.parse(line("status" to "restored"))!!.status)
        assertEquals("sms_unavailable", PushMessage.parse(line("issue" to "sms_unavailable"))!!.issue)
        assertEquals("gateway_no_service", PushMessage.parse(line("issue" to "gateway_no_service"))!!.issue)
        // An issue or status this app has no words for is ignored.
        assertNull(PushMessage.parse(line("issue" to "power_cut")))
        assertNull(PushMessage.parse(line("status" to "flapping")))
        assertNull(PushMessage.parse(line() - "issue"))
        // Not a call push: the call manager's policy ignores it.
        assertEquals(PushAction.IGNORE, PushPolicy.decide(msg, firstTime = true, callKnown = false, nowMs = 0))
    }

    private fun gateway(vararg extra: Pair<String, String>) =
        mapOf("v" to "1", "kind" to "gateway.changed", "change" to "paired", "expires_at" to "1000", "sent_at_ms" to "940000") + extra

    @Test
    fun gatewayChangedParses() {
        val msg = PushMessage.parse(gateway())!!
        assertEquals(PushMessage.Kind.GATEWAY_CHANGED, msg.kind)
        assertEquals("paired", msg.change)
        assertEquals(940000L, msg.sentAtMs)
        assertEquals("paired|940000|gateway.changed", msg.dedupeKey)
        for (change in listOf("removed", "calls_on", "calls_off", "sms_on", "sms_off")) {
            assertEquals(change, PushMessage.parse(gateway("change" to change))!!.change)
        }
        // A change this app has no words for, or none, is ignored rather than shown blank.
        assertNull(PushMessage.parse(gateway("change" to "teleported")))
        assertNull(PushMessage.parse(gateway("change" to "")))
        assertNull(PushMessage.parse(gateway() - "change"))
        // Only gateway.changed carries one.
        assertNull(PushMessage.parse(line("change" to "paired"))!!.change)
        // Not a call push: the call manager's policy ignores it.
        assertEquals(PushAction.IGNORE, PushPolicy.decide(msg, firstTime = true, callKnown = false, nowMs = 0))
    }

    private fun server(vararg extra: Pair<String, String>) =
        mapOf("v" to "1", "kind" to "server.changed", "server_change" to "quiet_hours_on", "expires_at" to "1000", "sent_at_ms" to "940000") + extra

    @Test
    fun serverChangedParses() {
        val msg = PushMessage.parse(server())!!
        assertEquals(PushMessage.Kind.SERVER_CHANGED, msg.kind)
        assertEquals("quiet_hours_on", msg.serverChange)
        assertNull(msg.change)
        assertEquals("quiet_hours_on|940000|server.changed", msg.dedupeKey)
        // A value this app has no words for is kept, so the settings still reload; none at all too.
        assertEquals("phone_added", PushMessage.parse(server("server_change" to "phone_added"))!!.serverChange)
        assertNull(PushMessage.parse(server() - "server_change")!!.serverChange)
        assertNull(PushMessage.parse(server("server_change" to ""))!!.serverChange)
        // Only server.changed carries one; the Gateway's `change` isn't read for it.
        assertNull(PushMessage.parse(line("server_change" to "quiet_hours_on"))!!.serverChange)
        assertNull(PushMessage.parse(server("change" to "paired"))!!.change)
        // Not a call push: the call manager's policy ignores it.
        assertEquals(PushAction.IGNORE, PushPolicy.decide(msg, firstTime = true, callKnown = false, nowMs = 0))
    }

    @Test
    fun policy() {
        val msg = PushMessage.parse(incoming())!!
        assertEquals(PushAction.RING, PushPolicy.decide(msg, firstTime = true, callKnown = false, nowMs = 999_000))
        assertEquals(PushAction.IGNORE, PushPolicy.decide(msg, firstTime = false, callKnown = false, nowMs = 999_000))
        assertEquals(PushAction.IGNORE, PushPolicy.decide(msg, firstTime = true, callKnown = true, nowMs = 999_000))
        assertEquals(PushAction.IGNORE, PushPolicy.decide(msg, firstTime = true, callKnown = false, nowMs = 1_000_000))
        val ended = PushMessage.parse(incoming("kind" to "call.ended", "reason" to "caller_cancelled"))!!
        assertEquals(PushAction.STOP_RINGING, PushPolicy.decide(ended, firstTime = true, callKnown = true, nowMs = 2_000_000))
    }
}
