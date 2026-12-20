package nl.digitalpals.link.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.api.WhatsAppAccount
import nl.digitalpals.link.api.WhatsAppStatus
import nl.digitalpals.link.store.WhatsAppController
import nl.digitalpals.link.store.WhatsAppControllerTest
import nl.digitalpals.link.store.WhatsAppOutbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone's unlock before a WhatsApp change counts only for what it was asked for: an answer
 * that comes after the page left, the background, another account, an unlink or a phone paused
 * in Link does nothing (made-up account; a fake server).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WhatsAppGuardTest {
    /** A check that answers only when the test says so, like a prompt the person hasn't finished. */
    private class SlowGate : PhonesGate {
        val waiting = mutableListOf<(GateResult) -> Unit>()
        override fun canAsk() = true
        override fun ask(onResult: (GateResult) -> Unit) {
            waiting += onResult
        }
        fun answer(r: GateResult = GateResult.OK) = waiting.removeAt(0)(r)
    }

    @Test
    fun anUnlockThatComesBackAfterTheCheckEndedDoesNothing() {
        val gate = SlowGate()
        val guard = WhatsAppGuard(gate)
        var done = 0
        guard.run(once = true, still = { true }) { done++ }
        // The page left, the app went to the background, another account or a paused phone.
        guard.end()
        gate.answer()
        assertEquals(0, done)
        assertFalse(guard.unlocked)
        // Asked again afterwards: that one counts.
        guard.run(once = true, still = { true }) { done++ }
        gate.answer()
        assertEquals(1, done)
        assertTrue(guard.unlocked)
    }

    @Test
    fun onlyTheNewestPromptCanApproveAnActionAndOnlyOnce() {
        val gate = SlowGate()
        val guard = WhatsAppGuard(gate)
        val changes = mutableListOf<String>()
        guard.run(once = true, still = { true }) { changes += "unlink" }
        guard.run(once = true, still = { true }) { changes += "pause" }
        gate.answer()
        assertTrue(changes.isEmpty())
        assertFalse(guard.unlocked)
        val late = gate.waiting.single()
        gate.answer()
        late(GateResult.OK)
        assertEquals(listOf("pause"), changes)
    }

    @Test
    fun anUnlockCountsOnlyWhileWhatItWasAskedForStillHolds() {
        val gate = SlowGate()
        val guard = WhatsAppGuard(gate)
        var onPage = true
        var done = 0
        guard.run(once = true, still = { onPage }) { done++ }
        onPage = false
        gate.answer()
        assertEquals(0, done)
        // Nothing to ask for when it doesn't hold to begin with.
        guard.run(once = true, still = { false }) { done++ }
        assertTrue(gate.waiting.isEmpty())
        // A cancelled or failed check changes nothing.
        onPage = true
        guard.run(once = true, still = { onPage }) { done++ }
        gate.answer(GateResult.CANCELLED)
        assertEquals(0, done)
        assertFalse(guard.unlocked)
    }

    @Test
    fun oncePerVisitStillChecksWhatItIsFor() {
        val gate = SlowGate()
        val guard = WhatsAppGuard(gate)
        var done = 0
        guard.run(once = true, still = { true }) { done++ }
        gate.answer()
        // The next change of the visit asks no more, but only for what still holds.
        guard.run(once = true, still = { true }) { done++ }
        guard.run(once = true, still = { false }) { done++ }
        assertEquals(2, done)
        assertTrue(gate.waiting.isEmpty())
        // Resume asks every time.
        guard.run(once = false, still = { true }) { done++ }
        assertEquals(1, gate.waiting.size)
        gate.answer()
        assertEquals(3, done)
        // The visit ends: the next change asks again.
        guard.end()
        guard.run(once = true, still = { true }) { done++ }
        assertEquals(3, done)
        assertEquals(1, gate.waiting.size)
    }

    // ---- Resume, against the controller ---------------------------------------------------------

    private val linkedAt = "2026-11-02T10:15:00Z"

    private fun status(state: String, at: String? = linkedAt) =
        WhatsAppStatus(state = state, readReceipts = true, account = at?.let { WhatsAppAccount("+31*******78", it) }, unreadChats = 0, unreadMessages = 0)

    private class Setup(scope: TestScope) {
        val backend = WhatsAppControllerTest.FakeBackend()
        val controller = WhatsAppController(scope, backend = { backend }, outbox = WhatsAppOutbox.memory())
        val gate = SlowGate()
        val guard = WhatsAppGuard(gate)
        fun patches() = backend.log.count { it == "PATCH settings" }
    }

    private suspend fun TestScope.paused(r: Setup) {
        r.backend.statusAnswer = { status("paused") }
        r.controller.refresh().join()
        runCurrent()
    }

    @Test
    fun resumeGoesOnlyForTheSamePausedAccountWhileItShows() = runTest {
        val r = Setup(this)
        paused(r)
        r.backend.settingsAnswer = { status("connected") }
        // The lane left the screen before the unlock came back: nothing is resumed.
        var shown = true
        r.guard.resume(r.controller) { shown }
        shown = false
        r.gate.answer()
        runCurrent()
        assertEquals(0, r.patches())
        // Still in front: resumed.
        shown = true
        r.guard.resume(r.controller) { shown }
        r.gate.answer()
        runCurrent()
        assertEquals(1, r.patches())
    }

    @Test
    fun resumeNeverGoesToAnotherAccountOrAPausedPhone() = runTest {
        val r = Setup(this)
        paused(r)
        // Linked again with another account while the unlock was up.
        r.guard.resume(r.controller) { true }
        r.backend.statusAnswer = { status("paused", at = "2026-12-12T09:00:00Z") }
        r.controller.refresh().join()
        runCurrent()
        r.gate.answer()
        runCurrent()
        assertEquals(0, r.patches())

        // This phone paused in Link while the unlock was up.
        r.guard.resume(r.controller) { true }
        r.controller.onDeviceDisabled()
        r.gate.answer()
        runCurrent()
        assertEquals(0, r.patches())
    }
}
