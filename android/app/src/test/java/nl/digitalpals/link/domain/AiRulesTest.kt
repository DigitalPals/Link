package nl.digitalpals.link.domain

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import nl.digitalpals.link.api.AiIssue
import nl.digitalpals.link.api.AiRule
import nl.digitalpals.link.api.AiSettings
import nl.digitalpals.link.api.AiSettingsPatch
import nl.digitalpals.link.api.AiStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiRulesTest {
    @Test
    fun mergeChecksEachField() {
        val stored = AiSettings()
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD), AiRules.merge(stored, AiSettingsPatch()))
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD), AiRules.merge(stored, null))
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_RETENTION), AiRules.merge(stored, AiSettingsPatch(retentionDays = 14)))
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_BUDGET), AiRules.merge(stored, AiSettingsPatch(budgetCents = -1)))
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_BUDGET), AiRules.merge(stored, AiSettingsPatch(budgetCents = 1_000_001)))
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_RATE), AiRules.merge(stored, AiSettingsPatch(rateCentsPerMinute = 10_001)))
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_UNKNOWN_RULE), AiRules.merge(stored, AiSettingsPatch(unknownRule = "voicemail")))
        // Known numbers: canonical, once each, at most 128.
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_KNOWN), AiRules.merge(stored, AiSettingsPatch(knownNumbers = listOf("0612345678"))))
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_KNOWN), AiRules.merge(stored, AiSettingsPatch(knownNumbers = listOf("+31612345678", "+31612345678"))))
        val many = (0 until 129).map { "+316%08d".format(it) }
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_KNOWN), AiRules.merge(stored, AiSettingsPatch(knownNumbers = many)))
        assertTrue(AiRules.merge(stored, AiSettingsPatch(knownNumbers = many.take(128))) is AiRules.Merge.Ok)
        // The limits themselves are fine; only the fields given change.
        val ok = AiRules.merge(stored, AiSettingsPatch(budgetCents = 1_000_000, rateCentsPerMinute = 10_000, favouritesRule = AiRule.RING, retentionDays = 7))
        assertEquals(
            AiRules.Merge.Ok(AiSettings(budgetCents = 1_000_000, rateCentsPerMinute = 10_000, favouritesRule = AiRule.RING, retentionDays = 7)),
            ok,
        )
    }

    @Test
    fun profileChangeKeepsOldCallerIdsButRejectsNewOnes() {
        val old = if (DialingProfile.current.isDutch) listOf("+32470123456", "+32470123457") else listOf("+31612345678", "1233")
        val stored = AiSettings(knownNumbers = old, budgetCents = 1250, retentionDays = 7)
        val kept = stored.copy(knownNumbers = old.take(1))
        assertEquals(AiRules.Merge.Ok(kept), AiRules.merge(stored, AiSettingsPatch(knownNumbers = kept.knownNumbers)))
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_KNOWN), AiRules.merge(kept, AiSettingsPatch(knownNumbers = old)))
        assertTrue(AiRules.add(emptyList(), old.first()) is AiRules.Add.Refused)
        assertTrue(NumberRules.normalizeOutbound(old.first()) is NumberCheck.Refused)
        assertTrue(SmsRules.recipient(old.first()) is NumberCheck.Refused)
        val invalid = listOf("112")
        assertEquals(AiRules.Merge.Invalid(AiRules.FIELD_KNOWN), AiRules.merge(stored.copy(knownNumbers = invalid), AiSettingsPatch(knownNumbers = invalid)))
    }

    @Test
    fun knownNumbersAreTypedOrPickedNumbersOnly() {
        assertEquals(AiRules.Add.Ok(listOf("+31612345678")), AiRules.add(emptyList(), " 06 1234 5678 "))
        assertEquals(AiRules.Add.Refused(AiRules.ALREADY_KNOWN), AiRules.add(listOf("+31612345678"), "+31 6 12345678"))
        assertEquals(AiRules.Add.Refused(AiRules.NOT_A_NUMBER), AiRules.add(emptyList(), "Anna"))
        val full = (0 until AiRules.MAX_KNOWN).map { "+316%08d".format(it) }
        assertEquals(AiRules.Add.Refused(AiRules.KNOWN_FULL), AiRules.add(full, "+31201234567"))
        assertEquals(listOf("+31201234567"), AiRules.remove(listOf("+31612345678", "+31201234567"), "+31612345678"))
    }

    @Test
    fun moneyInUsDollars() {
        assertEquals("$0.10", AiRules.usd(10))
        assertEquals("$1,234.56", AiRules.usd(123_456))
        assertEquals(1250L, AiRules.parseUsd("12.5", AiRules.MAX_BUDGET_CENTS))
        assertEquals(1250L, AiRules.parseUsd("$12.50", AiRules.MAX_BUDGET_CENTS))
        assertEquals(5L, AiRules.parseUsd("0.05", AiRules.MAX_RATE_CENTS))
        assertEquals(0L, AiRules.parseUsd("0", AiRules.MAX_BUDGET_CENTS))
        assertEquals(1_000_000L, AiRules.parseUsd("10,000", AiRules.MAX_BUDGET_CENTS))
        assertEquals(100025L, AiRules.parseUsd("1,000.25", AiRules.MAX_BUDGET_CENTS))
        assertEquals(50L, AiRules.parseUsd("0,50", AiRules.MAX_RATE_CENTS))
        assertEquals(1250L, AiRules.parseUsd("12,5", AiRules.MAX_BUDGET_CENTS))
        listOf("", " ", "$", ",", "1,23.45", "0,005", "1,2,3").forEach {
            assertNull(AiRules.parseUsd(it, AiRules.MAX_BUDGET_CENTS))
        }
        assertNull(AiRules.parseUsd("10000.01", AiRules.MAX_BUDGET_CENTS))
        assertNull(AiRules.parseUsd("100.01", AiRules.MAX_RATE_CENTS))
        assertNull(AiRules.parseUsd("1.234", AiRules.MAX_BUDGET_CENTS))
        assertNull(AiRules.parseUsd("-1", AiRules.MAX_BUDGET_CENTS))
        assertNull(AiRules.parseUsd("abc", AiRules.MAX_BUDGET_CENTS))
        assertEquals("12.50", AiRules.amountText(1250))
        assertEquals("0", AiRules.amountText(0))
        assertEquals("Off", AiRules.budgetLine(0))
        assertEquals("Unknown", AiRules.rateLine(0))
    }

    @Test
    fun statusWarnsAtEightyPercentAndSaysWhatLinkNames() {
        val budget = AiSettings(budgetCents = 1000, rateCentsPerMinute = 5)
        val fine = AiStatus("2026-12", 120, 799, emptyList())
        assertFalse(AiRules.budgetAlert(fine, budget))
        assertEquals(emptyList<String>(), AiRules.warnings(fine, budget))
        val close = fine.copy(estimatedCents = 800)
        assertTrue(AiRules.budgetAlert(close, budget))
        assertEquals(listOf("This month's estimate is at 80% of the budget."), AiRules.warnings(close, budget))
        // No budget: no alert of the app's own; without the settings (an older Link) Link's word counts.
        assertFalse(AiRules.budgetAlert(close, AiSettings()))
        val example = AiStatus("2026-12", 120, 10, listOf(AiIssue.OPENAI_UNAVAILABLE, AiIssue.TRANSCRIPTION_STALLED, AiIssue.SUMMARIES_FAILING, AiIssue.BUDGET_WARNING))
        assertEquals(4, AiRules.warnings(example, null).size)
        assertEquals("This month's estimate is close to the budget.", AiRules.warnings(example, null).last())
        assertEquals("Link AI needs a look on the server.", AiRules.issueText("new_issue", example, null))
        assertEquals("December 2026", AiRules.monthLabel("2026-12"))
        assertEquals("$0.10 · 2 min", AiRules.usageLine(example, null))
        assertEquals("$0.10 of $10.00 · 2 min", AiRules.usageLine(example, budget))
        assertEquals("4 warnings", AiRules.rowLine(example, null))
        assertEquals("$0.10 this month", AiRules.rowLine(fine.copy(estimatedCents = 10), null))
    }

    @Test
    fun bothEditorsTakeUsDollarsAndSayWhatIsWrong() {
        // A month's budget and a minute's rate: dollars, a point or a comma, at most 2 decimals.
        assertEquals("US dollars a month (0: off)", AiRules.BUDGET_FIELD)
        assertEquals("US dollars a minute (0: unknown)", AiRules.RATE_FIELD)
        assertNull(AiRules.amountProblem("0,05", AiRules.MAX_RATE_CENTS))
        assertNull(AiRules.amountProblem("10000", AiRules.MAX_BUDGET_CENTS))
        assertEquals(AiRules.NOT_AMOUNT, AiRules.amountProblem("0.005", AiRules.MAX_RATE_CENTS))
        assertEquals(AiRules.NOT_AMOUNT, AiRules.amountProblem("-1", AiRules.MAX_RATE_CENTS))
        assertEquals(AiRules.NOT_AMOUNT, AiRules.amountProblem("", AiRules.MAX_BUDGET_CENTS))
        assertEquals(AiRules.NOT_AMOUNT, AiRules.amountProblem("12 cents", AiRules.MAX_BUDGET_CENTS))
        // Too much says the limit, in the field's own unit.
        assertEquals("At most $100.00 a minute.", AiRules.amountProblem("100.01", AiRules.MAX_RATE_CENTS))
        assertEquals("At most $10,000.00 a month.", AiRules.amountProblem("10000,01", AiRules.MAX_BUDGET_CENTS))
    }

    @Test
    fun aBudgetWithoutARateWarns() {
        assertTrue(AiRules.budgetWithoutRate(1000, 0))
        assertFalse(AiRules.budgetWithoutRate(1000, 3))
        assertFalse(AiRules.budgetWithoutRate(0, 0))
        // It can't reach 80%: the estimate stays $0.00 without a rate.
        val unpriced = AiSettings(budgetCents = 1000, rateCentsPerMinute = 0)
        assertFalse(AiRules.budgetAlert(AiStatus("2026-12", 6000, 0, emptyList()), unpriced))
        assertTrue("rate" in AiRules.NO_RATE)
    }

    @Test
    fun withoutARateTheCostIsUnknownAndNoBudgetWarningShows() {
        // The rate was cleared: Link's answer from before still says $21.00 and warns.
        val unpriced = AiSettings(budgetCents = 2500, rateCentsPerMinute = 0)
        val stale = AiStatus("2026-12", 1260, 2100, listOf(AiIssue.BUDGET_WARNING))
        assertTrue(AiRules.unpriced(unpriced))
        assertFalse(AiRules.budgetAlert(stale, unpriced))
        assertNull(AiRules.budgetPercent(stale, unpriced))
        assertEquals(emptyList<String>(), AiRules.warnings(stale, unpriced))
        assertEquals("Cost unknown · 21 min", AiRules.usageLine(stale, unpriced))
        assertNull(AiRules.costText(stale, unpriced))
        // The row says what is missing instead, in the warning colour.
        assertEquals(listOf("The budget needs a rate"), AiRules.rowWarnings(stale, unpriced))
        assertEquals("The budget needs a rate", AiRules.rowLine(stale, unpriced))
        assertEquals("The budget needs a rate", AiRules.rowLine(null, unpriced))
        // Link's other warnings stay.
        val down = stale.copy(issues = listOf(AiIssue.OPENAI_UNAVAILABLE, AiIssue.BUDGET_WARNING))
        assertEquals(listOf(AiRules.issueText(AiIssue.OPENAI_UNAVAILABLE, down, unpriced)), AiRules.warnings(down, unpriced))
        assertEquals("2 warnings", AiRules.rowLine(down, unpriced))
        // No rate and no budget: the minutes only, and nothing to warn about.
        val neither = AiSettings()
        val quiet = AiStatus("2026-12", 1260, 0, emptyList())
        assertEquals("Cost unknown · 21 min", AiRules.usageLine(quiet, neither))
        assertEquals("Cost unknown · 21 min this month", AiRules.rowLine(quiet, neither))
        assertEquals(emptyList<String>(), AiRules.rowWarnings(quiet, neither))
    }

    @Test
    fun aClearedBudgetDropsLinksOlderWarning() {
        val cleared = AiSettings(budgetCents = 0, rateCentsPerMinute = 40)
        val stale = AiStatus("2026-12", 1260, 840, listOf(AiIssue.BUDGET_WARNING))
        assertFalse(AiRules.budgetAlert(stale, cleared))
        assertEquals(emptyList<String>(), AiRules.warnings(stale, cleared))
        assertEquals("$8.40 · 21 min", AiRules.usageLine(stale, cleared))
        assertEquals("$8.40", AiRules.costText(stale, cleared))
        assertEquals("$8.40 this month", AiRules.rowLine(stale, cleared))
        assertEquals(emptyList<String>(), AiRules.rowWarnings(stale, cleared))
    }

    @Test
    fun withABudgetAndARateTheWarningsStay() {
        val priced = AiSettings(budgetCents = 1000, rateCentsPerMinute = 40)
        // Link's own, with this phone's share.
        val linkSays = AiStatus("2026-12", 1260, 840, listOf(AiIssue.BUDGET_WARNING))
        assertTrue(AiRules.budgetAlert(linkSays, priced))
        assertEquals(listOf("This month's estimate is at 84% of the budget."), AiRules.warnings(linkSays, priced))
        assertEquals("$8.40 of $10.00 · 21 min", AiRules.usageLine(linkSays, priced))
        assertEquals("This month's estimate is at 84% of the budget.", AiRules.rowLine(linkSays, priced))
        // This phone's, when an older answer doesn't say it yet.
        val notYet = linkSays.copy(estimatedCents = 800, issues = emptyList())
        assertEquals(listOf("This month's estimate is at 80% of the budget."), AiRules.warnings(notYet, priced))
        // Without the settings (an older Link), Link's word counts as it is.
        assertEquals(listOf("This month's estimate is close to the budget."), AiRules.warnings(linkSays, null))
        assertEquals("$8.40 · 21 min", AiRules.usageLine(linkSays, null))
        assertEquals(AiRules.PAGE_LINE, AiRules.rowLine(null, priced))
    }

    @Test
    fun openAiDownStopsOnlyTheAssistant() {
        val down = AiStatus("2026-12", 0, 0, listOf(AiIssue.OPENAI_UNAVAILABLE))
        val text = AiRules.issueText(AiIssue.OPENAI_UNAVAILABLE, down, null)
        assertEquals("OpenAI can't be reached: the assistant may not answer calls for now. Transcripts and summaries carry on at home.", text)
        // Transcripts and summaries are made at home: never said to stop, and no voicemail promised.
        assertFalse("summaries are off" in text || "voicemail" in text)
    }

    @Test
    fun aStalledWorkerNeverSaysCallsAreWaiting() {
        // Link also reports it for a worker gone with nothing queued (worker_health_test.go).
        val idle = AiStatus("2026-12", 0, 0, listOf(AiIssue.TRANSCRIPTION_STALLED))
        val text = AiRules.issueText(AiIssue.TRANSCRIPTION_STALLED, idle, null)
        assertEquals("Transcription needs a look: the AI worker at home may be offline or falling behind.", text)
        for (claim in listOf("wait", "recorded calls", "stuck")) assertFalse(claim, claim in text.lowercase())
        // The same as the push (server_alerts.json): the worker may be offline or falling behind.
        assertTrue("offline or falling behind" in ServerAlerts.text(ServerAlerts.TRANSCRIPTION_STALLED)!!.second)
        assertEquals(text, AiRules.rowLine(idle, null))
    }

    @Test
    fun spamAndRingWordsSayWhoIsProtected() {
        assertTrue("Ring" in AiRules.WHO_FOOTER && "Favourites" in AiRules.WHO_FOOTER && "spam" in AiRules.WHO_FOOTER)
        assertEquals("Your phones ring without an automatic answer, also for suspected spam", AiRules.ruleLine(AiRule.RING))
        assertEquals(
            "Favourites and callers set to Ring in Link AI still ring: a spam label alone never sends them to the assistant.",
            ReceptionistRules.SPAM_FOOTER,
        )
        // Quiet hours: no notification at the call's end, the message stays.
        assertTrue(ReceptionistRules.WHEN_FOOTER.startsWith(ReceptionistRules.ANSWER_AFTER_LINE))
        assertTrue("waits in Recents" in ReceptionistRules.WHEN_FOOTER)
        assertTrue("wait in Recents without a notification" in QuietHoursRules.FOOTNOTE)
    }

    @Test
    fun theCalendarDialogSaysWhatLeavesLinkAndWhereItMaySync() {
        assertEquals("Off: only the title, day and time leave Link", SummaryActionRules.INCLUDE_SUMMARY_LINE)
        assertTrue("sync" in SummaryActionRules.SYNC_NOTE)
    }

    @Test
    fun retentionAsksOnlyWhenShortening() {
        assertTrue(AiRules.shortens(90, 30))
        assertTrue(AiRules.shortens(30, 7))
        assertFalse(AiRules.shortens(7, 90))
        assertFalse(AiRules.shortens(30, 30))
    }

    @Test
    fun conversationSearchSendsOneTo120TrimmedCharacters() {
        assertNull(ConversationSearchRules.query(""))
        assertNull(ConversationSearchRules.query("   "))
        assertEquals("a", ConversationSearchRules.query(" a "))
        assertEquals("afspraak", ConversationSearchRules.query("afspraak  "))
        assertEquals(120, ConversationSearchRules.query("x".repeat(120))!!.length)
        assertNull(ConversationSearchRules.query("x".repeat(121)))
        assertTrue(ConversationSearchRules.tooLong("x".repeat(121)))
        // Characters, not UTF-16 units: 120 emoji are fine.
        assertEquals(120, ConversationSearchRules.query("😀".repeat(120))!!.codePointCount(0, 240))
    }

    @Test
    fun summaryActionsProposeAndCheckBeforeAnythingLeaves() {
        val zone = ZoneId.of("Europe/Amsterdam")
        val now = ZonedDateTime.of(2026, 12, 16, 15, 0, 0, 0, zone)
        val r = SummaryActionRules.draft(SummaryActionRules.Kind.REMINDER, "Anna de Vries", now)
        assertEquals("Follow up: Anna de Vries", r.title)
        assertEquals(LocalDate.of(2026, 12, 17), r.date)
        assertEquals(LocalTime.of(9, 0), r.time)
        assertFalse(r.includeSummary)
        val e = SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", now)
        assertEquals(30, e.minutes)
        assertEquals(SummaryActionRules.Check.Ok, SummaryActionRules.check(e, now))
        assertEquals(SummaryActionRules.Check.Bad(SummaryActionRules.TITLE_EMPTY), SummaryActionRules.check(e.copy(title = " "), now))
        assertEquals(SummaryActionRules.Check.Bad(SummaryActionRules.IN_PAST), SummaryActionRules.check(e.copy(date = LocalDate.of(2026, 12, 16), time = LocalTime.of(14, 0)), now))
        val (begin, end) = SummaryActionRules.times(e, zone)
        assertEquals(30 * 60_000L, end - begin)
        // The summary goes into the notes only when Alex turns it on.
        assertNull(SummaryActionRules.notes(e, "Afspraak verzet."))
        assertEquals("Afspraak verzet.", SummaryActionRules.notes(e.copy(includeSummary = true), "Afspraak verzet."))
    }
}
