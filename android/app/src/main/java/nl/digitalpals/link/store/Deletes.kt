package nl.digitalpals.link.store

import android.util.Log
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import nl.digitalpals.link.api.DeletedEvent
import nl.digitalpals.link.api.HistoryDeleteRequest
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.SmsDeleteRequest
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.domain.DeleteKind
import nl.digitalpals.link.domain.DeleteOutcome
import nl.digitalpals.link.domain.DeleteRecord
import nl.digitalpals.link.domain.DeleteRules
import nl.digitalpals.link.domain.Hidden

/** The delete calls of the device API, behind an interface for tests. */
interface DeleteBackend {
    suspend fun deleteHistory(request: HistoryDeleteRequest)
    suspend fun deleteSms(request: SmsDeleteRequest)
}

class ApiDeleteBackend(private val api: LinkApi) : DeleteBackend {
    override suspend fun deleteHistory(request: HistoryDeleteRequest) = api.deleteHistory(request.callIds)
    override suspend fun deleteSms(request: SmsDeleteRequest) = api.deleteSms(request)
}

/** Where the delete records live between runs. */
interface DeleteRecords {
    fun load(): List<DeleteRecord>
    fun save(records: List<DeleteRecord>)
    fun clear()
}

/**
 * The records in app-private, no-backup storage, written atomically (temp file, rename)
 * through [writer] (off the main thread in the app, in order).
 */
class DeleteFile(private val file: File, private val writer: DiskWriter = DiskWriter.IMMEDIATE) : DeleteRecords {
    override fun load(): List<DeleteRecord> = runCatching {
        if (!file.exists()) emptyList() else LinkJson.decodeFromString(LIST, file.readText())
    }.getOrDefault(emptyList())

    override fun save(records: List<DeleteRecord>) = writer.write {
        runCatching {
            if (records.isEmpty()) {
                file.delete()
                return@write
            }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(LinkJson.encodeToString(LIST, records))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    override fun clear() = writer.write { file.delete() }

    private companion object {
        val LIST = ListSerializer(DeleteRecord.serializer())
    }
}

/** The Undo snackbar: [text] with an Undo button, for the delete [key]. */
data class UndoState(val key: String, val text: String)

data class DeletesState(
    /** The delete held for Undo, or null. */
    val undo: UndoState? = null,
    /** What every list leaves out. */
    val hidden: Hidden = Hidden.NONE,
)

/**
 * Swipe to delete, for Recents and Messages (contract 4.6, 4.7). A delete hides its
 * entries at once and is held for [undoMs] while the Undo snackbar shows; Undo just
 * forgets it, so it never needs the server. Then (or at once when the app or the
 * screen goes away, or another delete starts) it is committed: saved here and sent.
 * Without an answer it is sent again at the next refresh or foreground, hidden
 * meanwhile. A conversation is sent as the ids of its messages at the swipe, never
 * by peer, so a late send can't take texts that came after. A server from before deletes (404) leaves it deleted on this phone only.
 * A delete stays recorded until the server no longer returns its ids, so a list
 * fetched before the delete arrived can't bring the entries back. Logs carry counts.
 */
class Deletes(
    private val scope: CoroutineScope,
    private val backend: () -> DeleteBackend?,
    private val records: DeleteRecords,
    /** The messages this phone holds, for a conversation delete. */
    private val knownSms: () -> Collection<SmsMessage> = { emptyList() },
    /** Deleted on the server: drop the entries from what this phone holds. */
    private val onGone: (kind: DeleteKind, ids: Collection<String>) -> Unit = { _, _ -> },
    private val onUnauthorized: () -> Unit = {},
    private val newKey: () -> String = { UUID.randomUUID().toString() },
    private val undoMs: Long = DeleteRules.UNDO_MS,
) {
    private var list: List<DeleteRecord> = records.load().let { loaded ->
        DeleteRules.idsOnly(loaded).also { if (it != loaded) records.save(it) }
    }
    private var held: DeleteRecord? = null
    private var heldText: String = ""
    private var undoJob: Job? = null
    private val sending = HashSet<String>()
    private var generation = 0L

    private val _state = MutableStateFlow(DeletesState(hidden = DeleteRules.hidden(list)))
    val state: StateFlow<DeletesState> = _state

    /** The records committed so far (for tests and diagnostics). */
    val committed: List<DeleteRecord> get() = list

    // ---- making a delete -----------------------------------------------------------------

    /** A swiped Recents row: every call it folds. */
    fun deleteCalls(callIds: List<String>) {
        val ids = callIds.distinct()
        if (ids.isEmpty()) return
        hold(DeleteRecord(newKey(), DeleteKind.HISTORY.wire, ids), DeleteRules.undoText(DeleteKind.HISTORY, ids.size, false))
    }

    /** Long-press › Delete on one message. */
    fun deleteMessage(messageId: String) {
        hold(DeleteRecord(newKey(), DeleteKind.SMS.wire, listOf(messageId)), DeleteRules.undoText(DeleteKind.SMS, 1, false))
    }

    /** A swiped conversation: the messages with [peer] this phone holds now, by id. */
    fun deleteConversation(peer: String) {
        hold(DeleteRules.conversation(newKey(), peer, knownSms()), DeleteRules.undoText(DeleteKind.SMS, 0, true))
    }

    private fun hold(record: DeleteRecord, text: String) {
        commitNow()
        held = record
        heldText = text
        publish()
        val key = record.key
        undoJob = scope.launch {
            delay(undoMs)
            commit(key)
        }
    }

    /** Undo: the entries come back; nothing was sent. */
    fun undo() {
        if (held == null) return
        undoJob?.cancel()
        undoJob = null
        held = null
        publish()
    }

    /** The snackbar went, or the app or the screen goes away: send the held delete now. */
    fun commitNow() {
        held?.let { commit(it.key) }
    }

    private fun commit(key: String) {
        val r = held ?: return
        if (r.key != key) return
        undoJob?.cancel()
        undoJob = null
        held = null
        list = DeleteRules.capped(list + r)
        records.save(list)
        publish()
        Log.i(TAG, "delete ${r.kind}: ${r.ids.size} ids")
        send(r)
    }

    /** On a refresh, the foreground and a stream reconnect: sends what hasn't reached the server. */
    fun retry() {
        list.filter { !it.sent }.forEach(::send)
    }

    private fun send(r: DeleteRecord) {
        if (r.key in sending) return
        val b = backend() ?: return
        val kind = r.deleteKind ?: return
        val gen = generation
        sending += r.key
        scope.launch {
            val outcome = try {
                when (kind) {
                    DeleteKind.HISTORY -> DeleteRules.historyRequests(r).forEach { b.deleteHistory(it) }
                    DeleteKind.SMS -> DeleteRules.smsRequests(r).forEach { b.deleteSms(it) }
                }
                DeleteOutcome.DONE
            } catch (e: CancellationException) {
                sending -= r.key
                throw e
            } catch (e: Exception) {
                DeleteRules.outcome(e)
            }
            sending -= r.key
            if (gen != generation) return@launch
            when (outcome) {
                DeleteOutcome.DONE -> {
                    mark(r.key) { it.copy(sent = true) }
                    onGone(kind, r.ids)
                }
                DeleteOutcome.LOCAL_ONLY -> {
                    Log.i(TAG, "the server can't delete ${r.kind}: deleted on this phone only")
                    mark(r.key) { it.copy(sent = true, localOnly = true) }
                }
                DeleteOutcome.RETRY -> Log.i(TAG, "delete ${r.kind} not sent yet; trying again later")
                DeleteOutcome.SIGNED_OUT -> onUnauthorized()
            }
        }
    }

    private fun mark(key: String, change: (DeleteRecord) -> DeleteRecord) {
        val next = list.map { if (it.key == key) change(it) else it }
        if (next == list) return
        list = next
        records.save(list)
        publish()
    }

    // ---- what the server says ------------------------------------------------------------

    /** A `deleted` event: another phone (or this one) deleted these. */
    fun onServerDeleted(event: DeletedEvent) {
        val kind = DeleteKind.of(event.kind) ?: return
        if (event.ids.isEmpty()) return
        onGone(kind, event.ids)
        // Kept hidden until the server stops returning them, as a list fetched just before can still hold them.
        val hidden = _state.value.hidden
        val already = when (kind) {
            DeleteKind.HISTORY -> event.ids.all { it in hidden.historyIds }
            DeleteKind.SMS -> event.ids.all { it in hidden.smsIds }
        }
        if (already) return
        list = DeleteRules.capped(list + DeleteRecord(newKey(), kind.wire, event.ids.distinct(), sent = true))
        records.save(list)
        publish()
    }

    /** The whole history as the server returned it: sent deletes whose ids are gone are forgotten. */
    fun loadedHistory(entries: List<HistoryEntry>) = prune(DeleteRules.pruneHistory(list, entries.mapTo(HashSet()) { it.callId }))

    /** Every message, after a full load: sent deletes whose messages are gone are forgotten. */
    fun loadedSms(messages: Collection<SmsMessage>) = prune(DeleteRules.pruneSms(list, messages))

    private fun prune(next: List<DeleteRecord>) {
        if (next == list) return
        list = next
        records.save(list)
        publish()
    }

    /** Sign-out: forgets everything, held and unsent deletes too. */
    fun clear() {
        generation++
        undoJob?.cancel()
        undoJob = null
        held = null
        list = emptyList()
        sending.clear()
        records.clear()
        publish()
    }

    private fun publish() {
        val h = held
        _state.value = DeletesState(
            undo = h?.let { UndoState(it.key, heldText) },
            hidden = DeleteRules.hidden(if (h != null) list + h else list),
        )
    }

    private companion object {
        const val TAG = "LinkDelete"
    }
}
