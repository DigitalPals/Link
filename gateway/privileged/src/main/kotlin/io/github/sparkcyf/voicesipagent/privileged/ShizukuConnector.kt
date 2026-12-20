// Modified by DigitalPals for Link Gateway, 2026-12-13. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.privileged

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import io.github.sparkcyf.voicesipagent.privileged.shell.PrivilegedService
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArrayList

/**
 * App-side lifecycle for the Shizuku UserService: waits for the Shizuku binder (it appears ~15 s
 * after boot via wireless debugging), checks permission, binds [PrivilegedService] and reports
 * every transition so the app can re-run setup when the service (re)connects.
 */
class ShizukuConnector internal constructor(
    private val backend: Backend,
    private val log: (String) -> Unit,
) {
    constructor(context: Context, log: (String) -> Unit) : this(ShizukuBackend(context.applicationContext), log)

    enum class State { STOPPED, SHIZUKU_NOT_RUNNING, PERMISSION_REQUIRED, PERMISSION_DENIED, BINDING, CONNECTED, ERROR }

    /** Shizuku as this app sees it, read without binding or prompting. */
    enum class Presence { NOT_RUNNING, UNSUPPORTED, NEEDS_OK, REFUSED, SHELL, ROOT, OTHER }

    fun interface Listener {
        fun onChanged(state: State, service: IPrivilegedService?)
    }

    internal interface Backend {
        fun pingBinder(): Boolean
        fun isPreV11(): Boolean
        fun version(): Int
        fun uid(): Int
        fun permissionGranted(): Boolean
        /** Android's rationale flag: true after the owner refused Link Gateway in Shizuku. */
        fun permissionRefused(): Boolean
        fun requestPermission(code: Int)
        fun addListeners(
            onBinderReceived: () -> Unit,
            onBinderDead: () -> Unit,
            onPermissionResult: (code: Int, granted: Boolean) -> Unit,
        )
        fun removeListeners()
        fun bind(onConnected: (IPrivilegedService?) -> Unit, onDisconnected: () -> Unit): Any
        fun unbind(handle: Any, remove: Boolean)
        fun isAlive(service: IPrivilegedService): Boolean
    }

    private class ShizukuBackend(app: Context) : Backend {
        private val args = Shizuku.UserServiceArgs(ComponentName(app.packageName, PrivilegedService::class.java.name))
            .daemon(false)
            .processNameSuffix("shell")
            .debuggable(false)
            .tag("${app.packageName}.privileged")
            // Restart the shell process whenever a new APK is installed so it never runs stale code.
            .version((app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime / 1000 % Int.MAX_VALUE).toInt())
        private var binderReceived: Shizuku.OnBinderReceivedListener? = null
        private var binderDead: Shizuku.OnBinderDeadListener? = null
        private var permissionResult: Shizuku.OnRequestPermissionResultListener? = null

        override fun pingBinder() = Shizuku.pingBinder()
        override fun isPreV11() = Shizuku.isPreV11()
        override fun version() = Shizuku.getVersion()
        override fun uid() = Shizuku.getUid()
        override fun permissionGranted() = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        override fun permissionRefused() = Shizuku.shouldShowRequestPermissionRationale()
        override fun requestPermission(code: Int) = Shizuku.requestPermission(code)

        override fun addListeners(
            onBinderReceived: () -> Unit,
            onBinderDead: () -> Unit,
            onPermissionResult: (code: Int, granted: Boolean) -> Unit,
        ) {
            val received = Shizuku.OnBinderReceivedListener { onBinderReceived() }
            val dead = Shizuku.OnBinderDeadListener { onBinderDead() }
            val result = Shizuku.OnRequestPermissionResultListener { code, grant ->
                onPermissionResult(code, grant == PackageManager.PERMISSION_GRANTED)
            }
            binderReceived = received
            binderDead = dead
            permissionResult = result
            Shizuku.addBinderDeadListener(dead)
            Shizuku.addRequestPermissionResultListener(result)
            Shizuku.addBinderReceivedListenerSticky(received)
        }

        override fun removeListeners() {
            binderReceived?.let(Shizuku::removeBinderReceivedListener)
            binderDead?.let(Shizuku::removeBinderDeadListener)
            permissionResult?.let(Shizuku::removeRequestPermissionResultListener)
            binderReceived = null
            binderDead = null
            permissionResult = null
        }

        override fun bind(onConnected: (IPrivilegedService?) -> Unit, onDisconnected: () -> Unit): Any {
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
                    val svc = if (binder != null && binder.pingBinder()) IPrivilegedService.Stub.asInterface(binder) else null
                    onConnected(svc)
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    onDisconnected()
                }
            }
            Shizuku.bindUserService(args, conn)
            return conn
        }

        override fun unbind(handle: Any, remove: Boolean) {
            Shizuku.unbindUserService(args, handle as ServiceConnection, remove)
        }

        override fun isAlive(service: IPrivilegedService) = service.asBinder()?.pingBinder() == true
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    @Volatile var state = State.SHIZUKU_NOT_RUNNING; private set
    @Volatile var service: IPrivilegedService? = null; private set
    @Volatile var detail: String = ""; private set
    @Volatile private var started = false
    private var rootAudio = false
    private var generation = 0L
    private var connection: Any? = null

    @Synchronized
    private fun onConnected(epoch: Long, svc: IPrivilegedService?) {
        if (!started || generation != epoch) return
        if (svc == null) {
            set(State.ERROR, null, "UserService binder dead")
            return
        }
        val uid = try { svc.uid } catch (e: Exception) { -1 }
        if (!allowedHelper(uid, rootAudio) || uid != runCatching { backend.uid() }.getOrNull()) {
            set(State.ERROR, null, "unexpected privileged uid $uid")
            return
        }
        set(State.CONNECTED, svc, "uid $uid")
    }

    @Synchronized
    private fun onDisconnected(epoch: Long) {
        if (!started || generation != epoch) return
        connection = null
        set(State.ERROR, null, "UserService disconnected")
        // The next fresh poll schedules recovery. Never loop inside a death callback.
    }

    @Synchronized
    fun start(allowRootAudio: Boolean = false) {
        if (started) return
        rootAudio = allowRootAudio
        started = true
        generation++
        set(State.SHIZUKU_NOT_RUNNING, null, "waiting for Shizuku")
        backend.addListeners(
            onBinderReceived = ::onBinder,
            onBinderDead = {
                synchronized(this) {
                    if (started) {
                        generation++
                        connection = null
                        set(State.SHIZUKU_NOT_RUNNING, null, "Shizuku binder died")
                    }
                }
            },
            onPermissionResult = { code, granted ->
                synchronized(this) {
                    if (!started || code != PERMISSION_REQUEST) return@addListeners
                    if (granted) onBinder() else set(State.PERMISSION_DENIED, null, "denied in Shizuku")
                }
            },
        )
    }

    /** Removes this app's listeners and helper; the shared Shizuku server is left running. */
    @Synchronized
    fun stop() {
        if (!started && state == State.STOPPED) return
        started = false
        generation++
        backend.removeListeners()
        runCatching { service?.closeCallAudio() }.onFailure { log("shizuku: audio cleanup failed: ${it.message}") }
        val bound = connection
        connection = null
        if (bound != null) {
            // Clear the client connection synchronously before killing the helper. Otherwise a
            // rapid restart can reuse the old connection while its death callback is still queued.
            runCatching { backend.unbind(bound, false) }
                .onFailure { log("shizuku: connection removal failed: ${it.message}") }
            runCatching { backend.unbind(bound, true) }
                .onFailure { log("shizuku: helper removal failed: ${it.message}") }
        }
        set(State.STOPPED, null, "takeover off")
    }

    /** Reads Shizuku's binder and Link Gateway's permission there. Starts nothing. */
    fun presence(): Presence = try {
        when {
            !backend.pingBinder() -> Presence.NOT_RUNNING
            backend.isPreV11() || backend.version() < 13 -> Presence.UNSUPPORTED
            !backend.permissionGranted() -> if (backend.permissionRefused()) Presence.REFUSED else Presence.NEEDS_OK
            else -> when (backend.uid()) {
                SHELL_UID -> Presence.SHELL
                ROOT_UID -> Presence.ROOT
                else -> Presence.OTHER
            }
        }
    } catch (_: RuntimeException) { Presence.UNSUPPORTED }

    /** The running Shizuku server's UID, or null when it isn't running. */
    fun serverUid(): Int? = runCatching { if (backend.pingBinder()) backend.uid() else null }.getOrNull()

    /** Shizuku runs, allowed Link Gateway, and runs as an identity this consent accepts. */
    fun authorized(rootAllowed: Boolean): Boolean = runCatching {
        backend.pingBinder() && backend.permissionGranted() && allowedHelper(backend.uid(), rootAllowed)
    }.getOrDefault(false)

    /**
     * Shows Shizuku's own prompt unless the owner already refused it there. Works without [start];
     * the request code makes a started connector bind as soon as access is granted.
     */
    fun prompt() {
        try {
            if (backend.pingBinder() && !backend.permissionGranted() && !backend.permissionRefused()) {
                backend.requestPermission(PERMISSION_REQUEST)
            }
        } catch (_: RuntimeException) {
            // Shizuku went away; Status shows it.
        }
    }

    fun addListener(l: Listener) {
        listeners.addIfAbsent(l)
        l.onChanged(state, service)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    /** Rechecks binder and grant state (e.g. after permission is changed inside the Shizuku app). */
    @Synchronized
    fun refresh() {
        if (!started || state == State.BINDING || state == State.ERROR) return
        val existing = service
        if (state == State.CONNECTED && existing != null && backend.isAlive(existing)) return
        onBinder()
    }

    /** Asks Shizuku for permission (shows Shizuku's dialog). Call from the UI. */
    @Synchronized
    fun requestPermission() {
        if (!started) return
        try {
            if (!backend.pingBinder()) return set(State.SHIZUKU_NOT_RUNNING, null, "start Shizuku first")
            if (backend.permissionGranted()) bind()
            else backend.requestPermission(PERMISSION_REQUEST)
        } catch (e: RuntimeException) {
            set(State.ERROR, null, "permission request failed: ${e.message}")
        }
    }

    @Synchronized
    private fun onBinder() {
        if (!started) return
        try {
            if (!backend.pingBinder()) return set(State.SHIZUKU_NOT_RUNNING, null, "start Shizuku first")
            if (backend.isPreV11() || backend.version() < 13) return set(State.ERROR, null, "Shizuku v13+ required")
            if (backend.permissionGranted()) bind()
            else if (state != State.PERMISSION_DENIED) set(State.PERMISSION_REQUIRED, null, "grant access in Shizuku")
        } catch (e: RuntimeException) {
            set(State.ERROR, null, "Shizuku check failed: ${e.message}")
        }
    }

    private fun bind() {
        if (!started || state == State.BINDING) return
        if (!allowedHelper(backend.uid(), rootAudio)) {
            return set(State.ERROR, null, "Shizuku mode not enabled")
        }
        val existing = service
        if (state == State.CONNECTED && existing != null && backend.isAlive(existing)) return
        val stale = connection
        connection = null
        if (stale != null) {
            runCatching { backend.unbind(stale, false) }
                .onFailure { log("shizuku: stale connection removal failed: ${it.message}") }
        }
        set(State.BINDING, null, "binding UserService")
        val epoch = ++generation
        var disconnected = false
        try {
            val bound = backend.bind(
                onConnected = { svc -> onConnected(epoch, svc) },
                onDisconnected = {
                    disconnected = true
                    onDisconnected(epoch)
                },
            )
            if (started && generation == epoch && !disconnected) connection = bound
        } catch (e: RuntimeException) {
            set(State.ERROR, null, "bindUserService failed: ${e.message}")
        }
    }

    private fun set(s: State, svc: IPrivilegedService?, why: String) {
        if (s == state && svc === service && why == detail) return
        state = s
        service = svc
        detail = why
        log("shizuku: $s ($why)")
        listeners.forEach { it.onChanged(s, svc) }
    }

    companion object {
        private const val SHELL_UID = 2000
        private const val ROOT_UID = 0

        fun allowedHelper(uid: Int, rootAudio: Boolean) = uid == SHELL_UID || uid == ROOT_UID && rootAudio

        /** Requests with any other code are ignored here, so callers must use this one. */
        const val PERMISSION_REQUEST = 4101
    }
}
