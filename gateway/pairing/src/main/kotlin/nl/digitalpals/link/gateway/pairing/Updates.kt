package nl.digitalpals.link.gateway.pairing

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest
import nl.digitalpals.link.gateway.DiagnosticLog
import nl.digitalpals.link.gateway.InstallResult
import nl.digitalpals.link.gateway.SelfUpdate
import nl.digitalpals.link.gateway.UpdateInstaller
import nl.digitalpals.link.gateway.UpdateMarks
import nl.digitalpals.link.gateway.UpdatePhase
import nl.digitalpals.link.gateway.UpdateProblem
import nl.digitalpals.link.gateway.UpdateRules
import nl.digitalpals.link.gateway.UpdateSource
import nl.digitalpals.link.gateway.contract.Release

/**
 * Link Gateway updating itself through Link, Android's side (contract README, "Updates"): the
 * installer session, the APK's identity and signer, the marks and the status notice.
 */
internal object Updates {
    /** PackageInstaller's own confirmation action (hidden in the SDK as ACTION_CONFIRM_INSTALL). */
    private const val CONFIRM_INSTALL = "android.content.pm.action.CONFIRM_INSTALL"
    /** The live loop's updater, for the installer's answer. */
    @Volatile private var current = WeakReference<SelfUpdate>(null)
    /** Android's confirmation screen, when its installer asks the owner after all. Shown with the screen. */
    @Volatile private var confirm: Intent? = null

    fun create(app: Context, source: UpdateSource): SelfUpdate {
        val info = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        return SelfUpdate(
            source = source,
            marks = PrefsMarks(app),
            installer = SessionInstaller(app),
            folder = { File(app.noBackupFilesDir, "updates") },
            installedName = info?.versionName.orEmpty(),
            installedCode = info?.longVersionCode ?: 0,
            // A test build has another package: a release can't install over it.
            automatic = app.packageName == UpdateRules.PACKAGE,
            whenAvailable = { install -> UsbControl.get(app).runMaintenance(install) != null },
            changed = { phase ->
                DiagnosticLog.add(line(phase))
                notice(app, phase)
            },
        ).also { current = WeakReference(it) }
    }

    /** Android's “Install unknown apps” is on for Link Gateway. */
    fun allowed(app: Context) = app.packageManager.canRequestPackageInstalls()

    /** Each phase in fixed words, for Link's send_logs. Never a version, size or digest. */
    internal fun line(phase: UpdatePhase) = "update " + when (phase) {
        UpdatePhase.Idle -> "idle"
        is UpdatePhase.Downloading -> "downloading"
        is UpdatePhase.Ready -> "ready"
        is UpdatePhase.NeedsPermission -> "needs_permission"
        is UpdatePhase.Installing -> "installing"
        is UpdatePhase.NeedsYou -> "needs_you"
        is UpdatePhase.Failed -> "failed problem=${phase.problem.name}"
    }

    private fun notice(app: Context, phase: UpdatePhase) = Notices.update(app, when (phase) {
        is UpdatePhase.NeedsPermission -> R.string.nt_update_allow
        is UpdatePhase.NeedsYou -> R.string.nt_update_confirm
        else -> null
    })

    /** The screen opened: Android's confirmation, if its installer asked for one. Once. */
    fun confirmation(): Intent? = confirm?.takeIf { current.get()?.state?.phase is UpdatePhase.NeedsYou }
        .also { confirm = null }

    internal fun result(intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val result = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Only Android's own confirmation screen, never another activity.
                confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    ?.takeIf { it.action == CONFIRM_INSTALL }
                InstallResult.needsYou
            }
            PackageInstaller.STATUS_SUCCESS -> InstallResult.success
            PackageInstaller.STATUS_FAILURE_ABORTED -> InstallResult.aborted
            else -> InstallResult.failed
        }
        current.get()?.installed(result)
    }
}

/** The installer session's answer. Private: only Android, through this app's own PendingIntent, sends it. */
class UpdateResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updates.result(intent)
}

private class PrefsMarks(context: Context) : UpdateMarks {
    // Credential-protected: the updater reads it only after the first unlock.
    private val prefs by lazy { context.getSharedPreferences("gateway_update", Context.MODE_PRIVATE) }

    override var checkedMs: Long?
        get() = prefs.getLong(CHECKED, -1).takeIf { it >= 0 }
        set(value) = prefs.edit().apply { if (value == null) remove(CHECKED) else putLong(CHECKED, value) }.apply()

    override var refused: String?
        get() = prefs.getString(REFUSED, null)
        set(value) = prefs.edit().apply { if (value == null) remove(REFUSED) else putString(REFUSED, value) }.apply()

    private companion object {
        const val CHECKED = "checked_ms"
        const val REFUSED = "refused"
    }
}

/** Android's package installer, and the APK's identity and signer against this app. */
private class SessionInstaller(private val app: Context) : UpdateInstaller {
    private val pm: PackageManager get() = app.packageManager

    override fun allowed() = Updates.allowed(app)

    override fun check(apk: File, release: Release): UpdateProblem? {
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val archive = pm.getPackageArchiveInfo(apk.path, flags) ?: return UpdateProblem.wrongApp
        if (archive.packageName != app.packageName ||
            !UpdateRules.identity(archive.packageName, archive.longVersionCode, archive.versionName, release)
        ) return UpdateProblem.wrongApp
        val installed = runCatching { pm.getPackageInfo(app.packageName, flags) }.getOrNull() ?: return UpdateProblem.signer
        val (mine, _) = signers(installed)
        val (theirs, history) = signers(archive)
        return if (UpdateRules.signersMatch(mine, theirs, history)) null else UpdateProblem.signer
    }

    /** The current signers and the signing history, as SHA-256 hex of each certificate. */
    private fun signers(info: PackageInfo): Pair<Set<String>, Set<String>> {
        val s = info.signingInfo ?: return emptySet<String>() to emptySet()
        fun digest(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        val current = s.apkContentsSigners.orEmpty().map { digest(it.toByteArray()) }.toSet()
        val history = if (s.hasMultipleSigners()) emptySet() else s.signingCertificateHistory.orEmpty().map { digest(it.toByteArray()) }.toSet()
        return current to history
    }

    override fun install(apk: File, release: Release) {
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            // Link Gateway updating itself: Android installs it without asking anyone.
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("gateway.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 64 * 1024) }
                    session.fsync(out)
                }
                val intent = Intent(app, UpdateResult::class.java).setPackage(app.packageName)
                // Mutable: the installer adds its status. Explicit, to this app's private receiver only.
                val pending = PendingIntent.getBroadcast(app, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }
}
