package nl.digitalpals.link.ui

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowLayoutInfo

/**
 * Where the fold is, from the window's left edge, while the phone is unfolded with a vertical
 * fold ([FoldingFeature]); null without one (the unfolded list then ends at half the window).
 */
@Composable
fun rememberHingeX(activity: Activity): Dp? {
    val flow = remember(activity) { WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity) }
    val info: WindowLayoutInfo? by flow.collectAsStateWithLifecycle(initialValue = null)
    val fold = info?.displayFeatures
        ?.filterIsInstance<FoldingFeature>()
        ?.firstOrNull { it.orientation == FoldingFeature.Orientation.VERTICAL }
        ?: return null
    return with(LocalDensity.current) { fold.bounds.exactCenterX().toDp() }
}
