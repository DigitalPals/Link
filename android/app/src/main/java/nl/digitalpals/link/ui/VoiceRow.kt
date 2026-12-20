package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.api.AssistantVoice
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.store.VoicesState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/*
 * Link › Assistant › Voice (contract 4.18): the chosen voice with a play button for its sample,
 * and a picker sheet when Link offers more than one.
 */

/** “Cedar · Dutch”: a voice's label and description. */
fun voiceLine(v: AssistantVoice): String = listOf(v.label, v.description).filter { it.isNotBlank() }.joinToString(" · ")

/**
 * The Voice row (the board's `.vrow`): the round play/stop button for the sample, the chosen
 * voice and its description, and the picker when there is a choice.
 */
@Composable
fun VoiceRow(shape: Shape, chosen: String, voices: VoicesState, onPlay: (String) -> Unit, onPick: (() -> Unit)?) {
    val v = voices.voice(chosen)
    SegItem(
        title = v?.label ?: if (chosen == ReceptionistRules.DEFAULT_VOICE) "The usual voice" else chosen,
        shape = shape,
        subtitle = v?.description?.takeIf { it.isNotBlank() },
        onClick = onPick,
        onClickLabel = "Choose the voice",
        leading = {
            if (voices.notFound) IconSquare(Icons.Filled.RecordVoiceOver, container = LinkTheme.ios.purple) else PlayButton(chosen, v?.label, voices, onPlay)
        },
        below = voices.message?.let { m ->
            {
                Text(m, style = IosType.footnote, color = LinkTheme.ios.red, modifier = Modifier.padding(top = 4.dp))
            }
        },
        trailing = if (onPick != null) ({ Chevron() }) else null,
    )
}

/** The round play/stop button (the board's `.play`): the tint on the fill; a spinner while the sample downloads. */
@Composable
fun PlayButton(id: String, label: String?, voices: VoicesState, onPlay: (String) -> Unit) {
    val tint = MaterialTheme.colorScheme.primary
    val playing = voices.playing == id
    val loading = voices.loading == id
    val name = label ?: "the voice"
    // The circle is 34 dp; it is touched anywhere in 48 dp.
    TouchTarget(interactive = { Modifier.clickable(interactionSource = it, indication = null, role = Role.Button) { onPlay(id) } }) { ripple ->
        Box(
            Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(LinkTheme.ios.fill)
                .then(ripple),
            contentAlignment = Alignment.Center,
        ) {
            when {
                loading -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = tint)
                playing -> Icon(Icons.Filled.Stop, contentDescription = "Stop $name", tint = tint, modifier = Modifier.size(20.dp))
                else -> Icon(Icons.Filled.PlayArrow, contentDescription = "Play $name", tint = tint, modifier = Modifier.size(22.dp))
            }
        }
    }
}

/** The picker: every voice Link offers, the chosen one with a blue check, each with its sample. */
@Composable
fun VoicePickerSheet(voices: VoicesState, chosen: String, onChoose: (String) -> Unit, onPlay: (String) -> Unit) {
    LinkSheet("Voice") {
        Text(
            "The assistant answers in this voice on both phones' calls.",
            style = IosType.subheadline,
            color = LinkTheme.ios.secondaryLabel,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 10.dp),
        )
        SegGroup(Modifier.selectableGroup()) {
            voices.voices.forEach { v ->
                val selected = v.id == chosen
                row { shape ->
                    SegItem(
                        title = v.label,
                        shape = shape,
                        subtitle = v.description.takeIf { it.isNotBlank() },
                        modifier = Modifier
                            .clip(shape)
                            .selectable(selected = selected, role = Role.RadioButton, onClick = { onChoose(v.id) }),
                        leading = { PlayButton(v.id, v.label, voices, onPlay) },
                        trailing = {
                            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                                if (selected) Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                            }
                        },
                    )
                }
            }
        }
        voices.message?.let { m ->
            Text(m, style = IosType.footnote, color = LinkTheme.ios.red, modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp))
        }
    }
}
