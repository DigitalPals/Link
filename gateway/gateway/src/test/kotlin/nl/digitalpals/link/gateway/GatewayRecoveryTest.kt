package nl.digitalpals.link.gateway

import io.github.sparkcyf.voicesipagent.gateway.FakeEndpoint
import io.github.sparkcyf.voicesipagent.gateway.FakeLeg
import io.github.sparkcyf.voicesipagent.voice.*
import java.io.IOException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.contract.*
import org.junit.Assert.*
import org.junit.Test

/** Only encrypted records cross a simulated process boundary. No radio, microphone or real sockets. */
class GatewayRecoveryTest {
    private class Disk : PrivateStorage {
        var key: SecretKey? = null
        var data: ByteArray? = null
        var reads = 0
        override fun read(): ByteArray? { reads++; return data }
        override fun key(create: Boolean): SecretKey? {
            if (create && key == null) key = KeyGenerator.getInstance("AES").generateKey()
            return key
        }
        override fun replace(bytes: ByteArray) { data = bytes }
        override fun erase() { key = null; data = null }
    }

    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/$name.json")).readText().trim().encodeToByteArray()
    private val claim = checkNotNull(decode<Claim>(fixture("claim")))
    private val pin = checkNotNull(decode<Invitation>(fixture("invitation"))).pin
    private val pair = Pairing("192.168.10.2", 8443, pin, claim, 7, false, false)
    private val disk = Disk().also { PairingStore(it).write(pair, first = true) }
    /** This Pixel's choices: they live apart from the pairing and outlive it. */
    private val settings = MemorySettings()
    private fun store() = PairingStore(disk, settings)
    private val texts = Disk()
    private val both = Routes(true, true)
    private val smsOnly = Routes(false, true)
    private val ready = Readiness(Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready)
    private var signals = ready
    private var now = 0L
    private var unlocked = true
    private var wifi = true
    private var link = true
    private var contact = true
    private var offer = false
    private var reject: String? = null
    private var during: (String) -> Unit = {}
    private val requests = mutableListOf<String>()
    private val results = mutableListOf<SmsSend>()
    private lateinit var report: Report
    private var batteryAvailable = true
    private val evidence = object : Evidence {
        override fun observation(continued: Boolean): Observation {
            check(batteryAvailable)
            return Observation(Charge.full, 100, 301, true, true, continued)
        }
        override fun unlocked() = unlocked
        override fun localNetwork() = wifi
        override fun sample(subscription: Int): Readiness {
            check(subscription == pair.subscription)
            return signals
        }
    }

    private val peer = Transport { saved, path, _, body ->
        check(saved.claim.binding == pair.claim.binding)
        requests += path
        if (!link) throw IOException()
        during(path)
        if (path == reject) return@Transport Reply(401)
        when (path) {
            POLL_PATH -> Reply(200, encode(Challenge(checkNotNull(decode<Challenge>(fixture("challenge"))).nonce, both)))
            REPORT_PATH -> {
                report = checkNotNull(decode<Report>(body))
                Reply(200, encode(Routes(contact, true)))
            }
            SMS_NEXT_PATH -> if (offer) Reply(200, fixture("sms-command")) else Reply(202)
            SMS_RESULT_PATH -> {
                results += checkNotNull(decode<SmsResult>(body)).send
                Reply(202)
            }
            SMS_INCOMING_PATH -> Reply(202)
            else -> error("unexpected request")
        }
    }

    private var submissions = 0
    private var beforeSubmit: () -> Unit = {}
    private var afterSubmit: () -> Unit = {}
    private val radio = object : NativeSms {
        override fun divide(subscription: Int, text: String) = listOf(text)
        override fun submit(subscription: Int, recipient: String, parts: List<String>,
            callbacks: List<PartCallbacks>, authorized: () -> Boolean) {
            beforeSubmit()
            if (!authorized()) return
            submissions++
            afterSubmit()
        }
    }

    private var wakeups = 0
    private fun start() = PixelGateway(store(), evidence, { now }, { 0L }, peer) { wakeups++ }
    private var pixel = start()
    private fun restart() {
        pixel = start()
        assertEquals(Routes.OFF, pixel.routes())
        assertEquals(SmsOutcome.skipped, exchange())
    }
    private fun exchange() = pixel.exchangeSms(SmsJournal(texts), radio)

    @Test fun onlyContinuousBackgroundPollsSupplyUnattendedEvidence() {
        assertEquals(State.empty, pixel.poll(automaticOnly = true).state)
        store().recovery(RecoverySetting.automatic, true)
        fun background() = pixel.poll(automaticOnly = true).also { assertEquals(both, it.eligible) }
        background()
        assertFalse(checkNotNull(report.observation).continued)
        background()
        assertTrue(checkNotNull(report.observation).continued)
        pixel.disconnect()
        background()
        assertFalse(checkNotNull(report.observation).continued)
        now += REPORT_MILLIS
        background()
        assertFalse(checkNotNull(report.observation).continued)
        pixel.poll()
        assertNull(report.observation)
        // A foreground poll breaks unattended background continuity on the next background poll.
        background()
        assertFalse(checkNotNull(report.observation).continued)
        background()
        assertTrue(checkNotNull(report.observation).continued)
        batteryAvailable = false
        background()
        assertNull(report.observation)
        // Missing battery evidence also breaks continuity once readings return.
        batteryAvailable = true
        background()
        assertFalse(checkNotNull(report.observation).continued)
    }

    @Test fun wifiLossBuffersOneReceiptAndNeedsANewExchange() {
        assertEquals(both, pixel.poll().eligible)
        exchange()
        wifi = false
        pixel.disconnect()
        requests.clear()
        assertEquals(State.retry, pixel.poll().state)
        assertEquals(SmsOutcome.skipped, exchange())
        val parts = listOf(ReceivedPart(byteArrayOf(1), 1, "Link", "sample"))
        repeat(2) { SmsJournal(texts).receive(pair, 7, "3gpp", parts, 1) }
        assertTrue(requests.isEmpty())
        wifi = true
        assertEquals(Routes.OFF, pixel.routes())
        assertEquals(both, pixel.poll().eligible)
        repeat(2) { exchange() }
        assertEquals(1, requests.count { it == SMS_INCOMING_PATH })
        assertEquals(0, submissions)
    }

    @Test fun cellularLossClosesBothUntilServiceAndRegistrationReturn() {
        assertEquals(both, pixel.poll().eligible)
        signals = ready.copy(network = Signal.unavailable)
        assertEquals(Routes.OFF, pixel.routes())
        assertEquals(Routes.OFF, pixel.poll().eligible)
        assertEquals(SmsOutcome.skipped, exchange())
        signals = ready.copy(incomingSip = Signal.unknown)
        assertEquals(smsOnly, pixel.poll().eligible)
        signals = ready
        assertEquals(smsOnly, pixel.routes())
        assertEquals(both, pixel.poll().eligible)
        assertEquals(0, submissions)
    }

    @Test fun interruptedLinkReportIsNeverReplayedAndBackoffResets() {
        during = { if (it == REPORT_PATH) { link = false; pixel.disconnect() } }
        assertEquals(State.retry, pixel.poll().state)
        assertEquals(1_000L, pixel.nextDelayMillis)
        for (seconds in listOf(2, 4, 8, 16, 32, 60, 60)) {
            now += pixel.nextDelayMillis
            assertEquals(State.retry, pixel.poll().state)
            assertEquals(seconds * 1000L, pixel.nextDelayMillis)
            assertEquals(Routes.OFF, pixel.routes())
        }
        assertEquals(1, requests.count { it == REPORT_PATH })
        during = {}
        link = true
        assertEquals(both, pixel.poll().eligible)
        assertEquals(listOf(POLL_PATH, REPORT_PATH), requests.takeLast(2))
        assertEquals(10_000L, pixel.nextDelayMillis)
        link = false
        assertEquals(State.retry, pixel.poll().state)
        assertEquals(1_000L, pixel.nextDelayMillis)
    }

    @Test fun silentAsteriskRestartRecyclesOnlyStalledVoice() {
        val retry = VoiceRecovery { now }
        contact = false
        repeat(4) {
            val result = pixel.poll()
            assertEquals(smsOnly, result.eligible)
            assertEquals(SmsOutcome.exchanged, exchange())
            assertEquals(it == 3, retry.stalled(result.eligible.calls, busy = false))
            now += 10_000
        }
        for (delay in listOf(10, 20, 40, 60, 60)) {
            retry.failed()
            repeat(delay / 10) {
                now += 9_999
                assertFalse(retry.mayStart())
                now++
                assertEquals(smsOnly, pixel.poll().eligible)
                assertEquals(SmsOutcome.exchanged, exchange())
            }
            assertTrue(retry.mayStart())
        }
        contact = true
        assertEquals(smsOnly, pixel.routes())
        assertEquals(both, pixel.poll().eligible)
        assertFalse(retry.stalled(true, false))
        retry.failed()
        now += 10_000
        assertTrue(retry.mayStart())
        repeat(5) { now += 60_000; assertFalse(retry.stalled(false, busy = true)) }
    }

    @Test fun lateOfferAndInterruptedCallCannotDialAgain() {
        val cell = FakeEndpoint("cellular")
        val sip = FakeEndpoint("sip")
        val policy = DigitalPolicy({ pixel.routes().calls }, { now })
        val bridge = digitalBridge(cell, sip, policy)
        bridge.start()
        val stale = checkNotNull(sip.handler)
        assertEquals(both, pixel.poll().eligible)
        sip.incoming("link", "1233")
        bridge.drain()
        assertEquals(1, cell.dialed.size)
        pixel.disconnect()
        bridge.stop()
        bridge.drain()
        assertEquals(LegState.ENDED, cell.dialed.single().state)
        restart()
        val successor = digitalBridge(cell, sip, policy)
        successor.start()
        try {
            sip.incoming("link", "1233")
            successor.drain()
            assertEquals(both, pixel.poll().eligible)
            val late = FakeLeg("sip", LegDirection.INBOUND, Party(null), "1233")
            stale.onIncomingCall(late)
            successor.drain()
            assertEquals(LegState.ENDED, late.state)
            assertEquals(1, cell.dialed.size)
            assertTrue(sip.dialed.isEmpty())
        } finally { successor.stop(); successor.drain() }
    }

    private fun interruptedSend(expected: Int) {
        offer = true
        assertEquals(both, pixel.poll().eligible)
        assertThrows(SmsUnavailable::class.java) { exchange() }
        beforeSubmit = {}
        afterSubmit = {}
        repeat(2) {
            restart()
            assertEquals(both, pixel.poll().eligible)
            exchange()
        }
        assertEquals(expected, submissions)
        assertEquals(listOf(SmsSend.uncertain, SmsSend.uncertain), results)
    }

    @Test fun crashAfterReservationCannotSubmitOnRestart() {
        beforeSubmit = { throw IOException() }
        interruptedSend(0)
    }

    @Test fun crashAfterRadioSubmissionCannotRepeatIt() {
        afterSubmit = { throw IOException() }
        interruptedSend(1)
    }

    @Test fun wifiLostDuringAndroidPreparationCancelsTheSubmission() {
        beforeSubmit = { wifi = false; pixel.disconnect() }
        offer = true
        pixel.poll()
        assertThrows(SmsUnavailable::class.java) { exchange() }
        wifi = true
        beforeSubmit = {}
        restart()
        pixel.poll()
        exchange()
        assertEquals(0, submissions)
        assertEquals(listOf(SmsSend.uncertain), results)
    }

    @Test fun beforeTheFirstUnlockCallsComeBackAndTextsWaitForTheJournal() {
        store().recovery(RecoverySetting.automatic, true)
        repeat(2) {
            // A restart: the pairing reads from boot, the text journal doesn't until the first unlock.
            unlocked = false
            signals = ready.copy(sms = Signal.needs_unlock)
            restart()
            assertEquals(Routes(true, false), pixel.poll(automaticOnly = true).eligible)
            assertEquals(Saved.paired, pixel.local().saved)
            assertEquals(Signal.needs_unlock, report.sms)
            assertEquals(Signal.ready, report.audio)
            assertEquals(SmsOutcome.skipped, exchange())
            assertEquals(0, texts.reads)
            assertEquals(listOf(POLL_PATH, REPORT_PATH), requests)
            // The first unlock: texts too. Locking the screen again changes nothing.
            unlocked = true
            signals = ready
            assertEquals(both, pixel.poll(automaticOnly = true).eligible)
            assertEquals(SmsOutcome.exchanged, exchange())
            assertEquals(both, pixel.poll(automaticOnly = true).eligible)
            requests.clear()
            texts.reads = 0
        }
    }

    @Test fun losingCallControlWithdrawsCallsWithoutChangingAudioOrTexts() {
        assertEquals(both, pixel.poll().eligible)
        signals = ready.withVoice(VoiceCheck(Signal.ready, supported = true, control = false, registered = true))
        assertEquals(smsOnly, pixel.routes())
        val result = pixel.poll()
        assertEquals(false, result.evidence.callControl)
        assertEquals(Signal.ready, report.audio)
        assertEquals(Signal.unavailable, report.incomingSip)
        assertEquals(smsOnly, result.eligible)
        assertEquals(SmsOutcome.exchanged, exchange())

        for ((check, audio) in listOf(
            VoiceCheck(Signal.needs_permission) to Signal.needs_permission,
            VoiceCheck(Signal.ready, supported = false, control = true, registered = true) to Signal.unavailable,
        )) {
            signals = ready.withVoice(check)
            assertEquals(smsOnly, pixel.poll().eligible)
            assertEquals(audio, report.audio)
        }
        signals = ready.withVoice(VoiceCheck(Signal.ready, supported = true, control = true, registered = true))
        assertEquals(both, pixel.poll().eligible)
    }

    @Test fun permissionLossAndMissingSimCannotBeOverruledByOldReadiness() {
        pixel.poll()
        signals = ready.copy(sms = Signal.needs_permission)
        assertEquals(Routes(true, false), pixel.routes())
        signals = Readiness(Selection.missing)
        assertEquals(Routes.OFF, pixel.poll().eligible)
        signals = ready.copy(audio = Signal.needs_permission)
        assertEquals(smsOnly, pixel.poll().eligible)
        signals = ready
        assertEquals(both, pixel.poll().eligible)
    }

    private fun rejectionBeforeOutage(path: String) {
        store().recovery(RecoverySetting.automatic, true)
        assertEquals(both, pixel.poll(automaticOnly = true).eligible)
        if (path == SMS_INCOMING_PATH) {
            assertEquals(SmsOutcome.exchanged, exchange())
            SmsJournal(texts).receive(pair, 7, "3gpp", listOf(ReceivedPart(byteArrayOf(1), 1, "Link", "sample")), 1)
        }
        offer = path == SMS_RESULT_PATH
        reject = path
        during = { if (it == path) link = false }
        if (path == VOICE_PATH) assertNull(pixel.refreshVoice())
        else assertThrows(SmsUnavailable::class.java) { exchange() }
        assertFalse(link)
        assertEquals(1, wakeups)
        assertEquals(Routes.OFF, pixel.routes())
        assertEquals(Saved.none, pixel.local().saved)
        assertNull(disk.key)
        assertNull(disk.data)
        requests.clear()
        assertNull(pixel.refreshVoice())
        assertEquals(SmsOutcome.skipped, exchange())
        assertEquals(State.rejected, pixel.poll(automaticOnly = true).state)
        assertEquals(State.empty, pixel.poll(automaticOnly = true).state)
        restart()
        assertEquals(State.empty, pixel.poll(automaticOnly = true).state)
        assertTrue(requests.isEmpty())
        assertEquals(if (offer) 1 else 0, submissions)
    }

    @Test fun voiceRejectionBeforeOutage() = rejectionBeforeOutage(VOICE_PATH)
    @Test fun smsCommandRejectionBeforeOutage() = rejectionBeforeOutage(SMS_NEXT_PATH)
    @Test fun smsReceiptRejectionBeforeOutage() = rejectionBeforeOutage(SMS_INCOMING_PATH)
    @Test fun smsResultRejectionBeforeOutage() = rejectionBeforeOutage(SMS_RESULT_PATH)

    @Test fun rejectionOfSamePairingStillAppliesAfterANewerReportAndLock() {
        assertEquals(both, pixel.poll().eligible)
        reject = SMS_NEXT_PATH
        during = { path ->
            if (path == SMS_NEXT_PATH) {
                assertEquals(both, pixel.poll().eligible)
                pixel.disconnect()
                unlocked = false
                link = false
            }
        }
        assertThrows(SmsUnavailable::class.java) { exchange() }
        assertEquals(1, wakeups)
        assertNull(disk.key)
        // Nothing waits for an unlock: the next check, also in the background, shows the rejection.
        assertEquals(State.rejected, pixel.poll(automaticOnly = true).state)
        unlocked = true
        assertEquals(Saved.none, pixel.local().saved)
        assertEquals(State.empty, pixel.poll().state)
        assertEquals(0, submissions)
    }

    @Test fun aTemporaryVoiceOrSmsFailureKeepsTheOtherRouteAndPairing() {
        val temporary = Transport { saved, path, token, body ->
            when (path) {
                VOICE_PATH -> Reply(409)
                SMS_NEXT_PATH -> Reply(503)
                else -> peer.post(saved, path, token, body)
            }
        }
        pixel = PixelGateway(store(), evidence, { now }, { 0L }, temporary) { wakeups++ }
        assertEquals(both, pixel.poll().eligible)
        assertNull(pixel.refreshVoice())
        assertEquals(smsOnly, pixel.routes())
        assertEquals(both, pixel.poll().eligible)
        assertThrows(SmsUnavailable::class.java) { exchange() }
        assertEquals(Routes(true, false), pixel.routes())
        assertEquals(Saved.paired, pixel.local().saved)
        assertEquals(0, wakeups)
    }

    @Test fun backgroundRejectionEndsThePairingButKeepsThisPixelsChoices() {
        for (path in listOf(POLL_PATH, REPORT_PATH)) {
            val store = store()
            if (store.read() == null) store.write(pair, first = true)
            store.recovery(RecoverySetting.automatic, true)
            reject = null
            assertEquals(both, pixel.poll(automaticOnly = true).eligible)
            reject = path
            assertEquals(State.rejected, pixel.poll(automaticOnly = true).state)
            assertEquals(Saved.none, pixel.local().saved)
            assertEquals(RecoveryOptions(automatic = true), pixel.local().recovery)
            assertEquals(Routes.OFF, pixel.routes())
            requests.clear()
            restart()
            assertEquals(State.empty, pixel.poll(automaticOnly = true).state)
            assertTrue(requests.isEmpty())
            assertEquals(0, submissions)
        }
    }

    @Test fun savingOneChoiceCannotRestoreTheOtherAfterRestart() {
        val store = store()
        for (first in RecoverySetting.entries) for (second in RecoverySetting.entries - first) {
            store.recovery(first, true)
            store.recovery(second, true)
            assertEquals(RecoveryOptions().with(first, true).with(second, true), pixel.local().recovery)
            store.recovery(first, false)
            assertEquals(RecoveryOptions().with(second, true), pixel.local().recovery)
            store.recovery(second, false)
            restart()
            assertEquals(RecoveryOptions(), pixel.local().recovery)
            assertEquals(Routes.OFF, pixel.poll(automaticOnly = true).eligible)
            assertTrue(requests.isEmpty())
        }
    }

    @Test fun startingByItselfNeedsThisPixelsConsentWhichOutlivesAPairing() {
        assertEquals(RecoveryOptions(), pixel.local().recovery)
        assertEquals(Routes.OFF, pixel.poll(automaticOnly = true).eligible)
        assertTrue(requests.isEmpty())
        store().recovery(RecoverySetting.automatic, true)
        store().recovery(RecoverySetting.rootAudio, true)
        restart()
        assertTrue(pixel.local().recovery.rootAudio)
        assertEquals(both, pixel.poll(automaticOnly = true).eligible)
        // Forgetting a pairing keeps the choices; the new pairing starts by itself too.
        pixel.forget()
        assertEquals(RecoveryOptions(automatic = true, rootAudio = true), pixel.local().recovery)
        store().write(pair, first = true)
        restart()
        assertEquals(RecoveryOptions(automatic = true, rootAudio = true), pixel.local().recovery)
        assertEquals(both, pixel.poll(automaticOnly = true).eligible)
        // Turning Start by itself off stops background checks at once.
        store().recovery(RecoverySetting.automatic, false)
        requests.clear()
        assertEquals(Routes.OFF, pixel.poll(automaticOnly = true).eligible)
        assertTrue(requests.isEmpty())
    }

    @Test fun lateShizukuStartDoesNotTriggerPrematureHelperBindTimeout() {
        val retry = VoiceRecovery { now }
        // Idle for over a minute after boot before Shizuku is started.
        repeat(7) {
            assertFalse(retry.bindingStalled(waiting = false))
            now += 10_000
        }
        // Shizuku starts and begins binding: gets the full 30-second bind window.
        assertFalse(retry.bindingStalled(waiting = true))
        now += 29_999
        assertFalse(retry.bindingStalled(waiting = true))
        // Binding completes cleanly: timer resets.
        assertFalse(retry.bindingStalled(waiting = false))
        now += 60_000
        // Later, a genuinely stuck bind trips at 30 seconds and uses bounded backoff.
        assertFalse(retry.bindingStalled(waiting = true))
        now += 29_999
        assertFalse(retry.bindingStalled(waiting = true))
        now += 1
        assertTrue(retry.bindingStalled(waiting = true))
        retry.failed()
        assertFalse(retry.mayStart())
        now += 10_000
        assertTrue(retry.mayStart())
    }

    @Test fun wifiRestorationAfterLongOutageRestartsBoundedBackoff() {
        assertEquals(both, pixel.poll().eligible)
        wifi = false
        pixel.disconnect()
        // Long Wi-Fi outage reaches the 60-second backoff cap without contacting Link.
        repeat(8) {
            assertEquals(State.retry, pixel.poll().state)
            now += pixel.nextDelayMillis
        }
        assertEquals(60_000L, pixel.nextDelayMillis)
        // Home Wi-Fi returns while Link is still booting: backoff restarts at 1 second.
        wifi = true
        link = false
        pixel.resetBackoff()
        for (seconds in listOf(1, 2, 4, 8, 16, 32, 60, 60)) {
            assertEquals(State.retry, pixel.poll().state)
            assertEquals(seconds * 1000L, pixel.nextDelayMillis)
            assertEquals(Routes.OFF, pixel.routes())
            now += pixel.nextDelayMillis
        }
        // Link comes up and recovers with a fresh poll/report and no duplicate sends.
        link = true
        assertEquals(both, pixel.poll().eligible)
        assertEquals(10_000L, pixel.nextDelayMillis)
        assertEquals(SmsOutcome.exchanged, exchange())
        assertEquals(0, submissions)
    }

    @Test(timeout = 10_000) fun resetBackoffDoesNotBlockOnAStalledPollAndAppliesToTheNextPoll() {
        link = false
        repeat(8) {
            assertEquals(State.retry, pixel.poll().state)
            now += pixel.nextDelayMillis
        }
        assertEquals(60_000L, pixel.nextDelayMillis)

        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        link = true
        during = { path ->
            if (path == POLL_PATH) {
                entered.countDown()
                assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                throw IOException()
            }
        }
        var stalledStatus: Status? = null
        val worker = Thread { stalledStatus = pixel.poll() }.apply { start() }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // Must return immediately on the caller thread while the worker still holds the poll monitor.
            pixel.disconnect()
            pixel.resetBackoff()
            assertEquals(1L, release.count)
        } finally {
            release.countDown()
            worker.join(5_000)
        }
        assertFalse(worker.isAlive)
        assertEquals(State.retry, stalledStatus?.state)

        // The stalled pre-recovery poll must not consume the reset; the next fresh poll starts at 1 second.
        during = {}
        link = false
        assertEquals(State.retry, pixel.poll().state)
        assertEquals(1_000L, pixel.nextDelayMillis)
        now += pixel.nextDelayMillis
        assertEquals(State.retry, pixel.poll().state)
        assertEquals(2_000L, pixel.nextDelayMillis)

        link = true
        assertEquals(both, pixel.poll().eligible)
        assertEquals(10_000L, pixel.nextDelayMillis)
        assertEquals(0, submissions)
    }
}
