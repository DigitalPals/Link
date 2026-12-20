// Modified by DigitalPals for Link Gateway, 2026-12-15. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.privileged.shell

import android.content.Context
import android.annotation.SuppressLint
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.github.sparkcyf.voicesipagent.privileged.ChargeLevels
import io.github.sparkcyf.voicesipagent.privileged.HealthKeys
import io.github.sparkcyf.voicesipagent.privileged.CallAudioStatus
import io.github.sparkcyf.voicesipagent.privileged.IPrivilegedService
import io.github.sparkcyf.voicesipagent.privileged.MobileReconnect
import io.github.sparkcyf.voicesipagent.privileged.SimLock
import io.github.sparkcyf.voicesipagent.privileged.TapTiming
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * The privileged helper: a Shizuku UserService (shell or root), or hosted by [RootHelperService]
 * in libsu's root process. Only the owning app (same uid that bound us) may call in.
 */
class PrivilegedService(context: Context) : IPrivilegedService.Stub() {
    private val appUid = context.applicationInfo.uid
    private val appPackage = context.packageName
    private val shellCtx = ShellEnv.shellContext(context)
    @Volatile private var tap: CallAudioTap? = null
    @Volatile private var lastTapTiming: TapTiming? = null
    private var lastTapStats = "no tap yet"
    private var lastBackend = ""
    private var lastRecoveryDetail = ""
    /** Set by the app from its per-device record; applies from the next tap. */
    @Volatile private var directMuteBlocked = false
    private val audioManager by lazy { ShellEnv.audioManager(shellCtx) }
    /** Never held while taking the service or tap monitors (tap close calls back in). */
    private val muteLock = Any()
    private var muteTapOwner: Any? = null
    private val localOutputMute by lazy {
        LocalOutputMute(object : LocalOutputMute.AudioControl {
            override val mode get() = audioManager.mode
            override val voiceCallMuted get() = audioManager.isStreamMute(AudioManager.STREAM_VOICE_CALL)
            @SuppressLint("WrongConstant")
            override fun requestMode(mode: Int) { audioManager.mode = mode }
            override fun requestVoiceCallMute(muted: Boolean) {
                // The helper holds MODIFY_PHONE_STATE. This mutes output without changing the saved
                // volume index; Telecom separately owns microphone mute. Stream mute is global and,
                // unlike a mode request, is not automatically removed on abrupt helper-process death.
                audioManager.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL,
                    if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
            }
            override fun awaitMode(wanted: Int) = this@PrivilegedService.awaitMode(wanted)
            override fun awaitVoiceCallMute(wanted: Boolean): Boolean {
                val end = SystemClock.elapsedRealtime() + 600
                var observed = voiceCallMuted
                while (observed != wanted && SystemClock.elapsedRealtime() < end) {
                    SystemClock.sleep(10)
                    observed = voiceCallMuted
                }
                return observed
            }
        })
    }

    private val callAccess by lazy { CallAccessSetup(RootCallAccess(UserHandleCompat.userId(appUid))) }

    init {
        Log.i(TAG, "created")
        // Identity only, for the on-device probe: who the helper runs as and whom audio is attributed to.
        Log.i(TAG, "probe helper ${identity()}")
    }

    private fun identity(): String {
        val label = runCatching { File("/proc/self/attr/current").readText().trim('\u0000', '\n', ' ') }.getOrDefault("unknown")
        val attribution = if (Build.VERSION.SDK_INT >= 31) runCatching {
            shellCtx.attributionSource.let { "uid${it.uid}/${it.packageName ?: "-"}" }
        }.getOrDefault("unknown") else "process"
        return "uid=${Process.myUid()} context=$label attribution=$attribution sdk=${Build.VERSION.SDK_INT}"
    }

    private fun enforceCaller(pkg: String? = null) {
        val caller = Binder.getCallingUid()
        if (caller != appUid && caller != Process.myUid()) throw SecurityException("caller not allowed")
        if (pkg != null && pkg != appPackage) throw SecurityException("package not allowed")
    }

    override fun destroy() {
        enforceCaller()
        Log.i(TAG, "destroy")
        closeCallAudio()
        exitProcess(0)
    }

    override fun getUid(): Int { enforceCaller(); return Process.myUid() }

    override fun voiceHealth(packageName: String): Bundle {
        enforceCaller(packageName)
        return asHelper {
            val capabilities = AudioCapabilities.inspect(shellCtx)
            Bundle().apply {
                putBoolean(HealthKeys.MANAGE_ONGOING_CALLS, appOpAllowed(packageName))
                putBoolean(HealthKeys.COMPANION_OVERRIDE, companionOverridden(packageName))
                putBoolean(HealthKeys.REDIRECT_AUDIO, capabilities.redirect &&
                    ShellEnv.isPstnCallAudioInterceptable() == true)
                putBoolean(HealthKeys.DIRECT_AUDIO, capabilities.direct &&
                    audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .any { it.type == android.media.AudioDeviceInfo.TYPE_TELEPHONY })
            }
        }
    }

    override fun setUpCallAccess(packageName: String): Bundle {
        enforceCaller(packageName)
        // Shizuku keeps the manual, owner-run setup from the voice guide.
        check(Process.myUid() == 0) { "Call access setup needs the root helper" }
        return asHelper {
            callAccess.ensure(packageName).also { Log.i(TAG, "probe setup ${it.summary()}") }.toBundle()
        }
    }

    override fun simLock(subscription: Int): Int {
        enforceCaller()
        // Root only: the PIN setting is privileged phone state. Shizuku's shell helper says "not known".
        if (Process.myUid() != 0) return SimLock.UNKNOWN
        return asHelper { SimLock.read(shellCtx, subscription) }
    }

    override fun chargeLevels(): IntArray {
        enforceCaller()
        // Root only: the charger's nodes are root's. Shizuku's shell helper reads nothing.
        if (Process.myUid() != 0) return IntArray(0)
        return asHelper { ChargeLevels.read(ChargeLevels.Sysfs) ?: IntArray(0) }
    }

    override fun setChargeLevels(stop: Int, start: Int): Boolean {
        enforceCaller()
        check(Process.myUid() == 0) { "Charge levels need the root helper" }
        if (!ChargeLevels.valid(stop, start)) return false
        return asHelper { ChargeLevels.write(ChargeLevels.Sysfs, stop, start) }
    }

    override fun reconnectMobileNetwork(): Boolean {
        enforceCaller()
        check(Process.myUid() == 0) { "Reconnecting needs the root helper" }
        return asHelper {
            MobileReconnect.cycle({ command ->
                ShellEnv.run(*command.toTypedArray(), timeoutSec = 10).takeIf { it.exit == 0 }?.out
            })
        }
    }

    override fun endMobileReconnect(): Boolean {
        enforceCaller()
        // Only off, with fixed commands: the shell user may do that too, so Shizuku can finish it.
        return asHelper {
            MobileReconnect.end({ command ->
                ShellEnv.run(*command.toTypedArray(), timeoutSec = 10).takeIf { it.exit == 0 }?.out
            })
        }
    }

    override fun injectedFrames(): Long {
        enforceCaller()
        return tap?.takeIf { it.isOpen }?.upFrames ?: -1
    }

    @Synchronized
    override fun openCallAudio(method: Int, sampleRate: Int): ParcelFileDescriptor {
        enforceCaller()
        closeCallAudio()
        synchronized(muteLock) {
            localOutputMute.beginCall(if (directMuteBlocked) "it previously stopped direct capture on this device" else null)
        }
        lastRecoveryDetail = ""
        lastTapTiming = null
        val owner = Any()
        val hooks = TapHooks(owner)
        val t = CallAudioTap(shellCtx, method, sampleRate, hooks)
        hooks.tap = t
        // Register before starting the worker threads so a tap that closes during open cannot later
        // acquire a mute lease. setLocalOutputMuted is serialized with open/close on the service.
        synchronized(muteLock) { muteTapOwner = owner }
        return try {
            asHelper {
                t.open {
                    synchronized(muteLock) {
                        if (muteTapOwner === owner) {
                            val state = localOutputMute.onTapOpened(method)
                            Log.i(TAG, "local output mute=$state")
                        }
                    }
                }.also {
                    tap = t
                    lastBackend = t.usedMethod
                }
            }
        } catch (e: Throwable) {
            lastTapStats = t.stats()
            lastTapTiming = t.timing()
            Log.w(TAG, "openCallAudio failed")
            throw IllegalStateException("Call audio unavailable")
        }
    }

    @Synchronized
    override fun closeCallAudio() {
        enforceCaller()
        tap?.let {
            it.close()
            lastTapStats = it.stats()
            lastTapTiming = it.timing()
            lastRecoveryDetail = it.recoveryDetail
        }
        tap = null
        // Also retries a restore that failed in the tap callback, or after an earlier close.
        restoreLocal("tap closed")
    }

    override fun audioStats(): String {
        enforceCaller()
        return tap?.stats() ?: lastTapStats
    }

    @Synchronized
    override fun callAudioStatus(): Bundle {
        enforceCaller()
        return asHelper {
            synchronized(muteLock) {
                CallAudioStatus(
                    active = tap?.isOpen == true,
                    backend = tap?.usedMethod ?: lastBackend,
                    muteRequested = localOutputMute.requested,
                    outputMute = localOutputMute.observedMute(),
                    muteDetail = localOutputMute.lastMuteResult,
                    ownsOutputChange = localOutputMute.ownsOutputChange,
                    restorationPending = localOutputMute.restorationPending,
                    restoreDetail = localOutputMute.lastRestoreResult,
                    voiceCallStreamMuted = runCatching {
                        audioManager.isStreamMute(AudioManager.STREAM_VOICE_CALL)
                    }.getOrNull(),
                    directMuteIncompatible = localOutputMute.directMuteIncompatible,
                    recoveryDetail = tap?.recoveryDetail ?: lastRecoveryDetail,
                    timing = tap?.timing() ?: lastTapTiming,
                ).toBundle()
            }
        }
    }

    @Synchronized
    override fun setLocalOutputMuted(muted: Boolean): String {
        enforceCaller()
        return asHelper { if (muted) muteLocal() else restoreLocal("requested") }
    }

    override fun setDirectOutputMuteBlocked(blocked: Boolean) {
        enforceCaller()
        directMuteBlocked = blocked
    }

    private inline fun <T> asHelper(block: () -> T): T {
        val token = Binder.clearCallingIdentity()
        return try { block() } finally { Binder.restoreCallingIdentity(token) }
    }

    private fun muteLocal(): String = synchronized(muteLock) {
        val current = tap
        if (current == null || muteTapOwner == null) return "no tap open"
        muteFor(current.usedMethod)
    }

    private fun muteFor(usedMethod: String): String {
        // Redirected taps keep working when mode 5 tears down the handset patches. Direct telephony
        // taps need IN_CALL to remain active, so silence only their voice-call output stream.
        return localOutputMute.mute(Build.VERSION.SDK_INT >= 33 && usedMethod.startsWith("redirection"))
    }

    /** Mute coordination for in-place tap recoveries; ignored once [owner]'s tap is no longer current. */
    private inner class TapHooks(private val owner: Any) : CallAudioTap.Hooks {
        @Volatile var tap: CallAudioTap? = null

        override fun withdrawMuteForCaptureFailure(failure: String): Boolean = asHelper {
            synchronized(muteLock) {
                if (muteTapOwner !== owner) return@synchronized false
                localOutputMute.withdrawForCaptureFailure(failure) ?: return@synchronized false
                Log.w(TAG, "local mute withdrawn after capture failure")
                true
            }
        }

        override fun beforeBackendSwitch() {
            asHelper { synchronized(muteLock) { if (muteTapOwner === owner) restoreLocal("audio backend switch") } }
        }

        override fun afterBackendSwitch(usedMethod: String) {
            asHelper {
                synchronized(muteLock) {
                    if (muteTapOwner === owner && localOutputMute.requested) muteFor(usedMethod)
                }
            }
        }

        override fun onClosed() = onTapClosed(owner, tap)
    }

    private fun onTapClosed(owner: Any, closedTap: CallAudioTap?) = asHelper {
        synchronized(muteLock) {
            if (muteTapOwner === owner) {
                closedTap?.let { lastTapTiming = it.timing() }
                muteTapOwner = null
                restoreLocal("tap closed")
                if (localOutputMute.requested) {
                    Log.i(TAG, "local output restore pending=${localOutputMute.restorationPending}")
                }
            }
        }
    }

    // Tap callbacks may run inside an app's Binder transaction. Always restore as the helper UID.
    private fun restoreLocal(why: String): String = asHelper {
        synchronized(muteLock) {
            localOutputMute.restore(why)
        }
    }

    /** Mode changes are applied asynchronously by AudioService; wait briefly for [want] (-1: leave redirect mode). */
    private fun awaitMode(want: Int): Int {
        fun satisfied(mode: Int) = if (want == -1) mode != LocalOutputMute.MODE_CALL_REDIRECT else mode == want
        var current = audioManager.mode
        if (satisfied(current)) return current
        if (Build.VERSION.SDK_INT >= 31) {
            val done = CountDownLatch(1)
            val listener = AudioManager.OnModeChangedListener { mode ->
                if (satisfied(mode)) done.countDown()
            }
            val registered = runCatching {
                audioManager.addOnModeChangedListener(Runnable::run, listener)
            }.isSuccess
            if (registered) {
                try {
                    current = audioManager.mode
                    if (satisfied(current)) return current
                    done.await(600, TimeUnit.MILLISECONDS)
                    return audioManager.mode
                } finally {
                    runCatching { audioManager.removeOnModeChangedListener(listener) }
                }
            }
        }
        val end = SystemClock.elapsedRealtime() + 600
        while (!satisfied(current) && SystemClock.elapsedRealtime() < end) {
            SystemClock.sleep(10)
            current = audioManager.mode
        }
        return current
    }

    private fun appOpAllowed(pkg: String) = CallAccessCommands.appOpAllowed(shellCtx, appUid, pkg)

    private fun companionOverridden(pkg: String) = CallAccessCommands.companionCount(pkg) > 0

    /** Fixed commands, run as the root helper after its caller check. */
    private class RootCallAccess(private val userId: Int) : CallAccessSetup.Platform {
        override fun readAppOp(packageName: String) = CallAccessCommands.readAppOp(packageName)
        override fun allowAppOp(packageName: String) =
            ShellEnv.run("appops", "set", packageName, "MANAGE_ONGOING_CALLS", "allow", timeoutSec = 5)
        override fun companion(packageName: String) = CallAccessCommands.companionCount(packageName) > 0
        override fun addCompanion(packageName: String) =
            ShellEnv.run("cmd", "telecom", "add-or-remove-call-companion-app", packageName, "1", timeoutSec = 5)
        override fun dialer(): String? =
            ShellEnv.run("cmd", "role", "get-role-holders", "--user", userId.toString(), DIALER_ROLE, timeoutSec = 5)
                .let { if (it.exit == 0) CallAccessCommands.firstHolder(it.out) else null }
    }

    companion object {
        private const val TAG = "VsaPrivileged"
        private const val DIALER_ROLE = "android.app.role.DIALER"
    }
}
