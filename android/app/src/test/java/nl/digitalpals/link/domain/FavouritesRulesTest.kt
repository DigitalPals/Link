package nl.digitalpals.link.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.digitalpals.link.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Made-up numbers only. */
class FavouritesRulesTest {
    @Serializable
    data class Error(val status: Int, val code: String, val field: String)

    @Serializable
    data class Case(val about: String, val `in`: List<String>, val want: List<String>? = null, val error: Error? = null)

    @Serializable
    data class Vectors(val cases: List<Case>)

    private val vectors: List<Case> by lazy {
        Json { ignoreUnknownKeys = true }.decodeFromString<Vectors>(RepoFiles.text("server/callsvc/contract/testdata/favourites_rules.json")).cases
    }

    /** contract.ValidateFavourites's vectors: the phone refuses what the server would, with the same code and field. */
    @Test
    fun checkMatchesTheSharedVectors() {
        assertTrue("expected the shared vectors", vectors.size >= 30)
        for (v in vectors) {
            val got = FavouritesRules.check(v.`in`)
            if (v.error == null) {
                assertEquals(v.about, FavouritesCheck.Ok(v.want!!), got)
            } else {
                val refused = got as? FavouritesCheck.Refused ?: throw AssertionError("${v.about}: expected a refusal, got $got")
                assertEquals(v.about, v.error.code, refused.code)
                val field = refused.index?.let { "favourites[$it].number" } ?: "favourites"
                assertEquals(v.about, v.error.field, field)
                assertEquals(v.about, 422, v.error.status)
            }
        }
    }

    private val list = listOf("+31612345678", "+31201234567", "1233")

    @Test
    fun addGoesAtTheEndOnce() {
        assertEquals(list + "+31687654321", FavouritesRules.apply(list, FavouriteChange.Add("06 8765 4321")))
        // Already there, in any writing: nothing to send.
        assertNull(FavouritesRules.apply(list, FavouriteChange.Add("0031 6 12345678")))
    }

    @Test
    fun removeAndMoveFindAnyWriting() {
        assertEquals(listOf("+31201234567", "1233"), FavouritesRules.apply(list, FavouriteChange.Remove("06-12345678")))
        assertNull(FavouritesRules.apply(list, FavouriteChange.Remove("+31687654321")))
        assertEquals(listOf("1233", "+31612345678", "+31201234567"), FavouritesRules.apply(list, FavouriteChange.Move("1233", 0)))
        assertEquals(listOf("+31201234567", "1233", "+31612345678"), FavouritesRules.apply(list, FavouriteChange.Move("0612345678", 99)))
        // Staying put is nothing to send.
        assertNull(FavouritesRules.apply(list, FavouriteChange.Move("+31201234567", 1)))
    }

    @Test
    fun aRefusedAddIsCaughtBeforeThePut() {
        val next = FavouritesRules.apply(list, FavouriteChange.Add("0900 1234567"))!!
        assertEquals(FavouritesCheck.Refused("number_premium_blocked", 3), FavouritesRules.check(next))
        val full = (0 until FavouritesRules.MAX).map { "+316123456%02d".format(it) }
        assertEquals(FavouritesCheck.Refused("invalid_field", null), FavouritesRules.check(FavouritesRules.apply(full, FavouriteChange.Add("0201234567"))!!))
    }

    @Test
    fun containsIgnoresTheWriting() {
        assertTrue(FavouritesRules.contains(list, "06 1234 5678"))
        assertTrue(FavouritesRules.contains(list, "12 33"))
        assertFalse(FavouritesRules.contains(list, "112"))
        assertNull(FavouritesRules.normalize("112"))
    }
}
