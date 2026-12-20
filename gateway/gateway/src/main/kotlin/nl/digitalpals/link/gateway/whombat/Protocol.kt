package nl.digitalpals.link.gateway.whombat

/*
 * Whombat over USB, version 1: the Whombat box this Pixel is plugged into reads its health and asks
 * it for a few fixed things over the USB network the Pixel shares. Whombat's
 * docs/link-gateway-protocol.md (sections 1 and 2) is the contract; its
 * appliance/network/linkgateway/peer/testdata/ holds the shared vectors, copied into this module's
 * test resources. It is independent of Link: no Link pairing, token or command takes part.
 */

/** The fixed numbers of the protocol. A change to any of them is a new version. */
object WhombatUsb {
    /** Where this Pixel listens, on its USB tethering address only. */
    const val PORT = 48620
    /** `v` in every envelope and the report's `protocol`. */
    const val VERSION = 1
    const val PATH_PAIR = "/whombat/v1/pair"
    const val MAX_PAIR_REQUEST = 1024
    const val PATH_CHALLENGE = "/whombat/v1/challenge"
    const val PATH_EXCHANGE = "/whombat/v1/exchange"

    // Sizes in bytes.
    const val MAX_CHALLENGE_REQUEST = 256
    const val MAX_CHALLENGE_REPLY = 256
    const val MAX_EXCHANGE_REQUEST = 4096
    const val MAX_EXCHANGE_REPLY = 12288
    const val MAX_ERROR_REPLY = 256
    const val MAX_REQUEST_PLAIN = 2048
    const val MAX_REPLY_PLAIN = 8192
    /** A request's line and headers together. */
    const val MAX_HEADER_BYTES = 4096

    /** The longest the failover guard is held in one go. */
    const val MAX_GUARD_S = 900
    /** Open challenges this Pixel keeps; the oldest goes first. */
    const val MAX_CHALLENGES = 8
    /** How long a challenge works, by this Pixel's monotonic clock. */
    const val CHALLENGE_LIFE_MS = 30_000L
    /** More challenges than this in [CHALLENGE_WINDOW_MS] get `slow_down`. */
    const val CHALLENGE_BURST = 20
    const val CHALLENGE_WINDOW_MS = 10_000L
    /** This many `bad_box` in a row pause every request for [PAUSE_MS]; a box that opens resets the count. */
    const val BAD_BOXES_TO_PAUSE = 5
    const val PAUSE_MS = 60_000L
    /** Connections served at once; one more is closed at once. */
    const val MAX_CONNECTIONS = 4
    /** A connection without a request this long is closed. */
    const val IDLE_MS = 10_000L
    /** Each request is read whole within this, from its first byte. */
    const val READ_REQUEST_MS = 5_000L
    /** The `retry_after_s` range of `slow_down`. */
    const val MAX_RETRY_AFTER_S = 3600
}

/** A fixed word on the wire: the lower-case form of the constant's name. */
interface WireValue {
    val name: String
    val wire: String get() = name.lowercase()
}

internal inline fun <reified E> wireOf(value: String): E? where E : Enum<E>, E : WireValue =
    enumValues<E>().firstOrNull { it.wire == value }
