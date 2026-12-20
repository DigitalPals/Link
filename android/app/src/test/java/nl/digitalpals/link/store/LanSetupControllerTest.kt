package nl.digitalpals.link.store

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.domain.LanPairing
import nl.digitalpals.link.domain.LanPairing.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Connect at home against a fake network: what it finds, what it trusts, and the PIN it sends (and doesn't). */
@OptIn(ExperimentalCoroutinesApi::class)
class LanSetupControllerTest {
    private companion object {
        const val ADDRESS = "https://192.168.30.5:8443/"
        val PIN = "A".repeat(43)
        const val OTHER_PIN = "q3VxTz8LKa2MbP0uYc7Wd1Ne5Rf9Gh3Jk6Lm2Np4Qs8"
        const val ANNOUNCED = "https://10.42.0.70:8443/"
    }

    private class FakeNetwork : LanSetupBackend {
        /** Who answers where, with which key. */
        val keys = HashMap<String, String>()
        var mode: PairingLookup = PairingLookup.Found(Mode.JOIN)
        val modesAfterRefusal = ArrayDeque<PairingLookup>()
        val results = ArrayDeque<PairResult>()
        val probes = mutableListOf<String>()
        val modeAsked = mutableListOf<String>()
        val pairs = mutableListOf<Triple<String, Mode, String>>()
        var hold: CompletableDeferred<Unit>? = null

        override suspend fun probe(apiBase: String): String? {
            probes += apiBase
            return keys[apiBase]
        }

        override suspend fun mode(apiBase: String, pin: String): PairingLookup {
            modeAsked += apiBase
            return modesAfterRefusal.removeFirstOrNull() ?: mode
        }

        override suspend fun pair(apiBase: String, pin: String, mode: Mode, code: String): PairResult {
            pairs += Triple(apiBase, mode, code)
            hold?.await()
            return results.removeFirstOrNull() ?: PairResult.Done
        }
    }

    private class Rig(scope: TestScope, announced: List<String> = emptyList()) {
        val net = FakeNetwork()
        var joined = 0
        val finder = ServerFinder {
            flow {
                announced.forEach { emit(it) }
                awaitCancellation()
            }
        }
        val ctl = LanSetupController(scope.backgroundScope, finder, net, searchMs = 6_000) { joined++ }
        val state get() = ctl.state.value

        fun type(digits: String) = digits.forEach(ctl::digit)
    }

    private fun TestScope.found(announced: List<String> = listOf(ADDRESS), setup: FakeNetwork.() -> Unit = { keys[ADDRESS] = PIN }): Rig {
        val r = Rig(this, announced)
        r.net.setup()
        r.ctl.start()
        runCurrent()
        advanceTimeBy(6_001)
        runCurrent()
        return r
    }

    @Test
    fun noAnnouncementDoesNotProbeAnInstallationByDefault() = runTest {
        val r = found(emptyList())
        assertEquals(LanStep.NOT_FOUND, r.state.step)
        assertTrue(r.net.probes.isEmpty())
        r.ctl.manual("100.64.0.1")
        runCurrent()
        assertTrue(r.net.probes.isEmpty())
        assertEquals(LanPairing.INVALID_ADDRESS, r.state.error)
        r.ctl.manual("192.168.30.5")
        runCurrent()
        assertEquals(LanStep.FOUND, r.state.step)
        assertEquals(listOf(ADDRESS), r.net.probes)
        assertEquals("192.168.30.5", r.state.server!!.address)
        r.type("012345")
        assertTrue(r.net.modeAsked.isEmpty())
        assertTrue(r.net.pairs.isEmpty())
        r.ctl.connect()
        runCurrent()
        assertEquals(listOf(ADDRESS), r.net.modeAsked)
    }

    @Test
    fun aRepeatedAnnouncementIsTriedOnlyOnce() = runTest {
        val r = found(listOf(ANNOUNCED, ANNOUNCED)) { keys[ANNOUNCED] = PIN }
        assertEquals(LanStep.FOUND, r.state.step)
        assertEquals(ANNOUNCED, r.state.server!!.apiBase)
        assertEquals(listOf(ANNOUNCED), r.net.probes)
    }

    @Test
    fun anUnfamiliarKeyIsComparedBeforeAnythingIsSent() = runTest {
        val r = found(listOf(ANNOUNCED)) { keys[ANNOUNCED] = OTHER_PIN }
        assertEquals(LanStep.FOUND, r.state.step)
        assertEquals("q3Vx Tz8L Ka2M", r.state.server!!.fingerprint)
        // Key is different: nothing sent, nothing else to offer.
        r.ctl.keyDifferent()
        assertEquals(LanStep.NOT_FOUND, r.state.step)
        assertEquals(LanPairing.NOT_YOURS, r.state.error)
        assertTrue(r.net.modeAsked.isEmpty())
        assertTrue(r.net.pairs.isEmpty())
    }

    @Test
    fun aComparedKeyMayConnect() = runTest {
        val r = found(listOf(ANNOUNCED)) { keys[ANNOUNCED] = OTHER_PIN }
        r.ctl.connect()
        runCurrent()
        assertEquals(listOf(ANNOUNCED), r.net.modeAsked)
        assertEquals(LanStep.PIN, r.state.step)
        assertEquals(PinStage.ENTER, r.state.stage)
    }

    @Test
    fun eachDistinctKeyNeedsConfirmation() = runTest {
        val r = found(listOf(ANNOUNCED, ADDRESS)) {
            keys[ANNOUNCED] = OTHER_PIN
            keys[ADDRESS] = PIN
        }
        assertEquals(ANNOUNCED, r.state.server!!.apiBase)
        r.ctl.keyDifferent()
        assertEquals(ADDRESS, r.state.server!!.apiBase)
        r.ctl.keyDifferent()
        assertEquals(LanStep.NOT_FOUND, r.state.step)
        assertTrue(r.net.modeAsked.isEmpty())
        assertTrue(r.net.pairs.isEmpty())
    }

    @Test
    fun nothingAnswers() = runTest {
        val r = found { }
        assertEquals(LanStep.NOT_FOUND, r.state.step)
        assertNull(r.state.error)
        // Search again starts over.
        r.net.keys[ADDRESS] = PIN
        r.ctl.start()
        runCurrent()
        advanceTimeBy(6_001)
        runCurrent()
        assertEquals(LanStep.FOUND, r.state.step)
    }

    @Test
    fun leavingDuringConfirmationForgetsBothEntries() = runTest {
        val r = found { keys[ADDRESS] = PIN; mode = PairingLookup.Found(Mode.SETUP) }
        r.ctl.connect()
        runCurrent()
        r.type("012345012")
        assertEquals(PinStage.CONFIRM, r.state.stage)
        r.ctl.forgetEntry()
        assertEquals(0, r.state.entered)
        assertEquals(PinStage.CREATE, r.state.stage)
        r.type("012345")
        runCurrent()
        assertEquals(PinStage.CONFIRM, r.state.stage)
        assertTrue(r.net.pairs.isEmpty())
    }

    @Test
    fun joinWithThePin() = runTest {
        val r = found()
        r.ctl.connect()
        runCurrent()
        assertEquals(PinStage.ENTER, r.state.stage)
        r.type("0a12")
        assertEquals(3, r.state.entered)
        r.ctl.delete()
        assertEquals(2, r.state.entered)
        r.type("2345")
        runCurrent()
        assertEquals(listOf(Triple(ADDRESS, Mode.JOIN, "012345")), r.net.pairs)
        assertEquals(1, r.joined)
        // The flow is over and holds nothing.
        assertEquals(LanSetupState(), r.state)
    }

    @Test
    fun theFirstPhoneCreatesThePinTwice() = runTest {
        val r = found { keys[ADDRESS] = PIN; mode = PairingLookup.Found(Mode.SETUP) }
        r.ctl.connect()
        runCurrent()
        assertEquals(PinStage.CREATE, r.state.stage)
        r.type("246810")
        assertEquals(PinStage.CONFIRM, r.state.stage)
        assertEquals(0, r.state.entered)
        // Different the second time: start over, nothing sent.
        r.type("246811")
        assertEquals(PinStage.CREATE, r.state.stage)
        assertEquals(LanPairing.NO_MATCH, r.state.error)
        assertTrue(r.net.pairs.isEmpty())
        // Back from Enter it again goes to Create.
        r.type("135790")
        r.ctl.back()
        assertEquals(PinStage.CREATE, r.state.stage)
        r.type("135790")
        r.type("135790")
        runCurrent()
        assertEquals(listOf(Triple(ADDRESS, Mode.SETUP, "135790")), r.net.pairs)
        assertEquals(1, r.joined)
    }

    @Test
    fun aWrongPinIsAskedAgain() = runTest {
        val r = found()
        r.net.results += PairResult.Forbidden
        r.ctl.connect()
        runCurrent()
        r.type("111111")
        runCurrent()
        assertEquals(LanStep.PIN, r.state.step)
        assertEquals(PinStage.ENTER, r.state.stage)
        assertEquals(LanPairing.WRONG_PIN, r.state.error)
        assertEquals(0, r.state.entered)
        assertFalse(r.state.busy)
        assertEquals(0, r.joined)
    }

    @Test
    fun anotherPhoneSetItUpMeanwhile() = runTest {
        val r = found { keys[ADDRESS] = PIN; mode = PairingLookup.Found(Mode.SETUP) }
        r.ctl.connect()
        runCurrent()
        r.net.results += PairResult.Forbidden
        r.net.modesAfterRefusal += PairingLookup.Found(Mode.JOIN)
        r.type("246810")
        r.type("246810")
        runCurrent()
        assertEquals(PinStage.ENTER, r.state.stage)
        assertEquals(LanPairing.SET_UP_MEANWHILE, r.state.error)
    }

    @Test
    fun refusalsStayOnThePinScreen() = runTest {
        val r = found()
        r.net.results += PairResult.Problem(LanPairing.tooMany(120))
        r.ctl.connect()
        runCurrent()
        r.type("123456")
        runCurrent()
        assertEquals(LanStep.PIN, r.state.step)
        assertEquals("Too many tries. Try again in 2 minutes.", r.state.error)
    }

    @Test
    fun lockedUntilAPhoneSetsAPin() = runTest {
        val r = found { keys[ADDRESS] = PIN; mode = PairingLookup.Found(Mode.LOCKED) }
        r.ctl.connect()
        runCurrent()
        assertEquals(LanStep.LOCKED, r.state.step)
        // No PIN screen: digits do nothing.
        r.type("123456")
        assertTrue(r.net.pairs.isEmpty())
        r.net.mode = PairingLookup.Found(Mode.JOIN)
        r.ctl.checkAgain()
        runCurrent()
        assertEquals(LanStep.PIN, r.state.step)
        assertEquals(PinStage.ENTER, r.state.stage)
    }

    @Test
    fun anOlderServerOrAwayFromHome() = runTest {
        val r = found { keys[ADDRESS] = PIN; mode = PairingLookup.OldServer }
        r.ctl.connect()
        runCurrent()
        assertEquals(LanStep.OLD_SERVER, r.state.step)

        val s = found { keys[ADDRESS] = PIN; mode = PairingLookup.NotHome }
        s.ctl.connect()
        runCurrent()
        assertEquals(LanStep.FOUND, s.state.step)
        assertEquals(LanPairing.HOME_ONLY, s.state.error)
        assertFalse(s.state.busy)
    }

    @Test
    fun anotherKeyAtConnectStopsEverything() = runTest {
        val r = found { keys[ADDRESS] = PIN; mode = PairingLookup.PinMismatch }
        r.ctl.connect()
        runCurrent()
        assertEquals(LanStep.NOT_FOUND, r.state.step)
        assertEquals(LanPairing.PIN_MISMATCH, r.state.error)
        assertTrue(r.net.pairs.isEmpty())
    }

    @Test
    fun leavingDropsALateAnswer() = runTest {
        val r = found()
        r.net.hold = CompletableDeferred()
        r.ctl.connect()
        runCurrent()
        r.type("123456")
        runCurrent()
        assertTrue(r.state.busy)
        // Back while it's on its way stays: the answer decides.
        assertTrue(r.ctl.back())
        r.ctl.end()
        r.net.hold!!.complete(Unit)
        runCurrent()
        assertEquals(0, r.joined)
        assertEquals(LanSetupState(), r.state)
    }

    @Test
    fun theStateNeverHoldsTheDigits() = runTest {
        val r = found()
        r.ctl.connect()
        runCurrent()
        r.type("98765")
        assertFalse(r.state.toString().contains("9876"))
        assertEquals(5, r.state.entered)
        // Back from the PIN to the server found forgets them.
        r.ctl.back()
        assertEquals(LanStep.FOUND, r.state.step)
        r.ctl.connect()
        runCurrent()
        assertEquals(0, r.state.entered)
        r.type("1")
        r.type("23456")
        runCurrent()
        assertEquals("123456", r.net.pairs.single().third)
    }
}
