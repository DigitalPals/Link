package nl.digitalpals.link.domain

/** Dotted version names (“0.13.4”, “0.4.0-beta”, “0.3.0 (57)”) compared part by part. */
object Versions {
    /** The numeric parts before any suffix: “0.13.4-rc1” is [0, 13, 4]; null when it doesn't start with a digit. */
    fun parts(name: String?): List<Int>? {
        val head = name?.trim()?.takeWhile { it.isDigit() || it == '.' }?.trim('.') ?: return null
        if (head.isEmpty()) return null
        return head.split('.').map { it.toIntOrNull() ?: return null }
    }

    /** Negative, zero or positive as [a] is older, the same as, or newer than [b]; missing parts count as 0. */
    fun compare(a: String, b: String): Int {
        val x = parts(a) ?: return 0
        val y = parts(b) ?: return 0
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /** [running] is older than [published]; false when either is unknown or unreadable. */
    fun older(running: String?, published: String?): Boolean {
        if (running == null || published == null || parts(running) == null || parts(published) == null) return false
        return compare(running, published) < 0
    }
}
