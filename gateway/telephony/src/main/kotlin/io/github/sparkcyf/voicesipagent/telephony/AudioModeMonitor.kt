package io.github.sparkcyf.voicesipagent.telephony

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Watches Android audio mode changes so call audio initialization can wake as soon as
 * Android enters [AudioManager.MODE_IN_CALL], while keeping timed retries as a fallback.
 */
fun interface AudioModeMonitor {
    /**
     * Registers [onModeChanged] to receive audio mode updates on the main thread.
     * Returns an idempotent handle that unregisters the listener on [AutoCloseable.close],
     * or `null` when audio mode callbacks are unsupported or unavailable.
     */
    fun watch(onModeChanged: (Int) -> Unit): AutoCloseable?
}

/**
 * Android API 31+ implementation backed by [AudioManager.addOnModeChangedListener].
 * Falls back cleanly (returning `null`) on unsupported API levels, missing [AudioManager],
 * or registration errors so callers keep timed retries without disruption.
 */
internal class SystemAudioModeMonitor(
    private val audioManager: () -> AudioManager?,
    private val callbackExecutor: Executor,
    private val sdk: Int = Build.VERSION.SDK_INT,
) : AudioModeMonitor {
    constructor(context: Context, main: Handler) : this(
        audioManager = { (context.applicationContext ?: context).getSystemService(AudioManager::class.java) },
        callbackExecutor = Executor { task -> main.post(task) },
    )

    override fun watch(onModeChanged: (Int) -> Unit): AutoCloseable? {
        if (sdk < MIN_SUPPORTED_SDK) return null
        val audio = runCatching { audioManager() }.getOrNull() ?: return null
        val closed = AtomicBoolean(false)
        val listener = AudioManager.OnModeChangedListener { mode ->
            if (!closed.get()) onModeChanged(mode)
        }
        val registered = runCatching {
            audio.addOnModeChangedListener(callbackExecutor, listener)
            true
        }.getOrDefault(false)
        if (!registered) {
            closed.set(true)
            return null
        }
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                runCatching { audio.removeOnModeChangedListener(listener) }
            }
        }
    }

    private companion object {
        const val MIN_SUPPORTED_SDK = 31
    }
}
