package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.PairingStore
import nl.digitalpals.link.gateway.PixelGateway
import nl.digitalpals.link.gateway.PrivateStorage
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.RecoverySetting
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.UpdatePhase
import nl.digitalpals.link.gateway.UpdateState
import nl.digitalpals.link.gateway.VoiceCheck
import nl.digitalpals.link.gateway.VoiceSession
import nl.digitalpals.link.gateway.contract.Care
import nl.digitalpals.link.gateway.contract.CommandOutcome
import nl.digitalpals.link.gateway.contract.DEFAULT_CHARGE_LIMIT
import nl.digitalpals.link.gateway.contract.Release
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Service
import nl.digitalpals.link.gateway.contract.SettingState
import nl.digitalpals.link.gateway.contract.Signal
import nl.digitalpals.link.gateway.whombat.ActionEnd
import nl.digitalpals.link.gateway.whombat.ActionKind
import nl.digitalpals.link.gateway.whombat.ActionOutcome
import nl.digitalpals.link.gateway.whombat.ActionStart
import nl.digitalpals.link.gateway.whombat.AudioState
import nl.digitalpals.link.gateway.whombat.Clamp
import nl.digitalpals.link.gateway.whombat.DeviceSwitches
import nl.digitalpals.link.gateway.whombat.GatewayInfo
import nl.digitalpals.link.gateway.whombat.GatewayUpdate
import nl.digitalpals.link.gateway.whombat.LineState
import nl.digitalpals.link.gateway.whombat.LinkState
import nl.digitalpals.link.gateway.whombat.Plugged
import nl.digitalpals.link.gateway.whombat.RadioService
import nl.digitalpals.link.gateway.whombat.RouteState
import nl.digitalpals.link.gateway.whombat.ServerState
import nl.digitalpals.link.gateway.whombat.SwitchState
import nl.digitalpals.link.gateway.whombat.SystemUpdate
import nl.digitalpals.link.gateway.whombat.Tether
import nl.digitalpals.link.gateway.whombat.TetherState
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowSubscriptionManager
import nl.digitalpals.link.gateway.contract.Radio as LinkRadio
import nl.digitalpals.link.gateway.contract.Rat as LinkRat
import nl.digitalpals.link.gateway.whombat.Action as BoxAction
import nl.digitalpals.link.gateway.whombat.BatteryHealth as BoxHealth
import nl.digitalpals.link.gateway.whombat.Care as BoxCare
import nl.digitalpals.link.gateway.whombat.Charge as BoxCharge
import nl.digitalpals.link.gateway.whombat.Rat as BoxRat
import nl.digitalpals.link.gateway.whombat.Upstream as BoxUpstream

/**
 * The paired Whombat box's view of this Pixel: real readings that fail closed and expire, and the
 * seven fixed actions with their own rules, run after the reply, one at a time with Link's
 * commands, checked again right before they act, each ended once with what really happened.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WhombatDeviceTest {
    /** Work and deadlines kept in order and run when the test says, as the device's own threads would. */
    private class Queue : Later {
        val delays = mutableListOf<Long>()
        private val blocks = ArrayDeque<() -> Unit>()
        val size get() = blocks.size
        override fun run(delayMillis: Long, block: () -> Unit) {
            delays += delayMillis
            blocks += block
        }
        fun runAll() { while (blocks.isNotEmpty()) blocks.removeFirst()() }
    }

    private class FakeLoop : WhombatLoop {
        var running = true
        var texts: Boolean? = false
        var seen: LinkSeen? = null
        var version: String? = "1.42.0"
        var update: UpdateState? = UpdateState("1.42.0", 142)
        var unlocked = true
        var restarts = 0
        /** Null: Link's restart never answers. */
        var restartAnswer: Boolean? = true
        var late: ((Boolean) -> Unit)? = null
        var checks = 0
        var checkAnswer = CommandOutcome.up_to_date
        var reconnects = 0
        override fun running() = running
        override fun textsWaiting() = texts
        override fun link() = seen
        override fun versionName() = version
        override fun updateState() = update
        override fun unlocked() = unlocked
        override fun restartCalls(canRun: () -> Boolean, done: (Boolean) -> Unit) {
            restarts++
            val answer = restartAnswer
            if (answer == null) late = done else done(answer)
        }
        override fun checkUpdate(done: (CommandOutcome) -> Unit) {
            checks++
            done(checkAnswer)
        }
        override fun reconnected() { reconnects++ }
    }

    /** The charger through the root helper: null levels mean no root helper or no nodes. */
    private class FakeCharger(var levels: Levels? = Levels(100, 0)) : Charger {
        override fun levels() = levels
        override fun set(levels: Levels): Boolean {
            if (this.levels == null) return false
            this.levels = levels
            return true
        }
    }

    private class MemoryCare : CareStore {
        var kept: Int? = null
        var link: Int? = null
        var saved: Levels? = null
        override fun limit() = kept ?: DEFAULT_CHARGE_LIMIT
        override fun setLimit(limit: Int) { kept = limit }
        override fun original() = saved
        override fun setOriginal(levels: Levels?) { saved = levels }
        override fun linkLimit() = link
        override fun setLinkLimit(limit: Int) { link = limit }
    }

    private val app get() = RuntimeEnvironment.getApplication()
    private var now = 2 * 60 * 60_000L
    private var wall = 1_790_000_000_000L
    private val log = mutableListOf<String>()
    private val work = Queue()
    private val timers = Queue()
    private var pairingGeneration: Long? = 1L
    private val slot = MaintenanceSlot()
    private val loop = FakeLoop()

    private var inCall = false
    private var rooted = true
    private var reconnects = 0
    private var reconnectWorks = true
    private val voice = object : VoiceOwner {
        override fun checkVoice(subscription: Int): VoiceCheck? = null
        override fun update(session: VoiceSession?, gateway: PixelGateway) = Unit
        override fun inCall() = inCall
        override fun rootRunning() = rooted
        override fun reconnectMobileNetwork(): Boolean {
            reconnects++
            return reconnectWorks
        }
    }

    private var samples = 0
    private val lte = LinkRadio(Service.inService, 3, LinkRat.lte, rsrp = -95, rsrq = -11, sinr = 12, roaming = false)

    private val charger = FakeCharger()
    private val kept = MemoryCare()
    private val care = BatteryCare(charger, kept, Fixtures.reference, { now }, log = {})

    private var media = 21
    private var settingsRoot = true
    private val settings = object : SettingsAccess {
        override fun open(retry: Boolean) = settingsRoot
        override fun close() = Unit
        override fun read(field: String) = media
        override fun write(field: String, value: Int): Boolean {
            assertEquals("media", field)
            media = value
            return true
        }
    }
    private val pairs = PairingStore(object : PrivateStorage {
        var bytes: ByteArray? = null
        var secret: SecretKey? = null
        override fun read() = bytes
        override fun replace(bytes: ByteArray) { this.bytes = bytes }
        override fun key(create: Boolean): SecretKey? {
            if (create) secret = KeyGenerator.getInstance("AES").generateKey()
            return secret
        }
        override fun erase() { secret = null; bytes = null }
    })

    private lateinit var usbStore: MemoryUsbStore
    private lateinit var usb: UsbControl
    private lateinit var management: PixelManagement
    private lateinit var device: WhombatDevice

    @Before fun pixel() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        pairs.write(Fixtures.pairing(), first = true)
        pairs.recovery(RecoverySetting.rootAudio, true)
        usbStore = MemoryUsbStore(on = true)
        usb = UsbControl(app, usbStore, clock = { now }, log = {}, access = null)
        management = PixelManagement(app, pairs, null, { false }, Executor { it.run() }, settings, Fixtures.reference) {}
        device = WhombatDevice(app, voice, usb, care, management, loop, { samples++; lte }, slot, { now }, { wall },
            work, timers, { pairingGeneration }) { log += it }
        sticky(percent = 78)
    }

    @After fun done() = usb.stop()

    private fun sticky(percent: Int, plugged: Int = BatteryManager.BATTERY_PLUGGED_USB,
                       status: Int = BatteryManager.BATTERY_STATUS_CHARGING) {
        @Suppress("DEPRECATION")
        app.sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_PRESENT, true)
            .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
            .putExtra(BatteryManager.EXTRA_STATUS, status)
            .putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_LEVEL, percent)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, 300)
            .putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
            .putExtra(BatteryManager.EXTRA_CYCLE_COUNT, 312))
    }

    private fun refused(action: BoxAction) = (device.action(action) as? ActionStart.Refuse)?.outcome

    /** Accepts [action], replies, then runs its work as the device's thread would. */
    private fun run(action: BoxAction): List<ActionEnd> {
        val start = device.action(action)
        assertTrue("refused: ${(start as? ActionStart.Refuse)?.outcome}", start is ActionStart.Accept)
        val ends = mutableListOf<ActionEnd>()
        (start as ActionStart.Accept).run { ends += it }
        work.runAll()
        return ends
    }

    /** As [run], for an action whose step answers on USB tethering's own thread. */
    private fun awaited(action: BoxAction): ActionEnd {
        val start = device.action(action) as ActionStart.Accept
        val latch = CountDownLatch(1)
        var end: ActionEnd? = null
        start.run {
            end = it
            latch.countDown()
        }
        work.runAll()
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        return checkNotNull(end)
    }

    private val paired = LinkSeen(State.paired, Routes(calls = true, sms = false), Routes(calls = true, sms = true), Signal.ready, 0)

    @Test fun readingsComeFromThisPixelAndExpire() {
        ShadowBuild.setVersionSecurityPatch("2026-11-05")
        ShadowSubscriptionManager.setDefaultDataSubscriptionId(7)
        val phone = checkNotNull(app.getSystemService(TelephonyManager::class.java))
        shadowOf(phone).setTelephonyManagerForSubscriptionId(7, phone)
        shadowOf(phone).setDataEnabled(true)
        shadowOf(phone).setNetworkOperatorName("Example Mobile")
        val memory = ActivityManager.MemoryInfo().apply {
            totalMem = 12L * 1024 * 1024 * 1024
            availMem = 5L * 1024 * 1024 * 1024
        }
        shadowOf(checkNotNull(app.getSystemService(ActivityManager::class.java))).setMemoryInfo(memory)
        loop.seen = paired.copy(at = now - 5_000)
        loop.update = UpdateState("1.42.0", 142, checkedMs = wall - 60_000, reached = true)
        care.check()

        val first = device.readings()
        assertEquals(now / 1000, first.uptimeS)
        assertEquals(Clamp.android(Build.VERSION.RELEASE), first.device.android)
        assertEquals("2026-11-05", first.device.patch)
        // Android's own update state needs a privileged permission: never guessed.
        assertEquals(SystemUpdate.UNKNOWN, first.device.systemUpdate)
        assertEquals(GatewayInfo("1.42.0", GatewayUpdate.UP_TO_DATE, true), first.gateway)
        with(first.battery) {
            assertEquals(78, percent)
            assertEquals(BoxCharge.CHARGING, charge)
            assertEquals(Plugged.USB, plugged)
            assertEquals(300, tempDeciC)
            assertEquals(BoxHealth.GOOD, health)
            assertEquals(312, cycles)
            assertEquals(BoxCare.ON, this.care)
            assertEquals(80, careLimitPercent)
        }
        assertEquals(Clamp.memory(memory.totalMem, memory.availMem), first.memory)
        // No reception sample yet: unknown, and one is taken off the endpoint's thread.
        assertEquals(RadioService.UNKNOWN, first.radio.service)
        assertEquals("Example Mobile", first.radio.operator)
        assertTrue(first.radio.mobileData)
        assertEquals(0, samples)
        assertEquals(1, work.size)
        // USB tethering hasn't looked yet: nothing known.
        assertEquals(Tether(TetherState.UNKNOWN, BoxUpstream.UNKNOWN), first.tether)
        assertEquals(LinkState(ServerState.CONNECTED, RouteState.READY, RouteState.OFF, AudioState.READY, LineState.IDLE), first.link)
        assertEquals(DeviceSwitches(SwitchState.OFF, SwitchState.OFF, SwitchState.OFF), first.switches)

        work.runAll()
        assertEquals(1, samples)
        now += 5_000
        val second = device.readings()
        with(second.radio) {
            assertEquals(RadioService.IN, service)
            assertEquals(BoxRat.LTE, rat)
            assertEquals(3, level)
            assertEquals(-95, rsrp)
            assertEquals(-11, rsrq)
            assertEquals(12, sinr)
            assertFalse(roaming)
        }
        // A recent sample is kept: no new one.
        assertEquals(0, work.size)

        // Old readings expire: the sample, Link's state and the update check.
        now += WhombatDevice.LINK_MAX_AGE_MILLIS
        wall += 3 * 60 * 60_000L
        val old = device.readings()
        assertEquals(RadioService.UNKNOWN, old.radio.service)
        assertEquals(ServerState.UNKNOWN, old.link.server)
        assertEquals(RouteState.UNKNOWN, old.link.calls)
        assertEquals(GatewayUpdate.UNKNOWN, old.gateway.update)
        assertEquals(1, work.size)

        // Before the first unlock everything still reads; Gateway's own update waits for the unlock.
        loop.unlocked = false
        assertNotNull(device.readings())
        assertEquals(ActionOutcome.FAILED, refused(BoxAction.UpdateCheck))
        // Log lines carry no reading at all.
        assertTrue(log.isEmpty())
    }

    @Test fun theLineIsIdleOnlyWhenEverythingSaysSo() {
        assertTrue(device.lineIdle())
        inCall = true
        assertEquals(LineState.CALL, device.line())
        inCall = false
        loop.texts = true
        assertEquals(LineState.TEXTING, device.line())
        loop.texts = null
        assertEquals(LineState.UNKNOWN, device.line())
        assertFalse(device.lineIdle())
        loop.texts = false
        val telecom = shadowOf(checkNotNull(app.getSystemService(TelecomManager::class.java)))
        telecom.setIsInCall(true)
        assertEquals(LineState.CALL, device.line())
        telecom.setIsInCall(false)
        val phone = shadowOf(checkNotNull(app.getSystemService(TelephonyManager::class.java)))
        phone.setCallState(TelephonyManager.CALL_STATE_RINGING)
        assertEquals(LineState.RINGING, device.line())
        phone.setCallState(TelephonyManager.CALL_STATE_IDLE)
        assertTrue(device.lineIdle())
        // Without the phone permission nothing can be told: busy.
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        assertEquals(LineState.UNKNOWN, device.line())
        assertFalse(device.lineIdle())
    }

    @Test fun eachActionsOwnRulesBeforeAnythingStarts() {
        val all = listOf(BoxAction.GatewayRestart, BoxAction.PhoneReboot, BoxAction.UpdateCheck,
            BoxAction.ChargeLimit(true, 70), BoxAction.Switches(muteMedia = true), BoxAction.MobileReconnect,
            BoxAction.TetherRepair)
        // One of Link's own commands runs: the box waits its turn.
        val link = checkNotNull(slot.take(MaintenanceSlot.Holder.link))
        for (action in all) assertEquals(action.kind.wire, ActionOutcome.BUSY_ACTION, refused(action))
        slot.release(link)

        loop.running = false
        assertEquals(ActionOutcome.FAILED, refused(BoxAction.GatewayRestart))
        loop.running = true
        assertNull(refused(BoxAction.GatewayRestart))

        // Restarts and repairs go through USB tethering, turned on by the owner on this Pixel.
        usbStore.on = false
        assertEquals(ActionOutcome.UNSUPPORTED, refused(BoxAction.PhoneReboot))
        assertEquals(ActionOutcome.UNSUPPORTED, refused(BoxAction.TetherRepair))
        usbStore.on = true
        // Never a restart loop, never on a battery that might not last.
        now = UsbTether.MIN_UPTIME_MILLIS - 1
        assertEquals(ActionOutcome.FAILED, refused(BoxAction.PhoneReboot))
        now = 2 * 60 * 60_000L
        sticky(percent = 20, plugged = 0, status = BatteryManager.BATTERY_STATUS_DISCHARGING)
        assertEquals(ActionOutcome.FAILED, refused(BoxAction.PhoneReboot))
        sticky(percent = 78)
        assertNull(refused(BoxAction.PhoneReboot))
        assertNull(refused(BoxAction.TetherRepair))

        // A test build isn't updated by Link; the download needs the first unlock.
        loop.update = UpdateState("1.42.0", 142, automatic = false)
        assertEquals(ActionOutcome.UNSUPPORTED, refused(BoxAction.UpdateCheck))
        loop.update = null
        assertEquals(ActionOutcome.UNSUPPORTED, refused(BoxAction.UpdateCheck))
        loop.update = UpdateState("1.42.0", 142)
        loop.unlocked = false
        assertEquals(ActionOutcome.FAILED, refused(BoxAction.UpdateCheck))
        loop.unlocked = true
        assertNull(refused(BoxAction.UpdateCheck))

        rooted = false
        assertEquals(ActionOutcome.NO_ROOT, refused(BoxAction.ChargeLimit(true, 70)))
        assertEquals(ActionOutcome.NO_ROOT, refused(BoxAction.MobileReconnect))
        rooted = true

        // Link's switches need the owner's local consent for this pairing, and Use root.
        assertEquals(ActionOutcome.UNSUPPORTED, refused(BoxAction.Switches(muteMedia = true)))
        management.consent(true)
        assertNull(refused(BoxAction.Switches(muteMedia = true)))
        pairs.recovery(RecoverySetting.rootAudio, false)
        assertEquals(ActionOutcome.NO_ROOT, refused(BoxAction.Switches(muteMedia = true)))

        // A refusal starts nothing.
        assertEquals(0, work.size)
        assertNull(slot.holder())
        assertTrue(log.isEmpty())
    }

    @Test fun anAcceptedActionRunsAfterTheReplyHoldsTheSlotAndEndsOnce() {
        val start = device.action(BoxAction.GatewayRestart) as ActionStart.Accept
        assertNull(slot.holder())
        val ends = mutableListOf<ActionEnd>()
        start.run { ends += it }
        // Nothing runs on the endpoint's thread: the work waits its turn.
        assertEquals(0, loop.restarts)
        assertEquals(MaintenanceSlot.Holder.whombat, slot.holder())
        assertEquals(ActionOutcome.BUSY_ACTION, refused(BoxAction.UpdateCheck))
        assertEquals(listOf(WhombatDevice.deadline(ActionKind.GATEWAY_RESTART)), timers.delays)
        work.runAll()
        assertEquals(1, loop.restarts)
        assertEquals(listOf(ActionEnd.DONE), ends)
        assertNull(slot.holder())
        // The deadline after the end changes nothing.
        timers.runAll()
        assertEquals(listOf(ActionEnd.DONE), ends)
        assertEquals(listOf("whombat: gateway_restart started", "whombat: gateway_restart done"), log)
    }

    @Test fun aQueuedActionCannotStartAfterItsDeadline() {
        val ends = mutableListOf<ActionEnd>()
        (device.action(BoxAction.GatewayRestart) as ActionStart.Accept).run { ends += it }
        timers.runAll()
        assertEquals(listOf(ActionEnd.FAILED), ends)
        val link = checkNotNull(slot.take(MaintenanceSlot.Holder.link))
        work.runAll()
        assertEquals(0, loop.restarts)
        assertEquals(MaintenanceSlot.Holder.link, slot.holder())
        slot.release(link)
    }

    @Test fun aNewCodeOrRevocationCancelsWorkStillInTheQueue() {
        for (replacement in listOf(2L, null)) {
            val ends = mutableListOf<ActionEnd>()
            (device.action(BoxAction.GatewayRestart) as ActionStart.Accept).run { ends += it }
            pairingGeneration = replacement
            work.runAll()
            assertEquals(0, loop.restarts)
            assertEquals(listOf(ActionEnd.FAILED), ends)
            assertNull(slot.holder())
        }
    }

    @Test fun aStepThatNeverAnswersEndsAtItsDeadline() {
        loop.restartAnswer = null
        val ends = mutableListOf<ActionEnd>()
        (device.action(BoxAction.GatewayRestart) as ActionStart.Accept).run { ends += it }
        work.runAll()
        assertTrue(ends.isEmpty())
        assertEquals(MaintenanceSlot.Holder.whombat, slot.holder())
        timers.runAll()
        assertEquals(listOf(ActionEnd.FAILED), ends)
        assertNull(slot.holder())
        // Its late answer changes nothing.
        checkNotNull(loop.late)(true)
        assertEquals(listOf(ActionEnd.FAILED), ends)
    }

    @Test fun aLinkCommandThatStartedFirstWins() {
        val start = device.action(BoxAction.GatewayRestart) as ActionStart.Accept
        val link = checkNotNull(slot.take(MaintenanceSlot.Holder.link))
        val ends = mutableListOf<ActionEnd>()
        start.run { ends += it }
        assertEquals(listOf(ActionEnd.FAILED), ends)
        assertEquals(0, work.size)
        assertEquals(0, loop.restarts)
        // Link's command still holds the slot: the box's end never gives it back.
        assertEquals(MaintenanceSlot.Holder.link, slot.holder())
        slot.release(link)
        assertNull(slot.holder())
    }

    @Test fun theLineIsCheckedAgainRightBeforeAnActionActs() {
        management.consent(true)
        for (action in listOf(BoxAction.GatewayRestart, BoxAction.UpdateCheck, BoxAction.ChargeLimit(true, 70),
            BoxAction.Switches(muteMedia = true), BoxAction.MobileReconnect)) {
            val ends = mutableListOf<ActionEnd>()
            (device.action(action) as ActionStart.Accept).run { ends += it }
            // A call starts between the reply and the work.
            inCall = true
            work.runAll()
            inCall = false
            assertEquals(action.kind.wire, listOf(ActionEnd.FAILED), ends)
            assertNull(slot.holder())
        }
        assertEquals(0, loop.restarts + loop.checks + reconnects)
        assertNull(kept.kept)
        assertEquals(21, media)
    }

    @Test fun theBoxCannotAskForAnUnreviewedChargersControls() {
        val other = BatteryCare(charger, kept, Fixtures.candidate, { now }, log = {})
        device = WhombatDevice(app, voice, usb, other, management, loop, { lte }, slot, { now }, { wall },
            work, timers, { pairingGeneration }) { log += it }
        assertEquals(ActionOutcome.UNSUPPORTED, refused(BoxAction.ChargeLimit(true, 70)))
    }

    @Test fun theBoxsChargeLimitIsTheNewestChangeUntilLinkChangesItsOwn() {
        care.instruct(80)
        assertEquals(listOf(ActionEnd.DONE), run(BoxAction.ChargeLimit(true, 70)))
        assertEquals(Levels(70, 65), charger.levels)
        // Link repeats its 80% in every challenge: not a change.
        care.instruct(80)
        assertEquals(CareState(Care.on, 70), care.state)
        assertEquals(listOf(ActionEnd.DONE), run(BoxAction.ChargeLimit(false)))
        assertEquals(CareState(Care.off), care.state)
        assertEquals(Levels(100, 0), charger.levels)
        care.instruct(80)
        assertEquals(CareState(Care.off), care.state)
        // Link changes its own limit: now that is the newest.
        assertEquals(CareState(Care.on, 85), care.instruct(85))
        // Without the charge nodes: not done, and why when the root helper stopped.
        charger.levels = null
        assertEquals(listOf(ActionEnd.FAILED), run(BoxAction.ChargeLimit(true, 75)))
        val start = device.action(BoxAction.ChargeLimit(true, 75)) as ActionStart.Accept
        rooted = false
        val ends = mutableListOf<ActionEnd>()
        start.run { ends += it }
        work.runAll()
        assertEquals(listOf(ActionEnd.NO_ROOT), ends)
    }

    @Test fun switchesFollowLinksConsentAndKeepTheOwnersOwnChanges() {
        management.consent(true)
        assertEquals(listOf(ActionEnd.DONE), run(BoxAction.Switches(muteMedia = true)))
        assertEquals(0, media)
        assertEquals(SwitchState.APPLIED, switches(management.switches()).muteMedia)
        // The owner turns the volume up on the Pixel: it stays theirs, and the box sees changed.
        media = 9
        assertEquals(listOf(ActionEnd.FAILED), run(BoxAction.Switches(muteMedia = true)))
        assertEquals(9, media)
        assertEquals(SwitchState.CHANGED, switches(management.switches()).muteMedia)
        // The settings helper doesn't open: no root.
        settingsRoot = false
        assertEquals(listOf(ActionEnd.NO_ROOT), run(BoxAction.Switches(muteMedia = true)))
        assertEquals(9, media)
    }

    @Test fun mobileReconnectChecksTheGuardRightBeforeItActs() {
        val start = device.action(BoxAction.MobileReconnect) as ActionStart.Accept
        // The box takes its backup guard after the reply: airplane mode waits.
        assertNotNull(usb.holdBackup(60_000))
        val ends = mutableListOf<ActionEnd>()
        start.run { ends += it }
        work.runAll()
        assertEquals(listOf(ActionEnd.FAILED), ends)
        assertEquals(0, reconnects)
        usb.releaseBackup()
        assertEquals(listOf(ActionEnd.DONE), run(BoxAction.MobileReconnect))
        assertEquals(1, reconnects)
        assertEquals(1, loop.reconnects)
        reconnectWorks = false
        assertEquals(listOf(ActionEnd.FAILED), run(BoxAction.MobileReconnect))
        assertEquals(1, loop.reconnects)
    }

    @Test fun updateCheckEndsWithWhatLinkFound() {
        for ((outcome, end) in listOf(CommandOutcome.up_to_date to ActionEnd.UP_TO_DATE,
            CommandOutcome.update_waiting to ActionEnd.UPDATE_WAITING,
            CommandOutcome.update_installing to ActionEnd.UPDATE_INSTALLING,
            CommandOutcome.failed to ActionEnd.FAILED)) {
            loop.checkAnswer = outcome
            assertEquals(listOf(end), run(BoxAction.UpdateCheck))
        }
        assertEquals(4, loop.checks)
    }

    @Test fun restartsAndRepairsGoThroughUsbTetheringsOwnRules() {
        // Use root on, without its service in this test: USB tethering waits for a box, never for root.
        AndroidSettings(app).write(RecoveryOptions(rootAudio = true))
        usb.start { false }
        // The box's guard taken after the reply: nothing happens.
        assertNotNull(usb.holdBackup(60_000))
        assertEquals(ActionEnd.FAILED, awaited(BoxAction.PhoneReboot))
        assertEquals(ActionEnd.FAILED, awaited(BoxAction.TetherRepair))
        usb.releaseBackup()
        // Without the root service, nothing restarts.
        assertEquals(ActionEnd.NO_ROOT, awaited(BoxAction.PhoneReboot))
        // A restart waits two seconds after the reply.
        assertEquals(WhombatDevice.REBOOT_DELAY_MILLIS, work.delays.first())
        assertNull(slot.holder())
    }

    // ---- Pure mappings ------------------------------------------------------------------------

    @Test fun theUpstreamIsReportedOnlyFromARecentRead() {
        val at = 1_000_000L
        val on = UsbReport(enabled = true, phase = UsbPhase.on, host = true, tethered = true, upstream = Upstream.cellular, checkedAt = at)
        assertEquals(Tether(TetherState.ON, BoxUpstream.CELLULAR), tether(on, at + 10_000))
        assertEquals(Tether(TetherState.ON, BoxUpstream.WIFI), tether(on.copy(upstream = Upstream.wifi), at))
        assertEquals(Tether(TetherState.ON, BoxUpstream.CELLULAR), tether(on, at + WhombatDevice.TETHER_MAX_AGE_MILLIS))
        // Stale, never read, or read "in the future" after a restart: unknown.
        for (stale in listOf(tether(on, at + WhombatDevice.TETHER_MAX_AGE_MILLIS + 1), tether(on.copy(checkedAt = null), at),
            tether(on, at - 1))) {
            assertEquals(Tether(TetherState.UNKNOWN, BoxUpstream.UNKNOWN), stale)
        }
        assertEquals(Tether(TetherState.OFF, BoxUpstream.NONE), tether(on.copy(tethered = false), at))
        assertEquals(Tether(TetherState.UNKNOWN, BoxUpstream.UNKNOWN), tether(on.copy(enabled = false), at))
        assertEquals(Tether(TetherState.UNKNOWN, BoxUpstream.UNKNOWN), tether(on.copy(phase = UsbPhase.needsRoot), at))
        assertEquals(Tether(TetherState.FAILED, BoxUpstream.NONE), tether(on.copy(phase = UsbPhase.unsupported), at))
        assertEquals(Tether(TetherState.FAILED, BoxUpstream.NONE), tether(on.copy(phase = UsbPhase.waiting, failures = 2), at))
        assertEquals(Tether(TetherState.OFF, BoxUpstream.NONE), tether(on.copy(phase = UsbPhase.waiting), at))
        assertEquals(Tether(TetherState.OFF, BoxUpstream.NONE), tether(on.copy(phase = UsbPhase.starting), at))
    }

    @Test fun linksSideFromTheLoopsLastCheck() {
        val at = 500_000L
        val seen = paired.copy(at = at)
        assertEquals(LinkState(ServerState.CONNECTED, RouteState.READY, RouteState.OFF, AudioState.READY, LineState.CALL),
            linkState(seen, at + 1_000, LineState.CALL))
        assertEquals(RouteState.NOT_READY, linkState(seen.copy(eligible = Routes.OFF), at, LineState.IDLE).calls)
        // Too old, or none: unknown.
        assertEquals(LinkState(ServerState.UNKNOWN, RouteState.UNKNOWN, RouteState.UNKNOWN, AudioState.UNKNOWN, LineState.IDLE),
            linkState(seen, at + WhombatDevice.LINK_MAX_AGE_MILLIS + 1, LineState.IDLE))
        assertEquals(ServerState.UNKNOWN, linkState(null, at, LineState.IDLE).server)
        assertEquals(ServerState.UNKNOWN, linkState(seen.copy(state = State.needsUnlock), at, LineState.IDLE).server)
        // Link can't be reached: what was asked for is not ready.
        val offline = linkState(seen.copy(state = State.retry), at, LineState.IDLE)
        assertEquals(ServerState.OFFLINE, offline.server)
        assertEquals(RouteState.NOT_READY, offline.calls)
        assertEquals(RouteState.OFF, offline.sms)
        assertEquals(RouteState.UNKNOWN, linkState(seen.copy(state = State.retry, requested = null), at, LineState.IDLE).calls)
        val unpaired = linkState(seen.copy(state = State.empty), at, LineState.IDLE)
        assertEquals(ServerState.UNPAIRED, unpaired.server)
        assertEquals(RouteState.OFF, unpaired.calls)
        assertEquals(AudioState.NEEDS_PERMISSION, linkState(seen.copy(audio = Signal.needs_permission), at, LineState.IDLE).audio)
    }

    @Test fun gatewaysUpdateIsUpToDateOnlyAfterARecentCheckThatReachedLink() {
        val wall = 1_790_000_000_000L
        val seen = paired.copy(at = 0)
        val checked = UpdateState("1.42.0", 142, checkedMs = wall - 60_000, reached = true)
        assertEquals(GatewayUpdate.UP_TO_DATE, gatewayUpdate(checked, seen, 0, wall))
        assertEquals(GatewayUpdate.UNKNOWN, gatewayUpdate(checked, seen, 0, wall + WhombatDevice.UPDATE_FRESH_MILLIS))
        assertEquals(GatewayUpdate.UNKNOWN, gatewayUpdate(checked.copy(reached = false), seen, 0, wall))
        assertEquals(GatewayUpdate.UNKNOWN, gatewayUpdate(checked.copy(checkedMs = null), seen, 0, wall))
        assertEquals(GatewayUpdate.UNKNOWN, gatewayUpdate(checked, seen.copy(state = State.empty), 0, wall))
        assertEquals(GatewayUpdate.UNKNOWN, gatewayUpdate(checked.copy(automatic = false), seen, 0, wall))
        assertEquals(GatewayUpdate.UNKNOWN, gatewayUpdate(null, seen, 0, wall))
        val release = Release(143, "1.43.0", 1_000, "a".repeat(64))
        assertEquals(GatewayUpdate.UPDATE_WAITING, gatewayUpdate(checked.copy(phase = UpdatePhase.Ready(release)), seen, 0, wall))
        assertEquals(GatewayUpdate.UPDATE_WAITING, gatewayUpdate(checked.copy(phase = UpdatePhase.NeedsYou(release)), seen, 0, wall))
        assertEquals(GatewayUpdate.UPDATE_INSTALLING, gatewayUpdate(checked.copy(phase = UpdatePhase.Installing(release)), seen, 0, wall))
        assertEquals(GatewayUpdate.UNKNOWN, gatewayUpdate(checked.copy(phase = UpdatePhase.Downloading(release, 10)), seen, 0, wall))
    }

    @Test fun theBatteryComesFromAndroidsBroadcastOnly() {
        fun intent(plugged: Int = BatteryManager.BATTERY_PLUGGED_AC, status: Int = BatteryManager.BATTERY_STATUS_DISCHARGING,
                   level: Int? = 80, temperature: Int? = 310, present: Boolean = true) =
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_PRESENT, present)
                .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
                .putExtra(BatteryManager.EXTRA_STATUS, status)
                .putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_OVERHEAT)
                .apply {
                    level?.let { putExtra(BatteryManager.EXTRA_LEVEL, it) }
                    temperature?.let { putExtra(BatteryManager.EXTRA_TEMPERATURE, it) }
                }
        // Held at care's limit on the charger: paused, not draining.
        val held = battery(intent(), CareState(Care.on, 80))
        assertEquals(BoxCharge.PAUSED, held.charge)
        assertEquals(Plugged.AC, held.plugged)
        assertEquals(BoxHealth.OVERHEAT, held.health)
        assertNull(held.cycles)
        assertEquals(BoxCare.ON, held.care)
        assertEquals(80, held.careLimitPercent)
        val off = battery(intent(plugged = 0), CareState(Care.off))
        assertEquals(BoxCharge.UNPLUGGED, off.charge)
        assertEquals(Plugged.NONE, off.plugged)
        assertEquals(BoxCare.OFF, off.care)
        assertNull(off.careLimitPercent)
        assertEquals(BoxCare.UNAVAILABLE, battery(intent(), CareState(Care.unavailable)).care)
        // Plugged in and discharging without care: a fault Android doesn't name.
        assertEquals(BoxCharge.UNKNOWN, battery(intent(), CareState(Care.off)).charge)
        // No broadcast, no battery, no level or temperature: no invented numbers.
        for (bad in listOf(null, intent(present = false), intent(level = null), intent(temperature = null),
            Intent(Intent.ACTION_POWER_CONNECTED))) {
            assertTrue(runCatching { battery(bad, CareState(Care.off)) }.isFailure)
        }
    }

    @Test fun receptionFromLinksOwnSample() {
        val none = radio(null, "Example Mobile", roaming = true, mobileData = false)
        assertEquals(RadioService.UNKNOWN, none.service)
        assertEquals(BoxRat.UNKNOWN, none.rat)
        assertEquals(0, none.level)
        assertNull(none.rsrp)
        assertTrue(none.roaming)
        assertFalse(none.mobileData)
        val nr = radio(LinkRadio(Service.inService, 4, LinkRat.nr, -80, -9, 20, roaming = false), null, false, true)
        assertEquals(BoxRat.NR, nr.rat)
        assertEquals(-80, nr.rsrp)
        val gsm = radio(LinkRadio(Service.emergency, 1, LinkRat.gsm, roaming = false), null, false, true)
        assertEquals(RadioService.EMERGENCY, gsm.service)
        assertEquals(BoxRat.GSM, gsm.rat)
        assertNull(gsm.sinr)
    }

    @Test fun endsSayWhatReallyHappened() {
        assertEquals(ActionEnd.DONE, rebootEnd(RebootOutcome.asked))
        assertEquals(ActionEnd.NO_ROOT, rebootEnd(RebootOutcome.noRoot))
        assertEquals(ActionEnd.UNSUPPORTED, rebootEnd(RebootOutcome.off))
        for (outcome in listOf(RebootOutcome.busy, RebootOutcome.guarded, RebootOutcome.tooSoon, RebootOutcome.lowBattery,
            RebootOutcome.failed)) assertEquals(ActionEnd.FAILED, rebootEnd(outcome))
        assertEquals(ActionEnd.DONE, repairEnd(RepairOutcome.done))
        assertEquals(ActionEnd.NO_ROOT, repairEnd(RepairOutcome.noRoot))
        assertEquals(ActionEnd.UNSUPPORTED, repairEnd(RepairOutcome.off))
        for (outcome in listOf(RepairOutcome.busy, RepairOutcome.guarded, RepairOutcome.noHost, RepairOutcome.failed)) {
            assertEquals(ActionEnd.FAILED, repairEnd(outcome))
        }
        assertEquals(ActionEnd.NO_ROOT, updateEnd(CommandOutcome.no_root))
        assertEquals(ActionEnd.UNSUPPORTED, updateEnd(CommandOutcome.unsupported))
        assertEquals(ActionEnd.FAILED, updateEnd(CommandOutcome.busy))

        val change = mapOf(Profile.silent to true, Profile.media to false)
        assertEquals(ActionEnd.DONE, switchesEnd(SwitchChange.Applied(mapOf(Profile.silent to SettingState.applied,
            Profile.media to SettingState.off, Profile.screen to SettingState.changed), true), change))
        assertEquals(ActionEnd.FAILED, switchesEnd(SwitchChange.Applied(mapOf(Profile.silent to SettingState.pending,
            Profile.media to SettingState.off), true), change))
        assertEquals(ActionEnd.NO_ROOT, switchesEnd(SwitchChange.Applied(mapOf(Profile.silent to SettingState.unavailable,
            Profile.media to SettingState.off), false), change))
        assertEquals(ActionEnd.FAILED, switchesEnd(SwitchChange.Applied(null, false), change))
        assertEquals(ActionEnd.UNSUPPORTED, switchesEnd(SwitchChange.NotAllowed, change))
        assertEquals(ActionEnd.NO_ROOT, switchesEnd(SwitchChange.NoRoot, change))

        assertEquals("1.42.0", version("1.42.0"))
        assertEquals("1.42.0-debug", version("1.42.0-debug"))
        assertEquals("1.42.0", version("1.42.0+build.7"))
        assertTrue(runCatching { version(null) }.isFailure)
        assertTrue(runCatching { version("debug") }.isFailure)
    }
}
