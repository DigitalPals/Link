package nl.digitalpals.link.store

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nl.digitalpals.link.api.AiSettings
import nl.digitalpals.link.api.AiSettingsPatch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.BatteryCare
import nl.digitalpals.link.api.BatteryCarePatch
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.api.QuietHoursPatch
import nl.digitalpals.link.api.Receptionist
import nl.digitalpals.link.api.ReceptionistPatch
import nl.digitalpals.link.api.SettingsPatchRequest
import nl.digitalpals.link.api.SettingsResponse
import nl.digitalpals.link.api.Transcripts
import nl.digitalpals.link.api.TranscriptsPatch
import nl.digitalpals.link.domain.AiRules
import nl.digitalpals.link.domain.BatteryCareRules
import nl.digitalpals.link.domain.QuietHoursRules
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.Timestamps
import nl.digitalpals.link.domain.TranscriptRules

/** `/v1/settings` (docs/server-settings.md, sections A and B), behind an interface for tests. */
interface SettingsBackend {
    suspend fun get(): SettingsResponse
    suspend fun patch(request: SettingsPatchRequest): SettingsResponse
}

class ApiSettingsBackend(private val api: LinkApi) : SettingsBackend {
    override suspend fun get() = api.settings()
    override suspend fun patch(request: SettingsPatchRequest) = api.patchSettings(request)
}

/**
 * What Settings' Quiet hours row, its screen, the keypad's indicator, Settings › Gateway's
 * Battery care, and Settings' Transcripts switch and Assistant section show.
 */
data class SettingsState(
    /** Link's last answer; kept while Link can't be reached. */
    val settings: SettingsResponse? = null,
    /** 404: an older Link without GET /v1/settings. Everything about quiet hours hides. */
    val notFound: Boolean = false,
    /** The last read had no answer: the last one stays. */
    val unreachable: Boolean = false,
    /** 403 `device_disabled`. */
    val paused: Boolean = false,
    /** A change on its way: the controls are off and the choice shows as made. */
    val sending: QuietHoursPatch? = null,
    /** Why the last change wasn't made, shown on the screen until the next one. */
    val error: String? = null,
    /** A battery care change on its way: its controls are off and the choice shows as made. */
    val sendingCare: BatteryCarePatch? = null,
    /** Why the last battery care change wasn't made, shown in its section until the next one. */
    val careError: String? = null,
    /** A transcripts change on its way: the switch is off and shows the choice as made. */
    val sendingTranscripts: TranscriptsPatch? = null,
    /** Why the last transcripts change wasn't made, shown under the switch until the next one. */
    val transcriptsError: String? = null,
    /** An assistant change on its way: its controls are off and the choice shows as made. */
    val sendingReceptionist: ReceptionistPatch? = null,
    /** Why the last assistant change wasn't made, shown in its section until the next one. */
    val receptionistError: String? = null,
    /** A Link AI change on its way: its controls are off and the choice shows as made. */
    val sendingAi: AiSettingsPatch? = null,
    /** Why the last Link AI change wasn't made, shown on its page until the next one. */
    val aiError: String? = null,
) {
    /** Settings shows the Quiet hours row: Link answered, and has the endpoint. */
    val available: Boolean get() = settings != null && !notFound

    /** Quiet hours apply now (Link's word): the keypad shows its mark. */
    val quietNow: Boolean get() = !notFound && settings?.quietHours?.active == true

    /** Quiet hours as the screen shows them: Link's, with a change on its way already applied. */
    val shown: QuietHours?
        get() {
            val q = settings?.quietHours ?: return null
            val p = sending ?: return q
            return q.copy(mode = p.mode ?: q.mode, from = p.from ?: q.from, until = p.until ?: q.until)
        }

    /** The controls work: Link answered, and nothing is on its way. */
    val canChange: Boolean get() = settings != null && sending == null && !notFound && !paused

    /**
     * Battery care as Settings › Gateway shows it: Link's, with a change on its way already
     * applied; null (the section hides) while Link hasn't answered or sends no group.
     */
    val shownCare: BatteryCare?
        get() {
            if (notFound) return null
            val c = settings?.batteryCare ?: return null
            val p = sendingCare ?: return c
            return BatteryCare(p.enabled ?: c.enabled, p.limitPercent ?: c.limitPercent)
        }

    /** Battery care's controls work. */
    val canChangeCare: Boolean
        get() = settings?.batteryCare != null && sending == null && sendingCare == null && !notFound && !paused

    /**
     * Transcripts as Settings shows them: Link's, with a change on its way already applied;
     * null (the switch hides) while Link hasn't answered or sends no group.
     */
    val shownTranscripts: Transcripts?
        get() {
            if (notFound) return null
            val t = settings?.transcripts ?: return null
            val p = sendingTranscripts ?: return t
            return Transcripts(p.enabled ?: t.enabled)
        }

    /** The Transcripts switch works. */
    val canChangeTranscripts: Boolean
        get() = settings?.transcripts != null && sendingTranscripts == null && !notFound && !paused

    /**
     * The receptionist as Settings shows it: Link's, with a change on its way already applied;
     * null (the section hides) while Link hasn't answered or sends no group.
     */
    val shownReceptionist: Receptionist?
        get() {
            if (notFound) return null
            val r = settings?.receptionist ?: return null
            val p = sendingReceptionist ?: return r
            return r.copy(
                enabled = p.enabled ?: r.enabled,
                answerAfterS = p.answerAfterS ?: r.answerAfterS,
                duringQuietHours = p.duringQuietHours ?: r.duringQuietHours,
                voice = p.voice ?: r.voice,
                // Only while Link has the setting: a read without it (an older Link) hides the switch, sent or not.
                spamToAssistant = r.spamToAssistant?.let { p.spamToAssistant ?: it },
            )
        }

    /** The Assistant section's controls work. */
    val canChangeReceptionist: Boolean
        get() = settings?.receptionist != null && sendingReceptionist == null && !notFound && !paused

    /**
     * Link AI as its page shows it: Link's, with a change on its way already applied; null (the
     * controls hide) while Link hasn't answered or sends no `ai` group (an older Link).
     */
    val shownAi: AiSettings?
        get() {
            if (notFound) return null
            val a = settings?.ai ?: return null
            val p = sendingAi ?: return a
            return (AiRules.merge(a, p) as? AiRules.Merge.Ok)?.ai ?: a
        }

    /** Link AI's controls work. */
    val canChangeAi: Boolean
        get() = settings?.ai != null && sendingAi == null && !notFound && !paused
}

/** One change of the shared settings: a group and only the fields the person changed. */
sealed interface SettingsChange {
    data class Quiet(val patch: QuietHoursPatch) : SettingsChange

    data class Care(val patch: BatteryCarePatch) : SettingsChange

    data class Transcripts(val patch: TranscriptsPatch) : SettingsChange

    data class Receptionist(val patch: ReceptionistPatch) : SettingsChange

    data class Ai(val patch: AiSettingsPatch, val original: AiSettings?) : SettingsChange
}

/**
 * The shared settings on this phone (docs/server-settings.md, sections A and B). Reads on the
 * `settings` event when it names another version, on a foreground, when the Quiet hours
 * screen opens, on a `server.changed` push, on a stream reconnect, and at [QuietHours.changesAt]
 * (a one-shot timer while the app is in front; never in the background). A read without an
 * answer while the app is in front reads again after 30 s, doubling up to 5 min, so a lost
 * event or a failed read at that timer isn't left until the next trigger. Changes go one at
 * a time with only the field changed, checked with [QuietHoursRules], [BatteryCareRules], [TranscriptRules] or [ReceptionistRules] first; a `409` means
 * another phone changed the settings meanwhile: reload, apply the one change again, send it
 * once more. Runs on the main thread (the app's scope); [clock] is this phone's clock.
 */
class SettingsController(
    private val scope: CoroutineScope,
    private val backend: () -> SettingsBackend?,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The receptionist voices Link offers (GET /v1/assistant/voices), once read; empty: the app's own list. */
    private val voices: () -> List<String> = { emptyList() },
    private val onRetentionShortened: () -> Unit = {},
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(SettingsState())
    val state: StateFlow<SettingsState> = _state

    /** One read or change at a time, so each PATCH carries the newest version. */
    private val lock = Mutex()

    /** Bumped at sign-out: a late answer for the old account is dropped. */
    private var epoch = 0

    /** A read waits for [lock]: another trigger meanwhile is the same read. */
    private var readQueued = false
    private var foreground = false

    /** The read at [QuietHours.changesAt]. */
    private var timer: Job? = null

    /** The read again after one without an answer; a failure moves only this, never [timer]. */
    private var retry: Job? = null

    /** The changes_at the timer last fired for: Link not changing yet backs the next one off. */
    private var firedFor: Long? = null

    /** The wait before reading again after a read without an answer; back to the first on an answer. */
    private var backoff = BACKOFF_MS

    /** Foreground, a screen opening, a push, a stream reconnect: GET the settings. */
    fun refresh() {
        if (readQueued) return
        readQueued = true
        scope.launch {
            lock.withLock {
                readQueued = false
                load()
            }
        }
    }

    /** A `settings` event: reload unless this phone shows that version already. */
    fun onEvent(version: Long) {
        if (version != _state.value.settings?.version) refresh()
    }

    /** The app came to the front (read now, and time the next change) or went away (no timer). */
    fun setForeground(shown: Boolean) {
        if (shown == foreground) return
        foreground = shown
        if (shown) {
            // The last answer's changes_at, if still ahead, is timed again at once: a
            // foreground read that fails must not leave it unset.
            _state.value.settings?.quietHours?.let { q ->
                val at = Timestamps.parse(q.changesAt)?.toEpochMilli()
                if (at != null && at > clock()) schedule(q)
            }
            refresh()
        } else {
            stopTimers()
            backoff = BACKOFF_MS
        }
    }

    /** The Quiet hours screen opens: a fresh read, and the last change's error goes. */
    fun screenOpened() {
        _state.update { it.copy(error = null) }
        refresh()
    }

    fun dismissError() {
        _state.update { it.copy(error = null, careError = null, transcriptsError = null, receptionistError = null, aiError = null) }
    }

    /**
     * Applies [patch] in the background; the state says how it went. It shows as made from
     * the tap on, also while a read holds [lock]: the controls rest at once, and another tap
     * meanwhile isn't sent.
     */
    fun change(patch: QuietHoursPatch) {
        if (_state.value.sending != null) return
        _state.update { it.copy(sending = patch, error = null) }
        val mine = epoch
        scope.launch { apply(SettingsChange.Quiet(patch), mine) }
    }

    /** Battery care's [change]: Settings › Gateway's switch or level. */
    fun changeCare(patch: BatteryCarePatch) {
        if (_state.value.sendingCare != null) return
        _state.update { it.copy(sendingCare = patch, careError = null) }
        val mine = epoch
        scope.launch { apply(SettingsChange.Care(patch), mine) }
    }

    /** Settings' Transcripts switch: [change] for the transcripts group. */
    fun changeTranscripts(patch: TranscriptsPatch) {
        if (_state.value.sendingTranscripts != null) return
        _state.update { it.copy(sendingTranscripts = patch, transcriptsError = null) }
        val mine = epoch
        scope.launch { apply(SettingsChange.Transcripts(patch), mine) }
    }

    /** Settings' Assistant section: [change] for the receptionist group. */
    fun changeReceptionist(patch: ReceptionistPatch) {
        if (_state.value.sendingReceptionist != null) return
        _state.update { it.copy(sendingReceptionist = patch, receptionistError = null) }
        val mine = epoch
        scope.launch { apply(SettingsChange.Receptionist(patch), mine) }
    }

    /** The Link AI page: [change] for the `ai` group. */
    fun changeAi(patch: AiSettingsPatch) {
        if (_state.value.sendingAi != null) return
        _state.update { it.copy(sendingAi = patch, aiError = null) }
        val mine = epoch
        val change = SettingsChange.Ai(patch, _state.value.settings?.ai)
        scope.launch { apply(change, mine) }
    }

    /** Returns true when Link has the change (or there was nothing to change). */
    suspend fun apply(patch: QuietHoursPatch): Boolean = apply(SettingsChange.Quiet(patch), epoch)

    /** Returns true when Link has the battery care change (or there was nothing to change). */
    suspend fun applyCare(patch: BatteryCarePatch): Boolean = apply(SettingsChange.Care(patch), epoch)

    /** Returns true when Link has the transcripts change (or there was nothing to change). */
    suspend fun applyTranscripts(patch: TranscriptsPatch): Boolean = apply(SettingsChange.Transcripts(patch), epoch)

    /** Returns true when Link has the assistant change (or there was nothing to change). */
    suspend fun applyReceptionist(patch: ReceptionistPatch): Boolean = apply(SettingsChange.Receptionist(patch), epoch)

    /** Returns true when Link has the Link AI change (or there was nothing to change). */
    suspend fun applyAi(patch: AiSettingsPatch): Boolean = apply(SettingsChange.Ai(patch, _state.value.settings?.ai), epoch)

    /** [send] for the account of [mine]; however it ends, nothing shows as on its way after it. */
    private suspend fun apply(change: SettingsChange, mine: Int): Boolean = try {
        lock.withLock { mine == epoch && send(change, mine) }
    } finally {
        if (mine == epoch) _state.update { settled(it, change) }
    }

    /** [s] with [change] no longer on its way. */
    private fun settled(s: SettingsState, change: SettingsChange): SettingsState = when (change) {
        is SettingsChange.Quiet -> s.copy(sending = null)
        is SettingsChange.Care -> s.copy(sendingCare = null)
        is SettingsChange.Transcripts -> s.copy(sendingTranscripts = null)
        is SettingsChange.Receptionist -> s.copy(sendingReceptionist = null)
        is SettingsChange.Ai -> s.copy(sendingAi = null)
    }

    /** [s] with [change] on its way. */
    private fun sending(s: SettingsState, change: SettingsChange): SettingsState = when (change) {
        is SettingsChange.Quiet -> s.copy(sending = change.patch)
        is SettingsChange.Care -> s.copy(sendingCare = change.patch)
        is SettingsChange.Transcripts -> s.copy(sendingTranscripts = change.patch)
        is SettingsChange.Receptionist -> s.copy(sendingReceptionist = change.patch)
        is SettingsChange.Ai -> s.copy(sendingAi = change.patch)
    }

    /**
     * The request for [change] from [base], or the outcome without one: [Prepared.Skip] when
     * it changes nothing, [Prepared.Refused] when the rules refuse it.
     */
    private sealed interface Prepared {
        data class Send(val request: SettingsPatchRequest) : Prepared

        data object Skip : Prepared

        data class Refused(val error: String) : Prepared
    }

    private fun prepare(change: SettingsChange, base: SettingsResponse): Prepared = when (change) {
        is SettingsChange.Quiet -> {
            val stored = QuietHoursRules.group(base.quietHours)
            when (val m = QuietHoursRules.merge(stored, change.patch)) {
                is QuietHoursRules.Merge.Invalid -> Prepared.Refused(QuietHoursRules.refusal(m.problem))
                is QuietHoursRules.Merge.Ok ->
                    if (m.group == stored) Prepared.Skip else Prepared.Send(SettingsPatchRequest(base.version, quietHours = change.patch))
            }
        }
        is SettingsChange.Care -> {
            val stored = base.batteryCare
            if (stored == null) {
                // Link no longer sends the group (an older server after a rollback).
                Prepared.Refused(QuietHoursRules.NOT_TAKEN)
            } else {
                when (val m = BatteryCareRules.merge(stored, change.patch)) {
                    is BatteryCareRules.Merge.Invalid -> Prepared.Refused(BatteryCareRules.refusal(m.problem))
                    is BatteryCareRules.Merge.Ok ->
                        if (m.care == stored) Prepared.Skip else Prepared.Send(SettingsPatchRequest(base.version, batteryCare = change.patch))
                }
            }
        }
        is SettingsChange.Transcripts -> {
            val stored = base.transcripts
            if (stored == null) {
                // Link no longer sends the group (an older server after a rollback).
                Prepared.Refused(QuietHoursRules.NOT_TAKEN)
            } else {
                when (val m = TranscriptRules.merge(stored, change.patch)) {
                    is TranscriptRules.Merge.Invalid -> Prepared.Refused(TranscriptRules.refusal(m.field))
                    is TranscriptRules.Merge.Ok ->
                        if (m.transcripts == stored) Prepared.Skip else Prepared.Send(SettingsPatchRequest(base.version, transcripts = change.patch))
                }
            }
        }
        is SettingsChange.Receptionist -> {
            val stored = base.receptionist
            if (stored == null) {
                // Link no longer sends the group (an older server after a rollback).
                Prepared.Refused(QuietHoursRules.NOT_TAKEN)
            } else if (change.patch.spamToAssistant != null && !ReceptionistRules.spamSwitchShown(stored)) {
                // A Link that sends no spam_to_assistant refuses the field with 400 (contract 4.19).
                Prepared.Refused(QuietHoursRules.NOT_TAKEN)
            } else {
                when (val m = ReceptionistRules.merge(stored, change.patch, voices().ifEmpty { ReceptionistRules.VOICES })) {
                    is ReceptionistRules.Merge.Invalid -> Prepared.Refused(ReceptionistRules.refusal(m.field))
                    is ReceptionistRules.Merge.Ok ->
                        if (m.receptionist == stored) Prepared.Skip else Prepared.Send(SettingsPatchRequest(base.version, receptionist = change.patch))
                }
            }
        }
        is SettingsChange.Ai -> {
            val stored = base.ai
            if (stored == null) {
                // Link no longer sends the group (an older server after a rollback).
                Prepared.Refused(QuietHoursRules.NOT_TAKEN)
            } else if (change.original != null && AiRules.conflicts(change.original, stored, change.patch)) {
                Prepared.Refused(QuietHoursRules.CHANGED_ELSEWHERE)
            } else {
                when (val m = AiRules.merge(stored, change.patch)) {
                    is AiRules.Merge.Invalid -> Prepared.Refused(AiRules.refusal(m.field))
                    is AiRules.Merge.Ok ->
                        if (m.ai == stored) Prepared.Skip else Prepared.Send(SettingsPatchRequest(base.version, ai = change.patch))
                }
            }
        }
    }

    /** One change under [lock]. */
    private suspend fun send(change: SettingsChange, mine: Int): Boolean {
        val b = backend() ?: return false
        _state.update { clearError(it, change) }
        if (_state.value.settings == null && !load()) return fail(mine, change, readFailure())
        repeat(MAX_TRIES) { attempt ->
            val base = _state.value.settings ?: return fail(mine, change, readFailure())
            val request = when (val p = prepare(change, base)) {
                is Prepared.Refused -> return fail(mine, change, p.error)
                Prepared.Skip -> return done(mine, change)
                is Prepared.Send -> p.request
            }
            _state.update { sending(it, change) }
            try {
                val r = b.patch(request)
                if (mine == epoch) accept(r)
                return done(mine, change)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (mine != epoch) return false
                Log.w(TAG, "settings change refused: ${e.httpStatus} ${e.code}")
                if (e.httpStatus == 409) {
                    if (attempt + 1 >= MAX_TRIES) {
                        // Changed again meanwhile: show Link's newest, and say so.
                        load()
                        return fail(mine, change, QuietHoursRules.CHANGED_ELSEWHERE)
                    }
                    // Another phone was first: its settings, then this phone's one change again.
                    Log.i(TAG, "settings changed on the server; applying the change again")
                    if (!load()) return fail(mine, change, readFailure())
                    return@repeat
                }
                return fail(mine, change, changeFailure(e, base, change))
            } catch (e: Exception) {
                return fail(mine, change, QuietHoursRules.CANT_REACH)
            }
        }
        return fail(mine, change, QuietHoursRules.CHANGED_ELSEWHERE)
    }

    private fun clearError(s: SettingsState, change: SettingsChange): SettingsState = when (change) {
        is SettingsChange.Quiet -> s.copy(error = null)
        is SettingsChange.Care -> s.copy(careError = null)
        is SettingsChange.Transcripts -> s.copy(transcriptsError = null)
        is SettingsChange.Receptionist -> s.copy(receptionistError = null)
        is SettingsChange.Ai -> s.copy(aiError = null)
    }

    /** Sign-out: everything goes; late answers are dropped. */
    fun clear() {
        epoch++
        stopTimers()
        firedFor = null
        backoff = BACKOFF_MS
        _state.value = SettingsState()
    }

    /** GET under [lock]; true when Link answered with the settings. */
    private suspend fun load(): Boolean {
        val mine = epoch
        val b = backend() ?: return false
        return try {
            val r = b.get()
            if (mine == epoch) accept(r)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (mine == epoch) {
                when {
                    e.httpStatus == 401 -> onUnauthorized()
                    e.code == "device_disabled" -> {
                        // Link answered: reading again won't change that.
                        retry?.cancel()
                        retry = null
                        _state.update { it.copy(paused = true) }
                    }
                    e.httpStatus == 404 -> {
                        stopTimers()
                        _state.value = SettingsState(notFound = true)
                    }
                    else -> unanswered()
                }
            }
            false
        } catch (e: Exception) {
            if (mine == epoch) unanswered()
            false
        }
    }

    /**
     * A read without an answer (out of reach, or a server error): the last answer stays. In
     * front, that read may have been a `settings` event's or the one at [QuietHours.changesAt],
     * so read again after [backoff], doubling up to [BACKOFF_MAX_MS] until Link answers,
     * whatever the mode. Only that retry moves: the timer for [QuietHours.changesAt] stays set.
     * Never in the background.
     */
    private fun unanswered() {
        _state.update { it.copy(unreachable = true) }
        if (!foreground) return
        val wait = backoff
        backoff = minOf(backoff * 2, BACKOFF_MAX_MS)
        retry?.cancel()
        retry = scope.launch {
            delay(wait)
            refresh()
        }
    }

    private fun stopTimers() {
        timer?.cancel()
        timer = null
        retry?.cancel()
        retry = null
    }

    /** Link's answer; a change on its way (reloading after a 409) stays shown as made. */
    private fun accept(r: SettingsResponse) {
        val oldDays = _state.value.settings?.ai?.retentionDays
        val days = r.ai?.retentionDays
        backoff = BACKOFF_MS
        retry?.cancel()
        retry = null
        _state.update {
            SettingsState(
                settings = r,
                sending = it.sending,
                error = it.error,
                sendingCare = it.sendingCare,
                careError = it.careError,
                sendingTranscripts = it.sendingTranscripts,
                transcriptsError = it.transcriptsError,
                sendingReceptionist = it.sendingReceptionist,
                receptionistError = it.receptionistError,
                sendingAi = it.sendingAi,
                aiError = it.aiError,
            )
        }
        schedule(r.quietHours)
        if (oldDays != null && days != null && days < oldDays) onRetentionShortened()
    }

    /**
     * A read just after [QuietHours.changesAt], while the app is in front. When Link's answer
     * still names the instant the timer fired for (this phone's clock ahead of Link's), the
     * next read waits [RETRY_MS].
     */
    private fun schedule(q: QuietHours) {
        timer?.cancel()
        timer = null
        if (!foreground) return
        val at = Timestamps.parse(q.changesAt)?.toEpochMilli() ?: return
        var wait = at - clock() + SLACK_MS
        if (at == firedFor) wait = maxOf(wait, RETRY_MS)
        timer = scope.launch {
            delay(wait.coerceAtLeast(SLACK_MS))
            firedFor = at
            refresh()
        }
    }

    private fun done(mine: Int, change: SettingsChange): Boolean {
        if (mine == epoch) _state.update { settled(it, change) }
        return true
    }

    private fun fail(mine: Int, change: SettingsChange, error: String?): Boolean {
        if (mine == epoch) {
            _state.update {
                when (change) {
                    is SettingsChange.Quiet -> it.copy(sending = null, error = error)
                    is SettingsChange.Care -> it.copy(sendingCare = null, careError = error)
                    is SettingsChange.Transcripts -> it.copy(sendingTranscripts = null, transcriptsError = error)
                    is SettingsChange.Receptionist -> it.copy(sendingReceptionist = null, receptionistError = error)
                    is SettingsChange.Ai -> it.copy(sendingAi = null, aiError = error)
                }
            }
        }
        return false
    }

    /** What a read that didn't answer leaves on the screen. */
    private fun readFailure(): String? = when {
        _state.value.notFound -> null
        _state.value.paused -> QuietHoursRules.PAUSED
        else -> QuietHoursRules.CANT_REACH
    }

    private fun changeFailure(e: ApiException, base: SettingsResponse, change: SettingsChange): String? = when {
        e.httpStatus == 401 -> {
            onUnauthorized()
            null
        }
        e.code == "device_disabled" -> {
            // Link answered: reading again won't change that.
            retry?.cancel()
            retry = null
            _state.update { it.copy(paused = true) }
            QuietHoursRules.PAUSED
        }
        e.httpStatus == 404 -> {
            stopTimers()
            _state.value = SettingsState(notFound = true)
            null
        }
        e.httpStatus == 422 -> when (change) {
            is SettingsChange.Quiet -> QuietHoursRules.refusal(e.field, QuietHoursRules.group(base.quietHours), change.patch)
            is SettingsChange.Care -> BatteryCareRules.refusal(e.field)
            is SettingsChange.Transcripts -> TranscriptRules.refusal(e.field)
            is SettingsChange.Receptionist -> ReceptionistRules.refusal(e.field)
            is SettingsChange.Ai -> AiRules.refusal(e.field)
        }
        else -> QuietHoursRules.NOT_TAKEN
    }

    internal companion object {
        const val TAG = "LinkSettings"

        /** The first PATCH and the one after a 409's reload. */
        const val MAX_TRIES = 2

        /** After [QuietHours.changesAt], so Link's answer has changed. */
        const val SLACK_MS = 1_000L

        /** The timer fired and Link still said the same: try again this much later. */
        const val RETRY_MS = 30_000L

        /** A read without an answer: the first wait before the next one, doubled each time up to [BACKOFF_MAX_MS]. */
        const val BACKOFF_MS = 30_000L
        const val BACKOFF_MAX_MS = 5 * 60_000L
    }
}
