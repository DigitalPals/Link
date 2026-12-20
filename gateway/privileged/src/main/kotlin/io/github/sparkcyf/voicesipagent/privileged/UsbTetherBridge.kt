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
import io.github.sparkcyf.voicesipagent.privileged.shell.UsbTetherRootService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Synchronous root-only bridge to [UsbTetherRootService], for one background worker. It stays open
 * between checks while the owner's USB choice keeps it in use, so a check is one Binder call rather than
 * a new root process; [close] lets go. Like [PixelSettingsBridge] it never binds, starts or stops the call
 * helper and never uses Shizuku. Construction asks nothing; a refusal of su or a service that isn't
 * UID 0 is kept until an [open] with `retry = true`, so su is never asked again without the owner. A
 * service that didn't come up in time is not kept: it asks no prompt, and its caller waits between tries.
 */
class UsbTetherBridge internal constructor(
    private val backend: Backend,
    private val bindTimeoutMillis: Long = BIND_TIMEOUT_MILLIS,
) : AutoCloseable {
    constructor(context: Context) : this(LibsuBackend(context.applicationContext))

    internal interface Backend {
        /** True on Android's main thread, where waiting for the binding would deadlock. */
        fun isMainThread(): Boolean

        /** An executable `su` on PATH. Runs nothing and never shows a root prompt. */
        fun suPresent(): Boolean

        /** libsu holds a root shell, within its timeout; [retry] drops a cached non-root shell so su is asked again. */
        fun grant(retry: Boolean): Boolean

        /**
         * Starts binding the root service and returns a handle for [unbind]. [connected] gets the
         * service, or null when the binding failed; [lost] says a binding went away. Either may come on
         * another thread, also after [unbind].
         */
        fun bind(connected: (Any, IUsbTetherService?) -> Unit, lost: (Any) -> Unit): Any

        /** Safe from any thread, more than once. */
        fun unbind(handle: Any)

        fun isAlive(service: IUsbTetherService): Boolean
    }

    /** Serialises the worker's calls. Never taken by binding callbacks. */
    private val calls = Any()

    /** Guards what binding callbacks share; never held across a blocking call. */
    private val state = Any()

    private var generation = 0L
    private var handle: Any? = null
    private var service: IUsbTetherService? = null
    private var latched = false

    /**
     * Opens, or keeps, a verified UID 0 binding. False without su, after a kept refusal, on a timeout or
     * a wrong UID, and on the main thread. [retry] only for the owner's own action.
     */
    fun open(retry: Boolean): Boolean = synchronized(calls) {
        current()?.let { svc ->
            if (runCatching { svc.uid }.getOrNull() == ROOT_UID) return true
            drop(svc)
        }
        if (backend.isMainThread()) return false
        synchronized(state) {
            if (retry) latched = false else if (latched) return false
        }
        if (!runCatching { backend.suPresent() }.getOrDefault(false)) return false
        if (!runCatching { backend.grant(retry) }.getOrDefault(false)) return fail(null)

        val epoch = synchronized(state) { ++generation }
        val arrived = CountDownLatch(1)
        var bound: IUsbTetherService? = null
        var boundHandle: Any? = null
        val started = try {
            backend.bind(
                connected = { h, svc ->
                    val late = synchronized(state) {
                        if (generation == epoch && arrived.count > 0) {
                            bound = svc
                            boundHandle = h
                            arrived.countDown()
                            false
                        } else true
                    }
                    // A binding that comes after a timeout or a close is never kept.
                    if (late) runCatching { backend.unbind(h) }
                },
                lost = { h ->
                    synchronized(state) {
                        if (generation == epoch && arrived.count > 0) arrived.countDown()
                        else if (handle === h) {
                            service = null
                            handle = null
                            generation++
                        }
                    }
                },
            )
        } catch (_: Throwable) {
            return false
        }
        val done = try {
            arrived.await(bindTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            synchronized(state) { generation++ }
            runCatching { backend.unbind(started) }
            return false
        }
        val svc = synchronized(state) {
            if (done && generation == epoch) bound else null.also { generation++ }
        }
        val h = synchronized(state) { boundHandle } ?: started
        if (svc == null) {
            // Not there in time, or its binding failed: no prompt was involved, so the next try may bind.
            runCatching { backend.unbind(h) }
            return false
        }
        val uid = if (runCatching { backend.isAlive(svc) }.getOrDefault(false)) runCatching { svc.uid }.getOrNull() else null
        if (uid != ROOT_UID) return fail(h)
        val kept = synchronized(state) {
            if (generation != epoch) false else {
                service = svc
                handle = h
                true
            }
        }
        if (!kept) runCatching { backend.unbind(h) }
        return kept
    }

    /** USB tethering now; null when closed, or when the service couldn't be asked. */
    fun status(): UsbTetherStatus? = call { UsbTetherStatus.fromBundle(it.tetherStatus()) }

    /** Android's answer to the fixed USB request, or [UsbTetherStatus.UNAVAILABLE] when closed or gone. */
    fun start(): Int = call { it.startUsbTether() } ?: UsbTetherStatus.UNAVAILABLE

    /** Android's answer to withdrawing the fixed USB request, or [UsbTetherStatus.UNAVAILABLE]. */
    fun stop(): Int = call { it.stopUsbTether() } ?: UsbTetherStatus.UNAVAILABLE

    /** True once Android was asked to restart the Pixel. */
    fun reboot(): Boolean = call { it.reboot() } == true

    /** Unbinds. Safe when closed; keeps a refusal until [open] with `retry = true`. */
    override fun close() = synchronized(calls) {
        val toUnbind = synchronized(state) {
            generation++
            handle.also {
                handle = null
                service = null
            }
        }
        if (toUnbind != null) runCatching { backend.unbind(toUnbind) }
    }

    private fun <T> call(block: (IUsbTetherService) -> T): T? = synchronized(calls) {
        val svc = current() ?: return null
        return try {
            block(svc)
        } catch (_: Exception) {
            if (!runCatching { backend.isAlive(svc) }.getOrDefault(false)) drop(svc)
            null
        }
    }

    private fun current(): IUsbTetherService? {
        val svc = synchronized(state) { service } ?: return null
        if (runCatching { backend.isAlive(svc) }.getOrDefault(false)) return svc
        drop(svc)
        return null
    }

    private fun drop(svc: IUsbTetherService) {
        val toUnbind = synchronized(state) {
            if (service !== svc) null else handle.also {
                service = null
                handle = null
                generation++
            }
        }
        if (toUnbind != null) runCatching { backend.unbind(toUnbind) }
    }

    /** Kept until an open with retry: su refused, or the service wasn't UID 0. */
    private fun fail(toUnbind: Any?): Boolean {
        synchronized(state) { latched = true }
        if (toUnbind != null) runCatching { backend.unbind(toUnbind) }
        return false
    }

    /** Real libsu wiring. libsu binds and unbinds on Android's main thread only. */
    private class LibsuBackend(private val app: Context) : Backend {
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private val component = ComponentName(app, UsbTetherRootService::class.java)

        private class Binding(val connection: ServiceConnection, val cancelled: AtomicBoolean = AtomicBoolean(false))

        override fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

        override fun suPresent(): Boolean = Su.present(System.getenv("PATH"))

        override fun grant(retry: Boolean): Boolean {
            configure()
            if (retry) Shell.getCachedShell()?.takeIf { !it.isRoot }?.let { runCatching { it.close() } }
            return Shell.getShell().isRoot
        }

        override fun bind(connected: (Any, IUsbTetherService?) -> Unit, lost: (Any) -> Unit): Any {
            lateinit var binding: Binding
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
                    val svc = if (binder != null && binder.pingBinder()) IUsbTetherService.Stub.asInterface(binder) else null
                    connected(binding, svc)
                }

                override fun onServiceDisconnected(name: ComponentName) = lost(binding)

                override fun onNullBinding(name: ComponentName) = connected(binding, null)

                override fun onBindingDied(name: ComponentName) = lost(binding)
            }
            binding = Binding(connection)
            val intent = Intent().setComponent(component)
            main.post {
                if (binding.cancelled.get()) return@post
                try {
                    RootService.bind(intent, connection)
                } catch (_: Throwable) {
                    connected(binding, null)
                }
            }
            return binding
        }

        override fun unbind(handle: Any) {
            val binding = handle as Binding
            binding.cancelled.set(true)
            if (Looper.myLooper() == Looper.getMainLooper()) runCatching { RootService.unbind(binding.connection) }
            else main.post { runCatching { RootService.unbind(binding.connection) } }
        }

        override fun isAlive(service: IUsbTetherService): Boolean = service.asBinder()?.pingBinder() == true

        companion object {
            @Volatile private var configured = false

            @Synchronized
            private fun configure() {
                if (configured) return
                configured = true
                // Room for the root manager's own prompt; matches RootConnector and PixelSettingsBridge.
                runCatching { Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(SHELL_TIMEOUT_SECONDS)) }
            }
        }
    }

    companion object {
        const val ROOT_UID: Int = 0
        const val BIND_TIMEOUT_MILLIS: Long = 20_000L
        private const val SHELL_TIMEOUT_SECONDS: Long = 20L
    }
}
