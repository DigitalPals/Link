package nl.digitalpals.link.domain

/** A line alert notification: the same id for every status of one issue, so “restored” replaces “down”. */
data class LineAlert(val issue: String, val status: String, val title: String, val body: String) {
    val notificationId: Int get() = LineAlerts.notificationId(issue)

    /** “restored” is good news: shown without sound or vibration (as on the iPhone); “down” alerts. */
    val silent: Boolean get() = status == LineAlerts.RESTORED
}

/** Shows and clears the Line status notifications; Android's notification manager in the app. */
interface LineNotifier {
    fun show(alert: LineAlert)
    fun cancelAll() {}
}

/** Per issue, the `sent_at_ms` of the last alert shown (app-private preferences in the app). */
interface LineMarks {
    var shown: Map<String, Long>
}

/**
 * `line.status` pushes (contract section 5.3): the call service announces an
 * issue `down` after 3 minutes and `restored` after 1 minute good. The texts
 * are contract.LineAlertText word for word (the iPhone gets them in its APNs
 * alert). Each (issue, status, sent_at_ms) is shown once; a transition older
 * than the one already shown for that issue (a late retry) is not shown again.
 */
class LineAlerts(
    private val enrolled: () -> Boolean,
    private val dedupe: PushDedupe,
    private val saveDedupe: (Map<String, Long>) -> Unit,
    private val notifier: LineNotifier,
    private val marks: LineMarks,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Returns the alert shown, or null when the push was ignored. */
    @Synchronized
    fun onPush(msg: PushMessage): LineAlert? {
        if (msg.kind != PushMessage.Kind.LINE_STATUS || !enrolled()) return null
        val issue = msg.issue ?: return null
        val status = msg.status ?: return null
        val now = clock()
        if (msg.expiresAtS * 1000 <= now) return null
        if (!dedupe.firstTime(msg.dedupeKey, now)) return null
        saveDedupe(dedupe.snapshot())
        val last = marks.shown[issue]
        if (last != null && msg.sentAtMs < last) return null
        val (title, body) = text(issue, status) ?: return null
        marks.shown = marks.shown + (issue to msg.sentAtMs)
        val alert = LineAlert(issue, status, title, body)
        notifier.show(alert)
        return alert
    }

    /**
     * Sign-out: no line alerts stay on screen. Synchronized with [onPush], so a
     * push being handled meanwhile can't write its mark back or post after this.
     */
    @Synchronized
    fun clear() {
        marks.shown = emptyMap()
        notifier.cancelAll()
    }

    companion object {
        /** The Pixel isn't connected to Link for calls (the wire name stays). */
        const val TRUNK_UNREGISTERED = "trunk_unregistered"
        const val ASTERISK_UNREACHABLE = "asterisk_unreachable"
        const val SMS_UNAVAILABLE = "sms_unavailable"
        const val GATEWAY_NO_SERVICE = "gateway_no_service"
        const val DOWN = "down"
        const val RESTORED = "restored"

        /** contract.AllLineIssues, in the same order. */
        val ISSUES = listOf(TRUNK_UNREGISTERED, ASTERISK_UNREACHABLE, SMS_UNAVAILABLE, GATEWAY_NO_SERVICE)

        /** One notification per issue. */
        fun notificationId(issue: String): Int = ISSUES.indexOf(issue) + 1

        /** contract.LineAlertText: title and body, or null for an issue or status this app doesn't know. */
        fun text(issue: String, status: String): Pair<String, String>? = when (status) {
            DOWN -> when (issue) {
                TRUNK_UNREGISTERED -> "Calls can't reach you" to "The Gateway isn't connected to Link for calls. Calls to your mobile number won't ring your phones."
                ASTERISK_UNREACHABLE -> "Calls can't reach you" to "The call service lost Asterisk. Calls won't ring your phones."
                SMS_UNAVAILABLE -> "Texts aren't working" to "Link can't send or receive texts through the Pixel."
                GATEWAY_NO_SERVICE -> "Calls can't reach you" to "The Pixel has no mobile signal. Calls to your number go to voicemail."
                else -> null
            }
            RESTORED -> when (issue) {
                TRUNK_UNREGISTERED -> "Pixel reconnected for calls" to "The Pixel is connected to Link for calls again."
                ASTERISK_UNREACHABLE -> "Asterisk reconnected" to "The call service reaches Asterisk again."
                SMS_UNAVAILABLE -> "Texts work again" to "Link can send and receive texts again."
                GATEWAY_NO_SERVICE -> "Mobile signal restored" to "The Pixel has mobile signal again."
                else -> null
            }
            else -> null
        }
    }
}
