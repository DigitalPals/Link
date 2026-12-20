package nl.digitalpals.link.domain

import java.net.URI

/**
 * Another address of the server this phone is enrolled with: its home network
 * address or its Tailscale address (docs/android-app.md, "Server address"). The
 * phone switches between them without enrolling again; the server's key (the
 * enrolled pin) must be the same at the new address. Shared with the iPhone
 * (LinkKit `ServerAddress`).
 */
object ServerAddress {
    enum class Kind(val label: String) {
        HOME("Home network"),
        TAILSCALE("Tailscale"),
    }

    /** Tailscale for a `*.ts.net` name or an address in 100.64.0.0/10; anything else is the home network. */
    fun kind(host: String): Kind {
        val h = host.lowercase()
        if (h.endsWith(".ts.net")) return Kind.TAILSCALE
        val o = h.split('.').map { it.toIntOrNull() ?: return Kind.HOME }
        return if (o.size == 4 && o[0] == 100 && o[1] in 64..127) Kind.TAILSCALE else Kind.HOME
    }

    fun kindOf(apiBase: String): Kind = kind(host(apiBase))

    fun host(apiBase: String): String = runCatching { URI(apiBase).host }.getOrNull() ?: apiBase

    /**
     * What the person typed as `https://host:port/` (as [EnrollLink.normalizeApi]),
     * keeping [current]'s port when they named none; null unless it is a home
     * network or Tailscale address.
     */
    fun normalize(input: String, current: String): String? {
        val port = runCatching { URI(current).port }.getOrNull()?.takeIf { it > 0 } ?: EnrollLink.DEFAULT_PORT
        return EnrollLink.normalizeApi(input, defaultPort = port)
    }

    /**
     * The text [normalize] turns back into [apiBase] from [current]: its [display], with
     * the port written out when the two addresses' ports differ (“Use … again”).
     */
    fun input(apiBase: String, current: String): String {
        val shown = display(apiBase)
        if (normalize(shown, current) == apiBase) return shown
        val uri = runCatching { URI(apiBase) }.getOrNull() ?: return shown
        return "${uri.host}:${if (uri.port > 0) uri.port else EnrollLink.DEFAULT_PORT}"
    }

    /** At most this many addresses from the server, and this many chosen by hand (contract 3.1). */
    const val MAX_KNOWN = 8

    /**
     * The server's list ([DeviceView.serverAddresses]) as the phone keeps it, `https://host:port/`:
     * the whole list replaces [kept]; entries that aren't home network or Tailscale addresses are
     * ignored, each counts once, at most [MAX_KNOWN]. A list with nothing usable (empty, or from an
     * older server without one) keeps [kept].
     */
    fun learn(kept: List<String>, fromServer: List<String>): List<String> {
        val list = fromServer.mapNotNull { EnrollLink.normalizeApi(it) }.distinct().take(MAX_KNOWN)
        return list.ifEmpty { kept }
    }

    /** [chosen] with [address] (enrolled with, or chosen in Settings › Server address) first, at most [MAX_KNOWN]. */
    fun remember(chosen: List<String>, address: String): List<String> =
        (listOf(address) + chosen).distinct().take(MAX_KNOWN)

    /**
     * The order in which the phone tries the addresses it knows (contract 3.1, “Order”): the one
     * [inUse], then the [server]'s list, then the [previous] one and those [chosen] by hand, each
     * once; on the home network home addresses first, then Tailscale ones, else Tailscale ones
     * first. Within a kind that order stays: the one in use, the server's order, the rest.
     */
    fun order(inUse: String, server: List<String>, previous: String?, chosen: List<String>, onHomeNetwork: Boolean): List<String> {
        val known = (listOf(inUse) + server + listOfNotNull(previous) + chosen).distinct()
        val first = if (onHomeNetwork) Kind.HOME else Kind.TAILSCALE
        val (lead, rest) = known.partition { kindOf(it) == first }
        return lead + rest
    }

    /** An IPv4 address and its actual Wi-Fi or Ethernet prefix length. */
    data class LocalAddress(val ip: String, val prefix: Int) {
        private fun bits(host: String): Int? = EnrollLink.lanIPv4(host)?.fold(0) { n, octet -> (n shl 8) or octet }

        fun contains(host: String): Boolean {
            val local = bits(ip) ?: return false
            // The whole connected subnet must fit inside the private block.
            val minimum = when (local ushr 24) {
                10 -> 8
                172 -> 12
                else -> 16
            }
            if (prefix !in minimum..30) return false
            val remote = bits(host) ?: return false
            val mask = -1 shl (32 - prefix)
            val network = local and mask
            return remote and mask == network && remote != network && remote != (network or mask.inv())
        }
    }

    /** Address ordering is a hint. Every connection still needs the enrolled key. */
    fun onHomeNetwork(links: List<LocalAddress>, known: List<String>): Boolean =
        known.any { base -> links.any { it.contains(host(base)) } }

    /** "10.42.0.66", or "10.42.0.66:9443" when the port isn't the usual one. */
    fun display(apiBase: String): String {
        val uri = runCatching { URI(apiBase) }.getOrNull() ?: return apiBase
        val host = uri.host ?: return apiBase
        return if (uri.port > 0 && uri.port != EnrollLink.DEFAULT_PORT) "$host:${uri.port}" else host
    }
}

/** What the server address change says, word for word as on the iPhone (LinkKit `AddressText`). */
object AddressText {
    /** This phone › Connection's footer: Link chooses the address by itself (contract 3.1). */
    const val AUTO = "Link picks the home network or Tailscale address by itself."
    const val INTRO = "Use another address of the same Link server, such as its Tailscale address for when you're away " +
        "from home. Nothing changes until Link has checked that it's the same server."
    const val NOT_PRIVATE = "Use the Link server's home network or Tailscale address."
    const val SAME = "Link already uses this address."
    const val CALL_LIVE = "Finish the call first. Nothing was changed."
    const val PIN_MISMATCH = "That's not your Link server: its key is different. Nothing was changed."
    const val UNREACHABLE = "Can't reach the Link server at that address. Nothing was changed."
    const val UNKNOWN_DEVICE = "The server at that address doesn't know this phone. Nothing was changed."
    const val SIP_FAILED = "Calls can't connect at that address. Nothing was changed."
    const val SAVE_FAILED = "Couldn't save the new address. Nothing was changed."

    fun refused(code: String) = "The Link server at that address refused the request ($code). Nothing was changed."

    fun confirm(pinPrefix: String, display: String, kind: ServerAddress.Kind) =
        "It's your Link server: its key matches ($pinPrefix). Switch to $display (${kind.label})? " +
            "Calls, texts and updates then use this address."
}
