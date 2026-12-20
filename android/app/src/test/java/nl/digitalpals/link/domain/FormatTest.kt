package nl.digitalpals.link.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatTest {
    @Test
    fun formatsDutchNumbers() {
        assertEquals("020 123 4567", PhoneFormat.format("0201234567"))
        assertEquals("06 1234 5678", PhoneFormat.format("0612345678"))
        assertEquals("0111 123 456", PhoneFormat.format("0111123456"))
        assertEquals("085 123 4567", PhoneFormat.format("0851234567"))
        assertEquals("0800 123 4567", PhoneFormat.format("08001234567"))
        assertEquals("+31 20 123 4567", PhoneFormat.format("+31201234567"))
        assertEquals("020 123 4567", PhoneFormat.format(PhoneFormat.toNational("+31201234567")))
    }

    @Test
    fun formatsWhileTyping() {
        assertEquals("06", PhoneFormat.format("06"))
        assertEquals("06 123", PhoneFormat.format("06123"))
        assertEquals("020 12", PhoneFormat.format("02012"))
        assertEquals("0800 1", PhoneFormat.format("08001"))
        assertEquals("", PhoneFormat.format(""))
        assertEquals("*#06#", PhoneFormat.format("*#06#"))
    }

    @Test
    fun kindLabels() {
        assertEquals("Mobile", PhoneFormat.kindLabel("+31612345678"))
        assertEquals("Landline", PhoneFormat.kindLabel("+31201234567"))
        assertNull(PhoneFormat.kindLabel("+31851234567"))
        assertNull(PhoneFormat.kindLabel("+31881234567"))
    }

    @Test
    fun voicemailAndNamedNumbers() {
        assertEquals("Voicemail", PhoneFormat.display("1233"))
        assertEquals("020 123 4567", PhoneFormat.display("+31201234567"))
        assertEquals("0800 123 4567", PhoneFormat.display("+318001234567"))
        // Short freephone numbers, grouped as on the iPhone (NumberRules.swift).
        assertEquals("0800 1234", PhoneFormat.display("+318001234"))
        assertEquals("0800 12345", PhoneFormat.display("+3180012345"))
        assertEquals("0800 123 456", PhoneFormat.display("+31800123456"))
        assertEquals("+31 800 1234", PhoneFormat.format("+318001234"))
        assertEquals("0900 123 45", PhoneFormat.format("090012345"))
        // Under a contact's name the number itself is shown, with the address book's label.
        assertEquals("06 1234 5678 · Mobile", PhoneFormat.numberLine("+31612345678", "Mobile"))
        assertEquals("1233", PhoneFormat.numberLine("1233", null))
        assertEquals("020 123 4567", PhoneFormat.numberLine("+31201234567", " "))
    }

    @Test
    fun callerTextNamesAndKeepsTheNumber() {
        val base = CallUi("id", nl.digitalpals.link.api.Direction.INBOUND, CallPhase.RINGING)
        assertEquals("Link", CallerText.title(base))
        assertEquals("Withheld number", CallerText.title(base.copy(withheld = true, numberLoaded = true)))
        assertEquals("Unknown number", CallerText.title(base.copy(numberLoaded = true)))
        assertEquals("020 123 4567", CallerText.title(base.copy(number = "+31201234567")))
        assertNull(CallerText.numberLine(base.copy(number = "+31201234567")))
        val named = base.copy(number = "+31612345678", name = "Anna de Vries", contactLabel = "Mobile")
        assertEquals("Anna de Vries", CallerText.title(named))
        assertEquals("06 1234 5678 · Mobile", CallerText.numberLine(named))
        assertEquals("Voicemail", CallerText.title(base.copy(direction = nl.digitalpals.link.api.Direction.OUTBOUND, number = "1233")))
        // The name never reaches a log line.
        assertFalse(named.toString().contains("Anna"))
        assertFalse(named.toString().contains("12345678"))
    }

    /** Same cases as Go's TestRedactNumber. */
    @Test
    fun redactsLikeTheServer() {
        val cases = mapOf(
            "+31612345678" to "+31*******78",
            "0612345678" to "061*****78",
            "+31201234567" to "+31*******67",
            "" to "(none)",
            "anonymous" to "(withheld)",
            "Anonymous" to "(withheld)",
            "12345" to "*****",
            "112" to "***",
        )
        cases.forEach { (input, want) -> assertEquals(input, want, Redact.number(input)) }
        assertEquals("(none)", Redact.number(null))
        for (n in listOf("+31612345678", "+31201234567", "0031612345678", "0612345678", "+4930123456")) {
            val r = Redact.number(n)
            for (i in 0..n.length - 4) assertFalse("$r leaks ${n.substring(i, i + 4)}", r.contains(n.substring(i, i + 4)))
        }
    }

    @Test
    fun enrollmentLinks() {
        val pin = "A".repeat(43)
        val ok = EnrollLink.parse("link://enroll?v=1&api=https%3A%2F%2F10.42.0.40%3A8443&code=ABCD-EFGH-JKMN&pin=$pin")
        assertTrue(ok is EnrollParse.Ok)
        ok as EnrollParse.Ok
        assertEquals("https://10.42.0.40:8443/", ok.target.apiBase)
        assertEquals("ABCDEFGHJKMN", ok.target.code)
        assertEquals("10.42.0.40", ok.target.host)

        assertTrue(EnrollLink.parse("link://enroll?v=2&api=10.0.0.1&code=ABCDEFGHJKMN&pin=$pin") is EnrollParse.Bad)
        assertTrue(EnrollLink.parse("link://enroll?v=1&api=https://8.8.8.8&code=ABCDEFGHJKMN&pin=$pin") is EnrollParse.Bad)
        assertTrue(EnrollLink.parse("link://enroll?v=1&api=10.0.0.1&code=SHORT&pin=$pin") is EnrollParse.Bad)
        assertTrue(EnrollLink.parse("link://enroll?v=1&api=10.0.0.1&code=ABCDEFGHJKMN&pin=short") is EnrollParse.Bad)
        assertTrue(EnrollLink.parse("https://example.com/enroll") is EnrollParse.Bad)
    }

    @Test
    fun enrollmentCodesFollowCrockford() {
        assertEquals("0123456789AB", EnrollLink.normalizeCode("o123-4567-89ab"))
        assertEquals("1111ABCDEFGH", EnrollLink.normalizeCode("iIlL abcd efgh"))
        assertNull(EnrollLink.normalizeCode("ABCDEFGHJKMU")) // U isn't Crockford
        assertNull(EnrollLink.normalizeCode("ABCDEFGHJKM"))
        assertEquals("ABCD-EFGH-JKMN", EnrollLink.formatCode("ABCDEFGHJKMN"))
    }

    @Test
    fun apiAddressesMustBePrivate() {
        assertEquals("https://10.42.0.40:8443/", EnrollLink.normalizeApi("10.42.0.40"))
        assertEquals("https://192.168.178.20:9443/", EnrollLink.normalizeApi("192.168.178.20:9443"))
        assertEquals("https://100.101.102.103:8443/", EnrollLink.normalizeApi("https://100.101.102.103"))
        assertEquals("https://link.tail1234.ts.net:8443/", EnrollLink.normalizeApi("https://Link.tail1234.ts.net"))
        assertNull(EnrollLink.normalizeApi("http://10.42.0.40"))
        assertNull(EnrollLink.normalizeApi("8.8.8.8"))
        assertNull(EnrollLink.normalizeApi("172.32.0.1"))
        assertNull(EnrollLink.normalizeApi("example.com"))
        assertNull(EnrollLink.normalizeApi("10.42.0.40/admin"))
    }
}
