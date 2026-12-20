package nl.digitalpals.link.domain

/**
 * A Gateway notification. Every push is its own notification, so “Gateway
 * paired” stays on screen when “Gateway calls on” follows it.
 */
data class GatewayAlert(val change: String, val sentAtMs: Long, val title: String, val body: String) {
    /** One notification per (change, sent_at_ms): the push's own. */
    val notificationId: Int get() = "$change|$sentAtMs".hashCode()
}

/** Shows and clears the Gateway notifications; Android's notification manager in the app. */
interface GatewayNotifier {
    fun show(alert: GatewayAlert)
    fun cancelAll() {}
}

/**
 * `gateway.changed` pushes (contract section 5): the call service tells every
 * phone that the Link Gateway was paired or removed, that one of its
 * switches changed, so a change no one expected is noticed, or that a call
 * rang only on the Pixel and never reached Link. The texts are
 * contract.GatewayAlertText word for word (the iPhone gets them in its APNs
 * alert). Each (change, sent_at_ms) is shown once.
 */
class GatewayAlerts(
    private val enrolled: () -> Boolean,
    private val dedupe: PushDedupe,
    private val saveDedupe: (Map<String, Long>) -> Unit,
    private val notifier: GatewayNotifier,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Returns the alert shown, or null when the push was ignored. */
    @Synchronized
    fun onPush(msg: PushMessage): GatewayAlert? {
        if (msg.kind != PushMessage.Kind.GATEWAY_CHANGED || !enrolled()) return null
        val change = msg.change ?: return null
        val (title, body) = text(change) ?: return null
        val now = clock()
        if (msg.expiresAtS * 1000 <= now) return null
        if (!dedupe.firstTime(msg.dedupeKey, now)) return null
        saveDedupe(dedupe.snapshot())
        val alert = GatewayAlert(change, msg.sentAtMs, title, body)
        notifier.show(alert)
        return alert
    }

    /** Sign-out: no Gateway notifications stay on screen. Synchronized with [onPush], so none posts after this. */
    @Synchronized
    fun clear() {
        notifier.cancelAll()
    }

    companion object {
        const val PAIRED = "paired"
        const val REMOVED = "removed"
        const val CALLS_ON = "calls_on"
        const val CALLS_OFF = "calls_off"
        const val SMS_ON = "sms_on"
        const val SMS_OFF = "sms_off"

        /** A call rang only on the Pixel, unanswered, and never reached Link. Not sent during quiet hours. */
        const val CALL_MISSED = "call_missed"
        const val WARNING = "warning"
        const val RECOVERED = "recovered"

        /** contract.AllGatewayChanges, in the same order. */
        val CHANGES = listOf(PAIRED, REMOVED, CALLS_ON, CALLS_OFF, SMS_ON, SMS_OFF, CALL_MISSED, WARNING, RECOVERED)

        /** contract.GatewayAlertText: title and body, or null for a change this app doesn't know. */
        fun text(change: String): Pair<String, String>? = when (change) {
            PAIRED -> "Gateway paired" to "A Pixel is now Link's Gateway. If you didn't pair it, remove it in Settings › Gateway."
            REMOVED -> "Gateway removed" to "The Pixel is no longer Link's Gateway."
            CALLS_ON -> "Gateway calls on" to "Calls can now go through the Gateway."
            CALLS_OFF -> "Gateway calls off" to "Calls no longer go through the Gateway."
            SMS_ON -> "Gateway texts on" to "Texts can now go through the Gateway."
            SMS_OFF -> "Gateway texts off" to "Texts no longer go through the Gateway."
            CALL_MISSED -> "Missed call on the Pixel" to "A call rang only on the Pixel and didn't reach Link. Check the Pixel's recent calls."
            WARNING -> "Check the Pixel" to "Open Gateway in Link to check power and device settings."
            RECOVERED -> "Pixel warning cleared" to "The Pixel no longer reports a problem with power or device settings."
            else -> null
        }
    }
}
