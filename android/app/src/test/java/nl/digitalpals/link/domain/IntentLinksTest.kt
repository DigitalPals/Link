package nl.digitalpals.link.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** tel: and sms:/smsto: links handed to Link by other apps. */
class IntentLinksTest {
    @Test
    fun openLinkOnlyOpensTheApp() {
        assertTrue(IntentLinks.isOpen("link", "open"))
        assertTrue(IntentLinks.isOpen("LINK", "Open"))
        // An enrollment link is not an open link, and other schemes never are.
        assertFalse(IntentLinks.isOpen("link", "enroll"))
        assertFalse(IntentLinks.isOpen("https", "open"))
        assertFalse(IntentLinks.isOpen("link", null))
        assertFalse(IntentLinks.isOpen(null, "open"))
    }

    @Test
    fun telLinksFillInTheKeypad() {
        assertEquals("+31612345678", IntentLinks.telNumber("+31 6 1234 5678"))
        assertEquals("+31201234567", IntentLinks.telNumber("020-123 4567"))
        assertEquals("+31201234567", IntentLinks.telNumber("020-123-4567;phone-context=example.nl"))
        // Cleaned like a picked contact's number (ContactNumber.dialable).
        assertEquals("+31612345678", IntentLinks.telNumber("+31 (0)6 12345678"))
        assertEquals("+31612345678", IntentLinks.telNumber("0031 6 1234 5678"))
        assertEquals("+31201234567", IntentLinks.telNumber("020 123 4567 ext. 12"))
        assertEquals("1233", IntentLinks.telNumber("1233"))
        assertEquals("112", IntentLinks.telNumber("112"))
        assertEquals("*#06#", IntentLinks.telNumber("*#06#"))
        assertNull(IntentLinks.telNumber("voicemail"))
        assertNull(IntentLinks.telNumber(null))
    }

    @Test
    fun smsLinksFillInNewMessage() {
        assertEquals(ComposeLink("+31612345678"), IntentLinks.sms("+31612345678"))
        assertEquals(ComposeLink("+31612345678"), IntentLinks.sms("%2B31612345678"))
        assertEquals(ComposeLink("+31612345678"), IntentLinks.sms("06%2012%2034%2056%2078"))
        assertEquals(ComposeLink("+31612345678"), IntentLinks.sms("%2B31%20(0)6%2012345678"))
        assertEquals(ComposeLink("+31612345678", "Hoi, ik ben er"), IntentLinks.sms("0612345678?body=Hoi%2C%20ik%20ben%20er"))
        // A '+' in the body stays a '+'.
        assertEquals(ComposeLink("+31612345678", "1+1"), IntentLinks.sms("0612345678?body=1+1"))
        // Only the first recipient.
        assertEquals(ComposeLink("+31612345678"), IntentLinks.sms("0612345678,0687654321"))
        // Android's sms_body extra when the link has no body.
        assertEquals(ComposeLink("+31612345678", "Bel me"), IntentLinks.sms("0612345678", extraBody = "Bel me"))
        assertEquals(ComposeLink("+31612345678", "uit de link"), IntentLinks.sms("0612345678?body=uit%20de%20link", extraBody = "extra"))
        // Short codes stay as they are.
        assertEquals(ComposeLink("1233"), IntentLinks.sms("1233"))
        assertNull(IntentLinks.sms("Odido"))
        assertNull(IntentLinks.sms(""))
        assertNull(IntentLinks.sms("?body=hoi"))
        assertNull(IntentLinks.sms(null))
    }

    @Test
    fun anSmsLinkStartsItsOwnDraft() {
        val link = IntentLinks.sms("0612345678")!!
        // Another number: an empty text, not the draft meant for someone else.
        assertEquals("", link.draft(to = "0687654321", text = "Voor iemand anders"))
        assertEquals("", link.draft(to = "", text = "Zonder ontvanger"))
        // The same number, however it was typed: the draft is kept.
        assertEquals("Half af", link.draft(to = "0612345678", text = "Half af"))
        assertEquals("Half af", link.draft(to = "06 1234 5678", text = "Half af"))
        assertEquals("Half af", link.draft(to = "+31612345678", text = "Half af"))
        // A link with a body brings its own text.
        val withBody = IntentLinks.sms("0612345678?body=Hoi")!!
        assertEquals("Hoi", withBody.draft(to = "0687654321", text = "Voor iemand anders"))
        assertEquals("Hoi", withBody.draft(to = "0612345678", text = "Half af"))
        assertEquals("", IntentLinks.sms("1233")!!.draft(to = "0612345678", text = "Half af"))
    }
}
