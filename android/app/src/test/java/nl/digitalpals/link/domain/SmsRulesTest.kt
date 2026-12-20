package nl.digitalpals.link.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.HandledBy
import nl.digitalpals.link.api.SmsMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Messages rules (docs/sms.md section 5), against the server's own body vectors. */
class SmsRulesTest {
    @Serializable
    private data class BodyVector(val `in`: String, val want: String, val error: String)

    private val zone = ZoneId.of("Europe/Amsterdam")
    private val today = LocalDate.of(2026, 12, 10)
    private val self = "9b1e4c2a-5d3f-4a6b-8c7d-1e2f3a4b5c6d"
    private val other = HandledBy("1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d", "Galaxy Z Fold8")
    private val mine = HandledBy(self, "iPhone Duo")

    private var n = 0
    private fun id(): String = "00000000-0000-4000-8000-%012d".format(++n)

    private fun msg(
        at: String,
        body: String,
        direction: String = "inbound",
        status: String = if (direction == "inbound") "received" else "sent",
        peer: String = "+31612345678",
        sentBy: HandledBy? = null,
        messageId: String = id(),
    ) = SmsMessage(messageId, direction, status, peer, body, sentBy, createdAt = at, updatedAt = at)

    // ---- body limits ----

    @Test
    fun bodyRulesMatchTheServersVectors() {
        val vectors = Json.decodeFromString<List<BodyVector>>(RepoFiles.text("server/callsvc/contract/testdata/sms_body_rules.json"))
        assertTrue(vectors.size >= 10)
        for (v in vectors) {
            val c = SmsRules.checkBody(v.`in`)
            assertEquals("code for ${v.`in`}", v.error, c.problem?.code ?: "")
            assertEquals("body for ${v.`in`}", v.want, c.normalized)
        }
    }

    @Test
    fun countsCharactersAfterLineEndingsLikeTheServer() {
        assertEquals(3, SmsRules.checkBody("a\r\nb").count)
        assertEquals(70, SmsRules.checkBody("é".repeat(70)).count)
        assertTrue(SmsRules.checkBody("é".repeat(70)).ok)
        val long = SmsRules.checkBody("x".repeat(74))
        assertEquals(BodyProblem.TOO_LONG, long.problem)
        assertEquals("Too long for one SMS: 74 of 70 characters.", long.message)
        // An emoji is a surrogate pair: one character, refused for what it is.
        val emoji = SmsRules.checkBody("Hi 😀")
        assertEquals(4, emoji.count)
        assertEquals("Emoji and some symbols can't be sent by SMS.", emoji.message)
        // Unsupported wins over too long, as on the server.
        assertEquals(BodyProblem.UNSUPPORTED, SmsRules.checkBody("😀".repeat(80)).problem)
        assertEquals(BodyProblem.UNSUPPORTED, SmsRules.checkBody("lone \uD83D surrogate").problem)
        assertNull(SmsRules.checkBody("").message)
    }

    @Test
    fun followsTheServersLimitWhenItSendsOne() {
        assertEquals(BodyProblem.TOO_LONG, SmsRules.checkBody("x".repeat(61), max = 60).problem)
        assertTrue(SmsRules.checkBody("x".repeat(60), max = 60).ok)
    }

    @Test
    fun blankMeansGoBlank() {
        assertEquals(BodyProblem.EMPTY, SmsRules.checkBody(" \n  ").problem)
        // NEL is space to Go's TrimSpace, so a body of only NEL is empty, not unsupported.
        assertEquals(BodyProblem.EMPTY, SmsRules.checkBody("\u0085").problem)
    }

    // ---- recipients ----

    @Test
    fun recipientRefusalsUseTextingWords() {
        assertEquals("Emergency numbers can't be texted from Link.", SmsRules.refusalText(NumberRefusal.EMERGENCY))
        assertEquals("Premium-rate numbers can't be texted from Link.", SmsRules.refusalText(NumberRefusal.PREMIUM))
        assertEquals("Only Dutch numbers are supported.", SmsRules.refusalText(NumberRefusal.INTERNATIONAL))
        assertEquals("This number can't be texted from Link.", SmsRules.refusalText(NumberRefusal.NOT_ALLOWED))
        assertEquals("That isn't a phone number.", SmsRules.refusalText(NumberRefusal.INVALID))
    }

    @Test
    fun repliesOnlyToNumbersThePilotAllows() {
        assertNull(SmsRules.replyBlock("+31612345678"))
        assertEquals(NumberCheck.Refused(NumberRefusal.NOT_ALLOWED), SmsRules.recipient("12 33"))
        assertEquals("This number can't be texted from Link.", SmsRules.replyBlock("1233"))
        assertEquals("1233", SmsRules.callable("1233"))
        assertEquals("You can't reply to Odido.", SmsRules.replyBlock("Odido"))
        assertEquals("Only Dutch numbers are supported.", SmsRules.replyBlock("+442079460958"))
        assertEquals("This number can't be texted from Link.", SmsRules.replyBlock("1200"))
        assertEquals("+31612345678", SmsRules.callable("+31612345678"))
        assertNull(SmsRules.callable("DigiD"))
    }

    @Test
    fun titlesAndSubtitles() {
        assertEquals("06 1234 5678", SmsRules.title("+31612345678"))
        assertEquals("020 123 4567", SmsRules.title("+31201234567"))
        assertEquals("Odido", SmsRules.title("Odido"))
        assertEquals("Mobile", SmsRules.subtitle("+31612345678"))
        assertEquals("Landline", SmsRules.subtitle("+31201234567"))
        assertNull(SmsRules.subtitle("Odido"))
    }

    /** Made-up address book entries. */
    private val book = ContactIndex.of(
        listOf(
            ContactPhone(1, "Anna de Vries", starred = false, number = "06-1234 5678", label = "Mobile"),
            ContactPhone(2, "DigiD", starred = false, number = "+31201112222", label = null),
        ),
    )

    @Test
    fun contactsNameConversations() {
        assertEquals("Anna de Vries", SmsRules.title("+31612345678", book))
        assertEquals("06 1234 5678 · Mobile", SmsRules.subtitle("+31612345678", book))
        // Not in the address book: as before.
        assertEquals("020 123 4567", SmsRules.title("+31201234567", book))
        assertEquals("Landline", SmsRules.subtitle("+31201234567", book))
        // Senders with a name are shown as sent; a name never matches a contact.
        assertEquals("DigiD", SmsRules.title("DigiD", book))
        assertNull(SmsRules.subtitle("DigiD", book))

        val rows = SmsRules.conversations(
            listOf(msg("2026-12-10T08:00:00Z", "Hoi"), msg("2026-12-10T07:00:00Z", "Code 1", peer = "DigiD")),
            emptyList(), emptyMap(), Instant.EPOCH, zone, today, book,
        )
        assertEquals(listOf("Anna de Vries", "DigiD"), rows.map { it.title })
        assertEquals("+31612345678", rows.first().peer)
        // Without contacts: the number.
        assertEquals("06 1234 5678", SmsRules.conversations(listOf(msg("2026-12-10T08:00:00Z", "Hoi")), emptyList(), emptyMap(), Instant.EPOCH, zone, today).single().title)
    }

    // ---- errors ----

    @Test
    fun errorTexts() {
        assertEquals("Couldn't reach the Pixel.", SmsRules.errorText("sms_unavailable"))
        assertEquals("The Pixel can't send SMS.", SmsRules.errorText("sms_unsupported"))
        assertEquals("Too many messages in a short time. Try again in 42 s.", SmsRules.errorText("rate_limited", 42))
        assertEquals("This phone is paused on the server.", SmsRules.errorText("device_disabled"))
        assertEquals("Premium-rate numbers can't be texted from Link.", SmsRules.errorText("number_premium_blocked"))
        assertEquals("Too long for one SMS.", SmsRules.errorText("sms_body_too_long"))
        assertEquals("An earlier try with the same text is still being checked. Try again in a moment.", SmsRules.errorText("sms_reconcile_required"))
        assertEquals("An earlier try with the same text was sent after all.", SmsRules.errorText("sms_already_sent"))
        assertEquals("The server refused it (idempotency_key_reused).", SmsRules.errorText("idempotency_key_reused"))
    }

    @Test
    fun onlyTheAdaptersOwnRefusalsAreDefinitelyNotSent() {
        assertFalse(SmsRules.ambiguous(503, "sms_unavailable"))
        assertFalse(SmsRules.ambiguous(503, "sms_unsupported"))
        assertFalse(SmsRules.ambiguous(429, "rate_limited"))
        assertFalse(SmsRules.ambiguous(409, "sms_reconcile_required"))
        assertTrue(SmsRules.ambiguous(500, "internal"))
        assertTrue(SmsRules.ambiguous(502, "http_502"))
        assertTrue(SmsRules.ambiguous(503, "http_503"))
    }

    // ---- unread ----

    @Test
    fun unreadIsNewerThanTheConversationsMarkerAndTheBaseline() {
        val old = msg("2026-12-01T10:00:00Z", "old")
        val read = msg("2026-12-10T09:00:00Z", "read")
        val fresh = msg("2026-12-10T10:00:00Z", "fresh")
        val sent = msg("2026-12-10T11:00:00Z", "mine", direction = "outbound", sentBy = mine)
        val baseline = Instant.parse("2026-12-05T00:00:00Z")
        val marks = mapOf("+31612345678" to Instant.parse("2026-12-10T09:00:00Z"))
        val all = listOf(old, read, fresh, sent)
        assertEquals(1, SmsRules.unreadCount(all, marks, baseline))
        assertEquals(2, SmsRules.unreadCount(all, emptyMap(), baseline))
        assertEquals(0, SmsRules.unreadCount(all, emptyMap(), null))
        assertEquals(Instant.parse("2026-12-10T11:00:00Z"), SmsRules.baselineOf(all))
        assertEquals(Instant.EPOCH, SmsRules.baselineOf(emptyList()))
    }

    // ---- matching an answer-less send ----

    private fun pending(key: String, body: String, at: String, state: PendingSend.State = PendingSend.State.UNSURE, seenBefore: Long = 0) =
        PendingSend(key, "+31612345678", body, Instant.parse(at), state, seenBefore = seenBefore)

    @Test
    fun aLostAnswerAdoptsTheMessageTheServerRecorded() {
        val m = msg("2026-12-10T21:05:00Z", "On my way!", direction = "outbound", status = "uncertain", sentBy = mine)
        val p = pending("k1", "On my way!", "2026-12-10T21:05:03Z")
        val got = SmsRules.matchPending(listOf(p), listOf(m), self, emptySet(), mapOf(m.messageId to 1L))
        assertEquals(m, got["k1"])
    }

    @Test
    fun matchingNeedsSameTextRecipientSenderAndAFreshUnclaimedMessage() {
        val p = pending("k1", "On my way!", "2026-12-10T21:05:00Z", seenBefore = 5)
        fun check(m: SmsMessage, seen: Long = 6, claimed: Set<String> = emptySet()) =
            SmsRules.matchPending(listOf(p), listOf(m), self, claimed, mapOf(m.messageId to seen))["k1"]

        val good = msg("2026-12-10T21:05:00Z", "On my way!", direction = "outbound", sentBy = mine)
        assertEquals(good, check(good))
        assertNull("other text", check(msg("2026-12-10T21:05:00Z", "On my way", direction = "outbound", sentBy = mine)))
        assertNull("other phone", check(msg("2026-12-10T21:05:00Z", "On my way!", direction = "outbound", sentBy = other)))
        assertNull("other number", check(msg("2026-12-10T21:05:00Z", "On my way!", direction = "outbound", sentBy = mine, peer = "+31201234567")))
        assertNull("received", check(msg("2026-12-10T21:05:00Z", "On my way!")))
        assertNull("claimed", check(good, claimed = setOf(good.messageId)))
        assertNull("already on the phone at the tap", check(good, seen = 5))
        assertNull("too old", check(msg("2026-12-10T21:02:59Z", "On my way!", direction = "outbound", sentBy = mine)))
        assertEquals("two minutes of clock skew", 1, listOfNotNull(check(msg("2026-12-10T21:03:00Z", "On my way!", direction = "outbound", sentBy = mine))).size)
    }

    @Test
    fun refusedSendsNeverMatchAndTwinsPairInOrder() {
        val m1 = msg("2026-12-10T21:05:00Z", "ok", direction = "outbound", sentBy = mine)
        val m2 = msg("2026-12-10T21:05:10Z", "ok", direction = "outbound", sentBy = mine)
        val p1 = pending("k1", "ok", "2026-12-10T21:05:00Z", PendingSend.State.SENDING)
        val p2 = pending("k2", "ok", "2026-12-10T21:05:09Z")
        val p3 = pending("k3", "ok", "2026-12-10T21:05:09Z", PendingSend.State.NOT_SENT)
        val got = SmsRules.matchPending(listOf(p3, p2, p1), listOf(m2, m1), self, emptySet(), mapOf(m1.messageId to 1L, m2.messageId to 1L))
        assertEquals(m1, got["k1"])
        assertEquals(m2, got["k2"])
        assertNull(got["k3"])
        assertTrue(SmsRules.matchPending(listOf(p1), listOf(m1), null, emptySet(), mapOf(m1.messageId to 1L)).isEmpty())
    }

    // ---- the list ----

    @Test
    fun conversationsGroupByPeerNewestFirst() {
        val a1 = msg("2026-12-10T08:00:00Z", "Are you free at 17:00?")
        val a2 = msg("2026-12-10T08:05:00Z", "Yes,\nsee you", direction = "outbound", sentBy = mine)
        val b1 = msg("2026-12-09T12:00:00Z", "Your code is 123456", peer = "DigiD")
        val c1 = msg("2026-12-04T12:00:00Z", "Bill ready", peer = "Odido")
        val d1 = msg("2025-11-20T12:00:00Z", "Old", peer = "+31201234567")
        val rows = SmsRules.conversations(listOf(d1, c1, b1, a2, a1), emptyList(), emptyMap(), Instant.EPOCH, zone, today)
        assertEquals(listOf("+31612345678", "DigiD", "Odido", "+31201234567"), rows.map { it.peer })
        assertEquals("06 1234 5678", rows[0].title)
        assertEquals("You: Yes, see you", rows[0].preview)
        assertEquals("09:05", rows[0].time)
        assertEquals(1, rows[0].unread)
        assertEquals("Your code is 123456", rows[1].preview)
        assertEquals("Yesterday", rows[1].time)
        assertEquals("Fri", rows[2].time)
        assertEquals("3 Dec", SmsRules.rowTime(Instant.parse("2026-12-03T12:00:00Z"), zone, today))
        assertEquals("20 Nov 2025", rows[3].time)
        assertEquals("8 Dec", SmsRules.rowTime(Instant.parse("2026-12-01T12:00:00Z").plusSeconds(7L * 86400), zone, today.plusDays(7)))
    }

    @Test
    fun troubleReplacesThePreview() {
        val sent = msg("2026-12-10T08:00:00Z", "Hi", direction = "outbound", sentBy = mine)
        val unsure = msg("2026-12-10T09:00:00Z", "Hi", direction = "outbound", status = "uncertain", sentBy = mine, peer = "+31201234567")
        val failed = msg("2026-12-10T09:00:00Z", "Hi", direction = "outbound", status = "failed", sentBy = mine, peer = "+31687654321")
        val p = PendingSend("k", "+31612345678", "Later", Instant.parse("2026-12-10T10:00:00Z"), PendingSend.State.NOT_SENT, "Couldn't reach the Pixel.")
        val rows = SmsRules.conversations(listOf(sent, unsure, failed), listOf(p), emptyMap(), Instant.EPOCH, zone, today).associateBy { it.peer }
        assertEquals("Not sent" to Tone.ERROR, rows.getValue("+31612345678").let { it.preview to it.previewTone })
        assertEquals("Not sure it was sent" to Tone.WARN, rows.getValue("+31201234567").let { it.preview to it.previewTone })
        assertEquals("Not sent" to Tone.ERROR, rows.getValue("+31687654321").let { it.preview to it.previewTone })
        val sending = SmsRules.conversations(emptyList(), listOf(p.copy(state = PendingSend.State.SENDING)), emptyMap(), null, zone, today)
        assertEquals("Sending…", sending.single().preview)
    }

    // ---- one conversation ----

    @Test
    fun threadHasDayHeadersStatusLinesAndActions() {
        val inbound = msg("2026-12-09T20:00:00Z", "Are you free?")
        val mineSent = msg("2026-12-10T08:00:00Z", "Yes", direction = "outbound", sentBy = mine)
        val theirs = msg("2026-12-10T08:01:00Z", "From the Fold", direction = "outbound", sentBy = other)
        val unsure = msg("2026-12-10T08:02:00Z", "Unsure", direction = "outbound", status = "uncertain", sentBy = mine)
        val failed = msg("2026-12-10T08:03:00Z", "Failed", direction = "outbound", status = "failed", sentBy = mine)
        val elsewhere = msg("2026-12-10T08:04:00Z", "Other chat", peer = "Odido")
        val p1 = PendingSend("k1", "+31612345678", "No answer", Instant.parse("2026-12-10T08:05:00Z"), PendingSend.State.UNSURE)
        val p2 = PendingSend("k2", "+31612345678", "Refused", Instant.parse("2026-12-10T08:06:00Z"), PendingSend.State.NOT_SENT, "Couldn't reach the Pixel.")
        val p3 = PendingSend("k3", "+31612345678", "Going", Instant.parse("2026-12-10T08:07:00Z"), PendingSend.State.SENDING)
        val items = SmsRules.thread(
            "+31612345678",
            listOf(failed, unsure, theirs, mineSent, inbound, elsewhere),
            listOf(p3, p2, p1),
            self,
            busy = emptyMap(),
            notes = mapOf(unsure.messageId to "Still not confirmed. Link checks again shortly."),
            zone = zone,
            today = today,
        )
        val shown = items.map {
            when (it) {
                is ThreadItem.Day -> "# ${it.label}"
                is ThreadItem.Bubble -> "${if (it.outgoing) ">" else "<"} ${it.body} | ${it.status} | ${it.tone} | ${it.actions.joinToString { a -> a.name }}"
            }
        }
        assertEquals(
            listOf(
                "# Yesterday",
                "< Are you free? | 21:00 | NORMAL | ",
                "# Today",
                "> Yes | 09:00 · This phone | NORMAL | ",
                "> From the Fold | 09:01 · Galaxy Z Fold8 | NORMAL | ",
                "> Unsure | Not sure it was sent | WARN | CHECK_SERVER",
                "> Failed | Not sent | ERROR | RETRY_SERVER",
                "> No answer | Not sure it was sent | WARN | CHECK_PENDING",
                "> Refused | Not sent · Couldn't reach the Pixel. | ERROR | TRY_AGAIN_PENDING, DELETE_PENDING",
                "> Going | Sending… | NORMAL | ",
            ),
            shown,
        )
        val unsureBubble = items.filterIsInstance<ThreadItem.Bubble>().first { it.messageId == unsure.messageId }
        assertEquals("Still not confirmed. Link checks again shortly.", unsureBubble.note)
        assertEquals("Check now", BubbleAction.CHECK_SERVER.label)
        assertEquals("Try again", BubbleAction.RETRY_SERVER.label)
    }

    @Test
    fun aRunningActionHidesTheButtons() {
        val unsure = msg("2026-12-10T08:02:00Z", "Unsure", direction = "outbound", status = "uncertain", sentBy = mine)
        val failed = msg("2026-12-10T08:03:00Z", "Failed", direction = "outbound", status = "failed", sentBy = mine)
        val p = PendingSend("k1", "+31612345678", "No answer", Instant.parse("2026-12-10T08:05:00Z"), PendingSend.State.UNSURE)
        val items = SmsRules.thread(
            "+31612345678", listOf(unsure, failed), listOf(p), self,
            busy = mapOf(unsure.messageId to Busy.CHECKING, failed.messageId to Busy.SENDING, "k1" to Busy.CHECKING),
            notes = mapOf(unsure.messageId to "old note"),
            zone = zone, today = today,
        ).filterIsInstance<ThreadItem.Bubble>()
        assertEquals(listOf("Checking…", "Sending…", "Checking…"), items.map { it.status })
        assertTrue(items.all { it.actions.isEmpty() && it.note == null })
    }

    @Test
    fun dayLabels() {
        assertEquals("Today", SmsRules.dayLabel(today, today))
        assertEquals("Yesterday", SmsRules.dayLabel(today.minusDays(1), today))
        assertEquals("Tue 8 Dec", SmsRules.dayLabel(LocalDate.of(2026, 12, 8), today))
        assertEquals("Mon 8 Dec 2025", SmsRules.dayLabel(LocalDate.of(2025, 12, 8), today))
    }
}
