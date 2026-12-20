package nl.digitalpals.link.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.DisplayFeature
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nl.digitalpals.link.domain.Posture
import nl.digitalpals.link.domain.PostureRules

/** Where the hinge runs across a tabletop window: its top and bottom edge, in dp from the window's top. */
@Immutable
data class Hinge(val top: Dp, val bottom: Dp)

/**
 * The fold in a call screen's window, from androidx.window: [posture] is null when the window has
 * no fold in it (the cover screen, a phone that doesn't fold, a window beside the hinge), and
 * [hinge] is where a horizontal hinge runs.
 */
@Immutable
data class WindowFold(val posture: Posture? = null, val hinge: Hinge? = null) {
    /** In the tabletop, the hinge the call screens split at: content above and below it, never across. */
    val tabletop: Hinge? get() = hinge?.takeIf { posture == Posture.TABLETOP }
}

/** The first folding feature among [features] as a [WindowFold]; its bounds are window pixels at [density]. */
fun windowFold(features: List<DisplayFeature>, density: Float): WindowFold {
    val fold = features.filterIsInstance<FoldingFeature>().firstOrNull() ?: return WindowFold()
    val horizontal = fold.orientation == FoldingFeature.Orientation.HORIZONTAL
    val posture = PostureRules.fromFeature(halfOpened = fold.state == FoldingFeature.State.HALF_OPENED, horizontalHinge = horizontal)
    val hinge = if (horizontal && density > 0f) Hinge((fold.bounds.top / density).dp, (fold.bounds.bottom / density).dp) else null
    return WindowFold(posture, hinge)
}

/**
 * Follows the fold in this activity's window while it is started (androidx.window reports only to
 * a visible activity): [onChange] gets each new [WindowFold], and an empty one once the activity
 * stops, so nothing stale is left behind.
 */
fun ComponentActivity.followFold(onChange: (WindowFold) -> Unit) {
    val activity = this
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity)
                    .map { windowFold(it.displayFeatures, activity.resources.displayMetrics.density) }
                    .distinctUntilChanged()
                    .collect { onChange(it) }
            } finally {
                onChange(WindowFold())
            }
        }
    }
}
