package nl.digitalpals.link.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PostureTest {
    @Test
    fun halfOpenWithTheHingeAcrossIsTheTabletop() {
        assertEquals(Posture.TABLETOP, PostureRules.fromFeature(halfOpened = true, horizontalHinge = true))
    }

    @Test
    fun flatOrLikeABookCountsAsOpen() {
        assertEquals(Posture.FLAT, PostureRules.fromFeature(halfOpened = false, horizontalHinge = false))
        assertEquals(Posture.FLAT, PostureRules.fromFeature(halfOpened = false, horizontalHinge = true))
        // Half-open with the hinge upright: a book, read like the open phone.
        assertEquals(Posture.FLAT, PostureRules.fromFeature(halfOpened = true, horizontalHinge = false))
    }

    @Test
    fun theDisplaySizeKnowsOnlyFoldedOrOpen() {
        assertEquals(Posture.FOLDED, PostureRules.fromDisplay(unfolded = false))
        assertEquals(Posture.FLAT, PostureRules.fromDisplay(unfolded = true))
    }

    @Test
    fun aCallScreensReportWinsOverTheDisplay() {
        assertEquals(Posture.TABLETOP, PostureRules.effective(Posture.TABLETOP, displayUnfolded = true))
        assertEquals(Posture.FLAT, PostureRules.effective(Posture.FLAT, displayUnfolded = true))
        // Without a report (no screen visible, or no fold in its window): the display decides.
        assertEquals(Posture.FLAT, PostureRules.effective(null, displayUnfolded = true))
        assertEquals(Posture.FOLDED, PostureRules.effective(null, displayUnfolded = false))
    }

    @Test
    fun aTabletopHoldsAfterItsScreenStopsWhileTheDisplaySaysUnfolded() {
        assertTrue(PostureRules.holdsTabletop(Posture.TABLETOP, displayUnfolded = true))
        assertFalse(PostureRules.holdsTabletop(Posture.TABLETOP, displayUnfolded = false))
        assertFalse(PostureRules.holdsTabletop(Posture.FLAT, displayUnfolded = true))
        assertFalse(PostureRules.holdsTabletop(null, displayUnfolded = true))
        assertEquals(Posture.TABLETOP, PostureRules.effective(null, displayUnfolded = true, heldTabletop = true))
        assertEquals(Posture.FOLDED, PostureRules.effective(null, displayUnfolded = false, heldTabletop = true))
        // A new report outranks it.
        assertEquals(Posture.FLAT, PostureRules.effective(Posture.FLAT, displayUnfolded = true, heldTabletop = true))
    }
}
