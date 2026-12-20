package nl.digitalpals.link.gateway.contract

import java.util.Base64
import kotlinx.serialization.Serializable

const val SMS_NEXT_PATH = "/gateway/v1/sms/next"
const val SMS_INCOMING_PATH = "/gateway/v1/sms/incoming"
const val SMS_RESULT_PATH = "/gateway/v1/sms/result"
const val MAX_SMS_BYTES = 192 * 1024
const val MAX_SMS_TEXT_BYTES = 128 * 1024
const val MAX_SMS_PARTS = 255

// Only encode complete text. Reject unpaired surrogates and malformed UTF-8
// instead of silently changing the message or its identity.
private fun encodeText(value: String): String {
    val bytes = value.encodeToByteArray()
    require(bytes.size in 1..MAX_SMS_TEXT_BYTES && bytes.decodeToString() == value)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

private fun decodeText(value: String): String {
    val text = try {
        Base64.getUrlDecoder().decode(value).decodeToString()
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException()
    }
    require(encodeText(text) == value)
    return text
}

private fun checkId(binding: String, id: String) {
    require(token(binding) && token(id) && id != binding)
}

enum class SmsDecision { reject, reserve, reconcile }

@Serializable
class SmsCommand(val binding: String, val id: String, private val to: String, private val body: String) : Message {
    init {
        checkId(binding, id)
        require(recipient().let { it.startsWith("+") && dialTarget(it) })
        text()
    }

    /** Under the journal lock, after a successful lookup. Only a fresh
     * durable reservation can authorize one Android submission. */
    fun decide(currentBinding: String, routes: Routes, previous: SmsCommand?): SmsDecision = when {
        !routes.sms || binding != currentBinding -> SmsDecision.reject
        previous == null -> SmsDecision.reserve
        previous.binding == binding && previous.id == id && previous.to == to && previous.body == body ->
            SmsDecision.reconcile
        else -> SmsDecision.reject
    }

    fun recipient() = decodeText(to)
    fun text() = decodeText(body)
}

@Serializable
class SmsIncoming(
    val binding: String,
    val id: String,
    val received: Long,
    private val sender: String,
    private val body: String,
) : Message {
    init {
        checkId(binding, id)
        require(received in 1..253402300799999L && origin().encodeToByteArray().size <= 64)
        text()
    }

    fun origin() = decodeText(sender)
    fun text() = decodeText(body)

    companion object {
        /** Android supplies the complete ordered parts of one broadcast.
         * Never join separate broadcasts by sender, content or time. */
        fun received(binding: String, id: String, received: Long, sender: String, parts: List<String>): SmsIncoming =
            DialingProfile.current.incomingSms(binding, id, received, sender, parts)
    }
}

// Convert once, before the journal saves the receipt. Decoding or retrying
// a queued receipt must reproduce its original sender byte for byte.
internal fun DialingProfile.incomingSms(
    binding: String, id: String, received: Long, sender: String, parts: List<String>,
): SmsIncoming {
    require(parts.size in 1..MAX_SMS_PARTS && parts.none { it.isEmpty() })
    return SmsIncoming(binding, id, received, encodeText(incomingMobile(sender)), encodeText(parts.joinToString("")))
}

@Serializable
enum class SmsSend { uncertain, sent, failed }

@Serializable
enum class SmsDelivery { unknown, delivered, failed }

// Index by the original part number. Missing callbacks stay uncertain.
// A delivery callback can arrive before the send callback.
data class SmsPart(val send: SmsSend = SmsSend.uncertain, val delivery: SmsDelivery = SmsDelivery.unknown)

@Serializable
class SmsResult(
    val binding: String,
    val id: String,
    val parts: Int,
    val send: SmsSend,
    val delivery: SmsDelivery,
) : Message {
    init {
        checkId(binding, id)
        require(parts in 0..MAX_SMS_PARTS && (parts > 0 || send == SmsSend.failed))
        require(send == SmsSend.sent || delivery == SmsDelivery.unknown)
    }

    companion object {
        fun summarize(binding: String, id: String, parts: List<SmsPart>): SmsResult {
            require(parts.size in 1..MAX_SMS_PARTS)
            val send = when {
                parts.all { it.send == SmsSend.sent } -> SmsSend.sent
                parts.all { it.send == SmsSend.failed && it.delivery == SmsDelivery.unknown } -> SmsSend.failed
                else -> SmsSend.uncertain
            }
            val delivery = when {
                send != SmsSend.sent -> SmsDelivery.unknown
                parts.any { it.delivery == SmsDelivery.failed } -> SmsDelivery.failed
                parts.all { it.delivery == SmsDelivery.delivered } -> SmsDelivery.delivered
                else -> SmsDelivery.unknown
            }
            return SmsResult(binding, id, parts.size, send, delivery)
        }
    }
}

/** A restriction on protected messages can delay broadcasts even with
 * both permissions. It gives no evidence about any particular message. */
enum class ProtectedTexts { may_be_delayed, unrestricted, unknown }

data class SmsAccess(
    val unlocked: Boolean,
    val canSend: Boolean,
    val canReceive: Boolean,
    val nativeAccess: Signal,
    val protectedTexts: ProtectedTexts,
) {
    fun signal() = when {
        !unlocked -> Signal.needs_unlock
        !canSend || !canReceive -> Signal.needs_permission
        else -> nativeAccess
    }
}
