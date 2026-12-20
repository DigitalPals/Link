package nl.digitalpals.link.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.digitalpals.link.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Made-up names and numbers only. */
class ContactSearchTest {
    @Serializable
    data class NameCase(val query: String, val name: String, val match: Boolean)

    @Serializable
    data class NumberCase(val query: String, val number: String, val match: Boolean)

    @Serializable
    data class Vectors(val name: List<NameCase>, val number: List<NumberCase>)

    private val vectors: Vectors by lazy {
        Json { ignoreUnknownKeys = true }.decodeFromString(RepoFiles.text("server/callsvc/contract/testdata/contact_search.json"))
    }

    /** contract.SearchName's vectors: the iPhone and the Go reference read the same file. */
    @Test
    fun namesMatchTheSharedVectors() {
        assertTrue("expected the shared name vectors", vectors.name.size >= 40)
        for (v in vectors.name) {
            assertEquals("${v.query.quoted()} in ${v.name.quoted()}", v.match, ContactSearch.name(v.query, v.name))
            // The highlight agrees with the match.
            assertEquals("${v.query.quoted()} in ${v.name.quoted()}", v.match, ContactSearch.nameMatch(v.query, v.name) != null)
        }
    }

    /** contract.SearchNumber's vectors. */
    @Test
    fun numbersMatchTheSharedVectors() {
        assertTrue("expected the shared number vectors", vectors.number.size >= 30)
        for (v in vectors.number) {
            assertEquals("${v.query.quoted()} in ${v.number.quoted()}", v.match, ContactSearch.number(v.query, v.number))
        }
    }

    @Test
    fun theHighlightCoversTheMatchedLetters() {
        val name = "Anna de Vries"
        assertEquals(5..6, ContactSearch.nameMatch("de", name))
        assertEquals(8..12, ContactSearch.nameMatch("VRIES", name))
        // Accents and ligatures: the original letters are highlighted.
        assertEquals(0..2, ContactSearch.nameMatch("eli", "Élise Bakker"))
        assertEquals(5..10, ContactSearch.nameMatch("strasse", "Café Straße"))
        assertNull(ContactSearch.nameMatch("nna", name))
    }

    @Test
    fun numberHighlightFindsTheDigitsInTheWrittenNumber() {
        assertEquals(0..4, ContactSearch.numberMatch("0612", "06 1234 5678"))
        assertEquals(8..11, ContactSearch.numberMatch("5678", "06 1234 5678"))
        // Typed internationally, highlighted in the national writing.
        assertEquals(0..4, ContactSearch.numberMatch("+31 612", "06 1234 5678"))
        assertNull(ContactSearch.numberMatch("6", "06 1234 5678"))
        assertNull(ContactSearch.queryDigits("00"))
        assertEquals("31", ContactSearch.queryDigits("0031"))
        assertFalse(ContactSearch.number("12", null))
    }

    private fun String.quoted() = "\"" + this.replace("\t", "\\t") + "\""
}
