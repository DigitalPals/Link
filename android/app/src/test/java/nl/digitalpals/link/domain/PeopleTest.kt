package nl.digitalpals.link.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import nl.digitalpals.link.api.HandledBy
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.RemoteParty
import nl.digitalpals.link.api.SmsMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contacts, favourites, search and the person page's join. Made-up names and numbers only. */
class PeopleTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val today = LocalDate.of(2026, 12, 10)
    private val now = Instant.parse("2026-12-10T21:00:00Z")
    private val self = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"

    private val annaMobile = "+31612345678"
    private val annaWork = "+31107654321"
    private val bram = "+31612884410"
    private val doctor = "+31201234567"
    private val stranger = "+31687654321"

    private val book = ContactIndex.of(
        listOf(
            ContactPhone(1, "Anna de Vries", true, "010 765 4321", "Work", lookupKey = "l1", givenName = "Anna"),
            ContactPhone(1, "Anna de Vries", true, "06 12345678", "Mobile", lookupKey = "l1", givenName = "Anna", isDefault = true),
            // The same number twice in one contact (as saved): one entry.
            ContactPhone(1, "Anna de Vries", true, "+31 6 1234 5678", "Mobile", lookupKey = "l1", givenName = "Anna"),
            ContactPhone(2, "Huisarts Jansen", false, "020-123 4567", "Work", lookupKey = "l2"),
            ContactPhone(3, "Bram Jansen", false, "06 1288 4410", "Mobile", lookupKey = "l3", givenName = "Bram"),
            ContactPhone(4, "émile Dubois", false, "06 1111 2222", "Mobile", lookupKey = "l4", givenName = "Émile"),
            ContactPhone(5, "123 Taxi", false, "020 999 8888", null, lookupKey = "l5"),
            ContactPhone(6, "Eline Brouwer", false, "06 2233 4455", "Mobile", lookupKey = "l6", givenName = "Eline"),
            ContactPhone(6, "Eline Brouwer", false, "030 234 5678", "Home", lookupKey = "l6", givenName = "Eline"),
            ContactPhone(7, "Mila de Boer", false, "+49 151 23456789", "Mobile", lookupKey = "l7", givenName = "Mila"),
        ),
    )

    private fun call(id: String, number: String?, start: Instant, outcome: String = "missed", direction: String = "inbound") =
        HistoryEntry(
            callId = id,
            direction = direction,
            outcome = outcome,
            endReason = if (outcome == "missed") "caller_cancelled" else "completed",
            device = if (outcome == "missed") "cleared" else "originator",
            handledBy = if (direction == "outbound") HandledBy(self, "Galaxy Z Fold8") else null,
            remote = RemoteParty(number, if (number != null) "allowed" else "restricted"),
            startedAt = start.toString(),
            answeredAt = if (outcome == "completed") start.plusSeconds(5).toString() else null,
            endedAt = start.plusSeconds(60).toString(),
        )

    private var n = 0
    private fun text(peer: String, at: Instant, direction: String = "inbound", status: String = if (direction == "inbound") "received" else "sent") =
        SmsMessage(
            messageId = "00000000-0000-4000-8000-%012d".format(++n),
            direction = direction,
            status = status,
            peer = peer,
            body = "Hoi",
            sentBy = if (direction == "outbound") HandledBy(self, "Galaxy Z Fold8") else null,
            createdAt = at.toString(),
            updatedAt = at.toString(),
        )

    private fun daysAgo(d: Long): Instant = now.minus(Duration.ofDays(d))

    // ---- the address book ---------------------------------------------------------------------

    @Test
    fun theIndexGroupsNumbersIntoContactsSortedAToZ() {
        val anna = book.contact(1)!!
        assertEquals(2, anna.numbers.size)
        assertEquals(annaMobile, anna.defaultNumber.callable)
        assertEquals("Anna", anna.givenName)
        assertEquals("l1", anna.lookupKey)
        assertEquals(anna, book.contactFor("0031 10 765 4321"))
        assertNull(book.contactFor(stranger))
        // A–Z ignoring case and accents; a name that doesn't start with a letter goes last.
        assertEquals(
            listOf("Anna de Vries", "Bram Jansen", "Eline Brouwer", "émile Dubois", "Huisarts Jansen", "Mila de Boer", "123 Taxi"),
            book.contacts.map { it.name },
        )
        assertEquals(listOf("A", "B", "E", "H", "M", "#"), ContactsList.sections(book.contacts).map { it.letter })
        // Mila's only number is foreign: Link can't call it, but the page still has it.
        assertNull(book.contact(7)!!.defaultNumber.callable)
        // Never logged: toString hides names and numbers.
        assertFalse(anna.toString().contains("Anna"))
        assertFalse(anna.numbers.first().toString().contains("010"))
    }

    @Test
    fun avatarsAreInitialsOnATintFromTheNameAlone() {
        assertEquals("AV", AvatarSpec.initials("Anna de Vries"))
        assertEquals("M", AvatarSpec.initials("Mam"))
        assertEquals("ZS", AvatarSpec.initials("Zoë Smit"))
        assertEquals("FO", AvatarSpec.initials("Femke (Work) O'Brien"))
        assertNull(AvatarSpec.initials("  "))
        assertEquals(AvatarSpec.NUMBER, AvatarSpec.of("—"))
        // The sum of the code points mod 5, so the iPhone can repeat it.
        assertEquals(("Anna de Vries".sumOf { it.code }) % 5, AvatarSpec.tint("Anna de Vries"))
        assertEquals(AvatarSpec.of("Anna de Vries"), AvatarSpec.of("  Anna de Vries "))
        for (name in listOf("Anna de Vries", "Bram Jansen", "Huisarts Jansen", "Zoë Smit", "Ĳsbrand")) {
            assertTrue(name, AvatarSpec.tint(name) in 0..4)
        }
    }

    // ---- favourites ---------------------------------------------------------------------------

    @Test
    fun tilesUseTheGivenNameAndTheLabelWhenAContactHasTwoFavourites() {
        val tiles = People.tiles(listOf(annaMobile, bram, stranger, doctor, annaWork, NumberRules.VOICEMAIL), book)
        assertEquals(listOf("Anna · Mobile", "Bram", "06 8765 4321", "Huisarts Jansen", "Anna · Work", "Voicemail"), tiles.map { it.label })
        assertEquals("06 1234 5678 · Mobile", tiles[0].numberLine)
        assertEquals("Anna de Vries", tiles[0].name)
        assertEquals(1L, tiles[0].contactId)
        assertNull(tiles[2].name)
        assertEquals(AvatarSpec.NUMBER, tiles[2].avatar)
        // Without contacts (not allowed, or not read yet): numbers.
        assertEquals(listOf("06 1234 5678", "06 1288 4410"), People.tiles(listOf(annaMobile, bram), ContactIndex.EMPTY).map { it.label })
    }

    @Test
    fun suggestedFavouritesAreTheMostCalledAndTextedCallableNumbersOfTheMonth() {
        val history = listOf(
            call("1", doctor, daysAgo(2)),
            call("2", doctor, daysAgo(3)),
            call("3", doctor, daysAgo(4)),
            call("4", bram, daysAgo(1), outcome = "completed", direction = "outbound"),
            call("5", annaMobile, daysAgo(1)),
            call("6", "+31612340000", daysAgo(40)),
            call("7", null, daysAgo(1)),
            call("8", "112", daysAgo(1), outcome = "completed", direction = "outbound"),
        )
        val sms = listOf(
            text(bram, daysAgo(1).plusSeconds(60)),
            text(bram, daysAgo(2), direction = "outbound"),
            text("Odido", daysAgo(1)),
        )
        val got = People.suggestedFavourites(history, sms, favourites = listOf(annaMobile), now = now)
        // Bram and the doctor both 3, Bram more recent; Anna is a favourite; old, withheld, 112 and senders don't count.
        assertEquals(listOf(bram, doctor), got.map { it.number })
        assertEquals("3 calls and texts this month", got[0].line)
        assertEquals("3 calls this month", got[1].line)
        assertEquals("1 text this month", SuggestedFavourite(bram, 0, 1, now).line)
        assertEquals(1, People.suggestedFavourites(history, sms, emptyList(), now, limit = 1).size)
    }

    // ---- search -------------------------------------------------------------------------------

    private val history = listOf(
        call("a", "+31698765432", Instant.parse("2026-12-09T08:00:00Z")),
        call("b", stranger, Instant.parse("2026-12-10T19:00:00Z")),
        call("c", bram, Instant.parse("2026-12-10T18:00:00Z")),
    )
    private val recent by lazy { People.recentNumbers(history, listOf(text("+31655554444", Instant.parse("2026-12-10T20:00:00Z"))), zone, today) }

    @Test
    fun recentNumbersAreNewestFirstOncePerNumber() {
        assertEquals(listOf("+31655554444", stranger, bram, "+31698765432"), recent.map { it.number })
        assertEquals("Text received · 21:00", recent[0].what)
        assertEquals("Missed · 20:00", recent[1].what)
        assertEquals("Missed · Yesterday", recent[3].what)
    }

    @Test
    fun searchListsFavouritesThenContactsAToZThenOtherNumbers() {
        val favourites = listOf(bram, stranger)
        val jans = People.search("jans", favourites, book, recent)
        assertEquals(listOf("Bram Jansen", "Huisarts Jansen"), jans.map { it.title })
        assertEquals(listOf(PersonRow.Kind.FAVOURITE, PersonRow.Kind.CONTACT), jans.map { it.kind })
        assertEquals(5..8, jans[0].titleMatch)

        // Digits: favourites, contacts, then numbers from Recents and Messages, each number once.
        val digits = People.search("06", favourites, book, recent)
        assertEquals(PersonRow.Kind.FAVOURITE, digits[0].kind)
        assertEquals(bram, digits[0].number)
        assertEquals(stranger, digits[1].number)
        assertEquals(listOf("Anna de Vries", "Eline Brouwer", "émile Dubois"), digits.filter { it.kind == PersonRow.Kind.CONTACT }.map { it.title })
        assertEquals(listOf("+31655554444", "+31698765432"), digits.filter { it.kind == PersonRow.Kind.NUMBER }.map { it.number })
        assertEquals(digits.size, digits.map { ContactNumber.key(it.number) }.toSet().size)

        // A name shows the contact's default number; a number shows the number it matched.
        assertEquals(annaMobile, People.search("anna", emptyList(), book, recent).single().number)
        assertEquals(annaWork, People.search("010 765", emptyList(), book, recent).single().number)
        assertEquals("010 765 4321 · Work", People.search("010 765", emptyList(), book, recent).single().subtitle)
        // A contact whose number Link can't call still shows, without a call.
        assertFalse(People.search("mila", emptyList(), book, recent).single().callable)
        assertTrue(People.search("", favourites, book, recent).isEmpty())
    }

    @Test
    fun keypadSuggestionsFromTwoDigitsAtMostThree() {
        assertTrue(People.keypadSuggestions("0", listOf(bram), book, recent).isEmpty())
        assertTrue(People.keypadSuggestions("an", listOf(bram), book, recent).isEmpty())
        val got = People.keypadSuggestions("06", listOf(bram), book, recent)
        assertEquals(3, got.size)
        assertEquals(bram, got[0].number)
        assertEquals(listOf(bram, annaMobile, "+31622334455"), got.map { it.number })
        assertEquals(0..1, got[0].subtitleMatch)
    }

    @Test
    fun recipientSuggestionsAreOneRowPerTextableNumber() {
        val br = People.recipientSuggestions("br", book)
        assertEquals(listOf("Bram Jansen", "Eline Brouwer", "Eline Brouwer"), br.map { it.title })
        assertEquals(listOf("06 1288 4410 · Mobile", "06 2233 4455 · Mobile", "030 234 5678 · Home"), br.map { it.subtitle })
        assertEquals(bram, br[0].number)
        assertEquals(0..1, br[0].titleMatch)
        assertTrue(People.recipientSuggestions("mila", book).isEmpty())
        assertEquals(listOf(annaWork), People.recipientSuggestions("0107", book).map { it.number })
        assertTrue(People.recipientSuggestions("", book).isEmpty())
    }

    // ---- the person page ----------------------------------------------------------------------

    @Test
    fun timelineJoinsCallsAndTextsByContactKeyNewestFirst() {
        val anna = book.contact(1)!!
        val history = listOf(
            call("c1", annaMobile, Instant.parse("2026-12-10T19:51:00Z"), outcome = "completed", direction = "outbound"),
            call("c2", "0031107654321", Instant.parse("2026-12-10T18:30:00Z")),
            call("c3", bram, Instant.parse("2026-12-10T18:00:00Z")),
            call("c4", null, Instant.parse("2026-12-10T17:00:00Z")),
        )
        val sms = listOf(
            text(annaMobile, Instant.parse("2026-12-10T20:58:00Z")),
            text(annaMobile, Instant.parse("2026-12-09T10:00:00Z"), direction = "outbound", status = "failed"),
            text(bram, Instant.parse("2026-12-10T20:00:00Z")),
        )
        val items = People.timeline(anna.keys, anna.numbers.associate { it.key!! to it.label }, history, sms, self, zone, today)
        assertEquals(4, items.size)
        assertEquals(listOf("“Hoi”", "Outgoing call · 55 s", "Missed call", "“Hoi”"), items.map { it.title })
        assertEquals("Text received · Today 21:58 · Mobile", items[0].subtitle)
        assertEquals("Today 20:51 · Mobile · This phone", items[1].subtitle)
        assertEquals("Today 19:30 · Work", items[2].subtitle)
        assertTrue(items[2].missed)
        assertEquals("Not sent · Yesterday 11:00 · Mobile · This phone", items[3].subtitle)

        // One number: no label on each line, and a missed call says why.
        val one = People.timeline(setOf(bram), emptyMap(), history, sms, self, zone, today)
        assertEquals(listOf("Text received · Today 21:00", "Today 19:00 · the caller hung up"), one.map { it.subtitle })
    }

    @Test
    fun aCallShowsItsSummaryButAnAssistantsMessageIsItsTitle() {
        val anna = book.contact(1)!!
        val history = listOf(
            call("c1", annaMobile, Instant.parse("2026-12-10T19:51:00Z"), outcome = "completed", direction = "outbound")
                .copy(transcript = "ready", summary = "Dinner moves to Saturday."),
            call("c2", annaMobile, Instant.parse("2026-12-10T18:30:00Z")),
        )
        val items = People.timeline(anna.keys, emptyMap(), history, emptyList(), self, zone, today)
        assertEquals(listOf("Dinner moves to Saturday.", null), items.map { it.summary })
        // The item's text never prints.
        assertFalse(items[0].toString().contains("Dinner"))
    }

    @Test
    fun dayTimeReadsLikeRecents() {
        assertEquals("Today 21:04", People.dayTime(Instant.parse("2026-12-10T20:04:00Z"), zone, today))
        assertEquals("Yesterday 18:15", People.dayTime(Instant.parse("2026-12-09T17:15:00Z"), zone, today))
    }
}
