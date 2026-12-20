package nl.digitalpals.link.domain

import java.util.Locale
import nl.digitalpals.link.api.GatewayManagement
import nl.digitalpals.link.api.GatewayManagementReport
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.domain.GatewayRules.Act
import nl.digitalpals.link.domain.GatewayRules.Mark

/**
 * Link › Link Gateway › This Pixel (docs/pixel-management.md): the Pixel's own settings that
 * Link keeps for the pairing, what the Pixel last said about them, and its health. Every word of
 * the group comes from here; the screen only lays it out.
 *
 * The saved choice and the Pixel's state can differ: a change the Pixel hasn't seen yet, a
 * setting someone changed on the Pixel by hand, one this Pixel can't apply, or no recent report.
 */
object PixelManagementRules {
    /** The three switches, in the page's order. */
    enum class Setting(val title: String, val what: String) {
        SILENT("Silence this Pixel", "Mutes ringing, notifications and vibration. Call audio and alarms stay unchanged."),
        SCREEN("Reduce screen wakes", "A 15-second timeout and no ambient wakes. Calls may still light the screen."),
        MEDIA("Mute media", "Sets the Pixel’s current media volume to zero."),
    }

    /** Where a setting is on the Pixel, as far as Link knows. */
    enum class Effect {
        OFF,
        APPLIED,

        /** The Pixel hasn't applied the latest choice yet (or its report is for an older revision). */
        PENDING,

        /** Changed on the Pixel by hand since Link Gateway applied it. */
        CHANGED,

        /** This Pixel can't apply it now. */
        UNAVAILABLE,

        /** The Pixel reports and is fresh, but hasn't said (an older Link Gateway, or a state this app doesn't know). */
        UNKNOWN,

        /** No fresh report from the Pixel: Link no longer knows. */
        STALE,
    }

    /** The [GatewayRules.Act] that turns [setting] [on] or off: the error mapping and Try again. */
    fun act(setting: Setting, on: Boolean): Act = when (setting) {
        Setting.SILENT -> if (on) Act.SILENT_ON else Act.SILENT_OFF
        Setting.SCREEN -> if (on) Act.SCREEN_ON else Act.SCREEN_OFF
        Setting.MEDIA -> if (on) Act.MEDIA_ON else Act.MEDIA_OFF
    }

    fun saved(m: GatewayManagement, setting: Setting): Boolean = when (setting) {
        Setting.SILENT -> m.silent
        Setting.SCREEN -> m.screen
        Setting.MEDIA -> m.media
    }

    private fun reported(r: GatewayManagementReport, setting: Setting): String = when (setting) {
        Setting.SILENT -> r.silent
        Setting.SCREEN -> r.screen
        Setting.MEDIA -> r.media
    }

    /**
     * The Pixel's state for [setting]. Without a report it is [Effect.STALE] while the Pixel's own
     * report isn't fresh ([fresh] is false) and [Effect.UNKNOWN] otherwise; a report for an older
     * revision is still [Effect.PENDING].
     */
    fun effect(m: GatewayManagement, setting: Setting, fresh: Boolean): Effect {
        if (!fresh) return Effect.STALE
        val r = m.report ?: return Effect.UNKNOWN
        if (r.revision != m.revision) return Effect.PENDING
        return when (reported(r, setting)) {
            GatewayManagementReport.OFF -> Effect.OFF
            GatewayManagementReport.APPLIED -> Effect.APPLIED
            GatewayManagementReport.PENDING -> Effect.PENDING
            GatewayManagementReport.CHANGED -> Effect.CHANGED
            GatewayManagementReport.UNAVAILABLE -> Effect.UNAVAILABLE
            else -> Effect.UNKNOWN
        }
    }

    /** How a state line looks: blue with a tick, orange with a warning, or plain grey. */
    enum class Tone { GOOD, WARN, QUIET }

    data class StateLine(val text: String, val tone: Tone)

    const val NEEDS_CONSENT = "On the Pixel, open Link Gateway › Recovery › Allow Pixel controls"
    const val STALE = "No recent report"
    const val NEEDS_ROOT = "Needs the Pixel's root helper"
    const val UNSUPPORTED = "Gateway couldn’t verify the change"

    /** Why the Pixel can't apply a setting: consent first, then root, else it isn't supported. */
    fun unavailable(r: GatewayManagementReport?): String = when {
        r != null && !r.consent -> NEEDS_CONSENT
        r != null && !r.root -> NEEDS_ROOT
        else -> UNSUPPORTED
    }

    /**
     * The line under a switch: the saved choice ([on], its new place while it changes) against
     * the Pixel's state. Null when both say off: nothing to tell.
     */
    fun stateLine(on: Boolean, effect: Effect, report: GatewayManagementReport?): StateLine? = if (on) {
        when (effect) {
            Effect.APPLIED -> StateLine("On the Pixel now", Tone.GOOD)
            Effect.PENDING -> StateLine("Waiting for the Pixel…", Tone.QUIET)
            Effect.CHANGED -> StateLine("Changed on the Pixel by hand", Tone.WARN)
            Effect.UNAVAILABLE -> StateLine(unavailable(report), Tone.WARN)
            Effect.OFF -> StateLine("Still off on the Pixel", Tone.WARN)
            Effect.UNKNOWN -> StateLine("The Pixel hasn't reported it yet", Tone.QUIET)
            Effect.STALE -> StateLine(STALE, Tone.QUIET)
        }
    } else {
        when (effect) {
            Effect.APPLIED -> StateLine("Still active on the Pixel", Tone.WARN)
            Effect.PENDING -> StateLine("Restoring on the Pixel…", Tone.QUIET)
            Effect.CHANGED -> StateLine("Left as someone set it on the Pixel", Tone.QUIET)
            Effect.UNAVAILABLE -> StateLine(
                if (report?.consent == false) "On the Pixel, open Link Gateway › Recovery › Retry restore" else unavailable(report),
                Tone.WARN,
            )
            Effect.OFF, Effect.UNKNOWN, Effect.STALE -> null
        }
    }

    /**
     * Apply again shows while a setting that is on isn't on the Pixel (changed by hand, refused,
     * still off), or one that is off is still on: the Pixel can be asked once more. A Pixel without
     * a fresh report, or one still applying the change, needs no second ask.
     */
    fun offerReapply(m: GatewayManagement, fresh: Boolean): Boolean = Setting.entries.any { s ->
        val e = effect(m, s, fresh)
        if (saved(m, s)) e == Effect.CHANGED || e == Effect.UNAVAILABLE || e == Effect.OFF
        else e == Effect.APPLIED || e == Effect.UNAVAILABLE && m.report?.consent == true
    }

    /** Restore shows while any choice is on, or the Pixel still says one is applied. */
    fun offerRestore(m: GatewayManagement, fresh: Boolean): Boolean =
        Setting.entries.any { s -> saved(m, s) || effect(m, s, fresh) == Effect.APPLIED }

    const val REAPPLY = "Apply again"

    /** Apply again's line: what it fixes. */
    fun reapplyLine(m: GatewayManagement, fresh: Boolean): String =
        if (Setting.entries.any { saved(m, it) && effect(m, it, fresh) == Effect.CHANGED }) {
            "Puts back what was changed on the Pixel by hand"
        } else {
            "Asks the Pixel to apply these settings once more"
        }

    const val RESTORE = "Restore previous settings"
    const val RESTORE_LINE = "Turns all three off. The Pixel goes back to its own settings."

    /** Under the group: what stays as it is, and the way back without Link. */
    const val FOOTER = "Your Link phones still ring, and the power button still wakes the Pixel. " +
        "To restore settings offline, open Recovery in Link Gateway on the Pixel."

    // ---- the notices ---------------------------------------------------------------------------

    const val REAPPLY_NOTICE = "Asked the Pixel to apply them again."
    const val RESTORE_NOTICE = "Restoring the Pixel's own settings."
    const val CHANGED_ELSEWHERE = "These settings just changed on another phone. Check them and try again."
    const val CANT_SAVE = "Link couldn't save the Pixel's settings."
    const val NOT_HERE = "This Link can't change the Pixel's settings."
    const val REFUSED = "Link didn't take that change."

    // ---- the Pixel's health --------------------------------------------------------------------

    enum class HealthKind { CONSENT, ROOT, UNLOCKED, SPAM, STANDBY, SCREEN, POWER }

    data class HealthLine(val kind: HealthKind, val title: String, val value: String, val mark: Mark)

    /** The Pixel's health from its report: what Link Gateway needs, then the screen and power. */
    fun health(r: GatewayManagementReport): List<HealthLine> = listOf(
        if (r.consent) {
            HealthLine(HealthKind.CONSENT, "Settings control", "Allowed on the Pixel", Mark.TICK)
        } else {
            HealthLine(HealthKind.CONSENT, "Settings control", NEEDS_CONSENT, Mark.WARN)
        },
        if (r.root) {
            HealthLine(HealthKind.ROOT, "Root access", "Available", Mark.TICK)
        } else {
            HealthLine(HealthKind.ROOT, "Root access", "Unavailable for device settings", Mark.WARN)
        },
        if (r.unlocked) {
            HealthLine(HealthKind.UNLOCKED, "Unlocked since it started", "Yes", Mark.TICK)
        } else {
            HealthLine(HealthKind.UNLOCKED, "Unlocked since it started", "Unlock the Pixel once to resume texts", Mark.WARN)
        },
        if (r.spam) {
            HealthLine(HealthKind.SPAM, "Spam labels", "Available", Mark.TICK)
        } else {
            HealthLine(HealthKind.SPAM, "Spam labels", "To enable, open Link Gateway › Recovery › Allow spam labels", Mark.QUESTION)
        },
        HealthLine(HealthKind.STANDBY, "Standby", if (r.standby) "On · Gateway stays awake with the screen off" else "Off", Mark.NONE),
        HealthLine(HealthKind.SCREEN, "Screen", screen(r), Mark.NONE),
        power(r),
    )

    /** “Off · on for 1 min 30 s, 3 wakes since Link Gateway started”. */
    fun screen(r: GatewayManagementReport): String {
        val now = when (r.display) {
            GatewayManagementReport.DISPLAY_ON -> "On"
            GatewayManagementReport.DISPLAY_OFF -> "Off"
            GatewayManagementReport.DISPLAY_DOZE -> "Dimmed (ambient display)"
            else -> "Not known"
        }
        val wakes = if (r.wakes == 1L) "1 wake" else "${r.wakes.coerceAtLeast(0)} wakes"
        return "$now · on for ${duration(r.screenOnS)}, $wakes since Link Gateway started"
    }

    /** “45 s”, “1 min 30 s”, “2 h 5 min”. */
    fun duration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return when {
            s < 60 -> "$s s"
            s < 3600 -> if (s % 60 == 0L) "${s / 60} min" else "${s / 60} min ${s % 60} s"
            else -> if (s / 60 % 60 == 0L) "${s / 3600} h" else "${s / 3600} h ${s / 60 % 60} min"
        }
    }

    /** “26.4 °C”, from tenths of a degree. */
    fun temperature(deciC: Int): String = String.format(Locale.ROOT, "%.1f °C", deciC / 10.0)

    fun power(r: GatewayManagementReport): HealthLine {
        val (value, mark) = when (r.power) {
            GatewayManagementReport.POWER_OK -> "No warnings" to Mark.TICK
            GatewayManagementReport.POWER_HOT -> "Too hot" to Mark.WARN
            GatewayManagementReport.POWER_UNPLUGGED -> "Not plugged in" to Mark.WARN
            GatewayManagementReport.POWER_DRAINING -> "Plugged in, but the battery is draining" to Mark.WARN
            else -> "Not known" to Mark.QUESTION
        }
        return HealthLine(HealthKind.POWER, "Power", listOfNotNull(value, r.tempDeciC?.let(::temperature)).joinToString(" · "), mark)
    }

    /** The health group's note: “Reported 8 s ago”, from the Pixel's report age plus the answer's. */
    fun reported(seconds: Long): String = "Reported ${seconds.coerceAtLeast(0)} s ago"

    /** Link keeps a report this long (contract 4.10's `age_s` is under it): older reads amber. */
    const val REPORT_FRESH_S = 30L

    /** The health group without a report: why there's nothing to show. */
    fun noReport(status: GatewayStatus): String = when {
        status.pixel == null -> "Not known while the Pixel isn't reporting. It shows again with its next report."
        else -> "Waiting for a device report. Check that Link Gateway is up to date."
    }
}
