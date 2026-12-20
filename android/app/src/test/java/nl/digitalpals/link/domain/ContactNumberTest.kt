package nl.digitalpals.link.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.digitalpals.link.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Made-up names only: nothing here comes from a real address book. */
class ContactNumberTest {
    @Serializable
    data class Vector(val `in`: String, val key: String? = null)

    private val vectors: List<Vector> by lazy {
        Json.decodeFromString(RepoFiles.text("server/callsvc/contract/testdata/contact_numbers.json"))
    }

    /** The same table the Go TestContactKey reads, so both apps match numbers the same way. */
    @Test
    fun matchesTheSharedVectors() {
        assertTrue("expected the shared vectors", vectors.size >= 40)
        assertTrue("expected vectors without a key", vectors.any { it.key == null })
        for (v in vectors) {
            assertEquals("input ${v.`in`.quoted()}", v.key, ContactNumber.key(v.`in`))
        }
    }

    @Test
    fun dialableCleansAPickedNumber() {
        assertEquals("+31612345678", ContactNumber.dialable("06-12 34 56 78"))
        assertEquals("+31201234567", ContactNumber.dialable("tel:+31 (0)20 123 4567"))
        assertEquals("+31201234567", ContactNumber.dialable("020 123 4567 ext. 12"))
        assertEquals("1233", ContactNumber.dialable("1233"))
        // The number rules decide afterwards (112 is refused there).
        assertEquals("112", ContactNumber.dialable("112"))
        // No key: only the dialable characters are kept.
        assertEquals("*#06#", ContactNumber.dialable("*#06#"))
        assertEquals("12", ContactNumber.dialable("1-2"))
    }

    private val anna = ContactPhone(contactId = 7, name = "Anna de Vries", starred = false, number = "06 12345678", label = "Mobile")
    private val annaStarred = anna.copy(contactId = 9, name = "Zus", starred = true, label = "Home")
    private val bert = ContactPhone(contactId = 3, name = "bert", starred = false, number = "+31 6 1234 5678", label = "Work")

    @Test
    fun indexMatchesEveryWritingOfANumber() {
        val idx = ContactIndex.of(listOf(anna))
        assertTrue(idx.loaded)
        assertEquals(ContactMatch("Anna de Vries", "Mobile"), idx.find("+31612345678"))
        assertEquals(ContactMatch("Anna de Vries", "Mobile"), idx.find("0031612345678"))
        assertEquals(ContactMatch("Anna de Vries", "Mobile"), idx.find("06-1234-5678"))
        assertNull(idx.find("+31612345679"))
        assertNull(idx.find("Odido"))
        assertFalse(ContactIndex.EMPTY.loaded)
        assertNull(ContactIndex.EMPTY.find("+31612345678"))
    }

    @Test
    fun sharedNumbersPreferStarredThenNameThenId() {
        // Starred wins over the name order.
        assertEquals("Zus", ContactIndex.of(listOf(anna, bert, annaStarred)).find("0612345678")?.name)
        // Then the name, case-insensitively: "Anna de Vries" before "bert".
        assertEquals("Anna de Vries", ContactIndex.of(listOf(bert, anna)).find("0612345678")?.name)
        // Then the lower contact id.
        val twin = anna.copy(contactId = 2, label = "Other")
        assertEquals("Other", ContactIndex.of(listOf(anna, twin)).find("0612345678")?.label)
        // The single lookup of a cold push picks the same one.
        assertEquals(ContactMatch("Zus", "Home"), ContactIndex.best("+31612345678", listOf(anna, bert, annaStarred)))
        assertEquals(ContactMatch("Anna de Vries", "Mobile"), ContactIndex.best("+31612345678", listOf(bert, anna)))
        assertNull(ContactIndex.best("+31201234567", listOf(anna)))
    }

    @Test
    fun blankNamesAndLabelsAreIgnored() {
        val idx = ContactIndex.of(listOf(anna.copy(name = " "), bert.copy(label = "")))
        assertEquals(ContactMatch("bert", null), idx.find("0612345678"))
    }

    @Test
    fun namesNeverPrint() {
        assertFalse(ContactMatch("Anna de Vries", "Mobile").toString().contains("Anna"))
        assertFalse(ContactIndex.of(listOf(anna)).toString().contains("Anna"))
        assertFalse(anna.toString().contains("Anna"))
        assertFalse(anna.toString().contains("1234"))
    }

    private fun String.quoted() = "\"" + this.replace("\n", "\\n") + "\""
}
