package nl.digitalpals.link.gateway

import java.util.Base64
import nl.digitalpals.link.gateway.contract.DialingProfile
import nl.digitalpals.link.gateway.contract.SmsCommand
import org.junit.Assert.*
import org.junit.Test

class DialingBuildTest {
    @Test fun installedProfileAppliesToSipAndSms() {
        val id = BuildConfig.DIALING_PROFILE
        DialingProfile.install(id)
        assertThrows(IllegalStateException::class.java) { DialingProfile.install("nl-odido") }
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun encoded(value: String) = encoder.encodeToString(value.encodeToByteArray())
        for ((target, allowed) in listOf(
            "1233" to (id == "nl-odido"),
            "+31612345678" to (id != "be-generic"),
            "+32470123456" to (id == "be-generic"),
            "0470123456" to false,
            "112" to false,
            "+3290012345" to false,
            "+32470123456;user=phone" to false,
        )) {
            val invite = "INVITE sip:$target@host.invalid SIP/2.0\r\n"
            assertEquals(allowed, linkTarget("$invite\r\n") == target)
            assertNull(linkTarget("${invite}X-SIM: 2\r\n\r\n"))
            val sms = runCatching {
                SmsCommand(encoded("a".repeat(32)), encoded("b".repeat(32)), encoded(target), encoded("test"))
            }
            assertEquals(allowed && target.startsWith("+"), sms.isSuccess)
        }
    }
}
