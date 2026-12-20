package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt

/**
 * A call screen half-folded on a table: [top] above the [hinge], [bottom] below it, nothing across
 * it. The hinge is in the window's coordinates, so the split follows where this layout sits in the
 * window. [top] keeps clear of the status bar and [bottom] of the navigation bar; each slot fills
 * its half.
 */
@Composable
fun TabletopSplit(
    hinge: Hinge,
    modifier: Modifier = Modifier,
    /** The bottom half's background, down under the navigation bar. */
    bottomColor: Color = Color.Unspecified,
    top: @Composable BoxScope.() -> Unit,
    bottom: @Composable BoxScope.() -> Unit,
) {
    var originY by remember { mutableFloatStateOf(0f) }
    Layout(
        contents = listOf(
            {
                Box(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
                    content = top,
                )
            },
            {
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(if (bottomColor.isSpecified) Modifier.background(bottomColor) else Modifier)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
                    content = bottom,
                )
            },
        ),
        modifier = modifier
            .fillMaxSize()
            .onPlaced { originY = it.positionInWindow().y },
    ) { (topSlot, bottomSlot), constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val hingeTop = (hinge.top.toPx() - originY).roundToInt().coerceIn(0, h)
        val hingeBottom = (hinge.bottom.toPx() - originY).roundToInt().coerceIn(hingeTop, h)
        val above = topSlot.map { it.measure(Constraints.fixed(w, hingeTop)) }
        val below = bottomSlot.map { it.measure(Constraints.fixed(w, h - hingeBottom)) }
        layout(w, h) {
            above.forEach { it.place(0, 0) }
            below.forEach { it.place(0, hingeBottom) }
        }
    }
}
