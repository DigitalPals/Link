package nl.digitalpals.link.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The keypad's Paste rule (the iPhone keypad follows the same one). Made-up numbers only. */
class PasteNumberTest {
    private fun check(input: String?, want: String?) = assertEquals("paste ${input?.let { "\"$it\"" }}", want, PasteNumber.clean(input))

    @Test
    fun dutchNumbersBecomeNational() {
        check("+31 6 12345678", "0612345678")
        check("+31612345678", "0612345678")
        check("0031 6 1234 5678", "0612345678")
        check("06-12345678", "0612345678")
        check("06 1234 5678", "0612345678")
        check("020 - 123 45 67", "0201234567")
        check("(020) 123 4567", "0201234567")
        check("010.765.4321", "0107654321")
        check("06/12345678", "0612345678")
    }

    @Test
    fun theTrunkZeroInBracketsGoes() {
        check("+31 (0)6 1234 5678", "0612345678")
        check("+31(0)20 123 4567", "0201234567")
        check("0031 (0)6 12345678", "0612345678")
        check("Tel. 0031 (0)6 1234 5678", "0612345678")
        check("(+31) 6 1234 5678", "0612345678")
        check("+44 (0)20 7946 0958", "+442079460958")
    }

    @Test
    fun otherCountriesStayInternational() {
        check("+49 151 23456789", "+4915123456789")
        check("0049 151 23456789", "+4915123456789")
        check("+32 470 12 34 56", "+32470123456")
    }

    @Test
    fun noBreakSpacesAndTelLinks() {
        check("06 1234 5678", "0612345678")
        check("+31 6 1234 5678", "0612345678")
        check("06‑1234‑5678", "0612345678")
        check("tel:+31612345678", "0612345678")
        check("TEL:+31-6-1234-5678", "0612345678")
        check("tel:%2B31612345678", "0612345678")
        check("  0612345678 \n", "0612345678")
    }

    @Test
    fun theFirstNumberInText() {
        check("Bel me op 06 1234 5678, of 020 123 4567", "0612345678")
        check("Call +31 6 12345678 after 5", "0612345678")
        // Runs with fewer than 3 digits are skipped (a house number, a day).
        check("Kamer 12, bel 0612345678", "0612345678")
        check("Anna: 06-12345678 (mobiel)", "0612345678")
        // A + inside a run starts a new one.
        check("0612345678+31201234567", "0612345678")
    }

    @Test
    fun serviceCodesKeepStarAndHash() {
        check("*100#", "*100#")
        check("#31#0612345678", "#31#0612345678")
        check("1233", "1233")
        check("112", "112")
    }

    @Test
    fun nothingToPaste() {
        check(null, null)
        check("", null)
        check("hello", null)
        check("12", null)
        check("*#06#", null)
        check("Room 4, floor 2", null)
        check("+", null)
        // More than 15 digits: not a phone number.
        check("1234 5678 9012 3456", null)
    }

    @Test
    fun whatComesOutPassesTheDialPath() {
        for (n in listOf("+31 6 12345678", "0031 (0)20 123 4567", "tel:+31612345678", "0800 0123")) {
            val pasted = PasteNumber.clean(n)!!
            assertTrue("$n → $pasted", NumberRules.normalizeOutbound(pasted) is NumberCheck.Allowed)
        }
        assertEquals(NumberCheck.Refused(NumberRefusal.INTERNATIONAL), NumberRules.normalizeOutbound(PasteNumber.clean("+49 151 23456789")!!))
    }
}
