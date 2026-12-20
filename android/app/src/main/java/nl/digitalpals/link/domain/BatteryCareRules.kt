package nl.digitalpals.link.domain

import nl.digitalpals.link.api.BatteryCare
import nl.digitalpals.link.api.BatteryCarePatch
import nl.digitalpals.link.api.GatewayBattery

/**
 * Battery care (docs/server-settings.md, section B): the merge and checks of a PATCH, a
 * port of contract.MergeBatteryCare tested against the `patch_cases` of
 * server/callsvc/contract/testdata/battery_care_rules.json (with contract.BatteryCareNotice,
 * so the app knows which notice the other phones get), and every word the app shows about
 * it: Settings › Gateway's section and the Status screen's battery line.
 */
object BatteryCareRules {
    /** Why a change can't be made. */
    enum class Problem { NOTHING, LIMIT }

    sealed interface Merge {
        /** The group after the change. */
        data class Ok(val care: BatteryCare) : Merge

        /** `422 invalid_field` on [field]. */
        data class Invalid(val field: String, val problem: Problem) : Merge
    }

    const val FIELD = "battery_care"
    const val FIELD_LIMIT = "battery_care.limit_percent"

    const val MIN_PERCENT = 60
    const val MAX_PERCENT = 95
    const val STEP_PERCENT = 5
    const val DEFAULT_PERCENT = 80

    /** contract.BatteryCareLimitValid: 60 to 95, a multiple of 5. */
    fun limitValid(p: Int): Boolean = p in MIN_PERCENT..MAX_PERCENT && p % STEP_PERCENT == 0

    /** The levels the screen offers, lowest first: 60, 65 … 95. */
    val LIMITS: List<Int> = (MIN_PERCENT..MAX_PERCENT step STEP_PERCENT).toList()

    /** [patch] merged into [stored] and checked, in the call service's order: an absent or empty patch, then the limit. */
    fun merge(stored: BatteryCare, patch: BatteryCarePatch?): Merge {
        if (patch == null || (patch.enabled == null && patch.limitPercent == null)) return Merge.Invalid(FIELD, Problem.NOTHING)
        if (patch.limitPercent != null && !limitValid(patch.limitPercent)) return Merge.Invalid(FIELD_LIMIT, Problem.LIMIT)
        return Merge.Ok(BatteryCare(patch.enabled ?: stored.enabled, patch.limitPercent ?: stored.limitPercent))
    }

    /** contract.BatteryCareNotice: the server_change the other phones get for [stored] → [merged], or null. */
    fun notice(stored: BatteryCare, merged: BatteryCare): String? = when {
        merged.enabled && (!stored.enabled || merged.limitPercent != stored.limitPercent) -> ServerAlerts.BATTERY_CARE_ON
        !merged.enabled && stored.enabled -> ServerAlerts.BATTERY_CARE_OFF
        else -> null
    }

    /** What the section says when a change can't be made, for Link's `422` on [field]. */
    fun refusal(field: String?): String = when (field) {
        FIELD_LIMIT -> "Link can't use that level."
        FIELD -> "Nothing changed."
        else -> QuietHoursRules.NOT_TAKEN
    }

    fun refusal(problem: Problem): String = refusal(if (problem == Problem.LIMIT) FIELD_LIMIT else FIELD)

    /** “80%”. */
    fun percent(p: Int): String = "$p%"

    const val TITLE = "Battery care"
    const val SWITCH = "Limit charging"
    const val LEVEL = "Stop charging at"
    const val WHY = "Protects the Pixel's battery while it's always plugged in."

    /** Under the switch. */
    fun switchLine(care: BatteryCare): String =
        if (care.enabled) "Charges to ${percent(care.limitPercent)}, then starts again at ${percent(care.limitPercent - STEP_PERCENT)}" else "Charges to 100%"

    // ---- the Status screen --------------------------------------------------------------------

    /** Android's battery health in words. */
    fun health(h: String): String = when (h) {
        GatewayBattery.HEALTH_GOOD -> "Good"
        GatewayBattery.HEALTH_OVERHEAT -> "Overheating"
        GatewayBattery.HEALTH_DEAD -> "Worn out"
        GatewayBattery.HEALTH_OVER_VOLTAGE -> "Over voltage"
        GatewayBattery.HEALTH_COLD -> "Too cold"
        GatewayBattery.HEALTH_FAILURE -> "Failing"
        else -> "Health unknown"
    }

    /** Health other than good or unknown: worth a look. */
    fun healthBad(h: String?): Boolean = h != null && h != GatewayBattery.HEALTH_GOOD && h != GatewayBattery.HEALTH_UNKNOWN && h in GatewayBattery.HEALTHS

    /**
     * The battery line in amber: health other than good, or a Pixel that can't limit its
     * charge (`care: unavailable`). The iPhone uses the same rule (`StatusRules.batteryNeedsLook`).
     */
    fun needsLook(b: GatewayBattery): Boolean = healthBad(b.health) || b.care == GatewayBattery.CARE_UNAVAILABLE

    /** “312 cycles”, “1 cycle”. */
    fun cycles(n: Int): String = if (n == 1) "1 cycle" else "$n cycles"

    /** What the Pixel does with its charge: “Limited to 80%”, “Charges to 100%”, “Can't limit charging”. */
    fun care(care: String, limit: Int?): String? = when (care) {
        GatewayBattery.CARE_ON -> if (limit != null) "Limited to ${percent(limit)}" else "Limited"
        GatewayBattery.CARE_OFF -> "Charges to 100%"
        GatewayBattery.CARE_UNAVAILABLE -> "Can't limit charging"
        else -> null
    }

    /**
     * The battery's health line after its level: “Good · 312 cycles · Limited to 80%”, or
     * null from a Gateway that doesn't report it.
     */
    fun healthLine(b: GatewayBattery): String? {
        val health = b.health ?: return null
        return listOfNotNull(health(health), b.cycles?.let(::cycles), b.care?.let { care(it, b.careLimitPercent) }).joinToString(" · ")
    }
}
