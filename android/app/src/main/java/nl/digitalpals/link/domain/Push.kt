package nl.digitalpals.link.domain

import nl.digitalpals.link.api.EndReason
import nl.digitalpals.link.api.wireEnum

/** A decoded FCM data message (contract section 5; fixtures push_fcm_*.json). */
data class PushMessage(
    val kind: Kind,
    val callId: String,
    val expiresAtS: Long,
    val sentAtMs: Long,
    val reason: EndReason?,
    val messageId: String? = null,
    /** `call.incoming` only: the caller's number encrypted with this phone's push key (5.1), as sent. */
    val caller: String? = null,
    /** `line.status` only: one of [LineAlerts.ISSUES]. */
    val issue: String? = null,
    /** `line.status` only: `down` or `restored`. */
    val status: String? = null,
    /** `gateway.changed` only: one of [GatewayAlerts.CHANGES]. */
    val change: String? = null,
    /** `server.changed` only: as sent, also a value this app has no words for ([ServerAlerts.CHANGES]). */
    val serverChange: String? = null,
    /**
     * `call.incoming`: the ring of a call the assistant put through (contract 4.16), a second
     * ring of the same call. `call.ended`: the end of that screened ring (an ended push without
     * it is about the first ring only). The caller's name and reason are never in the push: the
     * app reads them from the call view.
     */
    val screened: Boolean = false,
    /**
     * `assistant.answered` only: the call carried the suspected spam label when the assistant
     * answered it (contract 4.19, 5.7). Its notification says “Suspected spam call”.
     */
    val suspectedSpam: Boolean = false,
    /**
     * `call.incoming`: the ring it starts; `call.ended`: the ring it ends (contract 4.2, Rings).
     * 1, or a later ring with [screened]. Null from a server before rings: [screened] then tells
     * the rings apart, as before.
     */
    val ring: Int? = null,
) {
    enum class Kind(val wire: String) {
        INCOMING("call.incoming"),
        ENDED("call.ended"),
        SMS_RECEIVED("sms.received"),
        LINE_STATUS("line.status"),
        GATEWAY_CHANGED("gateway.changed"),
        SERVER_CHANGED("server.changed"),

        /** The assistant took a message (contract 5.6): only the call id; the message is read in the history. */
        ASSISTANT_MESSAGE("assistant.message"),

        /** The assistant answers a call (contract 5.7): only the call id; never rings. */
        ASSISTANT_ANSWERED("assistant.answered"),
    }

    /**
     * Once per (call_id, kind), (message_id, kind), for line.status
     * (issue, status, sent_at_ms), for gateway.changed (change, sent_at_ms) and for
     * server.changed (server_change, sent_at_ms). A screened ring and its end are their own
     * (call_id, kind): the second ring of a call is not a repeat of the first.
     */
    val dedupeKey: String
        get() = when (kind) {
            Kind.SMS_RECEIVED -> "${messageId.orEmpty()}|${kind.wire}"
            Kind.LINE_STATUS -> "$issue|$status|$sentAtMs|${kind.wire}"
            Kind.GATEWAY_CHANGED -> "$change|$sentAtMs|${kind.wire}"
            Kind.SERVER_CHANGED -> "$serverChange|$sentAtMs|${kind.wire}"
            Kind.INCOMING, Kind.ENDED -> if (screened) screenedKey(callId, kind) else "$callId|${kind.wire}"
            else -> "$callId|${kind.wire}"
        }

    /** Never prints the encrypted caller. */
    override fun toString(): String =
        "PushMessage(kind=${kind.wire}, call=$callId, message=$messageId, issue=$issue, status=$status, change=$change, serverChange=$serverChange, caller=${caller != null}, screened=$screened, ring=$ring, spam=$suspectedSpam)"

    companion object {
        private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

        /**
         * The dedupe key of the screened ring's [kind] (`call.incoming`, and the `call.ended`
         * that stops it): apart from the first ring's, as the contract's delivery ids are.
         */
        fun screenedKey(callId: String, kind: Kind): String = "$callId|screened|${kind.wire}"

        /** Returns null for anything Link must ignore: unknown `v` or kind, bad ids or times. */
        fun parse(data: Map<String, String>): PushMessage? {
            if (data["v"] != "1") return null
            val kind = Kind.entries.firstOrNull { it.wire == data["kind"] } ?: return null
            val expires = data["expires_at"]?.toLongOrNull() ?: return null
            val sent = data["sent_at_ms"]?.toLongOrNull() ?: 0L
            // contract.ParseFCMData: suspected_spam is "1" or absent, and only on assistant.answered;
            // anything else is no valid push, whatever its kind.
            val spam = data["suspected_spam"]
            if (spam != null && (kind != Kind.ASSISTANT_ANSWERED || spam != "1")) return null
            // contract.ParseFCMData: ring is a whole number from 1, written plainly ("2", never "02" or
            // "+2"), and only on call.incoming and call.ended; anything else is no valid push.
            val ringText = data["ring"]
            val ring = ringText?.let { r -> r.toIntOrNull()?.takeIf { it >= 1 && it.toString() == r } ?: return null }
            if (ring != null && kind != Kind.INCOMING && kind != Kind.ENDED) return null
            if (kind == Kind.SMS_RECEIVED) {
                val msgId = data["message_id"]?.takeIf { UUID_RE.matches(it) } ?: return null
                return PushMessage(kind, callId = "", expiresAtS = expires, sentAtMs = sent, reason = null, messageId = msgId)
            }
            if (kind == Kind.LINE_STATUS) {
                // An issue or status this app has no words for is ignored, like an unknown kind.
                val issue = data["issue"]?.takeIf { it in LineAlerts.ISSUES } ?: return null
                val status = data["status"]?.takeIf { it == LineAlerts.DOWN || it == LineAlerts.RESTORED } ?: return null
                return PushMessage(kind, callId = "", expiresAtS = expires, sentAtMs = sent, reason = null, issue = issue, status = status)
            }
            if (kind == Kind.GATEWAY_CHANGED) {
                // A change this app has no words for is ignored, like an unknown kind.
                val change = data["change"]?.takeIf { it in GatewayAlerts.CHANGES } ?: return null
                return PushMessage(kind, callId = "", expiresAtS = expires, sentAtMs = sent, reason = null, change = change)
            }
            if (kind == Kind.SERVER_CHANGED) {
                // Kept whatever the value: one this app has no words for shows nothing but still reloads the settings.
                val serverChange = data["server_change"]?.takeIf { it.isNotEmpty() }
                return PushMessage(kind, callId = "", expiresAtS = expires, sentAtMs = sent, reason = null, serverChange = serverChange)
            }
            val callId = data["call_id"]?.takeIf { UUID_RE.matches(it) } ?: return null
            val reason = data["reason"]?.let { wireEnum(it, EndReason.UNKNOWN) }
            if (kind == Kind.ENDED && reason == null) return null
            val caller = if (kind == Kind.INCOMING) data["caller"]?.takeIf { it.isNotEmpty() } else null
            // FCM data values are strings: "1" for true (contract 5).
            val screened = (kind == Kind.INCOMING || kind == Kind.ENDED) && data["screened"] == "1"
            // The first ring is never screened, a later one always is (contract PushMessage.Validate).
            if (ring != null && screened != (ring > 1)) return null
            return PushMessage(kind, callId, expires, sent, reason, caller = caller, screened = screened, suspectedSpam = spam == "1", ring = ring)
        }
    }
}

/**
 * Handles each (call_id, kind) once (contract section 5, app obligations).
 * Entries are forgotten after [keepMs]; the set is small and persisted by the
 * caller through [snapshot] / [restore].
 */
class PushDedupe(private val keepMs: Long = 24 * 60 * 60 * 1000L) {
    private val seen = LinkedHashMap<String, Long>()

    @Synchronized
    fun firstTime(key: String, nowMs: Long): Boolean {
        prune(nowMs)
        if (seen.containsKey(key)) return false
        seen[key] = nowMs
        return true
    }

    @Synchronized
    fun seen(key: String, nowMs: Long): Boolean {
        prune(nowMs)
        return seen.containsKey(key)
    }

    @Synchronized
    fun snapshot(): Map<String, Long> = LinkedHashMap(seen)

    @Synchronized
    fun restore(entries: Map<String, Long>, nowMs: Long) {
        seen.clear(); seen.putAll(entries); prune(nowMs)
    }

    private fun prune(nowMs: Long) {
        seen.entries.removeAll { nowMs - it.value > keepMs }
    }
}

/** What to do with a push, decided before anything is shown. */
enum class PushAction { RING, STOP_RINGING, IGNORE }

object PushPolicy {
    /**
     * Ring for a fresh call.incoming; stop for call.ended. A repeat, a call
     * already known, or an incoming push whose ring deadline has passed is ignored.
     */
    fun decide(msg: PushMessage, firstTime: Boolean, callKnown: Boolean, nowMs: Long): PushAction = when {
        !firstTime -> PushAction.IGNORE
        msg.kind == PushMessage.Kind.SMS_RECEIVED || msg.kind == PushMessage.Kind.LINE_STATUS ||
            msg.kind == PushMessage.Kind.GATEWAY_CHANGED || msg.kind == PushMessage.Kind.SERVER_CHANGED ||
            msg.kind == PushMessage.Kind.ASSISTANT_MESSAGE || msg.kind == PushMessage.Kind.ASSISTANT_ANSWERED -> PushAction.IGNORE
        msg.kind == PushMessage.Kind.ENDED -> PushAction.STOP_RINGING
        callKnown -> PushAction.IGNORE
        msg.expiresAtS * 1000 <= nowMs -> PushAction.IGNORE
        else -> PushAction.RING
    }
}
