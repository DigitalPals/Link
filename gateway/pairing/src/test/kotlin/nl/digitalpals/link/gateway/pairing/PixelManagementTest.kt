package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.os.Looper
import java.time.Duration
import java.util.concurrent.Executor
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.PairingStore
import nl.digitalpals.link.gateway.PrivateStorage
import nl.digitalpals.link.gateway.RecoverySetting
import nl.digitalpals.link.gateway.contract.Management
import nl.digitalpals.link.gateway.contract.PowerState
import nl.digitalpals.link.gateway.contract.SettingState
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PixelManagementTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val pair = Fixtures.pairing()
    private val store = PairingStore(object : PrivateStorage {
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
    private val wanted = Management("0123456789abcdef", silent = false, screen = false, media = true)
    private var busy = false
    private var root = true
    private var opens = 0
    private var media = 21
    private val access = object : SettingsAccess {
        override fun open(retry: Boolean): Boolean { opens++; return root }
        override fun close() = Unit
        override fun read(field: String) = media
        override fun write(field: String, value: Int): Boolean {
            assertEquals("media", field)
            media = value
            return true
        }
    }

    private fun controller(executor: Executor = Executor { it.run() }) =
        PixelManagement(app, store, null, { busy }, executor, access, Fixtures.reference) {}

    @Before fun paired() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        store.write(pair, first = true)
        store.recovery(RecoverySetting.rootAudio, true)
    }

    @Test fun noRootRequestUntilLocalConsentAndIdleThenRestoreEvenWithoutCallsOrServer() {
        val control = controller()
        control.accept(wanted, pair)
        assertEquals(0, opens)
        assertFalse(control.view().allowed)
        control.consent(true)
        busy = true
        control.accept(wanted, pair)
        assertEquals(0, opens)
        assertEquals(SettingState.pending, control.report(wanted, PowerWatch(), false).media)
        busy = false
        control.accept(wanted, pair)
        assertEquals(0, media)
        val power = PowerWatch(BatteryReading(true, ChargeStatus.full, 100, 463), alerts = setOf(PowerAlert.hot))
        val report = control.report(wanted, power, true)
        assertEquals(SettingState.applied, report.media)
        assertEquals(SettingState.off, report.screen)
        assertEquals(463, report.temperature)
        assertEquals(PowerState.hot, report.power)
        val missing = control.report(wanted, power.copy(missing = true), false)
        assertEquals(PowerState.unknown, missing.power)
        assertNull(missing.temperature)
        assertTrue(report.standby && report.consent && report.root)
        val restarted = controller()
        assertTrue(restarted.view().allowed)
        root = false
        restarted.consent(false)
        assertTrue(restarted.view().restoring && restarted.view().failed)
        root = true
        controller().recover()
        assertEquals(21, media)
        assertFalse(controller().view().allowed)
    }

    @Test fun anotherProfileNeverOpensTheSettingsBridgeEvenWithKeptConsentAndBackup() {
        controller().apply {
            consent(true)
            accept(wanted, pair)
        }
        assertEquals(0, media)
        val before = opens
        val other = PixelManagement(app, store, null, { busy }, { it.run() }, access, Fixtures.candidate) {}
        assertFalse(other.view().allowed)
        assertEquals(Control.noConsent, other.control())
        other.consent(true)
        other.accept(wanted, pair)
        other.choose(mapOf(Profile.media to false)) { assertEquals(SwitchChange.NotAllowed, it) }
        other.recover()
        other.consent(false)
        assertEquals(SettingState.unavailable, other.report(wanted, PowerWatch(), false).media)
        assertEquals(before, opens)
        assertEquals(0, media)
    }

    private fun upgraded() = PixelManagement(app, store, null, { busy },
        { throw AssertionError("queued settings work on Android 18") }, access, Fixtures.upgradedPixel) {
        fail("triggered another poll on Android 18")
    }

    @Test fun android18SuspendsChoicesWithoutErasingThemOrApplyingRemoteChanges() {
        val supported = controller()
        supported.consent(true)
        val off = wanted.copy(media = false)
        supported.accept(off, pair)
        supported.chosen(mapOf(Profile.media to true))
        assertEquals(0, media)
        val before = opens
        val saved = Device.prefs(app, "pixel_management").all
        val backup = Backup(mapOf("media" to 21), complete = true)
        repeat(2) {
            val control = upgraded()
            control.recover()
            control.consent(true)
            control.consent(false)
            control.accept(off.copy(revision = "1123456789abcdef", reapply = true), pair)
            assertEquals(SwitchChange.NotAllowed, control.chosen(mapOf(Profile.media to false)))
            assertEquals(Control.noConsent, control.control())
            assertEquals(ManagementView(restoreBlocked = true), control.view())
            val report = control.report(off, PowerWatch(), false)
            assertFalse(report.consent)
            assertEquals(SettingState.unavailable, report.media)
            assertEquals(SettingState.unavailable, control.switches()[Profile.media])
            assertEquals(SettingState.off, report.screen)
            assertEquals(SettingState.off, control.switches()[Profile.screen])
            assertEquals(saved, Device.prefs(app, "pixel_management").all)
            assertEquals(backup, AndroidBackups(app).read(Profile.media))
        }
        assertEquals(before, opens)
        assertEquals(0, media)
        // Back on the reviewed release the box's newer choice still wins and a local restore works.
        val reviewed = controller()
        reviewed.accept(off, pair)
        assertEquals(SettingState.applied, reviewed.switches()[Profile.media])
        reviewed.consent(false)
        assertEquals(21, media)
        assertNull(AndroidBackups(app).read(Profile.media))
    }

    @Test fun android18NeverRetriesAPartialRestoreEvenAfterUnpairing() {
        controller().consent(true)
        val backup = Backup(mapOf("media" to 18), complete = false)
        AndroidBackups(app).save(Profile.media, backup)
        media = 0
        val control = upgraded()
        control.recover()
        store.erase()
        control.recover()
        assertFalse(Device.prefs(app, "pixel_management").contains("owner"))
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2))
            val restarted = upgraded()
            restarted.recover()
            assertEquals(ManagementView(restoreBlocked = true), restarted.view())
            assertEquals(SettingState.unavailable, restarted.report(wanted.copy(media = false), PowerWatch(), false).media)
            assertEquals(SettingState.unavailable, restarted.switches()[Profile.media])
            assertEquals(backup, AndroidBackups(app).read(Profile.media))
        }
        assertEquals(0, opens)
        assertEquals(0, media)
        controller().recover()
        assertEquals(18, media)
    }

    @Test fun android18StillHonoursWithdrawalOfRootConsent() {
        val supported = controller()
        supported.consent(true)
        supported.accept(wanted, pair)
        store.recovery(RecoverySetting.rootAudio, false)
        upgraded().recover()
        store.recovery(RecoverySetting.rootAudio, true)
        assertFalse(controller().view().allowed)
        assertTrue(upgraded().view().restoreBlocked)
        assertEquals(Backup(mapOf("media" to 21), complete = true), AndroidBackups(app).read(Profile.media))
        assertEquals(0, media)
    }

    @Test fun manualDriftIsReportedUntilAnExplicitReapply() {
        val control = controller()
        control.consent(true)
        control.accept(wanted, pair)
        media = 9
        val afterBoot = controller()
        afterBoot.accept(wanted, pair)
        assertEquals(9, media)
        assertTrue(afterBoot.view().changed)
        val other = wanted.copy(revision = "1123456789abcdef")
        // Toggling another setting on and off while offline also rotates the
        // revision. It is not consent to overwrite the manual change.
        afterBoot.accept(other, pair)
        assertEquals(9, media)
        val again = wanted.copy(revision = "2123456789abcdef", reapply = true)
        afterBoot.accept(again, pair)
        assertEquals(0, media)
        media = 15
        controller().accept(again, pair)
        assertEquals(15, media)
        afterBoot.accept(again.copy(revision = "3123456789abcdef"), pair)
        assertEquals(0, media)
        store.erase()
        afterBoot.recover()
        assertEquals(15, media)
        assertFalse(afterBoot.view().allowed)
    }

    @Test fun unpairingDuringACallFinishesRestoreWithoutAnotherPoll() {
        val control = controller()
        control.consent(true)
        control.accept(wanted, pair)
        busy = true
        store.erase()
        control.recover()
        assertTrue(control.view().restoring)
        assertEquals(0, media)
        busy = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertEquals(21, media)
        assertFalse(control.view().restoring)
    }

    @Test fun staleChecksAfterDisconnectAndLostRootNeverClaimSuccess() {
        val control = controller()
        control.consent(true)
        control.accept(wanted, pair)
        root = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2))
        val stale = control.report(wanted, PowerWatch(), false)
        assertEquals(SettingState.pending, stale.media)
        assertFalse(stale.root)
        control.accept(wanted, pair)
        assertEquals(SettingState.unavailable, control.report(wanted, PowerWatch(), false).media)
        root = true
        control.consent(false)
        assertEquals(21, media)
    }

    @Test fun localRestoreCancelsAnAlreadyQueuedApply() {
        val queue = mutableListOf<Runnable>()
        val control = controller { queue += it }
        control.consent(true)
        control.accept(wanted, pair)
        control.consent(false)
        queue.forEach { it.run() }
        assertEquals(0, opens)
        assertFalse(control.view().allowed)
        assertEquals(21, media)
    }

    @Test fun failedRestoreDoesNotStartAnotherPollForEveryRefusal() {
        val control = controller()
        control.consent(true)
        val backups = AndroidBackups(app)
        backups.save(Profile.media, Backup(mapOf("media" to 12), complete = false))
        root = false
        repeat(5) {
            control.accept(wanted, pair)
            control.recover()
        }
        assertEquals(1, opens)
        assertEquals(SettingState.unavailable, control.report(wanted, PowerWatch(), false).media)
        // If Link goes away, a later check can still finish the interrupted restore.
        root = true
        media = 0
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        control.recover()
        assertEquals(12, media)
        assertNull(backups.read(Profile.media))
    }

    @Test fun lossOfPhonePermissionDefersOfflineRestoreWithoutOpeningRoot() {
        val control = controller()
        control.consent(true)
        control.accept(wanted, pair)
        assertEquals(0, media)
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        control.consent(false)
        assertEquals(1, opens)
        assertTrue(control.view().restoring)
        assertTrue(control.view().failed)
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        control.recover()
        assertEquals(21, media)
        assertFalse(control.view().restoring)
    }

    @Test fun changedSimRevokesConsentAndPreviousSettingsReturnBeforeAnotherPairing() {
        val control = controller()
        control.consent(true)
        control.accept(wanted, pair)
        assertEquals(0, media)
        store.invalidate(pair)
        control.recover()
        assertEquals(21, media)
        assertFalse(control.view().allowed)
        store.erase()
        store.write(pair, first = true)
        val restarted = controller()
        restarted.accept(wanted, pair)
        assertEquals(21, media)
        assertFalse(restarted.view().allowed)
    }

    @Test fun queuedWorkFromAnEndedPairingCannotTouchThePixel() {
        val queue = mutableListOf<Runnable>()
        val control = controller { queue += it }
        control.consent(true)
        control.accept(wanted, pair)
        store.erase()
        queue.forEach { it.run() }
        assertEquals(0, opens)
        assertEquals(21, media)
        assertFalse(control.view().allowed)
    }

    private fun PixelManagement.chosen(change: Map<Profile, Boolean>): SwitchChange {
        var result: SwitchChange? = null
        choose(change) { result = it }
        return checkNotNull(result)
    }

    @Test fun theWhombatBoxsChangeWinsUntilLinkChangesThatSwitch() {
        val control = controller()
        control.consent(true)
        control.accept(wanted, pair)
        assertEquals(0, media)
        // The box turns media muting off: the backup comes back at once.
        val off = control.chosen(mapOf(Profile.media to false)) as SwitchChange.Applied
        assertEquals(SettingState.off, off.states?.get(Profile.media))
        assertEquals(21, media)
        // Link repeats its choice in every challenge: not a change. The box's stays, also after a restart.
        control.accept(wanted, pair)
        controller().accept(wanted, pair)
        assertEquals(21, media)
        val report = control.report(wanted, PowerWatch(), false)
        assertEquals(wanted.revision, report.revision)
        assertEquals(SettingState.off, report.media)
        assertEquals(SettingState.off, control.switches()[Profile.media])
        // Link changes media (off, then on again): Link's newest choice wins.
        control.accept(wanted.copy(revision = "1123456789abcdef", media = false), pair)
        assertEquals(21, media)
        control.accept(wanted.copy(revision = "2123456789abcdef"), pair)
        assertEquals(0, media)
        assertEquals(SettingState.applied, control.switches()[Profile.media])
    }

    @Test fun linksApplyAgainBeatsTheBoxOnce() {
        val control = controller()
        control.consent(true)
        control.accept(wanted, pair)
        control.chosen(mapOf(Profile.media to false))
        assertEquals(21, media)
        val again = wanted.copy(revision = "1123456789abcdef", reapply = true)
        control.accept(again, pair)
        assertEquals(0, media)
        // The box changes it after that; the same Apply again repeated is no new change.
        control.chosen(mapOf(Profile.media to false))
        assertEquals(21, media)
        control.accept(again, pair)
        assertEquals(21, media)
    }

    @Test fun theBoxNeverOverwritesTheOwnersOwnChange() {
        val control = controller()
        control.consent(true)
        // Without a challenge from Link this process: the box's switch, and the others as they are.
        val on = control.chosen(mapOf(Profile.media to true)) as SwitchChange.Applied
        assertTrue(on.opened)
        assertEquals(SettingState.applied, on.states?.get(Profile.media))
        assertEquals(SettingState.off, on.states?.get(Profile.silent))
        assertEquals(0, media)
        media = 9
        val again = control.chosen(mapOf(Profile.media to true)) as SwitchChange.Applied
        assertEquals(SettingState.changed, again.states?.get(Profile.media))
        assertEquals(9, media)
        assertTrue(control.view().changed)
    }

    @Test fun theBoxNeedsTheSameLocalConsentAndRoot() {
        val control = controller()
        assertEquals(Control.noConsent, control.control())
        assertEquals(SwitchChange.NotAllowed, control.chosen(mapOf(Profile.media to true)))
        control.consent(true)
        assertEquals(Control.allowed, control.control())
        store.recovery(RecoverySetting.rootAudio, false)
        assertEquals(Control.noRoot, control.control())
        assertEquals(SwitchChange.NoRoot, control.chosen(mapOf(Profile.media to true)))
        store.recovery(RecoverySetting.rootAudio, true)
        // No settings helper in this app: no root.
        assertEquals(Control.noRoot, PixelManagement(app, store, null, { busy }, { it.run() }, null, Fixtures.reference) {}.control())
        // Consent belongs to this pairing: a changed SIM ends it.
        store.invalidate(pair)
        assertEquals(Control.noConsent, control.control())
        assertEquals(0, opens)
        assertEquals(21, media)
    }

    @Test fun withoutLinkWhatIsInForceIsStillChecked() {
        val control = controller()
        control.consent(true)
        control.accept(wanted, pair)
        assertEquals(SettingState.applied, control.switches()[Profile.media])
        media = 9
        // Link goes away: a minute on, recover looks again by itself and finds the owner's change.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2))
        control.recover()
        assertEquals(9, media)
        assertEquals(SettingState.changed, control.switches()[Profile.media])
        // Link's own report still carries Link's revision.
        assertEquals(wanted.revision, control.report(wanted, PowerWatch(), false).revision)
    }
}
