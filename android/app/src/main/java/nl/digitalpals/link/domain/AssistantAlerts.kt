package nl.digitalpals.link.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.CallState
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.DeviceCallState
import nl.digitalpals.link.api.Presentation

/** A notice that the assistant took a message: one per call, with the contract's fixed words. */
data class AssistantAlert(val callId: String, val title: String, val body: String) {
    /** One notification per call. */
    val notificationId: Int get() = callId.hashCode()
}

/** Shows and clears the assistant's notices; Android's notification manager in the app. */
interface AssistantNotifier {
    fun show(alert: AssistantAlert)
    fun cancelAll() {}
}

/**
 * `assistant.message` pushes (contract 5.6): the assistant took a message on a call nobody
 * picked up. The push carries only the call id; the notice has fixed words
 * ([ReceptionistRules.ALERT_TITLE], [ReceptionistRules.ALERT_BODY]) and opens the call's detail,
 * which reads the message from the history. Each call is shown once, an expired push never.
 */
class AssistantAlerts(
    private val enrolled: () -> Boolean,
    private val dedupe: PushDedupe,
    private val saveDedupe: (Map<String, Long>) -> Unit,
    private val notifier: AssistantNotifier,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Returns the alert shown, or null when the push was ignored. */
    @Synchronized
    fun onPush(msg: PushMessage): AssistantAlert? {
        if (msg.kind != PushMessage.Kind.ASSISTANT_MESSAGE || !enrolled()) return null
        val now = clock()
        if (msg.expiresAtS * 1000 <= now) return null
        if (!dedupe.firstTime(msg.dedupeKey, now)) return null
        saveDedupe(dedupe.snapshot())
        val alert = AssistantAlert(msg.callId, ReceptionistRules.ALERT_TITLE, ReceptionistRules.ALERT_BODY)
        notifier.show(alert)
        return alert
    }

    /** Sign-out: no assistant notices stay on screen. Synchronized with [onPush], so none posts after this. */
    @Synchronized
    fun clear() {
        notifier.cancelAll()
    }
}

/**
 * The `assistant.answered` notification (contract 5.7): who the assistant answers, as this phone
 * names them ([title] and [body] when it knows the caller, else the contract's neutral words).
 * A suspected spam call (4.19) has the contract's own words, and the caller as [caller] beside
 * them. [expiresAtMs]: when the push's lifetime ends, and the notification with it.
 */
data class AnsweringAlert(
    val callId: String,
    val title: String,
    val body: String,
    /** The caller was named (a contact or the number): the lock screen shows the neutral words instead. */
    val private: Boolean,
    val expiresAtMs: Long,
    /** The call carries the suspected spam label: “Suspected spam call”. */
    val suspectedSpam: Boolean = false,
    /** With [suspectedSpam]: who calls, as this phone names them (never on the lock screen); null when it can't. */
    val caller: String? = null,
) {
    val notificationId: Int get() = callId.hashCode()

    /** Never the name or the number. */
    override fun toString(): String = "AnsweringAlert(call=$callId, private=$private, spam=$suspectedSpam)"
}

/** Posts and removes the `assistant.answered` notifications; Android's notification manager in the app. */
interface AnsweringNotifier {
    fun show(alert: AnsweringAlert)
    fun cancel(callId: String)
    fun cancelAll()
}

/**
 * `assistant.answered` pushes (contract 5.7): the assistant answers a call, on its own, because
 * a phone sent it there, or because Link did for a suspected spam call (4.19). Once per call ((call_id, kind)), never when expired, never when the live
 * view already shows the call, and nothing for a call that ended or a phone took meanwhile. The
 * caller is read from Link ([call], briefly) and named from the address book ([contacts]); when
 * that fails, the contract's neutral words. Tapping the notification opens the live view.
 */
class AssistantAnswering(
    private val enrolled: () -> Boolean,
    private val dedupe: PushDedupe,
    private val saveDedupe: (Map<String, Long>) -> Unit,
    private val notifier: AnsweringNotifier,
    /** GET /v1/calls/{call_id}; throws its error (ApiException 404: the call is gone). */
    private val call: suspend (String) -> CallView,
    private val contacts: suspend (String) -> ContactMatch?,
    private val liveShows: (String) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    /** Bumped at sign-out: a lookup still out then posts nothing. */
    private var generation = 0L

    /**
     * Calls that ended or a phone took ([over]): a lookup still out for one posts nothing. The
     * newest [OVER_KEPT] only: the push comes once per call, within minutes.
     */
    private val gone = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean = size > OVER_KEPT
    }

    /** Returns the alert shown, or null when the push was ignored. */
    suspend fun onPush(msg: PushMessage): AnsweringAlert? {
        if (msg.kind != PushMessage.Kind.ASSISTANT_ANSWERED || !enrolled()) return null
        val now = clock()
        val expiresAtMs = msg.expiresAtS * 1000
        if (expiresAtMs <= now) return null
        if (!dedupe.firstTime(msg.dedupeKey, now)) return null
        saveDedupe(dedupe.snapshot())
        val started = synchronized(lock) {
            if (msg.callId in gone) return null
            generation
        }
        if (liveShows(msg.callId)) return null
        val view = try {
            withTimeoutOrNull(LOOKUP_MS) { call(msg.callId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            // Gone (404): it ended long ago, or isn't one this phone sees. Anything else: neutral words.
            if (e.httpStatus == 404) return null
            null
        } catch (e: Exception) {
            null
        }
        if (view != null && done(view)) return null
        val number = view?.remote?.shownNumber
        val name = number?.let { n -> runCatching { contacts(n) }.getOrNull()?.name }
        val who = when {
            name != null -> name
            number != null -> PhoneFormat.display(number)
            view?.remote?.presentationValue == Presentation.RESTRICTED -> "Withheld number"
            else -> null
        }
        // The push says so, or the call view does (a phone that only reads the label).
        val spam = msg.suspectedSpam || view?.suspectedSpam == true
        val alert = when {
            spam -> AnsweringAlert(
                msg.callId, ReceptionistRules.SPAM_ANSWERING_TITLE, ReceptionistRules.SPAM_ANSWERING_BODY,
                private = who != null, expiresAtMs = expiresAtMs, suspectedSpam = true, caller = who,
            )
            who != null -> AnsweringAlert(msg.callId, ReceptionistRules.ANSWERING_TITLE, who, private = true, expiresAtMs = expiresAtMs)
            else -> AnsweringAlert(
                msg.callId, ReceptionistRules.ANSWERING_ALERT_TITLE, ReceptionistRules.ANSWERING_ALERT_BODY,
                private = false, expiresAtMs = expiresAtMs,
            )
        }
        synchronized(lock) {
            if (generation != started || msg.callId in gone || !enrolled() || liveShows(msg.callId)) return null
            notifier.show(alert)
        }
        return alert
    }

    /** The live view shows the call: its notification goes (one still being looked up checks [liveShows]). */
    fun shown(callId: String) {
        notifier.cancel(callId)
    }

    /**
     * The call ended or a phone took it: its notification goes, and one still being looked up
     * never posts. Under the same lock as posting, so neither slips between the other's check
     * and its act.
     */
    fun over(callId: String) {
        synchronized(lock) {
            gone[callId] = Unit
            notifier.cancel(callId)
        }
    }

    /** Sign-out: no notice stays, and none still on its way posts. */
    fun clear() {
        synchronized(lock) {
            generation++
            gone.clear()
            notifier.cancelAll()
        }
    }

    /** Ended, or a phone took it. */
    private fun done(v: CallView): Boolean =
        v.stateValue == CallState.ENDED ||
            v.deviceValue == DeviceCallState.ANSWERED ||
            v.deviceValue == DeviceCallState.ANSWERED_ELSEWHERE

    companion object {
        /** How long the caller lookup may take before the neutral words post. */
        const val LOOKUP_MS = 4_000L

        /** Calls [over] remembers. */
        const val OVER_KEPT = 64
    }
}
