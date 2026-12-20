package nl.digitalpals.link.store

import android.util.Log
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.SendSmsRequest
import nl.digitalpals.link.api.SmsAvailability
import nl.digitalpals.link.api.SmsLimits
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.SmsMessagesResponse
import nl.digitalpals.link.api.SmsStatus
import nl.digitalpals.link.api.SmsSyncResponse
import nl.digitalpals.link.domain.Busy
import nl.digitalpals.link.domain.PendingSend
import nl.digitalpals.link.domain.SmsRules

/** The SMS part of the device API, behind an interface for tests. */
interface SmsBackend {
    val deviceId: String
    suspend fun list(limit: Int, before: String?): SmsMessagesResponse
    suspend fun get(messageId: String): SmsMessage
    suspend fun send(to: String, body: String, idempotencyKey: String): SmsMessage
    suspend fun checkSend(key: String): SmsMessage
    suspend fun reconcile(messageId: String): SmsMessage
    suspend fun retry(messageId: String): SmsMessage
    suspend fun sync(): SmsSyncResponse
}

/**
 * [read] for the GETs; [write] has a long read timeout, because the server answers a send
 * only once the Pixel has taken it or the wait ran out: a slow send isn't a lost one.
 */
class ApiSmsBackend(override val deviceId: String, private val read: LinkApi, private val write: LinkApi) : SmsBackend {
    override suspend fun list(limit: Int, before: String?) = read.smsMessages(limit, before)
    override suspend fun get(messageId: String) = read.smsMessage(messageId).message
    override suspend fun send(to: String, body: String, idempotencyKey: String) = write.sendSms(SendSmsRequest(to, body), idempotencyKey).message
    override suspend fun checkSend(key: String) = write.checkSms(key).message
    override suspend fun reconcile(messageId: String) = write.reconcileSms(messageId).message
    override suspend fun retry(messageId: String) = write.retrySms(messageId).message
    override suspend fun sync() = write.syncSms()
}

/** This phone's unread markers (docs/sms.md 5.4): times only, no bodies. */
interface SmsMarks {
    var readUpTo: Map<String, Instant>
    var baseline: Instant?
}

/** Android's message notifications; a no-op in tests. */
interface SmsNotifier {
    /**
     * Posts [message]. [stillWanted] is asked again right before posting: the
     * contact lookup in between may take a moment, and the conversation may be
     * opened meanwhile.
     */
    fun show(message: SmsMessage, stillWanted: () -> Boolean = { true }) {}

    /** The push came but the message couldn't be fetched. */
    fun showUnknown() {}
    fun cancel(peer: String) {}
    fun cancelAll() {}

    companion object {
        val NONE = object : SmsNotifier {}
    }
}

data class MessagesState(
    val messages: Map<String, SmsMessage> = emptyMap(),
    /** Null until the first answer. */
    val status: SmsAvailability? = null,
    val limits: SmsLimits = SmsLimits(),
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    /** The last request found no Link server. */
    val offline: Boolean = false,
    val pending: List<PendingSend> = emptyList(),
    /** By message id or pending key. */
    val busy: Map<String, Busy> = emptyMap(),
    val notes: Map<String, String> = emptyMap(),
    val readUpTo: Map<String, Instant> = emptyMap(),
    val baseline: Instant? = null,
) {
    val unread: Int get() = SmsRules.unreadCount(messages.values, readUpTo, baseline)

    /** Whether the composer may send (docs/sms.md 5.1 status table). */
    val canCompose: Boolean
        get() = status != SmsAvailability.UNCONFIGURED && status != SmsAvailability.UNSUPPORTED

    /** The banner over Messages, or null. */
    val banner: String?
        get() = when {
            status == SmsAvailability.UNCONFIGURED -> "Texts are off or the Pixel isn't set up yet."
            status == SmsAvailability.UNSUPPORTED -> "The Pixel can't send or receive SMS."
            offline -> "Can't reach the Link server. At home on Wi-Fi, or Tailscale on?"
            status == SmsAvailability.UNAVAILABLE -> "Can't reach the Pixel for SMS right now."
            else -> null
        }
}

/**
 * The shared inbox on this phone (docs/sms.md section 5): loads and merges messages, sends
 * with an Idempotency-Key per tap, shows a lost answer as “Not sure it was sent”, checks
 * before any retry, keeps the unread markers, and turns pushes into notifications.
 * Message bodies are never logged.
 */
class Messages(
    private val scope: CoroutineScope,
    private val backend: () -> SmsBackend?,
    private val marks: SmsMarks,
    private val notifier: SmsNotifier = SmsNotifier.NONE,
    private val onUnauthorized: () -> Unit = {},
    private val now: () -> Instant = Instant::now,
    private val newKey: () -> String = { UUID.randomUUID().toString() },
    /** Every message, after the first load or one that read to the last page (the deletes forget what is gone). */
    private val onFullLoad: (List<SmsMessage>) -> Unit = {},
) {
    private val _state = MutableStateFlow(MessagesState(readUpTo = marks.readUpTo, baseline = marks.baseline))
    val state: StateFlow<MessagesState> = _state

    /** Message ids a send's answer already gave us: never matched to another send. */
    private val claimed = HashSet<String>()

    /** When each message id was first seen, as a counter (for [PendingSend.seenBefore]). */
    private val firstSeen = HashMap<String, Long>()
    private var seenCounter = 0L
    private val notified = HashSet<String>()
    private val fetchingPush = HashMap<String, Any>()
    // Android replaces the previous notification for a peer. Deleting an older
    // message must leave a newer alert for the same conversation alone.
    private val alertByPeer = HashMap<String, String>()
    private var loadJob: Job? = null

    /** The running load has asked for its first page. */
    private var listing = false

    /** A refresh came while a load was reading: it may have read before what the refresh is for, so one more follows. */
    private var loadAgain = false

    /** Message ids deleted while the running load reads: what it fetched before can't bring them back. */
    private val droppedWhileLoading = HashSet<String>()
    private var fullyLoaded = false
    private var visiblePeer: String? = null
    private var generation = 0L

    /** True while the app is on screen. */
    var foreground: Boolean = false

    // ---- loading -------------------------------------------------------------------------

    /**
     * On launch, foreground, opening Messages and a stream reconnect. Loads run one at a
     * time; one asked for while a load is reading runs once more after it, as that load
     * may have read pages before a delete the refresh is meant to catch.
     */
    fun refresh() {
        startLoad()
    }

    private fun startLoad(): Job {
        loadJob?.let { running ->
            if (running.isActive) {
                if (listing) loadAgain = true
                return running
            }
        }
        val gen = generation
        val job = scope.launch {
            do {
                loadAgain = false
                load()
            } while (loadAgain && gen == generation)
        }
        loadJob = job
        return job
    }

    /** Pull to refresh: the server takes in what the Pixel has passed on now, then the list reloads. */
    fun pullToRefresh() {
        scope.launch {
            val gen = generation
            val b = backend() ?: return@launch
            _state.update { it.copy(refreshing = true) }
            try {
                b.sync()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (gen != generation) return@launch
                if (e.httpStatus == 401) {
                    onUnauthorized()
                    return@launch
                }
            } catch (e: Exception) {
                // The list load below reports the server as out of reach.
            }
            if (gen != generation) return@launch
            // A load reading now may have read before the sync: startLoad runs one more.
            startLoad().join()
        }
    }

    /**
     * One load (through [startLoad] only). First: up to 1000 messages. Later: the newest
     * 100, then older pages until they reach the oldest message this phone holds, so a
     * message deleted on the other phone while this one wasn't listening goes, on any
     * page. Merged by id; what came in meanwhile (stream, push, a send) stays.
     */
    private suspend fun load() {
        val gen = generation
        val b = backend() ?: return
        _state.update { it.copy(refreshing = true) }
        // What was here before the list was asked for: only these can have been deleted meanwhile.
        val held = _state.value.messages
        val before0 = held.keys.toHashSet()
        val oldestHeld = SmsRules.oldestMillis(held.values)
        droppedWhileLoading.clear()
        listing = true
        try {
            val full = !fullyLoaded
            val cap = if (full) MAX_MESSAGES else MAX_MESSAGES + before0.size
            val fetched = mutableListOf<SmsMessage>()
            var first: SmsMessagesResponse? = null
            var before: String? = null
            var lastPage = false
            val seenCursors = HashSet<String>()
            do {
                val limit = if (full || first != null) FULL_PAGE else REFRESH_PAGE
                val page = b.list(limit = limit, before = before)
                if (gen != generation) return
                if (first == null) first = page
                if (page.messages.isEmpty()) {
                    lastPage = true
                    break
                }
                fetched += page.messages
                val next = page.nextBefore
                lastPage = next == null
                before = if (next != null && seenCursors.add(next)) next else null
                val more = full || !SmsRules.reaches(page.messages, oldestHeld)
            } while (more && before != null && fetched.size < cap)
            if (gen != generation) return
            fullyLoaded = true
            val page = first!!
            if (marks.baseline == null) marks.baseline = SmsRules.baselineOf(fetched)
            val dropped = droppedWhileLoading.toHashSet()
            val fresh = if (dropped.isEmpty()) fetched else fetched.filterNot { it.messageId in dropped }
            val gone = SmsRules.missingFromLoad(before0, _state.value.messages.values, fetched, lastPage)
            if (gone.isNotEmpty()) {
                Log.i(TAG, "${gone.size} messages deleted elsewhere")
                cancelDeletedAlerts(gone)
            }
            _state.update {
                it.copy(
                    messages = merge(if (gone.isEmpty()) it.messages else it.messages - gone, fresh),
                    busy = if (gone.isEmpty()) it.busy else it.busy - gone,
                    notes = if (gone.isEmpty()) it.notes else it.notes - gone,
                    status = page.statusValue,
                    limits = page.limits,
                    loaded = true,
                    refreshing = false,
                    offline = false,
                    baseline = marks.baseline,
                )
            }
            afterChange()
            if (full || lastPage) onFullLoad(fetched)
        } catch (e: CancellationException) {
            if (gen == generation) _state.update { it.copy(refreshing = false) }
            throw e
        } catch (e: ApiException) {
            if (gen != generation) return
            _state.update { it.copy(refreshing = false, loaded = true, offline = false) }
            if (e.httpStatus == 401) onUnauthorized()
        } catch (e: Exception) {
            if (gen != generation) return
            _state.update { it.copy(refreshing = false, loaded = true, offline = true) }
        } finally {
            if (gen == generation) {
                listing = false
                droppedWhileLoading.clear()
            }
        }
    }

    // ---- sending -------------------------------------------------------------------------

    /** Sends [body] (normalized) to [to] (E.164); returns the send's key. */
    fun send(to: String, body: String): String {
        val key = newKey()
        val p = PendingSend(key, to, body, now(), PendingSend.State.SENDING, seenBefore = seenCounter)
        _state.update { it.copy(pending = it.pending + p) }
        scope.launch { post(key, checking = false) }
        return key
    }

    /** “Check now” after no answer: look up the key without submitting the text. */
    fun checkPending(key: String) {
        if (key in _state.value.busy || _state.value.pending.none { it.key == key && it.state == PendingSend.State.UNSURE }) return
        scope.launch { post(key, checking = true) }
    }

    /** “Try again” after a definite refusal (nothing was sent): the same key again. */
    fun tryAgainPending(key: String) {
        if (key in _state.value.busy || _state.value.pending.none { it.key == key && it.state == PendingSend.State.NOT_SENT }) return
        scope.launch { post(key, checking = false) }
    }

    fun deletePending(key: String) {
        _state.update { s -> s.copy(pending = s.pending.filterNot { it.key == key }, notes = s.notes - key, busy = s.busy - key) }
    }

    private suspend fun post(key: String, checking: Boolean) {
        val gen = generation
        val p = _state.value.pending.firstOrNull { it.key == key } ?: return
        if (key in _state.value.busy || p.lookupClosed || checking != (p.state == PendingSend.State.UNSURE)) return
        val b = backend() ?: return
        _state.update { s ->
            s.copy(
                pending = if (checking) s.pending else s.pending.map { if (it.key == key) it.copy(state = PendingSend.State.SENDING, reason = null) else it },
                busy = if (checking) s.busy + (key to Busy.CHECKING) else s.busy - key,
                notes = s.notes - key,
            )
        }
        try {
            val m = if (checking) b.checkSend(key) else b.send(p.peer, p.body, key)
            if (gen != generation) return
            claimed += m.messageId
            _state.update { s ->
                s.copy(
                    messages = merge(s.messages, listOf(m)),
                    pending = s.pending.filterNot { it.key == key },
                    busy = s.busy - key,
                    offline = false,
                )
            }
            Log.i(TAG, "sms ${m.status}")
            afterChange()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (gen != generation) return
            if (e.httpStatus == 401) {
                onUnauthorized()
                return
            }
            if (checking || e.code == "sms_send_unknown") {
                val closed = e.httpStatus == 409 && e.code == "sms_send_unknown"
                setPending(key, PendingSend.State.UNSURE, SmsRules.unconfirmed, lookupClosed = closed)
            } else if (SmsRules.ambiguous(e.httpStatus, e.code)) {
                setPending(key, PendingSend.State.UNSURE, null)
            } else {
                setPending(key, PendingSend.State.NOT_SENT, SmsRules.errorText(e.code, e.retryAfterS))
                if (e.code == "sms_already_sent") refresh()
            }
            Log.i(TAG, "sms send refused: ${e.httpStatus} ${e.code}")
        } catch (e: Exception) {
            if (gen != generation) return
            setPending(key, PendingSend.State.UNSURE, if (checking) SmsRules.unconfirmed else null)
            _state.update { it.copy(offline = true) }
            Log.i(TAG, "sms send: no answer (${e.javaClass.simpleName})")
        }
    }

    private fun setPending(key: String, state: PendingSend.State, reason: String?, lookupClosed: Boolean = false) {
        _state.update { s ->
            s.copy(
                pending = s.pending.map { if (it.key == key) it.copy(state = state, reason = reason, lookupClosed = lookupClosed) else it },
                busy = s.busy - key,
            )
        }
    }

    /** “Check now” on an uncertain message: the server checks what the Pixel reported for it; never sends. */
    fun check(messageId: String) {
        if (messageId in _state.value.busy) return
        scope.launch {
            val gen = generation
            val b = backend() ?: return@launch
            startBusy(messageId, Busy.CHECKING)
            val note = try {
                val m = b.reconcile(messageId)
                if (gen != generation) return@launch
                upsert(m)
                if (m.statusValue == SmsStatus.UNCERTAIN) "Still not confirmed. Link checks again shortly." else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (gen != generation) return@launch
                if (e.httpStatus == 401) {
                    onUnauthorized()
                    return@launch
                }
                if (e.httpStatus == 404) refresh()
                SmsRules.errorText(e.code, e.retryAfterS)
            } catch (e: Exception) {
                if (gen != generation) return@launch
                OFFLINE_NOTE
            }
            if (gen == generation) endBusy(messageId, note)
        }
    }

    /** “Try again” on a message the server marked failed. */
    fun retry(messageId: String) {
        if (messageId in _state.value.busy) return
        scope.launch {
            val gen = generation
            val b = backend() ?: return@launch
            startBusy(messageId, Busy.SENDING)
            val note = try {
                val m = b.retry(messageId)
                if (gen != generation) return@launch
                upsert(m)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (gen != generation) return@launch
                if (e.httpStatus == 401) {
                    onUnauthorized()
                    return@launch
                }
                when {
                    e.code == "sms_reconcile_required" -> "Still checking with the Pixel. Try again in a moment."
                    e.code == "sms_already_sent" || e.code == "sms_invalid_state" || e.httpStatus == 404 -> {
                        reload(messageId, gen)
                        null
                    }
                    SmsRules.ambiguous(e.httpStatus, e.code) -> {
                        reload(messageId, gen)
                        "Not sure it was sent. Check again in a moment."
                    }
                    else -> SmsRules.errorText(e.code, e.retryAfterS)
                }
            } catch (e: Exception) {
                if (gen != generation) return@launch
                OFFLINE_NOTE
            }
            if (gen == generation) endBusy(messageId, note)
        }
    }

    private suspend fun reload(messageId: String, gen: Long) {
        val b = backend() ?: return
        try {
            val m = b.get(messageId)
            if (gen != generation) return
            upsert(m)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (gen == generation) refresh()
        }
    }

    private fun startBusy(id: String, busy: Busy) = _state.update { it.copy(busy = it.busy + (id to busy), notes = it.notes - id) }

    private fun endBusy(id: String, note: String?) = _state.update {
        it.copy(busy = it.busy - id, notes = if (note != null) it.notes + (id to note) else it.notes - id)
    }

    // ---- deletes ---------------------------------------------------------------------------

    /**
     * Messages deleted on the server (by either phone): [ids]. Their notifications go
     * too, and a load reading now can't bring them back.
     */
    fun drop(ids: Collection<String>) {
        val gone = ids.toHashSet()
        if (gone.isEmpty()) return
        if (listing) droppedWhileLoading += gone
        cancelDeletedAlerts(gone)
        _state.update { s ->
            s.copy(messages = s.messages - gone, busy = s.busy - gone, notes = s.notes - gone)
        }
    }

    private fun cancelDeletedAlerts(ids: Set<String>) {
        // A push for a deleted id can still be waiting for its GET response.
        ids.forEach { fetchingPush.remove(it) }
        val messages = _state.value.messages
        for (peer in ids.mapNotNullTo(HashSet()) { messages[it]?.peer }) {
            val alert = alertByPeer[peer]
            if (alert != null && alert !in ids) continue
            alertByPeer.remove(peer)
            notifier.cancel(peer)
        }
    }

    // ---- stream and push -----------------------------------------------------------------

    /** An `sms` event from the stream. */
    fun onEvent(message: SmsMessage) = upsert(message)

    /** An `sms.received` FCM push: fetch the message, then notify unless its conversation is on screen. */
    fun onPush(messageId: String) {
        scope.launch {
            val gen = generation
            val b = backend() ?: return@launch
            val fetch = Any()
            if (fetchingPush.putIfAbsent(messageId, fetch) != null) return@launch
            try {
                val m = b.get(messageId)
                if (gen != generation || fetchingPush[messageId] !== fetch) return@launch
                upsert(m)
                if (m.directionValue == Direction.INBOUND && notified.add(m.messageId) && !onScreen(m.peer)) {
                    alertByPeer[m.peer] = m.messageId
                    notifier.show(m) { alertByPeer[m.peer] == m.messageId && !onScreen(m.peer) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (gen != generation || fetchingPush[messageId] !== fetch) return@launch
                when (e.httpStatus) {
                    401 -> onUnauthorized()
                    404 -> drop(listOf(messageId))
                    else -> if (notified.add(messageId)) notifier.showUnknown()
                }
            } catch (e: Exception) {
                if (gen != generation || fetchingPush[messageId] !== fetch) return@launch
                if (notified.add(messageId)) notifier.showUnknown()
            } finally {
                fetchingPush.remove(messageId, fetch)
            }
        }
    }

    // ---- unread --------------------------------------------------------------------------

    private fun onScreen(peer: String): Boolean = foreground && visiblePeer == peer

    /** The conversation on screen while the app is resumed, or null: it's kept read. */
    fun setVisible(peer: String?) {
        visiblePeer = peer
        if (peer != null) markRead(peer)
    }

    fun markRead(peer: String) {
        notifier.cancel(peer)
        val newest = _state.value.messages.values
            .filter { it.peer == peer && it.directionValue == Direction.INBOUND }
            .mapNotNull { SmsRules.parse(it.createdAt) }
            .maxOrNull() ?: return
        val current = _state.value.readUpTo[peer]
        if (current != null && !newest.isAfter(current)) return
        val next = _state.value.readUpTo + (peer to newest)
        marks.readUpTo = next
        _state.update { it.copy(readUpTo = next) }
    }

    // ---- sign-out ------------------------------------------------------------------------

    /** Forgets every message, send and marker on this phone (the prefs are cleared by the account). */
    fun clear() {
        generation++
        loadJob?.cancel()
        loadJob = null
        listing = false
        loadAgain = false
        droppedWhileLoading.clear()
        fullyLoaded = false
        claimed.clear()
        firstSeen.clear()
        notified.clear()
        fetchingPush.clear()
        alertByPeer.clear()
        visiblePeer = null
        _state.value = MessagesState()
        notifier.cancelAll()
    }

    // ---- internals -----------------------------------------------------------------------

    private fun upsert(m: SmsMessage) {
        _state.update { it.copy(messages = merge(it.messages, listOf(m))) }
        afterChange()
    }

    /**
     * Adds or replaces by id; an older copy (by updated_at) never replaces a newer one.
     * Returns [current] itself when nothing changed, so a refresh that finds the same
     * messages doesn't redraw the lists.
     */
    private fun merge(current: Map<String, SmsMessage>, incoming: List<SmsMessage>): Map<String, SmsMessage> {
        if (incoming.isEmpty()) return current
        var out: LinkedHashMap<String, SmsMessage>? = null
        seenCounter++
        for (m in incoming) {
            val old = (out ?: current)[m.messageId]
            if (old == m) continue
            if (old == null) firstSeen.putIfAbsent(m.messageId, seenCounter)
            val keep = old != null && (SmsRules.parse(old.updatedAt)?.let { o -> SmsRules.parse(m.updatedAt)?.isBefore(o) } ?: false)
            if (!keep) (out ?: LinkedHashMap(current).also { out = it })[m.messageId] = m
        }
        return out ?: current
    }

    /** Answer-less sends whose message turned up take its place; the open conversation stays read. */
    private fun afterChange() {
        val s = _state.value
        val self = backend()?.deviceId
        val matches = SmsRules.matchPending(s.pending, s.messages.values, self, claimed, firstSeen)
        if (matches.isNotEmpty()) {
            claimed += matches.values.map { it.messageId }
            _state.update { st -> st.copy(pending = st.pending.filterNot { it.key in matches }, busy = st.busy - matches.keys, notes = st.notes - matches.keys) }
        }
        val peer = visiblePeer
        if (peer != null && foreground) markRead(peer)
    }

    companion object {
        private const val TAG = "LinkSms"
        private const val FULL_PAGE = 200
        private const val REFRESH_PAGE = 100
        private const val MAX_MESSAGES = 1000
        const val OFFLINE_NOTE = "Can't reach the Link server. At home on Wi-Fi, or Tailscale on?"
    }
}
