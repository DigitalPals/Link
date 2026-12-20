package nl.digitalpals.link.gateway.pairing

import android.content.Intent
import android.os.BatteryManager
import android.os.SystemClock
import nl.digitalpals.link.gateway.contract.Battery
import nl.digitalpals.link.gateway.contract.BatteryHealth
import nl.digitalpals.link.gateway.contract.Charge
import nl.digitalpals.link.gateway.contract.MAX_CYCLES

/** Android's charge status. [paused]: on power, and Android holds the charge on purpose (a limit, or full). */
internal enum class ChargeStatus { charging, full, paused, discharging, unknown }

/**
 * One reading of Android's sticky battery broadcast: on external power or not, the charge status,
 * the level in percent and the temperature in tenths of a degree Celsius. Android sends it before the
 * first unlock too. Read only: only battery care ([BatteryCare]) changes the charge limit.
 */
internal data class BatteryReading(val plugged: Boolean, val status: ChargeStatus, val percent: Int, val deciC: Int) {
    companion object {
        /** Null when Android reports no battery, an unknown power source or a value out of range: missing, never guessed. */
        fun from(battery: Intent?): BatteryReading? {
            if (battery == null || battery.action != Intent.ACTION_BATTERY_CHANGED ||
                !battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false)) return null
            val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val temperature = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (scale <= 0 || level !in 0..scale || temperature !in -500..1000) return null
            val plugged = when (battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)) {
                0 -> false
                BatteryManager.BATTERY_PLUGGED_AC, BatteryManager.BATTERY_PLUGGED_USB,
                BatteryManager.BATTERY_PLUGGED_WIRELESS, BatteryManager.BATTERY_PLUGGED_DOCK -> true
                else -> return null
            }
            val status = when (battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                BatteryManager.BATTERY_STATUS_CHARGING -> ChargeStatus.charging
                BatteryManager.BATTERY_STATUS_FULL -> ChargeStatus.full
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> ChargeStatus.paused
                BatteryManager.BATTERY_STATUS_DISCHARGING -> ChargeStatus.discharging
                else -> ChargeStatus.unknown
            }
            return BatteryReading(plugged, status, (level * 100L / scale).toInt(), temperature)
        }
    }
}

/**
 * Battery care holds this charge: on power, at or above care's start level while care is on with
 * [careLimit]. A charge that stays put or falls there is care at work, not a fault.
 */
internal fun heldByCare(reading: BatteryReading, careLimit: Int?) =
    careLimit != null && reading.plugged && reading.percent >= careLimit - BatteryCare.HYSTERESIS

/**
 * The report's charge word for [reading], or null when it fits none. On power but discharging is
 * [Charge.paused] while battery care holds the charge ([heldByCare]); otherwise, a real power fault,
 * it is left out as before.
 */
internal fun reportedCharge(reading: BatteryReading, careLimit: Int?): Charge? =
    if (!reading.plugged) Charge.unplugged else when (reading.status) {
        ChargeStatus.charging -> Charge.charging
        ChargeStatus.full -> Charge.full
        ChargeStatus.paused -> Charge.paused
        ChargeStatus.discharging -> Charge.paused.takeIf { heldByCare(reading, careLimit) }
        ChargeStatus.unknown -> null
    }

/** The report's battery: Android's health word and cycle count, and battery care's [CareState]. */
internal object BatteryReport {
    /** Null without a battery broadcast that says a battery is present. A cycle count out of range is left out. */
    fun from(battery: Intent?, care: CareState): Battery? {
        if (battery == null || battery.action != Intent.ACTION_BATTERY_CHANGED ||
            !battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false)) return null
        val cycles = battery.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1).takeIf { it in 0..MAX_CYCLES }
        return Battery(health(battery.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)), cycles, care.care, care.limit)
    }

    fun health(value: Int) = when (value) {
        BatteryManager.BATTERY_HEALTH_GOOD -> BatteryHealth.good
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> BatteryHealth.overheat
        BatteryManager.BATTERY_HEALTH_DEAD -> BatteryHealth.dead
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> BatteryHealth.over_voltage
        BatteryManager.BATTERY_HEALTH_COLD -> BatteryHealth.cold
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> BatteryHealth.failure
        else -> BatteryHealth.unknown
    }
}

/** A warning about this Pixel's power, most urgent first. */
internal enum class PowerAlert {
    /** At 45 °C or more, and not back below 42 °C, for [BatteryWatch.HOT_MILLIS]. */
    hot,
    /** Paired, and on battery for [BatteryWatch.UNPLUGGED_MILLIS]: the charger came out, or the power went. */
    unplugged,
    /** Plugged in, yet the charge goes down. */
    draining,
}

/**
 * What [BatteryWatch] knows after a check. [last] is the last usable reading; [missing] says the
 * latest check got none, so [last] and [alerts] are from before it.
 */
internal data class PowerWatch(
    val last: BatteryReading? = null,
    val missing: Boolean = false,
    val alerts: Set<PowerAlert> = emptySet(),
) {
    /** The most urgent warning, or null. */
    val alert: PowerAlert? get() = PowerAlert.entries.firstOrNull { it in alerts }
}

/**
 * Warns about heat, power loss and battery drain from Android's battery readings (Status › This
 * Pixel, Recovery, the ongoing notice and the report). In memory, from the loop's start. Read only:
 * it changes no charging, power or battery setting; battery care ([BatteryCare]) owns the limit.
 *
 * - [PowerAlert.hot]: at [HOT_DECI_C] or more and not back below [COOL_DECI_C] for [HOT_MILLIS].
 *   Clears below [COOL_DECI_C].
 * - [PowerAlert.unplugged]: while paired, on battery for [UNPLUGGED_MILLIS], so reseating a cable
 *   doesn't count. Clears on power, or when the pairing ends.
 * - [PowerAlert.draining]: on power, the charge [DRAIN_POINTS] below the highest level of this stretch
 *   on power, or [DISCHARGE_POINTS] below while Android itself says discharging. Paused or full
 *   (Android holding the charge on purpose), or a charge at or above battery care's start level
 *   while care is on, starts a new stretch. Clears when the charge climbs
 *   [RECOVER_POINTS] above its lowest point, when Android says paused or full, or on unplugging
 *   ([PowerAlert.unplugged] then takes over).
 *
 * A missing reading neither raises nor clears a warning: it says so, and keeps the last one.
 */
internal class BatteryWatch(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private var last: BatteryReading? = null
    private var missing = false
    private var hotSince: Long? = null
    private var unpluggedSince: Long? = null
    /** The highest level in this stretch on power, and the lowest since [PowerAlert.draining] went up. */
    private var peak: Int? = null
    private var low: Int? = null
    private val alerts = mutableSetOf<PowerAlert>()

    @Volatile var now = PowerWatch()
        private set

    /**
     * [careLimit] is battery care's limit while it is on: at or above its start level, a charge that
     * holds or falls while plugged in is battery care at work, not drain.
     */
    @Synchronized fun update(reading: BatteryReading?, paired: Boolean, careLimit: Int? = null): PowerWatch {
        val at = clock()
        if (!paired) {
            unpluggedSince = null
            alerts -= PowerAlert.unplugged
        }
        missing = reading == null
        if (reading != null) {
            last = reading
            heat(reading, at)
            if (paired) power(reading, at)
            drain(reading, careLimit)
        }
        now = PowerWatch(last, missing, alerts.toSet())
        return now
    }

    private fun heat(reading: BatteryReading, at: Long) {
        when {
            reading.deciC >= HOT_DECI_C -> if (hotSince == null) hotSince = at
            reading.deciC < COOL_DECI_C -> {
                hotSince = null
                alerts -= PowerAlert.hot
            }
        }
        val since = hotSince
        if (since != null && at - since >= HOT_MILLIS) alerts += PowerAlert.hot
    }

    private fun power(reading: BatteryReading, at: Long) {
        if (reading.plugged) {
            unpluggedSince = null
            alerts -= PowerAlert.unplugged
            return
        }
        val since = unpluggedSince ?: at.also { unpluggedSince = it }
        if (at - since >= UNPLUGGED_MILLIS) alerts += PowerAlert.unplugged
    }

    private fun drain(reading: BatteryReading, careLimit: Int?) {
        val level = reading.percent
        val held = heldByCare(reading, careLimit)
        if (!reading.plugged || held || reading.status == ChargeStatus.paused || reading.status == ChargeStatus.full) {
            peak = level.takeIf { reading.plugged }
            low = null
            alerts -= PowerAlert.draining
            return
        }
        val top = maxOf(peak ?: level, level).also { peak = it }
        if (PowerAlert.draining in alerts) {
            val lowest = minOf(low ?: level, level).also { low = it }
            if (level >= lowest + RECOVER_POINTS) {
                alerts -= PowerAlert.draining
                peak = level
                low = null
            }
        } else if (top - level >= DRAIN_POINTS ||
            reading.status == ChargeStatus.discharging && top - level >= DISCHARGE_POINTS) {
            alerts += PowerAlert.draining
            low = level
        }
    }

    companion object {
        /** 45 °C, the same limit as standby's and Link's steady check. */
        const val HOT_DECI_C = 450
        const val COOL_DECI_C = 420
        const val HOT_MILLIS = 5 * 60_000L
        const val UNPLUGGED_MILLIS = 60_000L
        const val DRAIN_POINTS = 5
        const val DISCHARGE_POINTS = 2
        const val RECOVER_POINTS = 2
    }
}
