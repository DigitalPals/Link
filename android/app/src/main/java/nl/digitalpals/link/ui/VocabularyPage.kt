package nl.digitalpals.link.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RemoveCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.domain.VocabularyRules
import nl.digitalpals.link.store.VocabularyView
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/**
 * Link › Transcripts › Vocabulary (docs/transcripts.md, “Vocabulary”): the names and words Link
 * spells as written, shared by both phones and seen only at home. A field on top adds one; each
 * row's red minus takes it out. Away from home, on an older Link or out of reach it says so.
 */
@Composable
fun VocabularyPage(
    state: VocabularyView,
    onBack: (() -> Unit)?,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onTyping: () -> Unit = {},
) {
    Page(VocabularyRules.TITLE, onBack, modifier, actions = { AllPhonesPill() }, subtitle = SHARED_CHIP) {
        when (state.phase) {
            VocabularyView.Phase.CLOSED, VocabularyView.Phase.LOADING -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
            }
            VocabularyView.Phase.AWAY -> EmptyState(Icons.Rounded.Home, VocabularyRules.HOME_ONLY)
            VocabularyView.Phase.NOT_OFFERED -> EmptyState(Icons.Filled.Info, VocabularyRules.NOT_OFFERED, body = "Update the call service on the server to change it here.")
            VocabularyView.Phase.UNREACHABLE -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                EmptyState(Icons.Filled.CloudOff, VocabularyRules.CANT_REACH)
                PillButton("Try again", onRetry, icon = Icons.Rounded.Refresh)
            }
            VocabularyView.Phase.READY -> Terms(state, onAdd, onRemove, onTyping)
        }
    }
}

@Composable
private fun Terms(state: VocabularyView, onAdd: (String) -> Unit, onRemove: (String) -> Unit, onTyping: () -> Unit) {
    var draft by remember { mutableStateOf("") }
    val full = state.terms.size >= VocabularyRules.MAX_TERMS
    val ok = state.canChange && !full && VocabularyRules.check(draft) is VocabularyRules.Check.Ok
    fun add() {
        if (!ok) return
        onAdd(draft)
        draft = ""
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = Seg.Side, end = Seg.Side, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedTextField(
            value = draft,
            onValueChange = {
                // One line: a pasted line break ends the term.
                draft = it.replace('\n', ' ').take(VocabularyRules.MAX_LENGTH + 1)
                onTyping()
            },
            label = { Text(VocabularyRules.ADD_LABEL) },
            singleLine = true,
            enabled = state.canChange && !full,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { add() }),
            colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = LinkTheme.ios.separator),
            modifier = Modifier.weight(1f),
        )
        PillButton(VocabularyRules.ADD, ::add, icon = Icons.Rounded.Add, filled = true, enabled = ok, onClickLabel = VocabularyRules.ADD_TITLE)
    }
    val error = state.error ?: if (full) VocabularyRules.FULL else (VocabularyRules.check(draft) as? VocabularyRules.Check.Bad)?.why?.takeIf { draft.isNotEmpty() }
    if (error != null) {
        Text(
            error,
            style = IosType.footnote,
            color = LinkTheme.ios.red,
            modifier = Modifier
                .padding(start = Seg.Side + 16.dp, end = Seg.Side + 16.dp, top = 6.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    GroupLabel(
        if (state.terms.isEmpty()) VocabularyRules.TITLE else VocabularyRules.count(state.terms.size),
        aside = if (state.sending) "Saving…" else null,
    )
    if (state.terms.isEmpty()) {
        GroupFooter(VocabularyRules.EMPTY_LIST)
    } else {
        SegGroup {
            state.terms.forEach { term ->
                row { shape ->
                    SegItem(
                        title = term,
                        shape = shape,
                        trailing = {
                            IconButton(onClick = { onRemove(term) }, enabled = state.canChange) {
                                Icon(
                                    Icons.Rounded.RemoveCircle,
                                    contentDescription = VocabularyRules.removeLabel(term),
                                    tint = if (state.canChange) LinkTheme.ios.red else LinkTheme.ios.tertiaryLabel,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
    GroupFooter(VocabularyRules.ABOUT)
}
