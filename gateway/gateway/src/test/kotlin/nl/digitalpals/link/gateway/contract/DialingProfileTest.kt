package nl.digitalpals.link.gateway.contract

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DialingProfileTest {
    @Serializable
    data class Vector(val `in`: String, val want: String, val error: String, val incoming: String? = null)

    @Test fun onlyCanonicalTargetsInTheLocalProfile() {
        for (profile in DialingProfile.entries) {
            assertEquals(profile == DialingProfile.NL_ODIDO, profile.accepts("1233"))
            assertEquals(profile == DialingProfile.BE_GENERIC, profile.accepts("+32470123456"))
            assertEquals(profile != DialingProfile.BE_GENERIC, profile.accepts("+31612345678"))
            for (bad in listOf("112", "911", "*21#", "0470123456", "0032470123456", "+32 470 123456",
                "+32470123456;user=phone", "+32470123456\n", "+3290012345", "+4930123456")) {
                assertFalse(profile.accepts(bad))
            }
        }
        // The standalone Gateway checkout has no call-service sources.
        val path = System.getProperty("link.dialingVectors") ?: return
        val table = Json.decodeFromString<Map<String, List<Vector>>>(File(path).readText())
        assertEquals(DialingProfile.entries.map { it.id }.toSet(), table.keys)
        for (profile in DialingProfile.entries) {
            for (v in table.getValue(profile.id)) {
                assertEquals(v.error.isEmpty() && v.`in` == v.want, profile.accepts(v.`in`))
                if (v.error.isEmpty()) assertTrue(profile.accepts(v.want))
                v.incoming?.let { incoming ->
                    assertEquals(incoming, profile.incomingCaller(Presentation.allowed, v.`in`))
                    assertEquals(incoming, profile.receipt(v.`in`).origin())
                    assertTrue(profile.accepts(incoming))
                }
            }
        }
    }

    private val sample by lazy {
        val raw = checkNotNull(javaClass.getResource("/sms-incoming.json")).readText().removeSuffix("\n")
        checkNotNull(decode<SmsIncoming>(raw.encodeToByteArray()))
    }

    private fun DialingProfile.receipt(sender: String) =
        incomingSms(sample.binding, sample.id, sample.received, sender, listOf("first ", "second"))

    @Test fun onlyPresentedBelgianMobilesGetACountryCode() {
        val profile = DialingProfile.BE_GENERIC
        for (number in listOf("0470123456", "+32470123456", "0032470123456")) {
            assertEquals("+32470123456", profile.incomingCaller(Presentation.allowed, number))
            assertEquals("restricted", profile.incomingCaller(Presentation.restricted, number))
            assertEquals("unavailable", profile.incomingCaller(Presentation.unknown, number))
            assertEquals("unavailable", profile.incomingCaller(Presentation.unavailable, number))
        }
        assertEquals("unavailable", profile.incomingCaller(Presentation.allowed, null))
        for (other in listOf("+31612345678", "+3221234567", "+3290012345")) {
            assertEquals(other, profile.incomingCaller(Presentation.allowed, other))
            assertEquals(other, profile.receipt(other).origin())
            assertFalse(profile.accepts(other))
        }
        for (raw in listOf("0440123456", "0500123456", "0612345678", "047012345", "04701234567",
            "0470 12 34 56", "0470123456\n", "047012345６", "0470123456;ext=1", "#31#0470123456",
            "112", "1233", "0909123456", "Link")) {
            assertEquals("unavailable", profile.incomingCaller(Presentation.allowed, raw))
            assertEquals(raw, profile.receipt(raw).origin())
            assertFalse(profile.accepts(raw))
        }
    }

    @Test fun receiptsKeepTheirOriginalSenderOnReplay() {
        val raw = "0470123456"
        for (profile in DialingProfile.entries) {
            val belgian = profile == DialingProfile.BE_GENERIC
            assertEquals(if (belgian) "+32470123456" else "+31470123456", profile.incomingCaller(Presentation.allowed, raw))
            val wire = encode(profile.receipt(raw))
            val saved = checkNotNull(decode<SmsIncoming>(wire))
            assertEquals(if (belgian) "+32470123456" else raw, saved.origin())
            assertEquals("first second", saved.text())
            assertArrayEquals(wire, encode(saved))
        }
    }
}
