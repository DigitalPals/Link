package nl.digitalpals.link.gateway.whombat

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/*
 * The report: this Pixel's health in fixed values only. Never a phone number, a text, a call or
 * contact, the IMEI, IMSI, ICCID, serial number, cell or location, an IP or MAC address, a Wi-Fi
 * name, a Link token, the pairing secret, or free text from Android. Each model checks its range
 * when it is made; [Clamp] turns Android's raw readings into values that pass.
 */

enum class SystemUpdate : WireValue { UP_TO_DATE, AVAILABLE, DOWNLOADING, READY_TO_INSTALL, UNKNOWN }
enum class GatewayUpdate : WireValue { UP_TO_DATE, UPDATE_WAITING, UPDATE_INSTALLING, UNKNOWN }
enum class Charge : WireValue { CHARGING, FULL, PAUSED, UNPLUGGED, UNKNOWN }
enum class Plugged : WireValue { USB, AC, WIRELESS, DOCK, NONE, UNKNOWN }
enum class BatteryHealth : WireValue { GOOD, OVERHEAT, DEAD, OVER_VOLTAGE, COLD, FAILURE, UNKNOWN }
enum class Care : WireValue { ON, OFF, UNAVAILABLE }
enum class RadioService : WireValue { IN, OUT, EMERGENCY, OFF, UNKNOWN }
enum class Rat : WireValue { NR, NR_NSA, LTE, UMTS, GSM, NONE, UNKNOWN }
enum class TetherState : WireValue { ON, OFF, FAILED, UNKNOWN }
enum class Upstream : WireValue { CELLULAR, WIFI, NONE, UNKNOWN }
enum class ServerState : WireValue { CONNECTED, OFFLINE, UNPAIRED, UNKNOWN }
enum class RouteState : WireValue { READY, NOT_READY, OFF, UNKNOWN }
enum class AudioState : WireValue { READY, NEEDS_PERMISSION, UNKNOWN }
enum class LineState : WireValue { IDLE, RINGING, CALL, TEXTING, UNKNOWN }
enum class SwitchState : WireValue { OFF, APPLIED, PENDING, CHANGED, UNAVAILABLE }
enum class ActionState : WireValue { RUNNING, DONE, FAILED }

/** How an action ended. The update ends are for [ActionKind.UPDATE_CHECK] only. */
enum class ActionEnd(val state: ActionState, val updateOnly: Boolean = false) : WireValue {
    DONE(ActionState.DONE),
    FAILED(ActionState.FAILED),
    NO_ROOT(ActionState.FAILED),
    UNSUPPORTED(ActionState.FAILED),
    UP_TO_DATE(ActionState.DONE, true),
    UPDATE_WAITING(ActionState.DONE, true),
    UPDATE_INSTALLING(ActionState.DONE, true),
}

private const val MAX_COUNT = 2_147_483_647L
private val MODEL = Regex("[A-Za-z0-9 ._()+-]{1,40}")
private val ANDROID = Regex("[0-9]{1,2}(\\.[0-9]{1,2}){0,2}")
private val PATCH = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val VERSION = Regex("[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}(-[a-z0-9]{1,8})?")
private val DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)

/** The model and Android. [patch] is the security patch level, a real `YYYY-MM-DD` date. */
data class Device(val model: String, val android: String, val patch: String, val systemUpdate: SystemUpdate) {
    init {
        require(MODEL.matches(model) && ANDROID.matches(android) && validPatch(patch))
    }

    internal fun writer(): JsonWriter.() -> Unit = {
        field("model", model)
        field("android", android)
        field("patch", patch)
        field("system_update", systemUpdate)
    }

    internal companion object {
        fun read(f: Fields) = f.read { Device(string("model"), string("android"), string("patch"), wire("system_update")) }
    }
}

private fun validPatch(patch: String): Boolean {
    if (!PATCH.matches(patch)) return false
    return try {
        LocalDate.parse(patch, DATE)
        true
    } catch (_: DateTimeParseException) {
        false
    }
}

/** Link Gateway itself: its version (`0.19.0`, optionally `-suffix`), its update and whether its root helper runs. */
data class GatewayInfo(val version: String, val update: GatewayUpdate, val root: Boolean) {
    init { require(VERSION.matches(version)) }

    internal fun writer(): JsonWriter.() -> Unit = {
        field("version", version)
        field("update", update)
        field("root", root)
    }

    internal companion object {
        fun read(f: Fields) = f.read { GatewayInfo(string("version"), wire("update"), bool("root")) }
    }
}

/** The battery. [careLimitPercent] (60–95, steps of 5) while [care] is on, and only then. */
data class Battery(
    val percent: Int,
    val charge: Charge,
    val plugged: Plugged,
    val tempDeciC: Int,
    val health: BatteryHealth,
    val cycles: Int?,
    val care: Care,
    val careLimitPercent: Int?,
) {
    init {
        require(percent in 0..100 && tempDeciC in -500..1000 && (cycles == null || cycles in 0..100_000))
        require((care == Care.ON) == (careLimitPercent != null))
        if (careLimitPercent != null) require(validChargeLimit(careLimitPercent))
    }

    internal fun writer(): JsonWriter.() -> Unit = {
        field("percent", percent)
        field("charge", charge)
        field("plugged", plugged)
        field("temp_deci_c", tempDeciC)
        field("health", health)
        field("cycles", cycles)
        field("care", care)
        field("care_limit_percent", careLimitPercent)
    }

    internal companion object {
        fun read(f: Fields) = f.read {
            Battery(
                int("percent", 0..100), wire("charge"), wire("plugged"), int("temp_deci_c", -500..1000), wire("health"),
                intOrNull("cycles", 0..100_000), wire("care"), intOrNull("care_limit_percent", 0..100),
            )
        }
    }
}

/** RAM in MiB: total up to 1048576, available no more than total. */
data class Memory(val totalMb: Long, val availableMb: Long) {
    init { require(totalMb in 0..1_048_576L && availableMb in 0..totalMb) }

    internal fun writer(): JsonWriter.() -> Unit = {
        field("total_mb", totalMb)
        field("available_mb", availableMb)
    }

    internal companion object {
        fun read(f: Fields) = f.read { Memory(long("total_mb", 0..1_048_576L), long("available_mb", 0..1_048_576L)) }
    }
}

/** Internal storage in MiB: total up to 16777216, free no more than total. */
data class Storage(val totalMb: Long, val freeMb: Long) {
    init { require(totalMb in 0..16_777_216L && freeMb in 0..totalMb) }

    internal fun writer(): JsonWriter.() -> Unit = {
        field("total_mb", totalMb)
        field("free_mb", freeMb)
    }

    internal companion object {
        fun read(f: Fields) = f.read { Storage(long("total_mb", 0..16_777_216L), long("free_mb", 0..16_777_216L)) }
    }
}

/** The mobile network: never a cell, a band or a location. [operator] is the network's display name only. */
data class Radio(
    val service: RadioService,
    val operator: String?,
    val rat: Rat,
    val level: Int,
    val rsrp: Int?,
    val rsrq: Int?,
    val sinr: Int?,
    val roaming: Boolean,
    val mobileData: Boolean,
) {
    init {
        require(operator == null || operatorName(operator))
        require(level in 0..4)
        require((rsrp == null || rsrp in RSRP) && (rsrq == null || rsrq in RSRQ) && (sinr == null || sinr in SINR))
    }

    internal fun writer(): JsonWriter.() -> Unit = {
        field("service", service)
        field("operator", operator)
        field("rat", rat)
        field("level", level)
        field("rsrp", rsrp)
        field("rsrq", rsrq)
        field("sinr", sinr)
        field("roaming", roaming)
        field("mobile_data", mobileData)
    }

    companion object {
        val RSRP = -156..-31
        val RSRQ = -43..20
        val SINR = -23..40

        internal fun read(f: Fields) = f.read {
            Radio(
                wire("service"), stringOrNull("operator"), wire("rat"), int("level", 0..4),
                intOrNull("rsrp", RSRP), intOrNull("rsrq", RSRQ), intOrNull("sinr", SINR), bool("roaming"), bool("mobile_data"),
            )
        }
    }
}

/** 1–32 characters (code points), none of them a control character, `<`, `>` or `&`, and no broken pair. */
internal fun operatorName(name: String): Boolean {
    var count = 0
    var i = 0
    while (i < name.length) {
        val c = name.codePointAt(i)
        if (c in 0xd800..0xdfff || c <= 0x1f || c == 0x7f || c == '<'.code || c == '>'.code || c == '&'.code) return false
        count++
        i += Character.charCount(c)
    }
    return count in 1..32
}

/** USB tethering, and what it really goes out through now. */
data class Tether(val usb: TetherState, val upstream: Upstream) {
    internal fun writer(): JsonWriter.() -> Unit = {
        field("usb", usb)
        field("upstream", upstream)
    }

    internal companion object {
        fun read(f: Fields) = f.read { Tether(wire("usb"), wire("upstream")) }
    }
}

/** Link Gateway's own side: its pairing with Link, its routes and the line. */
data class LinkState(
    val server: ServerState,
    val calls: RouteState,
    val sms: RouteState,
    val audio: AudioState,
    val line: LineState,
) {
    internal fun writer(): JsonWriter.() -> Unit = {
        field("server", server)
        field("calls", calls)
        field("sms", sms)
        field("audio", audio)
        field("line", line)
    }

    internal companion object {
        fun read(f: Fields) = f.read { LinkState(wire("server"), wire("calls"), wire("sms"), wire("audio"), wire("line")) }
    }
}

/** Link's three device switches. */
data class DeviceSwitches(val silent: SwitchState, val reduceWakes: SwitchState, val muteMedia: SwitchState) {
    internal fun writer(): JsonWriter.() -> Unit = {
        field("silent", silent)
        field("reduce_wakes", reduceWakes)
        field("mute_media", muteMedia)
    }

    internal companion object {
        fun read(f: Fields) = f.read { DeviceSwitches(wire("silent"), wire("reduce_wakes"), wire("mute_media")) }
    }
}

/** The running or last action: [outcome] once it ended, [ageS] since it started. */
data class LastAction(val id: String, val action: ActionKind, val state: ActionState, val outcome: ActionEnd?, val ageS: Long) {
    init {
        require(isHex(id, 8) && ageS in 0..MAX_COUNT)
        require(outcome == null || state != ActionState.RUNNING)
        require(outcome == null || !outcome.updateOnly || action == ActionKind.UPDATE_CHECK)
    }

    internal fun writer(): JsonWriter.() -> Unit = {
        field("id", id)
        field("action", action)
        field("state", state)
        field("outcome", outcome)
        field("age_s", ageS)
    }

    internal companion object {
        fun read(f: Fields) = f.read {
            val id = string("id")
            if (!isHex(id, 8)) throw Invalid("${at("id")} isn't 16 lower-case hex")
            LastAction(id, wire("action"), wire("state"), wireOrNull("outcome"), long("age_s", 0..MAX_COUNT))
        }
    }
}

/**
 * What this Pixel reads of itself for a report: everything but the guard and the last action, which
 * the endpoint keeps. [uptimeS] is seconds since the Pixel started (`elapsedRealtime`).
 */
data class Readings(
    val uptimeS: Long,
    val device: Device,
    val gateway: GatewayInfo,
    val battery: Battery,
    val memory: Memory,
    val storage: Storage,
    val radio: Radio,
    val tether: Tether,
    val link: LinkState,
    val switches: DeviceSwitches,
) {
    init { require(uptimeS in 0..MAX_COUNT) }
}

/** The report a status answers. */
data class Report(val readings: Readings, val guard: GuardState, val lastAction: LastAction?) {
    internal fun writer(): JsonWriter.() -> Unit = {
        field("protocol", WhombatUsb.VERSION)
        field("uptime_s", readings.uptimeS)
        field("device", readings.device.writer())
        field("gateway", readings.gateway.writer())
        field("battery", readings.battery.writer())
        field("memory", readings.memory.writer())
        field("storage", readings.storage.writer())
        field("radio", readings.radio.writer())
        field("tether", readings.tether.writer())
        field("link", readings.link.writer())
        field("switches", readings.switches.writer())
        field("guard", guard.writer())
        field("last_action", lastAction?.writer())
    }

    internal fun encode(): ByteArray = JsonWriter().obj(writer()).bytes()

    internal companion object {
        fun read(f: Fields): Report = f.read {
            int("protocol", WhombatUsb.VERSION..WhombatUsb.VERSION)
            val readings = Readings(
                long("uptime_s", 0..MAX_COUNT),
                Device.read(obj("device")),
                GatewayInfo.read(obj("gateway")),
                Battery.read(obj("battery")),
                Memory.read(obj("memory")),
                Storage.read(obj("storage")),
                Radio.read(obj("radio")),
                Tether.read(obj("tether")),
                LinkState.read(obj("link")),
                DeviceSwitches.read(obj("switches")),
            )
            Report(readings, GuardState.read(obj("guard")), objOrNull("last_action")?.let(LastAction::read))
        }

        fun decode(bytes: ByteArray) = read(Fields(StrictJson.parse(bytes)))
    }
}

/**
 * Android's raw readings made into values a report takes: numbers clamped to their range, text
 * kept only as far as it fits its pattern. Null where a reading can't be used; for a required
 * field, report `unknown` (or leave the reading out where it is optional).
 */
object Clamp {
    /** Android's CellSignalStrength.UNAVAILABLE. */
    const val UNAVAILABLE = Int.MAX_VALUE

    fun percent(raw: Int) = raw.coerceIn(0, 100)
    fun tempDeciC(raw: Int) = raw.coerceIn(-500, 1000)
    fun cycles(raw: Int) = if (raw < 0) null else raw.coerceAtMost(100_000)
    fun level(raw: Int) = raw.coerceIn(0, 4)
    fun uptimeS(elapsedMs: Long) = (elapsedMs / 1000).coerceIn(0, MAX_COUNT)
    fun rsrp(raw: Int) = signal(raw, Radio.RSRP)
    fun rsrq(raw: Int) = signal(raw, Radio.RSRQ)
    fun sinr(raw: Int) = signal(raw, Radio.SINR)

    private fun signal(raw: Int, range: IntRange) = if (raw == UNAVAILABLE) null else raw.coerceIn(range)

    /** A care limit made valid: 60–95, rounded down to a step of 5. */
    fun careLimit(raw: Int) = (raw.coerceIn(60, 95) / 5) * 5

    /** Memory as [Memory] takes it, from bytes. */
    fun memory(totalBytes: Long, availableBytes: Long): Memory {
        val total = (totalBytes / MIB).coerceIn(0, 1_048_576L)
        return Memory(total, (availableBytes / MIB).coerceIn(0, total))
    }

    /** Storage as [Storage] takes it, from bytes. */
    fun storage(totalBytes: Long, freeBytes: Long): Storage {
        val total = (totalBytes / MIB).coerceIn(0, 16_777_216L)
        return Storage(total, (freeBytes / MIB).coerceIn(0, total))
    }

    /** The model's name with only the characters a report takes, at most 40; null when none are left. */
    fun model(raw: String?): String? {
        val kept = raw.orEmpty().filter { MODEL.matches(it.toString()) }.trim().replace(Regex(" +"), " ").take(40).trim()
        return kept.ifEmpty { null }
    }

    /** Android's release as `17`, `17.1` or `17.1.2`: the longest such start of [raw], or null. */
    fun android(raw: String?): String? = raw?.let { Regex("^[0-9]{1,2}(\\.[0-9]{1,2}){0,2}").find(it)?.value }
        ?.takeIf { ANDROID.matches(it) && (it.length == raw.length || !raw[it.length].isDigit()) }

    /** The security patch level when it is a real date, else null. */
    fun patch(raw: String?): String? = raw?.takeIf(::validPatch)

    /** Link Gateway's version when it fits, else null. */
    fun version(raw: String?): String? = raw?.takeIf { VERSION.matches(it) }

    /** The network's display name without control characters, `<`, `>` or `&`, at most 32 characters; null when none are left. */
    fun operator(raw: String?): String? {
        if (raw == null) return null
        val out = StringBuilder()
        var count = 0
        var i = 0
        while (i < raw.length && count < 32) {
            val c = raw.codePointAt(i)
            i += Character.charCount(c)
            if (c in 0xd800..0xdfff || c <= 0x1f || c == 0x7f || c == '<'.code || c == '>'.code || c == '&'.code) continue
            out.appendCodePoint(c)
            count++
        }
        return out.toString().trim().takeIf { it.isNotEmpty() && operatorName(it) }
    }

    private const val MIB = 1024L * 1024L
}
