package nl.digitalpals.link.gateway.pairing

import android.content.res.Resources
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.TestEvidence
import nl.digitalpals.link.gateway.UpdatePhase
import nl.digitalpals.link.gateway.UpdateProblem
import nl.digitalpals.link.gateway.UpdateState
import nl.digitalpals.link.gateway.release
import nl.digitalpals.link.gateway.contract.Care
import nl.digitalpals.link.gateway.contract.ProtectedTexts
import nl.digitalpals.link.gateway.contract.Selection
import nl.digitalpals.link.gateway.contract.Signal

internal enum class Tone { ok, warn, err, neutral, primary }

/** Where a Fix action or a row lands in Recovery. */
internal enum class Focus { shizuku, control, phone, calls, texts, wifi, offline, sim, damaged, failing, unsaved, notifications, updates, power, spam, pixelControls }

internal enum class Act { startSetup, rootAccess, recovery, tryNow, offlineGuide, pairAgainGuide, openShizuku, allowShizuku, openWifi, ask, dismiss, allowUpdates, spamLabels, androidSettings }

internal class Action(val label: String, val act: Act, val icon: Int? = null, val focus: Focus? = null, val ask: Ask? = null)

internal class Chip(val tone: Tone, val icon: Int, val word: String)

internal class Summary(
    val tone: Tone,
    val icon: Int,
    val title: String,
    val text: String?,
    val meta: String? = null,
    val metaIcon: Int? = null,
    val actions: List<Action> = emptyList(),
)

/** One readiness or list row: a title, the first thing in the way, a state. */
internal class Line(
    val icon: Int,
    val title: String,
    val detail: String,
    val chip: Chip,
    val note: String? = null,
    val focus: Focus? = null,
)

/** A Recovery card. */
internal class Item(
    val focus: Focus,
    val tone: Tone,
    val icon: Int,
    val title: String,
    val text: String,
    val code: String? = null,
    val actions: List<Action> = emptyList(),
)

/** A row of Setup's step 4: either a state or an action. */
internal class Access(val icon: Int, val title: String, val text: String, val chip: Chip?, val action: Action?)

/** The first thing in the way of a route, as a short detail and a sentence. */
private class Cause(val detail: Int, val why: Int, val focus: Focus?, val arg: Int? = null)

/**
 * Turns gathered facts into exactly what the three places show (design
 * sections 3 to 6). Pure apart from reading fixed strings.
 */
internal class Dashboard(val facts: Facts, private val res: Resources, private val pkg: String = "") {
    private val f = facts
    private fun s(id: Int, vararg args: Any): String = res.getString(id, *args)

    /** Forget the code and the optional check when the screen leaves view. */
    fun without() = Dashboard(f.copy(comparison = null, test = TestEvidence.Checks()), res, pkg)

    fun time(wall: Long): String = DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(wall).atZone(ZoneId.systemDefault()))

    fun span(millis: Long): String {
        val seconds = ((millis.coerceAtLeast(0) + 999) / 1000).toInt()
        return if (seconds < 60) s(R.string.span_s, seconds) else s(R.string.span_min, seconds / 60)
    }

    private val streak get() = f.text.failingSince

    // ---- Mobile network -------------------------------------------------

    private val network: Cause? = when {
        f.locked -> Cause(R.string.d_locked, R.string.why_locked, null)
        !f.permissions.phone || f.evidence.network == Signal.needs_permission ->
            Cause(R.string.d_phone, R.string.why_phone, Focus.phone)
        f.saved == Saved.changed || f.evidence.selection == Selection.changed ->
            Cause(R.string.d_sim_changed, R.string.why_sim_changed, Focus.sim)
        f.evidence.selection == Selection.missing -> Cause(R.string.d_sim_missing, R.string.why_sim_missing, null)
        f.evidence.selection != Selection.matched -> Cause(R.string.d_not_checked, R.string.why_unchecked, null)
        f.evidence.network == Signal.ready -> null
        f.evidence.network == Signal.unavailable ->
            if (f.slot != null) Cause(R.string.d_no_service, R.string.why_service, null, f.slot)
            else Cause(R.string.d_no_service_plain, R.string.why_service, null)
        f.evidence.network == Signal.needs_unlock -> Cause(R.string.d_locked, R.string.why_locked, null)
        else -> Cause(R.string.d_not_checked, R.string.why_unchecked, null)
    }

    private fun detail(cause: Cause) = if (cause.arg != null) s(cause.detail, cause.arg) else s(cause.detail)

    fun networkLine(): Line {
        val cause = network
        val chip = when (cause?.detail) {
            null -> Chip(Tone.ok, R.drawable.ic_tick, s(R.string.chip_ready))
            R.string.d_locked -> Chip(Tone.warn, R.drawable.ic_lock, s(R.string.chip_unlock))
            R.string.d_phone -> Chip(Tone.warn, R.drawable.ic_key, s(R.string.chip_permission))
            R.string.d_not_checked -> Chip(Tone.neutral, R.drawable.ic_help, s(R.string.chip_not_checked))
            else -> Chip(Tone.err, R.drawable.ic_err, s(R.string.chip_unavailable))
        }
        val text = cause?.let(::detail) ?: f.slot?.let { s(R.string.d_in_service, it) } ?: s(R.string.d_in_service_plain)
        return Line(R.drawable.ic_cell, s(R.string.row_network), text, chip, focus = cause?.focus.takeIf(::listed))
    }

    // ---- Calling ----------------------------------------------------------

    /** States belonging to the root helper: name it root rather than Shizuku. */
    internal val rootHelper get() = f.helper.isRoot

    private fun helperCause(): Cause? = when (f.helper) {
        Helper.running, Helper.rootRunning, Helper.rootReady -> null
        Helper.starting -> Cause(R.string.d_root_starting, R.string.why_root_starting, null)
        Helper.notRunning -> Cause(R.string.d_shizuku, R.string.why_shizuku, Focus.shizuku)
        Helper.needsOk, Helper.refused -> Cause(R.string.d_shizuku_ok, R.string.why_shizuku_ok, Focus.shizuku)
        Helper.notResponding -> Cause(R.string.d_shizuku_stuck, R.string.why_shizuku_stuck, Focus.shizuku)
        Helper.rootFailed -> Cause(R.string.d_root, R.string.why_root, Focus.shizuku)
    }

    private fun callCause(): Cause {
        network?.let { return it }
        if (!f.permissions.calls) return Cause(R.string.d_call_permission, R.string.why_call_permission, Focus.calls)
        if (f.rootBlocked) return Cause(R.string.rs_root_blocked, R.string.rs_root_action, Focus.shizuku)
        helperCause()?.let { return it }
        if (f.control == false) return Cause(R.string.d_control, R.string.why_control, Focus.control)
        if (f.reachable) {
            if (f.evidence.audio == Signal.needs_permission) {
                return if (rootHelper) Cause(R.string.d_root, R.string.why_root, Focus.shizuku)
                else Cause(R.string.d_shizuku_ok, R.string.why_shizuku_ok, Focus.shizuku)
            }
            if (f.evidence.audio == Signal.unavailable) return Cause(R.string.d_audio, R.string.why_audio, null)
            if (f.evidence.incomingSip == Signal.unavailable) {
                return Cause(R.string.d_registration, R.string.why_registration, null)
            }
        }
        return Cause(R.string.d_waiting, R.string.why_waiting_calls, null)
    }

    private val connected get() = f.reachable && !f.locked && f.saved == Saved.paired &&
        f.wifi == Wifi.connected && network == null

    val callsReady get() = f.calls && connected && f.eligible.calls && f.permissions.calls &&
        f.helper.isRunning && !f.rootBlocked && f.control == true &&
        f.evidence.incomingSip == Signal.ready && f.evidence.audio == Signal.ready

    fun callingLine(): Line {
        val title = s(R.string.row_calling)
        if (!f.calls) {
            val text = when {
                !f.permissions.phone -> s(R.string.d_phone_first)
                !f.permissions.calls -> s(R.string.d_call_permission_first)
                else -> helperCause()?.let(::detail)
                    ?: s(if (rootHelper) R.string.d_calls_prepared_root else R.string.d_calls_prepared)
            }
            return Line(R.drawable.ic_call, title, text, Chip(Tone.neutral, R.drawable.ic_remove, s(R.string.chip_off)))
        }
        if (callsReady) {
            return if (f.inCall) {
                Line(R.drawable.ic_call, title, s(R.string.d_on_at_link, s(R.string.d_in_call)),
                    Chip(Tone.primary, R.drawable.ic_phone, s(R.string.chip_in_call)))
            } else {
                Line(R.drawable.ic_call, title, s(R.string.d_on_at_link, s(R.string.d_call_ready)),
                    Chip(Tone.ok, R.drawable.ic_tick, s(R.string.chip_ready)))
            }
        }
        val cause = callCause()
        val text = if (f.reachable) s(R.string.d_on_at_link, detail(cause)) else detail(cause)
        return Line(R.drawable.ic_call, title, text, Chip(Tone.warn, R.drawable.ic_pause, s(R.string.chip_paused)),
            focus = cause.focus.takeIf(::listed))
    }

    // ---- Texts --------------------------------------------------------------

    private fun textCause(): Cause {
        network?.let { return it }
        if (!f.permissions.texts || f.textAccess == Signal.needs_permission) {
            return Cause(R.string.d_text_permission, R.string.why_text_permission, Focus.texts)
        }
        if (f.textAccess == Signal.unavailable) return Cause(R.string.d_texts_unavailable, R.string.why_texts_unavailable, null)
        if (streak != null) return Cause(R.string.d_texts_failing, R.string.why_texts_failing, Focus.failing)
        return Cause(R.string.d_waiting, R.string.why_waiting_texts, null)
    }

    /** An open failing streak pauses texts even when the last report made them eligible. */
    val textsReady get() = f.texts && connected && f.eligible.sms && f.permissions.texts &&
        f.textAccess == Signal.ready && f.evidence.sms == Signal.ready && streak == null

    fun textsLine(): Line {
        val title = s(R.string.row_texts)
        if (!f.texts) {
            val text = when {
                !f.permissions.phone -> s(R.string.d_phone_first)
                !f.permissions.texts -> s(R.string.d_text_permission_first)
                else -> s(R.string.d_texts_prepared)
            }
            return Line(R.drawable.ic_sms, title, text, Chip(Tone.neutral, R.drawable.ic_remove, s(R.string.chip_off)))
        }
        if (textsReady) {
            val note = if (f.evidence.protectedTexts != ProtectedTexts.unrestricted) s(R.string.note_protected) else null
            return Line(R.drawable.ic_sms, title, s(R.string.d_on_at_link, s(R.string.d_texts_ready)),
                Chip(Tone.ok, R.drawable.ic_tick, s(R.string.chip_ready)), note)
        }
        val cause = textCause()
        val text = if (f.reachable) s(R.string.d_on_at_link, detail(cause)) else detail(cause)
        return Line(R.drawable.ic_sms, title, text, Chip(Tone.warn, R.drawable.ic_pause, s(R.string.chip_paused)),
            focus = cause.focus.takeIf(::listed))
    }

    /** Readiness rows show only once a pairing is in use. */
    val showsReadiness get() = f.holds && f.saved != Saved.pending

    // ---- Summary card ---------------------------------------------------------

    fun summary(): Summary {
        return when {
            f.saved == Saved.none -> Summary(Tone.neutral, R.drawable.ic_link, s(R.string.sum_setup_title),
                s(R.string.sum_setup_text), actions = listOf(Action(s(R.string.act_start_setup), Act.startSetup)))
            f.saved == Saved.pending -> Summary(Tone.neutral, R.drawable.ic_link, s(R.string.sum_setup_title),
                s(if (f.answered) R.string.sum_pending_text else R.string.sum_asking_text),
                actions = listOf(Action(s(R.string.act_start_setup), Act.startSetup)))
            f.damaged -> Summary(Tone.err, R.drawable.ic_link_off, s(R.string.sum_damaged_title),
                s(R.string.sum_damaged_text), actions = listOf(Action(s(R.string.act_open_recovery), Act.recovery, focus = Focus.damaged)))
            f.saved == Saved.changed -> Summary(Tone.err, R.drawable.ic_sim, s(R.string.sum_changed_title),
                s(R.string.sum_changed_text), actions = listOf(Action(s(R.string.act_open_recovery), Act.recovery, focus = Focus.sim)))
            f.offline -> Summary(Tone.err, R.drawable.ic_cloud_off, s(R.string.sum_offline_title),
                s(R.string.sum_offline_text),
                s(R.string.sum_retry, span(f.nextCheck)), R.drawable.ic_sync, listOf(
                    Action(s(R.string.act_try_now), Act.tryNow, R.drawable.ic_refresh),
                    Action(s(R.string.act_what_to_check), Act.offlineGuide)))
            f.locked -> Summary(Tone.warn, R.drawable.ic_lock, s(R.string.sum_locked_title), s(R.string.sum_locked_text))
            !f.calls && !f.texts -> Summary(Tone.neutral, R.drawable.ic_link, s(R.string.sum_paired_title), s(R.string.sum_paired_text))
            else -> routes()
        }
    }

    private fun routes(): Summary {
        val callsPaused = f.calls && !callsReady
        val textsPaused = f.texts && !textsReady
        val checked = f.reported?.let { s(R.string.sum_checked, time(it)) }
        if (!callsPaused && !textsPaused) {
            val (title, text) = when {
                f.calls && f.texts -> R.string.sum_ready_both to R.string.sum_ready_both_text
                f.texts -> R.string.sum_ready_texts to R.string.sum_ready_texts_text
                else -> R.string.sum_ready_calls to R.string.sum_ready_calls_text
            }
            return Summary(Tone.ok, R.drawable.ic_check, s(title), s(text), checked)
        }
        val fixCalls = Action(s(R.string.act_fix_calls), Act.recovery, R.drawable.ic_build, callCause().focus.takeIf(::listed))
        val fixTexts = Action(s(R.string.act_fix_texts), Act.recovery, R.drawable.ic_build, textCause().focus.takeIf(::listed))
        return when {
            callsPaused && textsPaused -> Summary(Tone.warn, R.drawable.ic_pause, s(R.string.sum_all_paused),
                s(callCause().why), actions = listOf(Action(s(R.string.act_see_fix), Act.recovery, R.drawable.ic_build,
                    callCause().focus.takeIf(::listed) ?: textCause().focus.takeIf(::listed))))
            callsPaused && f.texts -> Summary(Tone.warn, R.drawable.ic_pause, s(R.string.sum_calls_paused),
                s(R.string.sum_texts_keep, s(callCause().why)), actions = listOf(fixCalls))
            callsPaused -> Summary(Tone.warn, R.drawable.ic_pause, s(R.string.sum_only_calls_paused),
                s(callCause().why), actions = listOf(fixCalls))
            f.calls -> Summary(Tone.warn, R.drawable.ic_pause, s(R.string.sum_texts_paused),
                s(R.string.sum_calls_keep, s(textCause().why)), actions = listOf(fixTexts))
            else -> Summary(Tone.warn, R.drawable.ic_pause, s(R.string.sum_only_texts_paused),
                s(textCause().why), actions = listOf(fixTexts))
        }
    }

    // ---- This Pixel and Link ----------------------------------------------------

    private fun ok(word: Int? = null) = Chip(Tone.ok, R.drawable.ic_tick, word?.let(::s) ?: "")
    private fun warn() = Chip(Tone.warn, R.drawable.ic_warn, "")
    private fun err() = Chip(Tone.err, R.drawable.ic_err, "")
    private fun neutral() = Chip(Tone.neutral, R.drawable.ic_help, "")

    fun pixelLines(): List<Line> {
        val wifi = when (f.wifi) {
            Wifi.connected -> Line(R.drawable.ic_wifi, s(R.string.px_wifi), s(R.string.px_wifi_on), ok())
            Wifi.off -> Line(R.drawable.ic_wifi, s(R.string.px_wifi), s(R.string.px_wifi_off), warn(), focus = Focus.wifi.takeIf(::listed))
            Wifi.notHome -> Line(R.drawable.ic_wifi, s(R.string.px_wifi), s(R.string.px_wifi_home), warn(), focus = Focus.wifi.takeIf(::listed))
        }
        val link = when {
            f.saved == Saved.none -> Line(R.drawable.ic_dns, s(R.string.px_link), s(R.string.px_link_none), neutral())
            f.saved == Saved.pending -> Line(R.drawable.ic_dns, s(R.string.px_link),
                s(if (f.answered) R.string.px_link_pending else R.string.px_link_asking), neutral())
            f.broken -> Line(R.drawable.ic_dns, s(R.string.px_link), s(R.string.px_link_again), err(),
                focus = (if (f.damaged) Focus.damaged else Focus.sim).takeIf(::listed))
            f.offline -> Line(R.drawable.ic_dns, s(R.string.px_link),
                f.reported?.let { s(R.string.px_link_since, time(it)) } ?: s(R.string.px_link_never), err(),
                focus = Focus.offline.takeIf(::listed))
            f.locked -> Line(R.drawable.ic_dns, s(R.string.px_link), s(R.string.px_link_locked), neutral())
            else -> Line(R.drawable.ic_dns, s(R.string.px_link), s(R.string.px_link_ok), ok())
        }
        val sim = when {
            f.saved == Saved.none || f.saved == Saved.pending && f.slot == null ->
                Line(R.drawable.ic_sim, s(R.string.px_sim), s(R.string.px_sim_none), neutral())
            f.saved == Saved.changed || f.evidence.selection == Selection.changed ->
                Line(R.drawable.ic_sim, s(R.string.px_sim), s(R.string.px_sim_changed), err(), focus = Focus.sim.takeIf(::listed))
            f.evidence.selection == Selection.missing ->
                Line(R.drawable.ic_sim, s(R.string.px_sim), s(R.string.px_sim_missing), err())
            f.slot != null && !f.locked -> Line(R.drawable.ic_sim, s(R.string.px_sim), s(R.string.px_sim_on, f.slot), ok())
            else -> Line(R.drawable.ic_sim, s(R.string.px_sim), s(R.string.px_sim_unchecked), neutral(),
                focus = Focus.phone.takeIf { !f.permissions.phone && listed(it) })
        }
        val helper = when (f.helper) {
            Helper.running -> Line(R.drawable.ic_ext, s(R.string.px_shizuku), s(R.string.px_sh_running), ok())
            Helper.rootRunning -> Line(R.drawable.ic_ext, s(R.string.px_root), s(R.string.px_root_running), ok())
            Helper.rootReady -> Line(R.drawable.ic_ext, s(R.string.px_root), s(R.string.px_root_ready), ok())
            Helper.starting -> Line(R.drawable.ic_ext, s(R.string.px_root), s(R.string.px_root_starting), neutral())
            Helper.rootFailed -> Line(R.drawable.ic_ext, s(R.string.px_root), s(R.string.px_root_failed), err(), focus = Focus.shizuku.takeIf(::listed))
            Helper.notRunning -> Line(R.drawable.ic_ext, s(R.string.px_shizuku), s(R.string.px_sh_off), warn(), focus = Focus.shizuku.takeIf(::listed))
            Helper.needsOk -> Line(R.drawable.ic_ext, s(R.string.px_shizuku), s(R.string.px_sh_ok), warn(), focus = Focus.shizuku.takeIf(::listed))
            Helper.refused -> Line(R.drawable.ic_ext, s(R.string.px_shizuku), s(R.string.px_sh_refused), err(), focus = Focus.shizuku.takeIf(::listed))
            Helper.notResponding -> Line(R.drawable.ic_ext, s(R.string.px_shizuku), s(R.string.px_sh_stuck), err(), focus = Focus.shizuku.takeIf(::listed))
        }
        val start = if (f.recovery.automatic) Line(R.drawable.ic_restart, s(R.string.px_start), s(R.string.px_start_on), ok())
            else Line(R.drawable.ic_restart, s(R.string.px_start), s(R.string.px_start_off), warn())
        return listOfNotNull(wifi, link, sim, helper, start, powerLine(), standbyLine(), updatesLine(), spamLine(), careLine())
    }

    /** Spam labels: whether this Pixel reads them and Link takes them. Optional, so never a warning; off leads to Recovery. */
    private fun spamLine(): Line = when (f.spamLabels) {
        SpamAccess.on -> Line(R.drawable.ic_shield, s(R.string.px_spam), s(R.string.px_spam_on), ok())
        SpamAccess.off -> Line(R.drawable.ic_shield, s(R.string.px_spam), s(R.string.px_spam_off), neutral(),
            focus = Focus.spam.takeIf(::listed))
        SpamAccess.waiting -> Line(R.drawable.ic_shield, s(R.string.px_spam), s(R.string.px_spam_waiting), neutral())
        SpamAccess.linkOlder -> Line(R.drawable.ic_shield, s(R.string.px_spam), s(R.string.px_spam_link), neutral())
    }

    /**
     * Battery care in one line: on at its limit, off, or not available. The root helper runs only
     * with the call runtime, so with root but Calls off it says it needs Calls on.
     */
    private fun careLine(): Line {
        if (!f.phone.chargeLevels) return Line(R.drawable.ic_battery, s(R.string.px_care),
            s(R.string.compat_no_controls), neutral())
        val (detail, chip) = when (f.care.care) {
            Care.on -> s(R.string.px_care_on, f.care.limit ?: 0) to ok()
            Care.off -> s(R.string.px_care_off) to neutral()
            Care.unavailable ->
                if (f.recovery.rootAudio && f.requested?.calls != true) s(R.string.px_care_needs_calls) to neutral()
                else s(R.string.px_care_unavailable) to neutral()
        }
        return Line(R.drawable.ic_battery, s(R.string.px_care), detail, chip)
    }

    private fun degrees(reading: BatteryReading) = (reading.deciC / 10.0).roundToInt()

    /** Power, only with a warning or without a reading: a missing reading is never read as fine. */
    private fun powerLine(): Line? {
        val w = f.battery
        val last = w.last
        val alert = w.alert
        if (alert == null && !w.missing) return null
        val note = if (w.missing && last != null) s(R.string.px_power_missing) else null
        val focus = Focus.power.takeIf(::listed)
        return when {
            last == null -> Line(R.drawable.ic_battery, s(R.string.px_power), s(R.string.px_power_none), neutral())
            alert == PowerAlert.hot -> Line(R.drawable.ic_battery, s(R.string.px_power),
                s(R.string.px_power_hot, degrees(last)), err(), note, focus)
            alert == PowerAlert.unplugged -> Line(R.drawable.ic_battery, s(R.string.px_power),
                s(R.string.px_power_unplugged, last.percent), warn(), note, focus)
            alert == PowerAlert.draining -> Line(R.drawable.ic_battery, s(R.string.px_power),
                s(R.string.px_power_draining, last.percent), warn(), note, focus)
            else -> Line(R.drawable.ic_battery, s(R.string.px_power), s(R.string.px_power_none), neutral(),
                s(R.string.px_power_last, reading(last)))
        }
    }

    /** Stay awake while plugged in, only once the owner turned it on. */
    private fun standbyLine(): Line? {
        if (!f.recovery.standby) return null
        val (detail, chip) = when (f.standby) {
            StandbyState.awake -> R.string.wz_standby_awake to ok()
            StandbyState.unplugged -> R.string.wz_standby_unplugged to warn()
            StandbyState.hot -> R.string.wz_standby_hot to warn()
            StandbyState.unavailable -> R.string.wz_standby_unavailable to warn()
            StandbyState.unknown -> R.string.wz_standby_unknown to neutral()
            StandbyState.notPaired -> R.string.wz_standby_not_paired to neutral()
            StandbyState.off -> R.string.wz_standby_on to neutral()
        }
        return Line(R.drawable.ic_power, s(R.string.wz_standby_switch), s(detail), chip)
    }

    /** What the updater does now, in a few fixed words, and its chip. */
    private fun updates(u: UpdateState): Pair<String, Chip> {
        val name = u.phase.release?.versionName.orEmpty()
        return when (val p = u.phase) {
            UpdatePhase.Idle -> when {
                !u.automatic -> s(R.string.px_upd_test) to neutral()
                u.checkedMs == null -> s(R.string.px_upd_never) to neutral()
                u.reached == false -> s(R.string.px_upd_unreached, u.installedName, time(u.checkedMs ?: 0)) to neutral()
                else -> s(R.string.px_upd_current, u.installedName) to ok()
            }
            is UpdatePhase.Downloading -> s(R.string.px_upd_downloading, name,
                (p.done * 100 / p.release.sizeBytes).toInt().coerceIn(0, 100)) to neutral()
            is UpdatePhase.Ready -> s(R.string.px_upd_ready, name) to neutral()
            is UpdatePhase.NeedsPermission -> s(R.string.px_upd_allow, name) to warn()
            is UpdatePhase.Installing -> s(R.string.px_upd_installing, name) to neutral()
            is UpdatePhase.NeedsYou -> s(R.string.px_upd_needs_you, name) to warn()
            is UpdatePhase.Failed -> s(when (p.problem) {
                UpdateProblem.download -> R.string.px_upd_download
                UpdateProblem.damaged -> R.string.px_upd_damaged
                UpdateProblem.wrongApp -> R.string.px_upd_wrong_app
                UpdateProblem.signer -> R.string.px_upd_signer
                UpdateProblem.storage -> R.string.px_upd_storage
                UpdateProblem.installer -> R.string.px_upd_installer
            }, name) to warn()
        }
    }

    private fun updatesLine(): Line? {
        val u = f.update ?: return null
        val (detail, chip) = updates(u)
        return Line(R.drawable.ic_sync, s(R.string.px_updates), detail, chip, focus = Focus.updates.takeIf(::listed))
    }

    // ---- Recovery ---------------------------------------------------------------

    /** Keep this separate from route readiness. Calls and texts may both still work. */
    val pixelWarning = if (f.phone.unverifiedPixelAndroid) Item(Focus.pixelControls, Tone.warn, R.drawable.ic_warn,
        s(R.string.pixel_paused), s(R.string.pixel_unverified),
        actions = listOf(Action(s(R.string.pixel_review), Act.recovery, focus = Focus.pixelControls))) else null

    private fun askAction(ask: Ask) = if (ask in f.refused) Action(s(R.string.act_app_settings), Act.ask, ask = ask)
        else Action(s(R.string.act_allow), Act.ask, ask = ask)

    private val routesKnownOn get() = f.calls || f.texts

    /** A local save failure outlives the pairing and any later exchange with Link. */
    val needs: List<Item> by lazy {
        buildList {
            addAll(buildNeeds())
            addAll(powerNeeds())
            if (pixelWarning != null) {
                val backup = if (f.management.restoreBlocked) "\n\n" + s(R.string.pixel_backup) else ""
                add(Item(Focus.pixelControls, Tone.warn, R.drawable.ic_warn, s(R.string.pixel_manual),
                    s(R.string.pixel_checks) + backup,
                    actions = listOf(Action(s(R.string.pixel_open_settings), Act.androidSettings, R.drawable.ic_open))))
            }
            if (!f.locked) f.text.saveFailedAt?.let {
                add(Item(Focus.unsaved, Tone.warn, R.drawable.ic_warn, s(R.string.rec_unsaved_title),
                    s(R.string.rec_unsaved_text, time(it)), actions = listOf(Action(s(R.string.act_dismiss), Act.dismiss))))
            }
        }
    }

    private fun buildNeeds(): List<Item> {
        if (!f.holds || f.saved == Saved.pending || f.saved == Saved.locked) return emptyList()
        val items = mutableListOf<Item>()
        val guide = Action(s(R.string.act_guide), Act.pairAgainGuide)
        when {
            f.damaged -> items += Item(Focus.damaged, Tone.err, R.drawable.ic_link_off, s(R.string.sum_damaged_title),
                s(R.string.rec_damaged_text), actions = listOf(guide))
            f.saved == Saved.changed -> items += Item(Focus.sim, Tone.err, R.drawable.ic_sim, s(R.string.sum_changed_title),
                s(R.string.sum_changed_text), actions = listOf(guide))
            f.offline -> items += Item(Focus.offline, Tone.err, R.drawable.ic_cloud_off, s(R.string.rec_offline_title),
                f.reported?.let { s(R.string.rec_offline_text, time(it), span(f.nextCheck)) }
                    ?: s(R.string.rec_offline_never, span(f.nextCheck)),
                actions = listOf(Action(s(R.string.act_try_now), Act.tryNow, R.drawable.ic_refresh),
                    Action(s(R.string.act_what_to_check), Act.offlineGuide)))
        }
        if (f.broken) return items
        if (f.wifi != Wifi.connected) items += Item(Focus.wifi, Tone.warn, R.drawable.ic_wifi, s(R.string.rec_wifi_title),
            s(R.string.rec_wifi_text), actions = listOf(Action(s(R.string.act_open_wifi), Act.openWifi, R.drawable.ic_wifi)))
        if (routesKnownOn && !f.permissions.phone) items += Item(Focus.phone, Tone.warn, R.drawable.ic_phone,
            s(R.string.rec_phone_title), s(R.string.rec_phone_text), actions = listOf(askAction(Ask.phone)))
        if (f.calls) {
            if (!f.permissions.calls) items += Item(Focus.calls, Tone.warn, R.drawable.ic_call, s(R.string.rec_calls_title),
                s(R.string.rec_calls_text), actions = listOf(askAction(Ask.calls)))
            if (f.rootBlocked) items += Item(Focus.shizuku, Tone.warn, R.drawable.ic_ext, s(R.string.rs_root_blocked),
                s(R.string.rs_root_action), actions = listOf(Action(s(R.string.act_root_access), Act.rootAccess)))
            else when (f.helper) {
                Helper.running, Helper.rootRunning, Helper.rootReady, Helper.starting -> Unit
                Helper.rootFailed -> items += Item(Focus.shizuku, Tone.warn, R.drawable.ic_ext, s(R.string.rec_root_title),
                    s(R.string.rec_root_text), actions = listOf(Action(s(R.string.act_ask_again), Act.allowShizuku, R.drawable.ic_refresh)))
                Helper.notRunning -> items += Item(Focus.shizuku, Tone.warn, R.drawable.ic_ext, s(R.string.rec_shizuku_title),
                    s(R.string.rec_shizuku_text), actions = listOf(Action(s(R.string.act_open_shizuku), Act.openShizuku, R.drawable.ic_open)))
                Helper.needsOk -> items += Item(Focus.shizuku, Tone.warn, R.drawable.ic_ext, s(R.string.rec_shizuku_ok_title),
                    s(R.string.rec_shizuku_ok_text), actions = listOf(Action(s(R.string.act_allow), Act.allowShizuku)))
                Helper.refused -> items += Item(Focus.shizuku, Tone.warn, R.drawable.ic_ext, s(R.string.rec_shizuku_ok_title),
                    s(R.string.rec_shizuku_refused_text), actions = listOf(Action(s(R.string.act_open_shizuku), Act.openShizuku, R.drawable.ic_open)))
                Helper.notResponding -> items += Item(Focus.shizuku, Tone.warn, R.drawable.ic_ext, s(R.string.rec_shizuku_stuck_title),
                    s(R.string.rec_shizuku_stuck_text), actions = listOf(Action(s(R.string.act_open_shizuku), Act.openShizuku, R.drawable.ic_open)))
            }
            if (f.control == false) items += Item(Focus.control, Tone.warn, R.drawable.ic_key, s(R.string.rec_control_title),
                s(R.string.rec_control_text), s(R.string.cmd_control, pkg))
        }
        if (f.texts && !f.permissions.texts) items += Item(Focus.texts, Tone.warn, R.drawable.ic_sms, s(R.string.rec_texts_title),
            s(R.string.rec_texts_text), actions = listOf(askAction(Ask.texts)))
        val failing = streak
        if (f.texts && f.reachable && failing != null && f.elapsed - failing >= FAILING_MILLIS) {
            items += Item(Focus.failing, Tone.warn, R.drawable.ic_sms, s(R.string.rec_failing_title), s(R.string.rec_failing_text),
                actions = listOf(Action(s(R.string.act_try_now), Act.tryNow, R.drawable.ic_refresh)))
        }
        return items
    }

    /** Heat, power loss and drain, while a pairing is kept. Advice only: Gateway changes no charging setting. */
    private fun powerNeeds(): List<Item> {
        if (!f.holds || f.saved == Saved.pending) return emptyList()
        val stale = if (f.battery.missing) " " + s(R.string.rec_power_missing) else ""
        return f.battery.alerts.sorted().map {
            when (it) {
                PowerAlert.hot -> Item(Focus.power, Tone.err, R.drawable.ic_battery, s(R.string.rec_hot_title),
                    s(R.string.rec_hot_text) + stale)
                PowerAlert.unplugged -> Item(Focus.power, Tone.warn, R.drawable.ic_battery, s(R.string.rec_unplugged_title),
                    s(R.string.rec_unplugged_text) + stale)
                PowerAlert.draining -> Item(Focus.power, Tone.warn, R.drawable.ic_battery, s(R.string.rec_draining_title),
                    s(R.string.rec_draining_text) + stale)
            }
        }
    }

    val recommended: List<Item> by lazy {
        buildList {
            if (!f.permissions.notifications) add(Item(Focus.notifications, Tone.neutral, R.drawable.ic_bell,
                s(R.string.rec_notify_title), s(R.string.rec_notify_text), actions = listOf(askAction(Ask.notifications))))
            // Without it an update waits for the owner (contract README, "Updates").
            if (f.update?.automatic == true && !f.updatesAllowed) add(Item(Focus.updates, Tone.neutral, R.drawable.ic_sync,
                s(R.string.rec_updates_title), s(R.string.rec_updates_text), actions = listOf(Action(s(R.string.act_allow), Act.allowUpdates))))
            // Optional (contract README, "Suspected spam"): calls work the same without it.
            if (f.spamLabels == SpamAccess.off) add(Item(Focus.spam, Tone.neutral, R.drawable.ic_shield, s(R.string.rec_spam_title),
                s(R.string.rec_spam_text) + " " + s(R.string.rec_spam_restricted),
                actions = listOf(Action(s(R.string.act_spam_settings), Act.spamLabels, R.drawable.ic_open))))
        }
    }

    val badge get() = needs.size

    private fun listed(focus: Focus?) = focus != null && (needs + recommended).any { it.focus == focus }

    // ---- Setup ----------------------------------------------------------------------

    val wifiDone get() = f.wifi == Wifi.connected

    fun access(): List<Access> {
        fun allowed(ask: Ask, icon: Int, title: Int, text: String) = if (f.permissions.allowed(ask)) {
            Access(icon, s(title), text, Chip(Tone.ok, R.drawable.ic_tick, s(R.string.chip_allowed)), null)
        } else Access(icon, s(title), text, null, askAction(ask))
        val texts = f.slot?.let { s(R.string.acc_texts_text, it) } ?: s(R.string.acc_texts_plain)
        val open = Action(s(R.string.act_open), Act.openShizuku, R.drawable.ic_open)
        val helper = when (f.helper) {
            Helper.running, Helper.rootRunning -> Chip(Tone.ok, R.drawable.ic_tick, s(R.string.chip_running)) to null
            Helper.rootReady -> Chip(Tone.ok, R.drawable.ic_tick, s(R.string.chip_ready)) to null
            Helper.starting -> Chip(Tone.neutral, R.drawable.ic_help, s(R.string.chip_starting)) to null
            Helper.rootFailed -> Chip(Tone.err, R.drawable.ic_err, s(R.string.chip_root_failed)) to
                Action(s(R.string.act_ask_again), Act.allowShizuku)
            Helper.notRunning -> Chip(Tone.warn, R.drawable.ic_warn, s(R.string.px_sh_off)) to open
            Helper.needsOk -> Chip(Tone.warn, R.drawable.ic_warn, s(R.string.px_sh_ok)) to Action(s(R.string.act_allow), Act.allowShizuku)
            Helper.refused -> Chip(Tone.err, R.drawable.ic_err, s(R.string.px_sh_refused)) to open
            Helper.notResponding -> Chip(Tone.err, R.drawable.ic_err, s(R.string.px_sh_stuck)) to open
        }
        val control = when (f.control) {
            true -> Chip(Tone.ok, R.drawable.ic_tick, s(R.string.chip_set))
            false -> Chip(Tone.warn, R.drawable.ic_warn, s(R.string.chip_not_set))
            null -> Chip(Tone.neutral, R.drawable.ic_help, s(R.string.chip_not_checked))
        }
        return listOf(
            allowed(Ask.phone, R.drawable.ic_phone, R.string.acc_phone, s(R.string.acc_phone_text)),
            allowed(Ask.calls, R.drawable.ic_call, R.string.acc_calls, s(R.string.acc_calls_text)),
            allowed(Ask.texts, R.drawable.ic_sms, R.string.acc_texts, texts),
            allowed(Ask.notifications, R.drawable.ic_bell, R.string.acc_notify, s(R.string.acc_notify_text)),
            if (rootHelper) Access(R.drawable.ic_ext, s(R.string.acc_root), s(R.string.acc_root_text), helper.first, helper.second)
            else Access(R.drawable.ic_ext, s(R.string.acc_shizuku), s(R.string.acc_shizuku_text), helper.first, helper.second),
            Access(R.drawable.ic_key, s(R.string.acc_control), s(if (rootHelper) R.string.acc_control_text_root else R.string.acc_control_text), control, null),
        )
    }

    val accessDone get() = Ask.entries.all(f.permissions::allowed) && f.helper.isUsable && !f.rootBlocked && f.control != false

    // ---- Status report ----------------------------------------------------------------

    private fun signal(value: Signal) = s(when (value) {
        Signal.ready -> R.string.rv_ready
        Signal.unknown -> R.string.rv_not_checked
        Signal.unavailable -> R.string.rv_unavailable
        Signal.needs_permission -> R.string.rv_needs_permission
        Signal.needs_unlock -> R.string.rv_needs_unlock
    })

    private fun yes(value: Boolean) = s(if (value) R.string.rv_yes else R.string.rv_no)

    /** One reading in fixed words: on power or battery, Android's charge status, level and temperature. */
    private fun reading(last: BatteryReading): String {
        if (!last.plugged) return s(R.string.rv_power_battery, last.percent, degrees(last))
        val charge = s(when (last.status) {
            ChargeStatus.charging -> R.string.rv_charge_charging
            ChargeStatus.full -> R.string.rv_charge_full
            ChargeStatus.paused -> R.string.rv_charge_paused
            ChargeStatus.discharging -> R.string.rv_charge_discharging
            ChargeStatus.unknown -> R.string.rv_charge_unknown
        })
        return s(R.string.rv_power_plugged, charge, last.percent, degrees(last))
    }

    /** The battery as the watch last saw it, and its warnings. */
    private fun power(): String {
        val w = f.battery
        val last = w.last ?: return s(if (w.missing) R.string.rv_power_none else R.string.rv_not_checked)
        var value = reading(last)
        if (w.missing) value = s(R.string.rv_power_missing, value)
        if (w.alerts.isNotEmpty()) value = s(R.string.rv_power_alerts, value, w.alerts.sorted().joinToString(", ") {
            s(when (it) {
                PowerAlert.hot -> R.string.rv_alert_hot
                PowerAlert.unplugged -> R.string.rv_alert_unplugged
                PowerAlert.draining -> R.string.rv_alert_draining
            })
        })
        return value
    }

    /** Fixed labels and values from fixed lists, times and durations. Nothing else. */
    fun report(): String {
        val pairing = s(when {
            f.saved == Saved.locked || f.locked && f.saved != Saved.none -> R.string.rv_locked
            f.damaged -> R.string.rv_unreadable
            f.saved == Saved.none -> R.string.rv_none
            f.saved == Saved.pending -> if (f.answered) R.string.rv_pending else R.string.rv_asking
            f.saved == Saved.changed -> R.string.rv_changed
            else -> R.string.rv_paired
        })
        val wifi = s(when (f.wifi) {
            Wifi.connected -> R.string.rv_connected
            Wifi.off -> R.string.rv_wifi_off
            Wifi.notHome -> R.string.rv_wifi_home
        })
        val link = when {
            f.saved == Saved.none -> s(R.string.rv_none)
            f.reachable && f.reported != null -> s(R.string.rv_reached, span(f.now - f.reported))
            f.reported != null -> s(R.string.rv_since, time(f.reported))
            else -> s(R.string.rv_never)
        }
        val sim = s(when {
            f.saved == Saved.none -> R.string.rv_not_chosen
            f.saved == Saved.changed || f.evidence.selection == Selection.changed -> R.string.rv_sim_changed
            f.evidence.selection == Selection.missing -> R.string.rv_sim_missing
            f.evidence.selection == Selection.matched -> R.string.rv_sim_on
            else -> R.string.rv_not_checked
        })
        val net = if (f.locked) s(R.string.rv_needs_unlock) else if (!f.permissions.phone) s(R.string.rv_needs_permission)
            else signal(f.evidence.network)
        fun route(on: Boolean?, ready: Boolean, call: Boolean) = when (on) {
            null -> s(R.string.rv_unknown)
            true -> s(R.string.rv_on)
            false -> s(R.string.rv_off)
        } to s(when {
            on == false -> R.string.rv_route_off
            ready && call -> R.string.rv_in_call
            ready -> R.string.rv_ready
            else -> R.string.rv_paused
        })
        val held = f.holds && f.saved != Saved.pending
        fun on(value: Boolean?) = if (held) value else false
        val calls = route(on(f.requested?.calls), callsReady, f.inCall)
        val texts = route(on(f.requested?.sms), textsReady, false)
        val helperLabel = if (rootHelper) R.string.rp_root else R.string.rp_shizuku
        val helperState = s(when (f.helper) {
            Helper.running, Helper.rootRunning -> R.string.rv_running
            Helper.rootReady -> R.string.rv_ready
            Helper.starting -> R.string.rv_starting
            Helper.rootFailed -> R.string.rv_root_failed
            Helper.notRunning -> R.string.rv_not_running
            Helper.needsOk -> R.string.rv_needs_ok
            Helper.refused -> R.string.rv_refused
            Helper.notResponding -> R.string.rv_not_responding
        })
        val control = s(when (f.control) {
            true -> R.string.rv_set
            false -> R.string.rv_not_set
            null -> R.string.rv_not_checked
        })
        val failing = streak
        val last = f.text.lastExchanged
        val exchange = when {
            failing != null -> s(R.string.rv_failing, span(f.elapsed - failing))
            last != null -> s(R.string.rv_done, span(f.elapsed - last))
            else -> s(R.string.rv_not_tried)
        }
        val saving = f.text.saveFailedAt?.let { s(R.string.rv_failed_at, time(it)) } ?: s(R.string.rv_ok)
        val waiting = s(when (f.waiting) {
            false -> R.string.rv_nothing
            true -> R.string.rv_something
            null -> R.string.rv_cant_check
        })
        val protected = s(if (f.evidence.protectedTexts == ProtectedTexts.unrestricted) R.string.rv_unrestricted else R.string.rv_delayed)
        val access = if (!f.permissions.texts) s(R.string.rv_needs_permission) else signal(f.textAccess)
        val standby = s(if (!f.recovery.standby) R.string.rv_standby_off else when (f.standby) {
            StandbyState.awake -> R.string.rv_standby_awake
            StandbyState.unplugged -> R.string.rv_standby_unplugged
            StandbyState.hot -> R.string.rv_standby_hot
            StandbyState.unknown -> R.string.rv_standby_unknown
            StandbyState.notPaired -> R.string.rv_standby_not_paired
            StandbyState.unavailable -> R.string.rv_standby_unavailable
            StandbyState.off -> R.string.rv_standby_on
        })
        val report = listOf(
            s(R.string.rp_head, f.version, f.phone.android),
            s(R.string.rp_time, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(Instant.ofEpochMilli(f.now).atZone(ZoneId.systemDefault()))),
            s(R.string.rp_pairing, pairing),
            s(R.string.rp_wifi, wifi),
            s(R.string.rp_link, link),
            s(R.string.rp_sim, sim),
            s(R.string.rp_network, net),
            s(R.string.rp_calls, calls.first, calls.second),
            INDENT + s(R.string.rp_sip, signal(f.evidence.incomingSip)),
            INDENT + s(R.string.rp_audio, signal(f.evidence.audio)),
            INDENT + s(helperLabel, helperState),
            INDENT + s(R.string.rp_control, control),
            s(R.string.rp_texts, texts.first, texts.second),
            INDENT + s(R.string.rp_access, access),
            INDENT + s(R.string.rp_exchange, exchange),
            INDENT + s(R.string.rp_saving, saving),
            INDENT + s(R.string.rp_waiting, waiting),
            INDENT + s(R.string.rp_protected, protected),
            s(R.string.rp_permissions, yes(f.permissions.phone), yes(f.permissions.calls)),
            INDENT + s(R.string.rp_permissions_more, yes(f.permissions.texts), yes(f.permissions.notifications)),
            s(R.string.rp_power, power()),
            s(R.string.rp_standby, standby),
            s(R.string.rp_spam, s(when (f.spamLabels) {
                SpamAccess.on -> R.string.rv_spam_on
                SpamAccess.off -> R.string.rv_spam_off
                SpamAccess.waiting -> R.string.rv_spam_waiting
                SpamAccess.linkOlder -> R.string.rv_spam_link
            })),
            s(R.string.rp_next, span(f.nextCheck)),
        ) + listOfNotNull(f.update?.let { s(R.string.rp_updates, updates(it).first) })
        return report.joinToString("\n")
    }

    companion object {
        const val FAILING_MILLIS = 2 * 60_000L
        private const val INDENT = "  "
    }
}
