// Modified by DigitalPals for Link Gateway, 2026-12-12. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.voice

/** Never place any part of a number in Gateway diagnostics. */
fun redactNumber(number: String?): String {
    if (number.isNullOrEmpty()) return "<none>"
    return "[redacted]"
}
