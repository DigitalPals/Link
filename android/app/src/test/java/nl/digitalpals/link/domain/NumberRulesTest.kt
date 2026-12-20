package nl.digitalpals.link.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.SmsMessageResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NumberRulesTest {
    @Serializable
    data class Vector(val `in`: String, val want: String = "", val error: String = "", val incoming: String? = null)

    private val vectors: List<Vector> by lazy {
        Json.decodeFromString(RepoFiles.text("server/callsvc/contract/testdata/outbound_numbers.json"))
    }

    /** The same table the Go TestNormalizeOutbound reads, so app and server refuse the same numbers. */
    @Test
    fun matchesTheServerVectors() {
        assertTrue("expected the shared vectors", vectors.size >= 40)
        for (v in vectors) {
            val got = NumberRules.normalizeOutbound(v.`in`)
            if (v.error.isEmpty()) {
                assertEquals("input ${v.`in`.quoted()}", NumberCheck.Allowed(v.want), got)
            } else {
                assertEquals("input ${v.`in`.quoted()}", NumberCheck.Refused(NumberRefusal.fromCode(v.error)!!), got)
            }
        }
    }

    @Test
    fun matchesEachDialingProfile() {
        val table = Json.decodeFromString<Map<String, List<Vector>>>(
            RepoFiles.text("server/callsvc/contract/testdata/dialing_profiles.json"),
        )
        assertEquals(DialingProfile.entries.map { it.id }.toSet(), table.keys)
        for (profile in DialingProfile.entries) {
            for (v in table.getValue(profile.id)) {
                val expected = if (v.error.isEmpty()) NumberCheck.Allowed(v.want)
                    else NumberCheck.Refused(NumberRefusal.fromCode(v.error)!!)
                assertEquals(expected, NumberRules.normalizeOutbound(v.`in`, profile))
                val sms = if (v.want == NumberRules.VOICEMAIL) NumberCheck.Refused(NumberRefusal.NOT_ALLOWED) else expected
                assertEquals(sms, SmsRules.recipient(v.`in`, profile))
                v.incoming?.let { number ->
                    assertEquals(NumberCheck.Allowed(number), NumberRules.normalizeOutbound(number, profile))
                    assertEquals(NumberCheck.Allowed(number), SmsRules.recipient(number, profile))
                }
            }
        }
        val be = DialingProfile.BE_GENERIC
        for (i in 0..12) assertNull(NumberRules.liveRefusal("+32470123456".take(i), be))
        assertEquals(NumberRefusal.EMERGENCY, NumberRules.liveRefusal("101", be))
        assertEquals(NumberRefusal.PREMIUM, NumberRules.liveRefusal("+32900", be))
        assertEquals(NumberRefusal.INTERNATIONAL, NumberRules.liveRefusal("0470", be))
        assertEquals(NumberRefusal.INTERNATIONAL, NumberRules.liveRefusal("+31", be))
    }

    @Test
    fun incomingBelgianCallAndTextMatchOnlyTheInternationalContact() {
        val call = LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_ringing_be.json"))
        val sms = LinkJson.decodeFromString(SmsMessageResponse.serializer(), RepoFiles.fixture("sms_inbound_response_be.json")).message
        val caller = checkNotNull(call.remote.shownNumber)
        assertEquals("+32470123456", caller)
        assertEquals(caller, sms.peer)
        val phones = listOf(
            ContactPhone(1, "Local", true, "0470 12 34 56", null),
            ContactPhone(2, "International", false, "+32 470 12 34 56", null),
        )
        val names = ContactIndex.of(phones)
        assertEquals("International", ContactIndex.best(caller, phones)?.name)
        assertEquals("International", names.find(sms.peer)?.name)
        assertEquals("Local", names.find("0470123456")?.name)
        assertEquals(DialingProfile.current.isDutch, SmsRules.replyBlock(sms.peer) != null)
    }

    @Test
    fun installedProfileGovernsCallsTextsAndContacts() {
        val profile = DialingProfile.current
        val belgian = "+32470123456"
        assertEquals(profile.hasVoicemailShortcut, NumberRules.normalizeOutbound("1233") is NumberCheck.Allowed)
        assertTrue(SmsRules.recipient("1233") is NumberCheck.Refused)
        assertEquals(profile.hasVoicemailShortcut, GatewayRemoteRules.buttons(listOf("test_call"), null, null).isNotEmpty())
        assertEquals(!profile.isDutch, SmsRules.recipient(belgian) is NumberCheck.Allowed)
        assertEquals(profile.isDutch, NumberRules.normalizeOutbound("0470123456") is NumberCheck.Allowed)
        if (!profile.isDutch) {
            assertEquals("0470123456", ContactNumber.dialable("0470 12 34 56"))
            assertEquals("+31612345678", PasteNumber.clean("+31 6 1234 5678"))
            assertEquals(PhoneFormat.Kind.MOBILE, PhoneFormat.kind(belgian))
            assertEquals("1233", PhoneFormat.display("1233"))
        }
    }

    @Test
    fun everyRefusalCodeIsKnownAndCovered() {
        val codes = vectors.map { it.error }.filter { it.isNotEmpty() }.toSet()
        assertEquals(NumberRefusal.entries.map { it.code }.toSet(), codes)
    }

    @Test
    fun messagesMatchTheDesign() {
        assertEquals("Premium-rate numbers can't be called from Link.", NumberRefusal.PREMIUM.message)
        assertEquals("Only Dutch numbers are supported.", NumberRefusal.INTERNATIONAL.message)
        assertEquals("This number can't be called from Link.", NumberRefusal.NOT_ALLOWED.message)
        assertEquals("That isn't a phone number.", NumberRefusal.INVALID.message)
    }

    @Test
    fun liveRefusalWhileTyping() {
        assertEquals(NumberRefusal.EMERGENCY, NumberRules.liveRefusal("112"))
        assertEquals(NumberRefusal.PREMIUM, NumberRules.liveRefusal("0900"))
        assertEquals(NumberRefusal.INTERNATIONAL, NumberRules.liveRefusal("+49"))
        assertNull(NumberRules.liveRefusal("06123"))
        assertNull(NumberRules.liveRefusal("020"))
        // Freephone and voicemail are allowed: nothing is refused while they are typed.
        assertNull(NumberRules.liveRefusal("0800"))
        assertNull(NumberRules.liveRefusal("0800 1234"))
        assertNull(NumberRules.liveRefusal("1233"))
    }

    @Test
    fun voicemailIsTheOneNumberThatStaysShort() {
        assertEquals(NumberCheck.Allowed(NumberRules.VOICEMAIL), NumberRules.normalizeOutbound("1233"))
        assertEquals(NumberCheck.Allowed("+318001234"), NumberRules.normalizeOutbound("0800 1234"))
    }

    private fun String.quoted() = "\"" + this.replace("\n", "\\n") + "\""
}
