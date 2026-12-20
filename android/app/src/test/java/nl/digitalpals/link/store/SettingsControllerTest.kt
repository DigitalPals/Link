package nl.digitalpals.link.store

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.AiRule
import nl.digitalpals.link.api.AiSettings
import nl.digitalpals.link.api.AiSettingsPatch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.BatteryCare
import nl.digitalpals.link.api.BatteryCarePatch
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.api.QuietHoursPatch
import nl.digitalpals.link.api.Receptionist
import nl.digitalpals.link.api.ReceptionistPatch
import nl.digitalpals.link.api.SettingsPatchRequest
import nl.digitalpals.link.api.SettingsResponse
import nl.digitalpals.link.api.Transcripts
import nl.digitalpals.link.api.TranscriptsPatch
import nl.digitalpals.link.domain.AiRules
import nl.digitalpals.link.domain.QuietHoursRules
import nl.digitalpals.link.domain.BatteryCareRules
import nl.digitalpals.link.domain.ReceptionistRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shared settings against a fake /v1/settings (docs/server-settings.md, section A): reads, changes, 409s. */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsControllerTest {
    private companion object {
        /** The scheduled fixture's changes_at, less 10 minutes: 06:50 in Amsterdam. */
        val BASE: Long = Instant.parse("2033-05-18T04:50:00Z").toEpochMilli()

        fun fixture(name: String) = LinkJson.decodeFromString(SettingsResponse.serializer(), RepoFiles.fixture(name))
    }

    /** Link: merges a PATCH as the call service does, or answers [nextGet] / [nextPatch] once. */
    private class FakeLink : SettingsBackend {
        var settings: SettingsResponse = fixture("settings_response_default.json")
        val nextGet = ArrayDeque<Exception>()
        val nextPatch = ArrayDeque<Exception>()
        var hold: CompletableDeferred<Unit>? = null
        var gets = 0

        /** The receptionist voices this Link offers. */
        var voices: List<String> = ReceptionistRules.VOICES
        val patches = mutableListOf<SettingsPatchRequest>()

        /** Another phone's change, between this phone's read and its PATCH. */
        var elsewhere: (() -> Unit)? = null

        override suspend fun get(): SettingsResponse {
            gets++
            hold?.await()
            nextGet.removeFirstOrNull()?.let { throw it }
            return settings
        }

        override suspend fun patch(request: SettingsPatchRequest): SettingsResponse {
            patches += request
            hold?.await()
            elsewhere?.let {
                elsewhere = null
                it()
            }
            nextPatch.removeFirstOrNull()?.let { throw it }
            if (request.version != settings.version) throw ApiException(409, "settings_changed")
            val q = settings.quietHours
            val p = request.quietHours
            val c = settings.batteryCare
            val b = request.batteryCare
            if (b?.limitPercent != null && b.limitPercent !in BatteryCareRules.LIMITS) {
                throw ApiException(422, "invalid_field", field = "battery_care.limit_percent")
            }
            settings = settings.copy(
                version = settings.version + 1,
                quietHours = if (p == null) q else q.copy(mode = p.mode ?: q.mode, from = p.from ?: q.from, until = p.until ?: q.until),
                batteryCare = if (b == null || c == null) c else BatteryCare(b.enabled ?: c.enabled, b.limitPercent ?: c.limitPercent),
                transcripts = request.transcripts?.enabled?.let { Transcripts(it) } ?: settings.transcripts,
                receptionist = mergeReceptionist(request.receptionist),
                ai = mergeAi(request.ai),
            )
            return settings
        }

        private fun mergeAi(p: AiSettingsPatch?): AiSettings? {
            val stored = settings.ai ?: return null
            if (p == null) return stored
            return when (val m = AiRules.merge(stored, p)) {
                is AiRules.Merge.Ok -> m.ai
                is AiRules.Merge.Invalid -> throw ApiException(422, "invalid_field", field = m.field)
            }
        }

        /** As contract.MergeReceptionist: the app's own port, checked against the vectors elsewhere. */
        private fun mergeReceptionist(p: ReceptionistPatch?): Receptionist? {
            val stored = settings.receptionist ?: return null
            if (p == null) return stored
            return when (val m = ReceptionistRules.merge(stored, p, voices)) {
                is ReceptionistRules.Merge.Ok -> m.receptionist
                is ReceptionistRules.Merge.Invalid -> throw ApiException(422, "invalid_field", field = m.field)
            }
        }

        fun changeElsewhere(change: (QuietHours) -> QuietHours) {
            settings = settings.copy(version = settings.version + 1, quietHours = change(settings.quietHours))
        }
    }

    private class Rig(scope: TestScope) {
        val clock = { BASE + scope.testScheduler.currentTime }
        val link = FakeLink()
        var signedOut = 0
        var retentionRefreshes = 0
        val ctl = SettingsController(
            scope.backgroundScope, { link }, clock, onRetentionShortened = { retentionRefreshes++ },
        ) { signedOut++ }
        val state get() = ctl.state.value
    }

    // ---- battery care (docs/server-settings.md, section B) ------------------------------------

    @Test
    fun batteryCareSendsOnlyItsFieldWithTheVersion() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.refresh()
        runCurrent()
        assertEquals(BatteryCare(true, 85), r.state.shownCare)
        assertTrue(r.state.canChangeCare)
        assertTrue(r.ctl.applyCare(BatteryCarePatch(limitPercent = 70)))
        assertEquals(SettingsPatchRequest(4, batteryCare = BatteryCarePatch(limitPercent = 70)), r.link.patches.single())
        assertEquals(
            """{"version":4,"battery_care":{"limit_percent":70}}""",
            LinkJson.encodeToString(SettingsPatchRequest.serializer(), r.link.patches.single()),
        )
        assertEquals(BatteryCare(true, 70), r.state.settings!!.batteryCare)
        // Quiet hours are untouched.
        assertEquals(QuietHours.SCHEDULED, r.state.settings!!.quietHours.mode)
        // Off keeps the level; the same value again sends nothing.
        assertTrue(r.ctl.applyCare(BatteryCarePatch(enabled = false)))
        assertEquals(BatteryCare(false, 70), r.state.settings!!.batteryCare)
        assertTrue(r.ctl.applyCare(BatteryCarePatch(enabled = false)))
        assertEquals(2, r.link.patches.size)
        assertNull(r.state.careError)
    }

    @Test
    fun whileBatteryCareSendsItShowsAsMade() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        assertEquals(BatteryCare(true, 80), r.state.shownCare)
        r.link.hold = CompletableDeferred()
        r.ctl.changeCare(BatteryCarePatch(enabled = false))
        runCurrent()
        assertEquals(BatteryCare(false, 80), r.state.shownCare)
        assertFalse(r.state.canChangeCare)
        // A second tap meanwhile isn't sent.
        r.ctl.changeCare(BatteryCarePatch(limitPercent = 90))
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(1, r.link.patches.size)
        assertEquals(BatteryCare(false, 80), r.state.settings!!.batteryCare)
        assertNull(r.state.sendingCare)
        assertTrue(r.state.canChangeCare)
    }

    @Test
    fun batteryCareAfterA409IsSentAgainOnLinksNewest() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        // Another phone turned quiet hours on meanwhile.
        r.link.elsewhere = { r.link.changeElsewhere { it.copy(mode = QuietHours.ON) } }
        assertTrue(r.ctl.applyCare(BatteryCarePatch(limitPercent = 90)))
        assertEquals(
            listOf(SettingsPatchRequest(0, batteryCare = BatteryCarePatch(limitPercent = 90)), SettingsPatchRequest(1, batteryCare = BatteryCarePatch(limitPercent = 90))),
            r.link.patches,
        )
        assertEquals(QuietHours.ON, r.state.settings!!.quietHours.mode)
        assertEquals(BatteryCare(true, 90), r.state.settings!!.batteryCare)
        assertNull(r.state.careError)
        assertNull(r.state.error)
    }

    @Test
    fun batteryCareRefusalsShowInItsSection() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        // The rules refuse a bad level before sending.
        assertFalse(r.ctl.applyCare(BatteryCarePatch(limitPercent = 82)))
        assertTrue(r.link.patches.isEmpty())
        assertEquals("Link can't use that level.", r.state.careError)
        assertNull(r.state.error)
        // Out of reach.
        r.link.nextPatch += IOException("no route")
        assertFalse(r.ctl.applyCare(BatteryCarePatch(enabled = false)))
        assertEquals("Can't reach Link. Try again.", r.state.careError)
        assertEquals(BatteryCare(true, 80), r.state.shownCare)
    }

    @Test
    fun anOlderLinkWithoutBatteryCareHidesIt() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json").copy(batteryCare = null)
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.available)
        assertNull(r.state.shownCare)
        assertFalse(r.state.canChangeCare)
        assertFalse(r.ctl.applyCare(BatteryCarePatch(enabled = false)))
        assertTrue(r.link.patches.isEmpty())
    }

    // ---- transcripts (contract 4.12) ------------------------------------------------------------

    @Test
    fun transcriptsSendOnlyTheirFieldWithTheVersion() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        // Off by default on a new server.
        assertEquals(Transcripts(false), r.state.shownTranscripts)
        assertTrue(r.state.canChangeTranscripts)
        r.link.settings = r.link.settings.copy(version = 4)
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.ctl.applyTranscripts(TranscriptsPatch(enabled = true)))
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("settings_patch_transcripts_request.json")),
            LinkJson.encodeToJsonElement(SettingsPatchRequest.serializer(), r.link.patches.single()),
        )
        assertEquals(Transcripts(true), r.state.settings!!.transcripts)
        // Battery care and quiet hours are untouched.
        assertEquals(BatteryCare(true, 80), r.state.settings!!.batteryCare)
        assertEquals(QuietHours.OFF, r.state.settings!!.quietHours.mode)
        // The same value again sends nothing.
        assertTrue(r.ctl.applyTranscripts(TranscriptsPatch(enabled = true)))
        assertEquals(1, r.link.patches.size)
        assertNull(r.state.transcriptsError)
    }

    @Test
    fun whileTranscriptsSendTheSwitchShowsAsMade() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.hold = CompletableDeferred()
        r.ctl.changeTranscripts(TranscriptsPatch(enabled = true))
        runCurrent()
        assertEquals(Transcripts(true), r.state.shownTranscripts)
        assertFalse(r.state.canChangeTranscripts)
        // A second tap meanwhile isn't sent.
        r.ctl.changeTranscripts(TranscriptsPatch(enabled = false))
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(1, r.link.patches.size)
        assertEquals(Transcripts(true), r.state.settings!!.transcripts)
        assertNull(r.state.sendingTranscripts)
        assertTrue(r.state.canChangeTranscripts)
    }

    @Test
    fun transcriptsAfterA409AreSentAgainOnLinksNewest() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.elsewhere = { r.link.changeElsewhere { it.copy(mode = QuietHours.ON) } }
        assertTrue(r.ctl.applyTranscripts(TranscriptsPatch(enabled = true)))
        assertEquals(
            listOf(SettingsPatchRequest(0, transcripts = TranscriptsPatch(enabled = true)), SettingsPatchRequest(1, transcripts = TranscriptsPatch(enabled = true))),
            r.link.patches,
        )
        assertEquals(QuietHours.ON, r.state.settings!!.quietHours.mode)
        assertEquals(Transcripts(true), r.state.settings!!.transcripts)
        assertNull(r.state.transcriptsError)
    }

    @Test
    fun transcriptsRefusalsShowUnderTheSwitch() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        // An empty change is refused before sending.
        assertFalse(r.ctl.applyTranscripts(TranscriptsPatch()))
        assertTrue(r.link.patches.isEmpty())
        assertEquals("Nothing changed.", r.state.transcriptsError)
        r.link.nextPatch += IOException("no route")
        assertFalse(r.ctl.applyTranscripts(TranscriptsPatch(enabled = true)))
        assertEquals("Can't reach Link. Try again.", r.state.transcriptsError)
        assertEquals(Transcripts(false), r.state.shownTranscripts)
        assertNull(r.state.careError)
        r.ctl.dismissError()
        assertNull(r.state.transcriptsError)
    }

    @Test
    fun anOlderLinkWithoutTranscriptsHidesTheSwitch() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json").copy(transcripts = null)
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.available)
        assertNull(r.state.shownTranscripts)
        assertFalse(r.state.canChangeTranscripts)
        assertFalse(r.ctl.applyTranscripts(TranscriptsPatch(enabled = true)))
        assertTrue(r.link.patches.isEmpty())
        // And a Link without settings at all.
        r.link.nextGet += ApiException(404, "not_found")
        r.ctl.refresh()
        runCurrent()
        assertNull(r.state.shownTranscripts)
    }

    // ---- Link AI (the `ai` group) ------------------------------------------------------------------

    @Test
    fun aiSendsOnlyItsChangedFieldsWithTheVersion() = runTest {
        val r = Rig(this)
        r.link.settings = r.link.settings.copy(version = 4, ai = AiSettings())
        r.ctl.refresh()
        runCurrent()
        assertEquals(AiSettings(), r.state.shownAi)
        assertTrue(r.state.canChangeAi)
        assertTrue(r.ctl.applyAi(AiSettingsPatch(unknownRule = AiRule.ASSISTANT)))
        assertEquals(
            """{"version":4,"ai":{"unknown_rule":"assistant"}}""",
            LinkJson.encodeToString(SettingsPatchRequest.serializer(), r.link.patches.single()),
        )
        assertEquals(AiRule.ASSISTANT, r.state.settings!!.ai!!.unknownRule)
        // The other groups are untouched.
        assertEquals(QuietHours.OFF, r.state.settings!!.quietHours.mode)
        // A known number: the whole list, canonical.
        assertTrue(r.ctl.applyAi(AiSettingsPatch(knownNumbers = listOf("+31612345678"))))
        assertEquals(
            """{"version":5,"ai":{"known_numbers":["+31612345678"]}}""",
            LinkJson.encodeToString(SettingsPatchRequest.serializer(), r.link.patches.last()),
        )
        // The same value again sends nothing; a value Link can't take isn't sent.
        assertTrue(r.ctl.applyAi(AiSettingsPatch(unknownRule = AiRule.ASSISTANT)))
        assertFalse(r.ctl.applyAi(AiSettingsPatch(retentionDays = 14)))
        assertEquals(AiRules.refusal(AiRules.FIELD_RETENTION), r.state.aiError)
        assertFalse(r.ctl.applyAi(AiSettingsPatch(budgetCents = AiRules.MAX_BUDGET_CENTS + 1)))
        assertEquals(2, r.link.patches.size)
    }

    @Test
    fun aiChangeAfterAnotherPhoneIsMadeAgainOnTheNewVersion() = runTest {
        val r = Rig(this)
        r.link.settings = r.link.settings.copy(version = 4, ai = AiSettings())
        r.ctl.refresh()
        runCurrent()
        // Another phone changes the budget meanwhile: a 409, a read, and the retention again.
        r.link.elsewhere = { r.link.settings = r.link.settings.copy(version = 5, ai = r.link.settings.ai!!.copy(budgetCents = 2500)) }
        assertTrue(r.ctl.applyAi(AiSettingsPatch(retentionDays = 30)))
        assertEquals(listOf(4L, 5L), r.link.patches.map { it.version })
        assertEquals(AiSettings(retentionDays = 30, budgetCents = 2500), r.state.settings!!.ai)
        assertNull(r.state.aiError)
    }

    @Test
    fun shorterRetentionRefreshesContentOnEitherPhone() = runTest {
        val r = Rig(this)
        r.link.settings = r.link.settings.copy(version = 4, ai = AiSettings())
        r.ctl.refresh()
        runCurrent()
        assertEquals(0, r.retentionRefreshes)
        assertTrue(r.ctl.applyAi(AiSettingsPatch(retentionDays = 30)))
        assertEquals(1, r.retentionRefreshes)
        r.link.settings = r.link.settings.copy(version = 6, ai = AiSettings(retentionDays = 7))
        r.ctl.refresh()
        runCurrent()
        assertEquals(2, r.retentionRefreshes)
        assertTrue(r.ctl.applyAi(AiSettingsPatch(retentionDays = 90)))
        assertEquals(2, r.retentionRefreshes)
    }

    @Test
    fun aiConflictsProtectNumbersAndRetention() = runTest {
        for (patch in listOf(AiSettingsPatch(knownNumbers = listOf("+31612345678")), AiSettingsPatch(retentionDays = 30))) {
            val r = Rig(this)
            r.link.settings = r.link.settings.copy(version = 4, ai = AiSettings(retentionDays = 7))
            r.ctl.refresh()
            runCurrent()
            val latest = AiSettings(knownNumbers = listOf("+31687654321"), retentionDays = 90)
            r.link.elsewhere = { r.link.settings = r.link.settings.copy(version = 5, ai = latest) }
            assertFalse(r.ctl.applyAi(patch))
            assertEquals(1, r.link.patches.size)
            assertEquals(latest, r.state.settings!!.ai)
            assertEquals(QuietHoursRules.CHANGED_ELSEWHERE, r.state.aiError)
        }
    }

    @Test
    fun aiShowsTheChangeOnItsWayAndHidesOnAnOlderLink() = runTest {
        val r = Rig(this)
        r.link.settings = r.link.settings.copy(ai = null)
        r.ctl.refresh()
        runCurrent()
        // An older Link has no ai group: nothing shows, nothing is sent.
        assertNull(r.state.shownAi)
        assertFalse(r.state.canChangeAi)
        assertFalse(r.ctl.applyAi(AiSettingsPatch(retentionDays = 30)))
        assertTrue(r.link.patches.isEmpty())

        r.link.settings = r.link.settings.copy(ai = AiSettings())
        r.ctl.refresh()
        runCurrent()
        val hold = CompletableDeferred<Unit>()
        r.link.hold = hold
        r.ctl.changeAi(AiSettingsPatch(favouritesBreakQuiet = true))
        runCurrent()
        assertTrue(r.state.shownAi!!.favouritesBreakQuiet)
        assertFalse(r.state.canChangeAi)
        hold.complete(Unit)
        runCurrent()
        assertTrue(r.state.settings!!.ai!!.favouritesBreakQuiet)
        assertTrue(r.state.canChangeAi)
    }

    // ---- the receptionist (contract 4.12, 4.16) --------------------------------------------------

    @Test
    fun receptionistSendsOnlyItsFieldsWithTheVersion() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        // Off by default on a new server: 15 s, during quiet hours.
        assertEquals(Receptionist(false, 15, true, spamToAssistant = true), r.state.shownReceptionist)
        assertTrue(r.state.canChangeReceptionist)
        r.link.settings = r.link.settings.copy(version = 4)
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.ctl.applyReceptionist(ReceptionistPatch(enabled = true, answerAfterS = 12)))
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("settings_patch_receptionist_request.json")),
            LinkJson.encodeToJsonElement(SettingsPatchRequest.serializer(), r.link.patches.single()),
        )
        assertEquals(Receptionist(true, 12, true, spamToAssistant = true), r.state.settings!!.receptionist)
        // The other groups are untouched.
        assertEquals(Transcripts(false), r.state.settings!!.transcripts)
        assertEquals(QuietHours.OFF, r.state.settings!!.quietHours.mode)
        // Not during quiet hours: only that field.
        assertTrue(r.ctl.applyReceptionist(ReceptionistPatch(duringQuietHours = false)))
        assertEquals(SettingsPatchRequest(5, receptionist = ReceptionistPatch(duringQuietHours = false)), r.link.patches.last())
        assertEquals(Receptionist(true, 12, false, spamToAssistant = true), r.state.settings!!.receptionist)
        // The same value again sends nothing.
        assertTrue(r.ctl.applyReceptionist(ReceptionistPatch(answerAfterS = 12)))
        assertEquals(2, r.link.patches.size)
        assertNull(r.state.receptionistError)
    }

    @Test
    fun aVoiceLinkOffersCanBeChosen() = runTest {
        val link = FakeLink().apply { voices = listOf(ReceptionistRules.DEFAULT_VOICE, "nl-nl-orbit-1") }
        var offered = emptyList<String>()
        val ctl = SettingsController(backgroundScope, { link }, { BASE + testScheduler.currentTime }, voices = { offered })
        ctl.refresh()
        runCurrent()
        // Before the voices are read, only the app's own list is known.
        assertFalse(ctl.applyReceptionist(ReceptionistPatch(voice = "nl-nl-orbit-1")))
        assertEquals("Link can't use that voice.", ctl.state.value.receptionistError)
        assertTrue(link.patches.isEmpty())
        offered = link.voices
        link.hold = CompletableDeferred()
        ctl.changeReceptionist(ReceptionistPatch(voice = "nl-nl-orbit-1"))
        runCurrent()
        // It shows as chosen while it is sent.
        assertEquals("nl-nl-orbit-1", ctl.state.value.shownReceptionist?.voice)
        link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(ReceptionistPatch(voice = "nl-nl-orbit-1"), link.patches.single().receptionist)
        assertEquals("nl-nl-orbit-1", ctl.state.value.settings!!.receptionist!!.voice)
    }

    @Test
    fun whileTheReceptionistSendsItShowsAsMade() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.hold = CompletableDeferred()
        r.ctl.changeReceptionist(ReceptionistPatch(enabled = true))
        runCurrent()
        assertEquals(Receptionist(true, 15, true, spamToAssistant = true), r.state.shownReceptionist)
        assertFalse(r.state.canChangeReceptionist)
        // A second tap meanwhile isn't sent.
        r.ctl.changeReceptionist(ReceptionistPatch(answerAfterS = 18))
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(1, r.link.patches.size)
        assertEquals(Receptionist(true, 15, true, spamToAssistant = true), r.state.settings!!.receptionist)
        assertNull(r.state.sendingReceptionist)
        assertTrue(r.state.canChangeReceptionist)
    }

    @Test
    fun theReceptionistAfterA409IsSentAgainOnLinksNewest() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.elsewhere = { r.link.changeElsewhere { it.copy(mode = QuietHours.ON) } }
        assertTrue(r.ctl.applyReceptionist(ReceptionistPatch(enabled = true)))
        assertEquals(
            listOf(SettingsPatchRequest(0, receptionist = ReceptionistPatch(enabled = true)), SettingsPatchRequest(1, receptionist = ReceptionistPatch(enabled = true))),
            r.link.patches,
        )
        assertEquals(QuietHours.ON, r.state.settings!!.quietHours.mode)
        assertEquals(Receptionist(true, 15, true, spamToAssistant = true), r.state.settings!!.receptionist)
        assertNull(r.state.receptionistError)
    }

    @Test
    fun receptionistRefusalsShowInItsSection() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        // An empty change and a delay out of range are refused before sending.
        assertFalse(r.ctl.applyReceptionist(ReceptionistPatch()))
        assertEquals("Nothing changed.", r.state.receptionistError)
        assertFalse(r.ctl.applyReceptionist(ReceptionistPatch(answerAfterS = 25)))
        assertEquals("Link can't use that delay.", r.state.receptionistError)
        assertTrue(r.link.patches.isEmpty())
        // Link's own 422 says the same.
        r.link.nextPatch += ApiException(422, "invalid_field", field = "receptionist.answer_after_s")
        assertFalse(r.ctl.applyReceptionist(ReceptionistPatch(answerAfterS = 11)))
        assertEquals("Link can't use that delay.", r.state.receptionistError)
        r.link.nextPatch += IOException("no route")
        assertFalse(r.ctl.applyReceptionist(ReceptionistPatch(enabled = true)))
        assertEquals("Can't reach Link. Try again.", r.state.receptionistError)
        assertEquals(Receptionist(false, 15, true, spamToAssistant = true), r.state.shownReceptionist)
        assertNull(r.state.transcriptsError)
        r.ctl.dismissError()
        assertNull(r.state.receptionistError)
    }

    // ---- suspected spam to the assistant (contract 4.19) -----------------------------------------

    @Test
    fun theSpamSwitchSendsOnlyItsFieldAlsoWhileTheAssistantIsOff() = runTest {
        val r = Rig(this)
        r.link.settings = r.link.settings.copy(version = 4)
        r.ctl.refresh()
        runCurrent()
        // On by default, while the assistant itself is off.
        assertEquals(true, r.state.shownReceptionist!!.spamToAssistant)
        assertFalse(r.state.shownReceptionist!!.enabled)
        assertTrue(ReceptionistRules.spamSwitchShown(r.state.shownReceptionist!!))
        r.link.hold = CompletableDeferred()
        r.ctl.changeReceptionist(ReceptionistPatch(spamToAssistant = false))
        runCurrent()
        // It shows as made while it is sent, and nothing else can change meanwhile.
        assertEquals(false, r.state.shownReceptionist!!.spamToAssistant)
        assertEquals(true, r.state.settings!!.receptionist!!.spamToAssistant)
        assertEquals(ReceptionistPatch(spamToAssistant = false), r.state.sendingReceptionist)
        assertFalse(r.state.canChangeReceptionist)
        r.link.hold!!.complete(Unit)
        runCurrent()
        // Exactly the contract's request: the version and only the switch.
        assertEquals(
            LinkJson.parseToJsonElement(RepoFiles.fixture("settings_patch_spam_request.json")),
            LinkJson.encodeToJsonElement(SettingsPatchRequest.serializer(), r.link.patches.single()),
        )
        assertEquals(Receptionist(false, 15, true, spamToAssistant = false), r.state.settings!!.receptionist)
        assertNull(r.state.sendingReceptionist)
        assertNull(r.state.receptionistError)
        // The same value again sends nothing; on again sends only the switch.
        assertTrue(r.ctl.applyReceptionist(ReceptionistPatch(spamToAssistant = false)))
        assertEquals(1, r.link.patches.size)
        assertTrue(r.ctl.applyReceptionist(ReceptionistPatch(spamToAssistant = true)))
        assertEquals(SettingsPatchRequest(5, receptionist = ReceptionistPatch(spamToAssistant = true)), r.link.patches.last())
        assertEquals(true, r.state.settings!!.receptionist!!.spamToAssistant)
    }

    @Test
    fun theSpamSwitchThatLinkDidntTakeGoesBack() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.nextPatch += IOException("no route")
        assertFalse(r.ctl.applyReceptionist(ReceptionistPatch(spamToAssistant = false)))
        assertEquals("Can't reach Link. Try again.", r.state.receptionistError)
        assertEquals(true, r.state.shownReceptionist!!.spamToAssistant)
        assertNull(r.state.sendingReceptionist)
        // A 409 reads Link again and sends it once more on the newest version.
        r.link.elsewhere = { r.link.changeElsewhere { it.copy(mode = QuietHours.ON) } }
        assertTrue(r.ctl.applyReceptionist(ReceptionistPatch(spamToAssistant = false)))
        val off = ReceptionistPatch(spamToAssistant = false)
        // The one that didn't arrive, the one refused with 409, and the one on Link's newest.
        assertEquals(listOf(0L, 0L, 1L).map { SettingsPatchRequest(it, receptionist = off) }, r.link.patches)
        assertEquals(false, r.state.settings!!.receptionist!!.spamToAssistant)
        assertNull(r.state.receptionistError)
    }

    @Test
    fun anOlderLinkWithoutTheSpamSettingHidesTheSwitchAndIsNeverSentIt() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json").let { it.copy(receptionist = it.receptionist!!.copy(spamToAssistant = null)) }
        r.ctl.refresh()
        runCurrent()
        val shown = r.state.shownReceptionist!!
        assertNull(shown.spamToAssistant)
        assertFalse(ReceptionistRules.spamSwitchShown(shown))
        assertTrue(r.state.canChangeReceptionist)
        assertFalse(r.ctl.applyReceptionist(ReceptionistPatch(spamToAssistant = true)))
        assertTrue(r.link.patches.isEmpty())
        // The other switches still work, and never carry the field.
        assertTrue(r.ctl.applyReceptionist(ReceptionistPatch(duringQuietHours = true)))
        assertEquals(ReceptionistPatch(duringQuietHours = true), r.link.patches.single().receptionist)
        assertFalse("spam_to_assistant" in LinkJson.encodeToString(SettingsPatchRequest.serializer(), r.link.patches.single()))
    }

    /** A change on its way never shows the switch for a read without the setting (Link went back to an older version). */
    @Test
    fun aSpamChangeOnItsWayDoesntShowTheSwitchALinkWithoutItHides() {
        val withIt = fixture("settings_response.json")
        val without = withIt.copy(receptionist = withIt.receptionist!!.copy(spamToAssistant = null))
        val sending = ReceptionistPatch(spamToAssistant = true)
        val shown = SettingsState(settings = without, sendingReceptionist = sending).shownReceptionist!!
        assertNull(shown.spamToAssistant)
        assertFalse(ReceptionistRules.spamSwitchShown(shown))
        // With the setting, the change shows at once, as before.
        assertEquals(true, SettingsState(settings = withIt, sendingReceptionist = sending).shownReceptionist!!.spamToAssistant)
    }

    @Test
    fun anOlderLinkWithoutTheReceptionistHidesItsSection() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json").copy(receptionist = null)
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.available)
        assertNull(r.state.shownReceptionist)
        assertFalse(r.state.canChangeReceptionist)
        assertFalse(r.ctl.applyReceptionist(ReceptionistPatch(enabled = true)))
        assertTrue(r.link.patches.isEmpty())
        r.link.nextGet += ApiException(404, "not_found")
        r.ctl.refresh()
        runCurrent()
        assertNull(r.state.shownReceptionist)
    }

    /** Another phone turned it on: the push's reload shows it here. */
    @Test
    fun aReceptionistNoticeReloads() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.settings = r.link.settings.copy(version = 1, receptionist = Receptionist(true, 18, false))
        r.ctl.onEvent(1)
        runCurrent()
        assertEquals(Receptionist(true, 18, false), r.state.shownReceptionist)
    }

    @Test
    fun loadsAndKeepsTheLastAnswerWithoutLink() = runTest {
        val r = Rig(this)
        assertFalse(r.state.available)
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.available)
        assertEquals(0L, r.state.settings!!.version)
        assertFalse(r.state.quietNow)
        // No answer: the last one stays, and the screen says so.
        r.link.nextGet += IOException("no route")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.unreachable)
        assertTrue(r.state.available)
        assertEquals(0L, r.state.settings!!.version)
        // The next answer clears it.
        r.ctl.refresh()
        runCurrent()
        assertFalse(r.state.unreachable)
    }

    @Test
    fun anOlderLinkHidesQuietHours() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.nextGet += ApiException(404, "not_found")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.notFound)
        assertFalse(r.state.available)
        assertFalse(r.state.quietNow)
        assertNull(r.state.settings)
    }

    @Test
    fun activeQuietHoursShowTheMark() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.quietNow)
    }

    @Test
    fun aChangeSendsOnlyItsFieldWithTheVersion() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.ctl.apply(QuietHoursPatch(mode = QuietHours.ON)))
        assertEquals(SettingsPatchRequest(4, QuietHoursPatch(mode = QuietHours.ON)), r.link.patches.single())
        // Link's answer is the new GET body.
        assertEquals(5L, r.state.settings!!.version)
        assertEquals(QuietHours.ON, r.state.settings!!.quietHours.mode)
        assertNull(r.state.sending)

        assertTrue(r.ctl.apply(QuietHoursPatch(from = "23:15")))
        assertEquals(SettingsPatchRequest(5, QuietHoursPatch(from = "23:15")), r.link.patches.last())
        assertEquals(
            """{"version":5,"quiet_hours":{"from":"23:15"}}""",
            LinkJson.encodeToString(SettingsPatchRequest.serializer(), r.link.patches.last()),
        )
    }

    @Test
    fun whileSendingTheChoiceShowsAndTheControlsRest() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.hold = CompletableDeferred()
        r.ctl.change(QuietHoursPatch(mode = QuietHours.SCHEDULED))
        runCurrent()
        assertEquals(QuietHoursPatch(mode = QuietHours.SCHEDULED), r.state.sending)
        assertEquals(QuietHours.SCHEDULED, r.state.shown!!.mode)
        assertEquals(QuietHours.OFF, r.state.settings!!.quietHours.mode)
        assertFalse(r.state.canChange)
        // A second tap meanwhile isn't sent.
        r.ctl.change(QuietHoursPatch(mode = QuietHours.ON))
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(1, r.link.patches.size)
        assertEquals(QuietHours.SCHEDULED, r.state.settings!!.quietHours.mode)
        assertTrue(r.state.canChange)
    }

    @Test
    fun aTapDuringAReadShowsAtOnceAndIsSentOnce() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        // The screen opens; its read is slow.
        r.link.hold = CompletableDeferred()
        r.ctl.screenOpened()
        runCurrent()
        assertEquals(2, r.link.gets)
        // A tap on On shows at once, and the controls rest.
        r.ctl.change(QuietHoursPatch(mode = QuietHours.ON))
        assertEquals(QuietHoursPatch(mode = QuietHours.ON), r.state.sending)
        assertEquals(QuietHours.ON, r.state.shown!!.mode)
        assertFalse(r.state.canChange)
        // A second tap meanwhile isn't sent.
        r.ctl.change(QuietHoursPatch(mode = QuietHours.SCHEDULED))
        runCurrent()
        assertTrue(r.link.patches.isEmpty())
        assertEquals(QuietHoursPatch(mode = QuietHours.ON), r.state.sending)
        // The read ends: one PATCH, the first tap's.
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(listOf(SettingsPatchRequest(0, QuietHoursPatch(mode = QuietHours.ON))), r.link.patches)
        assertEquals(QuietHours.ON, r.state.settings!!.quietHours.mode)
        assertNull(r.state.sending)
        assertTrue(r.state.canChange)
    }

    @Test
    fun aTapWithoutAnAccountIsNotLeftOnItsWay() = runTest {
        val ctl = SettingsController(backgroundScope, { null })
        ctl.change(QuietHoursPatch(mode = QuietHours.ON))
        assertEquals(QuietHoursPatch(mode = QuietHours.ON), ctl.state.value.sending)
        runCurrent()
        assertNull(ctl.state.value.sending)
    }

    @Test
    fun aTapBeforeSignOutIsNotSent() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.hold = CompletableDeferred()
        r.ctl.refresh()
        runCurrent()
        r.ctl.change(QuietHoursPatch(mode = QuietHours.ON))
        r.ctl.clear()
        assertNull(r.state.sending)
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertTrue(r.link.patches.isEmpty())
        assertNull(r.state.sending)
    }

    @Test
    fun equalTimesAreRefusedHereAndNothingIsSent() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.refresh()
        runCurrent()
        assertFalse(r.ctl.apply(QuietHoursPatch(from = "07:00")))
        assertEquals("Start and end can't be the same.", r.state.error)
        assertTrue(r.link.patches.isEmpty())
        // Choosing what is already there sends nothing either.
        assertTrue(r.ctl.apply(QuietHoursPatch(mode = QuietHours.SCHEDULED)))
        assertTrue(r.link.patches.isEmpty())
        assertNull(r.state.error)
    }

    @Test
    fun aConflictReloadsAndAppliesTheOneChangeAgain() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.refresh()
        runCurrent()
        // The other phone moves the end meanwhile; this phone changes the start.
        r.link.elsewhere = { r.link.changeElsewhere { it.copy(until = "06:30") } }
        assertTrue(r.ctl.apply(QuietHoursPatch(from = "23:00")))
        assertEquals(
            listOf(SettingsPatchRequest(4, QuietHoursPatch(from = "23:00")), SettingsPatchRequest(5, QuietHoursPatch(from = "23:00"))),
            r.link.patches,
        )
        // Both changes stay.
        val q = r.state.settings!!.quietHours
        assertEquals("23:00" to "06:30", q.from to q.until)
        assertEquals(6L, r.state.settings!!.version)
        assertNull(r.state.error)
    }

    @Test
    fun aSecondConflictSaysChangedOnAnotherPhone() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        r.link.nextPatch += ApiException(409, "settings_changed")
        r.link.nextPatch += ApiException(409, "settings_changed")
        assertFalse(r.ctl.apply(QuietHoursPatch(mode = QuietHours.ON)))
        assertEquals(2, r.link.patches.size)
        assertEquals("Changed on another phone. Try again.", r.state.error)
        assertNull(r.state.sending)
        // Link's newest is shown for the next try.
        assertEquals(3, r.link.gets)
    }

    @Test
    fun aConflictThatMakesTheChangeInvalidIsNotSentAgain() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.refresh()
        runCurrent()
        // The other phone moved the end to the start this phone picks.
        r.link.elsewhere = { r.link.changeElsewhere { it.copy(until = "23:00") } }
        assertFalse(r.ctl.apply(QuietHoursPatch(from = "23:00")))
        assertEquals(1, r.link.patches.size)
        assertEquals("Start and end can't be the same.", r.state.error)
    }

    @Test
    fun refusalsAndFailuresShowAndKeepLinksValue() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.refresh()
        runCurrent()
        r.link.nextPatch += ApiException(422, "invalid_field", field = "quiet_hours.until")
        assertFalse(r.ctl.apply(QuietHoursPatch(until = "08:00")))
        assertEquals("That time can't be used.", r.state.error)
        assertEquals("07:00", r.state.shown!!.until)

        r.link.nextPatch += IOException("no route")
        assertFalse(r.ctl.apply(QuietHoursPatch(mode = QuietHours.OFF)))
        assertEquals("Can't reach Link. Try again.", r.state.error)
        assertEquals(QuietHours.SCHEDULED, r.state.shown!!.mode)

        r.link.nextPatch += ApiException(500, "internal")
        assertFalse(r.ctl.apply(QuietHoursPatch(mode = QuietHours.OFF)))
        assertEquals("Link didn't take the change. Try again.", r.state.error)

        // Opening the screen again starts clean.
        r.ctl.screenOpened()
        assertNull(r.state.error)
        runCurrent()

        r.link.nextPatch += ApiException(401, "unauthorized")
        assertFalse(r.ctl.apply(QuietHoursPatch(mode = QuietHours.OFF)))
        assertEquals(1, r.signedOut)
    }

    @Test
    fun theEventReloadsOnlyForAnotherVersion() = runTest {
        val r = Rig(this)
        r.ctl.refresh()
        runCurrent()
        assertEquals(1, r.link.gets)
        r.ctl.onEvent(0)
        runCurrent()
        assertEquals(1, r.link.gets)
        r.link.changeElsewhere { it.copy(mode = QuietHours.ON, active = true) }
        r.ctl.onEvent(1)
        runCurrent()
        assertEquals(2, r.link.gets)
        assertTrue(r.state.quietNow)
    }

    @Test
    fun manyTriggersAtOnceAreOneRead() = runTest {
        val r = Rig(this)
        r.link.hold = CompletableDeferred()
        r.ctl.refresh()
        runCurrent()
        // While that read waits: a push, the event, the screen. One more read covers them all.
        r.ctl.refresh()
        r.ctl.onEvent(3)
        r.ctl.screenOpened()
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertEquals(2, r.link.gets)
    }

    @Test
    fun readsAgainAtChangesAtWhileInFront() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.setForeground(true)
        runCurrent()
        assertEquals(1, r.link.gets)
        // 07:00 in Amsterdam: Link ends quiet hours and names the next start.
        r.link.settings = r.link.settings.copy(quietHours = r.link.settings.quietHours.copy(active = false, changesAt = "2033-05-18T20:30:00Z"))
        advanceTimeBy(10 * 60_000L)
        assertEquals(1, r.link.gets)
        advanceTimeBy(SettingsController.SLACK_MS + 1)
        assertEquals(2, r.link.gets)
        assertFalse(r.state.quietNow)
        // In the background, no timer runs; back in front, a read.
        r.ctl.setForeground(false)
        advanceTimeBy(24 * 3_600_000L)
        assertEquals(2, r.link.gets)
        r.ctl.setForeground(true)
        runCurrent()
        assertEquals(3, r.link.gets)
    }

    @Test
    fun aClockAheadOfLinksDoesNotReadInALoop() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.setForeground(true)
        runCurrent()
        // Link still says 07:00 after the timer fired: the next read waits.
        advanceTimeBy(10 * 60_000L + SettingsController.SLACK_MS + 1)
        assertEquals(2, r.link.gets)
        advanceTimeBy(SettingsController.RETRY_MS - 1_000)
        assertEquals(2, r.link.gets)
        advanceTimeBy(2_000)
        assertEquals(3, r.link.gets)
    }

    /** [wait] passes without a read, then one read. */
    private fun TestScope.readsAfter(r: Rig, wait: Long) {
        val before = r.link.gets
        advanceTimeBy(wait - 1)
        assertEquals("no read before $wait ms", before, r.link.gets)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("one read at $wait ms", before + 1, r.link.gets)
    }

    @Test
    fun aReadWithoutAnAnswerAtChangesAtIsTriedAgainLater() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.setForeground(true)
        runCurrent()
        // 07:00 in Amsterdam: Link has ended quiet hours, but can't be reached for a while.
        r.link.settings = r.link.settings.copy(quietHours = r.link.settings.quietHours.copy(active = false, changesAt = "2033-05-18T20:30:00Z"))
        r.link.nextGet += IOException("no route")
        r.link.nextGet += ApiException(503, "unavailable")
        repeat(4) { r.link.nextGet += IOException("no route") }
        advanceTimeBy(10 * 60_000L + SettingsController.SLACK_MS + 1)
        assertEquals(2, r.link.gets)
        assertTrue(r.state.unreachable)
        assertTrue(r.state.quietNow)
        // Again after 30 s, doubling up to 5 min, until Link answers.
        for (wait in listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L)) {
            readsAfter(r, wait)
            assertTrue(r.state.unreachable)
        }
        readsAfter(r, SettingsController.BACKOFF_MAX_MS)
        assertFalse(r.state.unreachable)
        assertFalse(r.state.quietNow)
        // An answer starts the waits over.
        r.link.nextGet += IOException("no route")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.unreachable)
        readsAfter(r, SettingsController.BACKOFF_MS)
        assertFalse(r.state.unreachable)
        // And the timer for the next change is back.
        val gets = r.link.gets
        advanceTimeBy(Instant.parse("2033-05-18T20:30:00Z").toEpochMilli() - r.clock() + SettingsController.SLACK_MS + 1)
        assertEquals(gets + 1, r.link.gets)
    }

    @Test
    fun aReadWithoutAnAnswerJustBeforeChangesAtKeepsTheReadAtChangesAt() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.setForeground(true)
        runCurrent()
        // Five seconds before 07:00 in Amsterdam, a push's read gets no answer.
        advanceTimeBy(10 * 60_000L - 5_000)
        r.link.nextGet += IOException("no route")
        r.ctl.refresh()
        runCurrent()
        assertEquals(2, r.link.gets)
        assertTrue(r.state.unreachable)
        // 07:00: Link ends quiet hours. The read at changes_at still comes, not 30 s later.
        r.link.settings = r.link.settings.copy(quietHours = r.link.settings.quietHours.copy(active = false, changesAt = "2033-05-18T20:30:00Z"))
        readsAfter(r, 5_000 + SettingsController.SLACK_MS)
        assertFalse(r.state.unreachable)
        assertFalse(r.state.quietNow)
        // Its answer drops the read again that the failure set.
        advanceTimeBy(SettingsController.BACKOFF_MAX_MS)
        assertEquals(3, r.link.gets)
        r.ctl.setForeground(false)
    }

    @Test
    fun comingBackJustBeforeChangesAtKeepsTheReadAtChangesAt() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.setForeground(true)
        runCurrent()
        r.ctl.setForeground(false)
        // Back in front five seconds before 07:00 in Amsterdam; that read gets no answer.
        advanceTimeBy(10 * 60_000L - 5_000)
        r.link.nextGet += IOException("no route")
        r.ctl.setForeground(true)
        runCurrent()
        assertEquals(2, r.link.gets)
        assertTrue(r.state.unreachable)
        // 07:00: the read at changes_at still comes, not 30 s later.
        r.link.settings = r.link.settings.copy(quietHours = r.link.settings.quietHours.copy(active = false, changesAt = "2033-05-18T20:30:00Z"))
        readsAfter(r, 5_000 + SettingsController.SLACK_MS)
        assertFalse(r.state.quietNow)
        r.ctl.setForeground(false)
    }

    @Test
    fun readsWithoutAnAnswerAreNotTriedAgainInTheBackground() = runTest {
        val r = Rig(this)
        r.link.settings = fixture("settings_response.json")
        r.ctl.setForeground(true)
        runCurrent()
        r.link.nextGet += IOException("no route")
        advanceTimeBy(10 * 60_000L + SettingsController.SLACK_MS + 1)
        assertEquals(2, r.link.gets)
        // The app goes away before the next try: none.
        r.ctl.setForeground(false)
        advanceTimeBy(24 * 3_600_000L)
        assertEquals(2, r.link.gets)
        // A push's read without an answer in the background starts none either.
        r.link.nextGet += IOException("no route")
        r.ctl.refresh()
        runCurrent()
        assertEquals(3, r.link.gets)
        advanceTimeBy(24 * 3_600_000L)
        assertEquals(3, r.link.gets)
    }

    @Test
    fun aReadWithoutAnAnswerInFrontIsTriedAgainWhateverTheMode() = runTest {
        // Off, in front: the other phone turns quiet hours on, and the event's read gets no answer.
        val r = Rig(this)
        r.ctl.setForeground(true)
        runCurrent()
        r.link.changeElsewhere { it.copy(mode = QuietHours.ON, active = true) }
        r.link.nextGet += IOException("no route")
        r.ctl.onEvent(1)
        runCurrent()
        assertEquals(2, r.link.gets)
        assertTrue(r.state.unreachable)
        assertFalse(r.state.quietNow)
        // Again after 30 s, doubling, until Link answers: then the mark shows.
        r.link.nextGet += ApiException(503, "unavailable")
        readsAfter(r, SettingsController.BACKOFF_MS)
        assertTrue(r.state.unreachable)
        readsAfter(r, 2 * SettingsController.BACKOFF_MS)
        assertFalse(r.state.unreachable)
        assertTrue(r.state.quietNow)
        // On has no changes_at: nothing more until the next trigger.
        advanceTimeBy(3_600_000L)
        assertEquals(4, r.link.gets)
        // On, a read without an answer is tried again too, from the first wait.
        r.link.nextGet += IOException("no route")
        r.ctl.refresh()
        runCurrent()
        assertTrue(r.state.unreachable)
        readsAfter(r, SettingsController.BACKOFF_MS)
        assertFalse(r.state.unreachable)
        r.ctl.setForeground(false)
    }

    @Test
    fun aPausedChangeStopsTheTryAgain() = runTest {
        // A change answered "paused" after a read without an answer: Link answered, so the
        // try that read set goes.
        val pausedChange = Rig(this)
        pausedChange.link.settings = fixture("settings_response.json")
        pausedChange.ctl.setForeground(true)
        runCurrent()
        pausedChange.link.nextGet += IOException("no route")
        pausedChange.ctl.refresh()
        runCurrent()
        assertTrue(pausedChange.state.unreachable)
        pausedChange.link.nextPatch += ApiException(403, "device_disabled")
        pausedChange.ctl.change(QuietHoursPatch(mode = QuietHours.ON))
        runCurrent()
        assertTrue(pausedChange.state.paused)
        assertEquals(1, pausedChange.link.patches.size)
        advanceTimeBy(SettingsController.BACKOFF_MAX_MS)
        assertEquals(2, pausedChange.link.gets)
        pausedChange.ctl.setForeground(false)
    }

    @Test
    fun aPausedPhoneOrAnOlderLinkIsNotAskedAgain() = runTest {
        // Link answered: a paused phone isn't asked again before changes_at, also when a read
        // without an answer had set a try.
        val paused = Rig(this)
        paused.link.settings = fixture("settings_response.json")
        paused.ctl.setForeground(true)
        runCurrent()
        paused.link.nextGet += IOException("no route")
        paused.ctl.refresh()
        runCurrent()
        assertTrue(paused.state.unreachable)
        paused.link.nextGet += ApiException(403, "device_disabled")
        paused.ctl.refresh()
        runCurrent()
        assertTrue(paused.state.paused)
        assertEquals(3, paused.link.gets)
        advanceTimeBy(Instant.parse("2033-05-18T05:00:00Z").toEpochMilli() - paused.clock() + SettingsController.SLACK_MS - 1)
        assertEquals(3, paused.link.gets)
        paused.ctl.setForeground(false)

        // An older Link (404) after a read without an answer: the try already set goes too.
        val older = Rig(this)
        older.ctl.setForeground(true)
        runCurrent()
        older.link.nextGet += IOException("no route")
        older.ctl.refresh()
        runCurrent()
        assertTrue(older.state.unreachable)
        older.link.nextGet += ApiException(404, "not_found")
        older.ctl.refresh()
        runCurrent()
        assertTrue(older.state.notFound)
        advanceTimeBy(3_600_000L)
        assertEquals(3, older.link.gets)
        older.ctl.setForeground(false)
    }

    @Test
    fun signOutDropsALateAnswer() = runTest {
        val r = Rig(this)
        r.link.hold = CompletableDeferred()
        r.ctl.refresh()
        runCurrent()
        r.ctl.clear()
        r.link.hold!!.complete(Unit)
        runCurrent()
        assertNull(r.state.settings)
        assertFalse(r.state.available)
    }
}
