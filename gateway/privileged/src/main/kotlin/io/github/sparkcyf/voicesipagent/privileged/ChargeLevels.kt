package io.github.sparkcyf.voicesipagent.privileged

import java.io.File

/**
 * Battery care's only privileged command: read or write the Pixel charger's two levels, the charge
 * at which charging stops ([STOP]) and the one at which it starts again ([START]). Nothing else: no
 * other node, no path from the caller, only whole numbers in range. Root helper only.
 */
object ChargeLevels {
    const val STOP = "/sys/devices/platform/google,charger/charge_stop_level"
    const val START = "/sys/devices/platform/google,charger/charge_start_level"

    /** The two nodes, as files. A fake in tests. */
    interface Nodes {
        /** The node's text, or null when it is missing or can't be read. */
        fun read(path: String): String?
        /** True when the node took the text. */
        fun write(path: String, text: String): Boolean
    }

    object Sysfs : Nodes {
        override fun read(path: String): String? = runCatching { File(path).readText() }.getOrNull()
        override fun write(path: String, text: String): Boolean = runCatching {
            File(path).outputStream().use { it.write(text.toByteArray()) }
        }.isSuccess
    }

    /**
     * A pair the helper accepts: whole percentages, the start below the stop. The charger's driver
     * keeps the start strictly below the stop and ignores a write that would break that.
     */
    fun valid(stop: Int, start: Int) = stop in 1..100 && start in 0 until stop

    /** [stop, start], or null when a node is missing, unreadable or holds anything but a valid pair. */
    fun read(nodes: Nodes): IntArray? {
        val stop = level(nodes.read(STOP)) ?: return null
        val start = level(nodes.read(START)) ?: return null
        return if (valid(stop, start)) intArrayOf(stop, start) else null
    }

    /**
     * Writes [stop] and [start] in the order the charger accepts: it refuses a stop at or below the
     * current start, and a start at or above the current stop. So when the new stop is not above the
     * current start (going down, 80/75 to 75/70), the start goes first; otherwise the stop goes first.
     * True only when both nodes read back as asked.
     */
    fun write(nodes: Nodes, stop: Int, start: Int): Boolean {
        require(valid(stop, start)) { "charge levels out of range" }
        val current = read(nodes) ?: return false
        val startFirst = stop <= current[1]
        val order = if (startFirst) listOf(START to start, STOP to stop) else listOf(STOP to stop, START to start)
        for ((path, value) in order) {
            if (!nodes.write(path, value.toString())) return false
        }
        return read(nodes)?.let { it[0] == stop && it[1] == start } == true
    }

    private fun level(text: String?): Int? {
        val value = text?.trim() ?: return null
        if (!value.matches(Regex("[0-9]{1,3}"))) return null
        return value.toInt().takeIf { it in 0..100 }
    }
}
