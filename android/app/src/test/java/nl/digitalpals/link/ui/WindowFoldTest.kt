package nl.digitalpals.link.ui

import android.app.Application
import android.graphics.Rect
import androidx.compose.ui.unit.dp
import androidx.window.layout.DisplayFeature
import androidx.window.layout.FoldingFeature
import nl.digitalpals.link.domain.Posture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** androidx.window's folding feature as the call screens use it: the posture, and where a tabletop splits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WindowFoldTest {
    private class Fold(
        override val state: FoldingFeature.State,
        override val orientation: FoldingFeature.Orientation,
        override val bounds: Rect,
    ) : FoldingFeature {
        override val isSeparating: Boolean get() = state == FoldingFeature.State.HALF_OPENED
        override val occlusionType: FoldingFeature.OcclusionType get() = FoldingFeature.OcclusionType.NONE
    }

    private class NotAFold(override val bounds: Rect) : DisplayFeature

    @Test
    fun halfOpenWithAHorizontalHingeSplitsAtTheHinge() {
        val fold = windowFold(listOf(Fold(FoldingFeature.State.HALF_OPENED, FoldingFeature.Orientation.HORIZONTAL, Rect(0, 1100, 2400, 1120))), density = 2.5f)
        assertEquals(Posture.TABLETOP, fold.posture)
        assertEquals(Hinge(440.dp, 448.dp), fold.tabletop)
    }

    @Test
    fun flatOrABookDoesNotSplit() {
        val flat = windowFold(listOf(Fold(FoldingFeature.State.FLAT, FoldingFeature.Orientation.HORIZONTAL, Rect(0, 1100, 2400, 1100))), density = 2.5f)
        assertEquals(Posture.FLAT, flat.posture)
        assertNull(flat.tabletop)
        val book = windowFold(listOf(Fold(FoldingFeature.State.HALF_OPENED, FoldingFeature.Orientation.VERTICAL, Rect(1100, 0, 1100, 2400))), density = 2.5f)
        assertEquals(Posture.FLAT, book.posture)
        assertNull(book.hinge)
    }

    @Test
    fun noFoldInTheWindowReportsNothing() {
        assertEquals(WindowFold(), windowFold(emptyList(), density = 2.5f))
        assertEquals(WindowFold(), windowFold(listOf(NotAFold(Rect(0, 0, 10, 10))), density = 2.5f))
        assertNull(WindowFold().posture)
    }
}
