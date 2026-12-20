package nl.digitalpals.link.domain

/**
 * A notice that another phone changed Link's shared settings. Every push is its own
 * notification, as for the Gateway: “Quiet hours on” stays when “Quiet hours off” follows.
 */
data class ServerAlert(val change: String, val sentAtMs: Long, val title: String, val body: String) {
    /** One notification per (change, sent_at_ms): the push's own. */
    val notificationId: Int get() = "$change|$sentAtMs".hashCode()
}

/** Shows and clears the settings and phone notices; Android's notification manager in the app. */
interface ServerNotifier {
    fun show(alert: ServerAlert)

    /** Clears them all, or all but the phone notices when [keepPhones]. */
    fun cancelAll(keepPhones: Boolean = false) {}
}

/**
 * `server.changed` pushes (docs/server-settings.md, sections A and B): the call service tells
 * the other phones when one changed quiet hours, battery care, transcripts, the assistant or the phones, or restarted the server, so a change no
 * one expected is noticed. `phone_disabled` and `phone_removed` also reach the phone they are
 * about. The
 * texts are contract.ServerAlertText word for word (the iPhone gets them in its APNs alert),
 * with the Gateway notices' dedupe and expiry: each (server_change, sent_at_ms) is shown once,
 * an expired one never. A value this app has no words for shows nothing; the caller still
 * reloads the settings.
 */
class ServerAlerts(
    private val enrolled: () -> Boolean,
    private val dedupe: PushDedupe,
    private val saveDedupe: (Map<String, Long>) -> Unit,
    private val notifier: ServerNotifier,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Returns the alert shown, or null when the push was ignored. */
    @Synchronized
    fun onPush(msg: PushMessage): ServerAlert? {
        if (msg.kind != PushMessage.Kind.SERVER_CHANGED || !enrolled()) return null
        val change = msg.serverChange ?: return null
        val (title, body) = text(change) ?: return null
        val now = clock()
        if (msg.expiresAtS * 1000 <= now) return null
        if (!dedupe.firstTime(msg.dedupeKey, now)) return null
        saveDedupe(dedupe.snapshot())
        val alert = ServerAlert(change, msg.sentAtMs, title, body)
        notifier.show(alert)
        return alert
    }

    /**
     * Sign-out: no settings notices stay on screen. Synchronized with [onPush], so none posts
     * after this. Signed out by the server ([keepPhones]), the phone notices stay: “Phone
     * removed” is why.
     */
    @Synchronized
    fun clear(keepPhones: Boolean = false) {
        notifier.cancelAll(keepPhones)
    }

    companion object {
        const val QUIET_HOURS_ON = "quiet_hours_on"
        const val QUIET_HOURS_SCHEDULED = "quiet_hours_scheduled"
        const val QUIET_HOURS_OFF = "quiet_hours_off"
        const val BATTERY_CARE_ON = "battery_care_on"
        const val BATTERY_CARE_OFF = "battery_care_off"
        const val TRANSCRIPTS_ON = "transcripts_on"
        const val TRANSCRIPTS_OFF = "transcripts_off"
        const val RECEPTIONIST_ON = "receptionist_on"
        const val RECEPTIONIST_OFF = "receptionist_off"
        const val PHONE_ADDED = "phone_added"
        const val PHONE_DISABLED = "phone_disabled"
        const val PHONE_ENABLED = "phone_enabled"
        const val PHONE_REMOVED = "phone_removed"
        const val ENROLLMENT_CODE_CREATED = "enrollment_code_created"
        const val OPENAI_UNAVAILABLE = "openai_unavailable"
        const val TRANSCRIPTION_STALLED = "transcription_stalled"
        const val SUMMARIES_FAILING = "summaries_failing"
        const val BUDGET_WARNING = "budget_warning"
        const val AI_SETTINGS = "ai_settings"
        const val SERVER_RESTART = "server_restart"

        /** contract.ServerChange values this app has words for, in contract.AllServerChanges order. */
        val CHANGES = listOf(
            QUIET_HOURS_ON, QUIET_HOURS_OFF, QUIET_HOURS_SCHEDULED, BATTERY_CARE_ON, BATTERY_CARE_OFF,
            TRANSCRIPTS_ON, TRANSCRIPTS_OFF, RECEPTIONIST_ON, RECEPTIONIST_OFF, PHONE_ADDED, PHONE_DISABLED, PHONE_ENABLED, PHONE_REMOVED, ENROLLMENT_CODE_CREATED,
            SERVER_RESTART, OPENAI_UNAVAILABLE, TRANSCRIPTION_STALLED, SUMMARIES_FAILING, BUDGET_WARNING, AI_SETTINGS,
        )

        /** A notice about quiet hours: a tap opens their screen. */
        fun aboutQuietHours(change: String): Boolean = change.startsWith("quiet_hours_")

        /** A notice about the Pixel's battery care: a tap opens Settings › Gateway. */
        fun aboutBatteryCare(change: String): Boolean = change.startsWith("battery_care_")

        /** A notice about transcripts: a tap opens Settings, where their switch is. */
        fun aboutTranscripts(change: String): Boolean = change.startsWith("transcripts_")

        /** A notice about the assistant: a tap opens Settings, where its section is. */
        fun aboutReceptionist(change: String): Boolean = change.startsWith("receptionist_")

        fun aboutAi(change: String): Boolean = when (change) {
            OPENAI_UNAVAILABLE, TRANSCRIPTION_STALLED, SUMMARIES_FAILING, BUDGET_WARNING, AI_SETTINGS -> true
            else -> false
        }

        /**
         * A notice about the phones: a tap opens Settings › Phones, and the app checks this
         * phone itself, because `phone_disabled` and `phone_removed` also reach the phone they
         * are about. These stay on screen when the server signs this phone out: they say why.
         */
        fun aboutPhones(change: String): Boolean = change.startsWith("phone_") || change == ENROLLMENT_CODE_CREATED

        /** A notice about the Link server itself: another phone restarted the call service or Asterisk; a tap opens Link › Link server. */
        fun aboutServer(change: String): Boolean = change.startsWith("server_")

        /** contract.ServerAlertText: title and body, or null for a change this app doesn't know. */
        fun text(change: String): Pair<String, String>? = when (change) {
            QUIET_HOURS_ON -> "Quiet hours on" to
                "Changed on another phone. Calls are silenced unless you allow Favourites."
            QUIET_HOURS_SCHEDULED -> "Quiet hours scheduled" to
                "Changed on another phone. During quiet hours, only allowed Favourites can ring."
            QUIET_HOURS_OFF -> "Quiet hours off" to "Changed on another phone. Your phones ring again."
            BATTERY_CARE_ON -> "Battery care on" to
                "Changed on another phone. The Pixel gateway stops charging at the set level to keep its battery healthy."
            BATTERY_CARE_OFF -> "Battery care off" to "Changed on another phone. The Pixel gateway charges to 100% again."
            TRANSCRIPTS_ON -> "Transcripts on" to
                "Changed on another phone. Calls are now recorded, transcribed and summarised at home, and the audio is deleted afterwards."
            TRANSCRIPTS_OFF -> "Transcripts off" to "Changed on another phone. Calls are no longer recorded or transcribed."
            RECEPTIONIST_ON -> "Assistant on" to
                "Changed on another phone. The assistant answers calls you don't pick up and takes a message."
            RECEPTIONIST_OFF -> "Assistant off" to "Changed on another phone. Calls you don't pick up go to voicemail again."
            PHONE_ADDED -> "Phone added" to
                "A new phone can now use Link. If you didn't add it, remove it in Settings › Phones."
            PHONE_DISABLED -> "Phone disabled" to
                "Changed on another phone. A phone was disabled and can't use Link until it is enabled again."
            PHONE_ENABLED -> "Phone enabled" to "Changed on another phone. A disabled phone can use Link again."
            PHONE_REMOVED -> "Phone removed" to
                "Changed on another phone. A removed phone must pair again to use Link."
            ENROLLMENT_CODE_CREATED -> "Code to add a phone" to
                "Made on another phone. For the next 10 minutes it can add a phone to Link at home."
            OPENAI_UNAVAILABLE -> "Assistant unavailable" to
                "Link could not reach OpenAI. Check the assistant in Link."
            TRANSCRIPTION_STALLED -> "Check transcription" to
                "The AI worker may be offline or falling behind. Check Link AI."
            SUMMARIES_FAILING -> "Summaries delayed" to
                "Several attempts to summarise a call failed. Check the AI worker."
            BUDGET_WARNING -> "OpenAI budget warning" to
                "Estimated usage has reached 80% of your monthly budget."
            AI_SETTINGS -> "Assistant settings changed" to
                "Another phone changed call rules, retention or cost settings."
            SERVER_RESTART -> "Link server restarting" to
                "Restarted from another phone. Calls and texts can pause for up to a minute."
            else -> null
        }
    }
}
