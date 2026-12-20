package nl.digitalpals.link.domain

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.GatewayReport
import nl.digitalpals.link.api.GatewayStatus

/**
 * Settings › Gateway (docs/design/gateway-settings/README.md): what every line,
 * chip and message says, from the call service's Gateway status (contract 4.10).
 * Pure, so every rule is unit tested; the screens only lay these out.
 */
object GatewayRules {
    /** The small mark at the end of a line. */
    enum class Mark { NONE, CHEVRON, TICK, WARN, ERROR, QUESTION }

    data class Line(val text: String, val mark: Mark)

    /** The invitation's lifetime (contract 4.10): the countdown ring is full at this. */
    const val INVITATION_SECONDS = 300L

    /** The Gateway page reads Link this often while it shows. */
    const val POLL_MS = 5_000L

    /** “Updated N s ago” turns amber after this long without an answer (README 3.8). */
    const val STALE_SECONDS = 15L

    // ---- the Settings line (README 3.1) --------------------------------------------------------

    /**
     * The line under Settings' Gateway row; null hides the row (404: an older Link).
     * The first match wins. [secondsLeft] is the invitation's time left, [lastSeen]
     * the Pixel's last report as a clock time (“13:56”, [lastSeenClock]).
     */
    fun settingsLine(
        status: GatewayStatus?,
        notFound: Boolean,
        unreachable: Boolean,
        paused: Boolean,
        secondsLeft: Long?,
        lastSeen: String?,
    ): Line? {
        if (notFound) return null
        if (unreachable) return Line("Can't reach Link", Mark.CHEVRON)
        if (paused) return Line(PAUSED_LINE, Mark.CHEVRON)
        if (status == null) return Line("Checking…", Mark.NONE)
        return when (status.state) {
            GatewayStatus.EMPTY -> Line("None yet · add a Pixel", Mark.CHEVRON)
            GatewayStatus.INVITED -> Line("Waiting for the Pixel · ${timeLeft(secondsLeft ?: 0)} left", Mark.CHEVRON)
            GatewayStatus.CLAIMED -> Line("Confirm the Pixel · ${timeLeft(secondsLeft ?: 0)} left", Mark.WARN)
            GatewayStatus.PAIRED -> pairedLine(status, lastSeen)
            GatewayStatus.LEGACY_TRIAL -> Line("Old trial pairing · remove it", Mark.WARN)
            else -> Line("Not set up on Link", Mark.CHEVRON)
        }
    }

    /** Not in the design's table: a paused phone can't read the Gateway (403 `device_disabled`). */
    const val PAUSED_LINE = "Not while this phone is paused"

    private fun pairedLine(s: GatewayStatus, lastSeen: String?): Line {
        val on = listOfNotNull(
            (true to s.calls).takeIf { s.switches.calls },
            (false to s.sms).takeIf { s.switches.sms },
        )
        if (on.isEmpty()) return Line("Calls and texts off", Mark.CHEVRON)
        if (on.all { it.second == GatewayStatus.ROUTE_OFFLINE }) {
            return Line(if (lastSeen != null) "Offline · last seen $lastSeen" else "Offline", Mark.WARN)
        }
        if (on.size == 2 && on.all { it.second == GatewayStatus.ROUTE_READY }) return Line("Calls and texts ready", Mark.TICK)
        // Ready routes first (“Texts ready · calls not ready”), calls before texts within each.
        val parts = on.sortedBy { if (it.second == GatewayStatus.ROUTE_READY) 0 else 1 }
            .map { (calls, route) -> "${if (calls) "calls" else "texts"} ${routeWord(route)}" }
        val text = parts.joinToString(" · ").replaceFirstChar { it.uppercaseChar() }
        return Line(text, if (on.any { it.second != GatewayStatus.ROUTE_READY }) Mark.WARN else Mark.TICK)
    }

    private fun routeWord(route: String): String = when (route) {
        GatewayStatus.ROUTE_READY -> "ready"
        GatewayStatus.ROUTE_OFFLINE -> "offline"
        GatewayStatus.ROUTE_UNAVAILABLE -> "not set up"
        GatewayStatus.ROUTE_OFF -> "off"
        else -> "not ready"
    }

    // ---- time left (README 3.3, 3.4) ----------------------------------------------------------

    /** Link's clock minus this phone's, from an answer's `Date` header read at [phoneNowMs]. */
    fun clockOffsetMs(serverDate: Instant?, phoneNowMs: Long): Long = serverDate?.let { it.toEpochMilli() - phoneNowMs } ?: 0L

    /**
     * Whole seconds left until Link's [deadline] (RFC 3339), on this phone's clock corrected by
     * [offsetMs]; rounded up, so 0 means the time is up. Null without a readable deadline.
     */
    fun secondsLeft(deadline: String?, offsetMs: Long, phoneNowMs: Long): Long? {
        val at = deadline?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
        val ms = at.toEpochMilli() - (phoneNowMs + offsetMs)
        return if (ms <= 0) 0 else (ms + 999) / 1000
    }

    /** “4:32”. */
    fun timeLeft(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
    }

    /** Amber under a minute. */
    fun timeLow(seconds: Long): Boolean = seconds < 60

    /** How full the countdown ring is, 0 to 1. */
    fun ringFraction(seconds: Long): Float = (seconds.coerceIn(0, INVITATION_SECONDS).toFloat() / INVITATION_SECONDS)

    /**
     * What TalkBack hears: it changes once a minute and at 30 s, never every second,
     * so a polite live region announces only those.
     */
    fun spokenTimeLeft(seconds: Long): String = when {
        seconds <= 0 -> "No time left"
        seconds <= 30 -> "30 seconds left"
        seconds <= 60 -> "1 minute left"
        else -> "${(seconds + 59) / 60} minutes left"
    }

    // ---- the switches and Right now (README 3.5) ----------------------------------------------

    /** The line under a switch: what it does, or that it does nothing while the route isn't [selected]. */
    fun switchLine(on: Boolean, selected: Boolean, calls: Boolean): String {
        val what = if (calls) "calls" else "texts"
        return when {
            !selected -> "Link isn't set up to use the Gateway for $what, so this does nothing yet"
            on -> "On · Link uses the Pixel for $what"
            else -> "Off · Link doesn't use the Pixel for $what"
        }
    }

    enum class Chip(val label: String) {
        READY("Ready"),
        NOT_READY("Not ready"),
        OFFLINE("Offline"),
        NOT_SET_UP("Not set up"),
        OFF("Off"),
    }

    data class RouteRow(val title: String, val chip: Chip, val reason: String) {
        /** TalkBack reads the chip with its row: “Calls, not ready, call audio needs a permission on the Pixel”. */
        val spoken: String get() = "$title, ${chip.label.lowercase()}, ${lowerFirst(reason)}"
    }

    /** One route of Right now: its chip and why, from `calls` or `sms` ([route]). */
    fun route(route: String, calls: Boolean, selected: Boolean, pixel: GatewayReport?): RouteRow {
        val title = if (calls) "Calls" else "Texts"
        return when (route) {
            GatewayStatus.ROUTE_READY -> RouteRow(title, Chip.READY, if (calls) "Through the Pixel" else "Sending and receiving")
            GatewayStatus.ROUTE_OFFLINE -> RouteRow(title, Chip.OFFLINE, "No word from the Pixel")
            GatewayStatus.ROUTE_OFF -> RouteRow(title, Chip.OFF, "Switched off")
            GatewayStatus.ROUTE_UNAVAILABLE -> RouteRow(
                title,
                Chip.NOT_SET_UP,
                when {
                    !selected -> "Link isn't set up to use the Gateway for ${if (calls) "calls" else "texts"}"
                    calls -> "Link's side failed: its call account"
                    else -> "Link's side failed: its text store"
                },
            )
            else -> RouteRow(title, Chip.NOT_READY, blocker(calls, pixel))
        }
    }

    /**
     * The first Pixel line in a route's way: SIM, mobile network, then for calls call
     * audio and calls from Link, for texts the texts line.
     */
    fun blocker(calls: Boolean, pixel: GatewayReport?): String {
        if (pixel != null) {
            if (pixel.selection != GatewayStatus.SIM_MATCHED) return simBlocker(pixel.selection)
            val signals = if (calls) {
                listOf(NETWORK to pixel.network, AUDIO to pixel.audio, INCOMING to pixel.incomingSip)
            } else {
                listOf(NETWORK to pixel.network, TEXTS to pixel.sms)
            }
            signals.firstOrNull { it.second != GatewayStatus.SIGNAL_READY }?.let { (name, value) -> return signalBlocker(name, value) }
        }
        return if (calls) "Waiting for the Pixel to sign in for calls" else "Waiting for the Pixel's next report"
    }

    private fun simBlocker(selection: String): String = when (selection) {
        GatewayStatus.SIM_MISSING -> "SIM not found"
        GatewayStatus.SIM_CHANGED -> "A different SIM: pair again"
        else -> "SIM not checked yet"
    }

    private fun signalBlocker(name: String, value: String): String = when (value) {
        GatewayStatus.SIGNAL_UNKNOWN -> "$name not checked yet"
        GatewayStatus.SIGNAL_UNAVAILABLE -> "$name unavailable"
        GatewayStatus.SIGNAL_NEEDS_PERMISSION -> "$name ${if (name == TEXTS) "need" else "needs"} a permission on the Pixel"
        GatewayStatus.SIGNAL_NEEDS_UNLOCK -> "The Pixel needs unlocking"
        else -> "$name not ready"
    }

    // ---- The Pixel (README 3.5) ----------------------------------------------------------------

    const val NETWORK = "Mobile network"
    const val INCOMING = "Calls from Link"
    const val AUDIO = "Call audio"
    const val TEXTS = "Texts"

    enum class PixelLineKind { SIM, NETWORK, INCOMING, AUDIO, TEXTS }

    data class PixelLine(val kind: PixelLineKind, val title: String, val value: String, val mark: Mark)

    /** SIM, Mobile network, Calls from Link, Call audio and Texts from a fresh report. */
    fun pixelLines(pixel: GatewayReport): List<PixelLine> = listOf(
        PixelLine(PixelLineKind.SIM, "SIM", simValue(pixel.selection), simMark(pixel.selection)),
        signalLine(PixelLineKind.NETWORK, NETWORK, pixel.network),
        signalLine(PixelLineKind.INCOMING, INCOMING, pixel.incomingSip),
        signalLine(PixelLineKind.AUDIO, AUDIO, pixel.audio),
        signalLine(PixelLineKind.TEXTS, TEXTS, pixel.sms),
    )

    fun simValue(selection: String): String = when (selection) {
        GatewayStatus.SIM_MATCHED -> "The one it was set up with"
        GatewayStatus.SIM_MISSING -> "Not found"
        GatewayStatus.SIM_CHANGED -> "A different SIM: pair again"
        else -> "Not checked yet"
    }

    private fun simMark(selection: String): Mark = when (selection) {
        GatewayStatus.SIM_MATCHED -> Mark.TICK
        GatewayStatus.SIM_MISSING, GatewayStatus.SIM_CHANGED -> Mark.ERROR
        else -> Mark.QUESTION
    }

    /** A signal's value; a ready mobile network reads “In service” as in every mockup. */
    fun signalValue(kind: PixelLineKind, value: String): String = when (value) {
        GatewayStatus.SIGNAL_READY -> if (kind == PixelLineKind.NETWORK) "In service" else "Ready"
        GatewayStatus.SIGNAL_UNAVAILABLE -> "Unavailable"
        GatewayStatus.SIGNAL_NEEDS_PERMISSION -> "Needs a permission on the Pixel"
        GatewayStatus.SIGNAL_NEEDS_UNLOCK -> "The Pixel needs unlocking"
        else -> "Not checked yet"
    }

    private fun signalMark(value: String): Mark = when (value) {
        GatewayStatus.SIGNAL_READY -> Mark.TICK
        GatewayStatus.SIGNAL_UNAVAILABLE -> Mark.ERROR
        GatewayStatus.SIGNAL_NEEDS_PERMISSION, GatewayStatus.SIGNAL_NEEDS_UNLOCK -> Mark.WARN
        else -> Mark.QUESTION
    }

    private fun signalLine(kind: PixelLineKind, title: String, value: String) = PixelLine(kind, title, signalValue(kind, value), signalMark(value))

    /** Version: “Link Gateway 0.9.4”, or that a 0.9.3 or older Pixel doesn't say. */
    fun version(appVersion: String?): String = appVersion?.takeIf { it.isNotBlank() }?.let { "Link Gateway $it" } ?: "Not reported (0.9.3 or older)"

    private val CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    private val DAY_CLOCK = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH)

    /**
     * Last seen: “Just now” under 10 s, “25 s ago”, “13:56 · 8 min ago” (today),
     * “Yesterday 22:10”, “3 Dec 22:10”, and “Not since Link started” without a time.
     * [serverNow] is Link's time now: this phone's clock plus the offset.
     */
    fun lastSeen(lastSeenAt: String?, serverNow: Instant, zone: ZoneId): String {
        val at = parse(lastSeenAt) ?: return "Not since Link started"
        val age = (serverNow.toEpochMilli() - at.toEpochMilli()) / 1000
        if (age < 10) return "Just now"
        if (age < 60) return "$age s ago"
        val day = at.atZone(zone).toLocalDate()
        val today = serverNow.atZone(zone).toLocalDate()
        val clock = CLOCK.format(at.atZone(zone))
        return when {
            day == today && age < 3600 -> "$clock · ${age / 60} min ago"
            day == today -> "$clock · ${age / 3600} h ago"
            day == today.minusDays(1) -> "Yesterday $clock"
            else -> DAY_CLOCK.format(at.atZone(zone))
        }
    }

    /** The time of the last report alone: “13:56”, “yesterday 22:10”, “3 Dec 22:10”. Null without one. */
    fun lastSeenClock(lastSeenAt: String?, serverNow: Instant, zone: ZoneId): String? {
        val at = parse(lastSeenAt) ?: return null
        val day = at.atZone(zone).toLocalDate()
        val today = serverNow.atZone(zone).toLocalDate()
        return when (day) {
            today -> CLOCK.format(at.atZone(zone))
            today.minusDays(1) -> "yesterday ${CLOCK.format(at.atZone(zone))}"
            else -> DAY_CLOCK.format(at.atZone(zone))
        }
    }

    /** The amber card when every route that is on is offline: “The Pixel hasn't reported for 8 minutes”. */
    fun offlineTitle(lastSeenAt: String?, serverNow: Instant, zone: ZoneId): String {
        val at = parse(lastSeenAt) ?: return "The Pixel hasn't reported since Link started"
        val minutes = (serverNow.toEpochMilli() - at.toEpochMilli()) / 60_000
        return when {
            minutes < 2 -> "The Pixel hasn't reported for a minute"
            minutes < 60 -> "The Pixel hasn't reported for $minutes minutes"
            else -> "The Pixel hasn't reported since ${lastSeenClock(lastSeenAt, serverNow, zone)}"
        }
    }

    /** Every route whose switch is on is offline (and one is on): the Settings line and the amber card. */
    fun allOnOffline(s: GatewayStatus): Boolean {
        val on = listOfNotNull(s.calls.takeIf { s.switches.calls }, s.sms.takeIf { s.switches.sms })
        return on.isNotEmpty() && on.all { it == GatewayStatus.ROUTE_OFFLINE }
    }

    /** “Updated 4 s ago”: the time since this phone's last answer. */
    fun updated(seconds: Long): String = "Updated ${seconds.coerceAtLeast(0)} s ago"

    private fun parse(iso: String?): Instant? = iso?.let { runCatching { Instant.parse(it) }.getOrNull() }

    private fun lowerFirst(s: String): String =
        if (s.length > 1 && s[0].isUpperCase() && s[1].isLowerCase()) s[0].lowercaseChar() + s.substring(1) else s

    // ---- Before you start (README 3.2) ---------------------------------------------------------

    /** What a failing check offers: Android's VPN settings, or Settings › Server address. */
    enum class Fix(val label: String) { VPN_SETTINGS("Turn off"), SERVER_ADDRESS("Use home address") }

    /** One line of Before you start. [ok] is null for the Pixel, which this phone can't check. */
    data class Check(val ok: Boolean?, val title: String, val detail: String, val fix: Fix? = null)

    /**
     * Wi-Fi (`TRANSPORT_WIFI` on the active network), no VPN (`TRANSPORT_VPN`), the home
     * network server address, and the Pixel in your hand. No location permission, so the
     * Wi-Fi's name stays unknown: Link decides whether it is the home's.
     */
    fun checks(wifi: Boolean, vpn: Boolean, address: ServerAddress.Kind): List<Check> = listOf(
        if (wifi) Check(true, "This phone on Wi-Fi", "Pair at home, on the home Wi-Fi") else Check(false, "This phone isn't on Wi-Fi", "Pair at home, on the home Wi-Fi"),
        if (!vpn) Check(true, "Tailscale off", "No VPN on this phone") else Check(false, "Tailscale is on", "A VPN is on: Link would see Tailscale", Fix.VPN_SETTINGS),
        if (address == ServerAddress.Kind.HOME) {
            Check(true, "Link at its home address", "Server address: home network")
        } else {
            Check(false, "Link at its Tailscale address", "Server address: Tailscale", Fix.SERVER_ADDRESS)
        },
        Check(null, "The Pixel in your hand", "Link Gateway open at Setup › Confirm Link"),
    )

    // ---- what Link's answers mean (README 3.3 to 3.6) ------------------------------------------

    /** What the person did, for the error mapping and Try again. */
    enum class Act {
        READ, ADD, CONFIRM, CALLS_ON, CALLS_OFF, TEXTS_ON, TEXTS_OFF, REMOVE, CANCEL,

        /** This Pixel: one of its settings, Apply again and Restore previous settings. */
        SILENT_ON, SILENT_OFF, SCREEN_ON, SCREEN_OFF, MEDIA_ON, MEDIA_OFF, REAPPLY, RESTORE,
        ;

        /** A change to the Pixel's own settings (PATCH `management`). */
        val management: Boolean get() = this in MANAGEMENT

        private companion object {
            val MANAGEMENT = setOf(SILENT_ON, SILENT_OFF, SCREEN_ON, SCREEN_OFF, MEDIA_ON, MEDIA_OFF, REAPPLY, RESTORE)
        }
    }

    /** What a failed request leads to. */
    sealed interface Failure {
        /** 401: the app's usual signed-out flow. */
        data object SignedOut : Failure

        /** 403 `device_disabled`: the usual paused banner, controls off. */
        data object Paused : Failure

        /** 404 on GET: an older Link without the Gateway: the Settings row hides. */
        data object NotFound : Failure

        /** GET with no answer: the last answer stays, greyed, under “Can't reach Link”. */
        data object Unreachable : Failure

        /** 403 `gateway_lan_only`: the Pair at home card. */
        data object PairAtHome : Failure

        /** 409 `gateway_not_claimed` (or 422) on Confirm: the claim-gone screen. */
        data object ClaimGone : Failure

        /** 503 on removal: the pairing is gone but Link is still tidying up. */
        data object Tidying : Failure

        /** A snackbar, with Try again when [retry]; [reread] reads the state again. */
        data class Notice(val text: String, val retry: Boolean, val reread: Boolean = false) : Failure
    }

    const val CANT_REACH = "Can't reach Link."
    const val PAIRED_NOTICE = "Gateway paired. Calls and texts stay off until you turn them on."
    const val CANCELLED_NOTICE = "Cancelled. Nothing was paired."
    const val REMOVED_NOTICE = "Gateway removed."
    const val ALREADY_PAIRED_NOTICE = "Another phone already paired a Gateway."

    /** “Calls are on. They work after the Pixel's next report, in about 10 seconds.” */
    fun turnedOnNotice(calls: Boolean): String =
        "${if (calls) "Calls" else "Texts"} are on. They work after the Pixel's next report, in about 10 seconds."

    /** What [e], the failure of [act], shows. */
    fun failure(act: Act, e: Throwable): Failure {
        val api = e as? ApiException
        // No answer (or not from the enrolled server): the page keeps what Link said last.
        if (api == null) return if (act == Act.READ) Failure.Unreachable else Failure.Notice(CANT_REACH, retry = true)
        if (api.httpStatus == 401) return Failure.SignedOut
        if (api.code == "device_disabled") return Failure.Paused
        return when (act) {
            Act.READ -> if (api.httpStatus == 404) Failure.NotFound else Failure.Unreachable
            Act.ADD -> when {
                api.code == "gateway_lan_only" -> Failure.PairAtHome
                api.code == "gateway_paired" -> Failure.Notice(ALREADY_PAIRED_NOTICE, retry = false, reread = true)
                else -> Failure.Notice("Link couldn't make an invitation. Try again in a moment.", retry = true)
            }
            Act.CONFIRM -> when {
                api.code == "gateway_lan_only" -> Failure.PairAtHome
                api.code == "gateway_not_claimed" || api.httpStatus == 409 || api.httpStatus == 422 -> Failure.ClaimGone
                else -> Failure.Notice("Link couldn't pair the Pixel. Try again in a moment.", retry = true)
            }
            Act.CALLS_ON, Act.CALLS_OFF, Act.TEXTS_ON, Act.TEXTS_OFF -> when {
                api.code == "gateway_not_paired" || api.httpStatus == 409 -> Failure.Notice("The Gateway was removed on another phone.", retry = false, reread = true)
                act == Act.CALLS_ON && api.httpStatus == 503 ->
                    Failure.Notice("Calls weren't turned on: Link couldn't reload its call setup.", retry = true, reread = true)
                act == Act.CALLS_OFF && api.httpStatus == 503 ->
                    Failure.Notice("Calls are off. Link is still reloading its call setup and keeps trying.", retry = false, reread = true)
                else -> Failure.Notice(
                    "${if (act == Act.CALLS_ON || act == Act.CALLS_OFF) "Calls" else "Texts"} weren't turned " +
                        "${if (act == Act.CALLS_ON || act == Act.TEXTS_ON) "on" else "off"}: Link couldn't save the change.",
                    retry = true,
                    reread = true,
                )
            }
            Act.REMOVE -> if (api.httpStatus == 503) Failure.Tidying else Failure.Notice("Link couldn't remove the Gateway. Try again in a moment.", retry = true, reread = true)
            Act.CANCEL -> Failure.Notice("Link couldn't cancel it. Try again in a moment.", retry = true, reread = true)
            // This Pixel: another phone's change wins; read it and let the owner decide again, never send it twice.
            Act.SILENT_ON, Act.SILENT_OFF, Act.SCREEN_ON, Act.SCREEN_OFF, Act.MEDIA_ON, Act.MEDIA_OFF, Act.REAPPLY, Act.RESTORE -> when {
                api.code == "settings_changed" -> Failure.Notice(PixelManagementRules.CHANGED_ELSEWHERE, retry = false, reread = true)
                api.code == "gateway_not_paired" || api.httpStatus == 409 -> Failure.Notice("The Gateway was removed on another phone.", retry = false, reread = true)
                api.httpStatus == 404 -> Failure.Notice(PixelManagementRules.NOT_HERE, retry = false, reread = true)
                api.httpStatus == 422 -> Failure.Notice(PixelManagementRules.REFUSED, retry = false, reread = true)
                else -> Failure.Notice(PixelManagementRules.CANT_SAVE, retry = true, reread = true)
            }
        }
    }
}

/**
 * The invitation as the owner types it on the Pixel (README 3.3): exactly the
 * invitation's characters, in groups of four, as many whole groups per row as fit.
 * Removing the spaces and line breaks gives back exactly the invitation's bytes.
 */
object InvitationText {
    const val GROUP = 4

    fun groups(invitation: String): List<String> = invitation.chunked(GROUP)

    /** Rows of [perRow] groups (at least one). */
    fun rows(invitation: String, perRow: Int): List<List<String>> = groups(invitation).chunked(perRow.coerceAtLeast(1))

    /** What the screen shows: groups split by a space, rows by a line break. */
    fun shown(invitation: String, perRow: Int): String = rows(invitation, perRow).joinToString("\n") { it.joinToString(" ") }

    /** What the Pixel keeps of what was typed (Gateway 0.9.3 drops spaces and line breaks). */
    fun typed(shown: String): String = shown.filterNot { it == ' ' || it == '\n' || it == '\r' || it == '\t' }

    /**
     * Whole groups that fit [available] wide when one character is [charWidth] wide and
     * groups are a character apart: four groups need 4×4 + 3 characters.
     */
    fun perRow(available: Float, charWidth: Float): Int {
        if (charWidth <= 0f) return 1
        val chars = (available / charWidth + 0.001f).toInt()
        return ((chars + 1) / (GROUP + 1)).coerceAtLeast(1)
    }

    enum class Kind { DIGIT, LETTER, SYMBOL }

    fun kind(c: Char): Kind = when (c) {
        in '0'..'9' -> Kind.DIGIT
        in 'a'..'z', in 'A'..'Z' -> Kind.LETTER
        else -> Kind.SYMBOL
    }

    /** One character as TalkBack should say it, so it can be typed: “open brace”, “capital S”. */
    fun spoken(c: Char): String = when (c) {
        '{' -> "open brace"
        '}' -> "close brace"
        '"' -> "quote"
        ':' -> "colon"
        ',' -> "comma"
        '.' -> "dot"
        '_' -> "underscore"
        '-' -> "dash"
        '+' -> "plus"
        '/' -> "slash"
        '=' -> "equals"
        in 'A'..'Z' -> "capital $c"
        else -> c.toString()
    }

    /** A row as TalkBack reads it: “row 1: open brace, quote, v, e, …”. */
    fun spokenRow(number: Int, groups: List<String>): String =
        "row $number: " + groups.joinToString(", ") { g -> g.map(::spoken).joinToString(", ") }

    /** The claim's 16 characters in four groups: “3f9a 0c47 b2e8 1d65”. */
    fun codeGroups(code: String): List<String> = code.chunked(GROUP)

    /** The code one character at a time, group by group: “3 f 9 a, 0 c 4 7, …”. */
    fun spokenCode(code: String): String = codeGroups(code).joinToString(", ") { it.toList().joinToString(" ") }
}
