package nl.digitalpals.link.domain

/**
 * The contact number key: a line-by-line port of contract.ContactKey
 * (server/callsvc/contract/contacts.go), tested against
 * server/callsvc/contract/testdata/contact_numbers.json. A number Link shows (a
 * call's remote.number, an SMS peer, a history number) and a number in the
 * phone's own address book match when their keys are equal.
 */
object ContactNumber {
    /** The key of [raw], or null when it has none (an alphanumeric SMS sender, for example). */
    fun key(raw: String): String? {
        val n = raw.length
        // Already a key (E.164 as the server sends numbers): the string itself, nothing built.
        if (n in 4..16 && raw[0] == '+' && !(n >= 5 && raw[1] == '3' && raw[2] == '1' && raw[3] == '0')) {
            var digits = true
            for (i in 1 until n) {
                if (raw[i] !in '0'..'9') {
                    digits = false
                    break
                }
            }
            if (digits) return raw
        }
        var start = 0
        // 1. tel: (ASCII, any case)
        if (n >= 4 && asciiLower(raw[0]) == 't' && asciiLower(raw[1]) == 'e' && asciiLower(raw[2]) == 'l' && raw[3] == ':') {
            start = 4
        }
        // 2. Extension markers: , ; p P w W x X, or "ext" in any case.
        var end = n
        for (i in start until n) {
            if (i + 3 <= n && asciiLower(raw[i]) == 'e' && asciiLower(raw[i + 1]) == 'x' && asciiLower(raw[i + 2]) == 't') {
                end = i
                break
            }
            if (isMarker(raw[i])) {
                end = i
                break
            }
        }
        // 3 and 4. Drop separators; keep only an optional leading '+' and ASCII digits.
        // Written from index 3 on, so up to three characters (“+31”) fit in front.
        val buf = CharArray(end - start + 3)
        var plus = false
        var count = 0
        var i = start
        while (i < end) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            when {
                separator(cp) -> continue
                cp in '0'.code..'9'.code -> buf[3 + count++] = cp.toChar()
                cp == '+'.code && !plus && count == 0 -> plus = true
                else -> return null
            }
        }
        // The digits are buf[from until 3 + count]; the result gets a prefix written just before them.
        var from = 3
        val digitsEnd = 3 + count
        // 5. 00 -> +
        if (!plus && count >= 2 && buf[3] == '0' && buf[4] == '0') {
            plus = true
            from = 5
        }
        val len = digitsEnd - from
        if (plus && len + 1 >= 5 && buf[from] == '3' && buf[from + 1] == '1' && buf[from + 2] == '0') {
            // 6. +31 (0)6… -> +31 6…: "+31" over the "310".
            buf[from] = '+'
            buf[from + 1] = '3'
            buf[from + 2] = '1'
            return checked(buf, from, digitsEnd - from, digitsEnd - from - 1)
        }
        if (DialingProfile.current.isDutch && !plus && len >= 2 && buf[from] == '0' && buf[from + 1] in '1'..'9') {
            // 7. National: "+31" over the leading "0" and the two free places before it.
            buf[from - 2] = '+'
            buf[from - 1] = '3'
            buf[from] = '1'
            return checked(buf, from - 2, len + 2, len + 1)
        }
        // 8. Anything else stays as it is.
        if (plus) {
            buf[from - 1] = '+'
            return checked(buf, from - 1, len + 1, len)
        }
        return checked(buf, from, len, len)
    }

    /** 9. The key when it has 3 to 15 digits, else null. */
    private fun checked(buf: CharArray, at: Int, length: Int, digits: Int): String? =
        if (digits < 3 || digits > 15) null else String(buf, at, length)

    private fun isMarker(c: Char): Boolean = when (c) {
        ',', ';', 'p', 'P', 'w', 'W', 'x', 'X' -> true
        else -> false
    }

    /**
     * A number picked from the address book, cleaned to what the keypad and the
     * “To” field hold: the key when there is one (so `+31 (0)6 …` and `0031…`
     * become `+316…`), otherwise only the dialable characters. The normal
     * number rules check it afterwards.
     */
    fun dialable(raw: String): String = key(raw) ?: dialableChars(raw)

    /** Only the digits, `+`, `*` and `#` of [raw]. */
    internal fun dialableChars(raw: String): String = raw.filter { it in '0'..'9' || it == '+' || it == '*' || it == '#' }

    /** Only ASCII letters fold: Unicode case folding must not turn other characters into t, e, l, x. */
    private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') c + 32 else c

    /**
     * White_Space, format and direction marks, and the separators people type
     * (contract.contactSeparator). Listed by hand: Java's own whitespace helpers
     * disagree with Unicode White_Space (isWhitespace excludes U+00A0, for one).
     */
    private fun separator(r: Int): Boolean = when {
        r in 0x09..0x0d || r == 0x20 || r == 0x85 || r == 0xa0 || r == 0x1680 -> true
        r in 0x2000..0x200a || r == 0x2028 || r == 0x2029 || r == 0x202f || r == 0x205f || r == 0x3000 -> true
        r in 0x200b..0x200f || r in 0x202a..0x202e || r in 0x2060..0x2069 || r == 0xfeff -> true
        r == '-'.code || r == '.'.code || r == '/'.code || r == '('.code || r == ')'.code || r in 0x2010..0x2015 -> true
        else -> false
    }
}

/** A name from the phone's address book for a number, and the number's label there (“Mobile”, “Work”). */
data class ContactMatch(val name: String, val label: String? = null) {
    /** Never prints the name: contacts stay out of logs. */
    override fun toString(): String = "ContactMatch(…)"
}

/** One phone number of one contact, as read from the address book. */
data class ContactPhone(
    val contactId: Long,
    val name: String,
    val starred: Boolean,
    val number: String,
    val label: String?,
    /** ContactsContract's lookup key: the system's own screens open the contact with it. */
    val lookupKey: String? = null,
    /** The structured given name (“Anna”), for favourite tiles. */
    val givenName: String? = null,
    /** The number the contact marks as its default (IS_SUPER_PRIMARY or IS_PRIMARY). */
    val isDefault: Boolean = false,
) {
    override fun toString(): String = "ContactPhone(id=$contactId)"
}

/**
 * One number of a [Contact]: as saved, with its label and its contact number key
 * ([key] is [ContactNumber.key] of [number], as [ContactIndex] builds it). What the
 * lists, search and the person page show for it is worked out once, here.
 */
data class ContactNumberEntry(val number: String, val label: String?, val key: String?, val isDefault: Boolean = false) {
    /** [ContactNumber.dialable] of [number]. */
    val dialable: String = key ?: ContactNumber.dialableChars(number)

    /** E.164 (or 1233) when Link may call it, else null (a foreign, premium or short number). */
    val callable: String? = (NumberRules.normalizeOutbound(dialable) as? NumberCheck.Allowed)?.e164

    /** What a tap calls or fills in: [callable], else [dialable]. */
    val shown: String get() = callable ?: dialable

    /** “06 1234 5678 · Mobile”: [PhoneFormat.numberLine] of [dialable]. */
    val numberLine: String = PhoneFormat.numberLine(dialable, label)

    /** [PhoneFormat.numberLine] of [shown]. */
    val shownLine: String = if (callable == null || callable == dialable) numberLine else PhoneFormat.numberLine(callable, label)

    /** [PhoneFormat.display] of [shown]. */
    val shownDisplay: String = PhoneFormat.display(shown)

    override fun toString(): String = "ContactNumberEntry(…)"
}

/**
 * A contact of the phone's address book that has at least one phone number.
 * Only in memory; never logged ([toString] prints the id only). Its letter, avatar,
 * folded name and default number are worked out once, when the index is built.
 */
data class Contact(
    val id: Long,
    val lookupKey: String?,
    val name: String,
    val givenName: String?,
    val starred: Boolean,
    val numbers: List<ContactNumberEntry>,
) {
    /**
     * Call, Message and the star on the person page act on this number: the one the
     * contact marks as default, else the first Link may call, else the first.
     */
    val defaultNumber: ContactNumberEntry =
        numbers.firstOrNull { it.isDefault } ?: numbers.firstOrNull { it.callable != null } ?: numbers.first()

    /** The contact's number with this key, if any. */
    fun numberFor(key: String?): ContactNumberEntry? = key?.let { k -> numbers.firstOrNull { it.key == k } }

    val keys: Set<String> = numbers.mapNotNullTo(LinkedHashSet()) { it.key }

    /** [ContactsList.letterOf] the name. */
    val letter: String

    /** [AvatarSpec.of] the name. */
    val avatar: AvatarSpec = AvatarSpec.of(name)

    /** The name folded for search, with its word starts and the way back to the name's own indices. */
    internal val fold: ContactSearch.Folded = ContactSearch.Folded.of(name)

    init {
        letter = ContactsList.letterOfFolded(fold.text)
    }

    override fun toString(): String = "Contact(id=$id)"
}

/** Finds the contact for a number Link shows; never blocks. */
fun interface ContactLookup {
    fun find(number: String): ContactMatch?

    companion object {
        val NONE = ContactLookup { null }
    }
}

/**
 * The in-memory index: contact number key → the best contact. Several contacts
 * with one key: starred first, then display name (case-insensitive), then
 * contact id. Only exact key equality matches. It also holds every contact
 * with a phone number, A–Z, for the Contacts list, search and the person page,
 * with the A–Z [sections] and flat arrays that search scans ([People.search]).
 */
class ContactIndex private constructor(
    private val byKey: Map<String, ContactMatch>,
    val loaded: Boolean,
    private val idByKey: Map<String, Long> = emptyMap(),
    /** Every contact with at least one phone number, A–Z ([ContactsList.ORDER]). */
    val contacts: List<Contact> = emptyList(),
    /** The address-book rows this index was built from: the same rows give the same index. */
    internal val source: List<ContactPhone> = emptyList(),
) : ContactLookup {
    private val byId: Map<Long, Contact> = HashMap<Long, Contact>(contacts.size * 2).also { m -> contacts.forEach { m[it.id] = it } }

    /** The Contacts list's letters, A–Z then “#” ([ContactsList.sections]). */
    val sections: List<ContactSection> = ContactsList.sections(contacts)

    // ---- what search scans: one flat run of folded names and one of number digits ----

    /** Every contact's folded name, one after another; contact i's is names[nameOff[i] until nameOff[i + 1]]. */
    private val names: String
    private val nameOff = IntArray(contacts.size + 1)

    /** The word starts of every name, as indices into [names]; contact i's are starts[startOff[i] until startOff[i + 1]]. */
    private val starts: IntArray
    private val startOff = IntArray(contacts.size + 1)

    /** Every number of every contact in order; contact i's are entries[entryOff[i] until entryOff[i + 1]]. */
    private val entries: Array<ContactNumberEntry>
    private val entryOff = IntArray(contacts.size + 1)

    /** The contact of each entry. */
    private val entryContact: IntArray

    /**
     * Each entry's searchable digits, “intl|national|” (national only for +31), one after
     * another; entry e's are digits[digitOff[e] until digitOff[e + 1]]. The `|` keeps a
     * match inside one entry.
     */
    private val digits: String
    private val digitOff: IntArray

    init {
        val nb = StringBuilder()
        var startCount = 0
        var entryCount = 0
        for (c in contacts) {
            startCount += c.fold.starts.size
            entryCount += c.numbers.size
        }
        val st = IntArray(startCount)
        var k = 0
        for ((i, c) in contacts.withIndex()) {
            nameOff[i] = nb.length
            startOff[i] = k
            for (s in c.fold.starts) st[k++] = nb.length + s
            nb.append(c.fold.text)
        }
        nameOff[contacts.size] = nb.length
        startOff[contacts.size] = k
        names = nb.toString()
        starts = st

        val all = arrayOfNulls<ContactNumberEntry>(entryCount)
        val owner = IntArray(entryCount)
        val db = StringBuilder(entryCount * 24)
        val dOff = IntArray(entryCount + 1)
        var e = 0
        for ((i, c) in contacts.withIndex()) {
            entryOff[i] = e
            for (n in c.numbers) {
                all[e] = n
                owner[e] = i
                dOff[e] = db.length
                appendDigits(db, n.key)
                e++
            }
        }
        entryOff[contacts.size] = e
        dOff[entryCount] = db.length
        @Suppress("UNCHECKED_CAST")
        entries = all as Array<ContactNumberEntry>
        entryContact = owner
        digits = db.toString()
        digitOff = dOff
    }

    override fun find(number: String): ContactMatch? = ContactNumber.key(number)?.let(byKey::get)

    /** [find] for a number already keyed ([ContactNumber.key]). */
    internal fun findKey(key: String?): ContactMatch? = key?.let(byKey::get)

    /** The contact whose number [number] is (the same one [find] names), or null. */
    fun contactFor(number: String): Contact? = contactForKey(ContactNumber.key(number))

    /** [contactFor] for a number already keyed. */
    internal fun contactForKey(key: String?): Contact? = key?.let(idByKey::get)?.let(byId::get)

    fun contact(id: Long): Contact? = byId[id]

    val size: Int get() = byKey.size

    // ---- search over the flat arrays ----------------------------------------------------------

    /**
     * Where folded query [q] matches contact [i]'s folded name at a word start (an index
     * into that folded name), or -1: [ContactSearch.nameMatch] without folding the name.
     */
    internal fun nameAt(i: Int, q: String): Int {
        val base = nameOff[i]
        val last = nameOff[i + 1] - q.length
        for (k in startOff[i] until startOff[i + 1]) {
            val s = starts[k]
            if (s > last) return -1
            if (names.regionMatches(s, q, 0, q.length)) return s - base
        }
        return -1
    }

    /** The bold part of contact [i]'s name for a match of [qLength] folded chars at [at] ([nameAt]). */
    internal fun nameRange(i: Int, at: Int, qLength: Int): IntRange {
        val f = contacts[i].fold
        return f.origin[at] until f.originEnd[at + qLength - 1]
    }

    /** Contact [i]'s entries: [entry] from [firstEntry] until [firstEntry] of i + 1. */
    internal fun firstEntry(i: Int): Int = entryOff[i]

    internal fun entry(e: Int): ContactNumberEntry = entries[e]

    internal fun contactOfEntry(e: Int): Int = entryContact[e]

    internal val entryCount: Int get() = entries.size

    /**
     * The next entry from [fromEntry] on whose number matches the query digits [q]
     * ([ContactSearch.number]), or -1. Entries come in index order (A–Z, then each
     * contact's own order), each once.
     */
    internal fun nextNumberHit(q: String, fromEntry: Int): Int {
        if (fromEntry >= entries.size) return -1
        val at = digits.indexOf(q, digitOff[fromEntry])
        if (at < 0) return -1
        return entryAt(at)
    }

    /** Which entries' numbers match the query digits [q]. */
    internal fun numberHits(q: String): BooleanArray {
        val hits = BooleanArray(entries.size)
        var at = digits.indexOf(q)
        while (at >= 0) {
            val e = entryAt(at)
            hits[e] = true
            // On to the next entry: one hit per entry is enough.
            at = digits.indexOf(q, digitOff[e + 1])
        }
        return hits
    }

    /** The entry whose digits hold [digits] index [at]. */
    private fun entryAt(at: Int): Int {
        var lo = 0
        var hi = entries.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (digitOff[mid] <= at) lo = mid else hi = mid - 1
        }
        return lo
    }

    override fun toString(): String = "ContactIndex(keys=${byKey.size}, loaded=$loaded)"

    companion object {
        /** Nothing loaded (no permission, signed out, or not read yet). */
        val EMPTY = ContactIndex(emptyMap(), loaded = false)

        /** The order between contacts that share a key. */
        val PREFERENCE: Comparator<ContactPhone> =
            compareByDescending<ContactPhone> { it.starred }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                .thenBy { it.contactId }

        /** [ContactSearch.number]'s digits of [key]: “intl|” and, for +31, “national|”. */
        private fun appendDigits(out: StringBuilder, key: String?) {
            if (key == null) return
            val from = if (key.startsWith('+')) 1 else 0
            if (key.length == from) return
            for (i in from until key.length) if (key[i] !in '0'..'9') return
            out.append(key, from, key.length).append('|')
            if (key.startsWith("+31")) out.append('0').append(key, 3, key.length).append('|')
        }

        fun of(phones: Iterable<ContactPhone>): ContactIndex {
            val rows = phones as? List<ContactPhone> ?: phones.toList()
            val best = HashMap<String, ContactPhone>()
            // Each contact's rows, by their position in [rows]; each row's key worked out once.
            val grouped = LinkedHashMap<Long, IntList>()
            val rowKeys = arrayOfNulls<String>(rows.size)
            for ((r, p) in rows.withIndex()) {
                if (p.name.isBlank()) continue
                grouped.getOrPut(p.contactId) { IntList() }.add(r)
                val key = ContactNumber.key(p.number) ?: continue
                rowKeys[r] = key
                val cur = best[key]
                if (cur == null || PREFERENCE.compare(p, cur) < 0) best[key] = p
            }
            val contacts = ArrayList<Contact>(grouped.size)
            for ((id, list) in grouped) {
                val first = rows[list[0]]
                val seen = HashSet<String>()
                val numbers = ArrayList<ContactNumberEntry>(list.size)
                var lookupKey: String? = null
                var givenName: String? = null
                var starred = false
                for (j in 0 until list.size) {
                    val r = list[j]
                    val p = rows[r]
                    if (lookupKey == null) lookupKey = p.lookupKey?.takeIf(String::isNotBlank)
                    if (givenName == null) givenName = p.givenName?.trim()?.takeIf(String::isNotBlank)
                    if (p.starred) starred = true
                    val key = rowKeys[r]
                    // One entry per number: a contact synced from two accounts often has it twice.
                    if (!seen.add(key ?: ("raw:" + p.number))) continue
                    numbers += ContactNumberEntry(p.number, p.label?.takeIf { it.isNotBlank() }, key, p.isDefault)
                }
                contacts += Contact(
                    id = id,
                    lookupKey = lookupKey,
                    name = first.name.trim(),
                    givenName = givenName,
                    starred = starred,
                    numbers = numbers,
                )
            }
            val byKey = HashMap<String, ContactMatch>(best.size * 2)
            val idByKey = HashMap<String, Long>(best.size * 2)
            for ((key, p) in best) {
                byKey[key] = ContactMatch(p.name, p.label?.takeIf { it.isNotBlank() })
                idByKey[key] = p.contactId
            }
            return ContactIndex(
                byKey = byKey,
                loaded = true,
                idByKey = idByKey,
                contacts = ContactsList.sorted(contacts),
                source = rows,
            )
        }

        /** The best of [phones] for [number] (a single lookup for a cold push), or null. */
        fun best(number: String, phones: Iterable<ContactPhone>): ContactMatch? =
            bestPhone(number, phones)?.let { ContactMatch(it.name, it.label?.takeIf { l -> l.isNotBlank() }) }

        /** The row [best] names, or null. */
        fun bestPhone(number: String, phones: Iterable<ContactPhone>): ContactPhone? {
            val key = ContactNumber.key(number) ?: return null
            return phones.filter { it.name.isNotBlank() && ContactNumber.key(it.number) == key }.minWithOrNull(PREFERENCE)
        }
    }

    /** A growable list of ints (row positions), without boxing. */
    private class IntList {
        private var items = IntArray(2)
        var size = 0
            private set

        fun add(v: Int) {
            if (size == items.size) items = items.copyOf(size * 2)
            items[size++] = v
        }

        operator fun get(i: Int): Int = items[i]
    }
}
