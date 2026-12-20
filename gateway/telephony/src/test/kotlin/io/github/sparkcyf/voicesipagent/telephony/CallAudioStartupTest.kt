// Modified by DigitalPals for Link Gateway, 2026-12-13. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.telecom.Call
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyManager
import io.github.sparkcyf.voicesipagent.gateway.CallBridge
import io.github.sparkcyf.voicesipagent.voice.AbstractCallLeg
import io.github.sparkcyf.voicesipagent.voice.CallEndpoint
import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.DigitalPort
import io.github.sparkcyf.voicesipagent.voice.EndpointStatus
import io.github.sparkcyf.voicesipagent.voice.EndpointStatusListener
import io.github.sparkcyf.voicesipagent.voice.FrameClockListener
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.IncomingCallHandler
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.MediaPort
import io.github.sparkcyf.voicesipagent.voice.Party
import java.util.PriorityQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import nl.digitalpals.link.gateway.DigitalPolicy
import nl.digitalpals.link.gateway.contract.DigitalAudio
import nl.digitalpals.link.gateway.digitalBridge
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito.*

/**
 * Offline virtual-clock simulations of call audio initialization with Android's
 * [AudioManager.OnModeChangedListener] callbacks and timed retry fallback.
 *
 * Covers early wake, late/duplicate/absent callbacks, teardown on every path,
 * and offline answer-to-audio delay measurements across realistic mode lags.
 */
class CallAudioStartupTest {
    private data class ScheduledTask(
        val runAtMs: Long,
        val seq: Long,
        val token: Any?,
        val runnable: Runnable,
        var cancelled: Boolean = false,
    ) : Comparable<ScheduledTask> {
        override fun compareTo(other: ScheduledTask): Int =
            compareValuesBy(this, other, { it.runAtMs }, { it.seq })
    }

    /** Thread-safe deterministic virtual clock driving Handler + audio executor + simulated Android events. */
    private class VirtualScheduler {
        @Volatile var nowMs: Long = 0L
            private set
        private var nextSeq = 0L
        private val mainQueue = PriorityQueue<ScheduledTask>()
        private val audioQueue = PriorityQueue<ScheduledTask>()
        private val worldQueue = PriorityQueue<ScheduledTask>()

        @Synchronized
        fun postMain(runnable: Runnable, delayMs: Long = 0L, token: Any? = null) {
            mainQueue.add(ScheduledTask(nowMs + delayMs.coerceAtLeast(0L), nextSeq++, token, runnable))
        }

        @Synchronized
        fun removeMain(runnable: Runnable) {
            mainQueue.forEach { if (it.runnable === runnable) it.cancelled = true }
        }

        @Synchronized
        fun removeMainToken(token: Any?) {
            if (token == null) {
                mainQueue.forEach { it.cancelled = true }
            } else {
                mainQueue.forEach { if (it.token === token) it.cancelled = true }
            }
        }

        @Synchronized
        fun postAudio(runnable: Runnable, delayMs: Long = 0L) {
            audioQueue.add(ScheduledTask(nowMs + delayMs.coerceAtLeast(0L), nextSeq++, null, runnable))
        }

        @Synchronized
        fun at(timeMs: Long, block: () -> Unit) {
            require(timeMs >= nowMs) { "cannot schedule in the past ($timeMs < $nowMs)" }
            worldQueue.add(ScheduledTask(timeMs, nextSeq++, null, Runnable(block)))
        }

        @Synchronized
        fun pendingMainCount(): Int = mainQueue.count { !it.cancelled }

        @Synchronized
        fun pendingAudioCount(): Int = audioQueue.count { !it.cancelled }

        @Synchronized
        private fun pollNext(targetMs: Long?): ScheduledTask? {
            fun clean(q: PriorityQueue<ScheduledTask>): ScheduledTask? {
                while (true) {
                    val head = q.peek() ?: return null
                    if (head.cancelled) q.poll() else return head
                }
            }
            val chosen = listOf(mainQueue, audioQueue, worldQueue)
                .mapNotNull { q -> clean(q)?.let { q to it } }
                .minByOrNull { it.second }
                ?: return null
            if (targetMs != null && chosen.second.runAtMs > targetMs) return null
            return chosen.first.poll()
        }

        /** Runs all tasks due at or before [targetMs] (or until idle if [targetMs] is null). */
        fun runUntil(targetMs: Long? = null, maxSteps: Int = 5_000) {
            var steps = 0
            while (steps++ < maxSteps) {
                val task = pollNext(targetMs) ?: break
                if (task.cancelled) continue
                if (task.runAtMs > nowMs) nowMs = task.runAtMs
                task.runnable.run()
            }
            if (steps > maxSteps) fail("VirtualScheduler exceeded $maxSteps steps")
            if (targetMs != null && targetMs > nowMs) nowMs = targetMs
        }

        @Synchronized
        private fun pollMainNow(): ScheduledTask? {
            while (true) {
                val head = mainQueue.peek() ?: return null
                if (head.cancelled) { mainQueue.poll(); continue }
                if (head.runAtMs > nowMs) return null
                return mainQueue.poll()
            }
        }

        /** Runs only immediately-due main tasks at [nowMs] without advancing virtual time or running audio tasks. */
        fun drainMainNow() {
            while (true) {
                val task = pollMainNow() ?: break
                task.runnable.run()
            }
        }

        @Synchronized
        fun advanceTo(timeMs: Long) {
            require(timeMs >= nowMs) { "cannot move virtual clock backwards ($timeMs < $nowMs)" }
            nowMs = timeMs
        }
    }

    /** Mocked Android [AudioManager] wired to real [SystemAudioModeMonitor] (API 34). */
    private class FakeAndroidAudio(
        private val scheduler: VirtualScheduler,
        initialMode: Int = AudioManager.MODE_RINGTONE,
    ) {
        @Volatile var mode: Int = initialMode
        val mock: AudioManager = mock(AudioManager::class.java)
        private val registrations = mutableListOf<Pair<Executor, AudioManager.OnModeChangedListener>>()
        val allRegistrations = mutableListOf<Pair<Executor, AudioManager.OnModeChangedListener>>()
        var registerCount = 0
            private set
        var unregisterCount = 0
            private set
        val activeListeners: Int get() = registrations.size

        init {
            doAnswer { mode }.`when`(mock).mode
            doAnswer { inv ->
                val exec = inv.getArgument<Executor>(0)
                val listener = inv.getArgument<AudioManager.OnModeChangedListener>(1)
                registerCount++
                val entry = exec to listener
                registrations += entry
                allRegistrations += entry
                null
            }.`when`(mock).addOnModeChangedListener(
                any(Executor::class.java),
                any(AudioManager.OnModeChangedListener::class.java),
            )
            doAnswer { inv ->
                val listener = inv.getArgument<AudioManager.OnModeChangedListener>(0)
                if (registrations.removeIf { it.second === listener }) {
                    unregisterCount++
                }
                null
            }.`when`(mock).removeOnModeChangedListener(any(AudioManager.OnModeChangedListener::class.java))
        }

        /** Changes [mode] and optionally delivers [AudioManager.OnModeChangedListener.onModeChanged]. */
        fun setMode(newMode: Int, notify: Boolean = true) {
            mode = newMode
            if (notify) notifyMode(newMode)
        }

        /** Delivers [reportedMode] to currently registered listeners without requiring a mode transition. */
        fun notifyMode(reportedMode: Int = mode) {
            registrations.toList().forEach { (exec, listener) ->
                exec.execute { listener.onModeChanged(reportedMode) }
            }
        }

        /** Delivers a stale/late callback to an earlier registered listener, bypassing removal. */
        fun notifyStaleListener(index: Int, reportedMode: Int) {
            val (exec, listener) = allRegistrations[index]
            exec.execute { listener.onModeChanged(reportedMode) }
        }

        fun monitor(sdk: Int = 34): SystemAudioModeMonitor =
            SystemAudioModeMonitor({ mock }, Executor { scheduler.postMain(it) }, sdk = sdk)
    }

    private class TestDigitalPort(override val isClockSource: Boolean) : DigitalPort {
        override val format = DigitalAudio.format
        @Volatile var clock: FrameClockListener? = null
        private var frames = 0L
        override fun played() = frames
        override fun setClockListener(listener: FrameClockListener?) { clock = listener }
        override fun readFrame() = ShortArray(320)
        override fun capture() = readFrame()
        override fun writeFrame(frame: ShortArray) { frames++ }
    }

    private class TestHandle : CallAudioHandle {
        override val port = TestDigitalPort(isClockSource = true)
        var closes = 0
        override fun close() { closes++ }
    }

    private class FakeSipLeg(
        id: String,
        direction: LegDirection,
        remote: Party,
        target: String?,
    ) : AbstractCallLeg(id, "sip", direction, remote, target, null) {
        override fun ring() { transition(LegState.RINGING) }
        override fun answer() { transition(LegState.CONNECTED) }
        override fun hangup(cause: HangupCause) { transition(LegState.ENDED, cause) }
        override fun sendDtmf(digit: Char, durationMs: Int) = Unit
        fun remoteAnswered() { transition(LegState.CONNECTED) }
        fun mediaUp(port: TestDigitalPort) = publishMedia(port)
    }

    private class FakeSipEndpoint : CallEndpoint {
        override val name = "sip"
        override val status = EndpointStatus(true, "registered")
        val dialed = CopyOnWriteArrayList<FakeSipLeg>()
        @Volatile var dialLatch = CountDownLatch(1)
        private var ids = 1
        override fun setIncomingCallHandler(handler: IncomingCallHandler?) = Unit
        override fun addStatusListener(listener: EndpointStatusListener) = Unit
        override fun removeStatusListener(listener: EndpointStatusListener) = Unit
        override fun dial(target: String, caller: Party, line: Int?): CallLeg {
            val leg = FakeSipLeg("s${ids++}", LegDirection.OUTBOUND, caller, target)
            dialed += leg
            dialLatch.countDown()
            return leg
        }
    }

    private lateinit var scheduler: VirtualScheduler
    private lateinit var main: Handler
    private lateinit var context: Context
    private lateinit var telecom: TelecomManager
    private lateinit var service: GatewayInCallService
    private lateinit var simAccount: PhoneAccountHandle
    private lateinit var sims: SimSlots
    private lateinit var fakeAudio: FakeAndroidAudio
    private val callbacks = mutableMapOf<Call, MutableList<Call.Callback>>()

    private var endpoint: CellularEndpoint? = null
    private var openAttempts = mutableListOf<Long>()
    private var openedHandles = mutableListOf<TestHandle>()
    private var openDurationMs = 0L
    private var forceOpenError: (() -> Exception?)? = null

    private fun bindMainHandler() {
        main = mock(Handler::class.java)
        doAnswer { scheduler.postMain(it.getArgument(0)); true }.`when`(main).post(any(Runnable::class.java))
        doAnswer { scheduler.postMain(it.getArgument(0), it.getArgument(1)); true }
            .`when`(main).postDelayed(any(Runnable::class.java), anyLong())
        doAnswer { scheduler.postMain(it.getArgument(0), it.getArgument(2), it.getArgument(1)); true }
            .`when`(main).postDelayed(any(Runnable::class.java), any(), anyLong())
        doAnswer { scheduler.removeMain(it.getArgument(0)); null }
            .`when`(main).removeCallbacks(any(Runnable::class.java))
        doAnswer { scheduler.removeMain(it.getArgument(0)); null }
            .`when`(main).removeCallbacks(any(Runnable::class.java), any())
        doAnswer { scheduler.removeMainToken(it.getArgument(0)); null }
            .`when`(main).removeCallbacksAndMessages(any())
    }

    @Before fun setup() {
        scheduler = VirtualScheduler()
        bindMainHandler()

        context = mock(Context::class.java)
        telecom = mock(TelecomManager::class.java)
        service = mock(GatewayInCallService::class.java)
        simAccount = mock(PhoneAccountHandle::class.java)
        sims = object : SimSlots {
            override fun active() = listOf(SimSlot(0, SUBSCRIPTION_ID, "Selected", simAccount))
            override fun slotOf(account: PhoneAccountHandle?) = if (account == simAccount) 0 else null
            override fun defaultAccount() = simAccount
        }

        doReturn(context).`when`(context).applicationContext
        doReturn(PackageManager.PERMISSION_GRANTED).`when`(context).checkSelfPermission(Manifest.permission.CALL_PHONE)
        doReturn(telecom).`when`(context).getSystemService(TelecomManager::class.java)
        doReturn(mock(TelephonyManager::class.java)).`when`(context).getSystemService(TelephonyManager::class.java)
        val account = mock(PhoneAccount::class.java)
        doReturn(true).`when`(account).hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        doReturn(account).`when`(telecom).getPhoneAccount(any(PhoneAccountHandle::class.java))
        doReturn(false).`when`(service).microphoneMuted
        doReturn(false).`when`(telecom).isInCall

        fakeAudio = FakeAndroidAudio(scheduler, AudioManager.MODE_RINGTONE)
        openAttempts = mutableListOf()
        openedHandles = mutableListOf()
        openDurationMs = 0L
        forceOpenError = null
        callbacks.clear()
        CellularEndpoint.attachService(service)
    }

    @After fun teardown() {
        endpoint?.close()
        scheduler.runUntil()
        CellularEndpoint.detachService(service)
    }

    private fun resetSimulation(initialMode: Int = AudioManager.MODE_RINGTONE) {
        endpoint?.let {
            it.close()
            scheduler.runUntil()
        }
        endpoint = null
        scheduler = VirtualScheduler()
        bindMainHandler()
        fakeAudio = FakeAndroidAudio(scheduler, initialMode)
        openAttempts.clear()
        openedHandles.clear()
        openDurationMs = 0L
        forceOpenError = null
        callbacks.clear()
    }

    private fun startEndpoint(
        subscription: Int? = SUBSCRIPTION_ID,
        audioMode: AudioModeMonitor = fakeAudio.monitor(),
    ): CellularEndpoint {
        endpoint?.let {
            it.close()
            scheduler.runUntil()
        }
        val ep = CellularEndpoint(
            context = context,
            audioOpener = CallAudioOpener { _ ->
                openAttempts += scheduler.nowMs
                forceOpenError?.invoke()?.let { throw it }
                if (fakeAudio.mode != AudioManager.MODE_IN_CALL) throw AudioModePending()
                TestHandle().also { openedHandles += it }
            },
            logger = {},
            main = main,
            audioExecutor = Executor { task -> scheduler.postAudio(task, openDurationMs) },
            sims = sims,
            subscription = subscription,
            admitted = { true },
            audioMode = audioMode,
        )
        ep.setReadiness(true, "calling")
        scheduler.drainMainNow()
        endpoint = ep
        return ep
    }

    @Suppress("DEPRECATION")
    private fun makeCall(
        initial: Int = Call.STATE_RINGING,
        direction: Int = Call.Details.DIRECTION_INCOMING,
        number: String = "+31612345678",
    ): Call {
        val c = mock(Call::class.java)
        val details = mock(Call.Details::class.java)
        val uri = mock(Uri::class.java)
        doReturn(initial).`when`(c).state
        doReturn(details).`when`(c).details
        doReturn(direction).`when`(details).callDirection
        doReturn(simAccount).`when`(details).accountHandle
        doReturn(TelecomManager.PRESENTATION_ALLOWED).`when`(details).handlePresentation
        doReturn(number).`when`(uri).schemeSpecificPart
        doReturn(uri).`when`(details).handle
        callbacks[c] = mutableListOf()
        doAnswer { callbacks.getValue(c).add(it.getArgument(0)); null }.`when`(c)
            .registerCallback(any(Call.Callback::class.java), eq(main))
        doAnswer { callbacks.getValue(c).remove(it.getArgument<Call.Callback>(0)); null }.`when`(c)
            .unregisterCallback(any(Call.Callback::class.java))
        return c
    }

    @Suppress("DEPRECATION")
    private fun setState(c: Call, value: Int) {
        doReturn(value).`when`(c).state
        callbacks.getValue(c).toList().forEach { it.onStateChanged(c, value) }
    }

    private fun startAnsweredIncoming(ep: CellularEndpoint, call: Call = makeCall()): Pair<Call, CellularLeg> {
        lateinit var leg: CellularLeg
        ep.setIncomingCallHandler { leg = it as CellularLeg }
        ep.onCallAdded(service, call)
        leg.answer()
        scheduler.drainMainNow()
        setState(call, Call.STATE_ACTIVE)
        return call to leg
    }

    // ------------------------------------------------------------ Early wake

    @Test fun audioModeCallbackWakesInitializationEarlierDuringFirstRetryWindow() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)

        // Initial attempt runs at t=0, sees MODE_RINGTONE, schedules 300 ms retry.
        scheduler.runUntil(0L)
        assertEquals(listOf(0L), openAttempts)
        assertNull(leg.media)
        assertEquals(1, fakeAudio.activeListeners)

        // Android enters MODE_IN_CALL at t=40 ms -> callback wakes initialization immediately.
        scheduler.at(40L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = true) }
        scheduler.runUntil(100L)

        assertEquals(listOf(0L, 40L), openAttempts)
        assertNotNull(leg.media)
        assertEquals(1, openedHandles.size)
        assertEquals(0, openedHandles.single().closes)
        assertEquals("listener unregistered once audio opens", 0, fakeAudio.activeListeners)
        assertEquals(1, fakeAudio.unregisterCount)

        // Even past the old 300 ms timer, no duplicate open happens.
        scheduler.runUntil(1_000L)
        assertEquals(listOf(0L, 40L), openAttempts)
        assertEquals(1, openedHandles.size)
    }

    @Test fun lateAudioModeCallbackWakesLaterRetryWindowEarlier() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)

        // t=0 fails -> schedules 300 ms retry; t=300 fails -> schedules 600 ms retry (for t=900).
        // Mode finally arrives at t=360 ms -> wakes immediately instead of sleeping until t=900.
        scheduler.at(360L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = true) }
        scheduler.runUntil(2_000L)

        assertEquals(listOf(0L, 300L, 360L), openAttempts)
        assertNotNull(leg.media)
        assertEquals(1, openedHandles.size)
        assertEquals(0, fakeAudio.activeListeners)
    }

    @Test fun audioModeCallbackArrivingWhileAttemptIsInFlightWakesImmediatelyAfterFailure() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)

        // Attempt 1 is queued on audioQueue at t=0. Deliver MODE_IN_CALL while Attempt 1 is in-flight.
        assertEquals(1, scheduler.pendingAudioCount())
        scheduler.advanceTo(12L)
        fakeAudio.notifyMode(AudioManager.MODE_IN_CALL)
        scheduler.drainMainNow()
        assertEquals("must not launch concurrent open while in-flight", 1, scheduler.pendingAudioCount())
        assertTrue(openAttempts.isEmpty())

        // Attempt 1 throws AudioModePending (simulating having read RINGTONE before mode changed),
        // then Attempt 2 runs immediately at t=12 ms instead of sleeping 300 ms.
        var first = true
        forceOpenError = {
            if (first) {
                first = false
                AudioModePending()
            } else {
                fakeAudio.mode = AudioManager.MODE_IN_CALL
                null
            }
        }
        scheduler.runUntil(20L)

        assertEquals(listOf(12L, 12L), openAttempts)
        assertNotNull(leg.media)
        assertEquals(1, openedHandles.size)
        assertEquals(0, fakeAudio.activeListeners)
    }

    @Test fun leavingInCallModeWhileInFlightClearsPendingWakeUntilReEntry() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)

        // While Attempt 1 is in-flight, mode briefly enters IN_CALL then drops back to NORMAL.
        scheduler.advanceTo(10L)
        fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = true)
        scheduler.drainMainNow()
        scheduler.advanceTo(15L)
        fakeAudio.setMode(AudioManager.MODE_NORMAL, notify = true)
        scheduler.drainMainNow()

        // Attempt 1 fails with AudioModePending; because mode left IN_CALL, it schedules the 300 ms timer
        // rather than immediately retrying into MODE_NORMAL.
        scheduler.runUntil(20L)
        assertEquals(listOf(15L), openAttempts)
        assertNull(leg.media)

        // When MODE_IN_CALL genuinely returns at t=60 ms, it wakes immediately.
        scheduler.at(60L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = true) }
        scheduler.runUntil(100L)
        assertEquals(listOf(15L, 60L), openAttempts)
        assertNotNull(leg.media)
        assertEquals(0, fakeAudio.activeListeners)
    }

    @Test fun nonInCallModesAreIgnoredWithoutDisturbingTimedRetries() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)

        scheduler.at(20L) { fakeAudio.setMode(AudioManager.MODE_NORMAL, notify = true) }
        scheduler.at(50L) { fakeAudio.setMode(AudioManager.MODE_RINGTONE, notify = true) }
        scheduler.at(80L) { fakeAudio.setMode(AudioManager.MODE_IN_COMMUNICATION, notify = true) }
        scheduler.at(120L) { fakeAudio.setMode(AudioManager.MODE_CALL_SCREENING, notify = true) }
        scheduler.at(250L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = false) }
        scheduler.runUntil(400L)

        // Only Attempt 1 (t=0) and Timed Retry #1 (t=300) ran; non-IN_CALL modes caused zero spurious opens.
        assertEquals(listOf(0L, 300L), openAttempts)
        assertNotNull(leg.media)
        assertEquals(0, fakeAudio.activeListeners)
    }

    @Test fun nonPendingFailureOnPixelAbortsImmediatelyEvenIfModeCallbackArrived() {
        forceOpenError = { SecurityException("helper denied") }
        val ep = startEndpoint(subscription = SUBSCRIPTION_ID)
        val (call, leg) = startAnsweredIncoming(ep)

        // Deliver MODE_IN_CALL while Attempt 1 is in-flight.
        fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = true)
        scheduler.drainMainNow()
        scheduler.runUntil(1_000L)

        assertEquals(listOf(0L), openAttempts)
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(HangupCause.NETWORK_ERROR, leg.endCause)
        assertEquals(0, fakeAudio.activeListeners)
        verify(call).disconnect()
    }

    @Test fun callbackArrivingDuringFinalTimedRetryStillGetsOneLastWake() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)

        // Run up to t=2999 ms; Timed Retry #4 (the 5th timed attempt) is scheduled at t=3000 ms.
        scheduler.runUntil(2_999L)
        assertEquals(listOf(0L, 300L, 900L, 1_800L), openAttempts)
        assertNull(leg.media)

        // Let the timer at t=3000 schedule Attempt 5 onto audioQueue without running Attempt 5 yet.
        scheduler.advanceTo(3_000L)
        scheduler.drainMainNow()
        assertEquals(1, scheduler.pendingAudioCount())

        // MODE_IN_CALL arrives while Attempt 5 is in-flight.
        fakeAudio.notifyMode(AudioManager.MODE_IN_CALL)
        scheduler.drainMainNow()

        var failFifth = true
        forceOpenError = {
            if (failFifth) {
                failFifth = false
                AudioModePending()
            } else {
                fakeAudio.mode = AudioManager.MODE_IN_CALL
                null
            }
        }
        scheduler.runUntil(3_500L)

        assertEquals(listOf(0L, 300L, 900L, 1_800L, 3_000L, 3_000L), openAttempts)
        assertEquals(LegState.CONNECTED, leg.state)
        assertNotNull(leg.media)
        assertEquals(0, fakeAudio.activeListeners)
    }

    // ------------------------------------------------------------ Duplicate callbacks

    @Test fun duplicateInCallCallbacksOpenAudioExactlyOnce() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)
        scheduler.runUntil(0L)
        assertEquals(listOf(0L), openAttempts)

        // Burst of duplicate MODE_IN_CALL callbacks while waiting and while woken attempt is in-flight.
        scheduler.at(40L) {
            fakeAudio.mode = AudioManager.MODE_IN_CALL
            fakeAudio.notifyMode(AudioManager.MODE_IN_CALL)
            fakeAudio.notifyMode(AudioManager.MODE_IN_CALL)
            fakeAudio.notifyMode(AudioManager.MODE_IN_CALL)
        }
        scheduler.at(41L) { fakeAudio.notifyMode(AudioManager.MODE_IN_CALL) }
        scheduler.at(50L) { fakeAudio.notifyMode(AudioManager.MODE_IN_CALL) }
        scheduler.runUntil(1_000L)

        assertEquals(listOf(0L, 40L), openAttempts)
        assertEquals(1, openedHandles.size)
        assertEquals(0, openedHandles.single().closes)
        assertNotNull(leg.media)
        assertEquals(0, fakeAudio.activeListeners)
    }

    @Test fun duplicateInCallCallbacksWhileStillPendingPreserveTimedRetries() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)
        scheduler.runUntil(0L)

        // Callback fires at t=40 ms, but mode isn't actually readable yet (open still throws AudioModePending).
        // Several duplicate MODE_IN_CALL callbacks follow without leaving MODE_IN_CALL.
        scheduler.at(40L) { fakeAudio.notifyMode(AudioManager.MODE_IN_CALL) }
        scheduler.at(45L) { fakeAudio.notifyMode(AudioManager.MODE_IN_CALL) }
        scheduler.at(50L) { fakeAudio.notifyMode(AudioManager.MODE_IN_CALL) }
        scheduler.at(60L) { fakeAudio.notifyMode(AudioManager.MODE_IN_CALL) }

        // Mode becomes genuinely ready at t=900 ms (no further callback); timed retries must still recover it.
        scheduler.at(900L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = false) }
        scheduler.runUntil(2_000L)

        // t=0 initial, t=40 single callback wake (-> +300 = t=340), t=340 timed #1 (-> +600 = t=940), t=940 succeeds.
        assertEquals(listOf(0L, 40L, 340L, 940L), openAttempts)
        assertEquals(LegState.CONNECTED, leg.state)
        assertNotNull(leg.media)
        assertEquals(1, openedHandles.size)
        assertEquals(0, fakeAudio.activeListeners)
    }

    @Test fun rapidModeFlappingIsBoundedAndPreservesFullTimedRetryWindow() {
        val ep = startEndpoint()
        val (call, leg) = startAnsweredIncoming(ep)
        scheduler.runUntil(0L)

        // Adversarial mode-flap storm: 10 NORMAL <-> IN_CALL transitions while open keeps throwing AudioModePending.
        for (i in 1..10) {
            val t = i * 20L
            scheduler.at(t) { fakeAudio.notifyMode(AudioManager.MODE_NORMAL) }
            scheduler.at(t + 5L) { fakeAudio.notifyMode(AudioManager.MODE_IN_CALL) }
        }
        scheduler.runUntil(10_000L)

        // Exactly 1 initial + MAX_CALLBACK_WAKES (3) callback wakes + 4 timed retries = 8 total opens,
        // and the call was NOT aborted prematurely during the 200 ms flap storm.
        assertEquals(CellularLeg.MAX_TIMED_ATTEMPTS + CellularLeg.MAX_CALLBACK_WAKES, openAttempts.size)
        assertTrue("timed retries survived past 3s", openAttempts.last() >= 3_000L)
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(0, fakeAudio.activeListeners)
        verify(call).disconnect()
    }

    // ------------------------------------------------------------ Late callbacks

    @Test fun lateCallbackAfterImmediateSuccessIsIgnored() {
        fakeAudio.mode = AudioManager.MODE_IN_CALL
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)
        scheduler.runUntil(0L)

        assertEquals(listOf(0L), openAttempts)
        assertNotNull(leg.media)
        assertEquals(0, fakeAudio.activeListeners)

        // Deliver a stale/late callback directly to the previously registered listener.
        scheduler.at(50L) { fakeAudio.notifyStaleListener(0, AudioManager.MODE_IN_CALL) }
        scheduler.runUntil(500L)

        assertEquals(listOf(0L), openAttempts)
        assertEquals(1, openedHandles.size)
        assertEquals(0, openedHandles.single().closes)
        assertNotNull(leg.media)
    }

    @Test fun lateCallbackAfterTimedRetrySuccessIsIgnored() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)

        // Mode becomes ready at t=250 ms without firing a callback -> Timed Retry #1 opens audio at t=300 ms.
        scheduler.at(250L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = false) }
        // Late callback arrives at t=320 ms after audio is already up.
        scheduler.at(320L) { fakeAudio.notifyStaleListener(0, AudioManager.MODE_IN_CALL) }
        scheduler.runUntil(1_000L)

        assertEquals(listOf(0L, 300L), openAttempts)
        assertEquals(1, openedHandles.size)
        assertEquals(0, openedHandles.single().closes)
        assertEquals(0, fakeAudio.activeListeners)
        assertNotNull(leg.media)
    }

    @Test fun lateCallbackAfterHangupDoesNotReopenAudio() {
        // Case A: SystemAudioModeMonitor callback queued on main before hangup runs; hangup runs first.
        val ep = startEndpoint()
        val (call, leg) = startAnsweredIncoming(ep)
        scheduler.runUntil(0L)
        assertEquals(listOf(0L), openAttempts)
        assertEquals(1, fakeAudio.activeListeners)

        scheduler.advanceTo(40L)
        leg.hangup(HangupCause.NORMAL)
        fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = true)
        scheduler.runUntil(500L)

        assertEquals(listOf(0L), openAttempts)
        assertTrue(openedHandles.isEmpty())
        assertNull(leg.media)
        assertEquals(0, fakeAudio.activeListeners)
        verify(call).disconnect()

        // Case B: Raw/custom AudioModeMonitor delivering a late callback directly after watch.close() + hangup.
        resetSimulation()
        var deliveredCallback: ((Int) -> Unit)? = null
        var closeCount = 0
        val rawMonitor = AudioModeMonitor { cb ->
            deliveredCallback = cb
            AutoCloseable { closeCount++ }
        }
        val ep2 = startEndpoint(audioMode = rawMonitor)
        val (call2, leg2) = startAnsweredIncoming(ep2)
        scheduler.runUntil(0L)
        assertEquals(listOf(0L), openAttempts)

        leg2.hangup(HangupCause.NORMAL)
        scheduler.drainMainNow()
        assertEquals(1, closeCount)

        fakeAudio.mode = AudioManager.MODE_IN_CALL
        deliveredCallback!!.invoke(AudioManager.MODE_IN_CALL)
        scheduler.runUntil(1_000L)

        assertEquals(listOf(0L), openAttempts)
        assertTrue(openedHandles.isEmpty())
        assertNull(leg2.media)
        verify(call2).disconnect()
    }

    @Test fun staleCallbackFromPreviousCallCannotWakeOrDisturbNextCall() {
        val captured = mutableListOf<(Int) -> Unit>()
        var closes = 0
        val monitor = AudioModeMonitor { cb ->
            captured += cb
            AutoCloseable { closes++ }
        }
        val ep = startEndpoint(audioMode = monitor)

        // Call 1 starts, fails Attempt 1, then hangs up and disconnects cleanly.
        val (call1, leg1) = startAnsweredIncoming(ep)
        scheduler.runUntil(0L)
        assertEquals(1, captured.size)
        leg1.hangup(HangupCause.NORMAL)
        scheduler.drainMainNow()
        setState(call1, Call.STATE_DISCONNECTED)
        ep.onCallRemoved(service, call1)
        assertEquals(1, closes)

        // Call 2 starts and is waiting for its own audio mode transition.
        openAttempts.clear()
        val (_, leg2) = startAnsweredIncoming(ep, makeCall(number = "+31687654321"))
        scheduler.runUntil(0L)
        assertEquals(listOf(0L), openAttempts)
        assertEquals(2, captured.size)

        // Stale callback from Call 1 fires at t=30 ms -> must NOT wake Call 2.
        scheduler.advanceTo(30L)
        captured[0].invoke(AudioManager.MODE_IN_CALL)
        scheduler.drainMainNow()
        assertEquals(listOf(0L), openAttempts)
        assertEquals(0, scheduler.pendingAudioCount())

        // Call 2's own callback fires at t=55 ms -> wakes Call 2 cleanly.
        scheduler.advanceTo(55L)
        fakeAudio.mode = AudioManager.MODE_IN_CALL
        captured[1].invoke(AudioManager.MODE_IN_CALL)
        scheduler.runUntil(100L)

        assertEquals(listOf(0L, 55L), openAttempts)
        assertNotNull(leg2.media)
        assertEquals(2, closes)
    }

    // ------------------------------------------------------------ Absent callbacks & fallback

    @Test fun absentCallbackPreservesFullTimedRetryScheduleAndSucceeds() {
        val ep = startEndpoint()
        val (_, leg) = startAnsweredIncoming(ep)

        // Mode becomes IN_CALL at t=950 ms, but Android NEVER delivers onModeChanged.
        scheduler.at(950L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = false) }
        scheduler.runUntil(3_000L)

        // 0 ms -> +300 (300) -> +600 (900) -> +900 (1800, succeeds).
        assertEquals(listOf(0L, 300L, 900L, 1_800L), openAttempts)
        assertEquals(LegState.CONNECTED, leg.state)
        assertNotNull(leg.media)
        assertEquals(1, openedHandles.size)
        assertEquals(0, fakeAudio.activeListeners)
    }

    @Test fun absentCallbackExhaustsTimedRetriesAt3000msUnregistersAndRestoresMute() {
        val ep = startEndpoint()
        val (call, leg) = startAnsweredIncoming(ep)

        scheduler.runUntil(5_000L)

        // Exact legacy retry timings preserved: 0, 300, 900, 1800, 3000 ms.
        assertEquals(listOf(0L, 300L, 900L, 1_800L, 3_000L), openAttempts)
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(HangupCause.NETWORK_ERROR, leg.endCause)
        assertNull(leg.media)
        assertEquals(0, fakeAudio.activeListeners)
        assertEquals(1, fakeAudio.unregisterCount)
        verify(call).disconnect()
        verify(service, never()).setMuted(false)

        // Mute restores after STATE_DISCONNECTED, and a late callback afterwards is a no-op.
        setState(call, Call.STATE_DISCONNECTED)
        verify(service, times(1)).setMuted(false)
        fakeAudio.notifyStaleListener(0, AudioManager.MODE_IN_CALL)
        scheduler.runUntil(6_000L)
        assertEquals(5, openAttempts.size)
    }

    @Test fun unsupportedApiAndThrowingMonitorFallBackCleanlyToTimedRetries() {
        // Case 1: API < 31 (unsupported).
        val epUnsupported = startEndpoint(audioMode = fakeAudio.monitor(sdk = 30))
        val (_, leg1) = startAnsweredIncoming(epUnsupported)
        scheduler.at(100L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = true) }
        scheduler.runUntil(500L)
        assertEquals(0, fakeAudio.registerCount)
        assertEquals(listOf(0L, 300L), openAttempts)
        assertNotNull(leg1.media)

        // Case 2: monitor.watch throws unexpectedly.
        resetSimulation()
        val throwingMonitor = AudioModeMonitor { throw IllegalStateException("AudioService binder error") }
        val epThrowing = startEndpoint(audioMode = throwingMonitor)
        val (_, leg2) = startAnsweredIncoming(epThrowing)
        scheduler.at(100L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = false) }
        scheduler.runUntil(500L)
        assertEquals(listOf(0L, 300L), openAttempts)
        assertNotNull(leg2.media)
    }

    // ------------------------------------------------------------ Teardown

    @Test fun teardownUnregistersOnceAcrossHoldDisconnectReadinessLossAndClose() {
        fun assertCleanTeardown(trigger: (CellularEndpoint, Call, CellularLeg) -> Unit) {
            resetSimulation()
            val ep = startEndpoint()
            val (call, leg) = startAnsweredIncoming(ep)
            scheduler.runUntil(0L)
            assertEquals(1, fakeAudio.activeListeners)
            assertEquals(1, fakeAudio.registerCount)

            trigger(ep, call, leg)
            scheduler.runUntil(100L)

            assertEquals("listener must be unregistered on teardown", 0, fakeAudio.activeListeners)
            assertEquals("unregister must happen once", 1, fakeAudio.unregisterCount)

            // Repeated teardown events and late callbacks must be harmless.
            setState(call, Call.STATE_DISCONNECTED)
            ep.onCallRemoved(service, call)
            fakeAudio.notifyStaleListener(0, AudioManager.MODE_IN_CALL)
            scheduler.runUntil(1_000L)
            assertEquals(1, fakeAudio.unregisterCount)
            assertEquals(1, openAttempts.size)
        }

        assertCleanTeardown { _, call, _ -> setState(call, Call.STATE_HOLDING) }
        assertCleanTeardown { _, call, _ -> setState(call, Call.STATE_DISCONNECTING) }
        assertCleanTeardown { _, call, _ -> setState(call, Call.STATE_DISCONNECTED) }
        assertCleanTeardown { ep, _, _ -> ep.setReadiness(false, "helper lost") }
        assertCleanTeardown { ep, _, _ -> ep.close() }
        assertCleanTeardown { _, _, leg -> leg.hangup(HangupCause.NORMAL) }
        assertCleanTeardown { _, _, _ -> CellularEndpoint.detachService(service); CellularEndpoint.attachService(service) }
    }

    @Test fun throwingWatchCloseDoesNotBlockTeardownOrMuteRestore() {
        var closes = 0
        val badCloseMonitor = AudioModeMonitor {
            AutoCloseable {
                closes++
                throw IllegalStateException("removeOnModeChangedListener failed")
            }
        }
        val ep = startEndpoint(audioMode = badCloseMonitor)
        val (call, leg) = startAnsweredIncoming(ep)
        scheduler.runUntil(0L)

        leg.hangup(HangupCause.NORMAL)
        scheduler.drainMainNow()
        assertEquals(1, closes)
        verify(call).disconnect()
        setState(call, Call.STATE_DISCONNECTED)
        verify(service, times(1)).setMuted(false)
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(1, closes)
    }

    @Test fun unownedOrLocallyAnsweredCallsNeverRegisterAudioModeListener() {
        val ep = startEndpoint()
        lateinit var leg: CellularLeg
        ep.setIncomingCallHandler { leg = it as CellularLeg }

        // Locally answered on Pixel handset: released without ever watching AudioManager.
        val local = makeCall()
        ep.onCallAdded(service, local)
        setState(local, Call.STATE_ACTIVE)
        scheduler.runUntil(100L)
        assertEquals(HangupCause.CANCELLED, leg.endCause)
        assertEquals(0, fakeAudio.registerCount)
        setState(local, Call.STATE_DISCONNECTED)
        ep.onCallRemoved(service, local)

        // Unanswered ringing call released when readiness drops: never watches AudioManager.
        val unanswered = makeCall()
        ep.onCallAdded(service, unanswered)
        ep.setReadiness(false, "paused")
        scheduler.runUntil(100L)
        assertEquals(0, fakeAudio.registerCount)
        setState(unanswered, Call.STATE_DISCONNECTED)
        ep.onCallRemoved(service, unanswered)
        ep.setReadiness(true, "calling")

        // Mute state unavailable when call goes active: aborts before watching AudioManager.
        doReturn(null).`when`(service).microphoneMuted
        val noMute = makeCall()
        ep.onCallAdded(service, noMute)
        leg.answer()
        scheduler.drainMainNow()
        setState(noMute, Call.STATE_ACTIVE)
        scheduler.runUntil(100L)
        assertEquals(LegState.ENDED, leg.state)
        assertEquals(0, fakeAudio.registerCount)
    }

    // ------------------------------------------------------------ Offline answer-to-audio delay measurement

    private data class DelaySample(
        val modeLagAfterActiveMs: Long,
        val callbackAnswerToAudioMs: Long,
        val timedOnlyAnswerToAudioMs: Long,
        val callbackSavedMs: Long,
    )

    private fun measureIncomingAnswerToAudioDelay(
        answerToActiveMs: Long,
        modeLagAfterActiveMs: Long,
        openCostMs: Long,
        deliverModeCallback: Boolean,
    ): Long {
        resetSimulation(
            initialMode = if (modeLagAfterActiveMs == 0L) AudioManager.MODE_IN_CALL else AudioManager.MODE_RINGTONE,
        )
        openDurationMs = openCostMs

        val ep = startEndpoint(audioMode = fakeAudio.monitor())
        val sip = FakeSipEndpoint()
        val bridge: CallBridge = digitalBridge(ep, sip, DigitalPolicy({ true }, { scheduler.nowMs }))
        bridge.start()
        val bridgeHandlerField = CellularEndpoint::class.java.getDeclaredField("handler").apply { isAccessible = true }
        val bridgeHandler = checkNotNull(bridgeHandlerField.get(ep) as IncomingCallHandler?)
        val claimed = AtomicReference<CellularLeg?>()
        ep.setIncomingCallHandler { leg ->
            claimed.set(leg as CellularLeg)
            bridgeHandler.onIncomingCall(leg)
        }

        try {
            val call = makeCall()
            var answerAtMs = -1L
            doAnswer {
                answerAtMs = scheduler.nowMs
                val activeAt = answerAtMs + answerToActiveMs
                scheduler.at(activeAt) { setState(call, Call.STATE_ACTIVE) }
                if (modeLagAfterActiveMs > 0L) {
                    scheduler.at(activeAt + modeLagAfterActiveMs) {
                        fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = deliverModeCallback)
                    }
                }
                null
            }.`when`(call).answer(VideoProfile.STATE_AUDIO_ONLY)

            ep.onCallAdded(service, call)
            assertTrue(sip.dialLatch.await(5, TimeUnit.SECONDS))
            val leg = checkNotNull(claimed.get())
            val sipLeg = sip.dialed.single()

            var audioPublishedAtMs = -1L
            leg.addListener(object : CallLeg.Listener {
                override fun onStateChanged(leg: CallLeg, state: LegState) = Unit
                override fun onMediaChanged(leg: CallLeg, media: MediaPort?) {
                    if (media != null && audioPublishedAtMs < 0L) audioPublishedAtMs = scheduler.nowMs
                }
            })

            // Remote Link client answers at virtual t=1000 ms; SIP media is already ready.
            scheduler.advanceTo(1_000L)
            sipLeg.mediaUp(TestDigitalPort(isClockSource = false))
            sipLeg.remoteAnswered()

            // Wait for CallBridge's worker to post leg.answer() onto main, then run the virtual clock.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (answerAtMs < 0L) {
                scheduler.drainMainNow()
                if (System.nanoTime() >= deadline) fail("Timed out waiting for bridge to execute leg.answer()")
                Thread.yield()
            }

            scheduler.runUntil(6_000L)
            assertTrue("answer must have executed", answerAtMs >= 0L)
            assertTrue("cellular audio must have opened", audioPublishedAtMs >= answerAtMs)
            assertNotNull(leg.media)
            assertEquals(0, fakeAudio.activeListeners)

            // Wait for CallBridge to cross-connect MediaBridge and verify a digital audio frame pumps.
            val bridgeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (bridge.session?.media == null) {
                if (System.nanoTime() >= bridgeDeadline) fail("Timed out waiting for MediaBridge")
                Thread.yield()
            }
            openedHandles.single().port.clock!!.onFrame()

            // Tear down cleanly.
            setState(call, Call.STATE_DISCONNECTED)
            ep.onCallRemoved(service, call)
            return audioPublishedAtMs - answerAtMs
        } finally {
            bridge.stop()
            ep.close()
            scheduler.runUntil()
        }
    }

    @Test fun measureOfflineAnswerToAudioDelayAcrossModeLags() {
        val answerToActiveMs = 50L
        val openCostMs = 10L
        val lags = listOf(0L, 20L, 50L, 120L, 250L, 350L, 950L, 1_850L)

        val samples = lags.map { lag ->
            val withCallback = measureIncomingAnswerToAudioDelay(
                answerToActiveMs = answerToActiveMs,
                modeLagAfterActiveMs = lag,
                openCostMs = openCostMs,
                deliverModeCallback = true,
            )
            val timedOnly = measureIncomingAnswerToAudioDelay(
                answerToActiveMs = answerToActiveMs,
                modeLagAfterActiveMs = lag,
                openCostMs = openCostMs,
                deliverModeCallback = false,
            )
            DelaySample(lag, withCallback, timedOnly, timedOnly - withCallback)
        }

        val expectedTimedBucket = mapOf(
            0L to 0L,
            20L to 300L,
            50L to 300L,
            120L to 300L,
            250L to 300L,
            350L to 900L,
            950L to 1_800L,
            1_850L to 3_000L,
        )
        for (s in samples) {
            val expectedCallbackDelay = answerToActiveMs + s.modeLagAfterActiveMs + openCostMs
            val retryBucket = expectedTimedBucket.getValue(s.modeLagAfterActiveMs)
            val retryCount = when (retryBucket) {
                0L -> 0
                300L -> 1
                900L -> 2
                1_800L -> 3
                else -> 4
            }
            val expectedTimedDelay = answerToActiveMs + retryBucket + (retryCount + 1) * openCostMs

            assertEquals("callback delay for lag=${s.modeLagAfterActiveMs}ms", expectedCallbackDelay, s.callbackAnswerToAudioMs)
            assertEquals("timed-only delay for lag=${s.modeLagAfterActiveMs}ms", expectedTimedDelay, s.timedOnlyAnswerToAudioMs)
            if (s.modeLagAfterActiveMs == 0L) {
                assertEquals(0L, s.callbackSavedMs)
            } else {
                assertTrue("callback must reduce delay for lag=${s.modeLagAfterActiveMs}ms", s.callbackSavedMs > 0L)
            }
        }
    }

    @Test fun outboundCallAudioAlsoWakesEarlyOnAudioModeCallback() {
        val ep = startEndpoint()
        mockStatic(SystemClock::class.java).use {
            mockStatic(Uri::class.java).use { uris ->
                mockConstruction(Bundle::class.java).use {
                    val outgoingCall = makeCall(Call.STATE_DIALING, Call.Details.DIRECTION_OUTGOING, "1233")
                    val uri = outgoingCall.details.handle
                    uris.`when`<Uri> { Uri.fromParts("tel", "1233", null) }.thenReturn(uri)

                    val leg = ep.dial("1233", Party(null)) as CellularLeg
                    scheduler.drainMainNow()
                    ep.onCallAdded(service, outgoingCall)

                    // Remote party answers -> STATE_ACTIVE at t=200 ms; MODE_IN_CALL arrives 45 ms later.
                    scheduler.at(200L) { setState(outgoingCall, Call.STATE_ACTIVE) }
                    scheduler.at(245L) { fakeAudio.setMode(AudioManager.MODE_IN_CALL, notify = true) }
                    scheduler.runUntil(1_000L)

                    assertEquals(listOf(200L, 245L), openAttempts)
                    assertEquals(LegState.CONNECTED, leg.state)
                    assertNotNull(leg.media)
                    assertEquals(0, fakeAudio.activeListeners)
                }
            }
        }
    }

    private companion object {
        const val SUBSCRIPTION_ID = 7
    }
}
