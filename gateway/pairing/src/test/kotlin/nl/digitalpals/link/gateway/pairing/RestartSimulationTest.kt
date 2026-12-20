package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Application
import android.app.Notification
import java.util.Base64
import nl.digitalpals.link.gateway.Pairing
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.contract.Claim
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Signal
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A restart and an update, offline: what the background service says while calls come back before the
 * first unlock and texts after it, when root doesn't start the call helper, and what the start-up log
 * (`LinkBoot`, read by gateway/scripts/root-probe.sh) records. No Pixel, no Link, no root.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RestartSimulationTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val t0 = Fixtures.wall
    private val rootChoice = RecoveryOptions(automatic = true, rootAudio = true)

    /** Paired with root and Start by itself, both routes on at Link, nobody has unlocked the Pixel yet. */
    private fun locked(helper: Helper, eligible: Routes, now: Long) = Fixtures.paired(eligible = eligible).copy(
        recovery = rootChoice, choice = CallsChoice.root, unlocked = false, helper = helper,
        control = if (helper == Helper.rootRunning) true else null,
        evidence = Fixtures.ready.copy(sms = Signal.needs_unlock), boot = BootLog.start, now = now)

    private fun unlocked(helper: Helper, eligible: Routes, now: Long) = Fixtures.paired(eligible = eligible).copy(
        recovery = rootChoice, choice = CallsChoice.root, helper = helper,
        control = if (helper == Helper.rootRunning || helper == Helper.running) true else null,
        boot = BootLog.start, now = now)

    private fun token(value: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { value.toByte() })
    private fun pairing() = Pairing("192.168.10.2", 8443, token(1), Claim(token(2), token(3)), 7, false, false)

    private fun <T> service(block: (RecoveryService, () -> Notification) -> T): T {
        val controller = Robolectric.buildService(RecoveryService::class.java).create()
        try {
            val service = controller.get()
            return block(service) { shadowOf(service).lastForegroundNotification }
        } finally { controller.destroy() }
    }

    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE)

    @After fun reset() {
        AndroidSettings(app).write(RecoveryOptions())
        Notices.clear(app)
        Notices.remember(app, false)
    }

    @Test fun aLockedBootBringsCallsBackBeforeTheFirstUnlockAndTextsAfterIt() = service { service, notice ->
        BootLog.started(BootLog.Trigger.locked_boot, beforeUnlock = true, wall = t0)
        // Link answered before the root helper: calls are starting, quietly, and texts wait for the unlock.
        for (helper in listOf(Helper.rootReady, Helper.starting)) {
            service.report(locked(helper, Routes.OFF, t0 + 20_000), visible = false)
            assertEquals(app.getString(R.string.nt_before_unlock_starting), notice().text())
            assertEquals(app.getString(R.string.nt_running), notice().title())
            assertEquals(Notices.RUNNING, notice().channelId)
            BootLog.link(State.paired, calls = false, texts = false, beforeUnlock = true, helper = helper, wall = t0 + 20_000)
        }
        assertEquals("link=paired calls=off texts=needs_unlock before_unlock=yes helper=starting", BootLog.lines.last())

        // The helper runs as root and Link admits calls, before anyone unlocks the Pixel.
        BootLog.link(State.paired, calls = true, texts = false, beforeUnlock = true, helper = Helper.rootRunning, wall = t0 + 40_000)
        assertEquals("link=paired calls=eligible texts=needs_unlock before_unlock=yes helper=root", BootLog.lines.last())
        service.report(locked(Helper.rootRunning, Routes(calls = true, sms = false), t0 + 40_000), visible = false)
        assertEquals(app.getString(R.string.nt_before_unlock), notice().text())
        assertEquals(Notices.RUNNING, notice().channelId)
        val before = checkNotNull(BootLog.start)
        assertEquals(t0 + 40_000, before.callsSince)
        assertTrue(before.callsBeforeUnlock)
        assertNull(before.textsSince)
        assertNull(before.unlockedAt)

        // The first unlock: texts resume; calls carry on and keep their time from before it.
        BootLog.link(State.paired, calls = true, texts = true, beforeUnlock = false, helper = Helper.rootRunning, wall = t0 + 300_000)
        assertEquals("link=paired calls=eligible texts=eligible before_unlock=no helper=root", BootLog.lines.last())
        val after = checkNotNull(BootLog.start)
        assertEquals(t0 + 40_000, after.callsSince)
        assertTrue(after.callsBeforeUnlock)
        assertEquals(t0 + 300_000, after.textsSince)
        assertEquals(t0 + 300_000, after.unlockedAt)
        service.report(unlocked(Helper.rootRunning, Fixtures.both, t0 + 300_000), visible = false)
        assertEquals(app.getString(R.string.nt_working), notice().text())
        assertFalse(shadowOf(service).isStoppedBySelf)

        // Calls that only came back after the unlock say so: they don't claim the time before it.
        BootLog.started(BootLog.Trigger.locked_boot, beforeUnlock = true, wall = t0)
        BootLog.link(State.paired, calls = false, texts = false, beforeUnlock = true, helper = Helper.rootFailed, wall = t0 + 60_000)
        BootLog.link(State.paired, calls = true, texts = true, beforeUnlock = false, helper = Helper.running, wall = t0 + 400_000)
        checkNotNull(BootLog.start).let {
            assertFalse(it.callsBeforeUnlock)
            assertEquals(t0 + 400_000, it.callsSince)
            assertEquals(t0 + 400_000, it.unlockedAt)
        }
    }

    @Test fun aCallHelperThatFailsAtStartupSaysSoAndKeepsAskAgainAndTheShizukuFallback() = service { service, notice ->
        BootLog.started(BootLog.Trigger.locked_boot, beforeUnlock = true, wall = t0)
        // Root refused or the helper missed its 20 s: the lock screen says why calls are paused, on the channel that may sound.
        service.report(locked(Helper.rootFailed, Routes.OFF, t0 + 30_000), visible = false)
        assertEquals(app.getString(R.string.nt_before_unlock_helper), notice().text())
        assertEquals(app.getString(R.string.nt_needs_you), notice().title())
        assertEquals(Notices.CHANNEL, notice().channelId)
        BootLog.link(State.paired, calls = false, texts = false, beforeUnlock = true, helper = Helper.rootFailed, wall = t0 + 30_000)
        assertEquals("link=paired calls=off texts=needs_unlock before_unlock=yes helper=root_failed", BootLog.lines.last())

        // A helper that still hasn't started two minutes after the service needs the owner too.
        service.report(locked(Helper.starting, Routes.OFF, t0 + RecoveryService.STARTING_MILLIS), visible = false)
        assertEquals(app.getString(R.string.nt_check), notice().text())
        assertEquals(Notices.CHANNEL, notice().channelId)
        // So does one whose service start isn't known.
        service.report(locked(Helper.starting, Routes.OFF, t0 + 30_000).copy(boot = null), visible = false)
        assertEquals(app.getString(R.string.nt_check), notice().text())

        // After the unlock texts work and calls stay paused until the owner asks again.
        val failed = unlocked(Helper.rootFailed, Routes(calls = false, sms = true), t0 + 600_000)
        service.report(failed, visible = false)
        assertEquals(app.getString(R.string.nt_helper_failed), notice().text())
        assertEquals(Notices.CHANNEL, notice().channelId)
        val board = Dashboard(failed, app.resources)
        assertFalse(board.callsReady)
        assertTrue(board.textsReady)
        val ask = board.needs.single { it.focus == Focus.shizuku }
        assertEquals(app.getString(R.string.rec_root_title), ask.title)
        assertEquals(Act.allowShizuku, ask.actions.single().act)
        // Texts paused as well: the general notice, since more than calls needs the owner.
        service.report(failed.copy(eligible = Routes.OFF), visible = false)
        assertEquals(app.getString(R.string.nt_check), notice().text())

        // Shizuku carries calls instead once the owner starts it: working, and nothing to fix.
        val shizuku = unlocked(Helper.running, Fixtures.both, t0 + 700_000)
        service.report(shizuku, visible = false)
        assertEquals(app.getString(R.string.nt_working), notice().text())
        assertTrue(Dashboard(shizuku, app.resources).callsReady)
        assertTrue(Dashboard(shizuku, app.resources).needs.isEmpty())
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test fun anUpdateStartsTheServiceAgainAndItsHelperStartsQuietly() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Notices.remember(app, true)
        AndroidSettings(app).write(rootChoice)
        // MY_PACKAGE_REPLACED: the update ended the old process and its root helper.
        AfterUnlock().handle(app, replaced = true) { pairing() }
        assertEquals(RecoveryService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        service { service, notice ->
            // Android then starts the service: its start-up line names the update.
            service.onStartCommand(null, 0, 1)
            assertEquals("started trigger=replaced before_unlock=no", BootLog.lines.last())
            BootLog.started(BootLog.Trigger.replaced, beforeUnlock = false, wall = t0)
            // Texts are back at the first check; calls wait for the new root helper, without calling the owner.
            for (helper in listOf(Helper.rootReady, Helper.starting)) {
                service.report(unlocked(helper, Routes(calls = false, sms = true), t0 + 15_000), visible = false)
                assertEquals(app.getString(R.string.nt_checking), notice().text())
                assertEquals(Notices.RUNNING, notice().channelId)
            }
            service.report(unlocked(Helper.rootRunning, Fixtures.both, t0 + 25_000), visible = false)
            assertEquals(app.getString(R.string.nt_working), notice().text())
            // Still starting long after the update: that needs the owner.
            service.report(unlocked(Helper.starting, Routes(calls = false, sms = true), t0 + RecoveryService.STARTING_MILLIS),
                visible = false)
            assertEquals(app.getString(R.string.nt_check), notice().text())
            assertFalse(shadowOf(service).isStoppedBySelf)
        }
        // Without Start by itself an update leaves the paused reminder and starts nothing.
        AndroidSettings(app).write(RecoveryOptions(rootAudio = true))
        AfterUnlock().handle(app, replaced = true) { pairing() }
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun theStartUpLogNamesEveryHelperStateInFixedWords() {
        val words = Helper.entries.map(BootLog::word)
        assertEquals(Helper.entries.size, words.toSet().size)
        words.forEach { assertTrue(it, it.matches(Regex("[a-z_]+"))) }
        BootLog.started(BootLog.Trigger.unlocked, beforeUnlock = false, wall = t0)
        // An older reader takes each field by name: the helper comes last and changes none of the others.
        BootLog.link(State.retry, calls = false, texts = false, beforeUnlock = false, helper = Helper.notRunning, wall = t0)
        assertEquals("link=retry calls=off texts=off before_unlock=no helper=shizuku_off", BootLog.lines.last())
        BootLog.link(State.retry, calls = false, texts = false, beforeUnlock = false, wall = t0)
        assertEquals("link=retry calls=off texts=off before_unlock=no", BootLog.lines.last())
    }
}
