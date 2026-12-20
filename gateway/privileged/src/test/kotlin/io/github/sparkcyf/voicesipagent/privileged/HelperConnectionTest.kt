package io.github.sparkcyf.voicesipagent.privileged

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The connection manager on a rooted phone, an unrooted phone with Shizuku, and a phone with neither. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HelperConnectionTest {
    private val su = FakeRootBackend()
    private val shizuku = FakeShizukuBackend()
    private var now = 1_000_000L
    private val log = mutableListOf<String>()
    private val helpers = HelperConnection(RootConnector(su) { log += it }, ShizukuConnector(shizuku) { log += it }, { now }) {
        log += it
    }

    /** GatewayApp.update for a session with this consent: stop the old helper, then its own start check. */
    private fun update(rootAllowed: Boolean) {
        helpers.stop()
        if (helpers.admits(rootAllowed)) helpers.start(rootAllowed)
    }

    /** GatewayLoop.configure for the root setting: drop the voice runtime, save, then report the consent. */
    private fun setRoot(allowed: Boolean) {
        helpers.stop()
        helpers.rootConsent(allowed)
    }

    private fun startRoot(): FakeHelper {
        helpers.start(rootAllowed = true)
        su.answer()
        return su.connect(uid = 0)
    }

    @Test fun onlyTheRootHelperReadsTheSimPinSettingAndNothingElseIsGuessed() {
        // No helper yet: not known.
        assertEquals(SimLock.UNKNOWN, helpers.simLock(7))
        val root = startRoot()
        root.simLockAnswer = SimLock.ON
        assertEquals(SimLock.ON, helpers.simLock(7))
        root.simLockAnswer = SimLock.OFF
        assertEquals(SimLock.OFF, helpers.simLock(7))
        // Anything else from the helper is "not known", never on or off.
        root.simLockAnswer = 5
        assertEquals(SimLock.UNKNOWN, helpers.simLock(7))
        // Without root consent the helper runs on Shizuku, which never answers this.
        helpers.stop()
        shizuku.running(uid = 2000)
        helpers.start(rootAllowed = false)
        val shell = FakeHelper(2000).also { shizuku.connections.last().first(it) }
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
        assertEquals(SimLock.UNKNOWN, helpers.simLock(7))
        assertEquals(0, shell.simLocks)
        // The pure mapping: a failure or an impossible subscription is not known.
        assertEquals(SimLock.ON, SimLock.from(7) { true })
        assertEquals(SimLock.OFF, SimLock.from(7) { false })
        assertEquals(SimLock.UNKNOWN, SimLock.from(7) { error("no SIM") })
        assertEquals(SimLock.UNKNOWN, SimLock.from(-1) { true })
    }

    @Test fun onlyTheRootHelperReadsAndWritesTheChargeLevels() {
        // No helper yet: nothing read, nothing written.
        assertNull(helpers.chargeLevels())
        assertFalse(helpers.setChargeLevels(80, 75))
        val root = startRoot()
        assertArrayEquals(intArrayOf(100, 0), helpers.chargeLevels())
        assertTrue(helpers.setChargeLevels(80, 75))
        assertEquals(listOf(80 to 75), root.levelWrites)
        assertArrayEquals(intArrayOf(80, 75), helpers.chargeLevels())
        // Out of range never reaches the helper.
        assertFalse(helpers.setChargeLevels(80, 81))
        assertFalse(helpers.setChargeLevels(101, 0))
        assertFalse(helpers.setChargeLevels(0, 0))
        assertEquals(1, root.levelWrites.size)
        // A refused write, missing nodes or an impossible answer: not written, not known.
        root.writeTakes = false
        assertFalse(helpers.setChargeLevels(70, 65))
        root.levels = IntArray(0)
        assertNull(helpers.chargeLevels())
        root.levels = intArrayOf(50, 60)
        assertNull(helpers.chargeLevels())
        root.levels = intArrayOf(80, 75, 1)
        assertNull(helpers.chargeLevels())
        // The Shizuku helper is never asked.
        helpers.stop()
        shizuku.running(uid = 2000)
        helpers.start(rootAllowed = false)
        val shell = FakeHelper(2000).also { shizuku.connections.last().first(it) }
        assertNull(helpers.chargeLevels())
        assertFalse(helpers.setChargeLevels(80, 75))
        assertEquals(0, shell.levelReads)
        assertTrue(shell.levelWrites.isEmpty())
    }

    @Test fun onlyTheRootHelperReconnectsTheMobileNetwork() {
        assertFalse(helpers.rootRunning())
        assertFalse(helpers.reconnectMobileNetwork())
        val root = startRoot()
        assertTrue(helpers.rootRunning())
        assertTrue(helpers.reconnectMobileNetwork())
        root.reconnectAnswer = false
        assertFalse(helpers.reconnectMobileNetwork())
        assertEquals(2, root.reconnects)
        // The Shizuku helper is never asked.
        helpers.stop()
        shizuku.running(uid = 2000)
        helpers.start(rootAllowed = false)
        val shell = FakeHelper(2000).also { shizuku.connections.last().first(it) }
        assertFalse(helpers.rootRunning())
        assertFalse(helpers.reconnectMobileNetwork())
        assertEquals(0, shell.reconnects)
    }

    /** Android's airplane mode and the app's mark, which outlive the helper and the app's process. */
    private class Airplane : MobileReconnect.Mark {
        var on: Boolean? = false
        var marked = false
        var saveFails = false
        override fun isSet() = marked
        override fun set() { check(!saveFails); marked = true }
        override fun clear() { marked = false }
    }

    @Test fun aCutOffReconnectNeverLeavesAirplaneModeOn() {
        val airplane = Airplane()
        val queued = mutableListOf<() -> Unit>()
        fun connection() = HelperConnection(RootConnector(su) { log += it }, ShizukuConnector(shizuku) { log += it }, { now },
            airplaneOn = { airplane.on }, reconnectMark = airplane, background = { queued += it }) { log += it }
        var helpers = connection()
        helpers.start(rootAllowed = true)
        su.answer()
        val root = su.connect(uid = 0)
        assertTrue(queued.isEmpty())

        // The owner's airplane mode, or one that can't be read: the helper is never asked, nothing marked.
        for (owners in listOf(true, null)) {
            airplane.on = owners
            assertFalse(helpers.reconnectMobileNetwork())
            assertFalse(airplane.marked)
        }
        assertEquals(0, root.reconnects)
        // No mark saved: no reconnect.
        airplane.on = false
        airplane.saveFails = true
        assertFalse(helpers.reconnectMobileNetwork())
        assertEquals(0, root.reconnects)
        airplane.saveFails = false

        // The mark is saved before the helper turns airplane mode on, and cleared once it's off.
        root.duringReconnect = { assertTrue("marked before the helper acts", airplane.marked) }
        assertTrue(helpers.reconnectMobileNetwork())
        assertFalse(airplane.marked)

        // The helper dies during the pause (the app's process ended): airplane mode stays on, marked.
        root.duringReconnect = { airplane.on = true; throw android.os.DeadObjectException() }
        assertFalse(helpers.reconnectMobileNetwork())
        assertTrue(airplane.marked)
        assertEquals(true, airplane.on)

        // The next start of the app and its helper turns it off and clears the mark, off the callback's thread.
        helpers.stop()
        helpers = connection()
        helpers.start(rootAllowed = true)
        su.answer()
        val next = su.connect(uid = 0)
        next.onEnd = { airplane.on = false; true }
        assertEquals(0, next.ends)
        assertEquals(1, queued.size)
        queued.removeFirst()()
        assertEquals(1, next.ends)
        assertFalse(airplane.marked)
        assertEquals(false, airplane.on)

        // Off fails: still marked, and a reconnect turns Link's own airplane mode off first and goes on.
        airplane.on = true
        airplane.marked = true
        next.onEnd = { false }
        helpers.endCutOffReconnect()
        assertTrue(airplane.marked)
        assertFalse(helpers.reconnectMobileNetwork())
        assertEquals(0, next.reconnects)
        next.onEnd = { airplane.on = false; true }
        assertTrue(helpers.reconnectMobileNetwork())
        assertEquals(1, next.reconnects)
        assertFalse(airplane.marked)

        // Without the mark, a helper start asks nothing and never undoes the owner's airplane mode.
        airplane.on = true
        helpers.stop()
        helpers = connection()
        shizuku.running(uid = 2000)
        helpers.start(rootAllowed = false)
        val shell = FakeHelper(2000).also { shizuku.connections.last().first(it) }
        assertTrue(queued.isEmpty())
        helpers.endCutOffReconnect()
        assertEquals(0, shell.ends)
        // With it, the Shizuku helper turns it off too.
        airplane.marked = true
        helpers.endCutOffReconnect()
        assertEquals(1, shell.ends)
        assertFalse(airplane.marked)
    }

    @Test fun rootedPhoneUsesRootWithoutShizuku() {
        assertEquals(HelperConnection.Status.ROOT_READY, helpers.status(rootAllowed = true))
        var connectedEvents = 0
        helpers.onConnected = { connectedEvents++ }
        val helper = startRoot()
        assertEquals(1, connectedEvents)
        assertEquals(HelperConnection.Mode.ROOT, helpers.mode)
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertSame(helper, helpers.service)
        assertTrue(helpers.authorized())
        assertTrue(helpers.verified(helper))
        assertFalse(helpers.waitingForHelper())
        assertEquals(HelperConnection.Status.ROOT_RUNNING, helpers.status(rootAllowed = true))
        assertTrue(helpers.rootAvailable())
        assertTrue(helpers.rootNeeded())
        // Shizuku was never asked for anything.
        assertEquals(0, shizuku.bindCalls)
        assertEquals(0, shizuku.permissionRequests)
        assertNull(shizuku.onBinderReceived)

        // Only UID 0 counts as the root helper.
        assertFalse(helpers.verified(FakeHelper(2000)))

        helpers.stop()
        assertNull(helpers.mode)
        assertEquals(HelperConnection.State.STOPPED, helpers.state)
        assertNull(helpers.service)
        assertFalse(helpers.authorized())
        assertEquals(1, helper.closedAudio)
    }

    @Test fun withoutConsentSuIsNeverRunAndShizukuIsUsed() {
        shizuku.running(uid = 2000)
        helpers.start(rootAllowed = false)
        assertEquals(0, su.grants)
        assertEquals(0, su.pending)
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
        assertEquals(HelperConnection.State.BINDING, helpers.state)
        assertTrue(helpers.waitingForHelper())
        val helper = FakeHelper(2000)
        shizuku.connections.single().first(helper)
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertTrue(helpers.authorized())
        assertTrue(helpers.verified(helper))
        assertFalse(helpers.verified(FakeHelper(0)))
        // Unrooted Shizuku works, so calls don't need root consent here, though root is on offer.
        assertTrue(helpers.rootAvailable())
        assertFalse(helpers.rootNeeded())
        assertEquals(HelperConnection.Status.RUNNING, helpers.status(rootAllowed = false))
    }

    @Test fun unrootedPhoneWithShizukuFallsBackEvenWithConsent() {
        su.su = false
        shizuku.running(uid = 2000)
        helpers.start(rootAllowed = true)
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
        assertEquals(0, su.grants)
        shizuku.connections.single().first(FakeHelper(2000))
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertFalse(helpers.rootAvailable())
        assertFalse(helpers.rootNeeded())
        assertEquals(HelperConnection.Status.RUNNING, helpers.status(rootAllowed = true))
    }

    @Test fun phoneWithNeitherRootNorShizukuHasNoHelper() {
        su.su = false
        for (consent in listOf(false, true)) {
            helpers.start(rootAllowed = consent)
            helpers.refresh()
            assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
            assertEquals(HelperConnection.State.WAITING, helpers.state)
            assertNull(helpers.service)
            assertFalse(helpers.authorized())
            assertFalse(helpers.waitingForHelper())
            assertEquals(HelperConnection.Status.NOT_RUNNING, helpers.status(consent))
            assertFalse(helpers.rootAvailable())
            assertFalse(helpers.rootNeeded())
            helpers.stop()
        }
        assertEquals(0, su.grants)
        assertEquals(0, shizuku.bindCalls)
    }

    @Test fun refusedRootFallsBackToShizukuAndAsksAgainOnlyWhenTheOwnerDoes() {
        su.grantAnswer = false
        helpers.start(rootAllowed = true)
        su.answer()
        assertEquals(HelperConnection.State.WAITING, helpers.state)
        assertEquals(HelperConnection.Status.ROOT_FAILED, helpers.status(rootAllowed = true))
        helpers.refresh()
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
        assertEquals(HelperConnection.Status.ROOT_FAILED, helpers.status(rootAllowed = true))

        // Polls and restarts keep the refusal: no new root prompt.
        helpers.stop()
        helpers.start(rootAllowed = true)
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
        assertEquals(1, su.grants)

        // Shizuku as shell then carries calls, and the screen says so.
        shizuku.running(uid = 2000)
        shizuku.onBinderReceived!!.invoke()
        shizuku.connections.single().first(FakeHelper(2000))
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertEquals(HelperConnection.Status.RUNNING, helpers.status(rootAllowed = true))

        // Without root consent on screen, Allow never runs su.
        helpers.requestAccess(allowRoot = false)
        assertEquals(1, su.grants)
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)

        // The owner asks again: su is asked and root replaces Shizuku.
        su.grantAnswer = true
        helpers.requestAccess(allowRoot = true)
        assertEquals(HelperConnection.Mode.ROOT, helpers.mode)
        su.answer()
        assertEquals(2, su.grants)
        su.connect(uid = 0)
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertEquals(0, shizuku.permissionRequests)
    }

    /**
     * After a restart, before the first unlock: the words the ongoing notice and the start-up log use.
     * Starting while su and the helper answer, failed once the helper missed its 20 s, never starting
     * forever. Shizuku still carries calls after the unlock, and only the owner's Ask again asks su again.
     */
    @Test fun aRootHelperThatNeverStartsAfterARestartReadsAsFailedUntilShizukuOrTheOwner() {
        assertEquals(HelperConnection.Status.ROOT_READY, helpers.status(rootAllowed = true))
        helpers.start(rootAllowed = true)
        assertEquals(HelperConnection.Status.STARTING, helpers.status(rootAllowed = true))
        su.answer()
        assertEquals(HelperConnection.State.BINDING, helpers.state)
        assertEquals(HelperConnection.Status.STARTING, helpers.status(rootAllowed = true))
        assertFalse(helpers.authorized())
        su.timeOut()
        assertEquals(HelperConnection.Status.ROOT_FAILED, helpers.status(rootAllowed = true))
        // The voice check's refresh moves to Shizuku, which can't run before the unlock: still failed.
        helpers.refresh()
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
        assertEquals(HelperConnection.Status.ROOT_FAILED, helpers.status(rootAllowed = true))
        assertNull(helpers.service)
        repeat(3) { helpers.stop(); helpers.start(rootAllowed = true); helpers.refresh() }
        assertEquals(1, su.grants)

        // After the unlock the owner starts Shizuku: it carries calls, and the screen says it runs.
        shizuku.running(uid = 2000)
        shizuku.onBinderReceived!!.invoke()
        shizuku.connections.last().first(FakeHelper(2000))
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertEquals(HelperConnection.Status.RUNNING, helpers.status(rootAllowed = true))

        // Ask again: su once more, and root replaces Shizuku when it connects.
        helpers.requestAccess(allowRoot = true)
        assertEquals(HelperConnection.Mode.ROOT, helpers.mode)
        su.answer()
        su.connect(uid = 0)
        assertEquals(2, su.grants)
        assertEquals(HelperConnection.Status.ROOT_RUNNING, helpers.status(rootAllowed = true))
    }

    @Test fun turningRootOffAndOnAsksSuAgainOnAPhoneWithoutShizuku() {
        // su present, no Shizuku: the app never starts a helper while root is off.
        for (failure in listOf("refused", "never started")) {
            val su = FakeRootBackend()
            val shizuku = FakeShizukuBackend()
            val helpers = HelperConnection(RootConnector(su) {}, ShizukuConnector(shizuku) {}, { now }) {}
            fun update(rootAllowed: Boolean) {
                helpers.stop()
                if (helpers.admits(rootAllowed)) helpers.start(rootAllowed)
            }
            fun setRoot(allowed: Boolean) {
                helpers.stop()
                helpers.rootConsent(allowed)
            }
            setRoot(true)
            update(rootAllowed = true)
            if (failure == "refused") {
                su.grantAnswer = false
                su.answer()
            } else {
                su.answer()
                su.timeOut()
            }
            helpers.refresh()
            assertEquals(failure, HelperConnection.Mode.SHIZUKU, helpers.mode)
            assertEquals(failure, HelperConnection.Status.ROOT_FAILED, helpers.status(rootAllowed = true))
            // Polls and restarts keep it: no new root prompt.
            repeat(3) { update(rootAllowed = true); helpers.refresh() }
            assertEquals(failure, 1, su.grants)

            // Root off in the restart guide: nothing starts, nothing asks su.
            setRoot(false)
            update(rootAllowed = false)
            assertFalse(failure, helpers.admits(rootAllowed = false))
            assertNull(failure, helpers.mode)
            assertEquals(failure, 1, su.grants)

            // Root on again: su is asked again and the root helper connects.
            su.grantAnswer = true
            setRoot(true)
            update(rootAllowed = true)
            assertEquals(failure, HelperConnection.Mode.ROOT, helpers.mode)
            assertEquals(failure, HelperConnection.Status.STARTING, helpers.status(rootAllowed = true))
            su.answer()
            assertEquals(failure, 2, su.grants)
            su.connect(uid = 0)
            assertEquals(failure, HelperConnection.State.CONNECTED, helpers.state)
            assertEquals(failure, HelperConnection.Status.ROOT_RUNNING, helpers.status(rootAllowed = true))
            assertEquals(failure, 0, shizuku.bindCalls)
        }
    }

    @Test fun rootTurnedOnWithoutEverTurningItOffAsksAgain() {
        // A new pairing starts with root off without anyone tapping it: the next "on" still asks.
        su.grantAnswer = false
        update(rootAllowed = true)
        su.answer()
        helpers.refresh()
        update(rootAllowed = false)
        su.grantAnswer = true
        setRoot(true)
        update(rootAllowed = true)
        assertEquals(HelperConnection.Mode.ROOT, helpers.mode)
        su.answer()
        assertEquals(2, su.grants)
    }

    @Test fun rootTurnedOnAfterTheNextStartAlreadyFellBackSwitchesToRoot() {
        // Out of order: the new session started (and fell back) before the saved consent arrived.
        shizuku.running(uid = 2000)
        su.grantAnswer = false
        update(rootAllowed = true)
        su.answer()
        helpers.refresh()
        helpers.stop()
        update(rootAllowed = true)
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
        val shell = FakeHelper(2000)
        shizuku.connections.last().first(shell)
        su.grantAnswer = true
        helpers.rootConsent(true)
        assertEquals(HelperConnection.Mode.ROOT, helpers.mode)
        su.answer()
        su.connect(uid = 0)
        assertEquals(2, su.grants)
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertTrue(log.contains("helper: root turned on"))
    }

    @Test fun askingAgainNeverInterruptsAPromptOrAConnectedRootHelper() {
        update(rootAllowed = true)
        assertEquals(HelperConnection.Status.STARTING, helpers.status(rootAllowed = true))
        assertFalse(helpers.waitingForHelper())
        // Duplicate taps and saves while the root manager is still asking.
        repeat(2) { helpers.requestAccess(allowRoot = true); helpers.rootConsent(true) }
        assertEquals(1, su.pending)
        su.answer()
        assertEquals(HelperConnection.Status.STARTING, helpers.status(rootAllowed = true))
        assertTrue(helpers.waitingForHelper())
        helpers.requestAccess(allowRoot = true)
        assertEquals(1, su.binds.size)
        val helper = su.connect(uid = 0)
        helpers.requestAccess(allowRoot = true)
        helpers.rootConsent(true)
        assertEquals(1, su.grants)
        assertEquals(1, su.binds.size)
        assertTrue(su.unbinds.isEmpty())
        assertSame(helper, helpers.service)
        assertEquals(0, helper.closedAudio)
    }

    @Test fun askingAgainRestartsAStoppedRootHelper() {
        startRoot()
        su.disconnect()
        assertEquals(HelperConnection.Status.ROOT_FAILED, helpers.status(rootAllowed = true))
        helpers.requestAccess(allowRoot = true)
        assertEquals(HelperConnection.Mode.ROOT, helpers.mode)
        assertEquals(HelperConnection.Status.STARTING, helpers.status(rootAllowed = true))
        su.answer()
        su.connect(uid = 0)
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertEquals(2, su.grants)
    }

    @Test fun rootConsentChangesNothingOnAPhoneWithoutSu() {
        // The ordinary unrooted phone: Shizuku carries calls, and root settings never disturb it.
        su.su = false
        shizuku.running(uid = 2000)
        update(rootAllowed = false)
        val shell = FakeHelper(2000)
        shizuku.connections.single().first(shell)
        helpers.rootConsent(true)
        helpers.requestAccess(allowRoot = true)
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
        assertSame(shell, helpers.service)
        assertEquals(1, shizuku.bindCalls)
        assertEquals(0, su.grants)
        assertTrue(helpers.admits(rootAllowed = false))
    }

    @Test fun lostRootHelperIsAnErrorAndTheNextStartReconnectsRoot() {
        startRoot()
        su.disconnect()
        assertEquals(HelperConnection.State.ERROR, helpers.state)
        assertFalse(helpers.authorized())
        assertEquals(HelperConnection.Status.ROOT_FAILED, helpers.status(rootAllowed = true))
        helpers.stop()
        val again = startRoot()
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertSame(again, helpers.service)
        assertEquals(0, shizuku.bindCalls)
    }

    @Test fun rootedShizukuStillNeedsConsent() {
        su.su = false
        shizuku.running(uid = 0)
        assertTrue(helpers.rootAvailable())
        assertTrue(helpers.rootNeeded())
        helpers.start(rootAllowed = false)
        assertEquals(HelperConnection.State.ERROR, helpers.state)
        assertEquals(0, shizuku.bindCalls)
        assertFalse(helpers.authorized())
        helpers.stop()

        helpers.start(rootAllowed = true)
        val helper = FakeHelper(0)
        shizuku.connections.single().first(helper)
        assertEquals(HelperConnection.Mode.SHIZUKU, helpers.mode)
        assertEquals(HelperConnection.State.CONNECTED, helpers.state)
        assertTrue(helpers.verified(helper))
    }

    @Test fun shizukuStatusWithoutStartingAnything() {
        su.su = false
        assertEquals(HelperConnection.Status.NOT_RUNNING, helpers.status(false))
        shizuku.binderAlive = true
        assertEquals(HelperConnection.Status.NEEDS_OK, helpers.status(false))
        helpers.requestAccess(allowRoot = false)
        assertEquals(1, shizuku.permissionRequests)
        shizuku.refused = true
        assertEquals(HelperConnection.Status.REFUSED, helpers.status(false))
        helpers.requestAccess(allowRoot = false)
        assertEquals(1, shizuku.permissionRequests)
        assertEquals(0, shizuku.bindCalls)
        assertNull(helpers.mode)
    }

    @Test fun callAccessIsSetUpOnlyUnderRootWithConsentOutsideCallsAndAtMostOncePerMinute() {
        val helper = startRoot()
        val first = helpers.ensureCallAccess(helper, PKG, missing = true, busy = false)
        assertEquals(1, helper.setups)
        assertTrue(first!!.ready)
        assertTrue(first.appOpChanged && first.companionAdded)

        // Repeated polls inside the minute run nothing, even if Android still reports it missing.
        now += 59_999
        assertNull(helpers.ensureCallAccess(helper, PKG, missing = true, busy = false))
        now += 1
        helper.setupAnswer = CallAccessResult(appOp = true, companion = false, appOpChanged = false,
            companionAdded = false, dialerKept = true, detail = "call companion: exit=1")
        val second = helpers.ensureCallAccess(helper, PKG, missing = true, busy = false)!!
        assertFalse(second.ready)
        assertEquals("call companion: exit=1", second.detail)
        assertEquals(2, helper.setups)

        // Nothing missing, a call in progress, or a helper that is no longer current: nothing runs.
        now += 120_000
        assertNull(helpers.ensureCallAccess(helper, PKG, missing = false, busy = false))
        assertNull(helpers.ensureCallAccess(helper, PKG, missing = true, busy = true))
        assertNull(helpers.ensureCallAccess(FakeHelper(0), PKG, missing = true, busy = false))
        assertEquals(2, helper.setups)

        // After a stop and restart (for example after a reboot) the first check may set it up again.
        helpers.stop()
        val restarted = startRoot()
        assertNotNull(helpers.ensureCallAccess(restarted, PKG, missing = true, busy = false))
        assertEquals(1, restarted.setups)
    }

    @Test fun shizukuNeverSetsUpCallAccess() {
        shizuku.running(uid = 0)
        su.su = false
        helpers.start(rootAllowed = true)
        val helper = FakeHelper(0)
        shizuku.connections.single().first(helper)
        assertNull(helpers.ensureCallAccess(helper, PKG, missing = true, busy = false))
        helpers.stop()
        shizuku.running(uid = 2000)
        helpers.start(rootAllowed = false)
        val shell = FakeHelper(2000)
        shizuku.connections.last().first(shell)
        assertNull(helpers.ensureCallAccess(shell, PKG, missing = true, busy = false))
        assertEquals(0, helper.setups + shell.setups)
    }

    @Test fun callAccessResultSurvivesBinder() {
        val result = CallAccessResult(appOp = true, companion = false, appOpChanged = true, companionAdded = false,
            dialerKept = true, detail = "call companion: exit=255")
        assertEquals(result, CallAccessResult.fromBundle(result.toBundle()))
        assertFalse(result.ready)
        assertFalse(result.summary().contains(PKG))
    }

    @Test fun logsNameThePathButNoPackages() {
        startRoot()
        helpers.stop()
        su.su = false
        helpers.start(rootAllowed = false)
        assertTrue(log.contains("helper: root"))
        assertTrue(log.any { it.startsWith("helper: Shizuku (root not allowed)") })
        assertTrue(log.contains("root: CONNECTED (uid 0)"))
        assertFalse(log.any { it.contains(PKG) })
    }

    private companion object {
        const val PKG = "nl.digitalpals.link.gateway"
    }
}
