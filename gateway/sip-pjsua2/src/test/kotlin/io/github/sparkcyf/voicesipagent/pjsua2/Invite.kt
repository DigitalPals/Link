// Modified by DigitalPals for Link Gateway, 2026-12-12. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.pjsua2

import io.github.sparkcyf.voicesipagent.voice.Party

// Upstream behaviour for the original regression cases only. Link rejects overrides.
/** Minimal parsing of a received INVITE for the trunk semantics pjsua does not expose directly. */
internal object Invite {
    private val USER = Regex("^[^ ]+ (?:sips?|tel):([^@;> ]+)")

    /** Header carrying the number to dial when the Request-URI user must stay the gateway's own AoR. */
    const val DIAL_HEADER = "X-VSA-Dial"

    /** Logical SIM slot (0-based, as Android numbers them) of the cellular call, both directions. */
    const val LINE_HEADER = "X-VSA-SIMSLOT"

    /** [line] result for a present header that is not a slot index. */
    const val INVALID_LINE = -1

    /** [LINE_HEADER] as a slot index; null if absent, [INVALID_LINE] if malformed. */
    fun line(msg: String): Int? = header(msg, LINE_HEADER, null)?.let { v ->
        v.toIntOrNull()?.takeIf { it >= 0 } ?: INVALID_LINE
    }

    /**
     * The number the PBX wants us to dial: [DIAL_HEADER] if present (needed behind registrar-based
     * proxies such as Flexisip, which route on the Request-URI user), else the Request-URI user.
     */
    fun target(msg: String): String? =
        header(msg, DIAL_HEADER, null)?.takeIf { it.isNotBlank() } ?: requestUser(msg)

    fun requestUser(msg: String): String? = USER.find(msg.lineSequence().firstOrNull().orEmpty())?.groupValues?.get(1)

    fun caller(msg: String): Party {
        val pai = header(msg, "P-Asserted-Identity", null)
        val from = header(msg, "From", "f")
        val src = pai ?: from
        return Party(number = src?.let(::uriUser) ?: from?.let(::uriUser), displayName = src?.let(::display))
    }

    private fun header(msg: String, name: String, compact: String?): String? {
        for (line in msg.lineSequence().drop(1)) {
            if (line.isBlank()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val n = line.substring(0, colon).trim()
            if (n.equals(name, true) || (compact != null && n.equals(compact, true))) return line.substring(colon + 1).trim()
        }
        return null
    }

    private fun uriUser(v: String): String? = Regex("(?:sips?|tel):([^@;> ]+)").find(v)?.groupValues?.get(1)

    private fun display(v: String): String? {
        val lt = v.indexOf('<')
        if (lt <= 0) return null
        return v.substring(0, lt).trim().trim('"').ifEmpty { null }
    }
}
