package nl.digitalpals.link.gateway.pairing

import nl.digitalpals.link.gateway.NoReply
import nl.digitalpals.link.gateway.Readiness
import nl.digitalpals.link.gateway.TestEvidence
import nl.digitalpals.link.gateway.UpdateState
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.SmsOutcome
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.contract.Care
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Signal

/**
 * The call helper (root or Shizuku), as far as Link Gateway can tell without starting it.
 * [rootRunning], [rootReady], [starting] and [rootFailed] are root only: the root helper is
 * connected, root is enabled and ready to start when calls are on, the root manager may be asking,
 * or root didn't start the helper (refused, never answered, or stopped) and only the owner can ask again.
 */
enum class Helper {
    running, rootRunning, rootReady, starting, notRunning, needsOk, refused, notResponding, rootFailed;

    val isRoot get() = this == rootRunning || this == rootReady || this == starting || this == rootFailed
    val isUsable get() = this == running || this == rootRunning || this == rootReady
    val isRunning get() = this == running || this == rootRunning
}

internal enum class Wifi { connected, off, notHome }

/**
 * The root step's own check, before any pairing: call control as the root helper left it, and whether
 * the default phone app stayed the same while it set it. Null when not checked (no root helper yet).
 */
data class Prepared(val control: Boolean? = null, val dialerKept: Boolean? = null)

/** Android access, grouped the way Setup asks for it. */
internal enum class Ask { phone, calls, texts, notifications }

internal data class Permissions(
    val phone: Boolean = false,
    val calls: Boolean = false,
    val texts: Boolean = false,
    val notifications: Boolean = false,
) {
    fun allowed(ask: Ask) = when (ask) {
        Ask.phone -> phone
        Ask.calls -> calls
        Ask.texts -> texts
        Ask.notifications -> notifications
    }
}

/** What Setup tells the person after a pairing attempt or after Link ended the pairing. */
internal enum class SetupNote {
    /** The invitation didn't work. */
    invalid,
    /** The chosen SIM wasn't active when pairing. */
    sim,
    /** The pairing couldn't be saved. */
    storage,
    /** Link declined the claim. */
    declined,
    /** Link ended a confirmed pairing; the Pixel deleted it with its waiting texts. */
    ended,
    /** The selected SIM changed; the Pixel ended the pairing and deleted its waiting texts. */
    simChanged,
}

/** Text exchange outcomes and failed saves, kept for display only (design 3.3). */
internal data class TextLog(
    /** Monotonic time of the last run that exchanged with Link. */
    val lastExchanged: Long? = null,
    /** Monotonic start of the current failing streak. */
    val failingSince: Long? = null,
    /** Wall-clock time of the first save that failed since the last dismissal. */
    val saveFailedAt: Long? = null,
) {
    override fun toString() = "TextLog"
}

/**
 * Separate from SmsRuntime.failed, which a skipped run clears and which also
 * covers saves. Only an exchanged run ends a failing streak.
 */
internal class TextHealth(
    initialFailure: Long? = null,
    private val persist: (Long?) -> Unit = {},
) {
    private var log = TextLog(saveFailedAt = initialFailure)

    @Synchronized fun record(outcome: SmsOutcome, elapsed: Long) {
        log = when (outcome) {
            SmsOutcome.exchanged -> log.copy(lastExchanged = elapsed, failingSince = null)
            SmsOutcome.failed -> if (log.failingSince == null) log.copy(failingSince = elapsed) else log
            SmsOutcome.skipped -> log
        }
    }

    /** Texts turned off at Link. */
    @Synchronized fun drop() { log = log.copy(failingSince = null) }

    /** The pairing ended or was forgotten. A failed save stays until dismissed. */
    @Synchronized fun reset() { log = TextLog(saveFailedAt = log.saveFailedAt) }

    @Synchronized fun saveFailed(wall: Long) {
        if (log.saveFailedAt == null) {
            log = log.copy(saveFailedAt = wall)
            persist(wall)
        }
    }

    @Synchronized fun dismiss() {
        log = log.copy(saveFailedAt = null)
        persist(null)
    }

    @Synchronized fun snapshot() = log
}

/** Spam labels on this Pixel (contract README, "Suspected spam"), as Status says them. */
internal enum class SpamAccess {
    /** The owner hasn't allowed notification access. */
    off,
    /** Allowed, but Android hasn't started the listener: before the first unlock, or it stopped it. */
    waiting,
    /** Allowed and running, but Link's last poll answer didn't list `spam`: an older Link. */
    linkOlder,
    /** Allowed and running, and Link takes them (or hasn't answered since the start). */
    on,
}

/**
 * Everything the three places show, gathered on the worker. Fixed states,
 * switches, times and positions only. The comparison code is the one private
 * value, and only while confirming.
 */
internal data class Facts(
    val state: State = State.empty,
    val saved: Saved = Saved.none,
    val recovery: RecoveryOptions = RecoveryOptions(),
    val monitoring: Boolean = false,
    val optionError: Boolean = false,
    val rootBlocked: Boolean = false,
    /** Root could run the call helper here, so the restart guide offers it. */
    val rootOffered: Boolean = false,
    val note: SetupNote? = null,
    /** Each new note has its own number, so the screen acts on it once, even across rotation. */
    val noteId: Long = 0,
    val evidence: Readiness = Readiness(),
    /** Routes on at Link at the last accepted report; null before one this session. */
    val requested: Routes? = null,
    val eligible: Routes = Routes.OFF,
    /** Unlocked once since the restart, so the text journal is open. A locked screen doesn't change it. */
    val unlocked: Boolean = true,
    val permissions: Permissions = Permissions(),
    /** Groups Android no longer asks for. */
    val refused: Set<Ask> = emptySet(),
    val wifi: Wifi = Wifi.off,
    /** Active SIMs, or null when they can't be read. */
    val choices: List<Choice>? = null,
    /** Position of the selected SIM, from 1, when it is active. */
    val slot: Int? = null,
    val textAccess: Signal = Signal.unknown,
    /** Battery optimisation and background use (wizard step 3). */
    val power: Power = Power(),
    /** Stay awake on power, as the last check left it (wizard step 4). */
    val standby: StandbyState = StandbyState.off,
    /** Heat, power loss and drain: the battery watch after the last check. */
    val battery: PowerWatch = PowerWatch(),
    /** Battery care after the last check: on at a limit, off, or unavailable without root or the nodes. */
    val care: CareState = CareState(Care.unavailable),
    /** Whether the selected SIM asks for its PIN at start-up; root only (wizard step 5). */
    val simPin: SimPin = SimPin.notChecked,
    /** The camera may be used (wizard step 6). */
    val camera: Boolean = false,
    /** Step 1's choice, and the wizard steps finished (device-protected, not secret). */
    val choice: CallsChoice? = null,
    val done: Set<Step> = emptySet(),
    val testEnd: TestEnd = TestEnd.none,
    /** The test step's four checks, memory only, while it watches. */
    val test: TestEvidence.Checks = TestEvidence.Checks(),
    /** The root step's check, only while that step shows. */
    val prepared: Prepared = Prepared(),
    /** Why a claim or check got no reply, for the scan step's failure card. */
    val noReply: NoReply? = null,
    /** The background service's last start in this process. */
    val boot: BootLog.Start? = null,
    val helper: Helper = Helper.notRunning,
    /** Null until the call helper has checked it. */
    val control: Boolean? = null,
    val inCall: Boolean = false,
    /** Wall-clock time of the last report Link accepted. */
    val reported: Long? = null,
    val nextCheck: Long = 10_000,
    val text: TextLog = TextLog(),
    /** Null when this Pixel can't check. */
    val waiting: Boolean? = false,
    /** Link answered this Pixel's pending claim. Until it does there is no code to compare. */
    val answered: Boolean = false,
    val comparison: String? = null,
    val elapsed: Long = 0,
    val now: Long = 0,
    val version: String = "",
    val phone: PhoneProfile = PhoneProfile.current,
    val declared: DeclaredRoutes = DeclaredRoutes(),
    /** This Gateway updating itself through Link; null where no updater runs. */
    val update: UpdateState? = null,
    /** Android's “Install unknown apps” is on for Link Gateway. */
    val updatesAllowed: Boolean = true,
    /** Spam labels: optional, calls work without them. */
    val spamLabels: SpamAccess = SpamAccess.off,
    val management: ManagementView = ManagementView(),
    /** Whombat over USB is on on this Pixel: with Start by itself the service runs for it, also without Link. */
    val whombat: Boolean = false,
) {
    // Keep the comparison code out of any accidental log or crash report.
    override fun toString() = "Facts"

    /** A saved pairing this Pixel can't read. A claim that saved nothing isn't one. */
    val damaged get() = saved == Saved.unreadable || state == State.storageError && saved != Saved.none
    /** A pairing this Pixel can't use until it pairs again. */
    val broken get() = damaged || saved == Saved.changed
    /** A pairing exists or is being confirmed. */
    val holds get() = saved != Saved.none
    val offline get() = state == State.retry
    /** Only a pairing kept from before 0.10.0 waits for the first unlock. A locked screen never does. */
    val locked get() = state == State.needsUnlock || saved == Saved.locked
    /** No unlock since the restart: calls work, texts wait for it. */
    val beforeUnlock get() = !unlocked
    val reachable get() = state == State.paired
    val calls get() = requested?.calls ?: true
    val texts get() = requested?.sms ?: true
}

/**
 * Whether Link has answered the pending claim, after one more check. Only an
 * answer from Link says so: a saved pending record may be a claim whose answer
 * was lost. A new claim starts unanswered; a failed check keeps what was known.
 */
internal fun answeredAfter(before: Boolean, claimed: Boolean, state: State): Boolean = when (state) {
    State.pending -> true
    State.retry, State.needsUnlock -> before && !claimed
    else -> false
}
