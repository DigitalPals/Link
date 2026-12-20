package nl.digitalpals.link.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.SmsStatus

/** Why a body can't be sent (the server's 422 codes, docs/sms.md 5.2). */
enum class BodyProblem(val code: String) {
    EMPTY("sms_body_empty"),
    TOO_LONG("sms_body_too_long"),
    UNSUPPORTED("sms_body_unsupported_chars"),
}

/** A body as the composer sees it: the text the server would store, its length, and what's wrong with it. */
data class BodyCheck(val normalized: String, val count: Int, val max: Int, val problem: BodyProblem?) {
    val ok: Boolean get() = problem == null

    /** The line under the composer; nothing for an empty body (Send is simply off). */
    val message: String?
        get() = when (problem) {
            BodyProblem.TOO_LONG -> "Too long for one SMS: $count of $max characters."
            BodyProblem.UNSUPPORTED -> "Emoji and some symbols can't be sent by SMS."
            BodyProblem.EMPTY, null -> null
        }
}

/** A send that is still this phone's own: no message from the server yet (docs/sms.md 5.3). */
data class PendingSend(
    /** The Idempotency-Key; every try of this send reuses it. */
    val key: String,
    /** E.164, as sent in `to`. */
    val peer: String,
    /** Normalized, as sent in `body`. */
    val body: String,
    val startedAt: Instant,
    val state: State,
    /** A refusal or a failed check. */
    val reason: String? = null,
    /** The store's message counter at the tap: only messages first seen after it can be this send's. */
    val seenBefore: Long = 0,
    val lookupClosed: Boolean = false,
) {
    enum class State { SENDING, UNSURE, NOT_SENT }
}

/** A running action on a bubble. */
enum class Busy { CHECKING, SENDING }

enum class Tone { NORMAL, WARN, ERROR }

enum class BubbleAction(val label: String) {
    /** POST …/reconcile: checks what the Pixel reported for the send, never sends. */
    CHECK_SERVER("Check now"),

    /** POST …/retry of a message the server marked failed. */
    RETRY_SERVER("Try again"),

    /** POST /v1/sms/check with the original key, after no answer. */
    CHECK_PENDING("Check now"),

    /** The same POST with the same key, after a definite refusal. */
    TRY_AGAIN_PENDING("Try again"),
    DELETE_PENDING("Delete"),
}

sealed interface ThreadItem {
    val key: String

    data class Day(val label: String) : ThreadItem {
        override val key: String get() = "day:$label"
    }

    data class Bubble(
        override val key: String,
        val messageId: String?,
        val pendingKey: String?,
        val outgoing: Boolean,
        val body: String,
        val status: String,
        val tone: Tone,
        val actions: List<BubbleAction> = emptyList(),
        val note: String? = null,
    ) : ThreadItem
}

data class ConversationRow(
    /** The server's `peer`: E.164 for numbers, the sender's name otherwise. */
    val peer: String,
    val title: String,
    /** The last message, or the trouble line. */
    val preview: String,
    val previewTone: Tone,
    val time: String,
    val unread: Int,
    val lastAt: Instant,
)

/**
 * The Messages screens' rules, pure and unit tested: the SMS limits (70 UTF-16 BMP characters,
 * no emoji; a port of contract.ValidateSMSBody, run against
 * server/callsvc/contract/testdata/sms_body_rules.json),
 * the recipient words, the conversation list, the bubbles and their actions, unread
 * markers, and matching an answer-less send to the message the server recorded.
 */
object SmsRules {
    const val unconfirmed = "Couldn’t confirm delivery. Check the Pixel before sending again."
    const val DEFAULT_MAX = 70

    /** How long before the tap a matching message may have been created (phone and server clocks differ). */
    private val MATCH_SLACK = java.time.Duration.ofMinutes(2)

    private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

    fun normalize(raw: String): String = raw.replace("\r\n", "\n").replace('\r', '\n')

    /** Checks a body the way the server will: same normalization, order of checks and counting. */
    fun checkBody(raw: String, max: Int = DEFAULT_MAX): BodyCheck {
        val norm = normalize(raw)
        val count = norm.codePointCount(0, norm.length)
        val problem = when {
            hasLoneSurrogate(norm) -> BodyProblem.UNSUPPORTED
            isGoBlank(norm) -> BodyProblem.EMPTY
            !allAllowed(norm) -> BodyProblem.UNSUPPORTED
            count > max -> BodyProblem.TOO_LONG
            else -> null
        }
        return BodyCheck(if (problem == null) norm else "", count, max, problem)
    }

    private fun hasLoneSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return true
                i += 2
                continue
            }
            if (Character.isLowSurrogate(c)) return true
            i++
        }
        return false
    }

    /** Go's strings.TrimSpace(s) == "": unicode.IsSpace for every rune. */
    private fun isGoBlank(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (!isGoSpace(cp)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    private fun isGoSpace(cp: Int): Boolean = when (cp) {
        '\t'.code, '\n'.code, 0x0B, 0x0C, '\r'.code, ' '.code, 0x85, 0xA0 -> true
        0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        in 0x2000..0x200A -> true
        else -> false
    }

    private fun allAllowed(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (!allowed(cp)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    /** contract.allowedSMSRune, line by line. */
    private fun allowed(r: Int): Boolean {
        if (r == '\n'.code) return true
        if (r > 0xFFFF) return false
        if (r < 0x20 || r in 0x7F..0x9F || r == 0xFFFD) return false
        return when {
            r == 0x200D || r == 0x20E3 -> false
            r in 0xFE00..0xFE0F -> false
            r in 0x2600..0x27BF -> false
            r == 0x231A || r == 0x231B || r in 0x23E9..0x23F3 || r in 0x23F8..0x23FA -> false
            r == 0x25AA || r == 0x25AB || r == 0x25B6 || r == 0x25C0 || r in 0x25FB..0x25FE -> false
            r == 0x2934 || r == 0x2935 || r in 0x2B05..0x2B07 || r == 0x2B1B || r == 0x2B1C || r == 0x2B50 || r == 0x2B55 -> false
            r == 0x3030 || r == 0x303D || r == 0x3297 || r == 0x3299 -> false
            else -> true
        }
    }

    // ---- recipients ------------------------------------------------------------------------

    /** The Pixel accepts full numbers for SMS. Voicemail is a call-only destination. */
    fun recipient(raw: String): NumberCheck = recipient(raw, DialingProfile.current)

    internal fun recipient(raw: String, profile: DialingProfile): NumberCheck {
        val check = NumberRules.normalizeOutbound(raw, profile)
        return if (check is NumberCheck.Allowed && check.e164 == NumberRules.VOICEMAIL) {
            NumberCheck.Refused(NumberRefusal.NOT_ALLOWED)
        } else {
            check
        }
    }

    /** The keypad's refusals, in texting words (docs/sms.md 5.2). */
    fun refusalText(r: NumberRefusal): String = when (r) {
        NumberRefusal.EMERGENCY -> "Emergency numbers can't be texted from Link."
        NumberRefusal.PREMIUM -> "Premium-rate numbers can't be texted from Link."
        NumberRefusal.INTERNATIONAL -> DialingProfile.current.destinationHint
        NumberRefusal.NOT_ALLOWED -> "This number can't be texted from Link."
        NumberRefusal.INVALID -> "That isn't a phone number."
    }

    /** Why this conversation can't be answered, or null when it can. */
    fun replyBlock(peer: String): String? = when (val c = recipient(peer)) {
        is NumberCheck.Allowed -> null
        is NumberCheck.Refused -> if (peer.any { it.isLetter() }) "You can't reply to $peer." else refusalText(c.reason)
    }

    /** The number the call button dials, when the pilot allows calling it. */
    fun callable(peer: String): String? = (NumberRules.normalizeOutbound(peer) as? NumberCheck.Allowed)?.e164

    /** A peer that is a number (not a sender's name such as “Odido”). */
    fun isNumber(peer: String): Boolean = peer.isNotEmpty() && peer.all { it.isDigit() || it == '+' }

    /**
     * Messages search: a conversation whose title (a contact's or sender's name)
     * matches by [ContactSearch.name], or whose number matches by [ContactSearch.number].
     */
    fun search(rows: List<ConversationRow>, query: String): List<ConversationRow> {
        if (query.isBlank()) return rows
        val q = ContactSearch.Query(query)
        return rows.filter { q.name(it.title) || (isNumber(it.peer) && q.number(ContactNumber.key(it.peer))) }
    }

    /** “06 1234 5678” for a number, the sender's name as it is otherwise. */
    fun title(peer: String): String = if (isNumber(peer)) PhoneFormat.format(PhoneFormat.toNational(peer)) else peer

    /** “Mobile” or “Landline” under a number in the conversation's title. */
    fun subtitle(peer: String): String? = if (isNumber(peer)) PhoneFormat.kindLabel(peer) else null

    /** The contact's name for a numeric peer, else [title]. Senders with a name (“Odido”) never match a contact. */
    fun title(peer: String, contacts: ContactLookup): String = contact(peer, contacts)?.name ?: title(peer)

    /** Under a contact's name: the number and its label (“06 1234 5678 · Mobile”); else [subtitle]. */
    fun subtitle(peer: String, contacts: ContactLookup): String? =
        contact(peer, contacts)?.let { PhoneFormat.numberLine(peer, it.label) } ?: subtitle(peer)

    private fun contact(peer: String, contacts: ContactLookup): ContactMatch? = if (isNumber(peer)) contacts.find(peer) else null

    // ---- errors ----------------------------------------------------------------------------

    /** The reason after “Not sent ·” or in a note, for a server error code (docs/sms.md 5.3). */
    fun errorText(code: String, retryAfterS: Int? = null): String {
        NumberRefusal.fromCode(code)?.let { return refusalText(it) }
        BodyProblem.entries.firstOrNull { it.code == code }?.let {
            return when (it) {
                BodyProblem.EMPTY -> "Type a message first."
                BodyProblem.TOO_LONG -> "Too long for one SMS."
                BodyProblem.UNSUPPORTED -> "Emoji and some symbols can't be sent by SMS."
            }
        }
        return when (code) {
            "sms_unavailable" -> "Couldn't reach the Pixel."
            "sms_unsupported" -> "The Pixel can't send SMS."
            "rate_limited" -> "Too many messages in a short time. Try again in ${retryAfterS ?: 60} s."
            "device_disabled" -> "This phone is paused on the server."
            "sms_reconcile_required" -> "An earlier try with the same text is still being checked. Try again in a moment."
            "sms_already_sent" -> "An earlier try with the same text was sent after all."
            else -> "The server refused it ($code)."
        }
    }

    /**
     * True when a refused send may have reached the Pixel anyway: a server error other
     * than its own “not sent” answers. Those become “Not sure it was sent”.
     */
    fun ambiguous(httpStatus: Int, code: String): Boolean =
        httpStatus >= 500 && !(httpStatus == 503 && (code == "sms_unavailable" || code == "sms_unsupported"))

    // ---- unread ----------------------------------------------------------------------------

    /**
     * A received message is unread when it's newer than the conversation's read marker and
     * than [baseline] (the newest message of this phone's first load). Before the first load
     * nothing is unread.
     */
    fun unread(m: SmsMessage, readUpTo: Map<String, Instant>, baseline: Instant?): Boolean {
        if (baseline == null || m.directionValue != Direction.INBOUND) return false
        return unreadAt(m, parse(m.createdAt), readUpTo, baseline)
    }

    /** [unread] for an inbound message whose created_at is already read ([at]). */
    private fun unreadAt(m: SmsMessage, at: Instant?, readUpTo: Map<String, Instant>, baseline: Instant): Boolean {
        if (at == null || !at.isAfter(baseline)) return false
        val read = readUpTo[m.peer]
        return read == null || at.isAfter(read)
    }

    fun unreadCount(messages: Collection<SmsMessage>, readUpTo: Map<String, Instant>, baseline: Instant?): Int {
        if (baseline == null) return 0
        return messages.count { unread(it, readUpTo, baseline) }
    }

    /** The newest message's time, which becomes the baseline after the first load (EPOCH for an empty inbox). */
    fun baselineOf(messages: Collection<SmsMessage>): Instant =
        messages.mapNotNull { parse(it.createdAt) }.maxOrNull() ?: Instant.EPOCH

    // ---- matching an answer-less send ------------------------------------------------------

    /**
     * Pairs sends still waiting (sending, or no answer) with the outbound message the server
     * recorded for them: same recipient and body, sent by this phone, first seen on this phone
     * after the tap ([firstSeen] numbers each message id when it first arrived), created from
     * two minutes before the tap, and not already claimed. Oldest send gets the oldest message.
     */
    fun matchPending(
        pending: List<PendingSend>,
        messages: Collection<SmsMessage>,
        selfDeviceId: String?,
        claimed: Set<String>,
        firstSeen: Map<String, Long>,
    ): Map<String, SmsMessage> {
        if (selfDeviceId == null) return emptyMap()
        // Only sends still waiting look for their message; most of the time there are none.
        val waiting = pending.filter { it.state != PendingSend.State.NOT_SENT }
        if (waiting.isEmpty()) return emptyMap()

        class Candidate(val m: SmsMessage, val at: Instant?)
        val candidates = ArrayList<Candidate>()
        for (m in messages) {
            if (m.directionValue == Direction.OUTBOUND && m.sentBy?.deviceId == selfDeviceId && m.messageId !in claimed) {
                candidates += Candidate(m, parse(m.createdAt))
            }
        }
        candidates.sortWith(compareBy({ it.at ?: Instant.EPOCH }, { it.m.messageId }))
        val out = LinkedHashMap<String, SmsMessage>()
        for (p in waiting.sortedBy { it.startedAt }) {
            val from = p.startedAt.minus(MATCH_SLACK)
            val hit = candidates.indexOfFirst { c ->
                c.m.peer == p.peer && c.m.body == p.body &&
                    (firstSeen[c.m.messageId] ?: Long.MAX_VALUE) > p.seenBefore &&
                    (c.at?.let { !it.isBefore(from) } ?: false)
            }
            if (hit < 0) continue
            out[p.key] = candidates.removeAt(hit).m
        }
        return out
    }

    // ---- the conversation list -------------------------------------------------------------

    fun conversations(
        messages: Collection<SmsMessage>,
        pending: List<PendingSend>,
        readUpTo: Map<String, Instant>,
        baseline: Instant?,
        zone: ZoneId,
        today: LocalDate,
        contacts: ContactLookup = ContactLookup.NONE,
    ): List<ConversationRow> {
        /** One conversation, gathered in a single pass over the messages. */
        class Acc {
            var lastMessage: SmsMessage? = null
            var lastMessageAt: Instant = Instant.EPOCH
            var lastPending: PendingSend? = null
            var unread = 0
        }
        val byPeer = LinkedHashMap<String, Acc>()
        for (m in messages) {
            val acc = byPeer.getOrPut(m.peer) { Acc() }
            val at = parse(m.createdAt)
            val key = at ?: Instant.EPOCH
            val last = acc.lastMessage
            // The newest by (created_at, message id); the first of equals stays.
            if (last == null || key.isAfter(acc.lastMessageAt) || (key == acc.lastMessageAt && m.messageId > last.messageId)) {
                acc.lastMessage = m
                acc.lastMessageAt = key
            }
            if (baseline != null && m.directionValue == Direction.INBOUND && unreadAt(m, at, readUpTo, baseline)) acc.unread++
        }
        for (p in pending) {
            val acc = byPeer.getOrPut(p.peer) { Acc() }
            val last = acc.lastPending
            if (last == null || p.startedAt.isAfter(last.startedAt)) acc.lastPending = p
        }
        val rows = ArrayList<ConversationRow>(byPeer.size)
        for ((peer, acc) in byPeer) {
            val lastMessage = acc.lastMessage
            val lastPending = acc.lastPending
            // created_at of the newest message (EPOCH when it has none or doesn't read).
            val messageAt = acc.lastMessageAt
            val usePending = lastPending != null && !lastPending.startedAt.isBefore(messageAt)
            val lastAt = if (usePending) lastPending!!.startedAt else messageAt
            val (preview, tone) = if (usePending) {
                when (lastPending!!.state) {
                    PendingSend.State.SENDING -> "Sending…" to Tone.NORMAL
                    PendingSend.State.UNSURE -> "Not sure it was sent" to Tone.WARN
                    PendingSend.State.NOT_SENT -> "Not sent" to Tone.ERROR
                }
            } else {
                val m = lastMessage!!
                when {
                    m.statusValue == SmsStatus.UNCERTAIN -> "Not sure it was sent" to Tone.WARN
                    m.statusValue == SmsStatus.FAILED -> "Not sent" to Tone.ERROR
                    m.directionValue == Direction.OUTBOUND -> "You: ${oneLine(m.body)}" to Tone.NORMAL
                    else -> oneLine(m.body) to Tone.NORMAL
                }
            }
            rows += ConversationRow(
                peer = peer,
                title = title(peer, contacts),
                preview = preview,
                previewTone = tone,
                time = rowTime(lastAt, zone, today),
                unread = acc.unread,
                lastAt = lastAt,
            )
        }
        rows.sortWith(compareByDescending<ConversationRow> { it.lastAt }.thenBy { it.peer })
        return rows
    }

    private fun oneLine(body: String): String = body.replace('\n', ' ').trim()

    /** `21:05`, `Yesterday`, `Mon`, `8 Dec`, `8 Dec 2025`. */
    fun rowTime(at: Instant, zone: ZoneId, today: LocalDate): String {
        val t = at.atZone(zone)
        val day = t.toLocalDate()
        return when {
            day == today -> TIME.format(t)
            day == today.minusDays(1) -> "Yesterday"
            day.isAfter(today.minusDays(7)) && !day.isAfter(today) -> day.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
            day.year == today.year -> "${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}"
            else -> "${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)} ${day.year}"
        }
    }

    /** `Today`, `Yesterday`, `Tue 8 Dec`, `Tue 8 Dec 2025`. */
    fun dayLabel(day: LocalDate, today: LocalDate): String = when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> buildString {
            append(day.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH))
            append(' ').append(day.dayOfMonth).append(' ')
            append(day.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH))
            if (day.year != today.year) append(' ').append(day.year)
        }
    }

    // ---- one conversation ------------------------------------------------------------------

    fun thread(
        peer: String,
        messages: Collection<SmsMessage>,
        pending: List<PendingSend>,
        selfDeviceId: String?,
        busy: Map<String, Busy>,
        notes: Map<String, String>,
        zone: ZoneId,
        today: LocalDate,
    ): List<ThreadItem> {
        data class Entry(val at: Instant, val tie: String, val bubble: ThreadItem.Bubble)

        val entries = mutableListOf<Entry>()
        for (m in messages) {
            if (m.peer != peer) continue
            val at = parse(m.createdAt) ?: continue
            entries += Entry(at, "m:" + m.messageId, messageBubble(m, at, selfDeviceId, busy[m.messageId], notes[m.messageId], zone))
        }
        for (p in pending) {
            if (p.peer != peer) continue
            entries += Entry(p.startedAt, "p:" + p.key, pendingBubble(p, busy[p.key], notes[p.key]))
        }
        entries.sortWith(compareBy({ it.at }, { it.tie }))
        val out = mutableListOf<ThreadItem>()
        var lastDay: LocalDate? = null
        for (e in entries) {
            val day = e.at.atZone(zone).toLocalDate()
            if (day != lastDay) {
                out += ThreadItem.Day(dayLabel(day, today))
                lastDay = day
            }
            out += e.bubble
        }
        return out
    }

    private fun messageBubble(m: SmsMessage, at: Instant, self: String?, busy: Busy?, note: String?, zone: ZoneId): ThreadItem.Bubble {
        val outgoing = m.directionValue == Direction.OUTBOUND
        val time = TIME.format((m.sentAt?.let(::parse) ?: at).atZone(zone))
        var actions = emptyList<BubbleAction>()
        val (status, tone) = when {
            !outgoing -> time to Tone.NORMAL
            m.statusValue == SmsStatus.UNCERTAIN -> {
                actions = listOf(BubbleAction.CHECK_SERVER)
                "Not sure it was sent" to Tone.WARN
            }
            m.statusValue == SmsStatus.FAILED -> {
                actions = listOf(BubbleAction.RETRY_SERVER)
                "Not sent" to Tone.ERROR
            }
            else -> {
                val by = m.sentBy?.let { if (it.deviceId == self) "This phone" else it.name }
                listOfNotNull(time, by).joinToString(" · ") to Tone.NORMAL
            }
        }
        return ThreadItem.Bubble(
            key = "m:" + m.messageId,
            messageId = m.messageId,
            pendingKey = null,
            outgoing = outgoing,
            body = m.body,
            status = busyText(busy) ?: status,
            tone = if (busy != null) Tone.NORMAL else tone,
            actions = if (busy != null) emptyList() else actions,
            note = if (busy != null) null else note,
        )
    }

    private fun pendingBubble(p: PendingSend, busy: Busy?, note: String?): ThreadItem.Bubble {
        val (status, tone, actions) = when (p.state) {
            PendingSend.State.SENDING -> Triple("Sending…", Tone.NORMAL, emptyList())
            PendingSend.State.UNSURE -> Triple(
                p.reason ?: "Not sure it was sent", Tone.WARN,
                listOf(if (p.lookupClosed) BubbleAction.DELETE_PENDING else BubbleAction.CHECK_PENDING),
            )
            PendingSend.State.NOT_SENT -> Triple(
                listOfNotNull("Not sent", p.reason).joinToString(" · "),
                Tone.ERROR,
                listOf(BubbleAction.TRY_AGAIN_PENDING, BubbleAction.DELETE_PENDING),
            )
        }
        val running = busy ?: if (p.state == PendingSend.State.SENDING) Busy.SENDING else null
        return ThreadItem.Bubble(
            key = "p:" + p.key,
            messageId = null,
            pendingKey = p.key,
            outgoing = true,
            body = p.body,
            status = busyText(busy) ?: status,
            tone = if (running != null) Tone.NORMAL else tone,
            actions = if (running != null) emptyList() else actions,
            note = if (running != null) null else note,
        )
    }

    private fun busyText(busy: Busy?): String? = when (busy) {
        Busy.CHECKING -> "Checking…"
        Busy.SENDING -> "Sending…"
        null -> null
    }

    fun parse(s: String?): Instant? = Timestamps.parse(s)

    /**
     * The messages a list load shows were deleted on the server (by either phone, while
     * this one wasn't listening): those held before the load ([before]) that it didn't
     * return. A [complete] load (it read the last page, or the inbox is empty) covers
     * everything. Otherwise it read the newest pages down to its oldest message, so it
     * covers every message created after that one (strictly: a message from the same
     * moment may be on the next page). Messages that arrived since aren't in [before].
     */
    fun missingFromLoad(before: Set<String>, current: Collection<SmsMessage>, fetched: List<SmsMessage>, complete: Boolean): Set<String> {
        val returned = fetched.mapTo(HashSet(fetched.size * 2)) { it.messageId }
        val candidates = current.filter { it.messageId in before && it.messageId !in returned }
        if (candidates.isEmpty()) return emptySet()
        if (complete) return candidates.mapTo(HashSet()) { it.messageId }
        val oldest = oldestMillis(fetched) ?: return emptySet()
        return candidates.filter { m -> parse(m.createdAt)?.toEpochMilli()?.let { it > oldest } ?: false }
            .mapTo(HashSet()) { it.messageId }
    }

    /** The created_at of the oldest of [messages] (epoch ms), or null when none reads. */
    fun oldestMillis(messages: Collection<SmsMessage>): Long? {
        var oldest: Long? = null
        for (m in messages) {
            val t = parse(m.createdAt)?.toEpochMilli() ?: continue
            if (oldest == null || t < oldest) oldest = t
        }
        return oldest
    }

    /**
     * Whether a refresh has read far enough to see deletes of everything held: the
     * oldest it read is older than [oldestHeld] (from [oldestMillis] of the held
     * messages; null: nothing to cover).
     */
    fun reaches(page: Collection<SmsMessage>, oldestHeld: Long?): Boolean {
        if (oldestHeld == null) return true
        val oldest = oldestMillis(page) ?: return false
        return oldest < oldestHeld
    }
}
