package nl.digitalpals.link.domain

import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Pins

/**
 * Joining Link on the home Wi-Fi with a six-digit PIN (docs/android-app.md, section 6, “Connect at
 * home”): which addresses a fresh phone may try, how to compare each key, the
 * PIN's rule, and every word of the flow and of Settings › Manage phones › PIN. Pure: the screens and the
 * controllers only lay these out.
 */
object LanPairing {
    /** The DNS-SD type the call service announces on the home LAN (`_link-phone._tcp.local.`). */
    const val SERVICE_TYPE = "_link-phone._tcp"

    /** The only port Link answers on; an announcement naming another one is ignored. */
    const val PORT = EnrollLink.DEFAULT_PORT

    const val PIN_LENGTH = 6

    /** How long the search waits for an answer before it says what it found. */
    const val SEARCH_MS = 6_000L

    /** A discovery hint or typed IP, never a trust decision. */
    fun candidate(host: String?, port: Int): String? {
        if (host == null || port != PORT || EnrollLink.lanIPv4(host) == null) return null
        return "https://$host:$PORT/"
    }

    /** Exactly six ASCII digits. */
    fun validPin(pin: CharSequence): Boolean = pin.length == PIN_LENGTH && pin.all { it in '0'..'9' }

    /** What GET /v1/pairing said. */
    enum class Mode(val wire: String) {
        /** No PIN yet and no phone: this phone creates the PIN. */
        SETUP("setup"),

        /** A PIN is set: this phone enters it. */
        JOIN("join"),

        /** No PIN, and phones exist: a phone that uses Link must set one first. */
        LOCKED("locked"),
        ;

        companion object {
            fun of(wire: String?): Mode? = entries.firstOrNull { it.wire == wire }
        }
    }

    // ---- the flow's words ---------------------------------------------------------------------------

    const val CONNECT_AT_HOME = "Connect at home"
    const val WELCOME_HOME_TITLE = "On your home Wi-Fi"
    const val WELCOME_HOME_BODY = "Already have a PIN? Find Link and compare its key before entering the six digits."
    const val WELCOME_CODE_INTRO = "For the first phone, run on the server"

    const val SEARCHING = "Looking for Link on this Wi-Fi…"
    const val SEARCHING_HINT = "Be on the home Wi-Fi with Tailscale off."
    const val NOT_FOUND = "No Link server found"
    const val NOT_FOUND_BODY = "Join your home Wi-Fi and turn Tailscale off. Search again or enter the server’s private IPv4 address."
    const val ADDRESS = "Server IP address"
    const val LOOK_UP = "Check address"
    const val INVALID_ADDRESS = "Enter a private IPv4 address, such as 192.168.1.20."
    const val SEARCH_AGAIN = "Search again"
    const val USE_CODE = "Use an enrollment code"

    const val FOUND_UNKNOWN = "Compare this key first"
    const val FOUND_UNKNOWN_BODY =
        "Compare all 12 characters with the server console or Settings › Manage phones on a paired phone."
    const val KEY_LABEL = "Server key"
    const val KEY_MATCHES = "Key matches, connect"
    const val KEY_DIFFERENT = "Key is different"
    const val NOT_YOURS = "That wasn't your Link server. No PIN was sent."

    const val CREATE_TITLE = "Create a PIN"
    const val CREATE_BODY = "Six digits. Other phones enter it to join Link at home."
    const val CONFIRM_TITLE = "Enter it again"
    const val CONFIRM_BODY = "The same six digits, to be sure."
    const val ENTER_TITLE = "Enter the PIN"
    const val ENTER_BODY = "The six-digit PIN of your Link. A phone that uses Link can change it in Settings › Manage phones."
    const val NO_MATCH = "The PINs didn't match. Create it again."

    const val LOCKED_TITLE = "Link needs a PIN first"
    const val LOCKED_BODY =
        "First phone? Use the enrollment code from the server console. Otherwise, set a PIN in Settings › Manage phones on a paired phone."
    const val CHECK_AGAIN = "Check again"
    const val OLD_SERVER_TITLE = "This Link server is older"
    const val OLD_SERVER_BODY = "It can't add phones with a PIN yet. Add this phone with an enrollment code instead."

    const val UNREACHABLE = "Can't reach the Link server. At home on Wi-Fi, with Tailscale off?"
    const val PIN_MISMATCH = "This isn't your Link server."
    const val HOME_ONLY = "Only on home Wi-Fi. Turn Tailscale off, then try again."
    const val WRONG_PIN = "That PIN isn't right. Try again."
    const val SET_UP_MEANWHILE = "Link is already set up. Enter the PIN chosen during setup."
    const val NO_PIN_NOW = "Link has no PIN any more. Create one."
    const val DEVICE_LIMIT = "Link already has 8 phones. Remove one on another phone first."
    const val BAD_PIN = "Use six digits."
    const val INCOMPLETE = "The server's answer was incomplete. Try again."

    fun refused(code: String) = "The Link server refused this phone ($code)."

    /** `429`: “Too many tries. Try again in 2 minutes.” */
    fun tooMany(retryAfterS: Int?): String {
        val s = retryAfterS ?: 60
        if (s == 1) return "Link is busy. Try again in a second."
        val wait = if (s < 90) "$s seconds" else "${(s + 59) / 60} minutes"
        return "Too many tries. Try again in $wait."
    }

    /** For TalkBack: “3 of 6 digits entered”. */
    fun spokenCount(entered: Int) = "$entered of $PIN_LENGTH digits entered"

    /** The key as people compare it: its first 12 characters in groups of four, as everywhere in Link. */
    fun fingerprint(pin: String): String = Pins.displayPrefix(pin)

    /** The key for TalkBack, one character at a time (“a d 9 u, w J z x, …”). */
    fun spokenFingerprint(pin: String): String =
        "Server key " + fingerprint(pin).split(' ').joinToString(", ") { g -> g.toList().joinToString(" ") }

    // ---- Settings › Manage phones › PIN ------------------------------------------------------------------------

    /** Whether new phones can join with a PIN, as far as this phone can tell. */
    enum class PinStatus { SET, NOT_SET, AWAY, UNKNOWN }

    fun status(mode: Mode?): PinStatus = when (mode) {
        Mode.JOIN -> PinStatus.SET
        Mode.SETUP, Mode.LOCKED -> PinStatus.NOT_SET
        null -> PinStatus.UNKNOWN
    }

    const val PHONES_GROUP = "Joining at home"
    const val PIN_ROW = "PIN for new phones"

    fun pinSubtitle(s: PinStatus): String = when (s) {
        PinStatus.SET -> "Set · new phones enter it on home Wi-Fi"
        PinStatus.NOT_SET -> "Not set · new phones need a code"
        PinStatus.AWAY -> "Shows on home Wi-Fi"
        PinStatus.UNKNOWN -> "Can't check now"
    }

    const val SET_PIN = "Set"
    const val CHANGE_PIN = "Change"
    const val KEY_FOOTER = "A new phone shows this key when it finds Link at home. Compare them before you enter the PIN there."
    const val ADD_WITH_PIN =
        "Open Link on the new phone on home Wi-Fi. Compare the server key, then enter your PIN."

    const val SET_TITLE = "Set a PIN"
    const val CHANGE_TITLE = "Change PIN"
    const val CURRENT_TITLE = "Current PIN"
    const val CURRENT_BODY = "Enter the PIN new phones use now."
    const val NEW_TITLE = "New PIN"
    const val NEW_BODY = "Six digits. New phones enter it on the home Wi-Fi to join Link."
    const val AGAIN_TITLE = "Enter it again"
    const val AGAIN_BODY = "The same six digits, to be sure."
    const val WRONG_CURRENT = "That's not the current PIN. Try again."
    const val NO_MATCH_NEW = "The PINs didn't match. Enter the new PIN again."
    const val SET_MEANWHILE = "A PIN is already set. Enter it to change it."
    const val PIN_SAVED = "PIN saved. New phones enter it at home."

    /**
     * Why POST or PUT /v1/pairing didn't work ([e] null: no answer). `403 forbidden` is the
     * caller's to tell apart (a wrong PIN, or the mode changed meanwhile).
     */
    fun problem(e: ApiException?): String = when {
        e == null -> UNREACHABLE
        e.code == "home_lan_only" -> HOME_ONLY
        e.httpStatus == 429 || e.code == "rate_limited" -> tooMany(e.retryAfterS)
        e.code == "device_limit_reached" -> DEVICE_LIMIT
        e.httpStatus == 422 || e.code == "invalid_field" -> BAD_PIN
        e.httpStatus == 403 -> WRONG_PIN
        else -> refused(e.code)
    }
}
