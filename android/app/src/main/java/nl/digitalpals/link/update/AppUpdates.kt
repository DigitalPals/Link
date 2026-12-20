package nl.digitalpals.link.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.digitalpals.link.BuildConfig
import nl.digitalpals.link.LinkApp
import nl.digitalpals.link.api.AndroidAppRelease
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.domain.CallUi

private const val TAG = "LinkUpdate"

/**
 * The in-app updater wired to Android: the call service through [LinkApi],
 * the installer session, the unknown-apps permission and the call state.
 * One per process, in the app graph.
 */
class AppUpdates(
    private val context: Context,
    scope: CoroutineScope,
    api: () -> LinkApi?,
    private val call: StateFlow<CallUi?>,
) {
    private val installer = SessionInstaller(context)

    val updater = Updater(
        scope = scope,
        source = { api()?.let(::ApiUpdateSource) },
        marks = PrefsUpdateMarks(context),
        installer = installer,
        dir = File(context.cacheDir, "updates"),
        installedName = BuildConfig.VERSION_NAME,
        installedCode = BuildConfig.VERSION_CODE.toLong(),
        // Debug builds are signed with the debug key; release APKs can't install over them.
        autoChecks = !BuildConfig.DEBUG,
    )

    val state: StateFlow<UpdateState> get() = updater.state

    private val _confirm = MutableStateFlow<Intent?>(null)

    /** Android's "Do you want to update this app?" screen, waiting to be shown with the app in front and no call. */
    val confirm: StateFlow<Intent?> = _confirm

    init {
        scope.launch { call.collectLatest { updater.setCallActive(UpdateRules.callActive(it)) } }
    }

    fun start() {
        updater.start(foreground = {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        })
    }

    /** The confirmation screen was started (or isn't wanted any more). */
    fun confirmShown() {
        _confirm.value = null
    }

    /** Settings > Apps > Link > Install unknown apps. */
    fun unknownSourcesIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())

    internal fun onSessionResult(intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i(TAG, "install session status=$status")
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                _confirm.value = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                updater.onInstallStatus(InstallStatus.PendingUserAction)
            }
            PackageInstaller.STATUS_SUCCESS -> updater.onInstallStatus(InstallStatus.Success)
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                _confirm.value = null
                updater.onInstallStatus(InstallStatus.Aborted)
            }
            else -> {
                _confirm.value = null
                updater.onInstallStatus(InstallStatus.Failed(message))
            }
        }
    }
}

/** Receives the installer session's status (PendingIntent from [SessionInstaller.install]). */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        LinkApp.graph(context).updates.onSessionResult(intent)
    }
}

/** GET /v1/app/android and its APK over the app's pinned, token-authenticated client. */
private class ApiUpdateSource(private val api: LinkApi) : UpdateSource {
    override suspend fun release(): AndroidAppRelease = api.androidRelease()

    override suspend fun download(release: AndroidAppRelease, to: File, onProgress: (Long) -> Unit) {
        api.androidApk().use { response ->
            withContext(Dispatchers.IO) {
                to.parentFile?.mkdirs()
                response.body.byteStream().use { input ->
                    to.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            done += n
                            // Never store more than the manifest promised.
                            if (done > release.sizeBytes) throw IOException("download larger than published")
                            out.write(buf, 0, n)
                            onProgress(done)
                            ensureActive()
                        }
                    }
                }
            }
        }
    }
}

private class PrefsUpdateMarks(context: Context) : UpdateMarks {
    private val prefs = context.getSharedPreferences("link_update", Context.MODE_PRIVATE)

    override var lastCheckMs: Long?
        get() = prefs.getLong(KEY_CHECK, -1).takeIf { it >= 0 }
        set(value) = prefs.edit { if (value == null) remove(KEY_CHECK) else putLong(KEY_CHECK, value) }

    override var dismissedCode: Long?
        get() = prefs.getLong(KEY_DISMISSED, -1).takeIf { it >= 0 }
        set(value) = prefs.edit { if (value == null) remove(KEY_DISMISSED) else putLong(KEY_DISMISSED, value) }

    private companion object {
        const val KEY_CHECK = "last_check_ms"
        const val KEY_DISMISSED = "dismissed_version_code"
    }
}

/** The PackageInstaller session API, and the signer check against the installed app. */
private class SessionInstaller(private val context: Context) : UpdateInstaller {
    private val pm: PackageManager get() = context.packageManager

    override fun canRequestInstalls(): Boolean = pm.canRequestPackageInstalls()

    override fun checkApk(apk: File, release: AndroidAppRelease): String? {
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val archive = pm.getPackageArchiveInfo(apk.path, flags) ?: return "The download isn't an app Android can read. It was deleted."
        if (archive.packageName != context.packageName) return "The download is another app. It was deleted."
        if (archive.longVersionCode != release.versionCode) return "The download's version differs from what the server published. It was deleted."
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
            ?: return UpdateRules.SIGNER_MISMATCH
        val (installedNow, _) = signers(installed)
        val (apkNow, apkHistory) = signers(archive)
        return if (UpdateRules.signersMatch(installedNow, apkNow, apkHistory)) null else UpdateRules.SIGNER_MISMATCH
    }

    /** The current signers and the signing history, as SHA-256 hex of each certificate. */
    private fun signers(info: PackageInfo): Pair<Set<String>, Set<String>> {
        val s = info.signingInfo ?: return emptySet<String>() to emptySet()
        fun digest(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        val current = s.apkContentsSigners.orEmpty().map { digest(it.toByteArray()) }.toSet()
        val history = if (s.hasMultipleSigners()) emptySet() else s.signingCertificateHistory.orEmpty().map { digest(it.toByteArray()) }.toSet()
        return current to history
    }

    override fun install(apk: File) {
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            // Link updating itself, once it installed itself before: no confirmation needed.
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("link.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 64 * 1024) }
                    session.fsync(out)
                }
                val intent = Intent(context, UpdateInstallReceiver::class.java).setPackage(context.packageName)
                val pending = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }
}
