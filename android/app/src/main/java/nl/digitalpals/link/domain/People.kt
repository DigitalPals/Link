package nl.digitalpals.link.domain

import java.text.CollationKey
import java.text.Collator
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import nl.digitalpals.link.api.DeviceCallState
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.HistoryOutcome
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.SmsStatus

/**
 * An avatar: [initials] on tint [tint] (0 to 4) for a name, or a person glyph
 * ([initials] null) for a number that isn't a contact.
 */
data class AvatarSpec(val initials: String?, val tint: Int) {
    companion object {
        /** A number that isn't a contact. */
        val NUMBER = AvatarSpec(null, -1)

        /** Initials on one of five tints, picked from the name alone (the same name, the same colour). */
        fun of(name: String): AvatarSpec {
            val initials = initials(name) ?: return NUMBER
            return AvatarSpec(initials, tint(name))
        }

        /** “Anna de Vries” → “AV”, “Mam” → “M”; null when the name has no letter or digit. */
        fun initials(name: String): String? {
            // The trimmed name's words (split on runs of ASCII white space, as \s+ does), and
            // the first letter or digit of each: the first word's and the last word's count.
            val end = trimEnd(name)
            var i = trimStart(name, end)
            var first = -1
            var last = -1
            var words = 0
            var found = false
            while (i < end) {
                val c = name[i]
                if (isRegexSpace(c)) {
                    found = false
                    i++
                    continue
                }
                val cp = name.codePointAt(i)
                if (!found && Character.isLetterOrDigit(cp)) {
                    found = true
                    if (words == 0) first = cp
                    last = cp
                    words++
                }
                i += Character.charCount(cp)
            }
            if (words == 0) return null
            return if (words == 1) upper(first) else upper(first) + upper(last)
        }

        /** The sum of the name's code points (trimmed) modulo 5: easy to repeat on the iPhone. */
        fun tint(name: String): Int {
            val end = trimEnd(name)
            var sum = 0L
            var i = trimStart(name, end)
            while (i < end) {
                val cp = name.codePointAt(i)
                sum += cp
                i += Character.charCount(cp)
            }
            return (sum % 5).toInt()
        }

        /** One initial as `uppercase(Locale.ROOT)` writes it (“ß” is “SS”); ASCII from a table. */
        private fun upper(cp: Int): String =
            if (cp < 0x80) ASCII_UPPER[cp] else String(Character.toChars(cp)).uppercase(Locale.ROOT)

        private val ASCII_UPPER: Array<String> = Array(0x80) { it.toChar().toString().uppercase(Locale.ROOT) }

        /** java.util.regex's \s: [ \t\n\x0B\f\r]. */
        private fun isRegexSpace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

        /** Where String.trim() (Kotlin's: Char.isWhitespace) would start, before [end]. */
        private fun trimStart(s: String, end: Int): Int {
            var i = 0
            while (i < end && s[i].isWhitespace()) i++
            return i
        }

        /** Where String.trim() would end. */
        private fun trimEnd(s: String): Int {
            var e = s.length
            while (e > 0 && s[e - 1].isWhitespace()) e--
            return e
        }
    }
}

/** One letter of the A–Z list (“#” for names that don't start with a letter A–Z). */
data class ContactSection(val letter: String, val contacts: List<Contact>)

object ContactsList {
    /** A collator per thread: a Collator keeps state while it compares, so one can't be shared. */
    private val collator = object : ThreadLocal<Collator>() {
        override fun initialValue(): Collator = newCollator()
    }

    private fun newCollator(): Collator = Collator.getInstance(Locale.ENGLISH).apply { strength = Collator.PRIMARY }

    /** The scroller's letters. */
    val LETTERS: List<String> = ('A'..'Z').map { it.toString() } + "#"

    /** “A” to “Z” from the folded first letter (“Émile” is under E), else “#”. */
    fun letterOf(name: String): String = letterOfFolded(ContactSearch.fold(name))

    /** [letterOf] for a name already folded. */
    internal fun letterOfFolded(folded: String): String {
        val c = folded.firstOrNull()?.uppercaseChar() ?: return "#"
        return if (c in 'A'..'Z') LETTERS[c - 'A'] else "#"
    }

    /** A–Z, accents and case ignored; names under “#” last; then the contact id. */
    val ORDER: Comparator<Contact> = Comparator { a, b ->
        val la = a.letter
        val lb = b.letter
        when {
            la == "#" && lb != "#" -> 1
            la != "#" && lb == "#" -> -1
            else -> collator.get()!!.compare(a.name, b.name).takeIf { it != 0 } ?: a.id.compareTo(b.id)
        }
    }

    /**
     * [contacts] in [ORDER], each name's collation key made once (not twice per
     * comparison) with a collator of this call's own.
     */
    fun sorted(contacts: List<Contact>): List<Contact> {
        val coll = newCollator()
        class Keyed(val contact: Contact, val hash: Boolean, val key: CollationKey)
        val keyed = Array(contacts.size) { i ->
            val c = contacts[i]
            Keyed(c, c.letter == "#", coll.getCollationKey(c.name))
        }
        keyed.sortWith { a, b ->
            when {
                a.hash && !b.hash -> 1
                !a.hash && b.hash -> -1
                else -> a.key.compareTo(b.key).takeIf { it != 0 } ?: a.contact.id.compareTo(b.contact.id)
            }
        }
        return keyed.map { it.contact }
    }

    fun sections(contacts: List<Contact>): List<ContactSection> {
        val groups = LinkedHashMap<String, MutableList<Contact>>()
        for (c in contacts) groups.getOrPut(c.letter) { ArrayList() } += c
        return groups.map { (letter, list) -> ContactSection(letter, list) }
    }
}

/** A favourite as a tile and a row: the label, the number line, the avatar. */
data class FavouriteTile(
    /** As the server keeps it: E.164 (or 1233). */
    val number: String,
    /** “Anna”, “Anna · Work”, or “06 9876 5432”. */
    val label: String,
    /** The contact's full name, or null for a number that isn't a contact. */
    val name: String?,
    /** “06 1234 5678 · Mobile”, or the formatted number alone. */
    val numberLine: String,
    val contactId: Long?,
    val avatar: AvatarSpec,
) {
    override fun toString(): String = "FavouriteTile(…)"
}

/** A row of search results, keypad suggestions or New message's “To” suggestions. */
data class PersonRow(
    val kind: Kind,
    val title: String,
    val subtitle: String?,
    /** What the row's phone button calls and a tap opens or fills in. */
    val number: String,
    val contactId: Long?,
    val avatar: AvatarSpec,
    /** Bold parts: the matched start of a name, the matched digits of a number. */
    val titleMatch: IntRange? = null,
    val subtitleMatch: IntRange? = null,
    /** Link may call [number]. */
    val callable: Boolean = true,
) {
    enum class Kind { FAVOURITE, CONTACT, NUMBER }

    override fun toString(): String = "PersonRow($kind)"
}

/** A number from Recents or Messages, newest first, with what happened last. */
data class RecentNumber(val number: String, val key: String, val at: Instant, val what: String) {
    override fun toString(): String = "RecentNumber(…)"
}

/** A suggested favourite: the calls and texts with [number] in the last 30 days. */
data class SuggestedFavourite(val number: String, val calls: Int, val texts: Int, val last: Instant) {
    val count: Int get() = calls + texts

    /** “8 calls and texts this month”, “3 calls this month”, “1 text this month”. */
    val line: String
        get() = when {
            calls > 0 && texts > 0 -> "$count calls and texts this month"
            calls > 0 -> if (calls == 1) "1 call this month" else "$calls calls this month"
            else -> if (texts == 1) "1 text this month" else "$texts texts this month"
        }

    override fun toString(): String = "SuggestedFavourite(…)"
}

enum class TimelineIcon {
    IN, OUT, MISSED, OUT_MISSED, DECLINED, TEXT,

    /** The assistant answered and no phone took the call (contract 4.16). */
    ASSISTANT,
}

/** One line of a person page's “Calls and texts”. */
data class TimelineItem(
    val key: String,
    val at: Instant,
    val icon: TimelineIcon,
    val title: String,
    val subtitle: String,
    val missed: Boolean,
    /** A call's id when it has a transcript in any state: the row opens its detail. */
    val transcriptCallId: String? = null,
    /** The quiet mark beside a call with a transcript. */
    val transcript: TranscriptMark? = null,
    /** The call's one-line summary from the history (contract 4.6); private, never logged. */
    val summary: String? = null,
) {
    override fun toString(): String = "TimelineItem($key)"
}

/**
 * The people rules behind Contacts, favourites, search, the keypad's
 * suggestions and the person page. Pure and unit tested; names and numbers
 * stay in memory and out of logs.
 */
object People {
    /** Keypad suggestions: from 2 digits, at most 3 rows. */
    const val KEYPAD_SUGGESTIONS = 3

    /** Calls and texts shown on a person page before “Show all”. */
    const val TIMELINE_FIRST = 20

    // ---- favourites ------------------------------------------------------------------------

    /**
     * Tiles for [favourites] (server order). The label is the contact's given name,
     * else its display name, else the formatted number; a contact with more than
     * one favourite number gets “ · <label>” on each (“Anna · Work”).
     */
    fun tiles(favourites: List<String>, index: ContactIndex): List<FavouriteTile> {
        val n = favourites.size
        val keys = arrayOfNulls<String>(n)
        val contacts = arrayOfNulls<Contact>(n)
        val perContact = HashMap<Long, Int>()
        for (i in 0 until n) {
            val key = ContactNumber.key(favourites[i])
            val c = index.contactForKey(key)
            keys[i] = key
            contacts[i] = c
            if (c != null) perContact[c.id] = (perContact[c.id] ?: 0) + 1
        }
        return List(n) { i ->
            val number = favourites[i]
            val contact = contacts[i]
            val formatted = PhoneFormat.display(number)
            if (contact == null) {
                FavouriteTile(number, formatted, null, formatted, null, if (number == NumberRules.VOICEMAIL) AvatarSpec.of(formatted) else AvatarSpec.NUMBER)
            } else {
                val key = keys[i]
                val label = index.findKey(key)?.label ?: contact.numberFor(key)?.label
                val short = contact.givenName ?: contact.name
                val many = (perContact[contact.id] ?: 0) > 1
                FavouriteTile(
                    number = number,
                    label = if (many) "$short · ${label ?: formatted}" else short,
                    name = contact.name,
                    numberLine = PhoneFormat.numberLine(number, label),
                    contactId = contact.id,
                    avatar = contact.avatar,
                )
            }
        }
    }

    /**
     * The normalized ([FavouritesRules.normalize]) favourites, for checking many numbers
     * against them at once: a number is a favourite when its normalized form is in here.
     */
    fun favouriteKeys(favourites: List<String>): Set<String> = favourites.mapNotNullTo(HashSet()) { FavouritesRules.normalize(it) }

    /**
     * Suggested favourites: the [limit] numbers with the most calls and texts in the
     * 30 days before [now] (both directions, both phones) that Link may call and that
     * aren't favourites yet. Ties: the most recent first.
     */
    fun suggestedFavourites(
        history: List<HistoryEntry>,
        sms: Collection<SmsMessage>,
        favourites: List<String>,
        now: Instant,
        limit: Int = 5,
    ): List<SuggestedFavourite> {
        val from = now.minus(Duration.ofDays(30))
        val until = now.plusSeconds(60)
        val favKeys = favourites.mapNotNullTo(HashSet()) { ContactNumber.key(it) }

        class Acc(val number: String) {
            var calls = 0
            var texts = 0
            var last: Instant = Instant.EPOCH
        }

        /** A writing of a number, normalized and keyed once (the same few numbers come back many times). */
        class Norm(val e164: String?, val key: String?)

        val norms = HashMap<String, Norm>()
        val acc = LinkedHashMap<String, Acc>()
        fun add(raw: String?, at: Instant?, call: Boolean) {
            if (raw == null || at == null || at.isBefore(from) || at.isAfter(until)) return
            val norm = norms.getOrPut(raw) {
                val e = FavouritesRules.normalize(raw)
                Norm(e, e?.let(ContactNumber::key))
            }
            val e164 = norm.e164 ?: return
            val key = norm.key ?: return
            if (key in favKeys) return
            val a = acc.getOrPut(key) { Acc(e164) }
            if (call) a.calls++ else a.texts++
            if (at.isAfter(a.last)) a.last = at
        }
        for (e in history) add(e.remote.shownNumber, parse(e.startedAt), call = true)
        for (m in sms) if (isNumber(m.peer)) add(m.peer, parse(m.createdAt), call = false)
        return acc.values
            .map { SuggestedFavourite(it.number, it.calls, it.texts, it.last) }
            .sortedWith(compareByDescending<SuggestedFavourite> { it.count }.thenByDescending { it.last }.thenBy { it.number })
            .take(limit)
    }

    // ---- numbers from Recents and Messages -------------------------------------------------

    /** Every number in [history] and [sms] (not withheld, not a sender's name), newest first, once. */
    fun recentNumbers(history: List<HistoryEntry>, sms: Collection<SmsMessage>, zone: ZoneId, today: LocalDate): List<RecentNumber> {
        /** A number seen at [at]: a call ([call]) or a text ([text]); what to say about it is written only if it is kept. */
        class Seen(val number: String, val at: Instant, val call: HistoryEntry?, val text: SmsMessage?)

        val all = ArrayList<Seen>(history.size + sms.size)
        for (e in history) {
            val n = e.remote.shownNumber ?: continue
            val at = parse(e.startedAt) ?: continue
            all += Seen(n, at, e, null)
        }
        for (m in sms) {
            if (!isNumber(m.peer)) continue
            val at = parse(m.createdAt) ?: continue
            all += Seen(m.peer, at, null, m)
        }
        // Newest first; a stable sort, so equal times keep calls before texts as they were added.
        all.sortWith { a, b -> b.at.compareTo(a.at) }
        val todayDay = today.toEpochDay()
        val out = LinkedHashMap<String, RecentNumber>()
        for (s in all) {
            val key = ContactNumber.key(s.number) ?: continue
            if (key in out) continue
            val word = when {
                s.call != null -> callWord(s.call)
                s.text!!.directionValue == Direction.OUTBOUND -> "Text sent"
                else -> "Text received"
            }
            out[key] = RecentNumber(s.number, key, s.at, "$word · ${shortDay(s.at, zone, today, todayDay)}")
        }
        return out.values.toList()
    }

    private fun callWord(e: HistoryEntry): String = when {
        RecentsRules.countsAsMissed(e) -> "Missed"
        e.outcomeValue == HistoryOutcome.MISSED || e.outcomeValue == HistoryOutcome.DECLINED -> "Declined"
        e.outcomeValue == HistoryOutcome.ASSISTANT -> "Assistant"
        e.directionValue == Direction.OUTBOUND -> "Outgoing"
        else -> "Incoming"
    }

    private fun shortDay(at: Instant, zone: ZoneId, today: LocalDate, todayDay: Long): String {
        val day = Timestamps.epochDay(at, zone)
        return if (day == todayDay) Timestamps.hhmm(at, zone) else RecentsRules.dayLabel(LocalDate.ofEpochDay(day), today)
    }

    // ---- search ----------------------------------------------------------------------------

    /**
     * Search results for [query]: favourites (in their order), then contacts A–Z, then
     * numbers from Recents and Messages that aren't contacts, newest first. Names match
     * with [ContactSearch.name] (when [names]), numbers with [ContactSearch.number]. Each
     * number shows once. [limit] caps the rows (the keypad shows 3).
     *
     * The query is folded once; contacts are matched on the index's flat arrays of
     * folded names and number digits, so no name is folded and no number formatted here.
     */
    fun search(
        query: String,
        favourites: List<String>,
        index: ContactIndex,
        recent: List<RecentNumber>,
        names: Boolean = true,
        limit: Int = Int.MAX_VALUE,
        /** [tiles] of [favourites] and [index], when the caller has them already. */
        favouriteTiles: List<FavouriteTile>? = null,
    ): List<PersonRow> {
        if (query.isBlank()) return emptyList()
        val q = ContactSearch.Query(query)
        val folded = if (names) q.folded else ""
        val digits = q.digits
        val out = ArrayList<PersonRow>()
        val shown = HashSet<String>()
        fun full() = out.size >= limit

        // 1. Favourites.
        for (tile in favouriteTiles ?: tiles(favourites, index)) {
            if (full()) return out
            val key = ContactNumber.key(tile.number) ?: continue
            val nameHit = if (folded.isNotEmpty() && tile.name != null) nameMatch(index, tile, q) else null
            val numberHit = ContactSearch.numberDigits(digits, key)
            if (nameHit == null && !numberHit) continue
            shown += key
            val title = tile.name ?: tile.label
            out += PersonRow(
                kind = PersonRow.Kind.FAVOURITE,
                title = title,
                subtitle = if (tile.name != null) tile.numberLine else PhoneFormat.kindLabel(tile.number),
                number = tile.number,
                contactId = tile.contactId,
                avatar = tile.avatar,
                titleMatch = nameHit ?: if (tile.name == null) q.numberMatch(title) else null,
                subtitleMatch = if (tile.name != null && nameHit == null) q.numberMatch(tile.numberLine) else null,
            )
        }
        // 2. Contacts, A–Z.
        fun addContact(i: Int, n: ContactNumberEntry, nameHit: IntRange?) {
            val key = n.key ?: return
            if (!shown.add(key)) return
            val c = index.contacts[i]
            out += PersonRow(
                kind = PersonRow.Kind.CONTACT,
                title = c.name,
                subtitle = n.numberLine,
                number = n.shown,
                contactId = c.id,
                avatar = c.avatar,
                titleMatch = nameHit,
                subtitleMatch = if (nameHit == null) q.numberMatch(n.numberLine) else null,
                callable = n.callable != null,
            )
        }
        if (folded.isEmpty()) {
            // Numbers only (the keypad): straight from one number match to the next, A–Z.
            if (digits != null) {
                var e = index.nextNumberHit(digits, 0)
                while (e >= 0) {
                    if (full()) return out
                    addContact(index.contactOfEntry(e), index.entry(e), null)
                    e = index.nextNumberHit(digits, e + 1)
                }
            }
        } else {
            val hits = digits?.let(index::numberHits)
            for (i in index.contacts.indices) {
                if (full()) return out
                val at = index.nameAt(i, folded)
                if (at >= 0) {
                    addContact(i, index.contacts[i].defaultNumber, index.nameRange(i, at, folded.length))
                } else if (hits != null) {
                    for (e in index.firstEntry(i) until index.firstEntry(i + 1)) {
                        if (!hits[e]) continue
                        if (full()) return out
                        addContact(i, index.entry(e), null)
                    }
                }
            }
        }
        // 3. Numbers from Recents and Messages that aren't contacts.
        if (digits == null) return out
        for (r in recent) {
            if (full()) return out
            if (!ContactSearch.numberDigits(digits, r.key)) continue
            if (r.key in shown || index.find(r.number) != null) continue
            shown += r.key
            val title = PhoneFormat.display(r.number)
            out += PersonRow(
                kind = PersonRow.Kind.NUMBER,
                title = title,
                subtitle = r.what,
                number = r.number,
                contactId = null,
                avatar = AvatarSpec.NUMBER,
                titleMatch = q.numberMatch(title),
                callable = FavouritesRules.normalize(r.number) != null,
            )
        }
        return out
    }

    /** A favourite's name match, from its contact's folded name when the index has it. */
    private fun nameMatch(index: ContactIndex, tile: FavouriteTile, q: ContactSearch.Query): IntRange? {
        val name = tile.name ?: return null
        val c = tile.contactId?.let(index::contact)
        return if (c != null && c.name == name) c.fold.match(q.folded) else q.nameMatch(name)
    }

    /** Keypad suggestions for what's typed: numbers only, from 2 digits, at most 3 rows. */
    fun keypadSuggestions(
        input: String,
        favourites: List<String>,
        index: ContactIndex,
        recent: List<RecentNumber>,
        favouriteTiles: List<FavouriteTile>? = null,
    ): List<PersonRow> {
        if (ContactSearch.queryDigits(input) == null) return emptyList()
        return search(input, favourites, index, recent, names = false, limit = KEYPAD_SUGGESTIONS, favouriteTiles = favouriteTiles)
    }

    /**
     * New message's “To” suggestions: contacts by name or number, one row per number
     * (“Name” over “06 1234 5678 · Mobile”), only numbers Link may text.
     */
    fun recipientSuggestions(query: String, index: ContactIndex, limit: Int = 8): List<PersonRow> {
        if (query.isBlank()) return emptyList()
        val q = ContactSearch.Query(query)
        val folded = q.folded
        val digits = q.digits
        if (folded.isEmpty() && digits == null) return emptyList()
        val out = ArrayList<PersonRow>()
        for (i in index.contacts.indices) {
            val at = if (folded.isEmpty()) -1 else index.nameAt(i, folded)
            val nameHit = if (at >= 0) index.nameRange(i, at, folded.length) else null
            val c = index.contacts[i]
            for (n in c.numbers) {
                val callable = n.callable ?: continue
                if (nameHit == null && !ContactSearch.numberDigits(digits, n.key)) continue
                val line = n.shownLine
                out += PersonRow(
                    kind = PersonRow.Kind.CONTACT,
                    title = c.name,
                    subtitle = line,
                    number = callable,
                    contactId = c.id,
                    avatar = c.avatar,
                    titleMatch = nameHit,
                    subtitleMatch = if (nameHit == null) q.numberMatch(line) else null,
                )
                if (out.size >= limit) return out
            }
        }
        return out
    }

    // ---- the person page -------------------------------------------------------------------

    /**
     * “Calls and texts” on a person page: history entries and SMS messages whose number
     * has the contact key of one of the person's numbers ([keys]), newest first.
     * [labels] (key → “Mobile”) names the number when the person has more than one.
     */
    fun timeline(
        keys: Set<String>,
        labels: Map<String, String?>,
        history: List<HistoryEntry>,
        sms: Collection<SmsMessage>,
        selfDeviceId: String?,
        zone: ZoneId,
        today: LocalDate,
    ): List<TimelineItem> {
        if (keys.isEmpty()) return emptyList()
        val many = keys.size > 1
        val out = ArrayList<TimelineItem>()
        for (e in history) {
            val n = e.remote.shownNumber ?: continue
            val key = ContactNumber.key(n) ?: continue
            if (key !in keys) continue
            val at = parse(e.startedAt) ?: continue
            out += callItem(e, at, if (many) labels[key] else null, selfDeviceId, zone, today)
        }
        for (m in sms) {
            if (!isNumber(m.peer)) continue
            val key = ContactNumber.key(m.peer) ?: continue
            if (key !in keys) continue
            val at = parse(m.createdAt) ?: continue
            val out1 = m.directionValue == Direction.OUTBOUND
            val by = m.sentBy?.let { if (it.deviceId == selfDeviceId) "This phone" else it.name }
            out += TimelineItem(
                key = "m:" + m.messageId,
                at = at,
                icon = TimelineIcon.TEXT,
                title = "“" + m.body.replace('\n', ' ').trim() + "”",
                subtitle = listOfNotNull(
                    when {
                        !out1 -> "Text received"
                        // As the conversation words them (docs/sms.md 5.3).
                        m.statusValue == SmsStatus.FAILED -> "Not sent"
                        m.statusValue == SmsStatus.UNCERTAIN -> "Not sure it was sent"
                        else -> "Text sent"
                    },
                    dayTime(at, zone, today),
                    if (many) labels[key] else null,
                    if (out1) by else null,
                ).joinToString(" · "),
                missed = false,
            )
        }
        return out.sortedWith(compareByDescending<TimelineItem> { it.at }.thenBy { it.key })
    }

    private fun callItem(e: HistoryEntry, at: Instant, label: String?, self: String?, zone: ZoneId, today: LocalDate): TimelineItem {
        val ended = parse(e.endedAt) ?: at
        val talk = parse(e.answeredAt)?.let { RecentsRules.duration(Duration.between(it, ended)) }
        val who = e.handledBy?.let { if (it.deviceId == self) "This phone" else it.name }
        val reason = CallRules.reasonText(e.endReasonValue)
        val whenText = dayTime(at, zone, today)
        val (icon, title, detail) = when (e.outcomeValue) {
            HistoryOutcome.ANSWERED -> Triple(
                TimelineIcon.IN,
                listOfNotNull("Incoming call", talk).joinToString(" · "),
                listOfNotNull(
                    e.assistant?.let { ReceptionistRules.outcome(it.outcome, null) },
                    who?.let { if (it == "This phone") it else "Answered on $it" },
                ).joinToString(" · ").ifEmpty { null },
            )
            HistoryOutcome.ASSISTANT -> Triple(
                TimelineIcon.ASSISTANT,
                ReceptionistRules.outcome(e.assistant?.outcome.orEmpty(), e.assistant?.message),
                ReceptionistRules.URGENT.takeIf { ReceptionistRules.urgent(e) },
            )
            HistoryOutcome.MISSED ->
                if (e.deviceValue == DeviceCallState.DECLINED) {
                    Triple(TimelineIcon.DECLINED, "Declined call", "Declined on this phone")
                } else {
                    Triple(TimelineIcon.MISSED, "Missed call", reason.takeIf { label == null })
                }
            HistoryOutcome.DECLINED -> Triple(TimelineIcon.DECLINED, "Declined call", who)
            HistoryOutcome.COMPLETED -> Triple(TimelineIcon.OUT, listOfNotNull("Outgoing call", talk).joinToString(" · "), who)
            HistoryOutcome.NOT_CONNECTED -> Triple(TimelineIcon.OUT_MISSED, "Outgoing call", listOfNotNull(who, reason).joinToString(" · ").ifEmpty { null })
            HistoryOutcome.UNKNOWN -> Triple(if (e.directionValue == Direction.OUTBOUND) TimelineIcon.OUT else TimelineIcon.IN, "Call", null)
        }
        return TimelineItem(
            key = "c:" + e.callId,
            at = at,
            icon = icon,
            title = title,
            subtitle = listOfNotNull(whenText, label, detail, ReceptionistRules.SUSPECTED_SPAM.takeIf { e.suspectedSpam == true }).joinToString(" · "),
            missed = RecentsRules.countsAsMissed(e),
            transcriptCallId = e.callId.takeIf { TranscriptRules.has(e) || e.assistant != null },
            transcript = TranscriptRules.mark(e),
            // The assistant's message is the title already.
            summary = e.summary?.takeIf { it.isNotBlank() && e.outcomeValue != HistoryOutcome.ASSISTANT },
        )
    }

    /** “Today 21:04”, “Yesterday 18:15”, “Monday 19:30”, “1 Dec 19:30”. */
    fun dayTime(at: Instant, zone: ZoneId, today: LocalDate): String =
        "${RecentsRules.dayLabel(LocalDate.ofEpochDay(Timestamps.epochDay(at, zone)), today)} ${Timestamps.hhmm(at, zone)}"

    /** [dayTime] inside a sentence: “today 21:04”, “yesterday 18:15”, “Monday 19:30”. */
    fun dayTimeInline(at: Instant, zone: ZoneId, today: LocalDate): String {
        val s = dayTime(at, zone, today)
        return if (s.startsWith("Today") || s.startsWith("Yesterday")) s.replaceFirstChar { it.lowercaseChar() } else s
    }

    private fun isNumber(peer: String): Boolean = peer.isNotEmpty() && peer.all { it.isDigit() || it == '+' }

    private fun parse(s: String?): Instant? = Timestamps.parse(s)
}
