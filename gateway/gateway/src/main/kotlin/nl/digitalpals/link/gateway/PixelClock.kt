package nl.digitalpals.link.gateway

import nl.digitalpals.link.gateway.contract.Clock
import nl.digitalpals.link.gateway.contract.MAX_CLOCK_MILLIS

/**
 * Counts from its creation: all the time ([elapsed], deep sleep included), the time awake ([awake],
 * deep sleep left out) and the time off home Wi-Fi, as [wifi] hears of it. Starts on home Wi-Fi.
 * Diagnostic only, with no identity. Safe on any thread.
 */
class PixelClock(private val elapsed: () -> Long, private val awake: () -> Long) {
    // Elapsed first and awake second here, the other way round in clock(): awake never counts more.
    private val elapsedBase = elapsed()
    private val awakeBase = awake()
    private var offSince: Long? = null
    private var offTotal = 0L

    /** Records whether this Pixel is on home Wi-Fi now. A repeated state changes nothing. */
    @Synchronized fun wifi(home: Boolean) {
        val now = elapsed()
        val since = offSince
        if (!home && since == null) {
            offSince = now
        } else if (home && since != null) {
            offTotal = (offTotal + (now - since).coerceAtLeast(0)).coerceAtMost(MAX_CLOCK_MILLIS)
            offSince = null
        }
    }

    /** The counts so far, an ongoing time off Wi-Fi included. */
    @Synchronized fun clock(): Clock {
        val awakeNow = awake()
        val now = elapsed()
        val all = (now - elapsedBase).coerceIn(0, MAX_CLOCK_MILLIS)
        val off = offTotal + (offSince?.let { (now - it).coerceIn(0, MAX_CLOCK_MILLIS) } ?: 0)
        return Clock(all, (awakeNow - awakeBase).coerceIn(0, all), off.coerceIn(0, all))
    }
}
