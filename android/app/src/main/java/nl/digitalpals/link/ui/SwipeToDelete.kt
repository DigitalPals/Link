package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import nl.digitalpals.link.ui.theme.IosDark
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/**
 * A list row that deletes when swiped from the end to the start: a red background
 * with a bin shows under it as it moves. [onDelete] hides the row (and offers Undo);
 * a row that stays in the list after it springs back. TalkBack gets a Delete action.
 */
@Composable
fun SwipeToDelete(
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    state: SwipeToDismissBoxState = rememberSwipeToDismissBoxState(),
    /** A row of a segmented group: the red stays inside its rounded shape. */
    shape: Shape = RectangleShape,
    /** What shows where the row isn't (opaque, so the red shows only where the row has moved away). */
    color: Color = MaterialTheme.colorScheme.surface,
    /** Where the hairline over a following row starts: past the avatar. */
    separatorInset: Dp = 68.dp,
    content: @Composable () -> Unit,
) {
    val delete by rememberUpdatedState(onDelete)
    LaunchedEffect(state.currentValue) {
        if (state.currentValue != SwipeToDismissBoxValue.Settled) {
            // Normally the row is gone by now; if it is still shown, it comes back.
            delay(SPRING_BACK_MS)
            state.reset()
        }
    }
    SwipeToDismissBox(
        state = state,
        backgroundContent = { DeleteBackground(state) },
        modifier = modifier.clip(shape).semantics {
            customActions = listOf(CustomAccessibilityAction("Delete") { delete(); true })
        },
        enableDismissFromStartToEnd = false,
        enableDismissFromEndToStart = true,
        onDismiss = { value -> if (value == SwipeToDismissBoxValue.EndToStart) delete() },
    ) {
        // Opaque, so the red shows only where the row has moved away. A row under another in its
        // group gets the inset hairline (design B), past the avatar.
        Box(Modifier.fillMaxWidth().background(color).rowSeparator(shape, LinkTheme.ios.separator, inset = separatorInset)) { content() }
    }
}

private const val SPRING_BACK_MS = 600L

@Composable
private fun DeleteBackground(state: SwipeToDismissBoxState) {
    if (state.dismissDirection != SwipeToDismissBoxValue.EndToStart) return
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxSize()
            .background(colors.error)
            .padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = colors.onError)
    }
}

/** The Undo snackbar's content: “2 calls deleted”, and what Undo does. */
@Immutable
data class UndoBar(val text: String, val onUndo: () -> Unit)

/** The Undo snackbar over the bottom of the screen: a dark capsule with a blue Undo (design B). */
@Composable
fun UndoSnackbar(bar: UndoBar, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.BottomCenter) {
        Snackbar(
            modifier = Modifier.widthIn(max = 560.dp).semantics { liveRegion = LiveRegionMode.Polite },
            shape = RoundedCornerShape(22.dp),
            containerColor = if (LinkTheme.ios.dark) Color(0xFF3A3A3C) else Color(0xFF1C1C1E),
            contentColor = Color.White,
            action = { TextButton(onClick = bar.onUndo) { Text("Undo", color = IosDark.tint) } },
        ) { Text(bar.text, style = IosType.subheadline) }
    }
}
