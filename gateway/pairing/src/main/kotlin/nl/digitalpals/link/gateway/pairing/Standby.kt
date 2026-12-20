package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock

/** What screen-off standby does now, and the first reason it doesn't hold. */
internal enum class StandbyState {
    /** The owner's switch is off (the default), or Link Gateway isn't running. */
    off,
    /** Holding: this Pixel stays awake with the screen off. */
    awake,
    notPaired,
    unplugged,
    hot,
    /** No battery reading: power and heat can't be checked. */
    unknown,
    /** Android doesn't let this app keep the Pixel awake. */
    unavailable,
}

/**
 * Stay awake on power (Setup › Start by itself): with the owner's switch on, an Android partial wake
 * lock keeps this Pixel's processor running with the screen off, so checks with Link and the SIP
 * sign-in carry on where deep sleep would pause them. Off by default.
 *
 * It holds only while paired, switched on, healthy (a battery reading, and cool) and on power. It
 * lets go at once on heat (45 °C, and holds again only below 42 °C), unplugging, a missing reading,
 * the switch going off or the loop stopping. The lock is taken for [LEASE_MILLIS] at a time and
 * renewed at most every [RENEW_MILLIS] while all of that holds, so even a stuck loop keeps it no
 * longer than one lease. It never changes charging, power or battery optimisation settings.
 */
internal class Standby(private val lock: Lock, private val clock: () -> Long = SystemClock::elapsedRealtime) {
    interface Lock {
        /** Android lets this app hold the lock: WAKE_LOCK, declared in the manifest, is granted. */
        fun allowed(): Boolean
        val held: Boolean
        /** Takes the lock, or extends it, for [millis] from now. */
        fun hold(millis: Long)
        fun release()
    }

    private var open = false
    private var hot = false
    private var renewedAt: Long? = null

    @Volatile var state = StandbyState.off
        private set

    /** The loop runs: standby may hold from the next update. */
    @Synchronized fun open() {
        open = true
    }

    /** The loop stopped: let go now, and hold nothing until it runs again. */
    @Synchronized fun close() {
        open = false
        release()
        state = StandbyState.off
    }

    /** At each check and each battery broadcast. Returns the new state. */
    @Synchronized fun update(enabled: Boolean, paired: Boolean, reading: BatteryReading?): StandbyState {
        if (reading != null) hot = reading.deciC >= if (hot) COOL_DECI_C else HOT_DECI_C
        val next = when {
            !open || !enabled -> StandbyState.off
            !lock.allowed() -> StandbyState.unavailable
            !paired -> StandbyState.notPaired
            reading == null -> StandbyState.unknown
            hot -> StandbyState.hot
            !reading.plugged -> StandbyState.unplugged
            else -> StandbyState.awake
        }
        if (next == StandbyState.awake) renew() else release()
        state = next
        return next
    }

    private fun renew() {
        val now = clock()
        val last = renewedAt
        if (lock.held && last != null && now - last in 0 until RENEW_MILLIS) return
        lock.hold(LEASE_MILLIS)
        renewedAt = now
    }

    private fun release() {
        renewedAt = null
        if (lock.held) runCatching { lock.release() }
    }

    companion object {
        const val LEASE_MILLIS = 10 * 60_000L
        const val RENEW_MILLIS = 5 * 60_000L
        /** 45 °C: too hot to keep awake, the same limit as Link's steady check. */
        const val HOT_DECI_C = 450
        /** Back below 42 °C before standby holds again. */
        const val COOL_DECI_C = 420
    }
}

/** Android's partial wake lock: the processor only, never the screen. Not reference counted, so each hold extends one lease. */
internal class AndroidStandbyLock(context: Context) : Standby.Lock {
    private val app = context.applicationContext
    private val lock: PowerManager.WakeLock? by lazy {
        runCatching { app.getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG) }
            .getOrNull()?.apply { setReferenceCounted(false) }
    }

    override fun allowed() =
        app.checkSelfPermission(Manifest.permission.WAKE_LOCK) == PackageManager.PERMISSION_GRANTED && lock != null

    override val held get() = lock?.isHeld == true

    override fun hold(millis: Long) {
        lock?.acquire(millis)
    }

    override fun release() {
        lock?.takeIf { it.isHeld }?.release()
    }

    companion object {
        const val TAG = "LinkGateway:standby"
    }
}
