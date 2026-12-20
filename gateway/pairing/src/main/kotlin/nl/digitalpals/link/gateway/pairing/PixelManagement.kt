package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.TelecomManager
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import nl.digitalpals.link.gateway.Pairing
import nl.digitalpals.link.gateway.PairingStore
import nl.digitalpals.link.gateway.contract.Management
import nl.digitalpals.link.gateway.contract.ManagementReport
import nl.digitalpals.link.gateway.contract.PowerState
import nl.digitalpals.link.gateway.contract.REPORT_MILLIS
import nl.digitalpals.link.gateway.contract.SettingState

internal data class ManagementView(
    val allowed: Boolean = false,
    val restoring: Boolean = false,
    val failed: Boolean = false,
    val changed: Boolean = false,
    /** A local backup survives the upgrade, but Gateway cannot restore it on this Android version. */
    val restoreBlocked: Boolean = false,
)

/** Only the local Recovery button grants consent, and only for the current pairing. */
private fun Pairing.owner(): String = MessageDigest.getInstance("SHA-256")
    .digest(claim.binding.encodeToByteArray()).joinToString("") { "%02x".format(it) }

private data class Checked(
    val wanted: Management? = null,
    val states: Map<Profile, SettingState> = emptyMap(),
    val root: Boolean = false,
    val at: Long = 0,
)

/** One batch's outcome: each switch's state, and whether the settings helper opened. */
internal class Batch(val states: Map<Profile, SettingState>, val opened: Boolean)

/** Whether the paired Whombat box may change the switches now, before anything is kept. */
internal enum class Control {
    allowed,
    /** No local consent on this Pixel for the current Link pairing. */
    noConsent,
    /** Use root is off, or this app has no settings helper. */
    noRoot,
}

/** How the paired Whombat box's change of the switches went. */
internal sealed interface SwitchChange {
    data object NotAllowed : SwitchChange
    data object NoRoot : SwitchChange
    /** Kept, then applied as far as Android allowed; [states] null when it was overtaken or not kept. */
    data class Applied(val states: Map<Profile, SettingState>?, val opened: Boolean) : SwitchChange
}

/**
 * Device work runs separately from Link polling, SMS, SIP and the call helper. Link sends its three
 * choices in every challenge and the paired Whombat box may change them too: the newest change of
 * each switch wins, and a value Link repeats unchanged isn't a change. Both need the same local
 * consent and go through the same backups, idle checks and restore rules.
 */
internal class PixelManagement(
    private val app: Context,
    private val store: PairingStore,
    private val voice: VoiceOwner?,
    private val busy: () -> Boolean,
    private val worker: Executor = settingsWorker,
    access: SettingsAccess? = voice?.settingsAccess,
    private val phone: PhoneProfile = PhoneProfile.current,
    private val update: () -> Unit,
) {
    // A previous pairing, backup or Android update cannot bypass the hardware profile, even on restore.
    private val access = access.takeIf { phone.soundAndScreen }
    val display = ScreenWatch()
    private val prefs = Device.prefs(app, "pixel_management")
    private val backups = AndroidBackups(app)
    private val retryRoot = AtomicBoolean()
    private val recoveryQueued = AtomicBoolean()
    private val retry = Handler(Looper.getMainLooper())
    private val retryRestore = Runnable { restore() }
    @Volatile private var checked = Checked()
    @Volatile private var savingFailed = false
    @Volatile private var latest: Management? = null
    @Volatile private var acceptedAt = 0L
    private val rechecking = AtomicBoolean()

    private fun owner() = store.read()?.takeUnless { it.pending || it.changed }?.owner()
    private fun consent() = prefs.getString("owner", null)
    private fun allowed() = phone.soundAndScreen && consent()?.let { it == owner() && store.options().rootAudio } == true
    private fun hasBackup() = Profile.entries.any { backups.read(it) != null }
    private fun pairedTo(approved: String) = store.read()?.takeUnless { it.pending || it.changed }?.owner() == approved

    // ---- Two sides: Link's choices as last seen, and the box's own, per switch -----------------
    // Kept beside the consent, so granting or revoking it starts both afresh.

    private fun flag(key: String): Boolean? = if (prefs.contains(key)) prefs.getBoolean(key, false) else null
    private fun own(profile: Profile) = flag(OWN + profile.name)
    private fun seen(profile: Profile) = flag(SEEN + profile.name)

    /** Link's Apply again for a revision not yet taken in: Link's choices are the newest for every switch. */
    private fun reapplied(wanted: Management) = wanted.reapply && prefs.getString(REAPPLIED, null) != wanted.revision

    /** Link changed this switch since it was last seen. Its first value is no change: nothing to compare. */
    private fun linkChanged(profile: Profile, wanted: Management) =
        seen(profile)?.let { it != profile.enabled(wanted) } == true || reapplied(wanted)

    /**
     * What each switch should be: the newest change from either side. Without a challenge in this
     * process, Link's last seen choice, else what this Pixel has in place now (a complete backup).
     */
    private fun effective(wanted: Management?): Map<Profile, Boolean> = Profile.entries.associateWith { profile ->
        val own = own(profile)
        when {
            wanted == null -> own ?: seen(profile) ?: (backups.read(profile)?.complete == true)
            own == null || linkChanged(profile, wanted) -> profile.enabled(wanted)
            else -> own
        }
    }

    private fun Management.with(choices: Map<Profile, Boolean>) = copy(silent = choices.getValue(Profile.silent),
        screen = choices.getValue(Profile.screen), media = choices.getValue(Profile.media))

    /** Link's challenge with the switches in force: Link's revision and Apply again, each switch's newest change. */
    private fun target(wanted: Management) = wanted.with(effective(wanted))

    /** The switches in force without a fresh challenge. Never an Apply again: that is Link's alone. */
    private fun local(): Management {
        val link = latest
        val revision = link?.revision ?: prefs.getString("revision", null) ?: NO_REVISION
        return Management(revision, silent = false, screen = false, media = false).with(effective(link))
    }

    /** Remembers Link's choices; a switch Link changed (or Apply again) drops the box's own choice for it. */
    private fun noteLink(wanted: Management) {
        val edit = prefs.edit()
        var dirty = false
        for (profile in Profile.entries) {
            if (own(profile) != null && linkChanged(profile, wanted)) {
                edit.remove(OWN + profile.name)
                dirty = true
            }
            if (seen(profile) != profile.enabled(wanted)) {
                edit.putBoolean(SEEN + profile.name, profile.enabled(wanted))
                dirty = true
            }
        }
        if (reapplied(wanted)) {
            edit.putString(REAPPLIED, wanted.revision)
            dirty = true
        }
        if (dirty) check(edit.commit())
    }

    fun view(): ManagementView = try {
        val enabled = allowed()
        val states = checked.states.values
        val backup = !enabled && hasBackup()
        ManagementView(enabled, restoring = backup && !phone.unverifiedPixelAndroid,
            failed = savingFailed || SettingState.unavailable in states, changed = SettingState.changed in states,
            restoreBlocked = backup && phone.unverifiedPixelAndroid)
    } catch (_: Exception) { ManagementView(failed = true) }

    /** Runs on the loop worker. A local restore revokes control first, including when offline. */
    fun consent(enable: Boolean, local: Boolean = true) {
        if (enable && !phone.soundAndScreen) return
        if (local && phone.unverifiedPixelAndroid) return
        try {
            val current = if (enable) checkNotNull(owner()).also {
                check(store.options().rootAudio && !hasBackup())
            } else null
            check(prefs.edit().clear().putString("owner", current).commit())
            retryRoot.set(local)
            savingFailed = false
            checked = Checked()
            latest = null
            if (!enable) restore()
        } catch (_: Exception) { savingFailed = true }
    }

    /** Also runs after process death or unpairing, including with no server connection. */
    fun recover() {
        try {
            // An unverified Android version suspends existing choices. Unpairing or turning off
            // root still ends consent, but neither a complete nor a partial backup can run here.
            if (phone.unverifiedPixelAndroid) {
                val approved = consent() ?: return
                if (!pairedTo(approved) || !store.options().rootAudio) consent(false, local = false)
                return
            }
            when {
                consent() != null && !allowed() -> consent(false, local = false)
                consent() == null && hasBackup() -> restore()
                // A fresh apply already handles partial writes. A second job here would
                // discard its result and continually poll Link if Android refused a restore.
                latest != null && SystemClock.elapsedRealtime() - acceptedAt in 0 until REPORT_MILLIS -> return
                Profile.entries.any { backups.read(it)?.complete == false } -> {
                    // A crash mid-write must be reversible without waiting for another server poll.
                    worker.execute {
                        runBatch(null, partialOnly = true) { allowed() }
                    }
                }
                // Without Link: keep what is in force checked, as a poll would, so the box's readings
                // stay true while Link is down. It writes only to restore or to roll back.
                allowed() && SystemClock.elapsedRealtime() - checked.at !in 0 until CHECK_MS &&
                    Profile.entries.any { own(it) != null || seen(it) != null } -> recheck()
            }
        } catch (_: Exception) { savingFailed = true }
    }

    private fun restore() {
        if (phone.unverifiedPixelAndroid) return
        latest = null
        if (!recoveryQueued.compareAndSet(false, true)) return
        worker.execute {
            try {
                if (consent() != null || !hasBackup()) return@execute
                runBatch(null) { consent() == null }
                // After unpairing there may be no more Link polls. Finish an interrupted
                // restore when the line becomes idle, even if the screen has closed.
                retry.removeCallbacks(retryRestore)
                if (SettingState.pending in checked.states.values && hasBackup()) {
                    retry.postDelayed(retryRestore, 10_000)
                }
            } catch (_: Exception) {
                savingFailed = true
            } finally {
                recoveryQueued.set(false)
            }
        }
    }

    private fun recheck() {
        val approved = consent() ?: return
        if (!rechecking.compareAndSet(false, true)) return
        worker.execute {
            try {
                val target = local()
                runBatch(target, saveRevision = false) {
                    consent() == approved && store.options().rootAudio && local() == target && pairedTo(approved)
                }
            } finally {
                rechecking.set(false)
            }
        }
    }

    /**
     * Only an acknowledged poll may request changes. No task from an old pairing can apply them. A
     * newer change the box made to a switch Link only repeats stays in force.
     */
    fun accept(wanted: Management, pair: Pairing) {
        if (!phone.soundAndScreen) return
        val approved = consent() ?: return
        if (!store.options().rootAudio || approved != pair.owner()) return
        try { noteLink(wanted) } catch (_: Exception) { savingFailed = true }
        val target = target(wanted)
        val now = SystemClock.elapsedRealtime()
        acceptedAt = now
        latest = wanted
        val last = checked
        if (last.wanted == target && SettingState.pending !in last.states.values && now - last.at < CHECK_MS) return
        worker.execute {
            runBatch(target) {
                latest == wanted && target(wanted) == target && consent() == approved &&
                    SystemClock.elapsedRealtime() - now in 0 until REPORT_MILLIS &&
                    store.read()?.let { !it.changed && !it.pending && it.claim.binding == pair.claim.binding } == true
            }
        }
    }

    /** Whether the paired Whombat box may change the switches now. Reads local storage only. */
    fun control(): Control = try {
        val approved = consent()
        when {
            !phone.soundAndScreen || approved == null || approved != owner() -> Control.noConsent
            !store.options().rootAudio || access == null -> Control.noRoot
            else -> Control.allowed
        }
    } catch (_: Exception) { Control.noConsent }

    /**
     * The paired Whombat box changes some switches: kept first as the newest change of each (until
     * Link changes that switch), then applied on the settings worker with Link's rules: the local
     * consent, idle checks before each write, backups and rollback. A setting the owner changed on the
     * Pixel stays theirs and reads `changed`; the box never asks to apply again. [done] runs once.
     */
    fun choose(change: Map<Profile, Boolean>, done: (SwitchChange) -> Unit) {
        when (control()) {
            Control.noConsent -> return done(SwitchChange.NotAllowed)
            Control.noRoot -> return done(SwitchChange.NoRoot)
            Control.allowed -> Unit
        }
        val approved = consent() ?: return done(SwitchChange.NotAllowed)
        try {
            val edit = prefs.edit()
            change.forEach { (profile, on) -> edit.putBoolean(OWN + profile.name, on) }
            check(edit.commit())
        } catch (_: Exception) {
            savingFailed = true
            return done(SwitchChange.Applied(null, false))
        }
        worker.execute {
            val batch = try {
                val target = local()
                runBatch(target, saveRevision = false) {
                    consent() == approved && store.options().rootAudio && local() == target && pairedTo(approved)
                }
            } catch (_: Exception) { null }
            done(SwitchChange.Applied(batch?.states, batch?.opened == true))
        }
    }

    /** A disabled switch needs no work unless we kept a backup. Never promise a blocked restore. */
    private fun unchecked(profile: Profile, enabled: Boolean) = when {
        !enabled && backups.read(profile) == null -> SettingState.off
        phone.unverifiedPixelAndroid -> SettingState.unavailable
        else -> SettingState.pending
    }

    /**
     * Each switch for the box's report, as the newest change wants it: its state from a check that
     * wanted the same and is no older than a poll's reading may be, else what it must still be.
     */
    fun switches(): Map<Profile, SettingState> = try {
        val consent = allowed()
        val last = checked.takeIf { SystemClock.elapsedRealtime() - it.at in 0 until CHECK_MS + REPORT_MILLIS } ?: Checked()
        val wanted = effective(latest)
        Profile.entries.associateWith { profile ->
            val on = wanted.getValue(profile)
            when {
                !consent && on -> SettingState.unavailable
                last.wanted?.let(profile::enabled) == on && profile in last.states -> last.states.getValue(profile)
                else -> unchecked(profile, on)
            }
        }
    } catch (_: Exception) {
        Profile.entries.associateWith { SettingState.unavailable }
    }

    private fun idle(): Boolean {
        if (busy() || app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return false
        return app.getSystemService(TelecomManager::class.java)?.isInCall == false
    }

    /**
     * [saveRevision]: a batch for Link's challenge takes its revision in; one for the box or a local
     * check never does, so Link's Apply again still applies once. Null when it was overtaken.
     */
    private fun runBatch(wanted: Management?, partialOnly: Boolean = false, saveRevision: Boolean = true,
                         current: () -> Boolean): Batch? {
        val before = checked
        val states = mutableMapOf<Profile, SettingState>()
        val bridge = access
        var opened = false
        try {
            if (!current()) return null
            val active = Profile.entries.filter { profile ->
                val backup = backups.read(profile)
                if (partialOnly) backup?.complete == false
                else wanted?.let(profile::enabled) == true || backup != null
            }
            if (partialOnly && active.isEmpty()) return null
            for (profile in Profile.entries - active.toSet()) {
                states[profile] = if (partialOnly) before.states[profile] ?: SettingState.pending else SettingState.off
            }
            if (active.isNotEmpty()) {
                fun safe() = current() && store.options().rootAudio && idle()
                if (!store.options().rootAudio || bridge == null ||
                    app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED
                ) {
                    active.forEach { states[it] = SettingState.unavailable }
                } else if (!safe()) {
                    active.forEach { states[it] = SettingState.pending }
                } else {
                    opened = bridge.open(retryRoot.getAndSet(false))
                    val settings = ManagedSettings(bridge, backups, ::safe)
                    val reapply = wanted?.reapply == true && prefs.getString("revision", null) != wanted.revision
                    for (profile in active) {
                        val on = wanted?.let(profile::enabled) == true
                        states[profile] = if (!opened) SettingState.unavailable else settings.check(profile, on, reapply)
                    }
                }
            }
            if (!current()) return null
            if (saveRevision && wanted != null && SettingState.pending !in states.values &&
                prefs.getString("revision", null) != wanted.revision
            ) {
                check(prefs.edit().putString("revision", wanted.revision).commit())
            }
            savingFailed = false
        } catch (_: Exception) {
            savingFailed = true
            Profile.entries.forEach { states.putIfAbsent(it, SettingState.unavailable) }
        } finally {
            runCatching { bridge?.close() }
        }
        checked = Checked(wanted, states, opened, SystemClock.elapsedRealtime())
        if (before.states != states || before.wanted != wanted) update()
        return Batch(states.toMap(), opened)
    }

    /** Link's report: the states of the switches in force, under Link's own revision. */
    fun report(link: Management, power: PowerWatch, standby: Boolean): ManagementReport {
        val wanted = target(link)
        val consent = allowed()
        // A fresh poll after a long disconnect cannot vouch for old Android readings.
        val last = checked.takeIf { SystemClock.elapsedRealtime() - it.at in 0 until CHECK_MS + REPORT_MILLIS }
            ?: Checked()
        fun state(profile: Profile): SettingState {
            val enabled = profile.enabled(wanted)
            if (!consent && enabled) return SettingState.unavailable
            if (last.wanted == wanted || !consent && last.wanted == null) {
                last.states[profile]?.let { return it }
            }
            return unchecked(profile, enabled)
        }
        val panel = display.snapshot()
        val warning = if (power.missing || power.last == null) PowerState.unknown else when (power.alert) {
            PowerAlert.hot -> PowerState.hot
            PowerAlert.unplugged -> PowerState.unplugged
            PowerAlert.draining -> PowerState.draining
            null -> PowerState.ok
        }
        return ManagementReport(wanted.revision, state(Profile.silent), state(Profile.screen), state(Profile.media),
            consent, voice?.rootRunning() == true || last.root && consent, Device.unlocked(app),
            SpamListener.running(), standby, panel.panel, panel.seconds, panel.wakes, warning,
            power.last?.deciC?.takeUnless { power.missing })
    }

    companion object {
        private const val CHECK_MS = 60_000L
        private val settingsWorker = Executors.newSingleThreadExecutor()
        /** The box's own choice for a switch, kept until Link changes that switch. */
        private const val OWN = "whombat_"
        /** Link's choice for a switch as last seen. */
        private const val SEEN = "link_"
        /** The revision of Link's last Apply again taken in. */
        private const val REAPPLIED = "link_reapplied"
        /** A revision for a check without any from Link: never saved, so it never stands for Link's. */
        private const val NO_REVISION = "0000000000000000"
    }
}
