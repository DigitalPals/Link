package nl.digitalpals.link.gateway.pairing

import org.junit.Assert.*
import org.junit.Test

/** The owner's choice and Gateway's marks, kept in memory. */
internal class MemoryUsbStore(var on: Boolean = false) : UsbStore {
    var mine = false
    var until: Long? = null
    var failSave = false
    override fun enabled() = on
    override fun setEnabled(on: Boolean) {
        check(!failSave)
        this.on = on
    }
    override fun ours() = mine
    override fun setOurs(ours: Boolean) { mine = ours }
    override fun guardUntil() = until
    override fun setGuardUntil(until: Long?) { this.until = until }
}

/** Android's tethering service as the root service would show it: one USB port, a carrier, an upstream. */
private class FakeTethering : UsbRootAccess {
    var root = true
    var opens = 0
    val retries = mutableListOf<Boolean>()
    var open = false
    var tethered = false
    var upstream = Upstream.cellular
    var readable = true
    /** What Android answers the next starts, in order; then [startAnswer]. */
    val startAnswers = ArrayDeque<TetherAnswer>()
    var startAnswer = TetherAnswer.ok
    var stopAnswer = TetherAnswer.ok
    /** A start brings tethering up (USB comes back with its network). */
    var comesUp = true
    var starts = 0
    var stops = 0
    var reboots = 0
    var rebootWorks = true
    val calls = mutableListOf<String>()

    override fun open(retry: Boolean): Boolean {
        opens++
        retries += retry
        open = root
        return root
    }
    override fun read(): TetherReading? {
        check(open)
        calls += "read"
        if (!readable) return null
        return if (tethered) TetherReading(true, "ncm0", "192.168.42.129/24", upstream) else TetherReading(false, null, null, upstream)
    }
    override fun start(): TetherAnswer {
        check(open)
        calls += "start"
        starts++
        val answer = startAnswers.removeFirstOrNull() ?: startAnswer
        if (answer == TetherAnswer.ok && comesUp) tethered = true
        return answer
    }
    override fun stop(): TetherAnswer {
        check(open)
        calls += "stop"
        stops++
        tethered = false
        return stopAnswer
    }
    override fun reboot(): Boolean {
        check(open)
        reboots++
        return rebootWorks
    }
    override fun close() { open = false }
}

class UsbTetherTest {
    private var now = 2 * 60 * 60_000L
    private val log = mutableListOf<String>()
    private val store = MemoryUsbStore()
    private val guard = BackupGuard(store, { now }, { log += it })
    /** A repair's waits move the clock on. */
    private val tether = UsbTether(store, guard, { now }, { log += it }) { now += it }
    private val android = FakeTethering()

    private val box = UsbPort(connected = true, configured = true, ncm = true, adb = false)
    private val unplugged = UsbPort(connected = false, configured = false, ncm = false, adb = false)
    private val full = BatteryReading(plugged = true, status = ChargeStatus.charging, percent = 80, deciC = 300)

    private fun inputs(usb: UsbPort? = box, battery: BatteryReading? = full, consent: Boolean = true, busy: Boolean = false) =
        UsbTether.Inputs(rootConsent = consent, usb = usb, battery = battery, busy = busy)

    private fun check(usb: UsbPort? = box, battery: BatteryReading? = full, consent: Boolean = true, force: Boolean = false) =
        tether.check(inputs(usb, battery, consent), android, force)

    private fun advance(millis: Long) { now += millis }

    private fun turnOn() = tether.setEnabled(true)

    @Test fun offByDefaultTouchesNothing() {
        val report = check(force = true)
        assertFalse(report.enabled)
        assertEquals(UsbPhase.off, report.phase)
        assertEquals(0, android.opens)
        assertNull(guard.holdMillis(60_000))
        assertTrue(guard.allows(Disruption.reconnect))
        assertEquals(RebootOutcome.off, tether.reboot(inputs(), android))
        assertEquals(0, android.reboots)
    }

    @Test fun startsTetheringAndReportsTheRealUpstream() {
        turnOn()
        android.comesUp = false
        val first = check(force = true)
        assertEquals(UsbPhase.starting, first.phase)
        assertEquals(TetherAnswer.ok, first.answer)
        assertTrue(store.mine)
        // su is asked again once for the owner's own action, never by itself.
        assertEquals(listOf(true), android.retries)

        android.tethered = true
        android.upstream = Upstream.wifi
        advance(UsbTether.SETTLE_MILLIS)
        val on = check()
        assertEquals(UsbPhase.on, on.phase)
        assertTrue(on.tethered)
        assertEquals("ncm0", on.iface)
        assertEquals("192.168.42.129/24", on.address)
        assertEquals(Upstream.wifi, on.upstream)
        assertEquals(UsbTether.CHECK_MILLIS, on.nextCheckMillis)
        assertEquals(listOf(true, false), android.retries)

        // The upstream changes on Android's side: the next read says so; Gateway chose nothing.
        android.upstream = Upstream.cellular
        advance(UsbTether.CHECK_MILLIS)
        assertEquals(Upstream.cellular, check().upstream)
        assertTrue(log.contains("usb: upstream now cellular"))
        assertTrue(log.all { line -> line.all { it.code in 32..126 } })
    }

    @Test fun notDueMeansNoRootCall() {
        turnOn()
        check(force = true)
        android.tethered = true
        advance(UsbTether.SETTLE_MILLIS)
        check()
        val opens = android.opens
        advance(UsbTether.CHECK_MILLIS / 2)
        assertEquals(UsbPhase.on, check().phase)
        assertEquals(opens, android.opens)
    }

    @Test fun unplugWaitsWithoutRootAndReplugTriesAtOnce() {
        turnOn()
        check(force = true)
        advance(UsbTether.SETTLE_MILLIS)
        assertEquals(UsbPhase.on, check().phase)

        // Unplugged: Android drops the USB network itself. Nothing runs su, the root service is let go.
        android.tethered = false
        val calls = android.calls.size
        val away = check(usb = unplugged)
        assertEquals(UsbPhase.waitingForUsb, away.phase)
        assertEquals(false, away.host)
        assertNull(away.nextCheckMillis)
        assertFalse(android.open)
        advance(60 * 60_000L)
        check(usb = unplugged)
        assertEquals(calls, android.calls.size)
        assertTrue(log.contains("usb: unplugged"))

        // Debugging over USB is on the port: reported, so the owner knows tethering may end it.
        assertEquals(true, check(usb = unplugged.copy(adb = true)).adb)
        // A charger alone isn't a host either.
        assertEquals(UsbPhase.waitingForUsb, check(usb = UsbPort(false, false, false, false)).phase)

        // Plugged in again: a fresh start at once, without waiting for any earlier backoff.
        val replug = check(usb = box)
        assertEquals(UsbPhase.starting, replug.phase)
        assertEquals(listOf("read", "start", "read", "read", "start"), android.calls)
        assertTrue(log.contains("usb: a computer or box is connected"))
    }

    @Test fun thePortSwitchingToTetheringIsNotANewPlug() {
        turnOn()
        android.comesUp = false
        assertEquals(UsbPhase.starting, check(force = true).phase)
        // Android connects the port afresh with its network: a short unplug, then the host again.
        advance(1_000)
        check(usb = unplugged, force = true)
        advance(1_000)
        android.tethered = true
        val back = check(force = true)
        assertEquals(UsbPhase.on, back.phase)
        assertEquals(1, android.starts)
        assertEquals(0, android.stops)
        // Still coming up after the short unplug: it waits for the same start, it doesn't ask again.
        android.tethered = false
        assertEquals(UsbPhase.starting, check(force = true).phase)
        advance(1_000)
        check(usb = unplugged, force = true)
        assertEquals(UsbPhase.starting, check(force = true).phase)
        assertEquals(2, android.starts)
        assertEquals(0, android.stops)
    }

    @Test fun failedStartsWaitLongerUpToTheCap() {
        turnOn()
        android.startAnswer = TetherAnswer.failed
        val first = check(force = true)
        assertEquals(UsbPhase.waiting, first.phase)
        assertEquals(UsbTether.FIRST_RETRY_MILLIS, first.nextCheckMillis)
        // Before the wait ends nothing starts, even when asked to look.
        advance(1_000)
        check(force = true)
        assertEquals(1, android.starts)

        val waits = mutableListOf<Long>()
        repeat(10) {
            advance(UsbTether.MAX_RETRY_MILLIS)
            waits += checkNotNull(check().nextCheckMillis)
        }
        assertEquals(UsbTether.FIRST_RETRY_MILLIS * 2, waits.first())
        assertTrue(waits.zipWithNext().all { (a, b) -> b >= a })
        assertEquals(UsbTether.MAX_RETRY_MILLIS, waits.last())
        assertEquals(11, android.starts)
    }

    @Test fun aStartThatNeverComesUpCountsAsFailed() {
        turnOn()
        android.comesUp = false
        assertEquals(UsbPhase.starting, check(force = true).phase)
        advance(UsbTether.SETTLE_MILLIS)
        val after = check()
        assertEquals(UsbPhase.waiting, after.phase)
        assertEquals(1, after.failures)
        assertTrue(log.contains("usb: tethering didn't come up"))
    }

    @Test fun anEarlierRequestIsWithdrawnOnceAndAskedAgain() {
        turnOn()
        android.startAnswers += TetherAnswer.duplicate
        val report = check(force = true)
        assertEquals(UsbPhase.starting, report.phase)
        assertEquals(listOf("read", "start", "stop", "start"), android.calls)
    }

    @Test fun refusedForGoodLooksAgainOnlyAfterHours() {
        turnOn()
        android.startAnswer = TetherAnswer.provisioning
        val refused = check(force = true)
        assertEquals(UsbPhase.unsupported, refused.phase)
        assertEquals(UsbTether.UNSUPPORTED_MILLIS, refused.nextCheckMillis)
        advance(UsbTether.UNSUPPORTED_MILLIS - 1)
        check(force = true)
        assertEquals(1, android.starts)
        advance(1)
        check()
        assertEquals(2, android.starts)
    }

    @Test fun tetheringThatStopsIsRestored() {
        turnOn()
        check(force = true)
        advance(UsbTether.SETTLE_MILLIS)
        assertEquals(UsbPhase.on, check().phase)
        // Something else turned USB tethering off (or the port restarted).
        android.tethered = false
        advance(UsbTether.CHECK_MILLIS)
        assertEquals(UsbPhase.starting, check().phase)
        assertEquals(2, android.starts)
        assertTrue(log.contains("usb: tethering stopped; asking Android again"))
    }

    @Test fun lowBatteryOnItsOwnWaitsAndCharging() {
        turnOn()
        val low = BatteryReading(plugged = false, status = ChargeStatus.discharging, percent = 10, deciC = 300)
        assertEquals(UsbPhase.lowBattery, check(battery = low, force = true).phase)
        assertEquals(0, android.starts)
        // On power (a box powering the Pixel over USB) it starts.
        advance(UsbTether.CHECK_MILLIS)
        assertEquals(UsbPhase.starting, check(battery = low.copy(plugged = true)).phase)
        // A missing reading doesn't hold it back.
        val other = UsbTether(MemoryUsbStore(on = true), guard, { now }, {})
        assertEquals(UsbPhase.starting, other.check(inputs(battery = null), FakeTethering(), force = true).phase)
    }

    @Test fun withoutUseRootOrWithSuRefusedNothingStarts() {
        turnOn()
        val noConsent = check(consent = false, force = true)
        assertEquals(UsbPhase.needsRoot, noConsent.phase)
        assertEquals(0, android.opens)

        android.root = false
        val refused = check(force = true)
        assertEquals(UsbPhase.needsRoot, refused.phase)
        // Tried again later, never at once; and only the owner's action asks su again.
        assertEquals(UsbTether.FIRST_RETRY_MILLIS, refused.nextCheckMillis)
        advance(UsbTether.FIRST_RETRY_MILLIS)
        check()
        assertEquals(listOf(true, false), android.retries)
        tether.rootAllowed()
        android.root = true
        check(force = true)
        assertEquals(listOf(true, false, true), android.retries)
        assertEquals(1, android.starts)
        // No root service in this build: nothing to open.
        assertEquals(UsbPhase.needsRoot, UsbTether(MemoryUsbStore(on = true), guard, { now }, {}).check(inputs(), null, true).phase)
    }

    @Test fun unreadableStateWaitsAndTriesLater() {
        turnOn()
        android.readable = false
        val report = check(force = true)
        assertEquals(UsbPhase.waiting, report.phase)
        assertEquals(0, android.starts)
        assertNotNull(report.nextCheckMillis)
    }

    @Test fun turningOffWithdrawsOnlyGatewaysOwnTethering() {
        // Tethering the owner started by hand is left alone, also after Gateway watched over it.
        android.tethered = true
        check(force = true)
        turnOn()
        assertEquals(UsbPhase.on, check(force = true).phase)
        assertFalse(store.mine)
        tether.setEnabled(false)
        check(force = true)
        assertEquals(0, android.stops)
        assertTrue(android.tethered)

        android.tethered = false
        turnOn()
        check(force = true)
        assertTrue(store.mine)
        tether.setEnabled(false)
        val off = check(force = true)
        assertEquals(UsbPhase.off, off.phase)
        assertEquals(1, android.stops)
        assertFalse(store.mine)
        assertFalse(android.open)
        check(force = true)
        assertEquals(1, android.stops)

        // Without Use root nothing is withdrawn (no su), and it stays Gateway's to withdraw later.
        turnOn()
        check(force = true)
        tether.setEnabled(false)
        check(consent = false, force = true)
        assertEquals(1, android.stops)
        assertTrue(store.mine)
    }

    @Test fun aSaveThatFailsChangesNothing() {
        store.failSave = true
        assertThrows(IllegalStateException::class.java) { tether.setEnabled(true) }
        assertEquals(UsbPhase.off, check(force = true).phase)
    }

    @Test fun maintenanceAndTheBackupGuardExcludeEachOther() {
        turnOn()
        assertTrue(guard.runMaintenance {
            assertNull(guard.holdMillis(60_000))
            assertFalse(guard.hold(180).held)
            assertNull(guard.runMaintenance { true })
            true
        } == true)
        assertThrows(IllegalStateException::class.java) {
            guard.runMaintenance<Unit> { error("helper failed") }
        }
        assertNotNull(guard.holdMillis(60_000))
        assertNull(guard.runMaintenance { true })
        guard.release()
        assertTrue(guard.runMaintenance { true } == true)
    }

    @Test fun thePhoneAndBoxUseTheSameGuard() {
        turnOn()
        assertTrue(guard.hold(180).held)
        assertFalse(guard.allows(Disruption.reconnect))
        assertEquals(180_000L, guard.remainingMs())
        advance(179_999)
        assertEquals(1, guard.state().remainingS)
        assertFalse(guard.hold(0).held)
        assertTrue(guard.allows(Disruption.update))
    }

    @Test fun backupGuardIsBoundedAndEnds() {
        assertNull(guard.holdMillis(60_000))
        turnOn()
        assertEquals(GuardView(BackupGuard.MIN_MILLIS), guard.holdMillis(1))
        assertEquals(GuardView(BackupGuard.MAX_MILLIS), guard.holdMillis(Long.MAX_VALUE))
        for (op in Disruption.entries) assertFalse(guard.allows(op))
        assertEquals(GuardView(BackupGuard.MAX_MILLIS), check(force = true).guard)
        advance(BackupGuard.MAX_MILLIS)
        assertNull(guard.view())
        assertTrue(guard.allows(Disruption.update))
        assertNull(store.until)
        assertTrue(log.contains("usb: backup guard ended"))

        // Released at once; and turning USB tethering off ends it too.
        guard.holdMillis(60_000)
        guard.release()
        assertTrue(guard.allows(Disruption.reboot))
        guard.holdMillis(60_000)
        tether.setEnabled(false)
        assertTrue(guard.allows(Disruption.reconnect))
    }

    @Test fun aSavedGuardOutlivesTheProcessButNotARestart() {
        turnOn()
        guard.holdMillis(60_000)
        // A new process reads it back.
        val again = BackupGuard(store, { now + 10_000 }, {})
        assertEquals(GuardView(50_000), again.view())
        // After a restart of the Pixel the elapsed clock starts near zero: the saved end lies too far ahead.
        val restarted = BackupGuard(store, { 5_000L }, {})
        assertNull(restarted.view())
        assertNull(store.until)
    }

    @Test fun restartOnlyWhenIdleUnguardedAndSafe() {
        val low = BatteryReading(plugged = false, status = ChargeStatus.discharging, percent = 20, deciC = 300)
        turnOn()
        assertEquals(RebootOutcome.busy, tether.reboot(inputs(busy = true), android))
        guard.holdMillis(60_000)
        assertEquals(RebootOutcome.guarded, tether.reboot(inputs(), android))
        guard.release()
        assertEquals(RebootOutcome.lowBattery, tether.reboot(inputs(battery = low), android))
        assertEquals(RebootOutcome.lowBattery, tether.reboot(inputs(battery = null), android))
        assertEquals(RebootOutcome.noRoot, tether.reboot(inputs(consent = false), android))
        assertEquals(RebootOutcome.noRoot, tether.reboot(inputs(), null))
        assertEquals(0, android.reboots)

        android.rebootWorks = false
        assertEquals(RebootOutcome.failed, tether.reboot(inputs(), android))
        android.rebootWorks = true
        assertEquals(RebootOutcome.asked, tether.reboot(inputs(), android))
        assertEquals(2, android.reboots)
        assertTrue(log.contains("usb: restart asked"))

        // Never a restart loop: a Pixel up for less than half an hour stays up.
        now = UsbTether.MIN_UPTIME_MILLIS - 1
        assertEquals(RebootOutcome.tooSoon, tether.reboot(inputs(), android))
        assertEquals(2, android.reboots)
    }

    @Test fun aCallStartingWhileRootOpensPreventsDisruption() {
        turnOn()
        assertEquals(RebootOutcome.busy, tether.reboot(inputs(), android) { false })
        assertEquals(RepairOutcome.busy, tether.repairNow(inputs(), android) { false })
        assertEquals(0, android.reboots + android.starts + android.stops)
    }

    @Test fun repairOnlyWhenOnIdleUnguardedConnectedAndWithRoot() {
        assertEquals(RepairOutcome.off, tether.repairNow(inputs(), android))
        turnOn()
        assertEquals(RepairOutcome.busy, tether.repairNow(inputs(busy = true), android))
        guard.holdMillis(60_000)
        assertEquals(RepairOutcome.guarded, tether.repairNow(inputs(), android))
        guard.release()
        assertEquals(RepairOutcome.noHost, tether.repairNow(inputs(usb = unplugged), android))
        assertEquals(RepairOutcome.noHost, tether.repairNow(inputs(usb = null), android))
        assertEquals(RepairOutcome.noRoot, tether.repairNow(inputs(consent = false), android))
        assertEquals(RepairOutcome.noRoot, tether.repairNow(inputs(), null))
        android.root = false
        assertEquals(RepairOutcome.noRoot, tether.repairNow(inputs(), android))
        assertEquals(0, android.starts + android.stops)
        assertTrue(log.contains("usb: repair guarded"))
    }

    @Test fun repairTurnsTetheringOffAndOnAndWaitsForIt() {
        turnOn()
        check(force = true)
        assertTrue(android.tethered)
        android.calls.clear()
        assertEquals(RepairOutcome.done, tether.repairNow(inputs(), android))
        assertEquals(listOf("stop", "read", "start", "read"), android.calls)
        assertTrue(android.tethered)
        assertTrue(store.mine)
        assertTrue(log.contains("usb: repair done"))
        // An earlier request still in place: withdrawn once and asked again.
        android.startAnswers += TetherAnswer.duplicate
        android.calls.clear()
        assertEquals(RepairOutcome.done, tether.repairNow(inputs(), android))
        assertEquals(listOf("stop", "read", "start", "stop", "start", "read"), android.calls)
    }

    @Test fun aRepairThatNeverComesBackFails() {
        turnOn()
        android.comesUp = false
        val start = now
        assertEquals(RepairOutcome.failed, tether.repairNow(inputs(), android))
        assertEquals(UsbTether.SETTLE_MILLIS, now - start)
        // Android refuses the start: failed at once.
        android.comesUp = true
        android.startAnswer = TetherAnswer.refused
        val refused = now
        assertEquals(RepairOutcome.failed, tether.repairNow(inputs(), android))
        assertEquals(refused, now)
        // Tethering that never reads off is started again all the same, after a bounded wait.
        android.startAnswer = TetherAnswer.ok
        android.readable = false
        val unreadable = now
        assertEquals(RepairOutcome.failed, tether.repairNow(inputs(), android))
        assertEquals(UsbTether.STOP_WAIT_MILLIS + UsbTether.SETTLE_MILLIS, now - unreadable)
        assertTrue(log.contains("usb: repair failed"))
    }

    @Test fun androidsCodesAreGrouped() {
        assertEquals(TetherAnswer.ok, TetherAnswer.of(0))
        assertEquals(TetherAnswer.duplicate, TetherAnswer.of(18))
        assertEquals(TetherAnswer.notFound, TetherAnswer.of(17))
        assertEquals(TetherAnswer.unsupported, TetherAnswer.of(3))
        assertEquals(TetherAnswer.unsupported, TetherAnswer.of(-2))
        assertEquals(TetherAnswer.refused, TetherAnswer.of(14))
        assertEquals(TetherAnswer.provisioning, TetherAnswer.of(11))
        assertEquals(TetherAnswer.noAnswer, TetherAnswer.of(-1))
        assertEquals(TetherAnswer.failed, TetherAnswer.of(5))
    }
}
