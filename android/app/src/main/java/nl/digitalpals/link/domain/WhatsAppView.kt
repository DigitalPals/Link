package nl.digitalpals.link.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.WhatsAppChat
import nl.digitalpals.link.api.WhatsAppChatKind
import nl.digitalpals.link.api.WhatsAppFailure
import nl.digitalpals.link.api.WhatsAppMessage
import nl.digitalpals.link.api.WhatsAppMessageKind
import nl.digitalpals.link.api.WhatsAppMessageStatus
import nl.digitalpals.link.api.WhatsAppOrigin
import nl.digitalpals.link.api.WhatsAppState
import nl.digitalpals.link.api.WhatsAppStatus
import nl.digitalpals.link.api.WhatsAppTypingState

/*
 * What the WhatsApp lane shows (design B, docs/design/whatsapp; contract 4.20): the chat rows,
 * the bubbles with their ticks and words, the lane's status line, the composer's rules and every
 * word of the WhatsApp page. Pure and unit tested; nothing here logs, and no row or bubble
 * prints a name, a number or a text.
 */

/** WhatsApp's ticks after an outbound message: one (sent), two (delivered), two in colour (read). */
enum class WhatsAppTick { NONE, SENT, DELIVERED, READ }

/** A media placeholder for what Link doesn't show: it points to your primary phone. */
data class WhatsAppMedia(val kind: WhatsAppMessageKind, val title: String, val hint: String)

/**
 * One chat in the WhatsApp lane, or (with [to]) this phone's first message to a number that
 * WhatsApp hasn't given a chat yet.
 */
data class WhatsAppChatRow(
    /** Link's chat id; null for a first message without its chat ([to]). Never made up. */
    val chatId: String?,
    val title: String,
    /** One line: the last text, a placeholder, someone typing, or the trouble line. */
    val preview: String,
    val previewTone: Tone,
    /** The last message's ticks, when it went out. */
    val tick: WhatsAppTick,
    /** The last message's media kind, for its glyph. */
    val media: WhatsAppMessageKind?,
    /** Someone is typing: the preview is in teal. */
    val typing: Boolean,
    val time: String,
    val unread: Int,
    val muted: Boolean,
    val group: Boolean,
    val avatar: AvatarSpec,
    val lastAt: Instant,
    /** A direct chat's number (E.164), for the phone's contacts; never one of a group. */
    val phone: String?,
    /**
     * The number (E.164) this phone sent a first message to before WhatsApp gave it a chat: the
     * row opens that first message (its sends and draft), never a lookup or a send.
     */
    val to: String? = null,
) {
    /** The list's key and the selection unfolded: the chat id, or [WhatsAppView.firstKey] of [to]. */
    val key: String get() = chatId ?: WhatsAppView.firstKey(to.orEmpty())

    override fun toString(): String = "WhatsAppChatRow(chat=$chatId, first=${to != null}, unread=$unread)"
}

/** What a WhatsApp bubble's button does. */
enum class WhatsAppAction(val label: String) {
    /** GET /v1/whatsapp/messages/{id}: an uncertain message as WhatsApp has it now. Never sends. */
    CHECK_MESSAGE("Check now"),

    /** GET /v1/whatsapp/sends/{key}: the send with this phone's key. Never sends. */
    CHECK_SEND("Check now"),

    /** A send that wasn't made goes back into the draft, for the person to send again. */
    EDIT_PENDING("Edit"),
    DELETE_PENDING("Delete"),
}

/** The items of one WhatsApp chat, oldest first. */
sealed interface WhatsAppItem {
    val key: String

    data class Day(val label: String) : WhatsAppItem {
        override val key: String get() = "day:$label"
    }

    /** Where Link's history of this chat starts (no older page): older messages are on your primary phone. */
    data class Start(val title: String, val body: String) : WhatsAppItem {
        override val key: String get() = "start"
    }

    /** Older messages can be read: the list asks for them when this scrolls into view. */
    data object More : WhatsAppItem {
        override val key: String get() = "more"
    }

    data class Bubble(
        override val key: String,
        val messageId: String?,
        val pendingKey: String?,
        val outgoing: Boolean,
        /** The text or a caption; null for a placeholder without caption. */
        val text: String?,
        val media: WhatsAppMedia?,
        /** Deleted for everyone: “This message was deleted”. */
        val revoked: Boolean,
        /** A group's sender over the first bubble of their run. */
        val sender: String?,
        /** The line under it: “09:33 · From your primary phone · Read”; null inside a run. */
        val meta: String?,
        val tick: WhatsAppTick,
        val tone: Tone,
        /** Sending or checking: a small spinner before [meta]. */
        val working: Boolean = false,
        val actions: List<WhatsAppAction> = emptyList(),
        val note: String? = null,
        /** The first of a run of one side (and one sender): a little more room above it. */
        val first: Boolean = true,
        /** A photo Link can show (read into memory when the bubble shows), in place of [media]. */
        val photo: WhatsAppPhotoSlot? = null,
    ) : WhatsAppItem {
        override fun toString(): String = "Bubble(key=$key, outgoing=$outgoing, tick=$tick, tone=$tone, photo=${photo != null})"
    }

    /** Someone typing: dots in a direct chat, “Noor is typing…” in a group. */
    data class Typing(val label: String, val group: Boolean) : WhatsAppItem {
        override val key: String get() = "typing"

        override fun toString(): String = "Typing(group=$group)"
    }
}

/** Someone typing in a chat, until [expiresAt] (contract 4.20, Typing). */
data class WhatsAppTyping(val chatId: String, val state: WhatsAppTypingState, val senderName: String?, val expiresAt: Instant) {
    override fun toString(): String = "WhatsAppTyping(chat=$chatId, state=$state)"
}

/**
 * A text or a photo this phone sent, kept (sealed on disk) with its Idempotency-Key until its
 * outcome is known (contract 4.20, Sending): never sent again by Link, only looked up. A photo's
 * record holds its caption in [text] and only the fact that it was a photo ([photo]): the picture
 * itself stays in memory, never on disk.
 */
data class WhatsAppPending(
    val key: String,
    /** An existing chat, or null for a first message to [to]. */
    val chatId: String?,
    /** E.164, for a first message to a number. */
    val to: String?,
    val text: String,
    val createdAt: Instant,
    val state: State,
    /** Why it wasn't sent, for [State.NOT_SENT]. */
    val reason: String? = null,
    /** The linked account when it was sent (its `linked_at`): a 404 from another link proves nothing. */
    val epoch: String? = null,
    /** A photo (POST /v1/whatsapp/photos) with [text] as its caption, "" for none. */
    val photo: Boolean = false,
) {
    enum class State {
        /** The request is out. */
        SENDING,

        /** No answer: it may have arrived. Check now looks it up. */
        UNSURE,

        /** Check now is asking. */
        CHECKING,

        /** A 4xx, or the key was fenced: WhatsApp never got it. */
        NOT_SENT,
    }

    override fun toString(): String = "WhatsAppPending(key=$key, chat=$chatId, to=${to != null}, state=$state, text=${text.length}, photo=$photo)"
}

/** A checked WhatsApp text: [text] as it goes, or why it can't. */
data class WhatsAppTextCheck(val text: String?, val count: Int, val max: Int, val problem: WhatsAppRules.TextProblem?) {
    val ok: Boolean get() = problem == null

    /** The line under the composer; nothing for an empty text (Send is simply off). */
    val message: String?
        get() = when (problem) {
            WhatsAppRules.TextProblem.TOO_LONG -> "Too long for one WhatsApp message: $count of $max characters."
            WhatsAppRules.TextProblem.UNSUPPORTED -> "Some characters can't be sent."
            WhatsAppRules.TextProblem.EMPTY, null -> null
        }

    /** Show the count once the text nears the limit. */
    val showCount: Boolean get() = count > max - 100

    override fun toString(): String = "WhatsAppTextCheck(count=$count, problem=$problem)"
}

/** The lane's line under the switch: what Link's WhatsApp is doing, and its one action. */
data class WhatsAppLaneLine(val text: String, val tone: Tone, val action: Action?) {
    enum class Action(val label: String) { MANAGE("Manage"), RESUME("Resume") }
}

/** Why the lane shows no chats: [title], [body] and the button to the WhatsApp page, if any. */
data class WhatsAppEmpty(val title: String, val body: String, val button: String?)

object WhatsAppView {
    private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

    /** Leave one day of the server's seven for clock differences (contract 4.20). */
    private val CHECK_WINDOW = Duration.ofDays(6)

    fun withinCheckWindow(p: WhatsAppPending, now: Instant): Boolean =
        Duration.between(p.createdAt, now).let { !it.isNegative && it < CHECK_WINDOW }

    const val NO_TEXT_SENT = "Link never sends a WhatsApp message as a text."
    const val NOT_SURE = "Not sure it was delivered"
    const val WONT_RESEND = "Link won't send it again by itself."

    // ---- titles -----------------------------------------------------------------------------

    /**
     * A chat's name: for a direct chat the phone's own contact for its number first (as Texts
     * shows the person), then WhatsApp's name, then the number; a group's WhatsApp name.
     */
    fun title(chat: WhatsAppChat, contacts: ContactLookup): String {
        if (chat.kindValue == WhatsAppChatKind.GROUP) return chat.name?.takeIf { it.isNotBlank() } ?: "WhatsApp group"
        val phone = phone(chat)
        phone?.let(contacts::find)?.let { return it.name }
        chat.name?.takeIf { it.isNotBlank() }?.let { return it }
        return phone?.let { PhoneFormat.format(PhoneFormat.toNational(it)) } ?: "WhatsApp contact"
    }

    /** A direct chat's number, when the server gave a well-formed E.164 one; never a group's. */
    fun phone(chat: WhatsAppChat): String? =
        chat.phone?.takeIf { chat.kindValue == WhatsAppChatKind.DIRECT && WhatsAppRules.validE164(it) }

    fun avatar(chat: WhatsAppChat, title: String): AvatarSpec =
        if (chat.kindValue != WhatsAppChatKind.GROUP && phone(chat) != null && title == PhoneFormat.format(PhoneFormat.toNational(phone(chat)!!))) AvatarSpec.NUMBER
        else AvatarSpec.of(title)

    /**
     * The number this chat may be texted at (the Texts lane with the same person): a direct
     * chat's verified number that SMS accepts. Never a group, a name or an internal identifier.
     */
    fun smsPeer(chat: WhatsAppChat): String? {
        val phone = phone(chat) ?: return null
        return (SmsRules.recipient(phone) as? NumberCheck.Allowed)?.e164
    }

    /** The WhatsApp direct chat with the same number as an SMS [peer], if Link holds one. */
    fun chatForPeer(peer: String, chats: Collection<WhatsAppChat>): WhatsAppChat? {
        if (!SmsRules.isNumber(peer)) return null
        val key = ContactNumber.key(peer) ?: return null
        return chats.filter { phone(it)?.let(ContactNumber::key) == key }.maxByOrNull { it.lastActivityAt }
    }

    /** A group sender's short name: their first name, else their number, else “Someone”. */
    fun senderName(m: WhatsAppMessage, contacts: ContactLookup): String {
        val s = m.sender
        val phone = s?.phone?.takeIf(WhatsAppRules::validE164)
        phone?.let(contacts::find)?.let { return firstWord(it.name) }
        s?.name?.takeIf { it.isNotBlank() }?.let { return firstWord(it) }
        return phone?.let { PhoneFormat.format(PhoneFormat.toNational(it)) } ?: "Someone"
    }

    private fun firstWord(name: String): String = name.trim().split(' ').firstOrNull { it.isNotEmpty() } ?: name.trim()

    // ---- rows -------------------------------------------------------------------------------

    /**
     * The lane's rows, newest first: the chats, and this phone's own first messages to numbers
     * WhatsApp hasn't given a chat yet ([firstSends] of [account], the linked account's
     * `linked_at`; none without one). A first message whose number has its chat now counts in
     * that chat's row, so nothing shows twice.
     */
    fun rows(
        chats: Collection<WhatsAppChat>,
        contacts: ContactLookup,
        typing: Map<String, WhatsAppTyping>,
        pending: List<WhatsAppPending>,
        now: Instant,
        zone: ZoneId,
        today: LocalDate,
        account: String? = null,
    ): List<WhatsAppChatRow> {
        val inChat = HashMap<String, MutableList<WhatsAppPending>>()
        val alone = LinkedHashMap<String, MutableList<WhatsAppPending>>()
        for (p in firstSends(pending, account)) {
            val to = p.to ?: continue
            val chat = chatForPeer(to, chats)
            if (chat != null) inChat.getOrPut(chat.chatId, ::ArrayList) += p else alone.getOrPut(to, ::ArrayList) += p
        }
        val chatRows = chats.map { c ->
            val own = pending.filter { p -> p.chatId == c.chatId }
            val moved = inChat[c.chatId]
            val sends = if (moved == null) own else (own + moved).sortedBy { it.createdAt }
            row(c, contacts, typing[c.chatId]?.takeIf { t -> t.expiresAt.isAfter(now) }, sends, zone, today)
        }
        val firstRows = alone.map { (to, sent) -> firstRow(to, sent, contacts, zone, today) }
        return (chatRows + firstRows).sortedWith(compareByDescending<WhatsAppChatRow> { it.lastAt }.thenBy { it.key })
    }

    /** The key of a first message to [to] (a row's [WhatsAppChatRow.key]): never a chat id. */
    fun firstKey(to: String): String = "to:$to"

    /**
     * This phone's own first messages (sent with `to`, without a chat yet) from the linked account
     * [account]: none without one, and never one this phone sent from another account.
     */
    fun firstSends(pending: List<WhatsAppPending>, account: String?): List<WhatsAppPending> {
        if (account == null) return emptyList()
        return pending.filter { p -> p.chatId == null && p.epoch == account && p.to?.let(WhatsAppRules::validE164) == true }
    }

    /** [firstSends] to the one number [to]. */
    fun firstSends(pending: List<WhatsAppPending>, to: String, account: String?): List<WhatsAppPending> =
        firstSends(pending, account).filter { it.to == to }

    /**
     * A first message's row: the phone's own contact for [to], else the number (nothing WhatsApp
     * said, nothing made up), and how its newest send went, as a chat's row says it.
     */
    private fun firstRow(to: String, sent: List<WhatsAppPending>, contacts: ContactLookup, zone: ZoneId, today: LocalDate): WhatsAppChatRow {
        val name = contacts.find(to)?.name
        val title = name ?: PhoneFormat.format(PhoneFormat.toNational(to))
        val ordered = sent.sortedBy { it.createdAt }
        val last = ordered.last()
        val flagged = ordered.lastOrNull { it.state == WhatsAppPending.State.UNSURE || it.state == WhatsAppPending.State.NOT_SENT }
        val (preview, tone) = when (flagged?.state) {
            WhatsAppPending.State.UNSURE -> NOT_SURE to Tone.WARN
            WhatsAppPending.State.NOT_SENT -> "Not sent" to Tone.ERROR
            else -> (if (last.photo) photoLine(last.text) else oneLine(last.text)) to Tone.NORMAL
        }
        return WhatsAppChatRow(
            chatId = null,
            title = title,
            preview = preview,
            previewTone = tone,
            tick = WhatsAppTick.NONE,
            media = null,
            typing = false,
            time = SmsRules.rowTime(last.createdAt, zone, today),
            unread = 0,
            muted = false,
            group = false,
            avatar = if (name != null) AvatarSpec.of(name) else AvatarSpec.NUMBER,
            lastAt = last.createdAt,
            phone = to,
            to = to,
        )
    }

    fun row(
        chat: WhatsAppChat,
        contacts: ContactLookup,
        typing: WhatsAppTyping?,
        pending: List<WhatsAppPending>,
        zone: ZoneId,
        today: LocalDate,
    ): WhatsAppChatRow {
        val title = title(chat, contacts)
        val group = chat.kindValue == WhatsAppChatKind.GROUP
        val m = chat.lastMessage
        val lastAt = Timestamps.parse(chat.lastActivityAt) ?: Timestamps.parse(m?.createdAt) ?: Instant.EPOCH
        val unsure = pending.lastOrNull { it.state == WhatsAppPending.State.UNSURE || it.state == WhatsAppPending.State.NOT_SENT }
        var tick = WhatsAppTick.NONE
        var media: WhatsAppMessageKind? = null
        val (preview, tone) = when {
            typing != null && typing.state != WhatsAppTypingState.STOPPED -> typingLine(typing, group) to Tone.NORMAL
            unsure?.state == WhatsAppPending.State.UNSURE -> NOT_SURE to Tone.WARN
            unsure?.state == WhatsAppPending.State.NOT_SENT -> "Not sent" to Tone.ERROR
            m == null -> "No messages on Link yet" to Tone.NORMAL
            m.directionValue == Direction.OUTBOUND && m.statusValue == WhatsAppMessageStatus.UNCERTAIN -> NOT_SURE to Tone.WARN
            m.directionValue == Direction.OUTBOUND && m.statusValue == WhatsAppMessageStatus.FAILED -> "Not sent" to Tone.ERROR
            else -> {
                if (m.directionValue == Direction.OUTBOUND) tick = tickOf(m.statusValue)
                media = m.kindValue.takeIf { it != WhatsAppMessageKind.TEXT && m.revoked != true }
                val who = if (group && m.directionValue == Direction.INBOUND) senderName(m, contacts) + ": " else ""
                (who + previewText(m)) to Tone.NORMAL
            }
        }
        return WhatsAppChatRow(
            chatId = chat.chatId,
            title = title,
            preview = preview,
            previewTone = tone,
            tick = tick,
            media = media,
            typing = typing != null && typing.state != WhatsAppTypingState.STOPPED,
            time = SmsRules.rowTime(lastAt, zone, today),
            unread = chat.unread.coerceAtLeast(0),
            muted = chat.muted == true,
            group = group,
            avatar = avatar(chat, title),
            lastAt = lastAt,
            phone = phone(chat),
        )
    }

    private fun previewText(m: WhatsAppMessage): String = when {
        m.revoked == true -> "This message was deleted"
        m.kindValue == WhatsAppMessageKind.TEXT -> oneLine(m.text.orEmpty())
        else -> {
            val label = mediaWord(m.kindValue, m.durationS)
            m.text?.takeIf { it.isNotBlank() }?.let { "$label · ${oneLine(it)}" } ?: label
        }
    }

    private fun oneLine(s: String): String = s.replace('\n', ' ').trim()

    private fun photoLine(caption: String): String = caption.takeIf { it.isNotBlank() }?.let { "Photo · ${oneLine(it)}" } ?: "Photo"

    /**
     * A photo Link holds and can show inline: a photo message with `photo_available`, not deleted
     * for everyone. Others (and every photo from an older server) keep the placeholder.
     */
    fun showsPhoto(m: WhatsAppMessage): Boolean =
        m.kindValue == WhatsAppMessageKind.PHOTO && m.photoAvailable == true && m.revoked != true && WhatsAppRules.isMessageId(m.messageId)

    fun typingLine(t: WhatsAppTyping, group: Boolean): String {
        val verb = if (t.state == WhatsAppTypingState.RECORDING) "recording a voice message…" else "typing…"
        val who = t.senderName?.takeIf { group && it.isNotBlank() }?.let(::firstWord)
        return if (who != null) "$who is $verb" else verb
    }

    fun tickOf(s: WhatsAppMessageStatus): WhatsAppTick = when (s) {
        WhatsAppMessageStatus.SENT -> WhatsAppTick.SENT
        WhatsAppMessageStatus.DELIVERED -> WhatsAppTick.DELIVERED
        WhatsAppMessageStatus.READ -> WhatsAppTick.READ
        else -> WhatsAppTick.NONE
    }

    /** “Voice message · 0:14”, “Photo”, …: what Link shows in place of media. */
    fun mediaWord(kind: WhatsAppMessageKind, durationS: Int?): String {
        val d = durationS?.takeIf { it >= 0 }?.let { " · %d:%02d".format(it / 60, it % 60) }.orEmpty()
        return when (kind) {
            WhatsAppMessageKind.PHOTO -> "Photo"
            WhatsAppMessageKind.VIDEO -> "Video$d"
            WhatsAppMessageKind.VOICE -> "Voice message$d"
            WhatsAppMessageKind.AUDIO -> "Audio$d"
            WhatsAppMessageKind.DOCUMENT -> "Document"
            WhatsAppMessageKind.STICKER -> "Sticker"
            WhatsAppMessageKind.LOCATION -> "Location"
            WhatsAppMessageKind.CONTACT -> "Contact card"
            WhatsAppMessageKind.POLL -> "Poll"
            WhatsAppMessageKind.OTHER, WhatsAppMessageKind.TEXT -> "Message"
        }
    }

    fun media(m: WhatsAppMessage): WhatsAppMedia? {
        val kind = m.kindValue
        if (kind == WhatsAppMessageKind.TEXT || m.revoked == true || showsPhoto(m)) return null
        val hint = when (kind) {
            WhatsAppMessageKind.VOICE, WhatsAppMessageKind.AUDIO, WhatsAppMessageKind.VIDEO -> "Play it on your primary phone"
            WhatsAppMessageKind.OTHER -> "Open WhatsApp on your primary phone to see it"
            else -> "Open it on your primary phone"
        }
        return WhatsAppMedia(kind, mediaWord(kind, m.durationS), hint)
    }

    // ---- one chat ---------------------------------------------------------------------------

    /**
     * The chat's items, oldest first: where Link's history starts (or More while older pages
     * remain), the day headers, the messages and this phone's own sends, and someone typing.
     */
    fun thread(
        chat: WhatsAppChat,
        messages: Collection<WhatsAppMessage>,
        pending: List<WhatsAppPending>,
        typing: WhatsAppTyping?,
        selfDeviceId: String?,
        checking: Set<String>,
        notes: Map<String, String>,
        historyComplete: Boolean,
        historySince: String?,
        contacts: ContactLookup,
        now: Instant,
        zone: ZoneId,
        today: LocalDate,
    ): List<WhatsAppItem> {
        val group = chat.kindValue == WhatsAppChatKind.GROUP
        data class Entry(val at: Instant, val tie: String, val m: WhatsAppMessage?, val p: WhatsAppPending?)
        val entries = ArrayList<Entry>(messages.size + pending.size)
        for (m in messages) if (m.chatId == chat.chatId) entries += Entry(Timestamps.parse(m.createdAt) ?: Instant.EPOCH, m.messageId, m, null)
        for (p in pending) if (p.chatId == chat.chatId) entries += Entry(p.createdAt, "~" + p.key, null, p)
        entries.sortWith(compareBy<Entry> { it.at }.thenBy { it.m?.createdSeq ?: if (it.m == null) Long.MAX_VALUE else 0L }.thenBy { it.tie })

        val out = ArrayList<WhatsAppItem>(entries.size + 8)
        out += if (historyComplete) start(chat, historySince, contacts, zone) else WhatsAppItem.More
        var lastDay: LocalDate? = null
        for ((i, e) in entries.withIndex()) {
            val day = e.at.atZone(zone).toLocalDate()
            if (day != lastDay) {
                out += WhatsAppItem.Day(SmsRules.dayLabel(day, today))
                lastDay = day
            }
            val prev = entries.getOrNull(i - 1)
            val next = entries.getOrNull(i + 1)
            val first = prev == null || side(prev.m, prev.p) != side(e.m, e.p) || senderKey(prev.m) != senderKey(e.m) ||
                prev.at.atZone(zone).toLocalDate() != day
            val last = next == null || side(next.m, next.p) != side(e.m, e.p) || senderKey(next.m) != senderKey(e.m) ||
                next.at.atZone(zone).toLocalDate() != day
            out += if (e.m != null) {
                bubble(e.m, group, first, last, selfDeviceId, e.m.messageId in checking, notes[e.m.messageId], contacts, zone)
            } else {
                pendingBubble(e.p!!, first, e.p.key in checking, notes[e.p.key], now)
            }
        }
        if (typing != null && typing.state != WhatsAppTypingState.STOPPED && typing.expiresAt.isAfter(now)) {
            out += WhatsAppItem.Typing(typingLine(typing, group).replaceFirstChar { it.uppercase() }, group)
        }
        return out
    }

    /**
     * A first message's items before WhatsApp gives it a chat: only this phone's own [sent] sends
     * to that number, oldest first, with their day headers. Nothing else of the chat is known yet.
     */
    fun firstThread(sent: List<WhatsAppPending>, checking: Set<String>, notes: Map<String, String>, now: Instant, zone: ZoneId, today: LocalDate): List<WhatsAppItem> {
        val ordered = sent.sortedWith(compareBy<WhatsAppPending> { it.createdAt }.thenBy { it.key })
        val out = ArrayList<WhatsAppItem>(ordered.size + 2)
        var lastDay: LocalDate? = null
        for (p in ordered) {
            val day = p.createdAt.atZone(zone).toLocalDate()
            val first = day != lastDay
            if (first) {
                out += WhatsAppItem.Day(SmsRules.dayLabel(day, today))
                lastDay = day
            }
            out += pendingBubble(p, first, p.key in checking, notes[p.key], now)
        }
        return out
    }

    private fun side(m: WhatsAppMessage?, p: WhatsAppPending?): Boolean = p != null || m?.directionValue == Direction.OUTBOUND

    private fun senderKey(m: WhatsAppMessage?): String? = m?.takeIf { it.directionValue == Direction.INBOUND }?.sender?.let { "${it.name}|${it.phone}" }

    private fun start(chat: WhatsAppChat, historySince: String?, contacts: ContactLookup, zone: ZoneId): WhatsAppItem.Start {
        val who = when {
            chat.kindValue == WhatsAppChatKind.GROUP -> "Your group chat"
            else -> "With " + firstWord(title(chat, contacts))
        }
        val since = Timestamps.parse(historySince)?.let { " Link has messages from ${DATE.format(it.atZone(zone))} on." }.orEmpty()
        return WhatsAppItem.Start("WhatsApp", "$who, linked to your primary phone. $NO_TEXT_SENT$since Older messages are on your primary phone.")
    }

    private fun bubble(
        m: WhatsAppMessage,
        group: Boolean,
        first: Boolean,
        last: Boolean,
        self: String?,
        checking: Boolean,
        note: String?,
        contacts: ContactLookup,
        zone: ZoneId,
    ): WhatsAppItem.Bubble {
        val out = m.directionValue == Direction.OUTBOUND
        val at = Timestamps.parse(m.createdAt)?.let { TIME.format(it.atZone(zone)) }.orEmpty()
        val edited = if (m.editedAt != null && m.revoked != true) " · Edited" else ""
        val status = m.statusValue
        var tone = Tone.NORMAL
        var tick = WhatsAppTick.NONE
        var working = false
        var actions = emptyList<WhatsAppAction>()
        var bubbleNote = note
        val meta: String? = if (!out) {
            if (last) at + edited else null
        } else {
            val by = when (m.originValue) {
                WhatsAppOrigin.PRIMARY -> " · From your primary phone"
                WhatsAppOrigin.LINKED_DEVICE -> " · From another device"
                WhatsAppOrigin.LINK -> m.sentBy?.takeIf { it.deviceId != self }?.let { " · ${it.name}" }.orEmpty()
                WhatsAppOrigin.UNKNOWN, null -> ""
            }
            val pre = "$at$by$edited · "
            when {
                checking -> {
                    working = true
                    "Checking with WhatsApp…"
                }
                status == WhatsAppMessageStatus.QUEUED || status == WhatsAppMessageStatus.SENDING -> {
                    working = true
                    "Sending…"
                }
                status == WhatsAppMessageStatus.UNCERTAIN -> {
                    tone = Tone.WARN
                    actions = listOf(WhatsAppAction.CHECK_MESSAGE)
                    bubbleNote = note ?: WONT_RESEND
                    NOT_SURE
                }
                status == WhatsAppMessageStatus.FAILED -> {
                    tone = Tone.ERROR
                    "Not sent · " + failureText(m.failureValue)
                }
                status == WhatsAppMessageStatus.SENT -> {
                    tick = WhatsAppTick.SENT
                    if (last) pre + "Sent, not delivered yet" else null
                }
                status == WhatsAppMessageStatus.DELIVERED -> {
                    tick = WhatsAppTick.DELIVERED
                    if (last) pre + "Delivered" else null
                }
                status == WhatsAppMessageStatus.READ -> {
                    tick = WhatsAppTick.READ
                    if (last) pre + "Read" else null
                }
                else -> if (last) at + by + edited else null
            }
        }
        return WhatsAppItem.Bubble(
            key = m.messageId,
            messageId = m.messageId,
            pendingKey = null,
            outgoing = out,
            text = if (m.revoked == true) null else m.text,
            media = media(m),
            revoked = m.revoked == true,
            sender = if (group && !out && first) senderName(m, contacts) else null,
            meta = meta,
            tick = if (meta == null) WhatsAppTick.NONE else tick,
            tone = tone,
            working = working,
            actions = if (checking) emptyList() else actions,
            note = bubbleNote,
            first = first,
            photo = if (showsPhoto(m)) WhatsAppPhotoSlot(m.messageId, null) else null,
        )
    }

    private fun pendingBubble(p: WhatsAppPending, first: Boolean, checking: Boolean, note: String?, now: Instant): WhatsAppItem.Bubble {
        var working = false
        var tone = Tone.NORMAL
        var actions = emptyList<WhatsAppAction>()
        var bubbleNote = note
        val meta = when {
            checking || p.state == WhatsAppPending.State.CHECKING -> {
                working = true
                "Checking with WhatsApp…"
            }
            p.state == WhatsAppPending.State.SENDING -> {
                working = true
                "Sending…"
            }
            p.state == WhatsAppPending.State.NOT_SENT -> {
                tone = Tone.ERROR
                actions = listOf(WhatsAppAction.EDIT_PENDING, WhatsAppAction.DELETE_PENDING)
                "Not sent" + (p.reason?.let { " · $it" } ?: "")
            }
            !withinCheckWindow(p, now) -> {
                tone = Tone.WARN
                actions = listOf(WhatsAppAction.DELETE_PENDING)
                bubbleNote = "Too old to check here. Look on your primary phone."
                NOT_SURE
            }
            else -> {
                tone = Tone.WARN
                actions = listOf(WhatsAppAction.CHECK_SEND)
                bubbleNote = note ?: WONT_RESEND
                NOT_SURE
            }
        }
        return WhatsAppItem.Bubble(
            key = "pending:" + p.key,
            messageId = null,
            pendingKey = p.key,
            outgoing = true,
            text = if (p.photo) p.text.takeIf { it.isNotBlank() } else p.text,
            media = null,
            revoked = false,
            sender = null,
            meta = meta,
            tick = WhatsAppTick.NONE,
            tone = tone,
            working = working,
            actions = actions,
            note = bubbleNote,
            first = first,
            photo = if (p.photo) WhatsAppPhotoSlot(null, p.key) else null,
        )
    }

    /** Why WhatsApp didn't take a message (`failure`). */
    fun failureText(f: WhatsAppFailure?): String = when (f) {
        WhatsAppFailure.PAUSED -> "WhatsApp was paused on Link"
        WhatsAppFailure.UNLINKED -> "WhatsApp was unlinked"
        WhatsAppFailure.OFFLINE_TOO_LONG -> "WhatsApp was offline too long"
        WhatsAppFailure.REJECTED -> "WhatsApp refused it"
        WhatsAppFailure.UNKNOWN, null -> "WhatsApp didn't take it"
    }

    // ---- sending ----------------------------------------------------------------------------

    fun checkText(raw: String, max: Int = WhatsAppRules.MAX_TEXT_CHARS): WhatsAppTextCheck {
        val c = WhatsAppRules.checkText(raw)
        val count = raw.codePointCount(0, raw.length)
        // The server's own limit, when it gives one, never above the contract's.
        val limit = max.coerceIn(1, WhatsAppRules.MAX_TEXT_CHARS)
        val problem = c.problem ?: if (count > limit) WhatsAppRules.TextProblem.TOO_LONG else null
        return WhatsAppTextCheck(if (problem == null) c.text else null, count, limit, problem)
    }

    /**
     * Why this chat's composer can't send now, or null when it can: only a connected link sends,
     * and only to a chat that takes messages. The draft always stays.
     */
    fun sendBlock(status: WhatsAppStatus?, chat: WhatsAppChat?, offline: Boolean): String? {
        if (offline) return "Can't reach the Link server. Your draft stays here."
        val state = status?.stateValue ?: return "Checking WhatsApp on Link…"
        if (chat != null && !chat.canSend) return "You can't send messages to this chat."
        return when (state) {
            WhatsAppState.CONNECTED -> null
            WhatsAppState.PAUSED -> "WhatsApp is paused on Link. Nothing will be sent."
            WhatsAppState.CONNECTING -> "WhatsApp is connecting. Your draft stays here."
            WhatsAppState.DISCONNECTED -> "WhatsApp isn't connected right now. Nothing will be sent."
            WhatsAppState.BLOCKED -> "WhatsApp refused Link's connection. Nothing will be sent."
            WhatsAppState.UNAVAILABLE -> "WhatsApp on Link isn't available. Nothing will be sent."
            WhatsAppState.UNLINKED, WhatsAppState.LINKING, WhatsAppState.ACCOUNT_MISMATCH, WhatsAppState.LOGGED_OUT ->
                "WhatsApp isn't linked. Nothing will be sent."
        }
    }

    /** Send is on: connected, a chat that takes messages, and a text WhatsApp accepts. */
    fun canSend(status: WhatsAppStatus?, chat: WhatsAppChat?, offline: Boolean, check: WhatsAppTextCheck): Boolean =
        sendBlock(status, chat, offline) == null && check.ok

    /** Oldest first: by when it was written, then the server's order, then the id. */
    val ORDER: Comparator<WhatsAppMessage> = compareBy<WhatsAppMessage> { Timestamps.parse(it.createdAt) ?: Instant.EPOCH }
        .thenBy { it.createdSeq ?: 0L }.thenBy { it.messageId }

    /**
     * The message reply suggestions may be asked for, or null: only for an open chat that can send
     * now (connected, the Link server answering), with an empty draft and no photos picked, none
     * of this phone's sends without an outcome in it, and its newest message an inbound text that
     * wasn't deleted for everyone. Asked and shown only while this holds for that same message.
     */
    fun suggestionTarget(
        status: WhatsAppStatus?,
        chat: WhatsAppChat?,
        messages: Collection<WhatsAppMessage>,
        pending: List<WhatsAppPending>,
        offline: Boolean,
        draft: String,
        attaching: Boolean,
    ): WhatsAppMessage? {
        if (chat == null || !WhatsAppRules.isChatId(chat.chatId)) return null
        if (draft.isNotEmpty() || attaching || sendBlock(status, chat, offline) != null) return null
        if (pending.any { it.chatId == chat.chatId }) return null
        val newest = (messages.filter { it.chatId == chat.chatId } + listOfNotNull(chat.lastMessage?.takeIf { it.chatId == chat.chatId }))
            .groupBy { it.messageId }.values.map { copies -> copies.maxBy { it.version } }
            .maxWithOrNull(ORDER) ?: return null
        val ok = newest.directionValue == Direction.INBOUND && newest.kindValue == WhatsAppMessageKind.TEXT &&
            newest.revoked != true && !newest.text.isNullOrBlank() && WhatsAppRules.isMessageId(newest.messageId)
        return newest.takeIf { ok }
    }

    /** The chips under a chat: [stored]'s replies, only while they are for the [target] message of that chat, as it is now (not edited since). */
    fun suggestedReplies(chat: WhatsAppChat?, target: WhatsAppMessage?, stored: WhatsAppSuggestion?): List<String> {
        if (chat == null || target == null || stored == null) return emptyList()
        val same = stored.chatId == chat.chatId && stored.messageId == target.messageId && stored.version == target.version
        return if (same) stored.replies else emptyList()
    }

    /**
     * Moves a WhatsApp draft to the Texts draft only on the person's tap: what was there stays
     * first, so nothing typed for SMS is ever lost or overwritten.
     */
    fun moveToSms(whatsAppDraft: String, smsDraft: String): String {
        val move = whatsAppDraft.trim()
        if (move.isEmpty()) return smsDraft
        return if (smsDraft.isBlank()) move else smsDraft.trimEnd() + " " + move
    }

    /**
     * A 5xx or 408 can mean the request went through. The controller handles lost access,
     * redirects and expired send records separately.
     */
    fun ambiguous(httpStatus: Int): Boolean = httpStatus >= 500 || httpStatus == 408

    private val SEND_KEY = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    /** An Idempotency-Key the server takes (a lowercase UUID, `contract.ValidIdempotencyKey`): only its `404` can prove anything. */
    fun isSendKey(key: String): Boolean = SEND_KEY.matches(key)

    /** A refusal's words, after “Not sent ·” or in a note. */
    fun errorText(code: String, retryAfterS: Int? = null): String = when (code) {
        "whatsapp_paused" -> "WhatsApp is paused on Link"
        "whatsapp_cannot_send" -> "WhatsApp isn't connected, or this chat takes no messages"
        "whatsapp_not_linked" -> "WhatsApp isn't linked"
        "whatsapp_not_on_whatsapp" -> "This number isn't on WhatsApp"
        "whatsapp_send_abandoned" -> "Link never got it, so nothing was sent"
        "whatsapp_unavailable" -> "WhatsApp on Link isn't available right now"
        "whatsapp_already_linked" -> "WhatsApp is already linked"
        "rate_limited" -> retryAfterS?.let { "Too many at once. Try again in ${minutesOrSeconds(it)}" } ?: "Too many at once. Try again in a minute"
        "home_lan_only" -> "Only at home, on the home Wi-Fi without Tailscale"
        "device_disabled" -> "This phone is paused in Link"
        "invalid_field" -> "Link couldn't take this message"
        else -> "Link couldn't take it"
    }

    private fun minutesOrSeconds(s: Int): String = if (s >= 90) "${(s + 59) / 60} minutes" else "$s seconds"

    // ---- the lane ---------------------------------------------------------------------------

    fun laneLine(status: WhatsAppStatus?, offline: Boolean): WhatsAppLaneLine = when {
        offline -> WhatsAppLaneLine("Can't reach the Link server", Tone.WARN, null)
        status == null -> WhatsAppLaneLine("Checking WhatsApp on Link…", Tone.NORMAL, null)
        else -> when (status.stateValue) {
            WhatsAppState.CONNECTED ->
                WhatsAppLaneLine(if (status.syncing == true) "Linked to your primary phone · catching up" else "Linked to your primary phone · up to date", Tone.NORMAL, WhatsAppLaneLine.Action.MANAGE)
            WhatsAppState.CONNECTING -> WhatsAppLaneLine("Linked to your primary phone · connecting…", Tone.NORMAL, WhatsAppLaneLine.Action.MANAGE)
            WhatsAppState.DISCONNECTED -> WhatsAppLaneLine("Not connected · Link reconnects by itself", Tone.WARN, WhatsAppLaneLine.Action.MANAGE)
            WhatsAppState.BLOCKED -> WhatsAppLaneLine("WhatsApp refused Link's connection", Tone.WARN, WhatsAppLaneLine.Action.MANAGE)
            WhatsAppState.PAUSED -> WhatsAppLaneLine("Paused on Link · nothing sent or received", Tone.WARN, WhatsAppLaneLine.Action.RESUME)
            WhatsAppState.UNAVAILABLE -> WhatsAppLaneLine("WhatsApp on Link isn't available", Tone.WARN, null)
            else -> WhatsAppLaneLine("WhatsApp isn't linked", Tone.WARN, WhatsAppLaneLine.Action.MANAGE)
        }
    }

    /**
     * WhatsApp on Link can't send now: anything but connected, no answer from the Link server, or
     * this phone paused in Link. The orange dot on the WhatsApp lane's switch (design B).
     */
    fun laneWarn(status: WhatsAppStatus?, offline: Boolean, disabled: Boolean): Boolean =
        disabled || offline || status?.stateValue != WhatsAppState.CONNECTED

    /** This phone is disabled in Link (`403 device_disabled`): no WhatsApp on it until it is on again. */
    const val DISABLED_TITLE = "This phone is paused in Link"
    val DISABLED_LANE = WhatsAppLaneLine(DISABLED_TITLE, Tone.WARN, null)
    val DISABLED = WhatsAppEmpty(DISABLED_TITLE, "WhatsApp shows here again once this phone is on in Link.", null)

    /** The lane without chats to show: why, and whether its button opens the WhatsApp page. */
    fun empty(status: WhatsAppStatus?, offline: Boolean): WhatsAppEmpty? {
        if (status == null) return if (offline) WhatsAppEmpty("Can't reach the Link server", "At home on Wi-Fi, or Tailscale on? Texts you already have stay on this phone.", null) else null
        return when (status.stateValue) {
            WhatsAppState.UNLINKED, WhatsAppState.LINKING ->
                WhatsAppEmpty("WhatsApp isn't linked", "Link your primary phone to read and send WhatsApp messages here. Texts keep working.", LINK_WHATSAPP)
            WhatsAppState.LOGGED_OUT ->
                WhatsAppEmpty("WhatsApp removed Link", "Link isn't one of your linked devices any more. Link your primary phone again to use WhatsApp here. Texts keep working.", LINK_WHATSAPP)
            WhatsAppState.ACCOUNT_MISMATCH ->
                WhatsAppEmpty("Another account scanned the code", "Use the WhatsApp account set up for Link. Scan the code with your primary phone. Texts keep working.", LINK_WHATSAPP)
            WhatsAppState.UNAVAILABLE ->
                WhatsAppEmpty("WhatsApp isn't available", "Link can't reach its WhatsApp service right now. Calls and texts keep working.", null)
            else -> null
        }
    }

    // ---- the WhatsApp page ------------------------------------------------------------------

    /** The page's hero: [title], [body], and whether it is a warning. */
    data class Hero(val title: String, val body: String, val tone: Tone)

    val DISABLED_HERO = Hero("Paused in Link", "This phone is paused in Link. WhatsApp comes back here once it is on again.", Tone.WARN)

    /** The last read found no Link server: what the page shows may be out of date, and nothing can change. */
    val UNREACHABLE_HERO = Hero("Link not reachable", "Can't reach the Link server. At home on Wi-Fi, or Tailscale on?", Tone.WARN)

    fun hero(status: WhatsAppStatus?): Hero {
        val s = status?.stateValue ?: return Hero("Checking", "Asking Link about WhatsApp…", Tone.NORMAL)
        return when (s) {
            WhatsAppState.CONNECTED -> Hero(
                "Linked",
                if (status.syncing == true) "Catching up on what arrived while Link was away." else "WhatsApp works on your primary phone and in Link.",
                Tone.NORMAL,
            )
            WhatsAppState.CONNECTING -> Hero("Connecting", "Link is connecting to WhatsApp.", Tone.NORMAL)
            WhatsAppState.DISCONNECTED -> Hero("Reconnecting", "Link lost WhatsApp for now and reconnects by itself. Drafts stay on this phone.", Tone.WARN)
            WhatsAppState.BLOCKED -> Hero("Refused", "WhatsApp refused Link's connection. Check Linked devices on your primary phone.", Tone.WARN)
            WhatsAppState.PAUSED -> Hero("Paused", "Nothing is sent or received here. WhatsApp still works on your primary phone.", Tone.WARN)
            WhatsAppState.UNLINKED -> Hero("Not linked", "Link your primary phone to use WhatsApp in Link. Texts keep working.", Tone.NORMAL)
            WhatsAppState.LINKING -> Hero("Linking", "Waiting for you to scan the code with your primary phone.", Tone.NORMAL)
            WhatsAppState.ACCOUNT_MISMATCH -> Hero("Another account", "A different account scanned the code. Try again with WhatsApp on your primary phone.", Tone.WARN)
            WhatsAppState.LOGGED_OUT -> Hero("Removed", "WhatsApp removed Link from its linked devices. Link your primary phone again to use it here.", Tone.WARN)
            WhatsAppState.UNAVAILABLE -> Hero("Not available", "Link can't reach its WhatsApp service. Calls and texts keep working.", Tone.WARN)
        }
    }

    /** The route on the hero: your primary phone, WhatsApp and Link, each with its word. */
    data class Node(val name: String, val word: String, val warn: Boolean)

    fun route(status: WhatsAppStatus?, offline: Boolean = false): List<Node> {
        // No answer from the Link server: what WhatsApp is doing isn't known, only that Link can't be reached.
        if (offline) return listOf(Node("Phone", "Primary", false), Node("WhatsApp", "Unknown", false), Node("Link", "Not reachable", true))
        val s = status?.stateValue
        val wa = when (s) {
            WhatsAppState.CONNECTED -> Node("WhatsApp", if (status.syncing == true) "Catching up" else "Connected", false)
            WhatsAppState.CONNECTING -> Node("WhatsApp", "Connecting", false)
            WhatsAppState.DISCONNECTED -> Node("WhatsApp", "Offline", true)
            WhatsAppState.BLOCKED -> Node("WhatsApp", "Refused", true)
            WhatsAppState.PAUSED -> Node("WhatsApp", "Not used", false)
            else -> Node("WhatsApp", "Not linked", true)
        }
        val link = when (s) {
            WhatsAppState.PAUSED -> Node("Link", "Paused", true)
            WhatsAppState.UNAVAILABLE, null -> Node("Link", "Not available", true)
            else -> if (s.linked) Node("Link", "Linked", false) else Node("Link", "Not linked", true)
        }
        return listOf(Node("Phone", "Primary", false), wa, link)
    }

    /** “+31*******78” as the page shows it. */
    fun numberShown(redacted: String): String = redacted.replace('*', '•')

    fun date(s: String?, zone: ZoneId): String? = Timestamps.parse(s)?.let { DATE.format(it.atZone(zone)) }

    const val LINKED_ROUTE = "WhatsApp · linked to your primary phone"
    const val TEXTS_ROUTE = "Texts go through the Gateway."
    const val LINK_WHATSAPP = "Link WhatsApp"
    const val MANAGE_TITLE = "Manage WhatsApp"
    const val MANAGE_SUBTITLE = "Confirm it's you to change WhatsApp on Link"
    const val AWAY = "Settings, linking and unlinking work only at home, on the home Wi-Fi without Tailscale."
    const val FOOTER = "Link is one of your WhatsApp linked devices, like WhatsApp on a computer. Calls and texts still go through the Gateway."
    const val UNLINK_TITLE = "Unlink Link from WhatsApp?"
    const val UNLINK_BODY = "Link stops getting WhatsApp messages and deletes what it holds of them. Remove it on your primary phone too, in WhatsApp › Linked devices. Texts keep working."
    const val CALL_BODY = "From your mobile number, through the Gateway. WhatsApp calls stay on your primary phone."
    const val MOVED_TO_TEXTS = "Draft moved to Texts. It goes as an SMS only when you tap Send."
}
