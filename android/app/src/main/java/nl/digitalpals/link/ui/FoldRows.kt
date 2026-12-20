package nl.digitalpals.link.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.TableRestaurant
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import nl.digitalpals.link.ui.theme.LinkTheme

/**
 * This phone › Fold › Speaker when half-folded (`AppPrefs.speakerWhenHalfFolded`): in a call,
 * standing the Fold half-folded on a table turns the speaker on, and the call screens split at
 * the fold. Not with a headset, and not once you picked an output yourself in that call.
 * A segment of the Fold group, drawn like Speaker when unfolded above it; the group's footer says
 * “Never with a headset.”
 */
@Composable
fun SpeakerWhenHalfFoldedRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit, shape: Shape = RectangleShape) {
    SegSwitch(
        title = "Speaker when half-folded",
        checked = checked,
        onChange = onCheckedChange,
        shape = shape,
        icon = Icons.Outlined.TableRestaurant,
        iconTint = LinkTheme.ios.orange,
    )
}
