package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import nl.digitalpals.link.gateway.DiagnosticLog
import nl.digitalpals.link.gateway.PixelSettings
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.State

/**
 * Device-protected storage: readable from boot, before anyone unlocks the Pixel. It holds the
 * encrypted pairing and plain switches and times only: never a number, a text, a SIM name or a key.
 */
internal object Device {
    fun context(context: Context): Context = context.applicationContext.let {
        if (it.isDeviceProtectedStorage) it else it.createDeviceProtectedStorageContext()
    }

    fun prefs(context: Context, name: String) = context(context).getSharedPreferences(name, Context.MODE_PRIVATE)

    /**
     * The Pixel has been unlocked once since it started, so credential-protected storage (the text
     * journal) is open. A locked screen doesn't change it.
     */
    fun unlocked(context: Context) = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
}

/** Use root, Start by itself and Stay awake on power, this Pixel's own choices. They outlive a pairing. */
internal class AndroidSettings(context: Context) : PixelSettings {
    private val prefs = Device.prefs(context, "pixel")

    override fun read() = RecoveryOptions(prefs.getBoolean(START, false), prefs.getBoolean(ROOT, false),
        prefs.getBoolean(STANDBY, false))

    override fun write(options: RecoveryOptions) {
        check(prefs.edit().putBoolean(START, options.automatic).putBoolean(ROOT, options.rootAudio)
            .putBoolean(STANDBY, options.standby).commit())
    }

    private companion object {
        const val START = "start_by_itself"
        const val ROOT = "use_root"
        const val STANDBY = "stay_awake_on_power"
    }
}

/** The wizard's seven steps, in order (design section 2). */
internal enum class Step { root, permissions, battery, startByItself, simAndWifi, scan, test }

/** How the optional test step ended. */
internal enum class TestEnd { none, finished, skipped }

/** Step 1's choice: how calls reach Link, if at all. Use root is also [RecoveryOptions.rootAudio]. */
internal enum class CallsChoice { root, shizuku, textsOnly }

/**
 * Which wizard steps the owner finished, and how the test ended. Not secret. Steps 5 to 7 belong to a
 * pairing and start again when it ends; root, permissions, battery and Start by itself stay.
 */
internal class Progress(context: Context) {
    private val prefs = Device.prefs(context, "setup")

    @Synchronized fun done(): Set<Step> =
        prefs.getStringSet(DONE, emptySet()).orEmpty().mapNotNullTo(mutableSetOf()) { name ->
            Step.entries.firstOrNull { it.name == name }
        }.apply { if (test() != TestEnd.none) add(Step.test) }

    @Synchronized fun mark(step: Step, done: Boolean = true) {
        val steps = done().filter { it != Step.test }.toMutableSet()
        if (step == Step.test) {
            check(prefs.edit().putString(TEST, (if (done) TestEnd.finished else TestEnd.none).name).commit())
            return
        }
        if (done) steps += step else steps -= step
        check(prefs.edit().putStringSet(DONE, steps.mapTo(mutableSetOf()) { it.name }).commit())
    }

    @Synchronized fun test(): TestEnd = TestEnd.entries.firstOrNull { it.name == prefs.getString(TEST, null) } ?: TestEnd.none

    @Synchronized fun endTest(end: TestEnd) {
        check(prefs.edit().putString(TEST, end.name).commit())
    }

    /** Step 1's choice. A Pixel that kept Use root from 0.9.x chose root; otherwise nothing yet. */
    @Synchronized fun choice(rootAudio: Boolean): CallsChoice? =
        CallsChoice.entries.firstOrNull { it.name == prefs.getString(CALLS, null) } ?: CallsChoice.root.takeIf { rootAudio }

    @Synchronized fun choose(choice: CallsChoice) {
        check(prefs.edit().putString(CALLS, choice.name).commit())
    }

    /** The first step not done, or null when all are. */
    fun next(): Step? = done().let { done -> Step.entries.firstOrNull { it !in done } }

    /** The pairing ended or was forgotten: its steps start again. */
    @Synchronized fun pairingEnded() {
        val steps = done() - setOf(Step.simAndWifi, Step.scan, Step.test)
        check(prefs.edit().putStringSet(DONE, steps.mapTo(mutableSetOf()) { it.name }).remove(TEST).commit())
    }

    private companion object {
        const val DONE = "done"
        const val TEST = "test"
        const val CALLS = "calls"
    }
}

/**
 * Fixed start-up lines for the reboot check (`gateway/scripts/root-probe.sh`), logcat tag `LinkBoot`.
 * Words from fixed lists only: never a number, address, name, text or key.
 */
internal object BootLog {
    const val TAG = "LinkBoot"

    /** Who started the background service. [restarted]: Android restarted it after the process ended. */
    enum class Trigger { locked_boot, boot, replaced, unlocked, screen, restarted }

    private var last: String? = null
    private var lastAt = 0L

    /**
     * The last start of the background service in this process: when, whether before the first unlock,
     * and since when calls and texts have been eligible without a break. [callsBeforeUnlock]: calls came
     * back before anyone unlocked the Pixel. [unlockedAt]: the first check after the first unlock, for a
     * start before it. Wall-clock times, memory only.
     */
    data class Start(val trigger: Trigger, val at: Long, val beforeUnlock: Boolean, val callsSince: Long? = null,
        val textsSince: Long? = null, val callsBeforeUnlock: Boolean = false, val unlockedAt: Long? = null) {
        val fromBoot get() = trigger == Trigger.locked_boot || trigger == Trigger.boot
    }

    @Volatile var start: Start? = null
        private set

    /** Also the lines, so tests check them without logcat. */
    internal val lines = ArrayDeque<String>()

    /** Each start logs its next link line again, even when nothing changed. */
    @Synchronized fun started(trigger: Trigger, beforeUnlock: Boolean, wall: Long = System.currentTimeMillis()) {
        last = null
        start = Start(trigger, wall, beforeUnlock)
        log("started trigger=${trigger.name} before_unlock=${yes(beforeUnlock)}")
    }

    /**
     * Logged when any value changes, and again every ten minutes so a full log never loses it. [helper],
     * when known, ends the line: why calls stay off after a restart or an update, in fixed words.
     */
    @Synchronized fun link(state: State, calls: Boolean, texts: Boolean, beforeUnlock: Boolean, helper: Helper? = null,
        now: Long = SystemClock.elapsedRealtime(), wall: Long = System.currentTimeMillis()) {
        start = start?.let { last ->
            last.copy(callsSince = if (calls) last.callsSince ?: wall else null,
                textsSince = if (texts) last.textsSince ?: wall else null,
                callsBeforeUnlock = calls && (if (last.callsSince == null) beforeUnlock else last.callsBeforeUnlock),
                unlockedAt = last.unlockedAt ?: wall.takeIf { last.beforeUnlock && !beforeUnlock })
        }
        val line = "link=${word(state)} calls=${if (calls) "eligible" else "off"} " +
            "texts=${when { texts -> "eligible"; beforeUnlock -> "needs_unlock"; else -> "off" }} before_unlock=${yes(beforeUnlock)}" +
            (helper?.let { " helper=${word(it)}" } ?: "")
        if (line == last && now - lastAt in 0 until REPEAT_MILLIS) return
        last = line
        lastAt = now
        log(line)
    }

    private const val REPEAT_MILLIS = 10 * 60_000L

    @Synchronized private fun log(line: String) {
        lines.addLast(line)
        while (lines.size > 20) lines.removeFirst()
        // Also for Link's send_logs: the same fixed words.
        DiagnosticLog.add(line)
        try { Log.i(TAG, line) } catch (_: RuntimeException) { /* JVM tests without Android's log */ }
    }

    private fun yes(value: Boolean) = if (value) "yes" else "no"

    /** The call helper as Status shows it, in the reboot check's words (gateway/scripts/root-probe.sh). */
    internal fun word(helper: Helper) = when (helper) {
        Helper.running -> "shizuku"
        Helper.rootRunning -> "root"
        Helper.rootReady -> "root_ready"
        Helper.starting -> "starting"
        Helper.notRunning -> "shizuku_off"
        Helper.needsOk -> "shizuku_needs_ok"
        Helper.refused -> "shizuku_refused"
        Helper.notResponding -> "shizuku_stuck"
        Helper.rootFailed -> "root_failed"
    }

    private fun word(state: State) = when (state) {
        State.paired -> "paired"
        State.pending -> "pending"
        State.retry -> "retry"
        State.empty -> "empty"
        State.needsUnlock -> "needs_unlock"
        State.storageError -> "storage_error"
        State.rejected -> "rejected"
        State.changed -> "changed"
        State.invalidInvite -> "invalid_invite"
        State.missingSim -> "missing_sim"
    }
}
