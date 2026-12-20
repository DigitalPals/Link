package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.UserManager
import android.provider.Telephony
import android.security.keystore.KeyProperties
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.KeptPairing
import nl.digitalpals.link.gateway.Pairing
import nl.digitalpals.link.gateway.PairingStore
import nl.digitalpals.link.gateway.PrivateStorage
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.SmsJournal
import nl.digitalpals.link.gateway.State
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSubscriptionManager

/** Design 5: what lives where, and that a locked screen pauses nothing once the Pixel was unlocked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DirectBootTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val user get() = shadowOf(checkNotNull(app.getSystemService(UserManager::class.java)))
    private val lock get() = shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java)))

    /** Android Keystore isn't in Robolectric: the same contract in memory. */
    private class Memory : PrivateStorage {
        var key: SecretKey? = null
        var data: ByteArray? = null
        override fun read(): ByteArray? = data.also { check(it != null || key == null) }
        override fun key(create: Boolean): SecretKey? {
            if (create && key == null) key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            return key
        }
        override fun replace(bytes: ByteArray) { data = bytes }
        override fun erase() { key = null; data = null }
    }

    @After fun reset() {
        SmsRuntime.use(null, null)
        user.setUserUnlocked(true)
        lock.setIsDeviceLocked(false)
        lock.setKeyguardLocked(false)
        AndroidSettings(app).write(RecoveryOptions())
        Notices.remember(app, false)
    }

    @Test fun thePairingIsDeviceProtectedUnderAKeyThatWorksFromBoot() {
        val pairing = AndroidStorage.pairing(app)
        val de = app.createDeviceProtectedStorageContext().dataDir.canonicalFile
        assertTrue(pairing.directory.canonicalPath.startsWith(de.path))
        // The texts stay credential-protected; the old records were too.
        for (credential in listOf(AndroidStorage.texts(app), AndroidStorage.keptTexts(app), AndroidStorage.keptPairing(app))) {
            assertFalse(credential.directory.canonicalPath.startsWith(de.path))
            assertTrue(credential.directory.canonicalPath.startsWith(app.dataDir.canonicalPath))
        }
        // No unlocked-device or user-authentication requirement, for every key created from 0.10.0.
        val spec = AndroidStorage.spec("link.gateway.pairing.v2")
        assertFalse(spec.isUnlockedDeviceRequired)
        assertFalse(spec.isUserAuthenticationRequired)
        assertEquals(256, spec.keySize)
        assertArrayEquals(arrayOf(KeyProperties.BLOCK_MODE_GCM), spec.blockModes)
        assertTrue(spec.isRandomizedEncryptionRequired)
        // The old keys are never created again: they only move.
        assertThrows(IllegalStateException::class.java) { AndroidStorage.keptPairing(app).key(create = true) }
    }

    @Test fun deviceProtectedStorageHoldsNoTextNumberOrKey() {
        val progress = Progress(app)
        AndroidSettings(app).write(RecoveryOptions(automatic = true, rootAudio = true))
        progress.mark(Step.root)
        progress.endTest(TestEnd.skipped)
        Notices.remember(app, true)
        SmsRuntime.health(app).saveFailed(Fixtures.wall)
        try {
            val de = app.createDeviceProtectedStorageContext().dataDir
            val written = de.walkTopDown().filter(File::isFile).joinToString("\n") { it.readText() }
            assertTrue(written.contains("start_by_itself"))
            for (secret in listOf(Fixtures.NUMBER, Fixtures.MESSAGE, Fixtures.ADDRESS, Fixtures.INVITATION, Fixtures.CODE)) {
                assertFalse(secret, written.contains(secret))
            }
        } finally {
            SmsRuntime.health(app).dismiss()
            progress.pairingEnded()
            progress.mark(Step.root, false)
        }
    }

    @Test fun choicesAndProgressAreThisPixelsAndOutliveAPairing() {
        val settings = AndroidSettings(app)
        assertEquals(RecoveryOptions(), settings.read())
        settings.write(RecoveryOptions(automatic = true))
        assertEquals(RecoveryOptions(automatic = true), AndroidSettings(app).read())
        val progress = Progress(app)
        assertEquals(Step.root, progress.next())
        for (step in listOf(Step.root, Step.permissions, Step.battery, Step.startByItself, Step.simAndWifi, Step.scan)) progress.mark(step)
        assertEquals(Step.test, progress.next())
        progress.endTest(TestEnd.skipped)
        assertNull(progress.next())
        // The pairing ended: its three steps start again; the Pixel's four stay.
        progress.pairingEnded()
        assertEquals(Step.simAndWifi, Progress(app).next())
        assertEquals(TestEnd.none, Progress(app).test())
        assertEquals(setOf(Step.root, Step.permissions, Step.battery, Step.startByItself), Progress(app).done())
        for (step in Step.entries) progress.mark(step, false)
    }

    @Test fun beforeTheFirstUnlockTheJournalIsNeverOpenedAndAnEndedPairingErasesItsTextsAtTheUnlock() {
        val pairing = Memory()
        val texts = Memory()
        // The same erase hook as SmsRuntime.pairing's, over memory instead of Android Keystore.
        val store = PairingStore(pairing, AndroidSettings(app)) { SmsRuntime.eraseTexts(app) }
        store.write(Fixtures.pairing(), first = true)
        val journal = SmsJournal(texts)
        journal.configure(Fixtures.pairing(), true)
        SmsRuntime.use(store, journal)
        user.setUserUnlocked(false)
        assertThrows(IllegalStateException::class.java) { SmsRuntime.journal(app) }
        // Link ended the pairing before anyone unlocked: the texts wait for the unlock, then go.
        store.erase()
        assertNotNull(texts.data)
        user.setUserUnlocked(true)
        SmsRuntime.journal(app)
        assertNull(texts.data)
        assertNull(texts.key)
    }

    // SMS-DELIVER, made-up sender and timestamp, UCS-2 user data.
    private fun pdu(text: String): ByteArray {
        val units = ByteBuffer.allocate(2 * text.length)
        for (unit in text) units.putChar(unit)
        val data = units.array()
        return byteArrayOf(0, 0, 4, 0x81.toByte(), 0x21, 0x43, 0, 8,
            0x62, 0x21, 0x21, 0x21, 0, 0, 0, data.size.toByte()) + data
    }

    @Test fun aLockedScreenNoLongerStopsSavingAReceivedText() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE, Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING, true)
        val phone = checkNotNull(app.getSystemService(TelephonyManager::class.java))
        shadowOf(phone).setIsSmsCapable(true)
        shadowOf(phone).setTelephonyManagerForSubscriptionId(7, phone)
        val subs = shadowOf(checkNotNull(app.getSystemService(SubscriptionManager::class.java)))
        subs.setActiveSubscriptionInfos(ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder()
            .setId(7).setSimSlotIndex(0).buildSubscriptionInfo())
        SubscriptionCache.forContext(app).clear()
        val store = PairingStore(Memory(), AndroidSettings(app))
        store.write(Fixtures.pairing(), first = true)
        val journal = SmsJournal(Memory())
        journal.configure(Fixtures.pairing(), true)
        SmsRuntime.use(store, journal)
        SmsRuntime.health(app).dismiss()
        Notices.remember(app, true)
        // Unlocked once, screen locked now: the text is saved for Link as usual.
        user.setUserUnlocked(true)
        lock.setIsDeviceLocked(true)
        val text = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
            .putExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, 7)
            .putExtra("format", "3gpp")
            .putExtra("pdus", arrayOf(pdu("made-up")) as java.io.Serializable)
        IncomingSmsReceiver().onReceive(app, text)
        SmsRuntime.receipts.submit {}.get(5, TimeUnit.SECONDS)
        assertTrue(journal.waiting(Fixtures.pairing()))
        assertNull(SmsRuntime.health(app).snapshot().saveFailedAt)
        // Android holds texts until the first unlock. Should one arrive anyway, it warns and opens nothing.
        user.setUserUnlocked(false)
        IncomingSmsReceiver().onReceive(app, text)
        SmsRuntime.receipts.submit {}.get(5, TimeUnit.SECONDS)
        assertNotNull(SmsRuntime.health(app).snapshot().saveFailedAt)
        SmsRuntime.health(app).dismiss()
    }

    private fun launch() = Robolectric.buildActivity(PairingActivity::class.java,
        Intent(app, PairingActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        .create().start()

    private fun saved(pair: Pairing? = Fixtures.pairing(), automatic: Boolean = true): Memory {
        val disk = Memory()
        val settings = AndroidSettings(app)
        settings.write(RecoveryOptions(automatic = automatic))
        val store = PairingStore(disk, settings)
        if (pair != null) store.write(pair, first = true)
        SmsRuntime.use(store, SmsJournal(Memory()))
        Notices.remember(app, pair != null)
        user.setUserUnlocked(true)
        lock.setKeyguardLocked(true)
        lock.setIsDeviceLocked(true)
        return disk
    }

    /** Hold the local recovery check until Android has already stopped and destroyed the activity. */
    private fun briefLaunch(replaced: Boolean = false) {
        val stopped = CountDownLatch(1)
        val gate = SmsRuntime.receipts.submit { check(stopped.await(10, TimeUnit.SECONDS)) }
        try {
            val activity = launch()
            assertFalse(GatewayLoop.visible())
            if (replaced) AfterUnlock().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            activity.resume()
            assertFalse(GatewayLoop.visible())
            activity.pause().stop().destroy()
        } finally { stopped.countDown() }
        gate.get(5, TimeUnit.SECONDS)
        SmsRuntime.receipts.submit {}.get(5, TimeUnit.SECONDS)
    }

    @Test fun aLockedLauncherStartRecoversEvenWhenStoppedBeforeTheFirstPoll() {
        saved()
        briefLaunch()
        app.expectRecoveryStart(BootLog.Trigger.screen)
    }

    @Test fun replacementMustRecoverEvenWhileTheScreenIsAttached() {
        saved()
        lock.setKeyguardLocked(false)
        lock.setIsDeviceLocked(false)
        val activity = launch()
        assertTrue(GatewayLoop.visible())
        AfterUnlock().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        activity.stop().destroy()
        SmsRuntime.receipts.submit {}.get(5, TimeUnit.SECONDS)
        app.expectRecoveryStart(BootLog.Trigger.replaced)
    }

    @Test fun replacementAndLockedLauncherTogetherAskForOneServiceBeforeItAttaches() {
        saved()
        briefLaunch(replaced = true)
        app.expectRecoveryStart(BootLog.Trigger.screen)
        // The broadcast can also arrive first.
        AfterUnlock().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        briefLaunch()
        app.expectRecoveryStart(BootLog.Trigger.replaced)
    }

    @Test fun aLockedLaunchLeavesARunningServiceAlone() {
        saved()
        val controller = Robolectric.buildService(RecoveryService::class.java).create()
        try {
            controller.get().onStartCommand(null, 0, 1)
            assertTrue(RecoveryService.running)
            briefLaunch(replaced = true)
            assertNull(shadowOf(app).nextStartedService)
            assertFalse(shadowOf(controller.get()).isStoppedBySelf)
        } finally { controller.destroy() }
    }

    @Test fun aLaunchThatDoesResumeAfterUnlockShowsTheScreen() {
        saved(automatic = false)
        val activity = launch()
        assertFalse(GatewayLoop.visible())
        lock.setKeyguardLocked(false)
        lock.setIsDeviceLocked(false)
        activity.resume()
        assertTrue(GatewayLoop.visible())
        activity.pause().stop().destroy()
        SmsRuntime.receipts.submit {}.get(5, TimeUnit.SECONDS)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun aLockedLaunchRespectsManualAndUnusablePairings() {
        saved(automatic = false)
        briefLaunch()
        assertNull(shadowOf(app).nextStartedService)
        for (pair in listOf(null, Fixtures.pairing(pending = true), Fixtures.pairing().invalidated())) {
            saved(pair)
            briefLaunch()
            assertNull(shadowOf(app).nextStartedService)
        }
        saved().data = byteArrayOf(1)
        briefLaunch()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun aLockedLaunchCanRecoverWhombatAloneOnlyWithStartByItself() {
        AndroidWhombatMarks(app).setOn(true)
        try {
            saved(null, automatic = false)
            briefLaunch()
            assertNull(shadowOf(app).nextStartedService)
            saved(null)
            briefLaunch()
            app.expectRecoveryStart(BootLog.Trigger.screen)
        } finally { AndroidWhombatMarks(app).setOn(false) }
    }

    @Test fun theUpdateFrom094StartsByItselfWithTheChoiceItsPairingCarried() {
        // A record as 0.9.4 wrote it, with automatic recovery on; this Pixel has no choices saved yet.
        val p = Fixtures.pairing()
        val json = """{"host":"${p.host}","port":${p.port},"pin":"${p.pin}","claim":{"credential":"${p.claim.credential}",""" +
            """"binding":"${p.claim.binding}"},"subscription":7,"pending":false,"changed":false,""" +
            """"recovery":{"automatic":true,"rootAudio":true}}"""
        val old = Memory()
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, old.key(true))
        cipher.updateAAD("Link Gateway pairing v1".encodeToByteArray())
        old.replace(cipher.iv + cipher.doFinal(json.encodeToByteArray()))
        val store = PairingStore(Memory(), AndroidSettings(app), KeptPairing(old, { true }, { true }))
        assertEquals(RecoveryOptions(), AndroidSettings(app).read())
        // MY_PACKAGE_REPLACED: reading the pairing moves it and carries its choices before the decision.
        AfterUnlock().handle(app, replaced = true) { store.read() }
        app.expectRecoveryStart(BootLog.Trigger.replaced)
        assertEquals(RecoveryOptions(automatic = true, rootAudio = true), AndroidSettings(app).read())
        assertNull(old.data)
        // The same on the locked boot that follows: the moved pairing and the carried choice, before any unlock.
        user.setUserUnlocked(false)
        StartAtBoot().handle(app) { store.read() }
        app.expectRecoveryStart(BootLog.Trigger.locked_boot)
    }

    @Test fun theStartUpLogUsesFixedWordsAndRepeatsAfterEachStart() {
        // The log keeps its last 20 lines for the whole test run: start from none, whatever ran before.
        BootLog.lines.clear()
        BootLog.started(BootLog.Trigger.locked_boot, beforeUnlock = true)
        assertEquals("started trigger=locked_boot before_unlock=yes", BootLog.lines.last())
        BootLog.link(State.paired, calls = true, texts = false, beforeUnlock = true, now = 1_000)
        assertEquals("link=paired calls=eligible texts=needs_unlock before_unlock=yes", BootLog.lines.last())
        val count = BootLog.lines.size
        BootLog.link(State.paired, calls = true, texts = false, beforeUnlock = true, now = 2_000)
        assertEquals(count, BootLog.lines.size)
        // Ten minutes on, the same line again, so a full log never loses it.
        BootLog.link(State.paired, calls = true, texts = false, beforeUnlock = true, now = 1_000 + 10 * 60_000)
        assertEquals(count + 1, BootLog.lines.size)
        BootLog.link(State.paired, calls = true, texts = true, beforeUnlock = false, now = 700_000)
        assertEquals("link=paired calls=eligible texts=eligible before_unlock=no", BootLog.lines.last())
        BootLog.link(State.retry, calls = false, texts = false, beforeUnlock = false, now = 700_001)
        assertEquals("link=retry calls=off texts=off before_unlock=no", BootLog.lines.last())
        BootLog.started(BootLog.Trigger.screen, beforeUnlock = false)
        BootLog.link(State.retry, calls = false, texts = false, beforeUnlock = false, now = 700_002)
        assertEquals("link=retry calls=off texts=off before_unlock=no", BootLog.lines.last())
        assertEquals("started trigger=screen before_unlock=no", BootLog.lines[BootLog.lines.size - 2])
    }
}
