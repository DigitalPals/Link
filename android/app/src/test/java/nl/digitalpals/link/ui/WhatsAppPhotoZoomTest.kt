package nl.digitalpals.link.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Test

class WhatsAppPhotoZoomTest {
    private val screen = IntSize(400, 800)

    @Test
    fun aPinchKeepsTheTouchedPointInPlaceAndZoomingOutRecenters() {
        val focus = Offset(100f, 500f)
        val moved = photoOffset(screen, screen, 1f, 2f, Offset.Zero, focus, Offset.Zero)
        assertEquals(Offset(100f, -100f), moved)
        assertEquals(Offset.Zero, photoOffset(screen, screen, 2f, 1f, moved, focus, Offset.Zero))
    }

    @Test
    fun dragStopsAtThePhotoEdgesAndLeavesTheShortSideCentered() {
        val wide = IntSize(2000, 1000)
        val center = Offset(200f, 400f)
        val drag = Offset(900f, -900f)
        val moved = photoOffset(screen, wide, 2f, 2f, Offset.Zero, center, drag)
        assertEquals(200f, moved.x, 0.01f)
        assertEquals(0f, moved.y, 0.01f)
        val zoomed = photoOffset(screen, wide, 2f, 6f, moved, center, drag)
        assertEquals(Offset(1000f, -200f), zoomed)
    }
}
