package io.github.sparkcyf.voicesipagent.privileged

import android.content.Context
import android.provider.Settings

/**
 * Link's reconnect command, the helper's only network command: airplane mode on for about three
 * seconds and off again, so the SIM registers on the mobile network afresh. Fixed commands only,
 * nothing from the caller. It never turns off an airplane mode the owner turned on, and it never
 * leaves airplane mode on: the app keeps a [Mark] from before the helper turns it on until it
 * reads off again, so a reconnect cut off by the helper's or the app's death (the helper ends with
 * the app) is finished by [end] at the helper's next start. Root helper only, except [end].
 */
object MobileReconnect {
    val READ = listOf("cmd", "connectivity", "airplane-mode")
    val ENABLE = listOf("cmd", "connectivity", "airplane-mode", "enable")
    val DISABLE = listOf("cmd", "connectivity", "airplane-mode", "disable")
    const val PAUSE_MS = 3_000L
    /** Turning it off again is tried this many times, a second apart. */
    const val OFF_TRIES = 3

    /** Runs one fixed command: its output on success, null for another exit, a timeout or a failure. */
    fun interface Shell {
        fun run(command: List<String>): String?
    }

    /** True when airplane mode was off, went on and is off again. */
    fun cycle(shell: Shell, pause: (Long) -> Unit = Thread::sleep): Boolean {
        // Only from off: never undo the owner's airplane mode, or act on an answer it can't read.
        if (shell.safe(READ)?.trim() != "disabled") return false
        val on = shell.safe(ENABLE) != null
        if (on) pause(PAUSE_MS)
        // Off again even when turning it on seemed to fail: it may have gone on all the same.
        return off(shell, pause) && on
    }

    /**
     * Airplane mode off again after a reconnect that was cut off, which the app knows from its
     * [Mark]: the same fixed commands as the end of [cycle]. True once it reads off. The app asks
     * only while its mark is set, so this never undoes the owner's airplane mode.
     */
    fun end(shell: Shell, pause: (Long) -> Unit = Thread::sleep): Boolean = off(shell, pause)

    private fun off(shell: Shell, pause: (Long) -> Unit): Boolean {
        repeat(OFF_TRIES) { attempt ->
            if (attempt > 0) pause(1_000)
            if (shell.safe(DISABLE) != null && shell.safe(READ)?.trim() == "disabled") return true
        }
        return false
    }

    private fun Shell.safe(command: List<String>) = try { run(command) } catch (_: Exception) { null }

    /**
     * The app's record that Link may have turned airplane mode on: set before the helper's reconnect
     * and cleared once airplane mode reads off again. It outlives the helper and the app's process.
     */
    interface Mark {
        fun isSet(): Boolean
        /** Saves the mark; throws when it can't, and then the reconnect doesn't run. */
        fun set()
        fun clear()
    }

    /** The mark in device-protected storage, so a restart before the first unlock still finds it. */
    internal class DeviceMark(context: Context) : Mark {
        private val prefs = context.createDeviceProtectedStorageContext().getSharedPreferences("reconnect", Context.MODE_PRIVATE)
        override fun isSet() = prefs.getBoolean(KEY, false)
        override fun set() = check(prefs.edit().putBoolean(KEY, true).commit())
        override fun clear() { prefs.edit().remove(KEY).commit() }

        private companion object {
            const val KEY = "airplane_mode_on_by_link"
        }
    }

    /** Airplane mode as any app may read it: true on, false off, null not known. */
    internal fun airplaneMode(context: Context): () -> Boolean? = {
        when (runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) }.getOrNull()) {
            0 -> false
            1 -> true
            else -> null
        }
    }
}
