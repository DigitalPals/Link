package nl.digitalpals.link.update

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.digitalpals.link.api.AndroidAppRelease
import nl.digitalpals.link.api.ApiException

/** Where the update is (docs/android-app.md, "Updates"). */
sealed interface UpdatePhase {
    data object Idle : UpdatePhase

    data class Downloading(val done: Long, val total: Long) : UpdatePhase {
        val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
    }

    data object Verifying : UpdatePhase

    /** Downloaded and verified; installs once no call is active and the app is in front. */
    data object Ready : UpdatePhase

    /** Android's "Install unknown apps" is off for Link. */
    data object NeedsPermission : UpdatePhase

    /** Handed to Android's installer, which may ask the person to confirm. */
    data object Installing : UpdatePhase

    data class Failed(val message: String, val canRetry: Boolean = true) : UpdatePhase
}

data class UpdateState(
    val installedName: String,
    val installedCode: Long,
    /** False in debug builds: only Settings' "Check for updates" checks. */
    val autoChecks: Boolean = true,
    /** The published release when it is newer than this app. */
    val available: AndroidAppRelease? = null,
    val checking: Boolean = false,
    val lastCheckedMs: Long? = null,
    /** The last check couldn't reach the server (said only in Settings). */
    val checkFailed: Boolean = false,
    val phase: UpdatePhase = UpdatePhase.Idle,
    val dialogOpen: Boolean = false,
    /** The version whose banner was closed with "Not now". */
    val dismissedCode: Long? = null,
    /** A call is ringing, connecting or connected: the updater stays out of sight. */
    val callActive: Boolean = false,
) {
    val busy: Boolean get() = phase is UpdatePhase.Downloading || phase == UpdatePhase.Verifying || phase == UpdatePhase.Installing
}

/** The call service's update endpoints (contract 4.9). */
interface UpdateSource {
    suspend fun release(): AndroidAppRelease

    /** Streams the APK into [to], reporting the bytes written so far. */
    suspend fun download(release: AndroidAppRelease, to: File, onProgress: (Long) -> Unit)
}

/** The updater's small, non-secret memory. */
interface UpdateMarks {
    var lastCheckMs: Long?
    var dismissedCode: Long?
}

/** Android's side: the unknown-apps permission, the APK's signer, and the installer session. */
interface UpdateInstaller {
    fun canRequestInstalls(): Boolean

    /** Null when [apk] is this app's package at [release]'s version, signed like this app; else why not. */
    fun checkApk(apk: File, release: AndroidAppRelease): String?

    /** Commits an installer session; the outcome comes back through [Updater.onInstallStatus]. */
    fun install(apk: File)
}

sealed interface InstallStatus {
    data object PendingUserAction : InstallStatus
    data object Success : InstallStatus
    data object Aborted : InstallStatus
    data class Failed(val message: String?) : InstallStatus
}

/**
 * The in-app updater: checks the call service for a newer APK, downloads it
 * into [dir] when the person asks, verifies its size, SHA-256 and signer, and
 * installs it, never while a call is active (docs/android-app.md, "Updates").
 * A 404 or a network failure means "no update known", quietly.
 */
class Updater(
    private val scope: CoroutineScope,
    private val source: () -> UpdateSource?,
    private val marks: UpdateMarks,
    private val installer: UpdateInstaller,
    private val dir: File,
    installedName: String,
    installedCode: Long,
    autoChecks: Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) {
    private val _state = MutableStateFlow(
        UpdateState(
            installedName = installedName,
            installedCode = installedCode,
            autoChecks = autoChecks,
            lastCheckedMs = marks.lastCheckMs,
            dismissedCode = marks.dismissedCode,
        ),
    )
    val state: StateFlow<UpdateState> = _state

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    private fun apkFile(r: AndroidAppRelease) = File(dir, "link-${r.versionCode}.apk")
    private fun partFile(r: AndroidAppRelease) = File(dir, "link-${r.versionCode}.apk.part")

    /**
     * Removes downloads that are installed now, then checks when due: once at
     * start (unless one ran in the last 15 minutes) and every 6 hours while
     * [foreground] says the app is in front.
     */
    fun start(foreground: () -> Boolean, tickMs: Long = 15 * 60 * 1000L) {
        scope.launch(io) { cleanup(keep = null) }
        if (!_state.value.autoChecks) return
        scope.launch {
            if (UpdateRules.checkDue(marks.lastCheckMs, now(), UpdateRules.START_GAP_MS)) check()
            while (true) {
                delay(tickMs)
                if (foreground() && UpdateRules.checkDue(marks.lastCheckMs, now())) check()
            }
        }
    }

    /** One check now (Settings' "Check for updates", or when due). */
    fun check() {
        if (checkJob?.isActive == true) return
        val src = source() ?: return
        _state.update { it.copy(checking = true) }
        checkJob = scope.launch {
            var failed = false
            var release: AndroidAppRelease? = null
            try {
                release = src.release()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                // 404: nothing published, or a server without the endpoint. Other codes: no update known.
                failed = e.httpStatus != 404 && e.httpStatus != 401 && e.httpStatus != 403
            } catch (_: Exception) {
                failed = true
            }
            val at = now()
            marks.lastCheckMs = at
            _state.update { s ->
                val newer = release?.takeIf { UpdateRules.isNewer(it, s.installedCode) }
                // A download under way keeps its release; otherwise show what the server has now.
                val keep = s.busy || s.phase == UpdatePhase.Ready || s.phase == UpdatePhase.NeedsPermission
                s.copy(
                    checking = false,
                    lastCheckedMs = at,
                    checkFailed = failed,
                    available = when {
                        keep -> s.available
                        failed -> s.available
                        else -> newer
                    },
                    phase = if (keep || failed || newer == s.available) s.phase else UpdatePhase.Idle,
                )
            }
        }
    }

    fun setCallActive(active: Boolean) = _state.update { it.copy(callActive = active) }

    fun openDialog() {
        if (_state.value.available != null) _state.update { it.copy(dialogOpen = true) }
    }

    /** Hides the dialog; a download carries on. */
    fun closeDialog() = _state.update { it.copy(dialogOpen = false) }

    /** "Not now" on the banner: no banner again for this version. */
    fun dismissBanner() {
        val code = _state.value.available?.versionCode ?: return
        marks.dismissedCode = code
        _state.update { it.copy(dismissedCode = code) }
    }

    /** "Update": download, verify, then wait for a moment to install. */
    fun startUpdate() {
        val s = _state.value
        val release = s.available ?: return
        if (s.busy || downloadJob?.isActive == true) return
        _state.update { it.copy(dialogOpen = true) }
        if (s.phase == UpdatePhase.Ready || s.phase == UpdatePhase.NeedsPermission) return
        val src = source() ?: run {
            _state.update { it.copy(phase = UpdatePhase.Failed("Link isn't signed in.", canRetry = false)) }
            return
        }
        _state.update { it.copy(phase = UpdatePhase.Downloading(0, release.sizeBytes)) }
        downloadJob = scope.launch {
            val phase = try {
                download(src, release)
            } catch (e: CancellationException) {
                withContext(io) { partFile(release).delete() }
                throw e
            }
            _state.update { if (it.available == release) it.copy(phase = phase) else it }
        }
    }

    private suspend fun download(src: UpdateSource, release: AndroidAppRelease): UpdatePhase {
        val apk = apkFile(release)
        val part = partFile(release)
        val ready = withContext(io) {
            dir.mkdirs()
            cleanup(keep = release)
            apk.isFile && UpdateRules.verifyDownload(apk, release) == null
        }
        if (!ready) {
            try {
                var shown = -1L
                src.download(release, part) { done ->
                    // About one state change per percent.
                    val step = release.sizeBytes / 100 + 1
                    if (done / step != shown) {
                        shown = done / step
                        _state.update { it.copy(phase = UpdatePhase.Downloading(done, release.sizeBytes)) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                withContext(io) { part.delete() }
                return UpdatePhase.Failed(if (e.httpStatus == 404) "The update is no longer on the server." else "The server refused the download (${e.code}).")
            } catch (_: Exception) {
                withContext(io) { part.delete() }
                return UpdatePhase.Failed("The download stopped. Check the connection to the Link server and try again.")
            }
            _state.update { it.copy(phase = UpdatePhase.Verifying) }
            val problem = withContext(io) {
                UpdateRules.verifyDownload(part, release)?.also { part.delete() } ?: run {
                    apk.delete()
                    if (part.renameTo(apk)) null else "Couldn't store the download."
                }
            }
            if (problem != null) return UpdatePhase.Failed(problem)
        }
        _state.update { it.copy(phase = UpdatePhase.Verifying) }
        val signer = withContext(io) { installer.checkApk(apk, release)?.also { apk.delete() } }
        return if (signer != null) UpdatePhase.Failed(signer, canRetry = false) else UpdatePhase.Ready
    }

    /** Stops a download and forgets it. */
    fun cancel() {
        downloadJob?.cancel()
        downloadJob = null
        val release = _state.value.available
        scope.launch(io) { if (release != null) { partFile(release).delete(); apkFile(release).delete() } }
        _state.update { it.copy(phase = UpdatePhase.Idle, dialogOpen = false) }
    }

    /**
     * Installs a verified download, called with the app in front. Does nothing
     * while a call is active or the app is behind: the install (which ends
     * Link's process) waits for both.
     */
    fun install(foreground: Boolean) {
        val s = _state.value
        val release = s.available ?: return
        if (s.phase != UpdatePhase.Ready && s.phase != UpdatePhase.NeedsPermission) return
        if (!UpdateRules.mayInterrupt(s.callActive, foreground)) return
        if (!installer.canRequestInstalls()) {
            // Asked once: coming back without allowing it doesn't reopen a closed dialog.
            _state.update { it.copy(phase = UpdatePhase.NeedsPermission, dialogOpen = it.dialogOpen || s.phase != UpdatePhase.NeedsPermission) }
            return
        }
        val apk = apkFile(release)
        _state.update { it.copy(phase = UpdatePhase.Installing, dialogOpen = true) }
        scope.launch {
            val error = withContext(io) {
                if (!apk.isFile) return@withContext "The download is gone. Try again."
                runCatching { installer.install(apk) }.exceptionOrNull()?.let { "Android's installer refused it: ${it.message ?: it.javaClass.simpleName}" }
            }
            if (error != null) _state.update { it.copy(phase = UpdatePhase.Failed(error)) }
        }
    }

    /** "Try again" after a failure. */
    fun retry() {
        val release = _state.value.available ?: return
        scope.launch {
            val verified = withContext(io) { apkFile(release).isFile }
            if (verified) {
                _state.update { it.copy(phase = UpdatePhase.Ready, dialogOpen = true) }
            } else {
                _state.update { it.copy(phase = UpdatePhase.Idle) }
                startUpdate()
            }
        }
    }

    /** What Android's installer said about the session. */
    fun onInstallStatus(status: InstallStatus) {
        when (status) {
            InstallStatus.PendingUserAction -> _state.update { it.copy(phase = UpdatePhase.Installing) }
            InstallStatus.Success -> _state.update { it.copy(phase = UpdatePhase.Idle, available = null, dialogOpen = false) }
            InstallStatus.Aborted -> _state.update { it.copy(phase = UpdatePhase.Failed("The update was cancelled.")) }
            is InstallStatus.Failed -> _state.update {
                it.copy(phase = UpdatePhase.Failed("Android couldn't install the update" + (status.message?.let { m -> ": $m" } ?: ".")))
            }
        }
    }

    /** Deletes downloads other than [keep]'s (and every one when null that this app has caught up with). */
    private fun cleanup(keep: AndroidAppRelease?) {
        val installed = _state.value.installedCode
        dir.listFiles()?.forEach { f ->
            val code = Regex("""^link-(\d+)\.apk(\.part)?$""").find(f.name)?.groupValues?.get(1)?.toLongOrNull()
            val stale = when {
                code == null -> true
                keep != null -> code != keep.versionCode
                else -> code <= installed
            }
            if (stale) f.delete()
        }
    }
}
