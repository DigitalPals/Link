package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.BatteryManager
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import java.util.Base64
import nl.digitalpals.link.gateway.*
import nl.digitalpals.link.gateway.contract.Claim
import nl.digitalpals.link.gateway.contract.Charge
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Robolectric records the request without delivering it. Consume its trigger before simulating a new start. */
internal fun Application.expectRecoveryStart(why: BootLog.Trigger) {
    assertEquals(RecoveryService::class.java.name, shadowOf(this).nextStartedService?.component?.className)
    assertNull(shadowOf(this).nextStartedService)
    assertEquals(why, RecoveryService.takeTrigger())
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidRecoveryTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private fun board(facts: Facts) = Dashboard(facts, app.resources)
    private fun token(value: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { value.toByte() })
    private fun pairing() = Pairing("192.168.10.2", 8443, token(1), Claim(token(2), token(3)), 7, false, false)
    private fun startByItself(on: Boolean) = AndroidSettings(app).write(RecoveryOptions(automatic = on))

    @Test fun batteryAndRecentTextHealthMustBothBeKnown() {
        val evidence = PixelEvidence(app)
        val health = SmsRuntime.health(app)
        val battery = Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_PRESENT, true)
            .putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC)
            .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
            .putExtra(BatteryManager.EXTRA_SCALE, 200)
            .putExtra(BatteryManager.EXTRA_LEVEL, 146)
        shadowOf(checkNotNull(app.getSystemService(UserManager::class.java))).setUserUnlocked(true)
        shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java))).setIsDeviceLocked(false)
        fun read() = evidence.observation(true, battery)
        try {
            assertNull(read())
            battery.putExtra(BatteryManager.EXTRA_TEMPERATURE, 325)
            health.saveFailed(100)
            health.record(SmsOutcome.exchanged, SystemClock.elapsedRealtime())
            val observation = checkNotNull(read())
            assertEquals(73, observation.percent)
            assertEquals(325, observation.deciC)
            assertEquals(Charge.charging, observation.charge)
            assertTrue(observation.exchanged)
            assertFalse(observation.saved)
            health.record(SmsOutcome.exchanged, SystemClock.elapsedRealtime() - 30_000)
            battery.putExtra(BatteryManager.EXTRA_PLUGGED, 0)
            assertFalse(checkNotNull(read()).exchanged)
            assertEquals(Charge.unplugged, checkNotNull(read()).charge)
            battery.putExtra(BatteryManager.EXTRA_LEVEL, 201)
            assertNull(read())
        } finally {
            health.dismiss()
            health.reset()
        }
    }

    /** Every report carries Android's versionName for this package (PixelGateway checks its form). */
    @Test fun reportedVersionIsThisPackagesVersionName() {
        val info = shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName)
        info.versionName = "0.9.4"
        assertEquals("0.9.4", PixelEvidence(app).appVersion())
        info.versionName = "0.9.4-dev"
        assertEquals("0.9.4-dev", PixelEvidence(app).appVersion())
    }

    @Test fun aLockedScreenPausesNothingAndOnlyTheFirstUnlockOpensTexts() {
        val user = shadowOf(checkNotNull(app.getSystemService(UserManager::class.java)))
        val lock = shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java)))
        val evidence = PixelEvidence(app)
        user.setUserUnlocked(false)
        lock.setIsDeviceLocked(true)
        // Before the first unlock: texts wait; the SIM and network are checked as usual.
        assertFalse(evidence.unlocked())
        assertEquals(nl.digitalpals.link.gateway.contract.Signal.needs_unlock, evidence.smsAccess(7).signal())
        assertNotEquals(nl.digitalpals.link.gateway.contract.Signal.needs_unlock, evidence.sampleSms(7).network)
        // After it, locking the screen again changes nothing.
        user.setUserUnlocked(true)
        for (locked in listOf(true, false)) {
            lock.setIsDeviceLocked(locked)
            assertTrue(evidence.unlocked())
            assertNotEquals(nl.digitalpals.link.gateway.contract.Signal.needs_unlock, evidence.smsAccess(7).signal())
        }
    }

    @Test fun startingNeedsStartByItselfAndAPairingThisPixelCanUse() {
        assertEquals(BootAction.manual, decide({ false }) { pairing() })
        assertEquals(BootAction.resume, decide({ true }) { pairing() })
        assertEquals(BootAction.pairAgain, decide({ true }) { pairing().invalidated() })
        assertEquals(BootAction.pending, decide({ true }) { Fixtures.pairing(pending = true) })
        assertEquals(BootAction.missing, decide({ true }) { null })
        assertEquals(BootAction.manual, decide({ true }) { error("key unavailable") })
        // Only a pairing kept from before 0.10.0 waits for the first unlock.
        assertEquals(BootAction.locked, decide({ true }) { throw PairingLocked() })
        // A pairing from the retired supervised trial is an ordinary one: Start by itself resumes it.
        assertEquals(BootAction.resume, decide({ true }) { Fixtures.trialPairing() })
        assertEquals(BootAction.manual, decide({ false }) { Fixtures.trialPairing() })
        AfterUnlock().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun lockedBootStartsTheServiceWithStartByItselfAndLogsIt() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
        try {
            Notices.remember(app, true)
            startByItself(true)
            StartAtBoot().handle(app) { pairing() }
            app.expectRecoveryStart(BootLog.Trigger.locked_boot)
            assertTrue(manager.allNotifications.isEmpty())
            // Off: today's restart notice, and nothing runs.
            startByItself(false)
            StartAtBoot().handle(app) { pairing() }
            assertNull(shadowOf(app).nextStartedService)
            assertEquals(app.getString(R.string.nt_restart),
                manager.allNotifications.single().extras.getCharSequence(Notification.EXTRA_TEXT))
            // A kept pairing that waits for the unlock: the restart notice, never the service.
            Notices.clear(app)
            startByItself(true)
            StartAtBoot().handle(app) { throw PairingLocked() }
            assertNull(shadowOf(app).nextStartedService)
            assertEquals(app.getString(R.string.nt_restart),
                manager.allNotifications.single().extras.getCharSequence(Notification.EXTRA_TEXT))
        } finally {
            startByItself(false)
            Notices.clear(app)
            Notices.remember(app, false)
        }
    }

    @Test fun aStickyRestartWithTheScreenLockedRunsAsUsualAndLogsWhoStartedIt() {
        val user = shadowOf(checkNotNull(app.getSystemService(UserManager::class.java)))
        shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java))).setIsDeviceLocked(true)
        for (unlocked in listOf(true, false)) {
            user.setUserUnlocked(unlocked)
            val controller = Robolectric.buildService(RecoveryService::class.java).create()
            try {
                val service = controller.get()
                assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
                assertEquals("started trigger=restarted before_unlock=${if (unlocked) "no" else "yes"}", BootLog.lines.last())
                val notice = shadowOf(service).lastForegroundNotification
                assertEquals(app.getString(R.string.nt_running), notice.extras.getString(Notification.EXTRA_TITLE))
                assertNotEquals(app.getString(R.string.nt_unlock), notice.extras.getCharSequence(Notification.EXTRA_TEXT))
                assertEquals(Notices.RUNNING, notice.channelId)
                assertTrue(notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
                assertNull(shadowOf(checkNotNull(notice.contentIntent)).savedIntent.extras)
                assertTrue(RecoveryService.running)
                shadowOf(Looper.getMainLooper()).idle()
            } finally { controller.destroy() }
            assertFalse(RecoveryService.running)
        }
        user.setUserUnlocked(true)
    }

    @Test fun backgroundRejectionLeavesAPairAgainReminderAfterTheServiceStops() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
        for (facts in listOf(
            Facts(state = State.rejected, saved = Saved.none),
            Facts(state = State.changed, saved = Saved.none),
            Facts(state = State.empty, saved = Saved.none, note = SetupNote.ended),
        )) {
            val controller = Robolectric.buildService(RecoveryService::class.java).create()
            val service = controller.get()
            service.report(Fixtures.paired().copy(recovery = RecoveryOptions(automatic = true)), visible = false)
            assertFalse(shadowOf(service).isStoppedBySelf)
            service.report(facts, visible = false)
            assertTrue(shadowOf(service).isStoppedBySelf)
            controller.destroy()
            val reminder = manager.allNotifications.single()
            assertEquals(app.getString(R.string.nt_pair_again), reminder.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertEquals(0, reminder.flags and Notification.FLAG_ONGOING_EVENT)
            val open = shadowOf(checkNotNull(reminder.contentIntent)).savedIntent
            assertEquals(Notices.OPEN_STATUS, open.action)
            assertNull(open.data)
            assertNull(open.extras)
            Notices.clear(app)
        }
    }

    @Test fun deliberateShutdownOrVisibleRejectionDoesNotPostAPairAgainReminder() {
        val manager = shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        fun stop(facts: Facts, visible: Boolean) {
            val controller = Robolectric.buildService(RecoveryService::class.java).create()
            controller.get().report(facts, visible)
            assertTrue(shadowOf(controller.get()).isStoppedBySelf)
            controller.destroy()
            assertTrue(manager.allNotifications.isEmpty())
        }
        stop(Fixtures.paired().copy(recovery = RecoveryOptions()), visible = false)
        stop(Facts(), visible = false)
        stop(Facts(state = State.rejected), visible = true)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        stop(Facts(state = State.rejected), visible = false)
    }

    @Test fun stoppedHelperOrMissingControlBlocksOnlyCalls() {
        val paired = Fixtures.paired()
        for (facts in listOf(paired.copy(helper = Helper.notRunning), paired.copy(control = false),
            paired.copy(rootBlocked = true), paired.copy(helper = Helper.refused))) {
            val dashboard = board(facts)
            assertFalse(dashboard.callsReady)
            assertTrue(dashboard.textsReady)
            assertTrue(dashboard.needs.isNotEmpty())
        }
        // Root is chosen in Setup now, so the item opens that step, not the restart guide.
        assertEquals(Act.rootAccess, board(paired.copy(rootBlocked = true)).needs.single().actions.single().act)
        assertTrue(board(paired).callsReady)
    }

    @Test fun staleGoodReportCannotOverrideWifiLockOrPermissionLoss() {
        val paired = Fixtures.paired()
        for (facts in listOf(paired.copy(wifi = Wifi.off), paired.copy(wifi = Wifi.notHome),
            paired.copy(saved = Saved.locked, state = State.needsUnlock),
            paired.copy(permissions = Fixtures.all.copy(phone = false)))) {
            assertFalse(board(facts).callsReady)
            assertFalse(board(facts).textsReady)
        }
        val calls = board(paired.copy(permissions = Fixtures.all.copy(texts = false)))
        assertTrue(calls.callsReady)
        assertFalse(calls.textsReady)
    }

    @Test fun unsavedWarningSurvivesProcessRestartAndSuccessfulSyncUntilDismissed() {
        var stored: Long? = null
        fun open() = TextHealth(stored) { stored = it }
        open().saveFailed(Fixtures.wall)
        val restarted = open()
        restarted.record(SmsOutcome.exchanged, 10_000)
        assertEquals(Fixtures.wall, restarted.snapshot().saveFailedAt)
        assertEquals(Focus.unsaved, board(Fixtures.paired().copy(text = restarted.snapshot())).needs.single().focus)
        restarted.reset()
        assertEquals(Focus.unsaved, board(Fixtures.setup().copy(text = restarted.snapshot())).needs.single().focus)
        restarted.dismiss()
        assertNull(open().snapshot().saveFailedAt)
    }

    @Test fun afterUnlockShowsHonestActionForEveryBootState() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
        val receiver = AfterUnlock()
        try {
            startByItself(true)
            // A kept pairing that still can't be read: keep the restart reminder.
            Notices.remember(app, true)
            receiver.handle(app) { throw PairingLocked() }
            assertNull(shadowOf(app).nextStartedService)
            assertEquals(app.getString(R.string.nt_restart),
                manager.allNotifications.single().extras.getCharSequence(Notification.EXTRA_TEXT))

            // Pairing already gone on disk: clear the stale flag and notification.
            receiver.handle(app) { null }
            assertFalse(Notices.pairingExists(app))
            assertTrue(manager.allNotifications.isEmpty())
            assertNull(shadowOf(app).nextStartedService)

            // SIM changed before reboot: ask to pair again, never say open to resume.
            Notices.remember(app, true)
            receiver.handle(app) { pairing().invalidated() }
            assertEquals(app.getString(R.string.nt_pair_again),
                manager.allNotifications.single().extras.getCharSequence(Notification.EXTRA_TEXT))
            assertNull(shadowOf(app).nextStartedService)

            // Incomplete pending setup: keep the restart reminder so the user is prompted to finish setup.
            Notices.restarted(app)
            receiver.handle(app) { Fixtures.pairing(pending = true) }
            assertEquals(app.getString(R.string.nt_restart),
                manager.allNotifications.single().extras.getCharSequence(Notification.EXTRA_TEXT))
            assertTrue(Notices.pairingExists(app))
            assertNull(shadowOf(app).nextStartedService)

            // Start by itself off, or damaged storage: tell the user to open Gateway.
            for ((on, source) in listOf<Pair<Boolean, () -> Pairing?>>(false to { pairing() }, true to { error("unreadable") })) {
                startByItself(on)
                receiver.handle(app, read = source)
                assertEquals(app.getString(R.string.nt_closed),
                    manager.allNotifications.single().extras.getCharSequence(Notification.EXTRA_TEXT))
                assertNull(shadowOf(app).nextStartedService)
            }

            // Start by itself on: start the foreground service, after a restart or an update.
            startByItself(true)
            receiver.handle(app) { pairing() }
            app.expectRecoveryStart(BootLog.Trigger.boot)
            receiver.handle(app, replaced = true) { pairing() }
            app.expectRecoveryStart(BootLog.Trigger.replaced)

            // Update while a kept pairing waits for the unlock: the paused reminder, not "restarted".
            Notices.clear(app)
            receiver.handle(app, replaced = true) { throw PairingLocked() }
            assertNull(shadowOf(app).nextStartedService)
            assertEquals(app.getString(R.string.nt_closed),
                manager.allNotifications.single().extras.getCharSequence(Notification.EXTRA_TEXT))

            // Update while pending does not claim a restart or start the service.
            Notices.clear(app)
            receiver.handle(app, replaced = true) { Fixtures.pairing(pending = true) }
            assertTrue(manager.allNotifications.isEmpty())
            assertNull(shadowOf(app).nextStartedService)

            // Unpaired device ignores MY_PACKAGE_REPLACED without starting anything.
            Notices.remember(app, false)
            receiver.onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            startByItself(false)
            Notices.clear(app)
            Notices.remember(app, false)
        }
    }

    @Test fun subscriptionCacheAvoidsRepeatedQueriesAndRefreshesOnChangeOrInvalidate() {
        shadowOf(checkNotNull(app.getSystemService(UserManager::class.java))).setUserUnlocked(true)
        shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java))).setIsDeviceLocked(false)
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        val subs = shadowOf(checkNotNull(app.getSystemService(android.telephony.SubscriptionManager::class.java)))
        val sim1 = org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder()
            .setId(7).setSimSlotIndex(0).buildSubscriptionInfo()
        val sim2 = org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder()
            .setId(9).setSimSlotIndex(1).buildSubscriptionInfo()
        subs.setActiveSubscriptionInfos(sim1)

        var now = 10_000L
        var queries = 0
        val cache = SubscriptionCache(app, { now }) { ctx ->
            queries++
            SubscriptionCache.queryActiveChoices(ctx)
        }
        val evidence = PixelEvidence(app, subscriptions = cache)

        // Repeated evaluations within the refresh window hit SubscriptionManager only once.
        repeat(10) {
            assertEquals(listOf(7), evidence.choices()?.map { it.subscription })
            now += 10_000L
        }
        assertEquals(1, queries)

        // ShadowSubscriptionManager.setActiveSubscriptionInfos dispatches OnSubscriptionsChangedListener,
        // so the cache immediately picks up the change on the next call.
        subs.setActiveSubscriptionInfos(sim1, sim2)
        assertEquals(listOf(7, 9), evidence.choices()?.map { it.subscription })
        assertEquals(2, queries)
        assertEquals(listOf(7, 9), evidence.choices()?.map { it.subscription })
        assertEquals(2, queries)

        // Explicit invalidate forces refresh on the next check.
        evidence.invalidateSubscriptions()
        assertEquals(listOf(7, 9), evidence.choices()?.map { it.subscription })
        assertEquals(3, queries)

        // Safety refresh after REFRESH_MILLIS.
        now += SubscriptionCache.REFRESH_MILLIS
        assertEquals(listOf(7, 9), evidence.choices()?.map { it.subscription })
        assertEquals(4, queries)

        // Revoking permission clears the cache and fails closed immediately.
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        assertNull(evidence.choices())
        assertEquals(4, queries)
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        assertEquals(listOf(7, 9), evidence.choices()?.map { it.subscription })
        assertEquals(5, queries)
        // A locked screen, or no unlock since the restart, keeps the SIMs readable: calls need them.
        val user = shadowOf(checkNotNull(app.getSystemService(UserManager::class.java)))
        shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java))).setIsDeviceLocked(true)
        user.setUserUnlocked(false)
        assertEquals(listOf(7, 9), evidence.choices()?.map { it.subscription })
        assertEquals(5, queries)
        user.setUserUnlocked(true)
        shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java))).setIsDeviceLocked(false)
    }

    /** A moment with no SIM listed (a radio restart) is read again within seconds, never kept for minutes. */
    @Test fun anEmptySubscriptionListUsesTheShortRefreshWindow() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        var now = 10_000L
        var queries = 0
        var listed = emptyList<Choice>()
        val cache = SubscriptionCache(app, { now }) {
            queries++
            listed
        }
        // The first look registers the change listener: a listed SIM is then kept for minutes.
        val evidence = PixelEvidence(app, subscriptions = cache)
        assertEquals(emptyList<Choice>(), evidence.choices())
        assertEquals(1, queries)
        // Within the short window the empty answer is reused, so a burst of lookups stays cheap.
        now += SubscriptionCache.FALLBACK_BURST_MILLIS - 1
        assertEquals(emptyList<Choice>(), evidence.choices())
        assertEquals(1, queries)
        // The SIM is listed again: a check two seconds later finds it.
        listed = listOf(Choice(7, 0))
        now += 1
        assertEquals(listOf(7), evidence.choices()?.map { it.subscription })
        assertEquals(2, queries)
        // Listed, it is kept for the long window again.
        now += SubscriptionCache.REFRESH_MILLIS - 1
        assertEquals(listOf(7), evidence.choices()?.map { it.subscription })
        assertEquals(2, queries)
        assertTrue(SubscriptionCache.FALLBACK_BURST_MILLIS < SubscriptionCache.REFRESH_MILLIS)
    }

    @Test fun aTextBeforeTheFirstUnlockWarnsOnlyWhenPaired() {
        // A locked screen after an unlock saves texts as usual: DirectBootTest.aLockedScreenNoLongerStopsSavingAReceivedText.
        val user = shadowOf(checkNotNull(app.getSystemService(UserManager::class.java)))
        user.setUserUnlocked(false)
        SmsRuntime.health(app).dismiss()
        try {
            // Unpaired before the first unlock: must not raise a false unsaved-text warning.
            Notices.remember(app, false)
            IncomingSmsReceiver().onReceive(app, Intent(android.provider.Telephony.Sms.Intents.SMS_RECEIVED_ACTION))
            SmsCallbackReceiver().onReceive(app, Intent("nl.digitalpals.link.gateway.SENT").setIdentifier("part-1"))
            SmsRuntime.receipts.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertNull(SmsRuntime.health(app).snapshot().saveFailedAt)

            // Paired before the first unlock: persist the unsaved-text warning without opening private storage.
            Notices.remember(app, true)
            IncomingSmsReceiver().onReceive(app, Intent(android.provider.Telephony.Sms.Intents.SMS_RECEIVED_ACTION))
            SmsRuntime.receipts.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertNotNull(SmsRuntime.health(app).snapshot().saveFailedAt)
        } finally {
            user.setUserUnlocked(true)
            SmsRuntime.health(app).dismiss()
            Notices.remember(app, false)
        }
    }

    @Test fun recoveryServiceNoticeTracksLockedOfflineAttentionAndReadyStates() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
        val controller = Robolectric.buildService(RecoveryService::class.java).create()
        try {
            val service = controller.get()
            val auto = Fixtures.paired().copy(recovery = RecoveryOptions(automatic = true))
            fun text() = shadowOf(service).lastForegroundNotification.extras.getCharSequence(Notification.EXTRA_TEXT)

            fun title() = shadowOf(service).lastForegroundNotification.extras.getCharSequence(Notification.EXTRA_TITLE)
            fun channel() = shadowOf(service).lastForegroundNotification.channelId

            // A pairing kept from 0.9.x can't be read before the first unlock.
            service.report(auto.copy(unlocked = false, state = State.needsUnlock, saved = Saved.locked), visible = false)
            assertEquals(app.getString(R.string.nt_unlock), text())
            assertFalse(shadowOf(service).isStoppedBySelf)

            service.report(Fixtures.offline().copy(recovery = RecoveryOptions(automatic = true)), visible = false)
            assertEquals(app.getString(R.string.nt_wait), text())
            assertEquals("running", channel())
            assertFalse(shadowOf(service).isStoppedBySelf)

            // Something needs the owner: its own title, on the channel that may make a sound.
            service.report(auto.copy(helper = Helper.notRunning, eligible = nl.digitalpals.link.gateway.contract.Routes(false, true)),
                visible = false)
            assertEquals(app.getString(R.string.nt_check), text())
            assertEquals(app.getString(R.string.nt_needs_you), title())
            assertEquals(Notices.CHANNEL, channel())
            assertFalse(shadowOf(service).isStoppedBySelf)

            service.report(auto, visible = false)
            assertEquals(app.getString(R.string.nt_working), text())
            assertEquals(app.getString(R.string.nt_running), title())
            assertEquals("running", channel())

            // Before the first unlock: calls with root, nothing yet with Shizuku, texts only when calls are off.
            service.report(auto.copy(unlocked = false), visible = false)
            assertEquals(app.getString(R.string.nt_before_unlock), text())
            service.report(auto.copy(unlocked = false, eligible = nl.digitalpals.link.gateway.contract.Routes.OFF), visible = false)
            assertEquals(app.getString(R.string.nt_before_unlock_shizuku), text())
            service.report(auto.copy(unlocked = false, requested = nl.digitalpals.link.gateway.contract.Routes(false, true),
                eligible = nl.digitalpals.link.gateway.contract.Routes.OFF), visible = false)
            assertEquals(app.getString(R.string.nt_before_unlock_texts), text())
            service.report(auto.copy(requested = nl.digitalpals.link.gateway.contract.Routes.OFF,
                eligible = nl.digitalpals.link.gateway.contract.Routes.OFF), visible = false)
            assertEquals(app.getString(R.string.nt_off_at_link), text())
            assertFalse(shadowOf(service).isStoppedBySelf)

            service.report(auto.copy(state = State.storageError, saved = Saved.unreadable), visible = false)
            assertTrue(shadowOf(service).isStoppedBySelf)
            controller.destroy()
            assertEquals(app.getString(R.string.nt_closed),
                manager.allNotifications.single().extras.getCharSequence(Notification.EXTRA_TEXT))
        } finally {
            Notices.clear(app)
        }
    }
}
