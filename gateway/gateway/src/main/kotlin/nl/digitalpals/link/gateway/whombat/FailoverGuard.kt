package nl.digitalpals.link.gateway.whombat

/** One guard shared by the USB endpoint and every source of disruptive maintenance. */
interface PhoneGuard {
    /** Return the actual reservation. A phone already in maintenance must not promise a hold. */
    fun hold(seconds: Int): GuardState
    fun release()
    fun state(): GuardState
    fun held(): Boolean = state().held
    fun remainingMs(): Long
}

/**
 * The failover guard: while the Whombat box's internet goes out through this Pixel, the box holds
 * it (`hold_s` 180 every 60 s) and this Pixel puts off anything that cuts mobile data or the USB
 * link. Kept in memory by the monotonic clock [elapsed] (`SystemClock.elapsedRealtime`), so a
 * restart drops it, and never longer than [WhombatUsb.MAX_GUARD_S] from the last hold. Each hold
 * counts from now, so a renewal moves the end and `0` releases it. Safe on any thread.
 */
class FailoverGuard internal constructor(private val elapsed: () -> Long) : PhoneGuard {
    private var held = false
    private var until = 0L

    /** Holds the guard for [seconds] from now (0–900); `0` releases it. The state after. */
    @Synchronized override fun hold(seconds: Int): GuardState {
        require(seconds in 0..WhombatUsb.MAX_GUARD_S)
        held = seconds > 0
        until = if (held) elapsed() + seconds * 1000L else 0L
        return state()
    }

    /** Releases the guard. */
    @Synchronized override fun release() {
        held = false
        until = 0L
    }

    /** Whether the guard is held and for how many seconds more, rounded up. */
    @Synchronized override fun state(): GuardState {
        if (!held) return GuardState.RELEASED
        val left = until - elapsed()
        if (left <= 0) {
            held = false
            return GuardState.RELEASED
        }
        val seconds = ((left + 999) / 1000).coerceAtMost(WhombatUsb.MAX_GUARD_S.toLong()).toInt()
        return GuardState(true, seconds)
    }

    /**
     * Whether the guard is held now. While it is: answer Link's `reconnect` busy, and put off airplane
     * mode, a radio restart and this Pixel's own reboots until it ends.
     */
    override fun held(): Boolean = state().held

    /** Milliseconds until the guard ends by itself, 0 when it isn't held: when to look again for put-off work. */
    @Synchronized override fun remainingMs(): Long = if (state().held) until - elapsed() else 0L
}
