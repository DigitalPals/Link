package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/*
 * GET /v1/status (contract 4.11): Link's health for the Status screen, and the
 * Pixel's mobile reception ([GatewayRadio], also in GET /v1/gateway). Fixed
 * states and numbers only: never a number, token, SIM or cell. Enum-like
 * values stay strings, so a newer server's value never breaks decoding.
 */

/**
 * The Pixel's mobile reception while its report is fresh. [level] is Android's
 * 0-4 bars; [rsrp], [rsrq] and [sinr] (dBm, dB, dB) only on 4G and 5G, when
 * Android gives them. [ageS] is 0-29.
 */
@Serializable
data class GatewayRadio(
    val service: String,
    val level: Int,
    val rat: String,
    val rsrp: Int? = null,
    val rsrq: Int? = null,
    val sinr: Int? = null,
    val roaming: Boolean,
    val ageS: Int,
) {
    companion object {
        /** [service]. */
        const val SERVICE_IN = "in"
        const val SERVICE_OUT = "out"
        const val SERVICE_EMERGENCY = "emergency"
        const val SERVICE_OFF = "off"
        const val SERVICE_UNKNOWN = "unknown"

        /** [rat]: 5G standalone, 5G on 4G, 4G, 3G, 2G, none, unknown. */
        const val RAT_NR = "nr"
        const val RAT_NR_NSA = "nr_nsa"
        const val RAT_LTE = "lte"
        const val RAT_UMTS = "umts"
        const val RAT_GSM = "gsm"
        const val RAT_NONE = "none"
        const val RAT_UNKNOWN = "unknown"

        const val MAX_LEVEL = 4
    }
}

/** Five minutes of the Pixel's reception: the fewest and most bars, the usual network, any time without service. */
@Serializable
data class GatewayRadioBucket(
    /** When it begins, on a 5-minute boundary (RFC 3339, UTC). */
    val at: String,
    val low: Int,
    val high: Int,
    val rat: String,
    val noService: Boolean,
)

/**
 * The Pixel's battery: [deciC] is tenths of a degree Celsius. [health], [cycles], [care] and
 * [careLimitPercent] come from a Gateway that reports its battery (absent from an older one):
 * [health] and [care] always together, [cycles] when Android gives a count, and
 * [careLimitPercent] only while [care] is on.
 */
@Serializable
data class GatewayBattery(
    val percent: Int,
    val charge: String,
    val deciC: Int,
    val health: String? = null,
    val cycles: Int? = null,
    val care: String? = null,
    val careLimitPercent: Int? = null,
) {
    companion object {
        const val CHARGING = "charging"
        const val FULL = "full"
        const val PAUSED = "paused"
        const val UNPLUGGED = "unplugged"

        /** [health]: Android's EXTRA_HEALTH. */
        const val HEALTH_GOOD = "good"
        const val HEALTH_OVERHEAT = "overheat"
        const val HEALTH_DEAD = "dead"
        const val HEALTH_OVER_VOLTAGE = "over_voltage"
        const val HEALTH_COLD = "cold"
        const val HEALTH_FAILURE = "failure"
        const val HEALTH_UNKNOWN = "unknown"
        val HEALTHS = listOf(HEALTH_GOOD, HEALTH_OVERHEAT, HEALTH_DEAD, HEALTH_OVER_VOLTAGE, HEALTH_COLD, HEALTH_FAILURE, HEALTH_UNKNOWN)

        /** [care]: the Pixel limits its charge, charges to 100%, or can't limit it. */
        const val CARE_ON = "on"
        const val CARE_OFF = "off"
        const val CARE_UNAVAILABLE = "unavailable"
        val CARES = listOf(CARE_ON, CARE_OFF, CARE_UNAVAILABLE)
    }
}

/** link-callsvc itself. */
@Serializable
data class ServerHealth(
    val version: String,
    val startedAt: String,
    val ariConnected: Boolean,
    val storageWritable: Boolean,
    val activeCalls: Int,
)

/** The phone line: how calls reach Link (always the Pixel), its registration, texts, and the issues announced to the phones. */
@Serializable
data class LineHealth(
    /** Always [ROUTE_GATEWAY], also while no Gateway is paired or Link has none. */
    val route: String,
    val registration: String,
    /** HealthResponse's `sms`: ready, unavailable, unconfigured. */
    val sms: String,
    /** The `line.status` issues down now (LineAlerts.ISSUES). */
    val issues: List<String>,
) {
    companion object {
        const val ROUTE_GATEWAY = "gateway"
        const val REGISTERED = "registered"
        const val UNREGISTERED = "unregistered"
        const val UNKNOWN = "unknown"
    }
}

/** The Gateway's part: GET /v1/gateway's states, its reception, 24 hours of history and battery. */
@Serializable
data class GatewayHealth(
    /** GatewayStatus.state. */
    val state: String,
    /** A report under 30 seconds old. */
    val online: Boolean,
    val calls: String,
    val sms: String,
    val lastSeenAt: String? = null,
    val appVersion: String? = null,
    val radio: GatewayRadio? = null,
    /** Oldest first; only buckets with a sample. Memory only on Link: empty after a restart. */
    val radioHistory: List<GatewayRadioBucket> = emptyList(),
    val battery: GatewayBattery? = null,
)

/** One enabled phone: no ID or token. */
@Serializable
data class PhoneHealth(
    val name: String,
    /** android or ios. */
    val platform: String,
    val appVersion: String,
    /** Link can ring it. */
    val pushReady: Boolean,
    /** The phone asking. */
    val thisDevice: Boolean,
    val lastSeenAt: String? = null,
)

/** GET /v1/status: polled every 5 s while the Status screen shows; an older server answers 404. */
@Serializable
data class StatusResponse(
    val server: ServerHealth,
    val line: LineHealth,
    val gateway: GatewayHealth,
    val phones: List<PhoneHealth>,
)
