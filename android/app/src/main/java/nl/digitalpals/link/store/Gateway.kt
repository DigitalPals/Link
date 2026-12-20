package nl.digitalpals.link.store

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Dated
import nl.digitalpals.link.api.GatewayCommand
import nl.digitalpals.link.api.GatewayCommands
import nl.digitalpals.link.api.GatewayInvitation
import nl.digitalpals.link.api.GatewayManagement
import nl.digitalpals.link.api.GatewayManagementChange
import nl.digitalpals.link.api.GatewayManagementRequest
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.GatewaySwitchesRequest
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.domain.GatewayRules
import nl.digitalpals.link.domain.GatewayRules.Act
import nl.digitalpals.link.domain.GatewayRules.Failure
import nl.digitalpals.link.domain.GatewayRemoteRules
import nl.digitalpals.link.domain.PixelManagementRules
import nl.digitalpals.link.domain.PixelManagementRules.Setting

/** The Gateway endpoints (contract 4.10), behind an interface for tests. */
interface GatewayBackend {
    suspend fun status(): Dated<GatewayStatus>
    suspend fun invite(): Dated<GatewayInvitation>
    suspend fun confirm(code: String): Dated<GatewayStatus>
    suspend fun switches(request: GatewaySwitchesRequest): Dated<GatewayStatus>
    suspend fun remove(): Dated<GatewayStatus>

    /** POST /v1/gateway/commands; a backend without remote control answers like an older Link. */
    suspend fun command(kind: String): GatewayCommand = throw ApiException(404, "not_found")

    /** PATCH /v1/gateway with only `management` (This Pixel); a backend without it answers like an older Link. */
    suspend fun management(request: GatewayManagementRequest): Dated<GatewayStatus> = throw ApiException(404, "not_found")
}

class ApiGatewayBackend(private val api: LinkApi) : GatewayBackend {
    override suspend fun status() = api.gateway()
    override suspend fun invite() = api.gatewayInvitation()
    override suspend fun confirm(code: String) = api.confirmGateway(code)
    override suspend fun switches(request: GatewaySwitchesRequest) = api.setGatewaySwitches(request)
    override suspend fun remove() = api.removeGateway()
    override suspend fun command(kind: String) = api.gatewayCommand(kind)
    override suspend fun management(request: GatewayManagementRequest) = api.setGatewayManagement(request)
}

/** What the Gateway page shows (design README section 2). */
enum class GatewayPage {
    LOADING,
    UNAVAILABLE,
    EMPTY,

    /** 403 `gateway_lan_only` on Add gateway. */
    NOT_AT_HOME,

    /** Add gateway, step 1, with the invitation this app made. */
    INVITATION,

    /** Step 1 without the text: the app was closed, or another phone made it. */
    INVITATION_OPEN,
    RAN_OUT,

    /** Step 2: Is this your Pixel? */
    CONFIRM,
    CLAIM_GONE,
    PAIRED,
    LEGACY,
    ;

    /** The Add gateway flow: ✕ instead of the back arrow. */
    val addFlow: Boolean get() = this == INVITATION || this == INVITATION_OPEN || this == RAN_OUT || this == CONFIRM || this == CLAIM_GONE

    /** The invitation or the claim's code is on screen: `FLAG_SECURE` and keep-screen-on. */
    val secure: Boolean get() = this == INVITATION || this == CONFIRM
}

/** Shown once over the state's page, until Close or New invitation. */
enum class GatewayOutcome { RAN_OUT, CLAIM_GONE }

/** A snackbar; Try again repeats [retry]. */
data class GatewayNotice(val id: Long, val text: String, val retry: Act? = null)

/**
 * Settings › Gateway on this phone. [invitation] lives only here, in memory: never in
 * saved state, a file, a log (its toString hides it), the clipboard or a share.
 */
data class GatewayState(
    /** Link's last answer. */
    val status: GatewayStatus? = null,
    /** This phone's clock at that answer. */
    val answeredAtMs: Long? = null,
    /** Link's clock minus this phone's, from the newest answer's `Date`. */
    val offsetMs: Long = 0,
    /** 404: an older Link without the Gateway endpoints. */
    val notFound: Boolean = false,
    /** The last read had no answer: the last one stays, greyed. */
    val unreachable: Boolean = false,
    /** 403 `device_disabled`. */
    val paused: Boolean = false,
    /** The invitation this app made, while Link still says `invited` with its deadline. */
    val invitation: GatewayInvitation? = null,
    /** Add gateway, Confirm, Remove or a cancel on its way: one at a time. */
    val busy: Act? = null,
    /** A switch's new place while its PATCH is on its way. */
    val pendingCalls: Boolean? = null,
    val pendingTexts: Boolean? = null,
    val outcome: GatewayOutcome? = null,
    /** 403 `gateway_lan_only`: the Pair at home card. */
    val pairAtHome: Boolean = false,
    /** A removal answered 503: Link is still tidying up. */
    val tidying: Boolean = false,
    /** The Remove gateway dialog is open. */
    val removeAsked: Boolean = false,
    val notice: GatewayNotice? = null,
    /** Remote control: the confirm sheet is open for this command (restart, reconnect). */
    val commandAsked: String? = null,
    /** Remote control: the POST is on its way. */
    val sendingCommand: String? = null,
    /** Remote control: why Link refused the last command, under the grid until the next one. */
    val commandRefusal: String? = null,
    /** This Pixel: the change to its settings on its way (one at a time). */
    val managing: Act? = null,
) {
    /** This Pixel's settings, while paired with a Link that keeps them; null hides the group. */
    val management: GatewayManagement? get() = status?.management?.takeIf { status.state == GatewayStatus.PAIRED }

    /** Age of the Pixel report, including time since the server answered. */
    fun pixelAge(nowMs: Long): Long? {
        val at = answeredAtMs ?: return null
        val pixel = status?.pixel ?: return null
        return pixel.ageS + (nowMs - at).coerceAtLeast(0) / 1000
    }

    /** This Pixel's switches and buttons work: Link answered, it keeps them, and no change is on its way. */
    val canManage: Boolean get() = canAct && management != null && managing == null

    /** A setting's place: its new one while it (or Restore) is on its way, else Link's. */
    fun managementOn(setting: Setting): Boolean = when (managing) {
        PixelManagementRules.act(setting, true) -> true
        PixelManagementRules.act(setting, false), Act.RESTORE -> false
        else -> management?.let { PixelManagementRules.saved(it, setting) } ?: false
    }

    /** The setting's change (or Restore turning it off) is on its way. */
    fun managementPending(setting: Setting): Boolean {
        val a = managing ?: return false
        if (a == Act.RESTORE) return management?.let { PixelManagementRules.saved(it, setting) } ?: false
        return a == PixelManagementRules.act(setting, true) || a == PixelManagementRules.act(setting, false)
    }

    /** The Pixel's last command (by any phone), from Link's newest answer. */
    val lastCommand: GatewayCommand? get() = status?.commands?.last

    /** A command is on its way or still runs: the grid waits. */
    val commandOpen: Boolean get() = sendingCommand != null || lastCommand?.open == true

    /** The grid's buttons work. */
    val canCommand: Boolean
        get() = canAct && status?.state == GatewayStatus.PAIRED && busy == null && !commandOpen && !status.commands?.supported.isNullOrEmpty()

    /** Buttons and switches work: Link answered, and this phone isn't paused. */
    val canAct: Boolean get() = status != null && !unreachable && !paused && !notFound

    /** The invitation's (or claim's) deadline, on Link's clock. */
    val deadline: String? get() = status?.invitationExpiresAt ?: invitation?.expiresAt

    fun secondsLeft(nowMs: Long): Long? = GatewayRules.secondsLeft(deadline, offsetMs, nowMs)

    /** Link's clock now. */
    fun serverNow(nowMs: Long): Instant = Instant.ofEpochMilli(nowMs + offsetMs)

    /** A switch's place: its pending one while it changes, else Link's. */
    fun switchOn(calls: Boolean): Boolean =
        (if (calls) pendingCalls else pendingTexts) ?: status?.switches?.let { if (calls) it.calls else it.sms } ?: false

    fun pending(calls: Boolean): Boolean = (if (calls) pendingCalls else pendingTexts) != null

    val page: GatewayPage
        get() = when {
            outcome == GatewayOutcome.RAN_OUT -> GatewayPage.RAN_OUT
            outcome == GatewayOutcome.CLAIM_GONE -> GatewayPage.CLAIM_GONE
            notFound -> GatewayPage.UNAVAILABLE
            status == null -> GatewayPage.LOADING
            else -> when (status.state) {
                GatewayStatus.EMPTY -> if (pairAtHome) GatewayPage.NOT_AT_HOME else GatewayPage.EMPTY
                GatewayStatus.INVITED -> if (invitation != null) GatewayPage.INVITATION else GatewayPage.INVITATION_OPEN
                GatewayStatus.CLAIMED -> GatewayPage.CONFIRM
                GatewayStatus.PAIRED -> GatewayPage.PAIRED
                GatewayStatus.LEGACY_TRIAL -> GatewayPage.LEGACY
                else -> GatewayPage.UNAVAILABLE
            }
        }

    /** Settings' line (README 3.1); null hides the row. */
    fun settingsLine(nowMs: Long, zone: java.time.ZoneId): GatewayRules.Line? = GatewayRules.settingsLine(
        status = status,
        notFound = notFound,
        unreachable = unreachable,
        paused = paused,
        secondsLeft = secondsLeft(nowMs),
        lastSeen = GatewayRules.lastSeenClock(status?.lastSeenAt, serverNow(nowMs), zone),
    )

    override fun toString(): String =
        "GatewayState(state=${status?.state}, page=$page, busy=$busy, invitation=${if (invitation != null) "held" else "none"})"
}

/**
 * Settings › Gateway (design `docs/design/gateway-settings`): reads Link once when
 * Settings opens and every 5 s while the Gateway page shows ([setVisible]), and
 * makes the owner's changes one at a time.
 *
 * - **Stale answers.** Every request takes a ticket. An answer is used only when no
 *   newer answer came first and no change started after its request; reads wait
 *   while a change is on its way.
 * - **One at a time.** Add gateway, Confirm, Remove and a cancel ignore taps while one
 *   runs; a switch ignores taps while its own PATCH runs, and sends only its field.
 * - **Cancel** (Close, Back, Not my Pixel) sends DELETE only while the last answer,
 *   under 5 s old, says `invited` or `claimed`; otherwise it reads first.
 * - **The invitation** stays in memory only, and goes on a claim, at expiry
 *   (Link no longer says `invited` with its deadline) or on cancel.
 *
 * Runs on the main thread (the app's scope); [clock] is this phone's clock.
 */
class GatewayController(
    private val scope: CoroutineScope,
    private val backend: () -> GatewayBackend?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(GatewayState())
    val state: StateFlow<GatewayState> = _state

    private class Ticket(val n: Long, val epoch: Int)

    private var seq = 0L
    private var applied = 0L
    private var barrier = 0L
    private var epoch = 0
    private var inFlight = 0
    private var visible = false
    private var pollJob: Job? = null
    private var noticeIds = 0L

    /** Settings opened, Check again: read Link once. */
    fun refresh() {
        scope.launch { read() }
    }

    /** The Gateway page shows (and the app is in front): read now and every 5 s; stop when it goes. */
    fun setVisible(shown: Boolean) {
        if (shown == visible) return
        visible = shown
        pollJob?.cancel()
        pollJob = null
        // The page's sheets and dialog go with it: a leftover would come back, or take another page's dismiss.
        if (!shown) update { it.copy(commandAsked = null, commandRefusal = null, removeAsked = false) }
        if (shown) {
            pollJob = scope.launch {
                while (true) {
                    read()
                    delay(nextPollMs())
                }
            }
        }
    }

    /** Every 5 s; around the invitation's deadline, just after it, so “ran out” shows at 0:00. */
    internal fun nextPollMs(): Long {
        val s = _state.value
        val st = s.status?.state
        if (st != GatewayStatus.INVITED && st != GatewayStatus.CLAIMED) return GatewayRules.POLL_MS
        val deadline = s.deadline?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return GatewayRules.POLL_MS
        val msLeft = deadline.toEpochMilli() - (clock() + s.offsetMs)
        return when {
            msLeft <= 0 -> 1_000L
            msLeft < GatewayRules.POLL_MS -> msLeft + 250
            else -> GatewayRules.POLL_MS
        }
    }

    // ---- the owner's changes -------------------------------------------------------------------

    /** Add gateway, New invitation, Try again: POST /v1/gateway/invitation. */
    fun add() {
        val s = _state.value
        if (s.busy != null || !s.canAct) return
        update { it.copy(busy = Act.ADD) }
        mutate(Act.ADD) { b, ticket ->
            val r = b.invite()
            val now = clock()
            if (current(ticket)) {
                applied = ticket.n
                update { cur ->
                    val base = cur.status ?: return@update cur
                    cur.copy(
                        status = base.copy(state = GatewayStatus.INVITED, invitationExpiresAt = r.value.expiresAt, claim = null, pixel = null),
                        answeredAtMs = now,
                        offsetMs = if (r.date != null) GatewayRules.clockOffsetMs(r.date, now) else cur.offsetMs,
                        invitation = r.value,
                        outcome = null,
                        pairAtHome = false,
                        unreachable = false,
                        paused = false,
                    )
                }
            }
        }
    }

    /** Confirm: POST /v1/gateway/confirmation with exactly the claim's code shown. */
    fun confirm() {
        val s = _state.value
        val code = s.status?.claim?.code ?: return
        if (s.busy != null || !s.canAct || s.status?.state != GatewayStatus.CLAIMED) return
        update { it.copy(busy = Act.CONFIRM) }
        mutate(Act.CONFIRM) { b, ticket ->
            val r = b.confirm(code)
            accept(ticket, r, byUs = true) { it.copy(pairAtHome = false) }
            if (r.value.state == GatewayStatus.PAIRED) notice(GatewayRules.PAIRED_NOTICE)
        }
    }

    /**
     * Close (✕), Back, Cancel and Not my Pixel in Add gateway: DELETE, but only while the
     * last answer, under 5 s old, says `invited` or `claimed`; else read first and decide on
     * that. Not my Pixel ends on the claim-gone screen.
     */
    fun cancel(notMine: Boolean = false) {
        val s = _state.value
        if (s.busy != null) return
        val st = s.status?.state
        if (st != GatewayStatus.INVITED && st != GatewayStatus.CLAIMED) {
            update { it.copy(invitation = null) }
            return
        }
        update { it.copy(busy = Act.CANCEL) }
        mutate(Act.CANCEL) { b, first ->
            var ticket = first
            if (!fresh(_state.value)) {
                accept(ticket, b.status())
                if (!fresh(_state.value)) return@mutate
                ticket = nextTicket()
            }
            val r = b.remove()
            accept(ticket, r, byUs = true) {
                it.copy(invitation = null, pairAtHome = false, outcome = if (notMine) GatewayOutcome.CLAIM_GONE else it.outcome)
            }
            notice(GatewayRules.CANCELLED_NOTICE)
        }
    }

    /** A switch: PATCH with only its own field. */
    fun setSwitch(calls: Boolean, on: Boolean) {
        val s = _state.value
        if (!s.canAct || s.status?.state != GatewayStatus.PAIRED || s.pending(calls)) return
        update { if (calls) it.copy(pendingCalls = on) else it.copy(pendingTexts = on) }
        val act = when {
            calls && on -> Act.CALLS_ON
            calls -> Act.CALLS_OFF
            on -> Act.TEXTS_ON
            else -> Act.TEXTS_OFF
        }
        mutate(
            act,
            done = { update { if (calls) it.copy(pendingCalls = null) else it.copy(pendingTexts = null) } },
            failed = { e ->
                // Turning calls off is kept even when Asterisk didn't reload (contract 4.10).
                if (act == Act.CALLS_OFF && (e as? ApiException)?.httpStatus == 503) {
                    update { cur -> cur.copy(status = cur.status?.let { st -> st.copy(switches = st.switches.copy(calls = false)) }) }
                }
            },
        ) { b, ticket ->
            val r = b.switches(if (calls) GatewaySwitchesRequest(calls = on) else GatewaySwitchesRequest(sms = on))
            accept(ticket, r, byUs = true)
            if (on) notice(GatewayRules.turnedOnNotice(calls))
        }
    }

    /** Remove gateway: only opens the dialog. */
    fun askRemove() {
        val s = _state.value
        val st = s.status?.state
        if (s.busy == null && s.canAct && (st == GatewayStatus.PAIRED || st == GatewayStatus.LEGACY_TRIAL)) update { it.copy(removeAsked = true) }
    }

    fun dismissRemove() = update { it.copy(removeAsked = false) }

    /** The dialog's Remove, and Try now on the tidying-up card: DELETE /v1/gateway. */
    fun remove() {
        update { it.copy(removeAsked = false) }
        val s = _state.value
        if (s.busy != null || !s.canAct) return
        update { it.copy(busy = Act.REMOVE) }
        mutate(Act.REMOVE) { b, ticket ->
            val r = b.remove()
            accept(ticket, r, byUs = true) { it.copy(tidying = false, invitation = null) }
            notice(GatewayRules.REMOVED_NOTICE)
        }
    }

    /** Close on “ran out” and “wasn't paired”: back to the Gateway page. */
    fun closeOutcome() = update { it.copy(outcome = null) }

    /**
     * Back (or the top bar's arrow or ✕) on the Gateway page. True when handled here (a
     * cancel, or leaving an outcome); false means leave the page.
     */
    fun back(): Boolean {
        val s = _state.value
        val st = s.status?.state
        return when {
            s.outcome != null -> {
                closeOutcome()
                true
            }
            s.canAct && (st == GatewayStatus.INVITED || st == GatewayStatus.CLAIMED) -> {
                cancel()
                true
            }
            else -> {
                if (s.pairAtHome) update { it.copy(pairAtHome = false) }
                false
            }
        }
    }

    /** The snackbar's Try again. */
    fun retry() {
        val n = _state.value.notice ?: return
        dismissNotice(n.id)
        when (n.retry) {
            Act.ADD -> add()
            Act.CONFIRM -> confirm()
            Act.CALLS_ON -> setSwitch(calls = true, on = true)
            Act.CALLS_OFF -> setSwitch(calls = true, on = false)
            Act.TEXTS_ON -> setSwitch(calls = false, on = true)
            Act.TEXTS_OFF -> setSwitch(calls = false, on = false)
            Act.REMOVE -> remove()
            Act.CANCEL -> cancel()
            Act.READ -> refresh()
            // Against the newest revision: a retry never resends an old one.
            Act.SILENT_ON -> setManagement(Setting.SILENT, true)
            Act.SILENT_OFF -> setManagement(Setting.SILENT, false)
            Act.SCREEN_ON -> setManagement(Setting.SCREEN, true)
            Act.SCREEN_OFF -> setManagement(Setting.SCREEN, false)
            Act.MEDIA_ON -> setManagement(Setting.MEDIA, true)
            Act.MEDIA_OFF -> setManagement(Setting.MEDIA, false)
            Act.REAPPLY -> reapply()
            Act.RESTORE -> restore()
            null -> Unit
        }
    }

    fun dismissNotice(id: Long) = update { if (it.notice?.id == id) it.copy(notice = null) else it }

    // ---- This Pixel ----------------------------------------------------------------------------

    /**
     * One of the Pixel's settings: PATCH with only `management`, its revision and that setting.
     * One change at a time; a `409 settings_changed` (another phone was first) reads Link again
     * and leaves the choice to the owner, never sending it again by itself.
     */
    fun setManagement(setting: Setting, on: Boolean) {
        val s = _state.value
        val m = s.management ?: return
        if (!s.canManage || PixelManagementRules.saved(m, setting) == on) return
        val change = when (setting) {
            Setting.SILENT -> GatewayManagementChange(m.revision, silent = on)
            Setting.SCREEN -> GatewayManagementChange(m.revision, screen = on)
            Setting.MEDIA -> GatewayManagementChange(m.revision, media = on)
        }
        manage(PixelManagementRules.act(setting, on), change)
    }

    /** Apply again: `reapply` alone, so the Pixel applies the saved choices once more. */
    fun reapply() {
        val s = _state.value
        val m = s.management ?: return
        if (!s.canManage) return
        manage(Act.REAPPLY, GatewayManagementChange.reapply(m.revision), PixelManagementRules.REAPPLY_NOTICE)
    }

    /** Restore previous settings: all three off, and the Pixel puts its own settings back. */
    fun restore() {
        val s = _state.value
        val m = s.management ?: return
        if (!s.canManage) return
        manage(Act.RESTORE, GatewayManagementChange.restore(m.revision), PixelManagementRules.RESTORE_NOTICE)
    }

    private fun manage(act: Act, change: GatewayManagementChange, done: String? = null) {
        update { it.copy(managing = act) }
        mutate(act, done = { update { if (it.managing == act) it.copy(managing = null) else it } }) { b, ticket ->
            val r = b.management(GatewayManagementRequest(change))
            accept(ticket, r, byUs = true)
            done?.let { notice(it) }
        }
    }

    // ---- remote control ------------------------------------------------------------------------

    /** A grid button: Restart and Reconnect open the confirm sheet first, the others go at once. */
    fun askCommand(kind: String) {
        if (!_state.value.canCommand) return
        if (GatewayRemoteRules.confirm(kind) != null) update { it.copy(commandAsked = kind, commandRefusal = null) } else command(kind)
    }

    fun dismissCommand() = update { it.copy(commandAsked = null) }

    /**
     * POST /v1/gateway/commands for [kind], only one that Link says the Pixel can run now and
     * only while no other command is open. The answer shows at once as the last command; the
     * page's 5 s reads follow it to its outcome.
     */
    fun command(kind: String) {
        update { it.copy(commandAsked = null) }
        val s = _state.value
        if (!s.canCommand || kind !in s.status?.commands?.supported.orEmpty()) return
        val b = backend() ?: return
        val ticket = nextTicket()
        inFlight++
        update { it.copy(sendingCommand = kind, commandRefusal = null) }
        scope.launch {
            var reread = false
            try {
                val c = b.command(kind)
                if (current(ticket)) {
                    applied = ticket.n
                    update { cur ->
                        val st = cur.status ?: return@update cur
                        cur.copy(status = st.copy(commands = (st.commands ?: GatewayCommands(listOf(kind))).copy(last = c)))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ticket.epoch == epoch) {
                    val api = e as? ApiException
                    when {
                        api?.httpStatus == 401 -> onUnauthorized()
                        api?.code == "device_disabled" -> update { it.copy(paused = true) }
                        else -> {
                            update { it.copy(commandRefusal = GatewayRemoteRules.refusal(e)) }
                            reread = GatewayRemoteRules.rereads(e)
                        }
                    }
                }
            } finally {
                if (ticket.epoch == epoch) {
                    inFlight--
                    update { it.copy(sendingCommand = null) }
                }
            }
            // What the Pixel can do has changed: read Link again, now the change is over.
            if (reread && ticket.epoch == epoch) read()
        }
    }

    /** Sign-out: everything goes, the invitation first; late answers are dropped. */
    fun clear() {
        epoch++
        inFlight = 0
        pollJob?.cancel()
        pollJob = null
        visible = false
        _state.value = GatewayState()
    }

    // ---- requests ------------------------------------------------------------------------------

    private suspend fun read() {
        if (inFlight > 0) return
        val b = backend() ?: return
        val ticket = Ticket(++seq, epoch)
        try {
            accept(ticket, b.status())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (current(ticket)) fail(Act.READ, e)
        }
    }

    /**
     * Runs a change: later reads wait, earlier ones are dropped. [done] runs when it ends
     * either way, [failed] before the failure is shown.
     */
    private fun mutate(
        act: Act,
        done: () -> Unit = {},
        failed: (Throwable) -> Unit = {},
        block: suspend (GatewayBackend, Ticket) -> Unit,
    ) {
        val b = backend()
        if (b == null) {
            update { if (it.busy == act) it.copy(busy = null) else it }
            done()
            return
        }
        val ticket = nextTicket()
        inFlight++
        scope.launch {
            var failure: Throwable? = null
            try {
                block(b, ticket)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            } finally {
                if (ticket.epoch == epoch) {
                    inFlight--
                    update { if (it.busy == act) it.copy(busy = null) else it }
                    done()
                }
            }
            if (failure != null && ticket.epoch == epoch) {
                failed(failure)
                fail(act, failure)
            }
        }
    }

    private fun nextTicket(): Ticket {
        val t = Ticket(++seq, epoch)
        barrier = t.n
        return t
    }

    /** No newer answer, and no change started since [ticket]'s request. */
    private fun current(ticket: Ticket): Boolean = ticket.epoch == epoch && ticket.n >= barrier && ticket.n > applied

    private fun fresh(s: GatewayState): Boolean {
        val st = s.status?.state
        val at = s.answeredAtMs ?: return false
        return (st == GatewayStatus.INVITED || st == GatewayStatus.CLAIMED) && !s.unreachable && clock() - at < FRESH_MS
    }

    /** Uses Link's answer unless it is stale; [byUs] marks this phone's own change (no “ran out”). */
    private fun accept(
        ticket: Ticket,
        answer: Dated<GatewayStatus>,
        byUs: Boolean = false,
        edit: (GatewayState) -> GatewayState = { it },
    ): Boolean {
        if (!current(ticket)) return false
        applied = ticket.n
        val now = clock()
        val status = answer.value
        update { prev ->
            val was = prev.status?.state
            var outcome = prev.outcome
            if (!byUs && was != null && status.state == GatewayStatus.EMPTY) {
                val ranOut = (prev.secondsLeft(now) ?: 0) <= RAN_OUT_SLACK_S
                if (was == GatewayStatus.INVITED && ranOut && (visible || prev.invitation != null)) outcome = GatewayOutcome.RAN_OUT
                if (was == GatewayStatus.CLAIMED && visible) outcome = GatewayOutcome.CLAIM_GONE
            }
            val keep = prev.invitation?.takeIf { status.state == GatewayStatus.INVITED && sameDeadline(it.expiresAt, status.invitationExpiresAt) }
            edit(
                prev.copy(
                    status = status,
                    answeredAtMs = now,
                    offsetMs = if (answer.date != null) GatewayRules.clockOffsetMs(answer.date, now) else prev.offsetMs,
                    notFound = false,
                    unreachable = false,
                    paused = false,
                    invitation = keep,
                    outcome = outcome,
                    pairAtHome = prev.pairAtHome && status.state == was,
                    tidying = prev.tidying && status.state == GatewayStatus.EMPTY,
                    removeAsked = prev.removeAsked && (status.state == GatewayStatus.PAIRED || status.state == GatewayStatus.LEGACY_TRIAL),
                ),
            )
        }
        return true
    }

    private fun fail(act: Act, e: Throwable) {
        when (val f = GatewayRules.failure(act, e)) {
            Failure.SignedOut -> onUnauthorized()
            Failure.Paused -> update { it.copy(paused = true, removeAsked = false) }
            Failure.NotFound -> update { it.copy(notFound = true) }
            Failure.Unreachable -> update { it.copy(unreachable = true, removeAsked = false) }
            Failure.PairAtHome -> update { it.copy(pairAtHome = true) }
            Failure.ClaimGone -> {
                update { it.copy(outcome = GatewayOutcome.CLAIM_GONE, invitation = null, pairAtHome = false) }
                refresh()
            }
            Failure.Tidying -> {
                update { it.copy(tidying = true) }
                refresh()
            }
            is Failure.Notice -> {
                notice(f.text, if (f.retry) act else null)
                if (f.reread) refresh()
            }
        }
    }

    private fun notice(text: String, retry: Act? = null) {
        val id = ++noticeIds
        update { it.copy(notice = GatewayNotice(id, text, retry)) }
    }

    private inline fun update(f: (GatewayState) -> GatewayState) = _state.update(f)

    private companion object {
        /** A cancel trusts an answer this young (README section 2). */
        const val FRESH_MS = 5_000L

        /** Link's deadline and this phone's clock may differ by this much when the invitation goes. */
        const val RAN_OUT_SLACK_S = 5L

        fun sameDeadline(held: String, said: String?): Boolean {
            if (said == null) return true
            val a = runCatching { Instant.parse(held) }.getOrNull()
            val b = runCatching { Instant.parse(said) }.getOrNull()
            return a != null && a == b
        }
    }
}
