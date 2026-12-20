package nl.digitalpals.link.gateway

import nl.digitalpals.link.gateway.TestEvidence.Result
import nl.digitalpals.link.gateway.contract.SmsDelivery
import nl.digitalpals.link.gateway.contract.SmsSend
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The wizard's four checks (design 2.8): memory only, only while the page watches. */
class TestEvidenceTest {
    @After fun stop() = TestEvidence.stop()

    @Test fun nothingIsKeptUnlessTheTestPageWatches() {
        TestEvidence.call(outgoing = true, connected = true, 9_000, 9_000, 9_000, ended = true)
        TestEvidence.textOut(SmsSend.sent, SmsDelivery.delivered)
        TestEvidence.textIn(acknowledged = true)
        assertEquals(TestEvidence.Checks(), TestEvidence.snapshot())
        TestEvidence.watch()
        TestEvidence.textIn(acknowledged = true)
        assertTrue(TestEvidence.snapshot().anyWorked)
        TestEvidence.stop()
        assertEquals(TestEvidence.Checks(), TestEvidence.snapshot())
    }

    @Test fun eachCallEndsWithOneFixedResult() {
        TestEvidence.watch()
        fun out() = TestEvidence.snapshot().callOut
        // Not answered.
        TestEvidence.call(outgoing = true, connected = false, 0, 0, 0, ended = true)
        assertEquals(Result.noAnswer, out().result)
        // Too short to tell: back to what the row said before.
        TestEvidence.call(outgoing = true, connected = true, 1_000, 1_000, 1_000, ended = false)
        assertEquals(Result.inCall, out().result)
        TestEvidence.call(outgoing = true, connected = true, 2_000, 2_000, 2_000, ended = true)
        assertEquals(Result.waiting, out().result)
        // Sound one way only.
        TestEvidence.call(outgoing = true, connected = true, 7_000, 0, 7_000, ended = true)
        assertEquals(Result.oneWay, out().result)
        // Five seconds each way: ticked, with the call's length, and it stays ticked.
        TestEvidence.call(outgoing = true, connected = true, 5_000, 5_100, 12_000, ended = true)
        assertEquals(TestEvidence.Call(Result.worked, 5_000, 5_100, 12_000), out())
        TestEvidence.call(outgoing = true, connected = false, 0, 0, 0, ended = true)
        assertEquals(Result.worked, out().result)
        // The other direction is its own row.
        assertEquals(Result.waiting, TestEvidence.snapshot().callIn.result)
    }

    @Test fun leavingACoveredCheckForgetsItEvenIfTheCallEndsLater() {
        TestEvidence.watch()
        TestEvidence.call(true, true, 1_000, 1_000, 1_000, ended = false)
        assertTrue(TestEvidence.coverCall())
        TestEvidence.stop()
        TestEvidence.uncover()
        TestEvidence.call(true, true, 8_000, 8_000, 8_000, ended = true)
        assertEquals(TestEvidence.Checks(), TestEvidence.snapshot())
    }

    @Test fun textsTickWhenAndroidSendsAndWhenLinkStoresThem() {
        TestEvidence.watch()
        TestEvidence.textOut(SmsSend.uncertain, SmsDelivery.unknown)
        assertEquals(Result.waiting, TestEvidence.snapshot().textOut.result)
        TestEvidence.textOut(SmsSend.failed, SmsDelivery.unknown)
        assertEquals(Result.notSent, TestEvidence.snapshot().textOut.result)
        TestEvidence.textOut(SmsSend.sent, SmsDelivery.unknown)
        assertEquals(TestEvidence.Text(Result.worked, delivered = false), TestEvidence.snapshot().textOut)
        TestEvidence.textOut(SmsSend.sent, SmsDelivery.delivered)
        assertEquals(TestEvidence.Text(Result.worked, delivered = true), TestEvidence.snapshot().textOut)

        TestEvidence.textInFailed()
        assertEquals(Result.notPassed, TestEvidence.snapshot().textIn.result)
        TestEvidence.textIn(acknowledged = false)
        assertEquals(Result.received, TestEvidence.snapshot().textIn.result)
        TestEvidence.textIn(acknowledged = true)
        assertEquals(Result.worked, TestEvidence.snapshot().textIn.result)
        TestEvidence.textInFailed()
        assertEquals(Result.worked, TestEvidence.snapshot().textIn.result)
    }
}
