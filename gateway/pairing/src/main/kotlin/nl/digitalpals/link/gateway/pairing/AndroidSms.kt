package nl.digitalpals.link.gateway.pairing

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import nl.digitalpals.link.gateway.*
import nl.digitalpals.link.gateway.contract.*

/** One short exchange at a time. Transient errors wait for a fresh poll.
 * A pairing rejection stops both routes through the shared gateway. */
internal object SmsRuntime {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    val receipts = Executors.newSingleThreadExecutor()
    /** Feeds readiness reports to Link only. Screens read [health] instead. */
    @Volatile var failed = false
    /** Exchange outcomes and failed saves, for Status, Recovery and the report. */
    private var status: TextHealth? = null

    // Only the first warning time survives a crash. Never persist readiness or SMS data here.
    // Device-protected, so the service can start before the first unlock; 0.9.x kept it credential-protected.
    @Synchronized fun health(context: Context): TextHealth = status ?: run {
        val app = context.applicationContext
        if (Device.unlocked(app)) runCatching { Device.context(app).moveSharedPreferencesFrom(app, HEALTH) }
        val prefs = Device.prefs(app, HEALTH)
        val key = "unsaved"
        TextHealth(prefs.getLong(key, 0).takeIf { it > 0 }) { wall ->
            if (wall == null) prefs.edit().remove(key).apply() else prefs.edit().putLong(key, wall).apply()
        }.also { status = it }
    }
    private var store: PairingStore? = null
    private var texts: SmsJournal? = null
    private var owner: PixelGateway? = null
    private var appContext: Context? = null
    private var task: ScheduledFuture<*>? = null
    private var run = 0L
    private var activeRun = -1L
    private var wakeRequested = false
    private var wakeScheduled = false
    private val requestLog = ArrayDeque<Pair<Long, Int>>()
    private var requestSum = 0
    internal var clock: () -> Long = SystemClock::elapsedRealtime

    /** Readable from boot. A pairing kept from 0.8.0 or 0.9.x moves at the first read after an unlock. */
    @Synchronized fun pairing(context: Context): PairingStore = store ?: run {
        val app = context.applicationContext
        val kept = KeptPairing(AndroidStorage.keptPairing(app), { Device.unlocked(app) }, { Notices.pairingExists(app) })
        PairingStore(AndroidStorage.pairing(app), AndroidSettings(app), kept) { eraseTexts(app) }.also { store = it }
    }

    /** Credential-protected: only after the first unlock. A journal from 0.8.0 or 0.9.x moves at its first open. */
    @Synchronized fun journal(context: Context): SmsJournal {
        val app = context.applicationContext
        check(Device.unlocked(app))
        val journal = texts ?: SmsJournal(AndroidStorage.texts(app), AndroidStorage.keptTexts(app)).also { texts = it }
        // A pairing that ended before the first unlock left its texts for now.
        val pending = Device.prefs(app, ERASE)
        if (pending.getBoolean(ERASE, false)) {
            journal.erase()
            check(pending.edit().remove(ERASE).commit())
        }
        return journal
    }

    /** Erasing a pairing erases its texts. Before the first unlock they can't be reached: erase them at the unlock. */
    internal fun eraseTexts(app: Context) {
        if (Device.unlocked(app)) journal(app).erase()
        else check(Device.prefs(app, ERASE).edit().putBoolean(ERASE, true).commit())
    }

    /** Tests only: in-memory storage instead of Android Keystore. */
    @Synchronized internal fun use(pairing: PairingStore?, journal: SmsJournal?) {
        store = pairing
        texts = journal
        if (pairing == null && journal == null) {
            requestLog.clear()
            requestSum = 0
            clock = SystemClock::elapsedRealtime
        }
    }

    private const val HEALTH = "text_health"
    private const val ERASE = "erase_texts"
    private const val IDLE_POLL_MS = 2_000L
    private const val RATE_WINDOW_MS = 60_000L
    /** Stay comfortably below Link's 120 SMS requests/minute throttle. */
    private const val RATE_BUDGET = 90
    private const val MAX_BATCH_COST = 9

    private fun pruneBudgetLocked(now: Long) {
        if (requestLog.isNotEmpty() && now < requestLog.last().first) {
            requestLog.clear()
            requestSum = 0
            return
        }
        while (requestLog.isNotEmpty() && now - requestLog.first().first >= RATE_WINDOW_MS) {
            requestSum -= requestLog.removeFirst().second
        }
    }

    private fun recordRequestsLocked(now: Long, count: Int) {
        if (count <= 0) return
        pruneBudgetLocked(now)
        requestLog.addLast(now to count)
        requestSum += count
    }

    private fun wakeDelayLocked(now: Long, needed: Int = 2): Long {
        pruneBudgetLocked(now)
        if (requestSum + needed <= RATE_BUDGET) return 0L
        var remaining = requestSum
        for ((at, count) in requestLog) {
            remaining -= count
            if (remaining + needed <= RATE_BUDGET) {
                return (at + RATE_WINDOW_MS - now).coerceAtLeast(50L)
            }
        }
        return IDLE_POLL_MS
    }

    private fun scheduleLocked(context: Context, gateway: PixelGateway, current: Long, delayMs: Long) {
        task?.cancel(false)
        wakeScheduled = delayMs == 0L
        task = worker.schedule({ runOnce(context, gateway, current) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun runOnce(context: Context, gateway: PixelGateway, current: Long) {
        synchronized(this) {
            if (owner !== gateway || current != run) return
            activeRun = current
            wakeRequested = false
            wakeScheduled = false
            task = null
        }
        var stop = false
        val outcome = try {
            // Until the first unlock the journal is shut and texts aren't eligible: nothing to do yet.
            if (!Device.unlocked(context)) SmsOutcome.skipped
            else gateway.exchangeSms(journal(context), AndroidSms(context))
        } catch (e: Exception) {
            stop = true
            (e as? SmsUnavailable)?.outcome ?: SmsOutcome.failed
        }
        val now = clock()
        // Cancellation cannot recall a request already sent. Its reply must
        // never pause a replacement worker, even on the same gateway.
        synchronized(this) {
            if (activeRun == current) activeRun = -1L
            if (owner !== gateway || current != run) return
            if (gateway.lastSmsRequests > 0) recordRequestsLocked(now, gateway.lastSmsRequests)
            failed = outcome == SmsOutcome.failed
            health(context).record(outcome, now)
            if (stop) {
                pause(gateway)
                return
            }
            val nextDelay = when {
                wakeRequested -> {
                    wakeRequested = false
                    wakeDelayLocked(now, needed = 2)
                }
                outcome == SmsOutcome.exchanged && gateway.smsMorePending ->
                    wakeDelayLocked(now, needed = MAX_BATCH_COST)
                else -> IDLE_POLL_MS
            }
            scheduleLocked(context, gateway, current, nextDelay)
        }
    }

    @Synchronized fun resume(context: Context, gateway: PixelGateway) {
        val app = context.applicationContext
        task?.cancel(false)
        owner = gateway
        appContext = app
        val current = ++run
        wakeRequested = false
        scheduleLocked(app, gateway, current, 0L)
    }

    /** Wakes the active SMS worker immediately after a durable receipt or callback save. */
    @Synchronized fun wake() {
        val gateway = owner ?: return
        val context = appContext ?: return
        val current = run
        if (activeRun == current) {
            wakeRequested = true
            return
        }
        if (wakeScheduled) return
        scheduleLocked(context, gateway, current, wakeDelayLocked(clock()))
    }

    /** The gateway the text worker runs for while paired, or null. */
    @Synchronized fun gateway(): PixelGateway? = owner

    @Synchronized fun pause(gateway: PixelGateway) {
        if (owner === gateway) {
            owner = null
            appContext = null
            wakeRequested = false
            wakeScheduled = false
            task?.cancel(false)
            task = null
        }
    }
}

private const val SENT = "nl.digitalpals.link.gateway.SENT"
private const val DELIVERY = "nl.digitalpals.link.gateway.DELIVERY"

internal class AndroidSms(
    private val context: Context,
    private val service: (Int) -> SmsManager = {
        checkNotNull(context.getSystemService(SmsManager::class.java)).createForSubscriptionId(it)
    },
) : NativeSms {
    private fun manager(subscription: Int): SmsManager {
        require(subscription in 0 until Int.MAX_VALUE)
        val sms = service(subscription)
        check(sms.subscriptionId == subscription)
        return sms
    }

    override fun divide(subscription: Int, text: String): List<String> = manager(subscription).divideMessage(text)

    private fun callback(action: String, key: String): PendingIntent {
        // Only the explicit, non-exported delivery receiver needs Android
        // to fill in the status PDU. Identity is fixed before publication.
        val intent = Intent(context, SmsCallbackReceiver::class.java).setAction(action).setIdentifier(key)
        val flags = if (action == SENT) PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    @SuppressLint("MissingPermission") // Both grants and selection are checked again after creating callbacks.
    override fun submit(subscription: Int, recipient: String, parts: List<String>, callbacks: List<PartCallbacks>, authorized: () -> Boolean) {
        val sent = callbacks.mapTo(ArrayList()) { callback(SENT, it.sent) }
        val delivery = callbacks.mapTo(ArrayList()) { callback(DELIVERY, it.delivered) }
        val sms = manager(subscription)
        // Creating up to 510 PendingIntents can outlast the acknowledged route.
        if (!authorized()) return
        if (parts.size == 1) {
            sms.sendTextMessage(recipient, null, parts.single(), sent.single(), delivery.single())
        } else {
            sms.sendMultipartTextMessage(recipient, null, ArrayList(parts), sent, delivery)
        }
    }
}

internal fun submission(code: Int): SmsSend = when (code) {
    Activity.RESULT_OK -> SmsSend.sent
    SmsManager.RESULT_ERROR_RADIO_OFF, SmsManager.RESULT_ERROR_NULL_PDU, SmsManager.RESULT_ERROR_NO_SERVICE,
    SmsManager.RESULT_ERROR_LIMIT_EXCEEDED, SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE,
    SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED, SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED,
    SmsManager.RESULT_INVALID_ARGUMENTS, SmsManager.RESULT_OPERATION_NOT_ALLOWED,
    SmsManager.RESULT_ENCODING_ERROR, SmsManager.RESULT_REQUEST_NOT_SUPPORTED -> SmsSend.failed
    else -> SmsSend.uncertain
}

internal fun delivery(format: String, status: Int) = when (format) {
    SmsMessage.FORMAT_3GPP -> when (status) {
        0 -> SmsDelivery.delivered
        in 0x40..0x7f -> SmsDelivery.failed
        else -> SmsDelivery.unknown
    }
    SmsMessage.FORMAT_3GPP2 -> when {
        status == 0x00020000 -> SmsDelivery.delivered
        status ushr 24 == 3 -> SmsDelivery.failed
        else -> SmsDelivery.unknown
    }
    else -> SmsDelivery.unknown
}

private fun BroadcastReceiver.record(context: Context, incoming: Boolean = false, action: (Pairing, SmsJournal) -> Unit) {
    val result = goAsync()
    SmsRuntime.receipts.execute {
        try {
            val evidence = PixelEvidence(context)
            // Android holds texts until the first unlock. Only that, never a locked screen, keeps the journal shut.
            if (!evidence.unlocked()) {
                if (Notices.pairingExists(context)) SmsRuntime.health(context).saveFailed(System.currentTimeMillis())
                return@execute
            }
            val store = SmsRuntime.pairing(context)
            val pair = store.read() ?: return@execute
            if (pair.pending || pair.changed) return@execute
            if (evidence.selection(pair.subscription) == Selection.changed) {
                // Calls close at once, before the changed pairing is written, as a poll's check closes them.
                SmsRuntime.gateway()?.simChanged(pair)
                synchronized(store) {
                    if (store.read()?.claim?.binding == pair.claim.binding) store.invalidate(pair)
                }
                return@execute
            }
            action(pair, SmsRuntime.journal(context))
        } catch (_: Exception) {
            // No extras, payloads, PDU bytes or platform errors in diagnostics.
            SmsRuntime.failed = true
            SmsRuntime.health(context).saveFailed(System.currentTimeMillis())
            if (incoming) TestEvidence.textInFailed()
        } finally { result?.finish() }
    }
}

class SmsCallbackReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.identifier ?: return
        val code = resultCode
        record(context) { pair, journal ->
            val changed = when (intent.action) {
                SENT -> journal.callback(pair, key, send = submission(code))
                DELIVERY -> {
                    if (code != Activity.RESULT_OK) return@record
                    val format = intent.getStringExtra("format") ?: return@record
                    val pdu = intent.getByteArrayExtra("pdu") ?: return@record
                    val report = SmsMessage.createFromPdu(pdu, format) ?: return@record
                    if (report.isStatusReportMessage) journal.callback(pair, key, delivery = delivery(format, report.status))
                    else false
                }
                else -> false
            }
            if (changed) SmsRuntime.wake()
        }
    }
}

class IncomingSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val received = System.currentTimeMillis()
        record(context, incoming = true) { pair, journal ->
            val evidence = PixelEvidence(context)
            if (evidence.selection(pair.subscription) != Selection.matched ||
                evidence.smsAccess(pair.subscription).signal() != Signal.ready
            ) return@record
            val parts = incoming(intent, pair.subscription) ?: return@record
            if (journal.receive(pair, pair.subscription, checkNotNull(intent.getStringExtra("format")), parts, received)) {
                SmsRuntime.wake()
            }
        }
    }
}

internal fun incoming(intent: Intent, subscription: Int): List<ReceivedPart>? = try {
    val keys = listOf(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, "subscription").filter(intent::hasExtra)
    require(keys.isNotEmpty() && keys.all { intent.getIntExtra(it, -1) == subscription })
    val format = intent.getStringExtra("format")
    require(format == SmsMessage.FORMAT_3GPP || format == SmsMessage.FORMAT_3GPP2)
    val messages = checkNotNull(Telephony.Sms.Intents.getMessagesFromIntent(intent))
    require(messages.size in 1..MAX_SMS_PARTS)
    var reference: Int? = null
    var encoding: Int? = null
    messages.mapIndexed { index, message ->
        require(!message.isStatusReportMessage)
        val pdu = checkNotNull(message.pdu)
        val sender = checkNotNull(message.originatingAddress)
        require(sender == messages.first().originatingAddress)
        val payload = if (format == SmsMessage.FORMAT_3GPP) gsmPayload(pdu)
            else cdmaPayload(pdu, checkNotNull(message.userData))
        val ref = payload.checkHeader(messages.size, index)
        if (index == 0) {
            reference = ref
            encoding = payload.encoding
        }
        require(ref == reference && payload.encoding == encoding)
        val text = payload.text(message.messageBody)
        require(text.isNotEmpty())
        ReceivedPart(pdu, message.timestampMillis, sender, text)
    }
} catch (_: RuntimeException) { null }

private fun ByteBuffer.octet() = get().toInt() and 255
private fun ByteBuffer.skip(bytes: Int) { position(position() + bytes) }

// Both formats carry the same concatenation elements. Android supplies
// one broadcast, never join broadcasts or reorder parts ourselves.
private class SmsPayload(
    val encoding: Int,
    private val data: ByteBuffer,
    private val header: Boolean,
    private val unicode: Boolean,
    private val byteCharset: Charset? = null,
) {
    fun checkHeader(count: Int, index: Int): Int? {
        var reference: Int? = null
        if (header) {
            val length = data.octet()
            val end = data.position() + length
            require(end < data.limit())
            while (data.position() < end) {
                val type = data.octet()
                val size = data.octet()
                require(data.position() + size <= end)
                if (type == 0 || type == 8) {
                    require(reference == null && size == if (type == 0) 3 else 4)
                    // Keep the 8-bit and 16-bit reference spaces separate.
                    reference = if (type == 0) data.octet() else 65536 + data.octet() * 256 + data.octet()
                    require(data.octet() == count && data.octet() == index + 1)
                } else data.skip(size)
            }
        }
        require(reference != null || count == 1)
        return reference
    }

    fun text(platformText: String?): String {
        // Android can include bearer padding in a byte-encoded segment
        // with a header. Decode exactly the declared bytes after the header.
        if (byteCharset != null) return try {
            byteCharset.newDecoder().decode(data).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("invalid SMS text")
        }
        if (!unicode) return checkNotNull(platformText)
        // Preserve split surrogates through reassembly. The journal
        // validates Unicode once the full message has been joined.
        require(data.remaining() % 2 == 0)
        return CharArray(data.remaining() / 2) { data.char }.concatToString()
    }
}

private fun gsmPayload(pdu: ByteArray): SmsPayload {
    val input = ByteBuffer.wrap(pdu)
    input.skip(input.octet()) // service centre address
    val flags = input.octet()
    require(flags and 3 == 0) // SMS-DELIVER
    val digits = input.octet()
    input.skip(1 + (digits + 1) / 2 + 1) // type, originating address, protocol
    val coding = input.octet()
    input.skip(7) // timestamp
    val length = input.octet()
    // 3GPP TS 23.038 §4. In the uncompressed general and automatic
    // deletion groups, bits 3 and 2 select the alphabet independently of
    // message class. The store-message waiting group 1110 always uses UCS-2.
    val group = coding ushr 4
    val unicode = when (group) {
        0, 1, 4, 5 -> coding and 0x0c == 8
        0xe -> true
        else -> false
    }
    val septets = when (group) {
        0xc, 0xd -> true
        0xe -> false
        0xf -> coding and 4 == 0
        else -> coding and 0x0c == 0
    }
    val bytes = if (septets) (length * 7 + 7) / 8 else length
    require(bytes > 0 && input.remaining() == bytes)
    return SmsPayload(coding, input.slice(), flags and 0x40 != 0, unicode)
}

// Android's 3GPP2 PDU contains an envelope followed by length-delimited
// bearer data. The Message Identifier carries the header flag. Android
// exposes the unpacked user data separately, including the header.
private fun cdmaPayload(pdu: ByteArray, userData: ByteArray): SmsPayload {
    val input = ByteBuffer.wrap(pdu)
    require(input.int == 0) // point-to-point
    input.skip(12) // teleservice, category and address attributes
    val digits = input.octet()
    input.skip(digits + 7) // address, bearer reply and cause codes
    val length = input.int
    require(length == input.remaining())
    var header: Boolean? = null
    var user: ByteBuffer? = null
    while (input.hasRemaining()) {
        val parameter = input.octet()
        val size = input.octet()
        require(size <= input.remaining())
        when (parameter) {
            0 -> {
                require(header == null && size == 3 && input.octet() ushr 4 == 1) // DELIVER
                input.skip(1)
                header = input.octet() and 8 != 0
            }
            1 -> {
                require(user == null)
                user = input.slice().apply { limit(size) }
                input.skip(size)
            }
            else -> input.skip(size)
        }
    }

    // Five encoding bits, an optional eight-bit GSM coding scheme and
    // eight bits of field count. Discard only the declared packing padding.
    val fields = checkNotNull(user)
    val prefix = fields.short.toInt() and 65535
    val encoding = prefix ushr 11
    val dcs = if (encoding == 10) (prefix ushr 3) and 255 else 0
    val count = if (encoding == 10) ((prefix and 7) shl 5) or (fields.octet() ushr 3)
        else (prefix ushr 3) and 255
    val width = when (encoding) {
        0, 5, 8 -> 8
        2, 3, 9 -> 7
        4 -> 16
        10 -> when (dcs and 12) {
            0 -> 7
            4 -> 8
            8 -> 16
            else -> error("unsupported SMS coding")
        }
        else -> error("unsupported SMS encoding")
    }
    val bits = count * width
    val bytes = (bits + 7) / 8
    val prefixBits = if (encoding == 10) 21 else 13
    require(bytes in 1..userData.size)
    require(fields.limit() == (prefixBits + bits + 7) / 8 ||
        width == 7 && fields.limit() == fields.position() + bytes)
    val data = ByteBuffer.wrap(userData, 0, bytes)
    // Unicode counts the header in whole 16-bit fields. For an odd-sized
    // header Android reads the text immediately and leaves one pad byte.
    if (header == true && width == 16 && data.get(0).toInt() and 1 == 0) data.limit(bytes - 1)
    val byteCharset = when (encoding) {
        5 -> Charset.forName("Shift_JIS")
        8 -> Charsets.ISO_8859_1
        10 -> if (width == 8) Charsets.UTF_8 else null
        else -> null
    }
    return SmsPayload((encoding shl 8) or dcs, data, checkNotNull(header), width == 16, byteCharset)
}
