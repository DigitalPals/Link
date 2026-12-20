package nl.digitalpals.link.domain

import java.time.Instant
import kotlinx.serialization.Serializable
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.HistoryDeleteRequest
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.SmsDeleteRequest
import nl.digitalpals.link.api.SmsMessage

/** What a delete removes: entries of the shared call history, or SMS messages (contract 4.6, 4.7). */
enum class DeleteKind(val wire: String) {
    HISTORY("history"),
    SMS("sms"),
    ;

    companion object {
        fun of(wire: String): DeleteKind? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * One delete made on this phone: a swiped Recents row (every call it folds), a
 * swiped conversation (the ids of its messages on this phone at the swipe), or one
 * message. It hides [ids] here at once; once committed (the Undo snackbar has gone)
 * it is sent as exactly those ids, and kept until the server no longer returns them,
 * so a list fetched before the delete reached the server can't bring them back.
 */
@Serializable
data class DeleteRecord(
    val key: String,
    /** [DeleteKind.wire]. */
    val kind: String,
    /** Call ids or message ids. */
    val ids: List<String>,
    /**
     * Only in a conversation delete from an older build, which the server took by peer:
     * with [upTo], that peer's messages created up to then (ISO) stay hidden until the
     * server no longer returns any. Never sent: an unsent one only sends its [ids]
     * ([DeleteRules.idsOnly]), so a late retry can't take texts that came after the swipe.
     */
    val peer: String? = null,
    val upTo: String? = null,
    /** The server took it (204), or can't (an older server, 404): nothing more to send. */
    val sent: Boolean = false,
    /** An older server: deleted on this phone only. */
    val localOnly: Boolean = false,
) {
    val deleteKind: DeleteKind? get() = DeleteKind.of(kind)

    override fun toString(): String = "DeleteRecord($key, $kind, ${ids.size} ids, conversation=${peer != null}, sent=$sent)"
}

/** What the lists leave out: the deletes held for Undo, waiting to be sent, or sent and not yet gone. */
data class Hidden(
    val historyIds: Set<String> = emptySet(),
    val smsIds: Set<String> = emptySet(),
    /** Conversations: peer to the newest created_at hidden. */
    val smsPeers: Map<String, Instant> = emptyMap(),
) {
    val empty: Boolean get() = historyIds.isEmpty() && smsIds.isEmpty() && smsPeers.isEmpty()

    fun history(entries: List<HistoryEntry>): List<HistoryEntry> =
        if (historyIds.isEmpty()) entries else entries.filterNot { it.callId in historyIds }

    fun hides(m: SmsMessage): Boolean {
        if (m.messageId in smsIds) return true
        val upTo = smsPeers[m.peer] ?: return false
        val at = SmsRules.parse(m.createdAt) ?: return true
        return !at.isAfter(upTo)
    }

    fun sms(messages: Map<String, SmsMessage>): Map<String, SmsMessage> =
        if (smsIds.isEmpty() && smsPeers.isEmpty()) messages else messages.filterValues { !hides(it) }

    companion object {
        val NONE = Hidden()
    }
}

/** How a delete request ended. */
enum class DeleteOutcome {
    /** 204: deleted for both phones. */
    DONE,

    /** The server has no delete (404): kept hidden on this phone only. */
    LOCAL_ONLY,

    /** No answer, a server error or a rate limit: sent again at the next refresh or foreground. */
    RETRY,

    /** 401: the phone is signed out. */
    SIGNED_OUT,
}

/** The delete rules, pure and unit tested. */
object DeleteRules {
    /** How long Undo is offered before the delete is sent. */
    const val UNDO_MS = 5_000L

    /** At most this many records are kept; the oldest sent ones go first. */
    const val MAX_RECORDS = 200

    fun hidden(records: Collection<DeleteRecord>): Hidden {
        if (records.isEmpty()) return Hidden.NONE
        val history = HashSet<String>()
        val sms = HashSet<String>()
        val peers = HashMap<String, Instant>()
        for (r in records) {
            when (r.deleteKind) {
                DeleteKind.HISTORY -> history += r.ids
                DeleteKind.SMS -> {
                    sms += r.ids
                    val peer = r.peer
                    val upTo = SmsRules.parse(r.upTo)
                    if (peer != null && upTo != null) peers[peer] = maxOf(upTo, peers[peer] ?: upTo)
                }
                null -> Unit
            }
        }
        return Hidden(history, sms, peers)
    }

    /**
     * A conversation delete: the exact ids of [peer]'s messages on this phone now. A
     * message that comes later, or that the server holds and this phone hasn't loaded,
     * isn't in it, so it is never deleted unseen.
     */
    fun conversation(key: String, peer: String, messages: Collection<SmsMessage>): DeleteRecord =
        DeleteRecord(key, DeleteKind.SMS.wire, messages.filter { it.peer == peer }.map { it.messageId })

    /**
     * Records read from disk: an unsent conversation delete of an older build keeps
     * only the ids it recorded at the swipe (it is sent and hidden by those alone), so
     * it can't become a peer-wide delete of texts that came later. Sent ones stay: the
     * server already deleted by peer, and they are forgotten as before ([pruneSms]).
     */
    fun idsOnly(records: List<DeleteRecord>): List<DeleteRecord> = records.map { r ->
        if (r.deleteKind == DeleteKind.SMS && !r.sent && (r.peer != null || r.upTo != null)) r.copy(peer = null, upTo = null) else r
    }

    /** The history requests for [record], at most [HistoryDeleteRequest.MAX_IDS] ids each. */
    fun historyRequests(record: DeleteRecord): List<HistoryDeleteRequest> =
        record.ids.distinct().chunked(HistoryDeleteRequest.MAX_IDS).map(::HistoryDeleteRequest)

    /**
     * The SMS requests for [record]: exactly its recorded ids, at most
     * [SmsDeleteRequest.MAX_IDS] at a time, also for a conversation. Never `{"peer"}`:
     * sent late or again (after no answer, at the next foreground), a delete by peer
     * would also take texts that reached the server after the swipe.
     */
    fun smsRequests(record: DeleteRecord): List<SmsDeleteRequest> =
        record.ids.distinct().chunked(SmsDeleteRequest.MAX_IDS).map { SmsDeleteRequest(messageIds = it) }

    /** Maps a delete request's failure to what happens next. */
    fun outcome(e: Throwable): DeleteOutcome = when {
        e is ApiException && e.httpStatus == 401 -> DeleteOutcome.SIGNED_OUT
        // An older server has no such endpoint; a refusal of the request itself won't change on a retry.
        e is ApiException && (e.httpStatus == 404 || e.httpStatus == 400 || e.httpStatus == 405 || e.httpStatus == 413 || e.httpStatus == 422) ->
            DeleteOutcome.LOCAL_ONLY
        // No answer, a pin mismatch, 5xx, 429, a paused phone: the same request later.
        else -> DeleteOutcome.RETRY
    }

    /**
     * After a full history load: a sent record keeps only the ids the server still
     * returns, and goes when none is left. Unsent records stay: the server still has them.
     */
    fun pruneHistory(records: List<DeleteRecord>, returnedIds: Set<String>): List<DeleteRecord> = records.mapNotNull { r ->
        if (r.deleteKind != DeleteKind.HISTORY || !r.sent) return@mapNotNull r
        val left = r.ids.filter { it in returnedIds }
        if (left.isEmpty()) null else r.copy(ids = left)
    }

    /**
     * After a full SMS load: as [pruneHistory]; a conversation stays while a message of it up to its time comes back.
     * One pass over [returned]: per peer, its oldest message's created_at. A conversation's
     * peer still has a message up to [DeleteRecord.upTo] exactly when that oldest one is.
     */
    fun pruneSms(records: List<DeleteRecord>, returned: Collection<SmsMessage>): List<DeleteRecord> {
        if (records.none { it.deleteKind == DeleteKind.SMS && it.sent }) return records.toList()
        val ids = HashSet<String>(returned.size * 2)
        val oldestByPeer = HashMap<String, Instant>()
        for (m in returned) {
            ids += m.messageId
            // A created_at that doesn't read never counts as "up to" (as before).
            val at = SmsRules.parse(m.createdAt) ?: continue
            val cur = oldestByPeer[m.peer]
            if (cur == null || at.isBefore(cur)) oldestByPeer[m.peer] = at
        }
        return records.mapNotNull { r ->
            if (r.deleteKind != DeleteKind.SMS || !r.sent) return@mapNotNull r
            val left = r.ids.filter { it in ids }
            val upTo = SmsRules.parse(r.upTo)
            val peerLeft = r.peer != null && upTo != null && oldestByPeer[r.peer]?.isAfter(upTo) == false
            when {
                peerLeft -> r.copy(ids = left)
                left.isEmpty() -> null
                else -> r.copy(ids = left, peer = null, upTo = null)
            }
        }
    }

    /** Keeps the newest [MAX_RECORDS] (records are in the order made); unsent ones are never dropped. */
    fun capped(records: List<DeleteRecord>): List<DeleteRecord> {
        var over = records.size - MAX_RECORDS
        if (over <= 0) return records
        return records.filter { r ->
            if (over > 0 && r.sent) {
                over--
                false
            } else {
                true
            }
        }
    }

    /** The Undo snackbar's words. */
    fun undoText(kind: DeleteKind, count: Int, conversation: Boolean): String = when {
        conversation -> "Conversation deleted"
        kind == DeleteKind.HISTORY -> if (count == 1) "Call deleted" else "$count calls deleted"
        else -> if (count == 1) "Message deleted" else "$count messages deleted"
    }
}
