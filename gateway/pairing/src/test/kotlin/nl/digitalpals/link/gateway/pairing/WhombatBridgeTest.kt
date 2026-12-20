package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import java.security.KeyStoreException
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import nl.digitalpals.link.gateway.PairingStore
import nl.digitalpals.link.gateway.PrivateStorage
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.whombat.ActionOutcome
import nl.digitalpals.link.gateway.whombat.ActionStart
import nl.digitalpals.link.gateway.whombat.GuardState
import nl.digitalpals.link.gateway.whombat.PairingSecret
import nl.digitalpals.link.gateway.whombat.PhoneGuard
import nl.digitalpals.link.gateway.whombat.Readings
import nl.digitalpals.link.gateway.whombat.WhombatEndpoint
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import nl.digitalpals.link.gateway.whombat.Action as BoxAction
import nl.digitalpals.link.gateway.whombat.WhombatUsb as Protocol

/** Whombat over USB end to end: the pairing, the endpoint, the listener and the background service (gateway/WHOMBAT.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WhombatBridgeTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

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

    private class Marks : WhombatMarks {
        @Volatile var switchedOn = false
        @Volatile var seenId: String? = null
        override fun on() = switchedOn
        override fun setOn(on: Boolean) { switchedOn = on }
        override fun seen() = seenId
        override fun setSeen(id: String?) { seenId = id }
        override fun contact(): Pair<String, Long>? = null
        override fun setContact(id: String?, wall: Long) {}
    }

    /** A guard that says what was done to it; [held] as a box left it in an earlier process. */
    private class Guard(@Volatile var held: Boolean = false) : PhoneGuard {
        val releases = AtomicInteger()
        override fun hold(seconds: Int): GuardState {
            held = seconds > 0
            return state()
        }
        override fun release() {
            releases.incrementAndGet()
            held = false
        }
        override fun state() = if (held) GuardState(true, 180) else GuardState.RELEASED
        override fun remainingMs() = if (held) 180_000L else 0L
    }

    /** The box's readings and actions: nothing in these tests reads or acts. */
    private object Idle : WhombatPhone {
        override fun readings(): Readings = throw IllegalStateException("not read in these tests")
        override fun lineIdle() = false
        override fun action(action: BoxAction): ActionStart = ActionStart.Refuse(ActionOutcome.BUSY_CALL)
    }

    private val storage = Memory()
    private val marks = Marks()
    private val tethers = CopyOnWriteArrayList<Boolean>()
    private val lines = CopyOnWriteArrayList<String>()
    private val opted = CopyOnWriteArrayList<Boolean>()
    private val followers = CopyOnWriteArrayList<(UsbReport) -> Unit>()
    private val sockets = LoopbackSockets()
    private val work: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val bridges = mutableListOf<WhombatBridge>()
    private fun elapsed() = System.nanoTime() / 1_000_000

    @After fun end() {
        for (b in bridges) {
            b.stop()
            b.listener.close()
        }
        work.shutdownNow()
        AndroidSettings(app).write(RecoveryOptions())
        Notices.clear(app)
        Notices.remember(app, false)
    }

    /** A process's Whombat over USB, over the same storage as the processes before it. */
    private fun manager() = WhombatUsb(SealedWhombatRecords(storage), marks,
        tether = { on, done -> tethers += on; done(true) }, tetherOn = { tethers.lastOrNull() ?: false },
        log = { lines += it })

    private fun bridge(pairing: WhombatPairing, guard: PhoneGuard, retryMillis: Long = 30_000) = WhombatBridge(
        pairing, Idle, guard,
        load = { (pairing as? WhombatUsb)?.load() },
        report = { usbReport() },
        follow = { listener ->
            followers += listener
            AutoCloseable { followers -= listener }
        },
        optedIn = { opted += it },
        elapsed = ::elapsed,
        listenerFor = { endpoint: WhombatEndpoint ->
            WhombatListener(endpoint::serve, sockets, FakeInterfaces(), ListenerTiming(firstRetryMs = 10, maxRetryMs = 50), Protocol.PORT)
        },
        work = work,
        log = { lines += it },
        retryMillis = retryMillis,
    ).also { bridges += it }

    private fun phase(bridge: WhombatBridge) = bridge.listener.state.phase

    /** Waits until everything already posted to the bridge's thread has run. */
    private fun settle() = work.submit {}.get(5, TimeUnit.SECONDS)

    // ---- The box's side of the protocol, written from Whombat's docs/link-gateway-protocol.md ----------

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info.encodeToByteArray())
        mac.update(1)
        return mac.doFinal()
    }

    private fun box(mode: Int, secret: ByteArray, keyId: String, toPhone: Boolean, challenge: ByteArray, nonce: ByteArray,
                    input: ByteArray): ByteArray {
        val info = if (toPhone) "whombat-link-gateway v1 daemon to phone" else "whombat-link-gateway v1 phone to daemon"
        val prefix = if (toPhone) "whombat-link-gateway v1 request " else "whombat-link-gateway v1 response "
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(hkdf(secret, challenge + nonce, info), "AES"), GCMParameterSpec(128, ByteArray(12)))
            updateAAD("$prefix$keyId ${hex(challenge)} ${hex(nonce)}".encodeToByteArray())
            doFinal(input)
        }
    }

    private fun body(response: String) = response.substringAfter("\r\n\r\n")

    /** One request from the box, as the box sends it: a challenge, then the sealed request. The opened reply. */
    private fun ask(port: Int, pairing: PairingSecret, request: String): String {
        val keyId = pairing.keyId
        val secret = pairing.export()
        val offered = body(exchange(port, post(Protocol.PATH_CHALLENGE, """{"v":1,"key_id":"$keyId"}""")))
        val challenge = Regex(""""challenge":"([0-9a-f]{32})"""").find(offered)?.groupValues?.get(1)
            ?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray() ?: throw AssertionError("no challenge")
        val nonce = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val sealed = box(Cipher.ENCRYPT_MODE, secret, keyId, true, challenge, nonce, request.encodeToByteArray())
        val json = """{"v":1,"key_id":"$keyId","challenge":"${hex(challenge)}","nonce":"${hex(nonce)}",""" +
            """"box":"${Base64.getEncoder().encodeToString(sealed)}"}"""
        val reply = body(exchange(port, post(Protocol.PATH_EXCHANGE, json)))
        val back = Regex(""""box":"([^"]+)"""").find(reply)?.groupValues?.get(1) ?: return reply
        return box(Cipher.DECRYPT_MODE, secret, keyId, false, challenge, nonce, Base64.getDecoder().decode(back)).decodeToString()
    }

    // ---- Tests --------------------------------------------------------------------------------------

    @Test fun aBoxHoldsTheGuardAndUnpairsThroughTheListenerOnTheUsbAddressOnly() {
        val usb = manager()
        assertTrue(usb.turnOn())
        val pairing = checkNotNull(PairingSecret.parse(checkNotNull(usb.code())))
        // The real backup guard, as UsbControl gives it: USB tethering is on.
        val guard = BackupGuard(MemoryUsbStore(on = true), ::elapsed) {}
        val bridge = bridge(usb, guard)
        bridge.start()
        eventually(what = "listening") { phase(bridge) == ListenerPhase.listening }
        val opened = sockets.last()
        assertEquals(v4("192.168.42.129"), opened.binding.address)

        // The hold counts before its reply leaves: nothing that cuts the box off may start after it.
        assertTrue(ask(opened.port, pairing, """{"op":"guard","hold_s":180}""").contains(""""held":true"""))
        assertTrue(guard.held())
        assertFalse(guard.allows(Disruption.reconnect))
        // The exchange went to this code's own generation: the code is hidden for good.
        eventually(what = "seen") { usb.view().seen }
        assertNull(usb.code())

        // Unpair: the secret goes, tethering follows, the listener closes and the guard ends with the pairing.
        assertTrue(ask(opened.port, pairing, """{"op":"unpair"}""").contains(""""done":true"""))
        eventually(what = "off") { usb.view().state == WhombatState.off }
        eventually(what = "closed") { phase(bridge) == ListenerPhase.off }
        assertTrue(opened.server.isClosed)
        assertFalse(guard.held())
        assertEquals(listOf(true, false), tethers.toList())
        eventually(what = "told") { opted.toList() == listOf(false) }
        // Never a key, a code or an address in the log.
        val log = lines.joinToString("\n")
        for (secret in listOf(pairing.keyId, hex(pairing.export()), "192.168.42")) assertFalse(log.contains(secret))
    }

    @Test fun aCallbackCountsOnlyForTheSecretThatIsStillActive() {
        val usb = manager()
        assertTrue(usb.turnOn())
        val service = PixelWhombatService(usb, Idle, log = {}, clock = ::elapsed)
        val first = checkNotNull(service.pairing())
        // One derivation per code: the same object while the generation stays.
        assertSame(first, service.pairing())
        assertTrue(usb.newCode())
        val second = checkNotNull(service.pairing())
        assertNotEquals(first, second)
        // Replies to the old code that went out late: neither hides the new code nor ends it.
        service.exchanged(first)
        assertFalse(usb.view().seen)
        assertNotNull(usb.code())
        service.unpaired(first)
        assertEquals(WhombatState.on, usb.view().state)
        assertEquals(second, service.pairing())
        // A secret nobody made: nothing either.
        service.unpaired(PairingSecret.generate())
        assertEquals(WhombatState.on, usb.view().state)
        // The new code's own callbacks count.
        service.exchanged(second)
        assertTrue(usb.view().seen)
        service.unpaired(second)
        assertEquals(WhombatState.off, usb.view().state)
        assertNull(service.pairing())
        // An unpair already done, repeated: nothing more.
        service.unpaired(second)
        assertEquals(listOf(true, false), tethers.toList())
    }

    @Test fun aNewProcessKeepsTheBoxsHoldAndOnlyARealChangeDropsIt() {
        assertTrue(manager().turnOn())
        // Android restarted Gateway while the box held the guard: a new process over the same storage.
        val usb = manager()
        val guard = Guard(held = true)
        val bridge = bridge(usb, guard)
        bridge.start()
        eventually(what = "listening") { phase(bridge) == ListenerPhase.listening }
        settle()
        assertEquals(0, guard.releases.get())
        assertTrue(guard.held)
        assertTrue(opted.isEmpty())
        val first = sockets.last()

        // The loop stops and starts again (the screen closed and opened): the same pairing, the hold stays.
        bridge.stop()
        eventually(what = "stopped") { phase(bridge) == ListenerPhase.off }
        assertTrue(first.server.isClosed)
        assertTrue(followers.isEmpty())
        bridge.start()
        eventually(what = "listening again") { phase(bridge) == ListenerPhase.listening && sockets.opened.size == 2 }
        settle()
        assertEquals(0, guard.releases.get())

        // A new code: the old connections close, the old pairing's state and hold go, and it listens afresh.
        val second = sockets.last()
        assertTrue(usb.newCode())
        eventually(what = "a new socket") { sockets.opened.size == 3 && phase(bridge) == ListenerPhase.listening }
        assertTrue(second.server.isClosed)
        assertEquals(1, guard.releases.get())
        assertFalse(guard.held)

        // USB tethering's reports reach the listener: the cable goes, it waits.
        for (follower in followers) follower(usbReport(tethered = false, host = false))
        eventually(what = "waiting") { phase(bridge) == ListenerPhase.waiting }
        for (follower in followers) follower(usbReport())
        eventually(what = "back") { phase(bridge) == ListenerPhase.listening }

        // The owner turns it off: closed, and the loop hears it once.
        assertTrue(usb.turnOff())
        eventually(what = "off") { phase(bridge) == ListenerPhase.off }
        settle()
        assertEquals(2, guard.releases.get())
        assertEquals(listOf(false), opted.toList())
        // And on again with a new code: it listens and the loop hears that too.
        assertTrue(usb.turnOn())
        eventually(what = "on again") { phase(bridge) == ListenerPhase.listening }
        settle()
        assertEquals(listOf(false, true), opted.toList())
    }

    @Test fun offByDefaultNothingListens() {
        val bridge = bridge(manager(), Guard())
        bridge.start()
        settle()
        settle()
        assertEquals(ListenerPhase.off, phase(bridge))
        assertTrue(sockets.opened.isEmpty())
        assertNull(bridge.service.pairing())
        assertTrue(opted.isEmpty())
    }

    @Test fun aSecretThatCantBeReadYetIsReadAgainUntilItOpens() {
        val secret = ByteArray(16) { it.toByte() }
        val reads = AtomicInteger()
        val pairing = object : WhombatPairing {
            @Volatile var readable = false
            override fun active(): WhombatKey? {
                reads.incrementAndGet()
                return if (readable) WhombatKey(2, secret) else null
            }
            override fun view() = WhombatUsbView(if (readable) WhombatState.on else WhombatState.broken, if (readable) 2 else 1)
            override fun exchanged(generation: Long) {}
            override fun unpaired(generation: Long) = false
            override fun observe(listener: (WhombatUsbView) -> Unit) = AutoCloseable {}
        }
        val guard = Guard(held = true)
        val bridge = bridge(pairing, guard, retryMillis = 20)
        bridge.start()
        eventually(what = "retries") { reads.get() >= 3 }
        assertEquals(ListenerPhase.off, phase(bridge))
        pairing.readable = true
        eventually(what = "listening") { phase(bridge) == ListenerPhase.listening }
        // Unreadable, then readable: no change of pairing, so the box's hold stays.
        assertEquals(0, guard.releases.get())
        val after = reads.get()
        Thread.sleep(100)
        settle()
        assertTrue("no more retries once it opens", reads.get() - after <= 1)
        // The loop stopped: no more reads either.
        bridge.stop()
        eventually(what = "stopped") { phase(bridge) == ListenerPhase.off }
    }

    @Test fun aServiceRestartWatchesUsbWithoutALinkPairingUntilTheLoopStops() {
        // A fresh process has no cached pairing store or settings from a previous Application.
        val settings = AndroidSettings(app)
        settings.write(RecoveryOptions(automatic = true))
        SmsRuntime.use(PairingStore(Memory(), settings), null)
        val consent = AndroidWhombatMarks(app)
        consent.setOn(true)
        val usb = UsbControl.get(app)
        val controller = Robolectric.buildService(RecoveryService::class.java).create()
        try {
            val service = controller.get()
            assertNull(usb.onChange)
            service.onStartCommand(null, 0, 1)
            // No keystore in Robolectric: the bridge must stay up for a retry, with no socket open.
            eventually(what = "USB monitor") {
                usb.onChange != null && WhombatUsb.get(app).view().state == WhombatState.broken
            }
            eventually(what = "USB foreground notice") {
                // Initial network callbacks can reschedule the loop's first check on the main looper.
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
                shadowOf(service).lastForegroundNotification.extras.getCharSequence(Notification.EXTRA_TEXT) ==
                    app.getString(R.string.nt_whombat)
            }
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertFalse(GatewayLoop.get(app).gateway.routes().calls)
            assertFalse(GatewayLoop.get(app).gateway.routes().sms)
        } finally {
            controller.destroy()
            SmsRuntime.use(null, null)
            consent.setOn(false)
        }
        eventually(what = "USB monitor stopped") { usb.onChange == null }
    }

    @Test fun startByItselfKeepsTheServiceForWhombatWithoutLinkAndTellsAnEndedPairingOnce() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
        val auto = RecoveryOptions(automatic = true)
        val controller = Robolectric.buildService(RecoveryService::class.java).create()
        try {
            val service = controller.get()
            // Never paired with Link: it stays for the box, with fixed words on the lock screen.
            service.report(Facts(recovery = auto, whombat = true), visible = false)
            assertFalse(shadowOf(service).isStoppedBySelf)
            val notice = shadowOf(service).lastForegroundNotification
            assertEquals(app.getString(R.string.nt_whombat), notice.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertEquals(Notices.RUNNING, notice.channelId)
            assertTrue(manager.allNotifications.none { it.extras.getCharSequence(Notification.EXTRA_TEXT) ==
                app.getString(R.string.nt_pair_again) })
            // A pending Link pairing still needs the owner even when USB keeps the service running.
            service.report(Facts(saved = Saved.pending, recovery = auto, whombat = true), visible = false)
            assertEquals(app.getString(R.string.nt_whombat_pending),
                shadowOf(service).lastForegroundNotification.extras.getCharSequence(Notification.EXTRA_TEXT))
            // Link ends the pairing (rejected or removed): the reminder once, and it keeps running.
            val ended = Facts(state = State.rejected, saved = Saved.none, recovery = auto, whombat = true)
            service.report(ended, visible = false)
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertEquals(1, manager.allNotifications.count { it.extras.getCharSequence(Notification.EXTRA_TEXT) ==
                app.getString(R.string.nt_pair_again) })
            Notices.clear(app)
            service.report(ended.copy(state = State.empty, note = SetupNote.ended), visible = false)
            assertTrue(manager.allNotifications.none { it.extras.getCharSequence(Notification.EXTRA_TEXT) ==
                app.getString(R.string.nt_pair_again) })
            // Link offline with a pairing: Link's own notice, as without Whombat.
            service.report(Fixtures.offline().copy(recovery = auto, whombat = true), visible = false)
            assertEquals(app.getString(R.string.nt_wait),
                shadowOf(service).lastForegroundNotification.extras.getCharSequence(Notification.EXTRA_TEXT))
            // Start by itself off: it stops, Whombat or not.
            service.report(Facts(recovery = RecoveryOptions(), whombat = true), visible = false)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
        // Whombat over USB off, no Link: it stops as before.
        val other = Robolectric.buildService(RecoveryService::class.java).create()
        try {
            other.get().report(Facts(recovery = auto), visible = false)
            assertTrue(shadowOf(other.get()).isStoppedBySelf)
        } finally {
            other.destroy()
        }
    }

    @Test fun aRestartOrAnUpdateStartsTheServiceForWhombatWithOrWithoutLink() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(checkNotNull(app.getSystemService(NotificationManager::class.java)))
        AndroidSettings(app).write(RecoveryOptions(automatic = true))
        // No Link pairing: before the first unlock, after it and after an update.
        StartAtBoot().handle(app, link = false, whombat = true) { throw AssertionError("Link isn't read") }
        app.expectRecoveryStart(BootLog.Trigger.locked_boot)
        AfterUnlock().handle(app, link = false, whombat = true) { throw AssertionError("Link isn't read") }
        app.expectRecoveryStart(BootLog.Trigger.boot)
        AfterUnlock().handle(app, replaced = true, link = false, whombat = true) { null }
        app.expectRecoveryStart(BootLog.Trigger.replaced)
        // Link waits for the owner (setup unfinished, a changed SIM, unreadable): the box's USB still comes back.
        for (read in listOf<() -> nl.digitalpals.link.gateway.Pairing?>(
            { Fixtures.pairing(pending = true) }, { Fixtures.pairing().invalidated() }, { throw KeyStoreException("made-up") },
        )) {
            StartAtBoot().handle(app, whombat = true, read = read)
            app.expectRecoveryStart(BootLog.Trigger.locked_boot)
        }
        assertTrue(manager.allNotifications.isEmpty())
        // Without Whombat over USB: Link's own decision, as before.
        StartAtBoot().handle(app, link = false, whombat = false) { null }
        assertNull(shadowOf(app).nextStartedService)
        // Start by itself off: nothing starts by itself.
        AndroidSettings(app).write(RecoveryOptions())
        StartAtBoot().handle(app, link = false, whombat = true) { null }
        AfterUnlock().handle(app, replaced = true, link = false, whombat = true) { null }
        assertNull(shadowOf(app).nextStartedService)
        assertTrue(manager.allNotifications.isEmpty())
    }

    @Test fun theBootReceiversReadTheOwnersOptInFromDeviceProtectedStorage() {
        AndroidSettings(app).write(RecoveryOptions(automatic = true))
        Notices.remember(app, false)
        StartAtBoot().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        SmsRuntime.receipts.submit {}.get(5, TimeUnit.SECONDS)
        assertNull(shadowOf(app).nextStartedService)
        AndroidWhombatMarks(app).setOn(true)
        try {
            assertTrue(whombatOptedIn(app))
            StartAtBoot().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
            SmsRuntime.receipts.submit {}.get(5, TimeUnit.SECONDS)
            app.expectRecoveryStart(BootLog.Trigger.locked_boot)
            AfterUnlock().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            SmsRuntime.receipts.submit {}.get(5, TimeUnit.SECONDS)
            app.expectRecoveryStart(BootLog.Trigger.replaced)
        } finally {
            AndroidWhombatMarks(app).setOn(false)
        }
    }
}
