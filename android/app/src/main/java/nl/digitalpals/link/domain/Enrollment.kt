package nl.digitalpals.link.domain

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import nl.digitalpals.link.api.Pins

/** What enrolling needs: where the server is, the one-time code, and the key to trust. */
data class EnrollTarget(val apiBase: String, val code: String, val pin: String) {
    val host: String get() = URI(apiBase).host
}

sealed interface EnrollParse {
    data class Ok(val target: EnrollTarget) : EnrollParse
    data class Bad(val why: String) : EnrollParse
}

object EnrollLink {
    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val CODE_LENGTH = 12
    const val DEFAULT_PORT = 8443

    /** Port of contract.NormalizeEnrollmentCode. */
    fun normalizeCode(input: String): String? {
        val b = StringBuilder()
        for (raw in input) {
            if (raw == ' ' || raw == '-') continue
            var c = if (raw in 'a'..'z') raw - ('a' - 'A') else raw
            c = when (c) { 'O' -> '0'; 'I', 'L' -> '1'; else -> c }
            if (c.code > 127 || c !in CROCKFORD) return null
            b.append(c)
        }
        return b.toString().takeIf { it.length == CODE_LENGTH }
    }

    fun formatCode(code: String): String =
        if (code.length == CODE_LENGTH) "${code.substring(0, 4)}-${code.substring(4, 8)}-${code.substring(8)}" else code

    /** Parses `link://enroll?v=1&api=…&code=…&pin=…` from the QR code `link-callsvc enroll` prints. */
    fun parse(link: String): EnrollParse {
        val uri = runCatching { URI(link.trim()) }.getOrNull() ?: return EnrollParse.Bad("not a Link enrollment code")
        if (!uri.scheme.equals("link", ignoreCase = true) || !uri.host.equals("enroll", ignoreCase = true)) {
            return EnrollParse.Bad("not a Link enrollment code")
        }
        val q = query(uri.rawQuery ?: "")
        if (q["v"] != "1") return EnrollParse.Bad("this enrollment code needs a newer Link")
        val api = q["api"]?.let(::normalizeApi) ?: return EnrollParse.Bad("the server address isn't a home or Tailscale address")
        val code = q["code"]?.let(::normalizeCode) ?: return EnrollParse.Bad("the enrollment code is damaged")
        val pin = q["pin"]?.takeIf(Pins::isWellFormed) ?: return EnrollParse.Bad("the server pin is damaged")
        return EnrollParse.Ok(EnrollTarget(api, code, pin))
    }

    /**
     * Accepts what a person types ("10.42.0.40", "10.42.0.40:8443",
     * "https://demo-pbx.tailnet.ts.net") and returns `https://host:port/`,
     * or null unless the host is a private LAN, Tailscale or *.ts.net address:
     * the call service is never on the public internet. [defaultPort] is used
     * when the input names no port. The same rule as contract.NormalizeServerAddress
     * (testdata/server_addresses.json), which writes it without the trailing slash.
     */
    fun normalizeApi(input: String, defaultPort: Int = DEFAULT_PORT): String? {
        val text = input.trim().let { if (it.contains("://")) it else "https://$it" }
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.rawUserInfo != null || uri.rawFragment != null) return null
        val host = uri.host?.lowercase() ?: return null
        if (!isPrivateHost(host)) return null
        val port = if (uri.port > 0) uri.port else defaultPort
        if (port !in 1..65535) return null
        if ((uri.path ?: "").trim('/').isNotEmpty() || uri.query != null) return null
        return "https://$host:$port/"
    }

    fun isPrivateHost(host: String): Boolean {
        if (host.endsWith(".ts.net")) return host.removeSuffix(".ts.net").split('.').all(::dnsLabel)
        val o = ipv4(host) ?: return false
        return lan(o) || (o[0] == 100 && o[1] in 64..127) || o[0] == 127
    }

    /** Canonical RFC 1918 literals only. An announcement cannot supply a name, tunnel or loopback address. */
    fun lanIPv4(host: String): List<Int>? = ipv4(host)?.takeIf(::lan)

    private fun lan(o: List<Int>): Boolean = o[0] == 10 ||
        (o[0] == 172 && o[1] in 16..31) ||
        (o[0] == 192 && o[1] == 168)

    private fun ipv4(host: String): List<Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        return parts.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 && it == v.toString() } ?: return null }
    }

    private fun dnsLabel(s: String): Boolean =
        s.length in 1..63 && s.first() != '-' && s.last() != '-' && s.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

    private fun query(raw: String): Map<String, String> = raw.split('&').filter { it.isNotEmpty() }.associate { pair ->
        val i = pair.indexOf('=')
        val k = if (i < 0) pair else pair.substring(0, i)
        val v = if (i < 0) "" else pair.substring(i + 1)
        URLDecoder.decode(k, StandardCharsets.UTF_8) to URLDecoder.decode(v, StandardCharsets.UTF_8)
    }
}
