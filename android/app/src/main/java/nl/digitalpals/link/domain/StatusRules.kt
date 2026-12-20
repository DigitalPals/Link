package nl.digitalpals.link.domain

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import nl.digitalpals.link.api.GatewayBattery
import nl.digitalpals.link.api.GatewayHealth
import nl.digitalpals.link.api.GatewayRadio
import nl.digitalpals.link.api.GatewayRadioBucket
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.LineHealth
import nl.digitalpals.link.api.PhoneHealth
import nl.digitalpals.link.api.ServerHealth

/**
 * The Status screen and the signal bars in the top bars (contract 4.11): what
 * GET /v1/status means, in words and colours. Green is fine, amber needs a
 * look, red means calls or texts can't get through. Grey is not known.
 */
object StatusRules {
    /** GET /v1/status every 5 s while the Status screen shows. */
    const val POLL_MS = 5_000L

    /** The bars in the top bars: every 30 s while a list shows. */
    const val BARS_POLL_MS = 30_000L

    /** An answer older than this is stale: the bars dim and the screen says when it last heard. */
    const val STALE_MS = 2 * BARS_POLL_MS + 15_000L

    /** One history bucket, and how far the strip reaches back. */
    val BUCKET: Duration = Duration.ofMinutes(5)
    val HISTORY: Duration = Duration.ofHours(24)
    val SLOTS: Int = (HISTORY.toMinutes() / BUCKET.toMinutes()).toInt()

    enum class Tone { GOOD, WARN, BAD, NONE }

    /** A line of a section: [title], [value], and its colour. */
    data class Row(val title: String, val value: String, val tone: Tone = Tone.NONE)

    /** The top bars' signal: [bars] of 4, a [label] such as 5G, crossed out for [noService], [dim] when not current. */
    data class Bars(val bars: Int, val label: String?, val noService: Boolean, val dim: Boolean) {
        /** What TalkBack reads. */
        val description: String
            get() = when {
                noService -> "Pixel: no mobile service"
                label == null && bars == 0 && dim -> "Pixel signal not known"
                else -> "Pixel signal: $bars of 4 bars" + (label?.let { ", $it" } ?: "") + if (dim) ", not current" else ""
            }
    }

    fun paired(state: String?): Boolean = state == GatewayStatus.PAIRED || state == GatewayStatus.LEGACY_TRIAL

    /**
     * The top bars' signal, or null to hide it: no Gateway paired (or Link is too old to say).
     * Without a fresh sample the bars show empty and dimmed; [stale] dims the last ones.
     */
    fun bars(gateway: GatewayHealth?, stale: Boolean): Bars? {
        if (gateway == null || !paired(gateway.state)) return null
        val radio = gateway.radio ?: return Bars(0, null, noService = false, dim = true)
        val noService = radio.service != GatewayRadio.SERVICE_IN
        return Bars(
            bars = if (noService) 0 else radio.level.coerceIn(0, GatewayRadio.MAX_LEVEL),
            label = if (noService) null else shortName(radio.rat),
            noService = noService,
            dim = stale || !gateway.online,
        )
    }

    /** The label beside the bars: 5G (also on 4G), 4G, 3G, 2G; null for none or unknown. */
    fun shortName(rat: String): String? = when (rat) {
        GatewayRadio.RAT_NR, GatewayRadio.RAT_NR_NSA -> "5G"
        GatewayRadio.RAT_LTE -> "4G"
        GatewayRadio.RAT_UMTS -> "3G"
        GatewayRadio.RAT_GSM -> "2G"
        else -> null
    }

    fun networkName(rat: String): String = when (rat) {
        GatewayRadio.RAT_NR -> "5G"
        GatewayRadio.RAT_NR_NSA -> "5G with 4G"
        GatewayRadio.RAT_LTE -> "4G"
        GatewayRadio.RAT_UMTS -> "3G"
        GatewayRadio.RAT_GSM -> "2G"
        GatewayRadio.RAT_NONE -> "No network"
        else -> "Not known"
    }

    fun strength(level: Int): String = when (level) {
        0 -> "No signal"
        1 -> "Weak signal"
        2 -> "Fair signal"
        3 -> "Good signal"
        else -> "Excellent signal"
    }

    /**
     * Mobile line's headline: “Good signal · 4G”, “No service”, or why it isn't known.
     * Calls and texts go only through the Pixel, so without one paired it is red.
     */
    fun mobile(gateway: GatewayHealth): Row {
        val radio = gateway.radio
        return when {
            !paired(gateway.state) -> Row("Mobile line", "No Gateway paired", Tone.BAD)
            radio == null && !gateway.online -> Row("Mobile line", "Not known while the Pixel is offline", Tone.NONE)
            radio == null -> Row("Mobile line", "Not reported. Update Link Gateway on the Pixel.", Tone.NONE)
            radio.service == GatewayRadio.SERVICE_OUT -> Row("Mobile line", "No service", Tone.BAD)
            radio.service == GatewayRadio.SERVICE_EMERGENCY -> Row("Mobile line", "Emergency calls only", Tone.BAD)
            radio.service == GatewayRadio.SERVICE_OFF -> Row("Mobile line", "Mobile radio off", Tone.BAD)
            radio.service != GatewayRadio.SERVICE_IN -> Row("Mobile line", "Service not known", Tone.WARN)
            else -> Row(
                "Mobile line",
                strength(radio.level) + " · " + networkName(radio.rat) + if (radio.roaming) " · Roaming" else "",
                if (radio.level <= 1 || radio.roaming) Tone.WARN else Tone.GOOD,
            )
        }
    }

    /** The numbers behind the bars: “RSRP −98 dBm · RSRQ −11 dB · SINR 9 dB”, each kept on one line; null when Android gave none. */
    fun details(radio: GatewayRadio?): String? {
        if (radio == null) return null
        val parts = listOfNotNull(
            radio.rsrp?.let { "RSRP\u00a0${signed(it)}\u00a0dBm" },
            radio.rsrq?.let { "RSRQ\u00a0${signed(it)}\u00a0dB" },
            radio.sinr?.let { "SINR\u00a0${signed(it)}\u00a0dB" },
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** A real minus sign. */
    private fun signed(n: Int): String = if (n < 0) "−${-n}" else "$n"

    /**
     * The 24-hour strip: [SLOTS] five-minute slots ending at [serverNow], oldest
     * first. Null where Link has no sample; red for no service, amber for one bar
     * or none, else green.
     */
    fun strip(history: List<GatewayRadioBucket>, serverNow: Instant): List<Tone?> {
        val slots = arrayOfNulls<Tone>(SLOTS)
        val end = serverNow.toEpochMilli() - serverNow.toEpochMilli().mod(BUCKET.toMillis())
        val start = end - (SLOTS - 1) * BUCKET.toMillis()
        for (b in history) {
            val at = parse(b.at)?.toEpochMilli() ?: continue
            val i = ((at - start) / BUCKET.toMillis()).toInt()
            if (at < start || i !in 0 until SLOTS) continue
            slots[i] = when {
                b.noService -> Tone.BAD
                b.low <= 1 -> Tone.WARN
                else -> Tone.GOOD
            }
        }
        return slots.toList()
    }

    /**
     * Under the strip: how much of the last 24 hours had no service. When the
     * history starts later than the strip, it says since when: “In service
     * since 13:07”, “No service for 10 minutes since yesterday 21:40”.
     */
    fun stripSummary(history: List<GatewayRadioBucket>, serverNow: Instant, zone: ZoneId): String {
        if (history.isEmpty()) return "No history yet. Link keeps the last 24 hours."
        val gaps = history.count { it.noService }
        val head = if (gaps == 0) "In service" else "No service for ${gaps * BUCKET.toMinutes()} minutes"
        val end = serverNow.toEpochMilli() - serverNow.toEpochMilli().mod(BUCKET.toMillis())
        val stripStart = end - (SLOTS - 1) * BUCKET.toMillis()
        val first = history.first().at
        val oldest = parse(first)?.toEpochMilli()
        if (oldest == null || oldest <= stripStart) return if (gaps == 0) "$head the whole time" else head
        return "$head since " + GatewayRules.lastSeenClock(first, serverNow, zone)
    }

    /** The Pixel: online or when last seen; red without one paired (calls and texts need it). */
    fun pixel(gateway: GatewayHealth, serverNow: Instant, zone: ZoneId): Row = when {
        !paired(gateway.state) -> Row("Connection", "No Gateway paired", Tone.BAD)
        gateway.online -> Row("Connection", "Online", Tone.GOOD)
        else -> Row("Connection", "Offline · last seen " + GatewayRules.lastSeen(gateway.lastSeenAt, serverNow, zone).replaceFirstChar { it.lowercase() }, Tone.BAD)
    }

    /** Calls or texts through the Pixel. */
    fun route(title: String, state: String): Row = when (state) {
        GatewayStatus.ROUTE_READY -> Row(title, "Ready", Tone.GOOD)
        GatewayStatus.ROUTE_OFF -> Row(title, "Off", Tone.NONE)
        GatewayStatus.ROUTE_NOT_READY -> Row(title, "Not ready", Tone.WARN)
        GatewayStatus.ROUTE_OFFLINE -> Row(title, "Offline", Tone.BAD)
        else -> Row(title, "Unavailable", Tone.NONE)
    }

    fun battery(b: GatewayBattery?): Row {
        if (b == null) return Row("Battery", "Not reported", Tone.NONE)
        val charge = when (b.charge) {
            GatewayBattery.CHARGING -> "Charging"
            GatewayBattery.FULL -> "Full"
            GatewayBattery.PAUSED -> "Plugged in, not charging"
            GatewayBattery.UNPLUGGED -> "On battery"
            else -> null
        }
        val low = b.percent < 20 && b.charge == GatewayBattery.UNPLUGGED
        return Row("Battery", listOfNotNull("${b.percent} %", charge).joinToString(" · "), if (low) Tone.WARN else Tone.GOOD)
    }

    /**
     * The battery's health and care from a Gateway that reports them: “Good · 312 cycles ·
     * Limited to 80%”; null hides the line (an older Gateway). Amber for a battery in bad
     * health or a Pixel that can't limit its charge ([BatteryCareRules.needsLook]).
     */
    fun batteryHealth(b: GatewayBattery?): Row? {
        val text = b?.let(BatteryCareRules::healthLine) ?: return null
        return Row("Battery health", text, if (BatteryCareRules.needsLook(b)) Tone.WARN else Tone.GOOD)
    }

    fun temperature(b: GatewayBattery?): Row {
        if (b == null) return Row("Temperature", "Not reported", Tone.NONE)
        val whole = b.deciC / 10
        val tenth = Math.abs(b.deciC % 10)
        val text = (if (b.deciC < 0 && whole == 0) "−0" else signed(whole)) + ".$tenth °C"
        return Row("Temperature", text, if (b.deciC >= HOT_DECI_C) Tone.WARN else Tone.GOOD)
    }

    /** Above this the Pixel's battery is warm enough to slow it down. */
    const val HOT_DECI_C = 450

    /** Link server: its version and since when it runs. */
    fun upSince(server: ServerHealth, serverNow: Instant, zone: ZoneId): String {
        val at = parse(server.startedAt) ?: return "Not known"
        return GatewayRules.lastSeenClock(server.startedAt, serverNow, zone)?.let { "Since $it" }
            ?: DAY_CLOCK.format(at.atZone(zone))
    }

    fun asterisk(server: ServerHealth): Row =
        if (server.ariConnected) Row("Asterisk", "Connected", Tone.GOOD) else Row("Asterisk", "Not connected", Tone.BAD)

    fun storage(server: ServerHealth): Row =
        if (server.storageWritable) Row("Storage", "Saving works", Tone.GOOD) else Row("Storage", "Can't save", Tone.BAD)

    /** How calls reach Link (only through the Pixel), and whether the Pixel is registered for them. */
    fun line(line: LineHealth): Row {
        val route = if (line.route == LineHealth.ROUTE_GATEWAY) "Through the Pixel" else "Route not known"
        return when (line.registration) {
            LineHealth.REGISTERED -> Row("Calls", "$route · registered", Tone.GOOD)
            LineHealth.UNREGISTERED -> Row("Calls", "$route · not registered", Tone.BAD)
            else -> Row("Calls", "$route · not checked", Tone.NONE)
        }
    }

    fun texts(line: LineHealth): Row = when (line.sms) {
        "ready" -> Row("Texts", "Ready", Tone.GOOD)
        "unavailable" -> Row("Texts", "Not working", Tone.BAD)
        "unsupported" -> Row("Texts", "Not supported", Tone.NONE)
        else -> Row("Texts", "Not set up", Tone.NONE)
    }

    /** The line issues announced to the phones, in the alert's own words. */
    fun issues(line: LineHealth): List<String> = line.issues.map { issue ->
        LineAlerts.text(issue, LineAlerts.DOWN)?.second ?: "Something is wrong with the line."
    }

    fun phone(p: PhoneHealth): Row {
        val name = if (p.thisDevice) "${p.name} (this phone)" else p.name
        val platform = when (p.platform) {
            "android" -> "Android"
            "ios" -> "iPhone"
            else -> p.platform
        }
        val push = if (p.pushReady) "Can ring" else "Can't ring: push not set up"
        return Row(name, listOf(platform, p.appVersion, push).filter { it.isNotBlank() }.joinToString(" · "), if (p.pushReady) Tone.GOOD else Tone.WARN)
    }

    // ---- each section's colour ------------------------------------------------------------------

    fun mobileTone(gateway: GatewayHealth): Tone = mobile(gateway).tone

    /** Without a paired Pixel nothing carries calls or texts: red, as the Mobile line. */
    fun pixelTone(gateway: GatewayHealth): Tone = when {
        !paired(gateway.state) -> Tone.BAD
        !gateway.online -> Tone.BAD
        gateway.calls == GatewayStatus.ROUTE_NOT_READY || gateway.sms == GatewayStatus.ROUTE_NOT_READY -> Tone.WARN
        battery(gateway.battery).tone == Tone.WARN || temperature(gateway.battery).tone == Tone.WARN ||
            batteryHealth(gateway.battery)?.tone == Tone.WARN -> Tone.WARN
        else -> Tone.GOOD
    }

    fun serverTone(server: ServerHealth, line: LineHealth): Tone = when {
        !server.ariConnected || !server.storageWritable || line.registration == LineHealth.UNREGISTERED -> Tone.BAD
        line.issues.isNotEmpty() || line.sms == "unavailable" -> Tone.WARN
        else -> Tone.GOOD
    }

    fun phonesTone(phones: List<PhoneHealth>): Tone = when {
        phones.isEmpty() -> Tone.NONE
        phones.all { it.pushReady } -> Tone.GOOD
        else -> Tone.WARN
    }

    private val DAY_CLOCK = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH)

    private fun parse(s: String?): Instant? = s?.let { runCatching { Instant.parse(it) }.getOrNull() }
}
