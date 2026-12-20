package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.os.SystemClock
import android.util.Log
import nl.digitalpals.link.gateway.DiagnosticLog
import nl.digitalpals.link.gateway.contract.Care
import nl.digitalpals.link.gateway.contract.DEFAULT_CHARGE_LIMIT
import nl.digitalpals.link.gateway.contract.NO_CHARGE_LIMIT
import nl.digitalpals.link.gateway.contract.validCareLimit
import nl.digitalpals.link.gateway.contract.validChargeLimit

/** The Pixel charger's two levels: charging stops at [stop] percent and starts again at [start]. */
internal data class Levels(val stop: Int, val start: Int)

/** The charger, through the root helper only. Null or false without the root helper or the nodes. */
internal interface Charger {
    fun levels(): Levels?
    fun set(levels: Levels): Boolean
}

/**
 * Battery care's own record: the limit in force (the newest change from Link or the paired Whombat
 * box), Link's own last limit, and the charger's levels from before care first changed them.
 */
internal interface CareStore {
    /** The limit in force, or [DEFAULT_CHARGE_LIMIT] when nobody set one. */
    fun limit(): Int
    fun setLimit(limit: Int)
    fun original(): Levels?
    fun setOriginal(levels: Levels?)
    /**
     * The last limit Link itself sent, so a limit Link repeats in its next challenge isn't taken for a
     * change; null when none was kept (a store from before Whombat could change the limit).
     */
    fun linkLimit(): Int? = null
    fun setLinkLimit(limit: Int) = Unit
}

/** Device-protected, so battery care applies from boot, before the first unlock. Plain numbers only. */
internal class AndroidCareStore(context: Context) : CareStore {
    private val prefs = Device.prefs(context, "battery_care")

    override fun limit() = prefs.getInt(LIMIT, DEFAULT_CHARGE_LIMIT).takeIf(::validChargeLimit) ?: DEFAULT_CHARGE_LIMIT

    override fun setLimit(limit: Int) {
        require(validChargeLimit(limit))
        check(prefs.edit().putInt(LIMIT, limit).commit())
    }

    override fun original(): Levels? {
        val stop = prefs.getInt(STOP, -1)
        val start = prefs.getInt(START, -1)
        return Levels(stop, start).takeIf { stop in 1..100 && start in 0 until stop }
    }

    override fun setOriginal(levels: Levels?) {
        val edit = prefs.edit()
        if (levels == null) edit.remove(STOP).remove(START) else edit.putInt(STOP, levels.stop).putInt(START, levels.start)
        check(edit.commit())
    }

    override fun linkLimit() = prefs.getInt(LINK, -1).takeIf(::validChargeLimit)

    override fun setLinkLimit(limit: Int) {
        require(validChargeLimit(limit))
        check(prefs.edit().putInt(LINK, limit).commit())
    }

    private companion object {
        const val LIMIT = "limit"
        const val LINK = "link_limit"
        const val STOP = "original_stop"
        const val START = "original_start"
    }
}

/** What battery care does now: [limit] is the stop level while [care] is [Care.on], else null. */
internal data class CareState(val care: Care, val limit: Int? = null) {
    init { require(if (care == Care.on) limit != null && validCareLimit(limit) else limit == null) }
}

/**
 * Battery care: keeps the always-plugged-in Pixel's charge at Link's limit, so the battery isn't held
 * at 100%. It writes the limit to the charger's stop level and the limit minus [HYSTERESIS] to its
 * start level, so charging doesn't flutter around the limit. It saves the charger's own levels first
 * and puts them back when care is turned off ([NO_CHARGE_LIMIT]). It changes nothing else.
 *
 * It applies at start, on power, when Link's limit changes, and checks again every [CHECK_MILLIS],
 * writing the levels again when something else changed them. Without the root helper or the nodes it
 * changes nothing and says [Care.unavailable]. Its log lines carry fixed words and charge levels only.
 */
internal class BatteryCare(
    private val charger: Charger,
    private val store: CareStore,
    phone: PhoneProfile,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val log: (String) -> Unit = {
        Log.i(TAG, it)
        DiagnosticLog.add(it)
    },
    /** Each minute's read-back, at debug level: shows the limit holds without filling the log at info. */
    private val trace: (String) -> Unit = { Log.d(TAG, it) },
) {
    /** No probes, writes or saved instructions for an unreviewed charger, even with working root. */
    val supported = phone.chargeLevels

    /** The state after the last check; unavailable until the first one. */
    @Volatile var state = CareState(Care.unavailable)
        private set
    private var checkedAt: Long? = null
    /** The levels this process wrote or found in place, to tell when something else changed them. */
    private var applied: Levels? = null

    /**
     * Link's limit from a challenge. Link repeats it in every challenge, so only a new value is a
     * change: it then applies at once. A repeat leaves the newest change in force, also one the
     * paired Whombat box made since ([choose]).
     */
    @Synchronized fun instruct(limit: Int): CareState {
        require(validChargeLimit(limit))
        if (!supported) return state
        val seen = store.linkLimit()
        if (limit == (seen ?: store.limit())) {
            if (seen == null) runCatching { store.setLinkLimit(limit) }
            return check()
        }
        store.setLimit(limit)
        runCatching { store.setLinkLimit(limit) }
        log("battery care: Link asked for ${describe(limit)}")
        return check(force = true)
    }

    /**
     * The paired Whombat box's limit ([NO_CHARGE_LIMIT] for off): the newest change, kept until Link
     * changes its own limit, and applied now. Throws when it couldn't be kept.
     */
    @Synchronized fun choose(limit: Int): CareState {
        require(validChargeLimit(limit))
        if (!supported) return state
        // Link's own limit as it stands, so its next repeat isn't taken for a change.
        if (store.linkLimit() == null) store.setLinkLimit(store.limit())
        if (limit != store.limit()) {
            store.setLimit(limit)
            log("battery care: Whombat asked for ${describe(limit)}")
        }
        return check(force = true)
    }

    /**
     * Applies the kept limit when [force]d, before the first check, while unavailable (the root helper
     * may have started since), or when [CHECK_MILLIS] have passed. Otherwise returns the last state.
     */
    @Synchronized fun check(force: Boolean = false): CareState {
        if (!supported) return state
        val now = clock()
        val last = checkedAt
        if (!force && last != null && state.care != Care.unavailable && now - last in 0 until CHECK_MILLIS) return state
        checkedAt = now
        val next = try { apply() } catch (_: Exception) { unavailable() }
        if (next != state) log(when (next.care) {
            Care.on -> "battery care: on, charging stops at ${next.limit}% and starts at ${next.limit!! - HYSTERESIS}%"
            Care.off -> "battery care: off"
            Care.unavailable -> "battery care: unavailable (no root helper or charge nodes)"
        })
        state = next
        return next
    }

    private fun apply(): CareState {
        val current = charger.levels() ?: return unavailable()
        val limit = store.limit()
        if (limit == NO_CHARGE_LIMIT) {
            val original = store.original()
            if (original != null) {
                if (current != original && !charger.set(original)) return unavailable()
                store.setOriginal(null)
                log("battery care: the charger's own levels are back")
            }
            applied = null
            return CareState(Care.off)
        }
        val target = Levels(limit, limit - HYSTERESIS)
        // Saved before the first write: turning care off must find them, even after a restart.
        if (store.original() == null) {
            store.setOriginal(current)
            log("battery care: saved the charger's own levels, stop ${current.stop}%, start ${current.start}%")
        }
        if (current != target) {
            if (!charger.set(target)) return unavailable()
            if (applied == target) log("battery care: something else changed the charge levels to stop ${current.stop}%, start ${current.start}%; set them again")
        } else {
            trace("battery care: levels in place, stop ${current.stop}%, start ${current.start}%")
        }
        applied = target
        return CareState(Care.on, limit)
    }

    private fun unavailable(): CareState {
        applied = null
        return CareState(Care.unavailable)
    }

    companion object {
        const val TAG = "LinkBatteryCare"
        const val HYSTERESIS = 5
        /**
         * A cheap read through the root helper. The Pixel's own charging code rewrites the levels when
         * its charging policy changes (Adaptive Charging, Charging optimization), so care puts its own
         * back within a minute. See BATTERY.md.
         */
        const val CHECK_MILLIS = 60_000L

        fun describe(limit: Int) = if (limit == NO_CHARGE_LIMIT) "no limit" else "a limit of $limit%"

        @Volatile private var instance: BatteryCare? = null

        /** One per process: Gateway's screen and service share it. Its charger is the app's root helper. */
        fun get(context: Context): BatteryCare = instance ?: synchronized(this) {
            instance ?: run {
                val app = context.applicationContext
                val owner = app as? VoiceOwner
                val charger = object : Charger {
                    override fun levels(): Levels? = owner?.chargeLevels()?.takeIf { it.size == 2 }?.let { Levels(it[0], it[1]) }
                    override fun set(levels: Levels) = owner?.setChargeLevels(levels.stop, levels.start) == true
                }
                BatteryCare(charger, AndroidCareStore(app), PhoneProfile.current).also { instance = it }
            }
        }
    }
}
