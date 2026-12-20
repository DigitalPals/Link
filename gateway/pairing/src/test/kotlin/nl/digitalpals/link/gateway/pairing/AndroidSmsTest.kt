package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Activity
import android.os.UserManager
import android.content.pm.PackageManager
import nl.digitalpals.link.gateway.contract.Signal
import nl.digitalpals.link.gateway.contract.ProtectedTexts
import android.app.PendingIntent
import nl.digitalpals.link.gateway.PartCallbacks
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import android.content.Intent
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import java.nio.ByteBuffer
import nl.digitalpals.link.gateway.contract.SmsDelivery
import nl.digitalpals.link.gateway.contract.SmsSend
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidSmsTest {
    // SMS-DELIVER, made-up sender and timestamp, UCS-2 user data.
    private fun pdu(text: String, part: Int = 0, ref: Int = 42, coding: Int = 8): ByteArray {
        val header = if (part == 0) byteArrayOf() else byteArrayOf(5, 0, 3, ref.toByte(), 2, part.toByte())
        val units = ByteBuffer.allocate(2 * text.length)
        for (unit in text) units.putChar(unit)
        val data = header + units.array()
        return byteArrayOf(0, if (part == 0) 0 else 0x40, 4, 0x81.toByte(), 0x21, 0x43, 0, coding.toByte(),
            0x62, 0x21, 0x21, 0x21, 0, 0, 0, data.size.toByte()) + data
    }

    private fun broadcast(vararg pdus: ByteArray) = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
        .putExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, 7)
        .putExtra("format", "3gpp")
        .putExtra("pdus", pdus as java.io.Serializable)

    // Android's 3GPP2 envelope with a DELIVER identifier and a Unicode
    // user-data subparameter. The payload follows a 13-bit encoding/count.
    private fun cdma(text: String, part: Int = 0, ref: Int = 42, count: Int = 2, latin: Boolean = false): ByteArray {
        val header = when {
            part == 0 -> byteArrayOf()
            ref < 256 -> byteArrayOf(5, 0, 3, ref.toByte(), count.toByte(), part.toByte())
            else -> byteArrayOf(6, 8, 4, (ref ushr 8).toByte(), ref.toByte(), count.toByte(), part.toByte())
        }
        val payload = if (latin) header + text.toByteArray(Charsets.ISO_8859_1) else {
            val units = ByteBuffer.allocate(2 * text.length + header.size % 2)
            for (unit in text) units.putChar(unit)
            header + units.array()
        }
        val data = ByteArray(2 + payload.size)
        val encoding = if (latin) 8 else 4
        val fields = if (latin) payload.size else payload.size / 2
        ByteBuffer.wrap(data).putShort(((encoding shl 11) or (fields shl 3)).toShort())
        for ((i, byte) in payload.withIndex()) {
            val n = byte.toInt() and 255
            data[i + 1] = (data[i + 1].toInt() or (n ushr 5)).toByte()
            data[i + 2] = (n shl 3).toByte()
        }
        val bearer = byteArrayOf(0, 3, 0x10, 0, if (part == 0) 0x10 else 0x18, 1, data.size.toByte()) + data
        val sender = "1234".encodeToByteArray()
        return ByteBuffer.allocate(28 + sender.size + bearer.size)
            .putInt(0).putInt(4101).putInt(0).putInt(0x01000001)
            .put(sender.size.toByte()).put(sender).putInt(0).put(ByteArray(3))
            .putInt(bearer.size).put(bearer).array()
    }

    @Test fun cdmaRequiresOneCompleteOrderedGroup() {
        fun read(vararg parts: ByteArray) = incoming(broadcast(*parts).putExtra("format", "3gpp2"), 7)
        val single = cdma("雪")
        val a = cdma("東京", 1)
        val b = cdma(" café", 2)
        assertTrue(read(single)?.single()?.text == "雪")
        assertTrue(read(a, b)?.joinToString("") { it.text } == "東京 café")
        assertTrue(read(cdma("a", 1, 567), cdma("b", 2, 567))?.joinToString("") { it.text } == "ab")
        assertTrue(read(cdma("\ud83c", 1), cdma("\udf0e", 2))?.joinToString("") { it.text } == "🌎")
        val latin = cdma("a", 1, latin = true)
        assertTrue(read(latin, cdma("b", 2, latin = true))?.joinToString("") { it.text } == "ab")
        assertNull(read(latin, b))
        assertNull(read(a))
        assertNull(read(b, a))
        assertNull(read(a, a))
        assertNull(read(a, cdma("b", 2, 43)))
        assertNull(read(a, cdma("b", 2, count = 3)))
        assertNull(read(single, single))
        assertNull(read(a, single))
        assertNull(read(a, b.copyOf(b.size - 1)))
        assertNull(read(a, b + byteArrayOf(0)))
        assertNull(read(cdma("x", 1, count = 0)))
    }

    @Test fun androidDecodesOneCompleteOrderedGroupOnly() {
        val a = pdu("東京", 1)
        val b = pdu(" café", 2)
        assertTrue(incoming(broadcast(pdu("雪")), 7)?.single()?.text == "雪")
        assertTrue(incoming(broadcast(a, b), 7)?.joinToString("") { it.text } == "東京 café")
        assertNull(incoming(broadcast(a, b), 8))
        assertNull(incoming(broadcast(a, b).putExtra("subscription", 8), 7))
        assertNull(incoming(broadcast(a), 7))
        assertNull(incoming(broadcast(b, a), 7))
        assertNull(incoming(broadcast(a, a), 7))
        assertNull(incoming(broadcast(a, pdu("x", 2, 43)), 7))
        assertNull(incoming(broadcast(a, b.copyOf(b.size - 1)), 7))
    }

    @Test fun gsmPreservesSplitSurrogatesForEveryUnicodeCodingGroup() {
        fun high(coding: Int) = pdu("雪\ud83c", 1, coding = coding)
        fun low(coding: Int) = pdu("\udf0e café", 2, coding = coding)
        val schemes = listOf(0x08, 0x18, 0x48, 0x58, 0xe0, 0xe8).flatMap { base ->
            (0..3).map { base + it }
        }
        val corrupted = schemes.filter { coding ->
            val parts = incoming(broadcast(high(coding), low(coding)), 7)
            parts?.joinToString("") { it.text } != "雪🌎 café"
        }
        assertTrue("Unexpected Unicode decoding for coding schemes $corrupted", corrupted.isEmpty())
        assertNull(incoming(broadcast(high(0x18), low(0x19)), 7))
    }

    @Test fun selectedManagerSubmitsOnceWithPrivatePerPartCallbacks() {
        val app = RuntimeEnvironment.getApplication()
        val manager = checkNotNull(app.getSystemService(SmsManager::class.java)).createForSubscriptionId(7)
        val native = AndroidSms(app) { check(it == 7); manager }
        val text = "東京🌎".repeat(50)
        val parts = native.divide(7, text)
        assertTrue(parts.size > 1 && parts.joinToString("") == text)
        val callbacks = parts.indices.map { PartCallbacks("send-$it", "delivery-$it") }
        val radio = shadowOf(manager)
        native.submit(7, "+31612345678", parts, callbacks) { false }
        assertNull(radio.lastSentMultipartTextMessageParams)
        native.submit(7, "+31612345678", parts, callbacks) { true }
        val request = checkNotNull(radio.lastSentMultipartTextMessageParams)
        assertEquals(parts.size, request.sentIntents.size)
        assertEquals(parts.size, request.deliveryIntents.size)
        val intents = request.sentIntents + request.deliveryIntents
        assertEquals(intents.size, intents.distinct().size)
        for ((i, pending) in intents.withIndex()) {
            val callback = shadowOf(pending)
            val intent = callback.savedIntent
            assertEquals(SmsCallbackReceiver::class.java.name, intent.component?.className)
            assertNull(intent.data)
            assertNull(intent.extras)
            val immutable = callback.flags and PendingIntent.FLAG_IMMUTABLE != 0
            assertEquals(i < parts.size, immutable)
        }
        native.submit(7, "+31612345678", listOf("雪"), callbacks.take(1)) { true }
        assertNotNull(radio.lastSentTextMessageParams)
    }

    @Test fun firstUnlockAndPermissionsAreSeparateFromProtectedMessageTiming() {
        val app = RuntimeEnvironment.getApplication()
        val user = shadowOf(checkNotNull(app.getSystemService(UserManager::class.java)))
        val evidence = PixelEvidence(app)
        user.setUserUnlocked(false)
        assertEquals(Signal.needs_unlock, evidence.sampleSms(7).sms)
        user.setUserUnlocked(true)
        val permissions = shadowOf(app)
        permissions.denyPermissions(Manifest.permission.READ_PHONE_STATE)
        assertEquals(Signal.needs_permission, evidence.sampleSms(7).sms)
        permissions.grantPermissions(Manifest.permission.READ_PHONE_STATE, Manifest.permission.SEND_SMS)
        permissions.denyPermissions(Manifest.permission.RECEIVE_SMS)
        assertEquals(Signal.needs_permission, evidence.smsAccess(7).signal())
        permissions.grantPermissions(Manifest.permission.RECEIVE_SMS)
        permissions.denyPermissions(Manifest.permission.SEND_SMS)
        assertEquals(Signal.needs_permission, evidence.smsAccess(7).signal())
        permissions.grantPermissions(Manifest.permission.SEND_SMS)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING, false)
        val unavailable = evidence.smsAccess(7)
        assertEquals(Signal.unavailable, unavailable.signal())
        assertEquals(ProtectedTexts.unknown, unavailable.protectedTexts)
    }

    @Test fun smsRuntimeWakesImmediatelyAfterReceiptWithoutWaitingTwoSeconds() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(checkNotNull(app.getSystemService(UserManager::class.java))).setUserUnlocked(true)
        val disk = object : nl.digitalpals.link.gateway.PrivateStorage {
            var key: javax.crypto.SecretKey? = null
            var data: ByteArray? = null
            override fun read(): ByteArray? = data
            override fun key(create: Boolean): javax.crypto.SecretKey? {
                if (create && key == null) key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                return key
            }
            override fun replace(bytes: ByteArray) { data = bytes }
            override fun erase() { key = null; data = null }
        }
        val smsDisk = object : nl.digitalpals.link.gateway.PrivateStorage {
            var key: javax.crypto.SecretKey? = null
            var data: ByteArray? = null
            override fun read(): ByteArray? = data
            override fun key(create: Boolean): javax.crypto.SecretKey? {
                if (create && key == null) key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
                return key
            }
            override fun replace(bytes: ByteArray) { data = bytes }
            override fun erase() { key = null; data = null }
        }
        fun fixture(name: String) = checkNotNull(javaClass.getResource("/$name.json")).readText().trim().encodeToByteArray()
        val claim = checkNotNull(nl.digitalpals.link.gateway.contract.decode<nl.digitalpals.link.gateway.contract.Claim>(fixture("claim")))
        val pin = checkNotNull(nl.digitalpals.link.gateway.contract.decode<nl.digitalpals.link.gateway.contract.Invitation>(fixture("invitation"))).pin
        val challenge = checkNotNull(nl.digitalpals.link.gateway.contract.decode<nl.digitalpals.link.gateway.contract.Challenge>(fixture("challenge")))
        val pair = nl.digitalpals.link.gateway.Pairing("192.168.10.2", 8443, pin, claim, 7, false, false)
        val store = nl.digitalpals.link.gateway.PairingStore(disk).apply { write(pair, first = true) }
        val journal = nl.digitalpals.link.gateway.SmsJournal(smsDisk)
        val ready = nl.digitalpals.link.gateway.Readiness(
            nl.digitalpals.link.gateway.contract.Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready,
        )
        val evidence = object : nl.digitalpals.link.gateway.Evidence {
            override fun unlocked() = true
            override fun sample(subscription: Int) = ready
        }
        val initialPollDone = java.util.concurrent.CountDownLatch(1)
        val uploaded = java.util.concurrent.CountDownLatch(1)
        val transportClass = Class.forName("nl.digitalpals.link.gateway.Transport")
        val replyClass = Class.forName("nl.digitalpals.link.gateway.Reply")
        val replyCtor = replyClass.getDeclaredConstructor(
            Int::class.javaPrimitiveType, ByteArray::class.java, java.security.cert.X509Certificate::class.java, Set::class.java,
        ).apply { isAccessible = true }
        val transport = java.lang.reflect.Proxy.newProxyInstance(transportClass.classLoader, arrayOf(transportClass)) { _, _, args ->
            val path = args[1] as String
            when (path) {
                nl.digitalpals.link.gateway.contract.POLL_PATH -> replyCtor.newInstance(
                    200,
                    nl.digitalpals.link.gateway.contract.encode(
                        nl.digitalpals.link.gateway.contract.Challenge(
                            challenge.nonce, nl.digitalpals.link.gateway.contract.Routes(true, true),
                        ),
                    ),
                    null,
                    emptySet<String>(),
                )
                nl.digitalpals.link.gateway.contract.REPORT_PATH -> replyCtor.newInstance(
                    200,
                    nl.digitalpals.link.gateway.contract.encode(nl.digitalpals.link.gateway.contract.Routes(true, true)),
                    null,
                    emptySet<String>(),
                )
                nl.digitalpals.link.gateway.contract.SMS_NEXT_PATH -> {
                    initialPollDone.countDown()
                    replyCtor.newInstance(202, byteArrayOf(), null, emptySet<String>())
                }
                nl.digitalpals.link.gateway.contract.SMS_INCOMING_PATH -> {
                    uploaded.countDown()
                    replyCtor.newInstance(202, byteArrayOf(), null, emptySet<String>())
                }
                else -> error("unexpected $path")
            }
        }
        val ctor = nl.digitalpals.link.gateway.PixelGateway::class.java.getDeclaredConstructor(
            nl.digitalpals.link.gateway.PairingStore::class.java,
            nl.digitalpals.link.gateway.Evidence::class.java,
            Function0::class.java,
            Function0::class.java,
            transportClass,
            Function0::class.java,
        ).apply { isAccessible = true }
        val gateway = ctor.newInstance(store, evidence, { 1_000L }, { 2_000_000_000L }, transport, {})
        assertEquals(nl.digitalpals.link.gateway.contract.Routes(true, true), gateway.poll().eligible)

        SmsRuntime.use(store, journal)
        try {
            SmsRuntime.resume(app, gateway)
            assertTrue("initial exchange did not run", initialPollDone.await(1, java.util.concurrent.TimeUnit.SECONDS))
            // Wait briefly so the initial run finishes and schedules the 2 s idle timer.
            Thread.sleep(60)
            assertTrue(journal.receive(
                pair, 7, "3gpp",
                listOf(nl.digitalpals.link.gateway.ReceivedPart(byteArrayOf(7), 1L, "+31612345678", "wake-now")),
                1L,
            ))
            val start = System.nanoTime()
            SmsRuntime.wake()
            assertTrue("wake did not upload immediately", uploaded.await(800, java.util.concurrent.TimeUnit.MILLISECONDS))
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            assertTrue("expected immediate wake well under 2 s, got ${elapsedMs}ms", elapsedMs < 800L)
        } finally {
            SmsRuntime.pause(gateway)
            SmsRuntime.use(null, null)
        }
    }

    @Test fun onlyConclusiveNativeReportsCount() {
        assertEquals(SmsSend.sent, submission(Activity.RESULT_OK))
        assertEquals(SmsSend.failed, submission(SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE))
        assertEquals(SmsSend.uncertain, submission(SmsManager.RESULT_ERROR_GENERIC_FAILURE))
        assertEquals(SmsSend.uncertain, submission(SmsManager.RESULT_REMOTE_EXCEPTION))
        assertEquals(SmsDelivery.delivered, delivery("3gpp", 0))
        assertEquals(SmsDelivery.unknown, delivery("3gpp", 1))
        assertEquals(SmsDelivery.unknown, delivery("3gpp", 0x20))
        assertEquals(SmsDelivery.failed, delivery("3gpp", 0x40))
        assertEquals(SmsDelivery.unknown, delivery("", 0))
    }
}
