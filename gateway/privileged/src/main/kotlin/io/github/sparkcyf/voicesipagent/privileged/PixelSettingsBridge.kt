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
import io.github.sparkcyf.voicesipagent.privileged.shell.PixelSettingsRootService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Synchronous, short-lived root-only bridge for managing the closed allowlist of Pixel device
 * settings. Designed to be opened and closed per batch from a single dedicated background worker,
 * including when Calls is off.
 *
 * Reuses libsu's root process via its own lightweight [PixelSettingsRootService] binding: never
 * binds, starts, or stops the call helper, never affects call audio, and never uses Shizuku.
 * Construction performs no root check or prompt. Refusals and startup failures are latched until
 * an explicit local [open] with `retry = true`.
 */
class PixelSettingsBridge internal constructor(
    private val backend: Backend,
    private val bindTimeoutMillis: Long = BIND_TIMEOUT_MILLIS,
) : AutoCloseable {
    constructor(context: Context) : this(LibsuBackend(context.applicationContext))

    internal interface Backend {
        /** True when invoked on Android's main thread, where synchronous open would deadlock. */
        fun isMainThread(): Boolean

        /** Executable `su` on PATH. Performs no execution and never triggers a root prompt. */
        fun suPresent(): Boolean

        /**
         * Ensures libsu holds an active root shell, with a bounded timeout. When [retry] is true,
         * discards any cached non-root shell so `su` is asked again.
         */
        fun grant(retry: Boolean): Boolean

        /**
         * Starts binding [PixelSettingsRootService]. Returns a handle passed back to [unbind].
         * Callbacks may arrive synchronously or asynchronously on another thread.
         */
        fun bind(
            onConnected: (handle: Any, IPixelSettingsService?) -> Unit,
            onDisconnected: (handle: Any) -> Unit,
            onBindFailed: (handle: Any) -> Unit,
        ): Any

        /** Unbinds a previously returned handle. Must be safe from any thread and idempotent. */
        fun unbind(handle: Any)

        /** Whether the remote binder is still alive. */
        fun isAlive(service: IPixelSettingsService): Boolean
    }

    private class BindAttempt(val epoch: Long) {
        val latch = CountDownLatch(1)
        var handle: Any? = null
        var service: IPixelSettingsService? = null
        var outcome: Outcome = Outcome.PENDING

        enum class Outcome { PENDING, CONNECTED, FAILED, CANCELLED }
    }

    /** Serializes public bridge calls; never acquired by ServiceConnection callbacks. */
    private val workerLock = Any()

    /** Protects connection/latch state shared with async callbacks; never held across blocking calls. */
    private val stateLock = Any()

    private var generation = 0L
    private var activeHandle: Any? = null
    private var activeService: IPixelSettingsService? = null
    private var pendingAttempt: BindAttempt? = null
    private var refused = false
    private var failed = false

    /**
     * Opens a verified UID 0 binding to [PixelSettingsRootService]. Returns true when ready for
     * [read] and [write], false on missing `su`, latched refusal/failure, timeout, wrong UID, or
     * invocation on the main thread. Pass [retry] = true only for an explicit local retry to clear
     * an earlier refusal or startup failure.
     */
    fun open(retry: Boolean): Boolean = synchronized(workerLock) {
        val existing = currentService()
        if (existing != null) {
            val verifiedUid = runCatching { existing.uid }.getOrNull()
            if (verifiedUid == ROOT_UID) return true
            dropActiveService(existing)
        }

        if (backend.isMainThread()) return false

        synchronized(stateLock) {
            if (retry) {
                refused = false
                failed = false
            } else if (refused || failed) {
                return false
            }
        }

        if (!runCatching { backend.suPresent() }.getOrDefault(false)) return false

        val granted = runCatching { backend.grant(retry) }.getOrDefault(false)
        if (!granted) {
            synchronized(stateLock) { refused = true }
            return false
        }

        val attempt: BindAttempt
        val epoch: Long
        synchronized(stateLock) {
            epoch = ++generation
            attempt = BindAttempt(epoch)
            pendingAttempt = attempt
        }

        val handle = try {
            backend.bind(
                onConnected = { h, svc -> onBindConnected(attempt, h, svc) },
                onDisconnected = { h -> onBindDisconnected(epoch, h) },
                onBindFailed = { h -> onBindFailed(attempt, h) },
            )
        } catch (_: Throwable) {
            synchronized(stateLock) {
                if (pendingAttempt === attempt) pendingAttempt = null
                attempt.outcome = BindAttempt.Outcome.FAILED
                failed = true
            }
            return false
        }

        synchronized(stateLock) {
            if (attempt.handle == null) attempt.handle = handle
        }

        val completed = try {
            attempt.latch.await(bindTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            val toUnbind: Any?
            synchronized(stateLock) {
                if (pendingAttempt === attempt) pendingAttempt = null
                attempt.outcome = BindAttempt.Outcome.CANCELLED
                toUnbind = attempt.handle ?: handle
            }
            runCatching { toUnbind?.let(backend::unbind) }
            return false
        }

        val boundService: IPixelSettingsService?
        val boundHandle: Any?
        synchronized(stateLock) {
            if (pendingAttempt === attempt) pendingAttempt = null
            if (completed &&
                attempt.outcome == BindAttempt.Outcome.CONNECTED &&
                attempt.service != null &&
                generation == epoch
            ) {
                boundService = attempt.service
                boundHandle = attempt.handle ?: handle
            } else {
                attempt.outcome = BindAttempt.Outcome.CANCELLED
                failed = true
                boundService = null
                boundHandle = attempt.handle ?: handle
            }
        }

        if (boundService == null || boundHandle == null) {
            runCatching { boundHandle?.let(backend::unbind) }
            return false
        }

        val alive = runCatching { backend.isAlive(boundService) }.getOrDefault(false)
        val uid = if (alive) runCatching { boundService.uid }.getOrNull() else null
        if (!alive || uid != ROOT_UID) {
            synchronized(stateLock) { failed = true }
            runCatching { backend.unbind(boundHandle) }
            return false
        }

        val accepted = synchronized(stateLock) {
            if (generation != epoch) {
                failed = true
                false
            } else {
                activeService = boundService
                activeHandle = boundHandle
                true
            }
        }
        if (!accepted) {
            runCatching { backend.unbind(boundHandle) }
            return false
        }
        return true
    }

    /**
     * Reads one allowlisted [field]. Returns the integer value, [ABSENT] (`Int.MIN_VALUE`) when an
     * Android setting entry is absent, or `null` when closed, unknown, out of range, or unreadable.
     */
    fun read(field: String): Int? = synchronized(workerLock) {
        val spec = PixelSettingsField.byKey(field) ?: return null
        val svc = currentService() ?: return null
        val raw = runCatching { svc.readField(spec.id) }.getOrElse {
            handleCallFailure(svc)
            return null
        }
        if (raw !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) return null
        val value = raw.toInt()
        return value.takeIf { spec.isValidReadValue(it) }
    }

    /**
     * Writes one allowlisted [field] to [value], or deletes an absent-on-restore setting entry when
     * [value] is [ABSENT] (`Int.MIN_VALUE`) for settings fields only. Returns true only when the
     * change succeeded and verified on readback.
     */
    fun write(field: String, value: Int): Boolean = synchronized(workerLock) {
        val spec = PixelSettingsField.byKey(field) ?: return false
        if (!spec.isValidWriteValue(value)) return false
        val svc = currentService() ?: return false
        return runCatching { svc.writeField(spec.id, value) }.getOrElse {
            handleCallFailure(svc)
            false
        }
    }

    /**
     * Unbinds [PixelSettingsRootService]. Safe when already closed and idempotent. Never affects
     * the call helper and preserves any latched refusal/failure until [open] with `retry = true`.
     */
    override fun close() = synchronized(workerLock) {
        val toUnbind: Any?
        synchronized(stateLock) {
            generation++
            val pending = pendingAttempt
            pendingAttempt = null
            if (pending != null) {
                pending.outcome = BindAttempt.Outcome.CANCELLED
                pending.latch.countDown()
            }
            toUnbind = activeHandle ?: pending?.handle
            activeHandle = null
            activeService = null
        }
        if (toUnbind != null) {
            runCatching { backend.unbind(toUnbind) }
        }
    }

    private fun currentService(): IPixelSettingsService? {
        val svc = synchronized(stateLock) { activeService } ?: return null
        if (runCatching { backend.isAlive(svc) }.getOrDefault(false)) return svc
        dropActiveService(svc)
        return null
    }

    private fun handleCallFailure(svc: IPixelSettingsService) {
        if (!runCatching { backend.isAlive(svc) }.getOrDefault(false)) {
            dropActiveService(svc)
        }
    }

    private fun dropActiveService(svc: IPixelSettingsService) {
        val toUnbind = synchronized(stateLock) {
            if (activeService !== svc) null
            else {
                val handle = activeHandle
                activeService = null
                activeHandle = null
                generation++
                handle
            }
        }
        if (toUnbind != null) {
            runCatching { backend.unbind(toUnbind) }
        }
    }

    private fun onBindConnected(attempt: BindAttempt, handle: Any, svc: IPixelSettingsService?) {
        var unbindLate = false
        synchronized(stateLock) {
            if (pendingAttempt === attempt &&
                attempt.outcome == BindAttempt.Outcome.PENDING &&
                generation == attempt.epoch
            ) {
                attempt.handle = handle
                if (svc != null) {
                    attempt.service = svc
                    attempt.outcome = BindAttempt.Outcome.CONNECTED
                } else {
                    attempt.outcome = BindAttempt.Outcome.FAILED
                }
                attempt.latch.countDown()
            } else {
                // libsu may deliver a connection after timeout or close. Never leak that binding.
                unbindLate = true
            }
        }
        if (unbindLate) {
            runCatching { backend.unbind(handle) }
        }
    }

    private fun onBindFailed(attempt: BindAttempt, handle: Any) {
        var unbindNow = false
        synchronized(stateLock) {
            if (pendingAttempt === attempt &&
                attempt.outcome == BindAttempt.Outcome.PENDING &&
                generation == attempt.epoch
            ) {
                attempt.handle = handle
                attempt.outcome = BindAttempt.Outcome.FAILED
                attempt.latch.countDown()
            } else if (generation == attempt.epoch && activeHandle === handle) {
                activeService = null
                activeHandle = null
                generation++
                unbindNow = true
            }
        }
        if (unbindNow) {
            runCatching { backend.unbind(handle) }
        }
    }

    private fun onBindDisconnected(epoch: Long, handle: Any) {
        synchronized(stateLock) {
            val pending = pendingAttempt
            if (pending != null &&
                pending.epoch == epoch &&
                pending.outcome == BindAttempt.Outcome.PENDING
            ) {
                pending.handle = handle
                pending.outcome = BindAttempt.Outcome.FAILED
                pending.latch.countDown()
            } else if (generation == epoch) {
                // Connected service went away mid-batch: clear without latching refusal.
                activeService = null
                activeHandle = null
                generation++
            }
        }
    }

    /** Real libsu wiring. libsu binds and unbinds only on Android's main thread. */
    private class LibsuBackend(private val app: Context) : Backend {
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private val component = ComponentName(app, PixelSettingsRootService::class.java)

        private class Binding(
            val conn: ServiceConnection,
            val cancelled: AtomicBoolean = AtomicBoolean(false),
        )

        override fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

        override fun suPresent(): Boolean = Su.present(System.getenv("PATH"))

        override fun grant(retry: Boolean): Boolean {
            configure()
            if (retry) {
                // Discard a non-root shell cached from an earlier refusal so su is asked again.
                Shell.getCachedShell()?.takeIf { !it.isRoot }?.let { runCatching { it.close() } }
            }
            return Shell.getShell().isRoot
        }

        override fun bind(
            onConnected: (Any, IPixelSettingsService?) -> Unit,
            onDisconnected: (Any) -> Unit,
            onBindFailed: (Any) -> Unit,
        ): Any {
            lateinit var binding: Binding
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
                    val svc = if (binder != null && binder.pingBinder()) {
                        IPixelSettingsService.Stub.asInterface(binder)
                    } else {
                        null
                    }
                    onConnected(binding, svc)
                }

                override fun onServiceDisconnected(name: ComponentName) = onDisconnected(binding)

                override fun onNullBinding(name: ComponentName) = onBindFailed(binding)

                override fun onBindingDied(name: ComponentName) = onBindFailed(binding)
            }
            binding = Binding(conn)
            val intent = Intent().setComponent(component)
            main.post {
                if (binding.cancelled.get()) return@post
                try {
                    RootService.bind(intent, conn)
                } catch (_: Throwable) {
                    onBindFailed(binding)
                }
            }
            return binding
        }

        override fun unbind(handle: Any) {
            val binding = handle as Binding
            binding.cancelled.set(true)
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { RootService.unbind(binding.conn) }
            } else {
                main.post { runCatching { RootService.unbind(binding.conn) } }
            }
        }

        override fun isAlive(service: IPixelSettingsService): Boolean =
            service.asBinder()?.pingBinder() == true

        companion object {
            @Volatile private var configured = false

            @Synchronized
            private fun configure() {
                if (configured) return
                configured = true
                // Leave room for the root manager's own prompt; matches RootConnector.
                runCatching { Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(SHELL_TIMEOUT_SECONDS)) }
            }
        }
    }

    companion object {
        /** Sentinel returned by [read] for an absent setting and accepted by [write] to delete it. */
        const val ABSENT: Int = PixelSettingsField.ABSENT
        const val ROOT_UID: Int = 0
        const val BIND_TIMEOUT_MILLIS: Long = 20_000L
        private const val SHELL_TIMEOUT_SECONDS: Long = 20L
    }
}
