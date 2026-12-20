// Modified by DigitalPals for Link Gateway, 2026-12-13. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.privileged

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import io.github.sparkcyf.voicesipagent.privileged.shell.RootHelperService
import java.io.File
import java.util.concurrent.Executors

/**
 * App-side lifecycle for the root helper: asks su for root (the root manager may show its own
 * prompt), then starts [RootHelperService] in a separate root process through libsu and binds the
 * same [IPrivilegedService] that Shizuku hosts. Only a helper that reports UID 0 is accepted.
 *
 * A refusal, or a helper that never answers, is kept until [retry] or the app restarts: polls must
 * not raise a new root prompt every few seconds, and libsu cannot start a second root process in a
 * process whose first start never answered.
 */
class RootConnector internal constructor(
    private val backend: Backend,
    private val log: (String) -> Unit,
) {
    constructor(context: Context, log: (String) -> Unit) : this(LibsuBackend(context.applicationContext), log)

    @Volatile internal var onConnected: (() -> Unit)? = null

    enum class State {
        STOPPED,
        /** Waiting for su, which may be showing the root manager's prompt. */
        ASKING,
        BINDING,
        CONNECTED,
        /** No su, or su refused Link Gateway. Kept until [retry]. */
        REFUSED,
        /** The helper never connected, or connected with the wrong identity. Kept until [retry]. */
        FAILED,
        /** A connected helper went away. The next start tries again. */
        LOST,
    }

    internal interface Backend {
        /** An executable su on PATH. Runs nothing, so no prompt. */
        fun suPresent(): Boolean
        /** Opens libsu's root shell, which may show the root manager's prompt. Blocks; never on main. */
        fun grant(): Boolean
        /** Runs [task] on a background thread. */
        fun async(task: () -> Unit)
        /** Runs [task] after [millis] on a background thread. */
        fun later(millis: Long, task: () -> Unit)
        fun bind(onConnected: (handle: Any, IPrivilegedService?) -> Unit, onDisconnected: () -> Unit): Any
        fun unbind(handle: Any)
        fun isAlive(service: IPrivilegedService): Boolean
    }

    @Volatile var state = State.STOPPED; private set
    @Volatile var service: IPrivilegedService? = null; private set
    @Volatile var detail = ""; private set
    @Volatile private var refused = false
    @Volatile private var broken = false
    private var started = false
    private var generation = 0L
    private var connection: Any? = null

    /** su is present and has neither refused nor failed in this app process. Asks nothing. */
    fun usable() = !refused && !broken && runCatching { backend.suPresent() }.getOrDefault(false)

    fun suPresent() = runCatching { backend.suPresent() }.getOrDefault(false)

    /** The last start ended without a helper: switch to another path. */
    val gaveUp get() = state == State.REFUSED || state == State.FAILED

    val wasRefused get() = refused

    @Synchronized
    fun start() {
        if (started) return
        started = true
        val epoch = ++generation
        if (refused || broken) return set(if (refused) State.REFUSED else State.FAILED, null, "kept from an earlier attempt")
        if (!suPresent()) return set(State.REFUSED, null, "no su on this phone")
        set(State.ASKING, null, "asking su")
        backend.async {
            val granted = runCatching { backend.grant() }.getOrDefault(false)
            granted(epoch, granted)
        }
    }

    @Synchronized
    private fun granted(epoch: Long, granted: Boolean) {
        if (!started || generation != epoch) return
        if (!granted) {
            refused = true
            return set(State.REFUSED, null, "su refused Link Gateway")
        }
        set(State.BINDING, null, "starting the root helper")
        try {
            connection = backend.bind(
                onConnected = { handle, svc -> connected(epoch, handle, svc) },
                onDisconnected = { disconnected(epoch) },
            )
        } catch (e: RuntimeException) {
            broken = true
            return set(State.FAILED, null, "root helper start failed: ${e.message}")
        }
        backend.later(BIND_TIMEOUT_MILLIS) { timedOut(epoch) }
    }

    @Synchronized
    private fun connected(epoch: Long, handle: Any, svc: IPrivilegedService?) {
        if (!started || generation != epoch || state != State.BINDING) {
            // libsu may finish a start after we gave up on it. Never keep that helper running.
            runCatching { backend.unbind(handle) }
            return
        }
        val uid = runCatching { svc?.uid }.getOrNull()
        if (svc == null || uid != ROOT_UID) {
            broken = true
            release()
            return set(State.FAILED, null, "unexpected root helper uid $uid")
        }
        set(State.CONNECTED, svc, "uid 0")
        onConnected?.invoke()
    }

    @Synchronized
    private fun disconnected(epoch: Long) {
        if (!started || generation != epoch) return
        connection = null
        if (state == State.BINDING) {
            broken = true
            return set(State.FAILED, null, "root helper stopped while starting")
        }
        set(State.LOST, null, "root helper stopped")
    }

    @Synchronized
    private fun timedOut(epoch: Long) {
        if (!started || generation != epoch || state != State.BINDING) return
        broken = true
        release()
        set(State.FAILED, null, "root helper did not start within ${BIND_TIMEOUT_MILLIS / 1000} s")
    }

    /** Notices a helper process that died without a callback. */
    @Synchronized
    fun refresh() {
        if (!started || state != State.CONNECTED) return
        val svc = service ?: return
        if (!runCatching { backend.isAlive(svc) }.getOrDefault(false)) {
            release()
            set(State.LOST, null, "root helper not responding")
        }
    }

    /** Closes this app's audio tap and connection; the root process exits once nothing is bound. */
    @Synchronized
    fun stop() {
        if (!started && state == State.STOPPED) return
        started = false
        generation++
        runCatching { service?.closeCallAudio() }.onFailure { log("root: audio cleanup failed: ${it.message}") }
        release()
        set(State.STOPPED, null, "stopped")
    }

    /** Forgets an earlier refusal or failure. The next start asks su again. */
    @Synchronized
    fun retry() {
        refused = false
        broken = false
    }

    private fun release() {
        val bound = connection ?: return
        connection = null
        runCatching { backend.unbind(bound) }.onFailure { log("root: unbind failed: ${it.message}") }
    }

    private fun set(s: State, svc: IPrivilegedService?, why: String) {
        if (s == state && svc === service && why == detail) return
        state = s
        service = svc
        detail = why
        log("root: $s ($why)")
    }

    /** Real libsu wiring. libsu binds and unbinds only on the main thread. */
    private class LibsuBackend(private val app: Context) : Backend {
        private val main = Handler(Looper.getMainLooper())
        private val worker = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "root-helper").apply { isDaemon = true }
        }
        private val component = ComponentName(app, RootHelperService::class.java)

        override fun suPresent() = Su.present(System.getenv("PATH"))

        override fun grant(): Boolean {
            configure()
            // A shell cached from a refusal stays non-root: drop it so su is asked again.
            Shell.getCachedShell()?.takeIf { !it.isRoot }?.let { runCatching { it.close() } }
            return Shell.getShell().isRoot
        }

        override fun async(task: () -> Unit) {
            worker.execute(task)
        }

        override fun later(millis: Long, task: () -> Unit) {
            worker.schedule(task, millis, java.util.concurrent.TimeUnit.MILLISECONDS)
        }

        override fun bind(onConnected: (Any, IPrivilegedService?) -> Unit, onDisconnected: () -> Unit): Any {
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
                    val svc = if (binder != null && binder.pingBinder()) IPrivilegedService.Stub.asInterface(binder) else null
                    onConnected(this, svc)
                }

                override fun onServiceDisconnected(name: ComponentName) = onDisconnected()
            }
            val intent = Intent().setComponent(component)
            main.post { RootService.bind(intent, conn) }
            return conn
        }

        override fun unbind(handle: Any) {
            val conn = handle as ServiceConnection
            if (Looper.myLooper() == Looper.getMainLooper()) RootService.unbind(conn)
            else main.post { RootService.unbind(conn) }
        }

        override fun isAlive(service: IPrivilegedService) = service.asBinder()?.pingBinder() == true

        companion object {
            @Volatile private var configured = false

            @Synchronized
            private fun configure() {
                if (configured) return
                configured = true
                // Leave room for the root manager's own prompt; libsu's default is 20 s.
                runCatching { Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(SHELL_TIMEOUT_SECONDS)) }
            }
        }
    }

    companion object {
        const val ROOT_UID = 0
        const val BIND_TIMEOUT_MILLIS = 20_000L
        private const val SHELL_TIMEOUT_SECONDS = 20L
    }
}

/** Finds su the way libsu does, without running it. */
object Su {
    fun present(path: String?, executable: (File) -> Boolean = File::canExecute): Boolean =
        path.orEmpty().split(':').filter { it.isNotEmpty() }.any { executable(File(it, "su")) }
}
