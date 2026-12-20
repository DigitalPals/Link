package nl.digitalpals.link.store

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Dated
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.domain.StatusRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Status and the signal bars against a fake GET /v1/status (contract 4.11): when it reads and what it keeps. */
@OptIn(ExperimentalCoroutinesApi::class)
class StatusControllerTest {
    private companion object {
        val BASE: Long = Instant.parse("2033-05-18T03:33:20Z").toEpochMilli()

        fun fixture(name: String) = LinkJson.decodeFromString(StatusResponse.serializer(), RepoFiles.fixture(name))
    }

    private class FakeLink(private val clock: () -> Long) : StatusBackend {
        var status: StatusResponse = fixture("status_response.json")
        var next: Exception? = null
        var hold: CompletableDeferred<Unit>? = null
        var reads = 0

        override suspend fun status(): Dated<StatusResponse> {
            reads++
            hold?.await()
            next?.let {
                next = null
                throw it
            }
            return Dated(status, Instant.ofEpochMilli(clock() + 2_000))
        }
    }

    private class Rig(scope: TestScope) {
        val clock = { BASE + scope.testScheduler.currentTime }
        val link = FakeLink(clock)
        var signedOut = 0
        val ctl = StatusController(scope.backgroundScope, { link }, clock) { signedOut++ }
        val state get() = ctl.state.value
    }

    @Test
    fun readsEvery5sOnTheScreenAndEvery30sForTheBarsAndNeverElse() = runTest {
        val r = Rig(this)
        advanceTimeBy(60_000)
        assertEquals(0, r.link.reads)

        r.ctl.setBarsVisible(true)
        runCurrent()
        assertEquals(1, r.link.reads)
        advanceTimeBy(StatusRules.BARS_POLL_MS + 1)
        assertEquals(2, r.link.reads)

        // Opening Status from the bars: the read that just ended counts, then every 5 s.
        advanceTimeBy(1_000)
        r.ctl.setScreenVisible(true)
        runCurrent()
        assertEquals(2, r.link.reads)
        advanceTimeBy(4_001)
        assertEquals(3, r.link.reads)
        advanceTimeBy(5_000)
        assertEquals(4, r.link.reads)

        // Back to the list: every 30 s again; the app in the background: nothing.
        r.ctl.setScreenVisible(false)
        advanceTimeBy(StatusRules.BARS_POLL_MS + 1)
        assertEquals(5, r.link.reads)
        r.ctl.setBarsVisible(false)
        advanceTimeBy(600_000)
        assertEquals(5, r.link.reads)
    }

    @Test
    fun keepsLinksAnswerAndItsClock() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        assertEquals("gateway", r.state.status!!.line.route)
        assertEquals(2_000L, r.state.offsetMs)
        assertEquals(r.clock(), r.state.answeredAtMs)
        assertFalse(r.state.stale(r.clock()))
        assertTrue(r.state.available)
        val bars = r.state.bars(r.clock())!!
        assertEquals(StatusRules.Bars(3, "4G", noService = false, dim = false), bars)
        // Without a newer answer the bars dim.
        assertTrue(r.state.bars(r.clock() + StatusRules.STALE_MS + 1)!!.dim)
    }

    @Test
    fun noAnswerKeepsTheLastOneDimmed() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.next = IOException("no route")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.unreachable)
        assertNotNull(r.state.status)
        assertTrue(r.state.bars(r.clock())!!.dim)
        // The next answer clears it.
        r.ctl.refresh()
        runCurrent()
        assertFalse(r.state.unreachable)
        assertFalse(r.state.bars(r.clock())!!.dim)
    }

    @Test
    fun anOlderLinkHidesTheBarsAndTheSettingsRow() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.next = ApiException(404, "not_found")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.notFound)
        assertFalse(r.state.available)
        assertNull(r.state.status)
        assertNull(r.state.bars(r.clock()))
    }

    @Test
    fun withoutAGatewayThereAreNoBars() = runTest {
        val r = Rig(this)
        r.link.status = fixture("status_response_no_gateway.json")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.available)
        assertNull(r.state.bars(r.clock()))
    }

    @Test
    fun pausedAndSignedOut() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.next = ApiException(403, "device_disabled")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.paused)
        assertTrue(r.state.stale(r.clock()))
        r.link.next = ApiException(401, "unauthorized")
        r.ctl.refresh()
        runCurrent()
        assertEquals(1, r.signedOut)
    }

    @Test
    fun signOutDropsALateAnswer() = runTest {
        val r = Rig(this)
        r.link.hold = CompletableDeferred()
        r.ctl.setScreenVisible(true)
        runCurrent()
        assertEquals(1, r.link.reads)
        r.ctl.clear()
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertNull(r.state.status)
        advanceTimeBy(60_000)
        assertEquals(1, r.link.reads)
    }
}
