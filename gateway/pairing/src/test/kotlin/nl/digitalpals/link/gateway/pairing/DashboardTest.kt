package nl.digitalpals.link.gateway.pairing

import android.content.Context
import java.util.TimeZone
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.SmsOutcome
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.UpdatePhase
import nl.digitalpals.link.gateway.UpdateProblem
import nl.digitalpals.link.gateway.contract.Care
import nl.digitalpals.link.gateway.contract.ProtectedTexts
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Selection
import nl.digitalpals.link.gateway.contract.Signal
import nl.digitalpals.link.gateway.pairing.Fixtures.ELAPSED
import nl.digitalpals.link.gateway.pairing.Fixtures.both
import nl.digitalpals.link.gateway.pairing.Fixtures.offline
import nl.digitalpals.link.gateway.pairing.Fixtures.paired
import nl.digitalpals.link.gateway.pairing.Fixtures.release
import nl.digitalpals.link.gateway.pairing.Fixtures.setup
import nl.digitalpals.link.gateway.pairing.Fixtures.updates
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DashboardTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var zone: TimeZone
    private fun s(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun board(facts: Facts) = Dashboard(facts, context.resources, "nl.digitalpals.link.gateway")

    @Before fun clock() { zone = Fixtures.clock() }
    @After fun restore() = TimeZone.setDefault(zone)

    @Test fun onlyLinksOwnAnswerShowsTheCode() {
        assertFalse("the claim's answer was lost", answeredAfter(false, claimed = true, State.retry))
        assertTrue(answeredAfter(false, claimed = true, State.pending))
        assertTrue("a later check gets the answer", answeredAfter(false, claimed = false, State.pending))
        assertTrue("offline after answering", answeredAfter(true, claimed = false, State.retry))
        assertTrue(answeredAfter(true, claimed = false, State.needsUnlock))
        assertFalse("a new claim starts unanswered", answeredAfter(true, claimed = true, State.retry))
        for (state in listOf(State.empty, State.paired, State.rejected, State.changed, State.storageError)) {
            assertFalse(state.name, answeredAfter(true, claimed = false, state))
        }
        val asking = setup().copy(saved = Saved.pending, state = State.retry)
        assertEquals(s(R.string.sum_asking_text), board(asking).summary().text)
        assertEquals(s(R.string.sum_pending_text), board(asking.copy(answered = true)).summary().text)
        assertTrue(board(asking).report().contains("Pairing: ${s(R.string.rv_asking)}"))
        assertTrue(board(asking.copy(answered = true)).report().contains("Pairing: ${s(R.string.rv_pending)}"))
    }

    // ---- 3.1 Summary card: the first match wins -------------------------------

    @Test fun summaryCardTable() {
        fun summary(facts: Facts) = board(facts).summary()
        summary(setup()).let {
            assertEquals(Tone.neutral, it.tone)
            assertEquals(s(R.string.sum_setup_title), it.title)
            assertEquals(Act.startSetup, it.actions.single().act)
        }
        summary(paired().copy(state = State.storageError, saved = Saved.unreadable)).let {
            assertEquals(Tone.err, it.tone)
            assertEquals(s(R.string.sum_damaged_title), it.title)
            assertEquals(Focus.damaged, it.actions.single().focus)
        }
        summary(offline().copy(saved = Saved.changed)).let {
            assertEquals(Tone.err, it.tone)
            assertEquals(s(R.string.sum_changed_title), it.title)
        }
        summary(offline()).let {
            assertEquals(Tone.err, it.tone)
            assertEquals(s(R.string.sum_offline_title), it.title)
            assertEquals(s(R.string.sum_retry, "40 s"), it.meta)
            assertEquals(listOf(Act.tryNow, Act.offlineGuide), it.actions.map(Action::act))
        }
        summary(paired().copy(state = State.needsUnlock, saved = Saved.locked, unlocked = false)).let {
            assertEquals(Tone.warn, it.tone)
            assertEquals(s(R.string.sum_locked_title), it.title)
            assertTrue(it.actions.isEmpty())
        }
        summary(paired(Routes.OFF)).let {
            assertEquals(Tone.neutral, it.tone)
            assertEquals(s(R.string.sum_paired_title), it.title)
        }
        summary(paired()).let {
            assertEquals(Tone.ok, it.tone)
            assertEquals(s(R.string.sum_ready_both), it.title)
            assertEquals(s(R.string.sum_checked, "21:04"), it.meta)
        }
        assertEquals(s(R.string.sum_ready_texts), summary(paired(Routes(false, true))).title)
        assertEquals(s(R.string.sum_ready_calls), summary(paired(Routes(true, false))).title)
        summary(paired(eligible = Routes(false, true)).copy(helper = Helper.notRunning)).let {
            assertEquals(Tone.warn, it.tone)
            assertEquals(s(R.string.sum_calls_paused), it.title)
            assertEquals(s(R.string.sum_texts_keep, s(R.string.why_shizuku)), it.text)
            assertEquals(s(R.string.act_fix_calls), it.actions.single().label)
            assertEquals(Focus.shizuku, it.actions.single().focus)
        }
        summary(paired(eligible = Routes(true, false)).copy(permissions = Fixtures.all.copy(texts = false))).let {
            assertEquals(s(R.string.sum_texts_paused), it.title)
            assertEquals(Focus.texts, it.actions.single().focus)
        }
        summary(paired(eligible = Routes.OFF).copy(helper = Helper.notRunning)).let {
            assertEquals(s(R.string.sum_all_paused), it.title)
            assertEquals(s(R.string.act_see_fix), it.actions.single().label)
        }
    }

    // ---- 3.2 Readiness chips and the first thing in the way -----------------------

    @Test fun readinessChipsAndChains() {
        val ok = board(paired())
        assertEquals(s(R.string.d_in_service, 1), ok.networkLine().detail)
        assertEquals(s(R.string.d_on_at_link, s(R.string.d_call_ready)), ok.callingLine().detail)
        assertEquals(s(R.string.d_on_at_link, s(R.string.d_texts_ready)), ok.textsLine().detail)
        assertEquals(s(R.string.note_protected), ok.textsLine().note)
        assertNull(board(paired().copy(evidence = Fixtures.ready.copy(protectedTexts = ProtectedTexts.unrestricted))).textsLine().note)
        listOf(ok.networkLine(), ok.callingLine(), ok.textsLine()).forEach {
            assertEquals(Tone.ok, it.chip.tone)
            assertEquals(R.drawable.ic_tick, it.chip.icon)
        }
        board(paired().copy(inCall = true)).callingLine().chip.let {
            assertEquals(Tone.primary, it.tone)
            assertEquals(s(R.string.chip_in_call), it.word)
        }
        board(paired(Routes.OFF)).let {
            assertEquals(s(R.string.chip_off), it.callingLine().chip.word)
            assertEquals(s(R.string.d_calls_prepared), it.callingLine().detail)
            assertEquals(s(R.string.d_texts_prepared), it.textsLine().detail)
        }
        assertEquals(s(R.string.d_text_permission_first),
            board(paired(Routes.OFF).copy(permissions = Fixtures.all.copy(texts = false))).textsLine().detail)
        // Mobile network order: locked, phone access, SIM, service.
        fun network(facts: Facts) = board(facts).networkLine()
        network(paired().copy(state = State.needsUnlock, saved = Saved.locked, unlocked = false)).let {
            assertEquals(s(R.string.chip_unlock), it.chip.word)
            assertEquals(R.drawable.ic_lock, it.chip.icon)
        }
        network(paired().copy(permissions = Fixtures.all.copy(phone = false))).let {
            assertEquals(s(R.string.chip_permission), it.chip.word)
            assertEquals(R.drawable.ic_key, it.chip.icon)
        }
        assertEquals(s(R.string.d_sim_missing), network(paired().copy(evidence = Fixtures.ready.copy(selection = Selection.missing))).detail)
        assertEquals(s(R.string.d_sim_changed), network(paired().copy(evidence = Fixtures.ready.copy(selection = Selection.changed))).detail)
        network(paired().copy(evidence = Fixtures.ready.copy(network = Signal.unavailable))).let {
            assertEquals(s(R.string.chip_unavailable), it.chip.word)
            assertEquals(s(R.string.d_no_service, 1), it.detail)
        }
        network(paired().copy(evidence = Fixtures.ready.copy(network = Signal.unknown))).let {
            assertEquals(s(R.string.chip_not_checked), it.chip.word)
            assertEquals(R.drawable.ic_help, it.chip.icon)
        }
        // Calling order once the network is in service.
        fun calling(facts: Facts) = board(facts.copy(eligible = Routes(false, true))).callingLine().detail
        val on = { id: Int -> s(R.string.d_on_at_link, s(id)) }
        assertEquals(s(R.string.d_on_at_link, s(R.string.d_no_service, 1)),
            calling(paired().copy(evidence = Fixtures.ready.copy(network = Signal.unavailable))))
        assertEquals(on(R.string.d_call_permission), calling(paired().copy(permissions = Fixtures.all.copy(calls = false), helper = Helper.notRunning)))
        assertEquals(on(R.string.d_shizuku), calling(paired().copy(helper = Helper.notRunning, control = false)))
        assertEquals(on(R.string.d_shizuku_ok), calling(paired().copy(helper = Helper.needsOk)))
        assertEquals(on(R.string.d_shizuku_ok), calling(paired().copy(helper = Helper.refused)))
        assertEquals(on(R.string.d_control), calling(paired().copy(control = false)))
        assertEquals(on(R.string.d_audio), calling(paired().copy(evidence = Fixtures.ready.copy(audio = Signal.unavailable))))
        assertEquals(on(R.string.d_registration), calling(paired().copy(evidence = Fixtures.ready.copy(incomingSip = Signal.unavailable))))
        assertEquals(on(R.string.d_waiting), calling(paired()))
        // Off at Link, never registration or audio.
        assertEquals(s(R.string.d_calls_prepared),
            board(paired(Routes(false, true)).copy(evidence = Fixtures.ready.copy(audio = Signal.unavailable))).callingLine().detail)
        // Texts order.
        fun texts(facts: Facts) = board(facts.copy(eligible = Routes(true, false))).textsLine().detail
        assertEquals(on(R.string.d_text_permission), texts(paired().copy(permissions = Fixtures.all.copy(texts = false))))
        assertEquals(on(R.string.d_texts_unavailable), texts(paired().copy(textAccess = Signal.unavailable)))
        assertEquals(on(R.string.d_texts_failing), texts(paired().copy(text = TextLog(failingSince = ELAPSED - 1_000))))
        assertEquals(on(R.string.d_waiting), texts(paired()))
        // Offline: no “On at Link”, only what is known here.
        board(offline()).let {
            assertEquals(s(R.string.d_waiting), it.callingLine().detail)
            assertEquals(s(R.string.d_waiting), it.textsLine().detail)
            assertEquals(s(R.string.chip_paused), it.textsLine().chip.word)
            assertEquals(Tone.ok, it.networkLine().chip.tone)
        }
    }

    // ---- 3.3 Exchange outcomes, not a flag ---------------------------------------

    @Test fun onlyAnExchangedRunEndsAFailingStreak() {
        val health = TextHealth()
        health.record(SmsOutcome.failed, 1_000)
        health.record(SmsOutcome.failed, 2_000)
        assertEquals(1_000L, health.snapshot().failingSince)
        health.record(SmsOutcome.skipped, 3_000)
        assertEquals(1_000L, health.snapshot().failingSince)
        health.record(SmsOutcome.exchanged, 4_000)
        assertNull(health.snapshot().failingSince)
        assertEquals(4_000L, health.snapshot().lastExchanged)
        health.record(SmsOutcome.failed, 5_000)
        health.drop()
        assertNull(health.snapshot().failingSince)
        assertEquals(4_000L, health.snapshot().lastExchanged)
        health.record(SmsOutcome.failed, 6_000)
        health.reset()
        assertEquals(TextLog(), health.snapshot())
    }

    @Test fun alternatingFailedAndSkippedRunsShowTextsKeepFailing() {
        val health = TextHealth()
        var now = ELAPSED - Dashboard.FAILING_MILLIS
        while (now <= ELAPSED) {
            health.record(if ((now / 10_000) % 2 == 0L) SmsOutcome.failed else SmsOutcome.skipped, now)
            // Each skipped run is followed by a report that briefly makes texts eligible.
            now += 10_000
        }
        val facts = paired().copy(text = health.snapshot())
        val board = board(facts)
        assertEquals(s(R.string.chip_paused), board.textsLine().chip.word)
        assertTrue(board.needs.any { it.focus == Focus.failing && it.title == s(R.string.rec_failing_title) })
        assertEquals(1, board.badge)
        // Not yet two minutes, texts off at Link, or Link unreachable: no card.
        assertFalse(board(facts.copy(text = TextLog(failingSince = ELAPSED - 60_000))).needs.any { it.focus == Focus.failing })
        assertFalse(board(facts.copy(requested = Routes(true, false))).needs.any { it.focus == Focus.failing })
        assertFalse(board(facts.copy(state = State.retry)).needs.any { it.focus == Focus.failing })
        assertTrue(board.report().contains(s(R.string.rp_exchange, s(R.string.rv_failing, "2 min"))))
    }

    @Test fun aFailedSaveShowsUntilDismissedEvenAfterALaterSave() {
        val health = TextHealth()
        health.saveFailed(Fixtures.wall - 2 * 60_000)
        health.record(SmsOutcome.exchanged, ELAPSED)
        health.saveFailed(Fixtures.wall)
        val board = board(paired().copy(text = health.snapshot()))
        val item = board.needs.single { it.focus == Focus.unsaved }
        assertEquals(s(R.string.rec_unsaved_text, "21:02"), item.text)
        assertEquals(Act.dismiss, item.actions.single().act)
        assertTrue(board.report().contains(s(R.string.rp_saving, s(R.string.rv_failed_at, "21:02"))))
        health.reset()
        assertNotNull(health.snapshot().saveFailedAt)
        health.dismiss()
        assertTrue(board(paired().copy(text = health.snapshot())).needs.isEmpty())
    }

    // ---- 3.4 This Pixel and Link ----------------------------------------------------

    @Test fun pixelRows() {
        fun rows(facts: Facts) = board(facts).pixelLines().map { it.detail }
        assertEquals(listOf(s(R.string.px_wifi_on), s(R.string.px_link_ok), s(R.string.px_sim_on, 1), s(R.string.px_sh_running),
            s(R.string.px_start_off), s(R.string.px_spam_on), s(R.string.px_care_unavailable)), rows(paired()))
        // Battery care, last, in one line.
        assertEquals(s(R.string.px_care_on, 80), rows(paired().copy(care = CareState(Care.on, 80))).last())
        assertEquals("On · stops charging at 80%", rows(paired().copy(care = CareState(Care.on, 80))).last())
        assertEquals(s(R.string.px_care_off), rows(paired().copy(care = CareState(Care.off))).last())
        // With root but Calls off the root helper doesn't run, so battery care can't work: say why.
        val rooted = paired().copy(recovery = nl.digitalpals.link.gateway.RecoveryOptions(rootAudio = true))
        assertEquals(s(R.string.px_care_unavailable), rows(rooted).last())
        assertEquals("Not available: needs Calls on", rows(rooted.copy(requested = Routes(false, true))).last())
        assertEquals(s(R.string.px_care_needs_calls), rows(rooted.copy(requested = null)).last())
        assertEquals(s(R.string.px_care_unavailable), rows(paired(requested = Routes(false, true))).last())
        board(paired().copy(care = CareState(Care.on, 80))).pixelLines().last().let {
            assertEquals(s(R.string.px_care), it.title)
            assertEquals(Tone.ok, it.chip.tone)
        }
        // Start by itself: on keeps working while locked; off asks to keep the app open.
        assertEquals(s(R.string.px_start_on), rows(paired().copy(recovery = nl.digitalpals.link.gateway.RecoveryOptions(automatic = true)))[4])
        assertEquals(s(R.string.px_wifi_off), rows(paired().copy(wifi = Wifi.off))[0])
        assertEquals(s(R.string.px_wifi_home), rows(paired().copy(wifi = Wifi.notHome))[0])
        assertEquals(s(R.string.px_link_since, "20:51"), rows(offline())[1])
        assertEquals(s(R.string.px_link_again), rows(offline().copy(saved = Saved.changed))[1])
        assertEquals(s(R.string.px_sim_changed), rows(offline().copy(saved = Saved.changed))[2])
        assertEquals(s(R.string.px_sim_missing), rows(paired().copy(evidence = Fixtures.ready.copy(selection = Selection.missing)))[2])
        assertEquals(s(R.string.px_link_none), rows(setup())[1])
        assertEquals(s(R.string.px_sim_none), rows(setup())[2])
        assertEquals(listOf(Helper.notRunning to R.string.px_sh_off, Helper.needsOk to R.string.px_sh_ok,
            Helper.refused to R.string.px_sh_refused, Helper.notResponding to R.string.px_sh_stuck,
            Helper.rootRunning to R.string.px_root_running, Helper.rootReady to R.string.px_root_ready,
            Helper.starting to R.string.px_root_starting, Helper.rootFailed to R.string.px_root_failed).map { s(it.second) },
            listOf(Helper.notRunning, Helper.needsOk, Helper.refused, Helper.notResponding,
                Helper.rootRunning, Helper.rootReady, Helper.starting, Helper.rootFailed)
                .map { rows(paired().copy(helper = it))[3] })
        // Root states title the row Root; Shizuku states title it Shizuku.
        for (root in listOf(Helper.rootRunning, Helper.rootReady, Helper.starting, Helper.rootFailed)) {
            assertEquals(s(R.string.px_root), board(paired().copy(helper = root)).pixelLines()[3].title)
        }
        for (sh in listOf(Helper.running, Helper.notRunning, Helper.needsOk, Helper.refused, Helper.notResponding)) {
            assertEquals(s(R.string.px_shizuku), board(paired().copy(helper = sh)).pixelLines()[3].title)
        }
    }

    /** This Pixel's Updates row: what the updater does now, in fixed words, never the build's hash. */
    @Test fun updatesRow() {
        fun line(update: nl.digitalpals.link.gateway.UpdateState?, allowed: Boolean = true) =
            board(paired().copy(update = update, updatesAllowed = allowed)).pixelLines()
        // Before the updater has a state (the screen's first moment) the row is left out.
        assertEquals(7, line(null).size)
        line(updates()).let {
            assertEquals(8, it.size)
            assertEquals(s(R.string.px_updates), it[5].title)
            assertEquals("Up to date · 0.11.0", it[5].detail)
            assertEquals(Tone.ok, it[5].chip.tone)
            assertNull(it[5].focus)
        }
        fun row(phase: UpdatePhase) = line(updates(phase))[5]
        assertEquals("Not checked yet", line(updates().copy(checkedMs = null, reached = null))[5].detail)
        assertEquals("0.11.0 · Link didn’t answer at 21:00", line(updates().copy(reached = false))[5].detail)
        assertEquals(s(R.string.px_upd_test), line(updates().copy(automatic = false))[5].detail)
        assertEquals("Downloading 0.12.0 · 0%", row(UpdatePhase.Downloading(release, 0)).detail)
        assertEquals("Downloading 0.12.0 · 50%", row(UpdatePhase.Downloading(release, release.sizeBytes / 2)).detail)
        assertEquals("Downloading 0.12.0 · 100%", row(UpdatePhase.Downloading(release, release.sizeBytes)).detail)
        assertEquals(s(R.string.px_upd_ready, "0.12.0"), row(UpdatePhase.Ready(release)).detail)
        assertEquals(s(R.string.px_upd_installing, "0.12.0"), row(UpdatePhase.Installing(release)).detail)
        for (phase in listOf(UpdatePhase.Downloading(release, 1), UpdatePhase.Ready(release), UpdatePhase.Installing(release))) {
            assertEquals(Tone.neutral, row(phase).chip.tone)
        }
        // What waits for the owner, and each problem, is a warning naming the build.
        val warnings = mapOf(
            UpdatePhase.NeedsPermission(release) to R.string.px_upd_allow,
            UpdatePhase.NeedsYou(release) to R.string.px_upd_needs_you,
        ) + UpdateProblem.entries.associate { problem ->
            UpdatePhase.Failed(release, problem) to when (problem) {
                UpdateProblem.download -> R.string.px_upd_download
                UpdateProblem.damaged -> R.string.px_upd_damaged
                UpdateProblem.wrongApp -> R.string.px_upd_wrong_app
                UpdateProblem.signer -> R.string.px_upd_signer
                UpdateProblem.storage -> R.string.px_upd_storage
                UpdateProblem.installer -> R.string.px_upd_installer
            }
        }
        assertEquals(8, warnings.size)
        for ((phase, text) in warnings) {
            assertEquals(s(text, "0.12.0"), row(phase).detail)
            assertEquals(Tone.warn, row(phase).chip.tone)
        }
        assertEquals(warnings.size, warnings.values.map { s(it, "0.12.0") }.toSet().size)
        // Nothing shows the build's hash or size.
        for (phase in warnings.keys + UpdatePhase.Ready(release)) {
            val board = board(paired().copy(update = updates(phase)))
            val shown = board.report() + board.pixelLines().joinToString { it.detail }
            assertFalse(shown.contains(release.sha256.take(8)))
            assertFalse(shown.contains(release.sizeBytes.toString()))
        }
    }

    /** “Install unknown apps” is a recommendation in Recovery, never something that needs the owner now. */
    @Test fun allowUpdatesIsRecommended() {
        board(paired().copy(update = updates(), updatesAllowed = false)).let {
            assertTrue(it.needs.isEmpty())
            assertEquals(0, it.badge)
            it.recommended.single().let { item ->
                assertEquals(Focus.updates, item.focus)
                assertEquals(s(R.string.rec_updates_title), item.title)
                assertEquals(Act.allowUpdates, item.actions.single().act)
            }
            // The Updates row then leads there.
            assertEquals(Focus.updates, it.pixelLines()[5].focus)
        }
        // After notifications, when both are recommended.
        assertEquals(listOf(Focus.notifications, Focus.updates), board(paired().copy(update = updates(), updatesAllowed = false,
            permissions = Fixtures.all.copy(notifications = false))).recommended.map { it.focus })
        // Allowed already, a test build (updated by hand) or no updater yet: nothing to recommend.
        assertTrue(board(paired().copy(update = updates(), updatesAllowed = true)).recommended.isEmpty())
        assertTrue(board(paired().copy(update = updates().copy(automatic = false), updatesAllowed = false)).recommended.isEmpty())
        assertTrue(board(paired().copy(update = null, updatesAllowed = false)).recommended.isEmpty())
    }

    /** Spam labels are optional: a neutral line and a recommendation, never something that needs the owner now. */
    @Test fun spamLabelsAreRecommended() {
        fun spamLine(board: Dashboard) = board.pixelLines().single { it.title == s(R.string.px_spam) }
        board(paired().copy(spamLabels = SpamAccess.off)).let {
            assertTrue(it.needs.isEmpty())
            assertEquals(0, it.badge)
            it.recommended.single().let { item ->
                assertEquals(Focus.spam, item.focus)
                assertEquals(Tone.neutral, item.tone)
                assertEquals(s(R.string.rec_spam_title), item.title)
                // The hint for Android's restricted setting is part of the card.
                assertTrue(item.text.endsWith(s(R.string.rec_spam_restricted)))
                assertEquals(Act.spamLabels, item.actions.single().act)
                assertEquals("Open settings", item.actions.single().label)
            }
            spamLine(it).let { line ->
                assertEquals("Off · needs notification access", line.detail)
                assertEquals(Tone.neutral, line.chip.tone)
                assertEquals(Focus.spam, line.focus)
            }
            assertTrue(it.report().contains("\nSpam labels: needs notification access\n"))
        }
        board(paired()).let {
            assertTrue(it.recommended.isEmpty())
            spamLine(it).let { line ->
                assertEquals("On · reads Google Phone’s spam label", line.detail)
                assertEquals(Tone.ok, line.chip.tone)
                assertNull(line.focus)
            }
            assertTrue(it.report().contains("\nSpam labels: on\n"))
        }
        // Allowed, but not working: never “on”, and nothing to do in Recovery about it.
        for ((access, detail, report) in listOf(
            Triple(SpamAccess.waiting, "Allowed · Android hasn’t started it yet", "allowed, not started yet"),
            Triple(SpamAccess.linkOlder, "Allowed · Link doesn’t take spam labels yet", "allowed, Link doesn’t take them yet"),
        )) board(paired().copy(spamLabels = access)).let {
            assertTrue(it.needs.isEmpty())
            assertTrue(it.recommended.isEmpty())
            spamLine(it).let { line ->
                assertEquals(detail, line.detail)
                assertEquals(Tone.neutral, line.chip.tone)
                assertNull(line.focus)
            }
            assertTrue(it.report().contains("\nSpam labels: $report\n"))
        }
        // Last of the recommendations.
        assertEquals(listOf(Focus.notifications, Focus.updates, Focus.spam), board(paired().copy(update = updates(),
            updatesAllowed = false, permissions = Fixtures.all.copy(notifications = false), spamLabels = SpamAccess.off))
            .recommended.map { it.focus })
    }

    @Test fun rootHelperNeverShowsShizukuInDashboardOrReport() {
        val rootRunning = paired().copy(helper = Helper.rootRunning)
        assertTrue(board(rootRunning).callsReady)
        assertTrue(board(rootRunning).accessDone)
        assertEquals(s(R.string.px_root), board(rootRunning).pixelLines()[3].title)
        assertEquals(s(R.string.px_root_running), board(rootRunning).pixelLines()[3].detail)
        assertEquals(s(R.string.d_calls_prepared_root), board(rootRunning.copy(requested = Routes.OFF)).callingLine().detail)
        board(rootRunning).access().let { rows ->
            assertEquals(s(R.string.acc_root), rows[4].title)
            assertEquals(s(R.string.chip_running), rows[4].chip?.word)
            assertNull(rows[4].action)
            assertEquals(s(R.string.acc_control_text_root), rows[5].text)
        }
        assertTrue(board(rootRunning).report().contains("  Root: running"))
        assertFalse(board(rootRunning).report().contains("Shizuku"))

        val rootReady = paired(Routes.OFF).copy(helper = Helper.rootReady, control = null)
        assertTrue(board(rootReady).accessDone)
        assertFalse(board(paired().copy(helper = Helper.rootReady)).callsReady)
        assertEquals(s(R.string.px_root_ready), board(rootReady).pixelLines()[3].detail)
        assertEquals(s(R.string.d_calls_prepared_root), board(rootReady).callingLine().detail)
        assertEquals(s(R.string.chip_ready), board(rootReady).access()[4].chip?.word)
        assertTrue(board(rootReady).report().contains("  Root: ready"))
        assertFalse(board(rootReady).report().contains("Shizuku"))

        assertTrue(board(paired().copy(helper = Helper.starting)).report().contains("  Root: starting"))
        assertFalse(board(paired().copy(helper = Helper.starting)).report().contains("Shizuku"))
        assertTrue(board(paired().copy(helper = Helper.rootFailed)).report().contains("  Root: didn’t start the call helper"))
        assertFalse(board(paired().copy(helper = Helper.rootFailed)).report().contains("Shizuku"))
    }

    // ---- 5.1 Needs you now and Recommended --------------------------------------------

    @Test fun recoveryTable() {
        fun focus(facts: Facts) = board(facts).needs.map { it.focus }
        assertEquals(emptyList<Focus>(), focus(paired()))
        assertTrue(board(paired()).recommended.isEmpty())
        assertEquals(listOf(Focus.shizuku), focus(paired().copy(helper = Helper.notRunning)))
        assertEquals(emptyList<Focus>(), focus(paired(Routes(false, true)).copy(helper = Helper.notRunning)))
        board(paired().copy(helper = Helper.needsOk)).needs.single().let {
            assertEquals(s(R.string.rec_shizuku_ok_title), it.title)
            assertEquals(Act.allowShizuku, it.actions.single().act)
        }
        assertEquals(Act.openShizuku, board(paired().copy(helper = Helper.refused)).needs.single().actions.single().act)
        // Root that didn't start asks su again, never Shizuku; a root helper still starting needs nothing.
        board(paired().copy(helper = Helper.rootFailed)).needs.single().let {
            assertEquals(s(R.string.rec_root_title), it.title)
            assertEquals(Act.allowShizuku, it.actions.single().act)
            assertEquals(s(R.string.act_ask_again), it.actions.single().label)
        }
        assertEquals(emptyList<Focus>(), focus(paired().copy(helper = Helper.starting)))
        assertFalse(board(paired().copy(helper = Helper.starting)).callsReady)
        assertFalse(board(paired().copy(helper = Helper.rootFailed)).callsReady)
        board(paired().copy(control = false)).needs.single().let {
            assertEquals(Focus.control, it.focus)
            assertTrue(checkNotNull(it.code).contains("MANAGE_ONGOING_CALLS"))
            assertTrue(it.code!!.contains("add-or-remove-call-companion-app nl.digitalpals.link.gateway 1"))
        }
        assertEquals(listOf(Focus.calls), focus(paired().copy(permissions = Fixtures.all.copy(calls = false))))
        assertEquals(listOf(Focus.texts), focus(paired().copy(permissions = Fixtures.all.copy(texts = false))))
        assertEquals(emptyList<Focus>(), focus(paired(Routes(true, false)).copy(permissions = Fixtures.all.copy(texts = false))))
        board(paired().copy(permissions = Fixtures.all.copy(calls = false), refused = setOf(Ask.calls))).needs.single().let {
            assertEquals(s(R.string.act_app_settings), it.actions.single().label)
        }
        assertEquals(listOf(Focus.wifi), focus(paired().copy(wifi = Wifi.notHome)))
        assertEquals(listOf(Focus.offline), focus(offline()))
        assertEquals(listOf(Focus.sim), focus(offline().copy(saved = Saved.changed)))
        board(offline().copy(saved = Saved.changed)).needs.single().let {
            assertEquals(s(R.string.sum_changed_text), it.text)
            assertEquals(Act.pairAgainGuide, it.actions.single().act)
        }
        assertEquals(listOf(Focus.damaged), focus(paired().copy(state = State.storageError, saved = Saved.unreadable)))
        board(paired().copy(permissions = Fixtures.all.copy(notifications = false))).let {
            assertTrue(it.needs.isEmpty())
            assertEquals(0, it.badge)
            assertEquals(Focus.notifications, it.recommended.single().focus)
        }
        // Nothing before pairing, and the badge counts only what needs you now.
        assertTrue(board(setup()).needs.isEmpty())
        assertEquals(2, board(paired().copy(helper = Helper.notRunning, wifi = Wifi.off)).badge)
    }

    // ---- 4 Setup step 4 ------------------------------------------------------------------

    @Test fun accessRows() {
        val rows = board(paired().copy(permissions = Permissions(phone = true), helper = Helper.notRunning, control = null)).access()
        assertEquals(listOf(R.string.acc_phone, R.string.acc_calls, R.string.acc_texts, R.string.acc_notify, R.string.acc_shizuku,
            R.string.acc_control).map(::s), rows.map { it.title })
        assertEquals(s(R.string.chip_allowed), rows[0].chip?.word)
        assertEquals(s(R.string.act_allow), rows[1].action?.label)
        assertEquals(s(R.string.acc_texts_text, 1), rows[2].text)
        assertEquals(Act.openShizuku, rows[4].action?.act)
        assertEquals(s(R.string.px_sh_off), rows[4].chip?.word)
        assertNull(rows[5].action)
        assertEquals(s(R.string.chip_not_checked), rows[5].chip?.word)
        assertFalse(board(paired().copy(helper = Helper.notRunning)).accessDone)
        board(paired().copy(helper = Helper.rootFailed)).access()[4].let {
            assertEquals(s(R.string.acc_root), it.title)
            assertEquals(s(R.string.chip_root_failed), it.chip?.word)
            assertEquals(Act.allowShizuku, it.action?.act)
        }
        board(paired().copy(helper = Helper.starting)).let {
            assertEquals(s(R.string.chip_starting), it.access()[4].chip?.word)
            assertNull(it.access()[4].action)
            assertFalse(it.accessDone)
        }
        assertTrue(board(paired()).accessDone)
        assertTrue(board(paired().copy(control = null)).accessDone)
        assertFalse(board(paired().copy(control = false)).accessDone)
    }

    // ---- 5.3 Status report ------------------------------------------------------------------

    @Test fun reportMatchesTheDesign() {
        val facts = paired(eligible = Routes(false, true)).copy(
            helper = Helper.notRunning,
            control = null,
            evidence = Fixtures.ready.copy(incomingSip = Signal.unavailable, audio = Signal.unavailable),
            permissions = Fixtures.all.copy(notifications = false),
            reported = Fixtures.wall - 10_000,
        )
        assertEquals("""
            Link Gateway 0.5.0 (5), Android 17
            Report 2026-12-12 21:04
            Pairing: paired
            Home Wi-Fi: connected
            Link: reached 10 s ago
            SIM: selected SIM active
            Mobile network: ready
            Calls: on at Link, paused
              Incoming SIP: unavailable
              Call audio: unavailable
              Shizuku: not running
              Call control: not checked
            Texts: on at Link, ready
              Text access: ready
              Exchange with Link: done 2 s ago
              Saving here: ok
              Waiting for Link: nothing
              Protected texts: may be delayed
            Permissions: phone yes, calls yes,
              texts yes, notifications no
            Power: not checked
            Stay awake while plugged in: off
            Spam labels: on
            Next check: 10 s
        """.trimIndent(), board(facts).report())
        assertTrue(board(facts.copy(waiting = null)).report().contains("Waiting for Link: can’t check"))
        assertTrue(board(facts.copy(waiting = true)).report().contains("Waiting for Link: something"))
        assertTrue(board(setup()).report().contains("Pairing: not paired"))
        assertTrue(board(offline()).report().contains("Link: not reached since 20:51"))
        // The updater's line comes last, once it has a state.
        assertEquals("Updates: Up to date · 0.11.0", board(facts.copy(update = updates())).report().lines().last())
        assertEquals("Updates: 0.12.0 ready · confirm it in Android’s prompt",
            board(facts.copy(update = updates(UpdatePhase.NeedsYou(release)))).report().lines().last())
    }

    // ---- Privacy and wording ------------------------------------------------------------------

    @Test fun nothingPrivateReachesAnyText() {
        val inputs = listOf(paired(), offline(), setup(), paired().copy(saved = Saved.pending, comparison = Fixtures.CODE),
            paired().copy(text = TextLog(failingSince = 1, saveFailedAt = Fixtures.wall)),
            paired().copy(update = updates(UpdatePhase.Failed(release, UpdateProblem.signer)), updatesAllowed = false))
        for (facts in inputs) {
            val board = board(facts)
            val shown = buildList {
                add(board.report())
                board.summary().let { add(it.title); add(it.text.orEmpty()); add(it.meta.orEmpty()) }
                if (board.showsReadiness) listOf(board.networkLine(), board.callingLine(), board.textsLine()).forEach { add(it.detail) }
                board.pixelLines().forEach { add(it.detail) }
                (board.needs + board.recommended).forEach { add(it.title); add(it.text) }
                board.access().forEach { add(it.text) }
            }.joinToString("\n")
            for (secret in listOf(Fixtures.SUBSCRIPTION.toString(), Fixtures.NUMBER, Fixtures.MESSAGE, Fixtures.ADDRESS,
                Fixtures.INVITATION, Fixtures.CODE)) {
                assertFalse("$secret leaked", shown.contains(secret))
            }
        }
        assertEquals("Facts", paired().copy(comparison = Fixtures.CODE).toString())
    }

    /** The Link app has its Gateway screens: texts that send the owner there name the place. */
    @Test fun linkAppTextsPointToSettingsGateway() {
        for (id in listOf(R.string.link_declined, R.string.link_storage, R.string.pa_s2_where)) {
            assertTrue(context.getString(id), context.getString(id).contains("Settings › Gateway"))
        }
        assertEquals("In the Link app, open Settings › Gateway and add the gateway again, then type the new invitation here.",
            context.getString(R.string.link_declined))
        assertEquals("Keep it unlocked and try again. In the Link app, cancel or remove it in Settings › Gateway, then ask for a new invitation.",
            context.getString(R.string.link_storage))
        for (field in R.string::class.java.fields) {
            val text = context.getString(field.getInt(null))
            assertFalse("${field.name}: $text", text.contains("still to come") || text.contains("Until then"))
        }
    }

    @Test fun wordingNamesOnlyThePixelSimShizukuAndroidWifiAndLink() {
        val allowed = setOf("Link", "Gateway", "Pixel", "SIM", "SIMs", "eSIM", "Shizuku", "Android", "Wi-Fi", "Tailscale",
            // Acronyms and fixed labels, not names. Confirm is the Link app's button, Settings its place.
            "SIP", "VPN", "OK", "PIN", "Status", "Setup", "Recovery", "Confirm", "Settings",
            // The wizard's own steps (Setup › Root access), the Link app's Add gateway, Not my Pixel, Calls
            // and Texts, and the root managers with their Forever.
            "Root", "Start", "Add", "Not", "Calls", "Texts", "KernelSU", "APatch", "Forever",
            // Android's own setting that lets Link Gateway update itself.
            "Install",
            // Google Phone, whose spam label Link Gateway reads.
            "Google", "Phone",
            // Whombat over USB: the box this Pixel can serve, its USB link, Use root and Whombat's Connections.
            "Whombat", "USB", "Use", "Connections")
        val forbidden = Regex("(?i)\\b(sms|imsi|iccid|imei|msisdn|carrier|operator|ip address|router|modem|test(ing)?)\\b")
        // Link has no console for the owner any more: everything there happens in the Link app.
        // The one command left removes the Gateway as root, for when the Link app can't reach Link.
        val console = Regex("(?i)\\b(invite|compare|revoke|link-callsvc)\\b|\\bon link, run\\b")
        val fields = R.string::class.java.fields.filterNot { it.name.startsWith("cmd_") }
        assertTrue(fields.size > 100)
        assertEquals(setOf("cmd_control", "cmd_revoke"), R.string::class.java.fields.map { it.name }.filter { it.startsWith("cmd_") }.toSet())
        assertEquals("link-callsvc gateway revoke", context.getString(R.string.cmd_revoke))
        for (field in fields) {
            val text = context.getString(field.getInt(null))
            assertFalse("${field.name}: $text", forbidden.containsMatchIn(text))
            assertFalse("${field.name}: $text", console.containsMatchIn(text))
            // Capitalised words after the start of a sentence must be allowed names.
            text.split(Regex("(?<=[.:?!“·,—])\\s+|\\n|%\\d\\$[sd]\\s*")).forEach { sentence ->
                sentence.trim().split(Regex("[\\s(“”]+")).drop(1).forEach { word ->
                    val bare = word.trim(',', '.', ':', '?', '’', '”', ')', '…').removeSuffix("’s")
                    if (bare.firstOrNull()?.isUpperCase() == true) assertTrue("${field.name}: $bare", bare in allowed)
                }
            }
        }
    }
}
