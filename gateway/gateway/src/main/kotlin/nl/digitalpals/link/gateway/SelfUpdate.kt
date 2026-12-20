package nl.digitalpals.link.gateway

import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import nl.digitalpals.link.gateway.contract.CommandOutcome
import nl.digitalpals.link.gateway.contract.Release

/** Link's answer to an update check (contract README, "Updates"). */
sealed interface Offer {
    data class Available(val release: Release) : Offer
    /** Nothing published. */
    data object None : Offer
    /** No confirmed pairing here, or Link refused it. The poll deals with that. */
    data object Unpaired : Offer
    /** No answer, or one this Gateway doesn't accept. */
    data object Failed : Offer
}

/** How a download ended: [done] only after exactly the published size; [changed] when Link published another. */
enum class Fetch { done, changed, none, unpaired, failed }

/** Why an update didn't install. Fixed words only: Status shows one. */
enum class UpdateProblem {
    /** The download stopped, or Link didn't answer. Tried again at the next check. */
    download,
    /** Size or SHA-256 differ from what Link published. Deleted, tried again at the next check. */
    damaged,
    /** Not this app at the published version. Deleted; this build is never tried again. */
    wrongApp,
    /** Signed with another key, so Android would refuse it. Deleted; this build is never tried again. */
    signer,
    /** The download couldn't be saved. Tried again at the next check. */
    storage,
    /** Android's installer refused it or it was cancelled. Tried again at the next check. */
    installer,
}

/** Where this Gateway's own update is. */
sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data class Downloading(val release: Release, val done: Long) : UpdatePhase
    /** Downloaded and checked. Installs once this Pixel is [Quiet.idle]. */
    data class Ready(val release: Release) : UpdatePhase
    /** Android's “Install unknown apps” is off for Link Gateway: installs once the owner allows it. */
    data class NeedsPermission(val release: Release) : UpdatePhase
    /** Handed to Android's installer. Its end replaces this process. */
    data class Installing(val release: Release) : UpdatePhase
    /** Android asks the owner to confirm the update. */
    data class NeedsYou(val release: Release) : UpdatePhase
    data class Failed(val release: Release, val problem: UpdateProblem) : UpdatePhase
}

val UpdatePhase.release: Release? get() = when (this) {
    UpdatePhase.Idle -> null
    is UpdatePhase.Downloading -> release
    is UpdatePhase.Ready -> release
    is UpdatePhase.NeedsPermission -> release
    is UpdatePhase.Installing -> release
    is UpdatePhase.NeedsYou -> release
    is UpdatePhase.Failed -> release
}

data class UpdateState(
    val installedName: String,
    val installedCode: Long,
    /** False in test builds, which a release can't update: those are updated by hand. */
    val automatic: Boolean = true,
    /** When Link last answered a check, or was asked and didn't (wall clock). */
    val checkedMs: Long? = null,
    /** Whether that last check reached Link. */
    val reached: Boolean? = null,
    val phase: UpdatePhase = UpdatePhase.Idle,
)

/**
 * What may hold an install back. An update ends this process, so it waits for no call, nothing
 * waiting in either direction (known only after the first unlock), nobody at the screen and no
 * backup guard: [held] while a Whombat box runs on this Pixel's connection.
 */
data class Quiet(
    val inCall: Boolean,
    val textsWaiting: Boolean?,
    val screenOpen: Boolean,
    val unlocked: Boolean,
    val held: Boolean = false,
) {
    val idle: Boolean get() = unlocked && !inCall && textsWaiting == false && !screenOpen && !held
}

/** Link's update requests, with the pairing's credential and binding ([PixelGateway]). */
interface UpdateSource {
    fun release(): Offer
    fun download(release: Release, sink: OutputStream, progress: (Long) -> Unit): Fetch
}

/** The updater's small, non-secret memory, in credential-protected storage. */
interface UpdateMarks {
    var checkedMs: Long?
    /** A build refused for good ([UpdateProblem.wrongApp], [UpdateProblem.signer]): `<sha256> <problem>`. */
    var refused: String?
}

/** Android's side: the install permission, the APK's identity and signer, and the installer session. */
interface UpdateInstaller {
    /** Android's “Install unknown apps” is on for Link Gateway. */
    fun allowed(): Boolean
    /** Null when [apk] is this app's package at [release]'s version, signed like this app; else why not. */
    fun check(apk: File, release: Release): UpdateProblem?
    /** Hands [apk] to Android's installer. Its outcome comes back through [SelfUpdate.installed]. */
    fun install(apk: File, release: Release)
}

enum class InstallResult { success, needsYou, aborted, failed }

/** The updater's rules, free of Android (contract README, "Updates"). */
object UpdateRules {
    /** The release package: test builds have another and are never updated by Link. */
    const val PACKAGE = "nl.digitalpals.link.gateway"
    const val CHECK_MS = 60 * 60_000L
    /** A new process checks unless it checked this recently (a crash loop or quick restarts). */
    const val START_GAP_MS = 15 * 60_000L
    /** Opening the screen checks unless it checked this recently. */
    const val OPEN_GAP_MS = 60_000L

    /** A check is due when there was none, [gap] has passed, or the clock went back. */
    fun due(last: Long?, now: Long, gap: Long): Boolean = last == null || now < last || now - last >= gap

    fun newer(release: Release, installedCode: Long): Boolean = release.versionCode > installedCode

    fun apkName(release: Release) = "gateway-${release.versionCode}.apk"

    /** The download against the release: its exact size and SHA-256. Null when it matches. */
    fun verify(file: File, release: Release): UpdateProblem? {
        if (!file.isFile || file.length() != release.sizeBytes) return UpdateProblem.damaged
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return if (hex == release.sha256) null else UpdateProblem.damaged
    }

    /**
     * The APK may replace the installed app only when signed like it: the same signer set, or (key
     * rotation) the installed signer in the APK's signing history. Values are SHA-256 digests of
     * the certificates.
     */
    fun signersMatch(installed: Set<String>, apkCurrent: Set<String>, apkHistory: Set<String>): Boolean {
        if (installed.isEmpty() || apkCurrent.isEmpty()) return false
        if (installed == apkCurrent) return true
        return installed.size == 1 && apkCurrent.size == 1 && installed.first() in apkHistory
    }

    /** The APK as Android reads it, against the release and this app. */
    fun identity(packageName: String?, versionCode: Long, versionName: String?, release: Release): Boolean =
        packageName == PACKAGE && versionCode == release.versionCode && versionName == release.versionName
}

/**
 * Gateway's updater: asks Link for a newer Gateway, downloads it into [dir], checks its size,
 * SHA-256, package, version and signer, and installs it only while this Pixel is idle
 * ([Quiet.idle]), like the Link app. All work runs on [executor], one step at a time; [state] may
 * be read from any thread. Nothing here changes routes or the pairing.
 */
class SelfUpdate(
    private val source: UpdateSource,
    private val marks: UpdateMarks,
    private val installer: UpdateInstaller,
    /** Where downloads go, in credential-protected storage: asked only after the first unlock. */
    private val folder: () -> File,
    installedName: String,
    installedCode: Long,
    automatic: Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val executor: Executor = Executors.newSingleThreadExecutor(),
    /** Recheck the live backup guard after a potentially slow download and verification. */
    private val whenAvailable: (() -> Unit) -> Boolean = { it(); true },
    /** After each change of phase (not of progress), on [executor]. */
    private val changed: (UpdatePhase) -> Unit = {},
) {
    @Volatile var state = UpdateState(installedName, installedCode, automatic)
        private set

    private val dir get() = folder()
    private val queued = AtomicBoolean(false)
    /** The first step of this process ran. */
    private var started = false
    /** The owner opened the screen, or Link published another build during a download: check soon. */
    @Volatile private var soon = false

    private var phase: UpdatePhase
        get() = state.phase
        set(value) {
            val before = state.phase
            state = state.copy(phase = value)
            if (before::class != value::class || before.release != value.release) changed(value)
        }

    /** One step after each check with Link: check when due, then install when idle. Never queues twice. */
    fun tick(quiet: Quiet) {
        if (!state.automatic || !queued.compareAndSet(false, true)) return
        executor.execute {
            queued.set(false)
            try {
                step(quiet)
            } catch (_: RuntimeException) {
                // Storage or the marks failed: never leave a download showing.
                (phase as? UpdatePhase.Downloading)?.let { phase = UpdatePhase.Failed(it.release, UpdateProblem.storage) }
            }
        }
    }

    /** The owner opened the screen: check at the next step unless one ran in the last minute. */
    fun opened() {
        soon = true
    }

    /**
     * Link's check_update command: one step that checks Link now, past the wait between checks, then
     * installs when [quiet] allows, as [tick] would. [done] gets how it went, on [executor].
     */
    fun checkNow(quiet: Quiet, done: (CommandOutcome) -> Unit) {
        if (!state.automatic) return done(CommandOutcome.unsupported)
        executor.execute {
            val outcome = try {
                checkedNow(quiet)
            } catch (_: RuntimeException) {
                (phase as? UpdatePhase.Downloading)?.let { phase = UpdatePhase.Failed(it.release, UpdateProblem.storage) }
                CommandOutcome.failed
            }
            done(outcome)
        }
    }

    private fun checkedNow(quiet: Quiet): CommandOutcome {
        // Downloads and the marks live in credential-protected storage.
        if (!quiet.unlocked) return CommandOutcome.failed
        begin()
        val offer = check()
        install(quiet)
        return when {
            offer is Offer.Available && UpdateRules.newer(offer.release, state.installedCode) -> when (phase) {
                is UpdatePhase.Installing -> CommandOutcome.update_installing
                is UpdatePhase.Ready, is UpdatePhase.NeedsPermission, is UpdatePhase.NeedsYou -> CommandOutcome.update_waiting
                else -> CommandOutcome.failed
            }
            offer is Offer.Available || offer == Offer.None -> CommandOutcome.up_to_date
            else -> CommandOutcome.failed
        }
    }

    /** What Android's installer said. */
    fun installed(result: InstallResult) = executor.execute {
        val release = when (val p = phase) {
            is UpdatePhase.Installing -> p.release
            is UpdatePhase.NeedsYou -> p.release
            else -> return@execute
        }
        phase = when (result) {
            InstallResult.success -> UpdatePhase.Idle // Android replaces this process now.
            InstallResult.needsYou -> UpdatePhase.NeedsYou(release)
            InstallResult.aborted, InstallResult.failed -> UpdatePhase.Failed(release, UpdateProblem.installer)
        }
    }

    private fun step(quiet: Quiet) {
        // Downloads and the marks live in credential-protected storage.
        if (!quiet.unlocked) return
        val gap = when {
            soon -> UpdateRules.OPEN_GAP_MS
            !started -> UpdateRules.START_GAP_MS
            else -> UpdateRules.CHECK_MS
        }
        soon = false
        begin()
        if (UpdateRules.due(marks.checkedMs, now(), gap)) check()
        install(quiet)
    }

    /** The first step of this process: the last check's time, and downloads it has caught up with go. */
    private fun begin() {
        if (started) return
        started = true
        state = state.copy(checkedMs = marks.checkedMs)
        clean(keep = null, installedOnly = true)
    }

    private fun check(): Offer {
        val offer = try { source.release() } catch (_: RuntimeException) { Offer.Failed }
        val at = now()
        marks.checkedMs = at
        state = state.copy(checkedMs = at, reached = offer != Offer.Failed)
        val waiting = phase is UpdatePhase.Installing || phase is UpdatePhase.NeedsYou
        when (offer) {
            is Offer.Available -> when {
                UpdateRules.newer(offer.release, state.installedCode) -> prepare(offer.release)
                !waiting -> forget()
            }
            Offer.None -> if (!waiting) forget()
            Offer.Unpaired, Offer.Failed -> Unit
        }
        return offer
    }

    private fun forget() {
        phase = UpdatePhase.Idle
        clean(keep = null)
    }

    /** Downloads and checks [release] unless this Pixel holds it already. */
    private fun prepare(release: Release) {
        when (val p = phase) {
            is UpdatePhase.Ready, is UpdatePhase.NeedsPermission, is UpdatePhase.Installing, is UpdatePhase.NeedsYou ->
                if (p.release == release) return
            else -> Unit
        }
        marks.refused?.split(' ')?.takeIf { it.size == 2 && it[0] == release.sha256 }?.let { (_, problem) ->
            phase = UpdatePhase.Failed(release, UpdateProblem.entries.firstOrNull { it.name == problem } ?: UpdateProblem.signer)
            return
        }
        val apk = File(dir, UpdateRules.apkName(release))
        val part = File(dir, UpdateRules.apkName(release) + ".part")
        val stored = try {
            dir.mkdirs()
            clean(keep = release)
            apk.isFile && UpdateRules.verify(apk, release) == null
        } catch (_: Exception) { false }
        if (!stored) {
            phase = UpdatePhase.Downloading(release, 0)
            val step = release.sizeBytes / 100 + 1
            var shown = 0L
            val fetch = try {
                apk.delete()
                part.outputStream().use { out ->
                    source.download(release, out) { done ->
                        if (done / step != shown) {
                            shown = done / step
                            state = state.copy(phase = UpdatePhase.Downloading(release, done))
                        }
                    }
                }
            } catch (_: Exception) {
                part.delete()
                phase = UpdatePhase.Failed(release, UpdateProblem.storage)
                return
            }
            when (fetch) {
                Fetch.done -> Unit
                Fetch.changed -> {
                    // Link published another build since the check: ask again at the next step.
                    part.delete()
                    soon = true
                    marks.checkedMs = null
                    phase = UpdatePhase.Idle
                    return
                }
                Fetch.none -> {
                    part.delete()
                    forget()
                    return
                }
                Fetch.unpaired, Fetch.failed -> {
                    part.delete()
                    phase = UpdatePhase.Failed(release, UpdateProblem.download)
                    return
                }
            }
            val problem = try { UpdateRules.verify(part, release) } catch (_: Exception) { UpdateProblem.storage }
            if (problem != null || !part.renameTo(apk)) {
                part.delete()
                phase = UpdatePhase.Failed(release, problem ?: UpdateProblem.storage)
                return
            }
        }
        val problem = try { installer.check(apk, release) } catch (_: Exception) { UpdateProblem.wrongApp }
        if (problem != null) {
            apk.delete()
            if (problem == UpdateProblem.wrongApp || problem == UpdateProblem.signer) marks.refused = "${release.sha256} ${problem.name}"
            phase = UpdatePhase.Failed(release, problem)
            return
        }
        phase = UpdatePhase.Ready(release)
    }

    /** Installs a checked download once this Pixel is idle and Android allows it. */
    private fun install(quiet: Quiet) {
        val release = when (val p = phase) {
            is UpdatePhase.Ready -> p.release
            is UpdatePhase.NeedsPermission -> p.release
            else -> return
        }
        if (!installer.allowed()) {
            phase = UpdatePhase.NeedsPermission(release)
            return
        }
        if (!quiet.idle) {
            phase = UpdatePhase.Ready(release)
            return
        }
        val apk = File(dir, UpdateRules.apkName(release))
        // Checked again right before it goes to Android: the file is this Pixel's own, but cheap to verify.
        if (try { UpdateRules.verify(apk, release) } catch (_: Exception) { UpdateProblem.storage } != null) {
            apk.delete()
            soon = true
            marks.checkedMs = null
            phase = UpdatePhase.Idle
            return
        }
        try {
            val started = whenAvailable {
                phase = UpdatePhase.Installing(release)
                installer.install(apk, release)
            }
            if (!started) phase = UpdatePhase.Ready(release)
        } catch (_: Exception) {
            phase = UpdatePhase.Failed(release, UpdateProblem.installer)
        }
    }

    /**
     * Deletes downloads other than [keep]'s. With [installedOnly], only those this Gateway has
     * caught up with, and unfinished ones.
     */
    private fun clean(keep: Release?, installedOnly: Boolean = false) {
        dir.listFiles()?.forEach { f ->
            val code = NAME.matchEntire(f.name)?.groupValues?.get(1)?.toLongOrNull()
            val stale = when {
                code == null -> true
                installedOnly -> code <= state.installedCode || f.name.endsWith(".part")
                keep != null -> f.name != UpdateRules.apkName(keep) && f.name != UpdateRules.apkName(keep) + ".part"
                else -> true
            }
            if (stale) f.delete()
        }
    }

    private companion object {
        val NAME = Regex("""^gateway-(\d{1,10})\.apk(\.part)?$""")
    }
}
