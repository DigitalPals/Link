package nl.digitalpals.link.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.HandledBy
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.RemoteParty
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.SmsStatus
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.ContactIndex
import nl.digitalpals.link.domain.ContactLookup
import nl.digitalpals.link.domain.ContactNumber
import nl.digitalpals.link.domain.ContactPhone
import nl.digitalpals.link.domain.ContactSearch
import nl.digitalpals.link.domain.ContactsList
import nl.digitalpals.link.domain.FavouritesRules
import nl.digitalpals.link.domain.NumberRules
import nl.digitalpals.link.domain.People
import nl.digitalpals.link.domain.PendingSend
import nl.digitalpals.link.domain.PersonRow
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.RecentNumber
import nl.digitalpals.link.domain.RecentsRules
import nl.digitalpals.link.domain.RecentsSection
import nl.digitalpals.link.domain.SmsRules
import nl.digitalpals.link.domain.SuggestedFavourite
import nl.digitalpals.link.domain.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Differential parity tests comparing the optimized list-level fast paths
 * ([People.search], [People.keypadSuggestions], [People.recipientSuggestions],
 * [addFavouriteState], [ContactsList.sections], [RecentsRules.sections], and
 * [SmsRules.conversations]) against direct ports of the pre-optimization logic.
 * Made-up test data only — no real phone numbers.
 */
class ListFastPathParityTest {
    private val selfDevice = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"
    private val now = Instant.parse("2026-12-10T21:00:00Z")
    private val today = LocalDate.of(2026, 12, 10)
    private val amsterdam = ZoneId.of("Europe/Amsterdam")

    private fun buildDataset(): Triple<ContactIndex, List<HistoryEntry>, List<SmsMessage>> {
        val firsts = listOf("Anna", "Bram", "Émile", "Søren", "Zoë", "René", "Chloé", "Ånne", "Anne-Jan", "123")
        val lasts = listOf("de Vries", "van den Berg", "O'Brien", "Straße", "Bakker", "Jansen", "Visser", "Dubois")
        val phones = ArrayList<ContactPhone>()
        for (i in 1..80) {
            val first = firsts[(i - 1) % firsts.size]
            val last = lasts[((i - 1) / firsts.size) % lasts.size]
            val name = if (i % 13 == 0) "$i Taxi Service" else "$first $last"
            val block1 = 1000 + ((i * 73) % 9000)
            val block2 = 1000 + ((i * 197) % 9000)
            val mobile = if (i % 3 == 0) "+31 6 %04d %04d".format(block1, block2) else "06 %04d %04d".format(block1, block2)
            phones += ContactPhone(
                contactId = i.toLong(),
                name = name,
                starred = i <= 6,
                number = mobile,
                label = "Mobile",
                lookupKey = "lk-$i",
                givenName = first,
                isDefault = true,
            )
            if (i % 2 == 0) {
                // Mix Dutch landlines, German non-callable numbers, and shared numbers across contacts.
                val second = when {
                    i % 10 == 0 -> "+49 151 %08d".format(10000000 + i)
                    i % 14 == 0 -> "06 1073 1197" // duplicate across contacts
                    else -> "020 %03d %04d".format(100 + ((i * 37) % 900), 1000 + ((i * 113) % 9000))
                }
                phones += ContactPhone(
                    contactId = i.toLong(),
                    name = name,
                    starred = i <= 6,
                    number = second,
                    label = if (i % 4 == 0) "Work" else null,
                    lookupKey = "lk-$i",
                    givenName = first,
                    isDefault = false,
                )
            }
        }
        val index = ContactIndex.of(phones)

        val history = ArrayList<HistoryEntry>()
        val callTimes = listOf(
            // Includes Amsterdam DST transition days + recent + older year.
            Instant.parse("2026-12-10T20:50:00Z"),
            Instant.parse("2026-12-10T20:45:00Z"),
            Instant.parse("2026-12-09T18:10:00Z"),
            Instant.parse("2026-10-25T00:30:00Z"),
            Instant.parse("2026-10-25T01:30:00Z"),
            Instant.parse("2026-03-29T00:30:00Z"),
            Instant.parse("2026-03-29T01:30:00Z"),
            Instant.parse("2025-12-08T10:00:00Z"),
        )
        for (i in 0 until 60) {
            val base = callTimes[i % callTimes.size].minusSeconds((i * 97).toLong())
            val dir = if (i % 3 == 0) "outbound" else "inbound"
            val outcome = when {
                dir == "outbound" -> if (i % 6 == 0) "not_connected" else "completed"
                i % 5 == 0 -> "missed"
                i % 7 == 0 -> "declined"
                else -> "answered"
            }
            val peer = when {
                i % 11 == 0 -> null
                i % 17 == 0 -> "1233"
                i % 4 == 0 -> "+3169999%04d".format(1000 + (i % 7))
                else -> "+316%04d%04d".format(1000 + (((i % 20) + 1) * 73) % 9000, 1000 + (((i % 20) + 1) * 197) % 9000)
            }
            val pres = if (peer == null) if (i % 22 == 0) "restricted" else "unavailable" else "allowed"
            history += HistoryEntry(
                callId = "call-%03d".format(i),
                direction = dir,
                outcome = outcome,
                endReason = if (outcome == "missed") "timeout" else "completed",
                remote = RemoteParty(number = peer, presentation = pres),
                startedAt = base.toString(),
                answeredAt = if (outcome == "answered" || outcome == "completed") base.plusSeconds(5).toString() else null,
                endedAt = base.plusSeconds(35).toString(),
                handledBy = if (outcome == "answered") HandledBy(deviceId = selfDevice, name = "Fold") else null,
            )
        }

        val sms = ArrayList<SmsMessage>()
        val peers = (0 until 15).map { p ->
            when {
                p == 0 -> "Odido"
                p < 10 -> "+316%04d%04d".format(1000 + ((p + 1) * 73) % 9000, 1000 + ((p + 1) * 197) % 9000)
                else -> "+3168888%04d".format(1000 + p)
            }
        }
        for (i in 0 until 120) {
            val peer = peers[i % peers.size]
            val at = now.minusSeconds((i * 1700).toLong())
            val dir = if (peer == "Odido" || i % 2 == 0) "inbound" else "outbound"
            val status = when {
                dir == "inbound" -> "received"
                i % 19 == 0 -> "uncertain"
                i % 23 == 0 -> "failed"
                else -> "sent"
            }
            sms += SmsMessage(
                messageId = "msg-%03d".format(i),
                direction = dir,
                status = status,
                peer = peer,
                body = "Message #$i\nsecond line",
                sentBy = if (dir == "outbound") HandledBy(selfDevice, "Fold") else null,
                createdAt = at.toString(),
                updatedAt = at.toString(),
            )
        }
        return Triple(index, history, sms)
    }

    @Test
    fun searchAndSuggestionsMatchBaselineImplementation() {
        val (index, history, sms) = buildDataset()
        val favourites = listOf(
            index.contacts[0].numbers[0].callable!!,
            index.contacts[3].numbers[0].callable!!,
            "+31699991000",
            "1233",
        )
        val recent = People.recentNumbers(history, sms, amsterdam, today)
        val queries = listOf(
            "", "   ", "a", "an", "de vr", "rene", "soren", "chloe", "anne-jan",
            "06", "0610", "+31 6", "020", "123", "1233", "9999", "zzz", "taxi", "4915",
        )
        for (q in queries) {
            assertEquals("search($q, names=true)", refSearch(q, favourites, index, recent, names = true, limit = Int.MAX_VALUE), People.search(q, favourites, index, recent))
            assertEquals("search($q, names=false, limit=3)", refSearch(q, favourites, index, recent, names = false, limit = 3), People.search(q, favourites, index, recent, names = false, limit = 3))
            assertEquals("keypad($q)", refKeypadSuggestions(q, favourites, index, recent), People.keypadSuggestions(q, favourites, index, recent))
            assertEquals("recipients($q)", refRecipientSuggestions(q, index), People.recipientSuggestions(q, index))
        }
        assertEquals(refContactsSections(index), ContactsList.sections(index.contacts))
    }

    @Test
    fun addFavouriteStateMatchesBaselineImplementation() {
        val (index, history, sms) = buildDataset()
        val favourites = listOf(index.contacts[0].numbers[0].callable!!, "+31699991000")
        val suggested = People.suggestedFavourites(history, sms, favourites, now)
        val queries = listOf("", "  ", "an", "de vr", "rene", "06", "0610", "+31612345678", "020 123 4567", "zzz", "+49 151")
        for (q in queries) {
            assertEquals(
                "addFavouriteState($q)",
                refAddFavouriteState(q, favourites, suggested, index, canEdit = true),
                addFavouriteState(q, favourites, suggested, index, canEdit = true),
            )
        }
    }

    @Test
    fun recentsSectionsMatchBaselineAcrossQueriesAndZones() {
        val (index, history, _) = buildDataset()
        val seenUpTo = now.minusSeconds(3600)
        val zones = listOf(amsterdam, ZoneId.of("UTC"), ZoneId.of("America/New_York"))
        val queries = listOf("", "an", "de vr", "06", "1233", "voicemail", "zzz")
        for (zone in zones) {
            for (missedOnly in listOf(false, true)) {
                for (q in queries) {
                    assertEquals(
                        "recents($zone, missed=$missedOnly, q=$q)",
                        refRecentsSections(history, selfDevice, seenUpTo, zone, today, missedOnly, index, q),
                        RecentsRules.sections(history, selfDevice, seenUpTo, zone, today, missedOnly, index, q),
                    )
                }
            }
        }
    }

    @Test
    fun smsConversationsMatchBaselineWithPendingAndUnread() {
        val (index, _, sms) = buildDataset()
        val baseline = now.minusSeconds(12_000)
        val readUpTo = mapOf(
            sms[0].peer to now.minusSeconds(4_000),
            sms[1].peer to now.minusSeconds(1_000),
        )
        val pending = listOf(
            PendingSend("k1", sms[2].peer, "Still sending", now.plusSeconds(10), PendingSend.State.SENDING, seenBefore = 1L),
            PendingSend("k2", "+31677771234", "Unsure brand new peer", now.minusSeconds(60), PendingSend.State.UNSURE, seenBefore = 2L),
            PendingSend("k3", sms[3].peer, "Old failed", now.minusSeconds(100_000), PendingSend.State.NOT_SENT, seenBefore = 3L),
        )
        for (zone in listOf(amsterdam, ZoneId.of("UTC"), ZoneId.of("America/New_York"))) {
            val expected = refConversations(sms, pending, readUpTo, baseline, zone, today, index)
            val actual = SmsRules.conversations(sms, pending, readUpTo, baseline, zone, today, index)
            assertEquals("conversations($zone)", expected, actual)
            assertTrue(actual.isNotEmpty())
        }
    }

    // ---- Baseline reference implementations (ported directly from pre-optimization code) ----

    private fun refContactsSections(index: ContactIndex) =
        index.contacts.groupBy { ContactsList.letterOf(it.name) }
            .map { (letter, list) -> nl.digitalpals.link.domain.ContactSection(letter, list) }

    private fun refSearch(
        query: String,
        favourites: List<String>,
        index: ContactIndex,
        recent: List<RecentNumber>,
        names: Boolean,
        limit: Int,
    ): List<PersonRow> {
        if (query.isBlank()) return emptyList()
        val out = ArrayList<PersonRow>()
        val shown = HashSet<String>()
        fun full() = out.size >= limit

        for (tile in People.tiles(favourites, index)) {
            if (full()) return out
            val key = ContactNumber.key(tile.number) ?: continue
            val nameHit = if (names && tile.name != null) ContactSearch.nameMatch(query, tile.name) else null
            val numberHit = ContactSearch.number(query, key)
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
                titleMatch = nameHit ?: if (tile.name == null) ContactSearch.numberMatch(query, title) else null,
                subtitleMatch = if (tile.name != null && nameHit == null) ContactSearch.numberMatch(query, tile.numberLine) else null,
            )
        }
        for (c in index.contacts) {
            if (full()) return out
            val nameHit = if (names) ContactSearch.nameMatch(query, c.name) else null
            val entries = if (nameHit != null) listOf(c.defaultNumber) else c.numbers.filter { ContactSearch.number(query, it.key) }
            for (n in entries) {
                if (full()) return out
                val key = n.key ?: continue
                if (!shown.add(key)) continue
                val line = PhoneFormat.numberLine(ContactNumber.dialable(n.number), n.label)
                out += PersonRow(
                    kind = PersonRow.Kind.CONTACT,
                    title = c.name,
                    subtitle = line,
                    number = n.callable ?: ContactNumber.dialable(n.number),
                    contactId = c.id,
                    avatar = AvatarSpec.of(c.name),
                    titleMatch = nameHit,
                    subtitleMatch = if (nameHit == null) ContactSearch.numberMatch(query, line) else null,
                    callable = n.callable != null,
                )
            }
        }
        for (r in recent) {
            if (full()) return out
            if (r.key in shown || index.find(r.number) != null) continue
            if (!ContactSearch.number(query, r.key)) continue
            shown += r.key
            val title = PhoneFormat.display(r.number)
            out += PersonRow(
                kind = PersonRow.Kind.NUMBER,
                title = title,
                subtitle = r.what,
                number = r.number,
                contactId = null,
                avatar = AvatarSpec.NUMBER,
                titleMatch = ContactSearch.numberMatch(query, title),
                callable = FavouritesRules.normalize(r.number) != null,
            )
        }
        return out
    }

    private fun refKeypadSuggestions(input: String, favourites: List<String>, index: ContactIndex, recent: List<RecentNumber>): List<PersonRow> {
        if (ContactSearch.queryDigits(input) == null) return emptyList()
        return refSearch(input, favourites, index, recent, names = false, limit = People.KEYPAD_SUGGESTIONS)
    }

    private fun refRecipientSuggestions(query: String, index: ContactIndex, limit: Int = 8): List<PersonRow> {
        if (query.isBlank()) return emptyList()
        val out = ArrayList<PersonRow>()
        for (c in index.contacts) {
            val nameHit = ContactSearch.nameMatch(query, c.name)
            for (n in c.numbers) {
                val callable = n.callable ?: continue
                if (nameHit == null && !ContactSearch.number(query, n.key)) continue
                val line = PhoneFormat.numberLine(callable, n.label)
                out += PersonRow(
                    kind = PersonRow.Kind.CONTACT,
                    title = c.name,
                    subtitle = line,
                    number = callable,
                    contactId = c.id,
                    avatar = AvatarSpec.of(c.name),
                    titleMatch = nameHit,
                    subtitleMatch = if (nameHit == null) ContactSearch.numberMatch(query, line) else null,
                )
                if (out.size >= limit) return out
            }
        }
        return out
    }

    private fun refAddFavouriteState(
        query: String,
        favourites: List<String>,
        suggested: List<SuggestedFavourite>,
        index: ContactIndex,
        canEdit: Boolean,
    ): AddFavouriteUiState {
        fun starred(n: String) = FavouritesRules.contains(favourites, n)
        val q = query.trim()
        val suggestedRows = if (q.isNotEmpty()) {
            emptyList()
        } else {
            suggested.map { s ->
                val c = index.contactFor(s.number)
                StarRow(
                    number = s.number,
                    title = c?.name ?: PhoneFormat.display(s.number),
                    subtitle = listOfNotNull(if (c != null) PhoneFormat.display(s.number) else PhoneFormat.kindLabel(s.number), s.line).joinToString(" · "),
                    avatar = c?.let { AvatarSpec.of(it.name) } ?: AvatarSpec.NUMBER,
                    starred = starred(s.number),
                )
            }
        }
        val groups = index.contacts.mapNotNull { c ->
            val byName = q.isEmpty() || ContactSearch.name(q, c.name)
            val numbers = c.numbers.filter { byName || ContactSearch.number(q, it.key) }
            if (numbers.isEmpty()) return@mapNotNull null
            val single = numbers.size == 1
            StarGroup(
                title = c.name,
                avatar = AvatarSpec.of(c.name),
                rows = numbers.map { n ->
                    val callable = n.callable
                    val shown = callable ?: ContactNumber.dialable(n.number)
                    StarRow(
                        number = shown,
                        title = PhoneFormat.display(shown),
                        subtitle = if (single) PhoneFormat.numberLine(shown, n.label) else n.label ?: PhoneFormat.kindLabel(shown),
                        avatar = null,
                        starred = callable != null && starred(callable),
                        callable = callable != null,
                    )
                },
            )
        }
        val typedNumber = q.takeIf { t -> t.none { it.isLetter() } }?.let { FavouritesRules.normalize(it) }
        val typed = typedNumber?.takeIf { n -> groups.none { g -> g.rows.any { it.number == n } } }?.let { n ->
            StarRow(n, PhoneFormat.display(n), PhoneFormat.kindLabel(n), AvatarSpec.NUMBER, starred(n))
        }
        return AddFavouriteUiState(
            query = query,
            suggested = suggestedRows,
            contacts = groups,
            typed = typed,
            canEdit = canEdit,
            full = favourites.size >= FavouritesRules.MAX,
        )
    }

    private fun refRecentsSections(
        entries: List<HistoryEntry>,
        selfDeviceId: String?,
        seenUpTo: Instant?,
        zone: ZoneId,
        today: LocalDate,
        missedOnly: Boolean,
        contacts: ContactLookup,
        query: String,
    ): List<RecentsSection> =
        entries.filter { !missedOnly || RecentsRules.countsAsMissed(it) }
            .filter {
                query.isBlank() || run {
                    val number = it.remote.shownNumber ?: return@run false
                    val name = contacts.find(number)?.name ?: if (number == NumberRules.VOICEMAIL) PhoneFormat.VOICEMAIL_NAME else null
                    (name != null && ContactSearch.name(query, name)) || ContactSearch.number(query, ContactNumber.key(number))
                }
            }
            .let { RecentsRules.fold(it, zone) }
            .map { RecentsRules.foldedRow(it, selfDeviceId, seenUpTo, zone, today, contacts) }
            .groupBy { it.dayLabel }
            .map { (label, rows) -> RecentsSection(label, rows) }

    private fun refConversations(
        messages: Collection<SmsMessage>,
        pending: List<PendingSend>,
        readUpTo: Map<String, Instant>,
        baseline: Instant?,
        zone: ZoneId,
        today: LocalDate,
        contacts: ContactLookup,
    ): List<nl.digitalpals.link.domain.ConversationRow> {
        val timeFmt = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
        fun parse(s: String): Instant? = runCatching { Instant.parse(s) }.getOrNull()
        fun rowTime(at: Instant): String {
            val t = at.atZone(zone)
            val day = t.toLocalDate()
            return when {
                day == today -> timeFmt.format(t)
                day == today.minusDays(1) -> "Yesterday"
                day.isAfter(today.minusDays(7)) && !day.isAfter(today) -> day.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
                day.year == today.year -> "${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)}"
                else -> "${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)} ${day.year}"
            }
        }
        val peers = (messages.map { it.peer } + pending.map { it.peer }).toSet()
        return peers.map { peer ->
            val own = messages.filter { it.peer == peer }
            val lastMessage = own.maxWithOrNull(compareBy({ parse(it.createdAt) ?: Instant.EPOCH }, { it.messageId }))
            val lastPending = pending.filter { it.peer == peer }.maxByOrNull { it.startedAt }
            val messageAt = lastMessage?.let { parse(it.createdAt) } ?: Instant.EPOCH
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
                    m.directionValue == Direction.OUTBOUND -> "You: ${m.body.replace('\n', ' ').trim()}" to Tone.NORMAL
                    else -> m.body.replace('\n', ' ').trim() to Tone.NORMAL
                }
            }
            nl.digitalpals.link.domain.ConversationRow(
                peer = peer,
                title = SmsRules.title(peer, contacts),
                preview = preview,
                previewTone = tone,
                time = rowTime(lastAt),
                unread = own.count { SmsRules.unread(it, readUpTo, baseline) },
                lastAt = lastAt,
            )
        }.sortedWith(compareByDescending<nl.digitalpals.link.domain.ConversationRow> { it.lastAt }.thenBy { it.peer })
    }
}
