package nl.digitalpals.link.domain

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.AssistantMessage
import nl.digitalpals.link.api.AssistantOutcome
import nl.digitalpals.link.api.HistoryAssistant
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.RemoteParty
import nl.digitalpals.link.domain.AppointmentRules.Doubt
import nl.digitalpals.link.domain.AppointmentRules.Found
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Link AI's follow-ups against the examples both phones share
 * (server/callsvc/contract/testdata/ai_follow_up.json), then the cases around them. The clock is
 * fixed before 2030, so the examples' appointments are still to come. Numbers are made up.
 */
class FollowUpRulesTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val now = ZonedDateTime.of(2026, 12, 16, 15, 0, 0, 0, zone)

    private val shared: JsonObject by lazy { LinkJson.parseToJsonElement(RepoFiles.text("server/callsvc/contract/testdata/ai_follow_up.json")).jsonObject }

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull

    // ---- the shared examples ----------------------------------------------------------------------

    @Test
    fun callbacksMatchTheSharedExamples() {
        val cases = shared.getValue("callbacks").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 6)
        for (c in cases) {
            val got = CallbackRules.choose(message = c.text("message"), caller = c.text("caller"))
            val why = "caller=${c.text("caller") != null} message=${c.text("message") != null}"
            assertEquals(why, c.text("number"), got?.number)
            assertEquals(why, c.text("source"), got?.source?.wire)
        }
    }

    @Test
    fun ratesMatchTheSharedExamples() {
        val cases = shared.getValue("rates").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 9)
        for (c in cases) {
            val input = c.text("input")!!
            val cents = c.getValue("cents").jsonPrimitive.longOrNull
            // The examples are rates: US dollars a minute, whole cents on the wire.
            assertEquals("rate “$input”", cents, AiRules.parseUsd(input, AiRules.MAX_RATE_CENTS))
            assertEquals("rate “$input”", cents == null, AiRules.amountProblem(input, AiRules.MAX_RATE_CENTS) != null)
            // The budget reads the same way, up to its own limit.
            if (cents != null) assertEquals("budget “$input”", cents, AiRules.parseUsd(input, AiRules.MAX_BUDGET_CENTS))
        }
    }

    @Test
    fun appointmentsMatchTheSharedExamples() {
        val cases = shared.getValue("appointments").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 6)
        for ((i, c) in cases.withIndex()) {
            val found = AppointmentRules.find(c.text("summary"), now)
            val local = c.text("local")?.let(LocalDateTime::parse)
            if (local == null) {
                assertFalse("appointment $i: nothing to fill in", found is Found.Sure)
            } else {
                assertEquals("appointment $i", Found.Sure(local), found)
            }
        }
    }

    @Test
    fun theSharedDoubtsSayWhatToCheck() {
        val s = shared.getValue("appointments").jsonArray.map { it.jsonObject.text("summary") }
        assertEquals(Found.Unsure(Doubt.TENTATIVE), AppointmentRules.find(s[2], now))
        assertEquals(Found.Unsure(Doubt.CANCELLED), AppointmentRules.find(s[3], now))
        assertEquals(Found.Unsure(Doubt.CANCELLED), AppointmentRules.find(s[4], now))
        assertEquals(Found.None, AppointmentRules.find(s[5], now))
    }

    // ---- call back ----------------------------------------------------------------------------------

    private fun entry(number: String?, presentation: String = "allowed", outcome: String? = null, callback: String? = null) = HistoryEntry(
        callId = "c-1",
        direction = "inbound",
        outcome = if (outcome == null) "missed" else "assistant",
        remote = RemoteParty(number = number, presentation = presentation),
        startedAt = "2026-12-10T20:00:00Z",
        endedAt = "2026-12-10T20:01:00Z",
        assistant = outcome?.let {
            HistoryAssistant(
                answeredAt = "2026-12-10T20:00:15Z",
                outcome = it,
                message = if (it == AssistantOutcome.MESSAGE) AssistantMessage(callerName = "Jan", callbackNumber = callback) else null,
            )
        },
    )

    @Test
    fun callBackPrefersTheMessageThenTheShownCaller() {
        // The assistant's message, as the caller gave it, in Link's own form.
        assertEquals(
            CallbackRules.Callback("+31612345678", CallbackRules.Source.MESSAGE),
            CallbackRules.forEntry(entry("+31201234567", outcome = AssistantOutcome.MESSAGE, callback = "06 1234 5678")),
        )
        // A number Link won't call (emergency, premium, abroad) falls back to the caller.
        for (refused in listOf("112", "0900 123 4567", "+4930123456")) {
            assertEquals(
                refused,
                CallbackRules.Callback("+31201234567", CallbackRules.Source.CALLER),
                CallbackRules.forEntry(entry("+31201234567", outcome = AssistantOutcome.MESSAGE, callback = refused)),
            )
        }
        // A blank number is no number.
        assertEquals(CallbackRules.Source.CALLER, CallbackRules.choose(" ", "+31201234567")?.source)
        // A withheld or unknown caller is never a suggestion, even when Link knows the digits.
        assertNull(CallbackRules.forEntry(entry("+31201234567", presentation = "restricted")))
        assertNull(CallbackRules.forEntry(entry(null, presentation = "unavailable")))
        assertEquals(
            CallbackRules.Source.MESSAGE,
            CallbackRules.forEntry(entry("+31201234567", presentation = "restricted", outcome = AssistantOutcome.MESSAGE, callback = "0612345678"))?.source,
        )
        // Only a message offers its number: a put-through, failed or silent call has the caller's.
        assertEquals(CallbackRules.Source.CALLER, CallbackRules.forEntry(entry("+31201234567", outcome = AssistantOutcome.PUT_THROUGH))?.source)
        assertEquals(CallbackRules.Source.CALLER, CallbackRules.forEntry(entry("+31201234567", outcome = AssistantOutcome.FAILED))?.source)
        assertNull(CallbackRules.forEntry(entry(null, presentation = "restricted", outcome = AssistantOutcome.NO_MESSAGE)))
    }

    @Test
    fun callBackNeverReadsNumbersFromText() {
        // Free text, a number inside words, or a reason are never a dial target.
        assertNull(CallbackRules.choose("bel me op 0612345678", null))
        assertNull(CallbackRules.choose("Jan de Vries", null))
        val reasonOnly = entry(null, presentation = "restricted", outcome = AssistantOutcome.MESSAGE, callback = null).let {
            it.copy(assistant = it.assistant!!.copy(message = AssistantMessage(reason = "Bel terug op 0612345678")))
        }
        assertNull(CallbackRules.forEntry(reasonOnly))
    }

    @Test
    fun callBackSaysTheNumberAndWhereItCameFrom() {
        // The contact's name only when the number is theirs; otherwise the number itself.
        assertEquals("Call Anna de Vries?", CallbackRules.title("Anna de Vries", "06 1234 5678"))
        assertEquals("Call 06 1234 5678?", CallbackRules.title(null, "06 1234 5678"))
        assertEquals(
            "06 1234 5678 is the number the caller left with the assistant. Link calls it from your mobile number.",
            CallbackRules.body("06 1234 5678", CallbackRules.Source.MESSAGE),
        )
        assertEquals(
            "020 123 4567 is the number this call came from. Link calls it from your mobile number.",
            CallbackRules.body("020 123 4567", CallbackRules.Source.CALLER),
        )
        assertEquals("Emergency numbers can't be called from Link.", CallbackRules.refusal("112"))
        assertNull(CallbackRules.refusal("0612345678"))
        assertNull(CallbackRules.refusal(null))
        // Its log line never carries the number.
        assertFalse("612" in CallbackRules.Callback("+31612345678", CallbackRules.Source.CALLER).toString())
    }

    @Test
    fun aMessageCallBackThatUsesTheCallerSaysSo() {
        // The message's 112 is refused: Call back uses the caller's number, and its button says so.
        val refused = CallbackRules.forEntry(entry("+31201234567", outcome = AssistantOutcome.MESSAGE, callback = "112"))
        assertTrue(CallbackRules.fallsBack("112", refused))
        assertEquals("Call 020 123 4567 instead", CallbackRules.fallbackAction("020 123 4567"))
        assertEquals("The number this call came from, not the one in the message.", CallbackRules.FALLBACK_NOTE)
        // The message's own number, or a message without one, is a plain Call back.
        val own = CallbackRules.forEntry(entry("+31201234567", outcome = AssistantOutcome.MESSAGE, callback = "0612345678"))
        assertFalse(CallbackRules.fallsBack("0612345678", own))
        assertFalse(CallbackRules.fallsBack(null, CallbackRules.forEntry(entry("+31201234567", outcome = AssistantOutcome.MESSAGE))))
        assertFalse(CallbackRules.fallsBack(" ", CallbackRules.Callback("+31201234567", CallbackRules.Source.CALLER)))
        // Nothing to call: no button at all.
        assertFalse(CallbackRules.fallsBack("112", null))
    }

    // ---- appointments -------------------------------------------------------------------------------

    private fun at(y: Int, m: Int, d: Int, h: Int, min: Int) = LocalDateTime.of(y, m, d, h, min)

    private fun find(summary: String?) = AppointmentRules.find(summary, now)

    @Test
    fun appointmentsWrittenOutInFullAreFilledIn() {
        val sure = Found.Sure(at(2030, 3, 18, 14, 30))
        listOf(
            "Afspraak op 18 maart 2030 om 14:30.",
            "Afspraak op maandag 18 maart 2030 om 14.30 uur.",
            "De afspraak is op 18e maart 2030, 14:30u.",
            "Afspraak op 18 mrt. 2030 om 14:30.",
            "Appointment on Monday, March 18, 2030 at 2:30 pm.",
            "Appointment on the 18th of March 2030 at 14:30.",
            "Appointment on 18 Mar 2030 at 2.30 p.m.",
            "Afspraak 2030-03-18 om 14:30.",
            "Afspraak op 18-03-2030 om 14:30.",
            "Appointment on 03/18/2030 at 14:30.",
            // The same date twice is one date.
            "Afspraak op 18 maart 2030 om 14:30; 18 maart past haar goed.",
            // Zo snel mogelijk is about calling back, not about the appointment.
            "Bel zo snel mogelijk terug: afspraak op 18 maart 2030 om 14:30.",
        ).forEach { assertEquals(it, sure, find(it)) }
        assertEquals(Found.Sure(at(2030, 3, 18, 14, 0)), find("Afspraak op 18 maart 2030 om 14 uur."))
        assertEquals(Found.Sure(at(2030, 1, 2, 9, 0)), find("Keuring op 2 januari 2030 om 09:00."))
        assertEquals(Found.Sure(at(2030, 5, 1, 9, 30)), find("Afspraak op 1 mei 2030 om 9:30."))
        // A start and its end give the length, when the dialog has it.
        assertEquals(Found.Sure(at(2030, 3, 18, 14, 30), 30), find("Afspraak op 18 maart 2030 van 14:30 tot 15:00."))
        assertEquals(Found.Sure(at(2030, 3, 18, 14, 0), 60), find("Meeting on 18 March 2030, 14:00–15:00."))
        // Amounts aren't times.
        assertEquals(Found.Sure(at(2030, 3, 18, 14, 30)), find("Afspraak op 18 maart 2030 om 14:30, kosten 12.50 euro."))
    }

    @Test
    fun doubtfulAppointmentsAreFlaggedNotGuessed() {
        assertEquals(Found.Unsure(Doubt.TENTATIVE), find("Misschien op 18 maart 2030 om 14:30."))
        assertEquals(Found.Unsure(Doubt.TENTATIVE), find("Rond 14:30 op 18 maart 2030."))
        assertEquals(Found.Unsure(Doubt.TENTATIVE), find("Maybe on 18 March 2030 at 14:30, to be confirmed."))
        assertEquals(Found.Unsure(Doubt.TENTATIVE), find("Afspraak op 18 maart 2030 om 14:30, wordt nog bevestigd."))
        assertEquals(Found.Unsure(Doubt.CANCELLED), find("De afspraak op 18 maart 2030 om 14:30 is afgezegd."))
        assertEquals(Found.Unsure(Doubt.CANCELLED), find("Jan zegt de afspraak op 18 maart 2030 af."))
        assertEquals(Found.Unsure(Doubt.CANCELLED), find("The 18 March 2030 appointment at 14:30 was canceled."))
        // Two dates, two times, or a weekday that isn't the date's.
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Verzet van 17 maart 2030 naar 18 maart 2030 om 14:30."))
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Afspraak op 18 maart 2030 om 14:30 of 16:00."))
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Afspraak op dinsdag 18 maart 2030 om 14:30."))
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Afspraak op 18 maart 2030 om 14:30, of anders 19 maart."))
        // Days and times that don't exist.
        assertEquals(Found.Unsure(Doubt.INVALID), find("Afspraak op 31 februari 2030 om 14:30."))
        assertEquals(Found.Unsure(Doubt.INVALID), find("Afspraak op 18 maart 2030 om 25:00."))
        assertEquals(Found.Unsure(Doubt.INVALID), find("Appointment on 18 March 2030 at 13 pm."))
        // Past, by day and by time.
        assertEquals(Found.Unsure(Doubt.PAST), find("Afspraak op 18 maart 2025 om 14:30."))
        assertEquals(Found.Unsure(Doubt.PAST), find("Afspraak op 16 december 2026 om 14:30."))
        assertEquals(Found.Unsure(Doubt.PAST), find("Afspraak op 3 juni 2026."))
        // Not a full date: no year, a weekday, tomorrow, a time alone.
        assertEquals(Found.Unsure(Doubt.INCOMPLETE), find("Afspraak op 18 maart om 14:30."))
        assertEquals(Found.Unsure(Doubt.INCOMPLETE), find("Appointment on March 18 at 14:30."))
        assertEquals(Found.Unsure(Doubt.INCOMPLETE), find("Afspraak verzet naar dinsdag 10:00."))
        assertEquals(Found.Unsure(Doubt.INCOMPLETE), find("Call back tomorrow."))
        assertEquals(Found.Unsure(Doubt.INCOMPLETE), find("Bel terug voor 17:00."))
        // Day-month or month-day: both readings exist.
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_DATE), find("Afspraak op 03-04-2030 om 14:30."))
        // A date without a time keeps it; the time is to check.
        assertEquals(Found.Unsure(Doubt.NO_TIME, LocalDate.of(2030, 3, 18)), find("Afspraak op 18 maart 2030."))
        // “at 2:30”: morning or afternoon.
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, LocalDate.of(2030, 3, 18)), find("Appointment on 18 March 2030 at 2:30."))
        // An end the dialog can't show keeps the start; the length is to check.
        assertEquals(
            Found.Unsure(Doubt.LENGTH, LocalDate.of(2030, 3, 18), LocalTime.of(14, 0)),
            find("Afspraak op 18 maart 2030 van 14:00 tot 16:00."),
        )
        // Nothing that looks like a date or time.
        assertEquals(Found.None, find(null))
        assertEquals(Found.None, find("   "))
        assertEquals(Found.None, find("Wil de offerte voor de verbouwing bespreken."))
        assertEquals(Found.None, find("Goedemorgen, bel terug over de factuur van 12.50 euro."))
    }

    @Test
    fun aPartOfTheDayGivesTheHourAndASingleDigitHourWithoutOneIsNotGuessed() {
        val day = LocalDate.of(2030, 3, 18)
        // As the iPhone reads them (FollowUpDates.swift); shared in ai_follow_up.json.
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 om 3 uur."))
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 om 2:30 uur."))
        assertEquals(Found.Sure(at(2030, 3, 18, 15, 0)), find("Afspraak op 18 maart 2030 om 3 uur ’s middags."))
        assertEquals(Found.Sure(at(2030, 3, 18, 19, 0)), find("Afspraak op 18 maart 2030 om 7 uur 's avonds."))
        // 1 to 7 without a leading zero: morning or evening, with uur or without.
        for (h in 1..7) {
            listOf("om $h uur", "om $h:00", "om $h:15 uur", "om $h.30 uur", "at $h:45").forEach {
                assertEquals(it, Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 $it."))
            }
        }
        // A leading zero is the 24-hour clock. A bare “8 uur” could also be 20:00.
        assertEquals(Found.Sure(at(2030, 3, 18, 3, 0)), find("Afspraak op 18 maart 2030 om 03:00."))
        assertEquals(Found.Sure(at(2030, 3, 18, 3, 0)), find("Afspraak op 18 maart 2030 om 03 uur."))
        assertEquals(Found.Sure(at(2030, 3, 18, 7, 30)), find("Afspraak op 18 maart 2030 om 07:30 uur."))
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 om 8 uur."))
        assertEquals(Found.Sure(at(2030, 3, 18, 9, 30)), find("Afspraak op 18 maart 2030 om 9:30."))
        // The morning, the afternoon and the evening, in Dutch and English.
        assertEquals(Found.Sure(at(2030, 3, 18, 7, 0)), find("Afspraak op 18 maart 2030 om 7 uur 's ochtends."))
        assertEquals(Found.Sure(at(2030, 3, 18, 9, 0)), find("Afspraak op 18 maart 2030 om 9 uur s morgens."))
        assertEquals(Found.Sure(at(2030, 3, 18, 12, 0)), find("Afspraak op 18 maart 2030 om 12 uur 's middags."))
        assertEquals(Found.Sure(at(2030, 3, 18, 14, 30)), find("Afspraak op 18 maart 2030 om 2:30 uur ’s middags."))
        assertEquals(Found.Sure(at(2030, 3, 18, 14, 30)), find("Appointment on 18 March 2030 at 2:30 in the afternoon."))
        assertEquals(Found.Sure(at(2030, 3, 18, 6, 15)), find("Appointment on 18 March 2030 at 6:15 in the morning."))
        assertEquals(Found.Sure(at(2030, 3, 18, 20, 0)), find("Appointment on 18 March 2030 at 8:00 in the evening."))
        // A range with its parts of the day; an end that could be either makes the range so.
        assertEquals(Found.Sure(at(2030, 3, 18, 14, 0), 60), find("Afspraak op 18 maart 2030 van 2 uur 's middags tot 3 uur 's middags."))
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 van 06:30 tot 7:00."))
        // A part of the day goes with 1 to 12 only.
        assertEquals(Found.Unsure(Doubt.INVALID), find("Afspraak op 18 maart 2030 om 14 uur 's middags."))
        assertEquals(Found.Unsure(Doubt.INVALID), find("Afspraak op 18 maart 2030 om 13:30 in the afternoon."))
        // Other words after a time are no part of the day, so 3 stays morning or evening.
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 om 3 uur in het ziekenhuis."))
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 om 3 uur 's nachts."))
        assertEquals(Found.Sure(at(2030, 3, 18, 14, 30)), find("Afspraak op 18 maart 2030 om 14:30 in Amsterdam."))
    }

    @Test
    fun anHourAtNightIsNeverReadAsTheMorningNoonOrAMidnight() {
        val day = LocalDate.of(2030, 3, 18)
        // 11:00 or 23:00? Noon, or the midnight before or after the 18th? Checked, never picked.
        // The first three are shared in ai_follow_up.json.
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 om 11 uur 's nachts."))
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 om 12 uur ’s nachts."))
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Appointment on 18 March 2030 at 11:00 at night."))
        listOf(
            "om 8 uur 's nachts", "om 10:30 s nachts", "om 11 uur nachts", "om 11 uur in de nacht", "om 12:00 's nachts",
            "at 12:15 at night", "at 11:00 in the night", "om 3 uur 's nachts",
        ).forEach { assertEquals(it, Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 $it.")) }
        // A range that ends at night is unsure too.
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 van 10 uur tot 11 uur 's nachts."))
        // A leading zero, 0 and 13 and later stay the 24-hour clock.
        assertEquals(Found.Sure(at(2030, 3, 18, 3, 0)), find("Afspraak op 18 maart 2030 om 03:00 's nachts."))
        assertEquals(Found.Sure(at(2030, 3, 18, 0, 30)), find("Afspraak op 18 maart 2030 om 00:30 's nachts."))
        assertEquals(Found.Sure(at(2030, 3, 18, 23, 0)), find("Afspraak op 18 maart 2030 om 23 uur 's nachts."))
        assertEquals(Found.Sure(at(2030, 3, 18, 23, 0)), find("Appointment on 18 March 2030 at 23:00 at night."))
        // am/pm and the other parts of the day still give the hour.
        assertEquals(Found.Sure(at(2030, 3, 18, 23, 0)), find("Appointment on 18 March 2030 at 11 pm."))
        assertEquals(Found.Sure(at(2030, 3, 18, 23, 0)), find("Afspraak op 18 maart 2030 om 11 uur 's avonds."))
        assertEquals(Found.Sure(at(2030, 3, 18, 11, 0)), find("Afspraak op 18 maart 2030 om 11 uur 's ochtends."))
        assertEquals(Found.Sure(at(2030, 3, 18, 12, 0)), find("Afspraak op 18 maart 2030 om 12 uur 's middags."))
        assertEquals(Found.Sure(at(2030, 3, 18, 11, 0)), find("Appointment on 18 March 2030 at 11:00 in the morning."))
        // Night in another word, or elsewhere in the summary, isn't the time's.
        assertEquals(Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find("Afspraak op 18 maart 2030 om 11 uur."))
        assertEquals(Found.Sure(at(2030, 3, 18, 11, 0)), find("Afspraak op 18 maart 2030 om 11:00 in de nachtclub."))
        assertEquals(Found.Sure(at(2030, 3, 18, 11, 0)), find("Afspraak op 18 maart 2030 om 11:00 na haar nachtdienst."))
        assertEquals(Found.Sure(at(2030, 3, 18, 11, 0)), find("Afspraak op 18 maart 2030 om 11:00. Sanne werkt 's nachts."))
        assertEquals(Found.Sure(at(2030, 3, 18, 11, 0)), find("Appointment on 18 March 2030 at 11:00, after a night shift."))
    }

    @Test
    fun theNightOrEveningBeforeAnHourIsNeverDropped() {
        val day = LocalDate.of(2030, 3, 18)
        // Said before the hour, the night is still 11:00 or 23:00, and 12 in the evening (before
        // or after the hour) is noon or midnight: checked, never picked. The first three, with
        // the two read as 20:00, are shared in ai_follow_up.json.
        listOf(
            "Afspraak op 18 maart 2030 ’s nachts om 11 uur.",
            "Afspraak op 18 maart 2030 om 12 uur 's avonds.",
            "Appointment on 18 March 2030 at 12:30 in the evening.",
            "Afspraak op 18 maart 2030 's avonds om 12 uur.",
            "Appointment on 18 March 2030 in the evening at 12:30.",
            "Afspraak op 18 maart 2030 's nachts om 12 uur.",
            "Afspraak op 18 maart 2030 in de nacht om 10:30.",
            "Appointment on 18 March 2030 at night at 11:00.",
        ).forEach { assertEquals(it, Found.Unsure(Doubt.AMBIGUOUS_TIME, day), find(it)) }
        listOf(
            // The evening, afternoon or morning just before the hour gives it, as after it does.
            "Afspraak op 18 maart 2030 's avonds om 8 uur." to at(2030, 3, 18, 20, 0),
            "Appointment on 18 March 2030 in the evening at 8:00." to at(2030, 3, 18, 20, 0),
            "Afspraak op 18 maart 2030 ’s middags om 3 uur." to at(2030, 3, 18, 15, 0),
            "Afspraak op 18 maart 2030 's ochtends om 7 uur." to at(2030, 3, 18, 7, 0),
            "Appointment on 18 March 2030 in the evening at 8 pm." to at(2030, 3, 18, 20, 0),
            // Noon and midnight as said.
            "Afspraak op 18 maart 2030 's middags om 12 uur." to at(2030, 3, 18, 12, 0),
            "Afspraak op 18 maart 2030 om 12 uur 's middags." to at(2030, 3, 18, 12, 0),
            "Appointment on 18 March 2030 at 12 pm." to at(2030, 3, 18, 12, 0),
            "Appointment on 18 March 2030 at 12 am." to at(2030, 3, 18, 0, 0),
            // The 24-hour clock stays as written.
            "Afspraak op 18 maart 2030 's avonds om 20:00." to at(2030, 3, 18, 20, 0),
            "Afspraak op 18 maart 2030 's nachts om 03:00." to at(2030, 3, 18, 3, 0),
            "Afspraak op 18 maart 2030 's nachts om 23 uur." to at(2030, 3, 18, 23, 0),
            // The evening in another sentence isn't the time's.
            "Sanne werkt 's avonds. Afspraak op 18 maart 2030 om 08:00." to at(2030, 3, 18, 8, 0),
        ).forEach { (summary, expected) -> assertEquals(summary, Found.Sure(expected), find(summary)) }
    }

    @Test
    fun aPutOffAppointmentIsNotFilledIn() {
        // Its old day and time: the new one is for Alex to set.
        assertEquals(Found.Unsure(Doubt.CANCELLED), find("Uitgesteld: 18 maart 2030 om 14:30."))
        assertEquals(Found.Unsure(Doubt.CANCELLED), find("Postponed: 18 March 2030 at 14:30."))
        assertEquals(Found.Unsure(Doubt.CANCELLED), find("De afspraak op 18 maart 2030 om 14:30 is uitgesteld."))
        assertEquals(Found.Unsure(Doubt.CANCELLED), find("The appointment on 18 March 2030 at 14:30 was postponed."))
        assertEquals("The summary says it was cancelled or put off. Check before you add it.", Doubt.CANCELLED.text)
    }

    @Test
    fun anExplicitDateBesideAnotherDayIsNotFilledIn() {
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Afspraak op 18 maart 2030 om 14:30 of morgen."))
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Appointment on 18 March 2030 at 14:30 or tomorrow."))
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Afspraak vandaag of op 18 maart 2030 om 14:30."))
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Afspraak op 18 maart 2030 om 14:30, anders volgende week."))
        // A weekday of its own is another day; one written with its date is part of it.
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Afspraak op 18 maart 2030 om 14:30 of dinsdag."))
        assertEquals(Found.Unsure(Doubt.CONFLICTING), find("Appointment on 18 March 2030 at 14:30, or Friday."))
        val sure = Found.Sure(at(2030, 3, 18, 14, 30))
        assertEquals(sure, find("Afspraak op maandag 18 maart 2030 om 14:30; maandag 18 maart past haar goed."))
        assertEquals(sure, find("Appointment on Monday the 18th of March 2030 at 14:30."))
        // Goedemorgen is a greeting, not a day.
        assertEquals(sure, find("Goedemorgen, afspraak op 18 maart 2030 om 14:30."))
    }

    @Test
    fun aNegatedAppointmentIsNotFilledIn() {
        listOf(
            "Geen afspraak op 18 maart 2030 om 14:30.",
            "No appointment on 18 March 2030 at 14:30.",
            "Er is geen nieuwe afspraak op 18 maart 2030 om 14:30.",
            "There is not a meeting on 18 March 2030 at 14:30.",
            "De afspraak is niet op 18 maart 2030 om 14:30.",
            "The appointment isn’t on 18 March 2030 at 14:30.",
        ).forEach { assertEquals(it, Found.Unsure(Doubt.NEGATED), find(it)) }
        // A “geen” or “no” about something else leaves the appointment.
        val sure = Found.Sure(at(2030, 3, 18, 14, 30))
        assertEquals(sure, find("Afspraak op 18 maart 2030 om 14:30, geen haast met terugbellen."))
        assertEquals(sure, find("No problem: appointment on 18 March 2030 at 14:30."))
    }

    @Test
    fun timesTheClocksSkipOrRepeatAreNeverFilledIn() {
        // Amsterdam: 02:00 to 03:00 doesn't exist on 31 March 2030 and happens twice on 27 October 2030.
        assertEquals(Found.Unsure(Doubt.SKIPPED_TIME, LocalDate.of(2030, 3, 31)), find("Afspraak op 31 maart 2030 om 02:30."))
        assertEquals(Found.Unsure(Doubt.SKIPPED_TIME, LocalDate.of(2030, 3, 31)), find("Appointment on 31 March 2030 at 2:30 am."))
        assertEquals(Found.Unsure(Doubt.SKIPPED_TIME, LocalDate.of(2030, 3, 31)), find("Afspraak op 31 maart 2030 om 02:00."))
        assertEquals(Found.Unsure(Doubt.REPEATED_TIME, LocalDate.of(2030, 10, 27)), find("Afspraak op 27 oktober 2030 om 02:30."))
        assertEquals(Found.Unsure(Doubt.REPEATED_TIME, LocalDate.of(2030, 10, 27)), find("Appointment on 27 October 2030 at 02:30."))
        // An end the clocks skip or repeat keeps the start, to check.
        assertEquals(
            Found.Unsure(Doubt.SKIPPED_TIME, LocalDate.of(2030, 3, 31), LocalTime.of(1, 30)),
            find("Afspraak op 31 maart 2030 van 01:30 tot 02:30."),
        )
        assertEquals(
            Found.Unsure(Doubt.REPEATED_TIME, LocalDate.of(2030, 10, 27), LocalTime.of(1, 30)),
            find("Afspraak op 27 oktober 2030 van 01:30 tot 02:00."),
        )
        // The same nights' other times are filled in as written.
        assertEquals(Found.Sure(at(2030, 3, 31, 1, 30)), find("Afspraak op 31 maart 2030 om 01:30."))
        assertEquals(Found.Sure(at(2030, 3, 31, 3, 0)), find("Afspraak op 31 maart 2030 om 03:00."))
        assertEquals(Found.Sure(at(2030, 10, 27, 3, 0)), find("Afspraak op 27 oktober 2030 om 03:00."))
    }

    @Test
    fun aTypedTimeTheClocksSkipOrRepeatIsRefusedNotMoved() {
        // The summary's 02:30 keeps the day and proposes 10:00.
        val d = SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", now, "Afspraak op 31 maart 2030 om 02:30.")
        assertEquals(LocalDate.of(2030, 3, 31), d.date)
        assertEquals(LocalTime.of(10, 0), d.time)
        assertEquals(SummaryActionRules.Check.Ok, SummaryActionRules.check(d, now))
        // 02:30 typed in: refused, never moved to 03:30 or the first of two.
        assertEquals(SummaryActionRules.Check.Bad(SummaryActionRules.SKIPPED_TIME), SummaryActionRules.check(d.copy(time = LocalTime.of(2, 30)), now))
        assertEquals(SummaryActionRules.Check.Bad(SummaryActionRules.SKIPPED_TIME), SummaryActionRules.check(d.copy(time = LocalTime.of(2, 0)), now))
        val back = d.copy(date = LocalDate.of(2030, 10, 27))
        assertEquals(SummaryActionRules.Check.Bad(SummaryActionRules.REPEATED_TIME), SummaryActionRules.check(back.copy(time = LocalTime.of(2, 30)), now))
        // A reminder is held to the same.
        val r = SummaryActionRules.draft(SummaryActionRules.Kind.REMINDER, "Anna de Vries", now).copy(date = LocalDate.of(2030, 3, 31), time = LocalTime.of(2, 30))
        assertEquals(SummaryActionRules.Check.Bad(SummaryActionRules.SKIPPED_TIME), SummaryActionRules.check(r, now))
        // Either side, what is handed on is the time typed.
        val ok = d.copy(time = LocalTime.of(3, 0))
        assertEquals(SummaryActionRules.Check.Ok, SummaryActionRules.check(ok, now))
        val (start, end) = SummaryActionRules.times(ok, zone)
        assertEquals(ZonedDateTime.of(2030, 3, 31, 3, 0, 0, 0, zone).toInstant().toEpochMilli(), start)
        assertEquals(30 * 60_000L, end - start)
        assertEquals(SummaryActionRules.Check.Ok, SummaryActionRules.check(back.copy(time = LocalTime.of(3, 0)), now))
    }

    @Test
    fun theCalendarEventTakesOnlyWhatIsSure() {
        val s = "Afspraak op 18 maart 2030 van 14:30 tot 15:30 bij de tandarts."
        val e = SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", now, s)
        assertEquals(LocalDate.of(2030, 3, 18), e.date)
        assertEquals(LocalTime.of(14, 30), e.time)
        assertEquals(60, e.minutes)
        assertTrue(e.found is Found.Sure)
        assertEquals("From the summary: Mon 18 Mar 2030 at 14:30. Check it.", SummaryActionRules.fromSummary(e))
        // The title never takes words from the summary, and the summary stays out of the notes.
        assertEquals("Anna de Vries", e.title)
        assertFalse(e.includeSummary)
        assertNull(SummaryActionRules.notes(e, s))
        // Its log line has neither the title nor the day.
        assertFalse("Anna" in e.toString() || "2030" in e.toString())
        // A doubt keeps tomorrow at 10:00, editable, and says what to check.
        val unsure = SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", now, "Afspraak op 18 maart 2030 om 14:30 (?)")
        assertEquals(LocalDate.of(2026, 12, 17), unsure.date)
        assertEquals(LocalTime.of(10, 0), unsure.time)
        assertEquals(Found.Unsure(Doubt.TENTATIVE), unsure.found)
        // Without a time: the day, and 10:00 to check.
        val day = SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", now, "Afspraak op 18 maart 2030.")
        assertEquals(LocalDate.of(2030, 3, 18), day.date)
        assertEquals(LocalTime.of(10, 0), day.time)
        assertEquals(SummaryActionRules.Check.Ok, SummaryActionRules.check(day, now))
        // A reminder stays tomorrow at 9:00: it is about calling back, not the appointment.
        val r = SummaryActionRules.draft(SummaryActionRules.Kind.REMINDER, "Anna de Vries", now, s)
        assertEquals(LocalDate.of(2026, 12, 17), r.date)
        assertEquals(LocalTime.of(9, 0), r.time)
        assertEquals(Found.None, r.found)
    }
}
