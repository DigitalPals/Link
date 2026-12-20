package nl.digitalpals.link.domain

import nl.digitalpals.link.domain.VocabularyRules.Change
import nl.digitalpals.link.domain.VocabularyRules.Check
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The vocabulary's term rules and the spelling a correction suggests (made-up names). */
class VocabularyRulesTest {
    @Test
    fun aTermIsTrimmedOneLineAndAtMost80Characters() {
        assertEquals(Check.Ok("De Linden"), VocabularyRules.check("  De Linden \t"))
        assertEquals(Check.Bad(VocabularyRules.EMPTY), VocabularyRules.check("   "))
        assertEquals(Check.Bad(VocabularyRules.ONE_LINE), VocabularyRules.check("De\nLinden"))
        assertEquals(Check.Bad(VocabularyRules.ONE_LINE), VocabularyRules.check("De\rLinden"))
        assertEquals(Check.Ok("x".repeat(80)), VocabularyRules.check("x".repeat(80)))
        assertEquals(Check.Bad(VocabularyRules.TOO_LONG), VocabularyRules.check("x".repeat(81)))
        // Characters, not UTF-16 units: 80 emoji fit.
        assertTrue(VocabularyRules.check("😀".repeat(80)) is Check.Ok)
    }

    @Test
    fun aSpellingIsNeverASentence() {
        assertEquals(Check.Ok("Tandartspraktijk De Linden"), VocabularyRules.checkSpelling("Tandartspraktijk De Linden"))
        assertEquals(Check.Bad(VocabularyRules.NOT_A_SENTENCE), VocabularyRules.checkSpelling("Goedemiddag met Alex ik wil mijn afspraak verzetten"))
    }

    @Test
    fun addAndRemoveIgnoreCase() {
        val terms = listOf("De Linden", "Ouderkerk")
        assertEquals(Change.Ok(terms + "Bram Visser"), VocabularyRules.add(terms, " Bram Visser "))
        assertEquals(Change.Same, VocabularyRules.add(terms, "de linden"))
        assertEquals(Change.Bad(VocabularyRules.EMPTY), VocabularyRules.add(terms, ""))
        assertEquals(Change.Ok(listOf("Ouderkerk")), VocabularyRules.remove(terms, "DE LINDEN"))
        assertEquals(Change.Same, VocabularyRules.remove(terms, "Amstelveen"))
        assertTrue(VocabularyRules.contains(terms, "ouderkerk "))
        assertFalse(VocabularyRules.contains(terms, "Ouder"))
    }

    @Test
    fun atMost128Terms() {
        val full = List(VocabularyRules.MAX_TERMS) { "Naam $it" }
        assertEquals(Change.Bad(VocabularyRules.FULL), VocabularyRules.add(full, "Nog een"))
        // One already there is no change, full or not.
        assertEquals(Change.Same, VocabularyRules.add(full, "naam 3"))
        assertEquals(Change.Ok(full.drop(1) + "Nog een"), VocabularyRules.add(full.drop(1), "Nog een"))
    }

    @Test
    fun theSpellingSuggestedIsTheWordsThatChanged() {
        assertEquals("Linden", VocabularyRules.suggestSpelling("Tandartspraktijk De Linde, goedemiddag.", "Tandartspraktijk De Linden, goedemiddag."))
        assertEquals("Bram Visser", VocabularyRules.suggestSpelling("Met bram fisser hier.", "Met Bram Visser hier."))
        // At the end, without the full stop.
        assertEquals("Ouderkerk", VocabularyRules.suggestSpelling("Ik woon in Ouder kerk.", "Ik woon in Ouderkerk."))
        // Nothing changed, only removed, or a whole new sentence: none.
        assertNull(VocabularyRules.suggestSpelling("Dank u wel.", "Dank u wel."))
        assertNull(VocabularyRules.suggestSpelling("Dank u wel, tot ziens.", "Dank u wel."))
        assertNull(VocabularyRules.suggestSpelling("Ja.", "Nee, dat past helaas niet want ik ben dan op vakantie in Spanje."))
    }

    @Test
    fun theWordsNeverHoldMoreThanTheTerm() {
        assertEquals("Add “Anna de Vries” to your vocabulary", VocabularyRules.addCaller("Anna de Vries"))
        assertEquals("1 name or word", VocabularyRules.count(1))
        assertEquals("3 names and words", VocabularyRules.count(3))
    }
}
