package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Spellcheck
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import nl.digitalpals.link.domain.VocabularyRules
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.outlined.HourglassTop
import androidx.compose.material.icons.outlined.SpeakerNotesOff
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.domain.CallbackRules
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.domain.TranscriptTurn
import nl.digitalpals.link.store.TranscriptView
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/** What the call's detail shows: plain values from [TranscriptView] and the history entry. */
@Immutable
data class TranscriptUiState(
    /** The contact's name or the number, as Recents shows it. */
    val title: String,
    /** “Today, 21:04 · talked 3 min”; null when the call is no longer in Recents. */
    val subtitle: String? = null,
    val phase: TranscriptView.Phase = TranscriptView.Phase.LOADING,
    val summary: String? = null,
    val turns: List<TranscriptTurn> = emptyList(),
    val refreshing: Boolean = false,
    /** A call the assistant answered: what came of it and its message, shown first (contract 4.16). */
    val assistant: AssistantDetail? = null,
    /** Link lets this transcript be corrected and its summary made again. */
    val editable: Boolean = false,
    /** Edit is on: every turn shows its pencil and opens the editor on a tap. */
    val editMode: Boolean = false,
    /** A new summary is being made (after a correction, or Update summary). */
    val summaryUpdating: Boolean = false,
    /** The caller's name from the phone's contacts, offered (in Edit) for the vocabulary; null: no offer. */
    val addCaller: String? = null,
    /** The vocabulary change for [addCaller] is on its way. */
    val addingCaller: Boolean = false,
    /** The summary offers Reminder and Calendar (and Call back with [callBack]); off on an older screen's tests. */
    val actions: Boolean = false,
    /**
     * The call's one call-back suggestion ([nl.digitalpals.link.domain.CallbackRules]): the
     * summary's and the message's Call back both ask about this number before Link dials it.
     */
    val callBack: CallbackRules.Callback? = null,
) {
    /** Never the summary or the text: they are private. */
    override fun toString(): String = "TranscriptUiState($phase, ${turns.size} turns, assistant=${assistant != null}, editMode=$editMode)"
}

/** The summary's actions (Link AI): each opens its confirmation; nothing leaves the app before it. */
class SummaryActionCallbacks(
    /** Call back, from the summary or the assistant's message: asks about [TranscriptUiState.callBack] first. */
    val onCallBack: () -> Unit = {},
    /** With the summary shown, for the notes when the owner chooses to add it. */
    val onReminder: (String) -> Unit = {},
    val onEvent: (String) -> Unit = {},
)

/** What the detail can change, when [TranscriptUiState.editable]. */
class TranscriptEditActions(
    /** Edit and Done in the Conversation header. */
    val onEditMode: (Boolean) -> Unit = {},
    /** A turn's correction: opens the editor for segment [Int]. */
    val onCorrect: (Int) -> Unit = {},
    val onUpdateSummary: () -> Unit = {},
    val onAddCaller: () -> Unit = {},
)

/** The assistant's part of a call's detail, from its history entry. */
@Immutable
data class AssistantDetail(
    /** “The assistant took a message”, “The assistant put the call through”, … */
    val title: String,
    /** It took a message: the card then offers Call back. */
    val message: Boolean = false,
    val urgent: Boolean = false,
    val name: String? = null,
    val reason: String? = null,
    /** The call-back number as the caller gave it (digits, a leading `+`). */
    val callbackNumber: String? = null,
    /** “06 1234 5678”. */
    val callbackDisplay: String? = null,
    /** Why Link won't call [callbackNumber] (“Emergency numbers can't be called from Link.”); null when it may. */
    val callbackRefused: String? = null,
) {
    /** Never the name, the reason or the number. */
    override fun toString(): String = "AssistantDetail($title, urgent=$urgent)"
}

/**
 * The call's detail (docs/transcripts.md, “In the apps”): the summary first, then the
 * conversation, the owner's turns on the right and the other party's on the left, each with its
 * time from the start of the call. Pending, failed, not found and no answer each say so.
 */
@Composable
fun TranscriptScreen(
    state: TranscriptUiState,
    modifier: Modifier = Modifier,
    /** Cover: the back arrow. */
    onBack: (() -> Unit)? = null,
    /** Unfolded: the keypad button that brings the keypad back. */
    onKeypad: (() -> Unit)? = null,
    onRetry: () -> Unit = {},
    onCopy: (String) -> Unit = {},
    onShare: (String) -> Unit = {},
    edits: TranscriptEditActions = TranscriptEditActions(),
    /** The summary's actions; each opens its confirmation first. */
    actions: SummaryActionCallbacks = SummaryActionCallbacks(),
) {
    Column(modifier.fillMaxSize()) {
        NavRow(
            onBack = onBack,
            leading = if (onBack == null && onKeypad != null) ({ GlassIconButton(Icons.Rounded.Dialpad, "Keypad", onKeypad) }) else null,
        )
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = Kit.TextSide, end = 16.dp, bottom = 8.dp),
        ) {
            Text(
                state.title,
                style = IosType.title1.copy(fontWeight = FontWeight.Bold),
                color = LinkTheme.ios.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            state.subtitle?.let {
                Text(it, style = IosType.subheadline, color = LinkTheme.ios.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (state.refreshing) {
            LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = "Loading" })
        }
        if (state.phase == TranscriptView.Phase.READY) {
            Conversation(state, onCopy, onShare, edits, actions)
            return@Column
        }
        // Not ready: the assistant's message still shows first, then why there's no conversation.
        state.assistant?.let { AssistantCard(it, state.callBack, actions.onCallBack) }
        when (state.phase) {
            TranscriptView.Phase.READY -> Unit
            TranscriptView.Phase.CLOSED, TranscriptView.Phase.LOADING -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading the transcript" })
            }
            TranscriptView.Phase.PENDING -> EmptyState(Icons.Outlined.HourglassTop, TranscriptRules.PENDING, body = TranscriptRules.PENDING_LINE)
            TranscriptView.Phase.FAILED -> EmptyState(Icons.Outlined.SpeakerNotesOff, TranscriptRules.FAILED, body = TranscriptRules.FAILED_LINE)
            TranscriptView.Phase.NOT_FOUND -> EmptyState(Icons.Outlined.SpeakerNotesOff, TranscriptRules.NOT_FOUND, body = TranscriptRules.NOT_FOUND_LINE)
            TranscriptView.Phase.UNREACHABLE, TranscriptView.Phase.PAUSED -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                val paused = state.phase == TranscriptView.Phase.PAUSED
                EmptyState(if (paused) Icons.Filled.PauseCircle else Icons.Filled.CloudOff, if (paused) TranscriptRules.PAUSED else TranscriptRules.CANT_REACH)
                PillButton(TranscriptRules.TRY_AGAIN, onRetry, icon = Icons.Rounded.Refresh)
            }
        }
    }
}

@Composable
private fun Conversation(
    state: TranscriptUiState,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    edits: TranscriptEditActions,
    actions: SummaryActionCallbacks,
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp)) {
        val assistant = state.assistant
        if (assistant != null) {
            item(key = "assistant") { AssistantCard(assistant, state.callBack, actions.onCallBack) }
        }
        val summary = state.summary
        if (summary != null || state.summaryUpdating || state.editable) {
            item(key = "summary") {
                CallSummary(
                    summary = summary,
                    updating = state.summaryUpdating,
                    onCopy = onCopy,
                    onShare = onShare,
                    onUpdate = if (state.editable) edits.onUpdateSummary else null,
                    actions = if (state.actions) ({ s ->
                        SummaryActions(
                            canCallBack = state.callBack != null,
                            onCallBack = actions.onCallBack,
                            onReminder = { actions.onReminder(s) },
                            onEvent = { actions.onEvent(s) },
                        )
                    }) else null,
                    modifier = Modifier.padding(top = if (assistant != null) 12.dp else 0.dp),
                )
            }
        }
        val editMode = state.editable && state.editMode
        item(key = "conversation") {
            GroupLabel(
                TranscriptRules.CONVERSATION,
                action = if (!state.editable || state.turns.isEmpty()) null else if (editMode) TranscriptRules.EDIT_DONE else TranscriptRules.EDIT,
                onAction = { edits.onEditMode(!editMode) },
            )
        }
        if (editMode) {
            item(key = "hint") {
                Text(
                    TranscriptRules.EDIT_HINT,
                    style = IosType.subheadline,
                    color = LinkTheme.ios.secondaryLabel,
                    modifier = Modifier.padding(start = Kit.TextSide, end = 16.dp, bottom = 4.dp),
                )
            }
            state.addCaller?.let { name ->
                item(key = "addCaller") { AddCallerRow(name, state.addingCaller, edits.onAddCaller) }
            }
        }
        if (state.turns.isEmpty()) {
            item(key = "silent") {
                Text(
                    TranscriptRules.NO_SPEECH,
                    style = IosType.subheadline,
                    color = LinkTheme.ios.secondaryLabel,
                    modifier = Modifier.padding(horizontal = Kit.TextSide, vertical = 8.dp),
                )
            }
        }
        itemsIndexed(state.turns, key = { i, _ -> "t$i" }) { i, turn ->
            // A name only where the speaker changes, as in a chat.
            val first = i == 0 || state.turns[i - 1].who != turn.who
            Turn(turn, showName = first, editMode = editMode, onCorrect = if (state.editable) ({ edits.onCorrect(i) }) else null)
        }
    }
}

/**
 * The call's summary in the summary card (the board's `.sumc`), with Copy and Share, and Update
 * summary where the transcript can change ([onUpdate]). While a new one is made it says so; the
 * one before stays, dimmed, until it comes.
 */
@Composable
private fun CallSummary(
    summary: String?,
    updating: Boolean,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    onUpdate: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** The actions under the summary, for its text; null: none. */
    actions: (@Composable (String) -> Unit)? = null,
) {
    SummaryCard(TranscriptRules.SUMMARY, modifier) {
        if (updating) {
            Row(
                Modifier
                    .padding(top = 8.dp)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = sparkleColor())
                Text(TranscriptRules.UPDATING_SUMMARY, style = IosType.subheadline, color = LinkTheme.ios.secondaryLabel)
            }
        }
        if (summary != null) {
            SelectionContainer {
                Text(
                    summary,
                    style = IosType.body,
                    color = if (updating) LinkTheme.ios.secondaryLabel else LinkTheme.ios.label,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        if (summary != null || (onUpdate != null && !updating)) {
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                if (onUpdate != null && !updating) TintLink(TranscriptRules.UPDATE_SUMMARY, onUpdate, icon = Icons.Rounded.AutoAwesome)
                if (summary != null && !updating) {
                    TintLink(TranscriptRules.COPY, { onCopy(summary) }, icon = Icons.Rounded.ContentCopy)
                    TintLink(TranscriptRules.SHARE, { onShare(summary) }, icon = Icons.Rounded.Share)
                }
            }
        }
        if (summary != null && !updating) actions?.invoke(summary)
    }
}

/** In Edit, for a caller in the phone's contacts: add that one name to the vocabulary, on a tap. */
@Composable
private fun AddCallerRow(name: String, adding: Boolean, onAdd: () -> Unit) {
    SegGroup(Modifier.padding(top = 4.dp, bottom = 4.dp)) {
        row { shape ->
            SegItem(
                title = VocabularyRules.addCaller(name),
                shape = shape,
                subtitle = VocabularyRules.ADD_CALLER_LINE,
                icon = Icons.Rounded.Spellcheck,
                iconTint = MaterialTheme.colorScheme.primary,
                onClick = if (adding) null else onAdd,
                onClickLabel = VocabularyRules.ADD,
                trailing = {
                    if (adding) {
                        CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = "Adding" }, strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.AddCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
                    }
                },
            )
        }
    }
}

/**
 * What the assistant did on the call, in the summary card: the message (who, what about, the
 * number the caller gave, urgent in red) or what came of it instead. A message's blue Call back
 * asks about the call's one suggestion ([callBack]) first, as the summary's does; when that is the
 * caller's number instead of the message's, the button names it and says where it came from.
 */
@Composable
private fun AssistantCard(a: AssistantDetail, callBack: CallbackRules.Callback?, onCallBack: () -> Unit) {
    val ios = LinkTheme.ios
    SummaryCard(
        a.title,
        trailing = if (a.urgent) {
            {
                Text(
                    ReceptionistRules.URGENT,
                    style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(ios.red)
                        .padding(horizontal = 9.dp, vertical = 2.dp),
                )
            }
        } else {
            null
        },
    ) {
        a.name?.let { MessageField(ReceptionistRules.NAME, it) }
        a.reason?.let { MessageField(ReceptionistRules.REASON, it) }
        a.callbackDisplay?.let { MessageField(ReceptionistRules.CALL_BACK_ON, it, note = a.callbackRefused) }
        // Only a message offers it here; a put-through or failed call has the summary's.
        if (callBack != null && a.message) {
            val fallsBack = CallbackRules.fallsBack(a.callbackNumber, callBack)
            PillButton(
                if (fallsBack) CallbackRules.fallbackAction(PhoneFormat.display(callBack.number)) else ReceptionistRules.CALL_BACK,
                onCallBack,
                Modifier.padding(top = 12.dp),
                icon = Icons.Rounded.Call,
                filled = true,
            )
            if (fallsBack) {
                Text(CallbackRules.FALLBACK_NOTE, style = IosType.footnote, color = ios.secondaryLabel, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

@Composable
private fun MessageField(label: String, value: String, note: String? = null) {
    Column(Modifier.padding(top = 10.dp).semantics(mergeDescendants = true) {}) {
        Text(label, style = IosType.footnote, color = LinkTheme.ios.secondaryLabel)
        SelectionContainer { Text(value, style = IosType.body, color = LinkTheme.ios.label) }
        note?.let { Text(it, style = IosType.footnote, color = LinkTheme.ios.secondaryLabel) }
    }
}

/**
 * One turn as a chat bubble (the board's `.bub`): our side (the owner and the assistant) on the
 * right in blue, the caller on the left in grey; the name and time over it where the speaker
 * changes.
 */
@Composable
private fun Turn(turn: TranscriptTurn, showName: Boolean, editMode: Boolean, onCorrect: (() -> Unit)?) {
    val mine = turn.who != TranscriptRules.Who.REMOTE
    val label = TranscriptRules.editLabel(turn)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = if (mine) 56.dp else Seg.Side, end = if (mine) Seg.Side else 56.dp, top = if (showName) 10.dp else 3.dp),
        horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
    ) {
        Text(
            if (showName) "${turn.name} · ${turn.time}" else turn.time,
            style = IosType.caption.tabular(),
            color = LinkTheme.ios.secondaryLabel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
        if (editMode && onCorrect != null) {
            // Edit: the whole bubble is the button, with a pencil beside it (48 dp to touch).
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(role = Role.Button, onClickLabel = TranscriptRules.EDIT_ACTION, onClick = onCorrect)
                    .semantics(mergeDescendants = true) { contentDescription = "$label: ${turn.text}" },
            ) {
                if (mine) EditMark()
                ChatBubble(mine, Modifier.weight(1f, fill = false)) { Text(turn.text, style = IosType.body, color = bubbleTextColor(mine)) }
                if (!mine) EditMark()
            }
        } else {
            ChatBubble(
                mine,
                Modifier.semantics(mergeDescendants = true) {
                    // Without Edit on, TalkBack still offers Correct on every turn.
                    if (onCorrect != null) customActions = listOf(CustomAccessibilityAction(label) { onCorrect(); true })
                },
            ) {
                SelectionContainer { Text(turn.text, style = IosType.body, color = bubbleTextColor(mine)) }
            }
        }
    }
}

/** The pencil beside a turn in Edit. */
@Composable
private fun EditMark() {
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = if (LinkTheme.ios.dark) 0.22f else 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Edit, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(17.dp))
        }
    }
}

/**
 * The editor for one turn (drawn inside an OverlayHost): who said it and when, the words in a
 * field to correct, and Remember a spelling: off by default, and when on a short field with the
 * words that changed, for the owner to keep or trim to the name. Save stays until Link answers.
 */
@Composable
fun TranscriptEditDialog(
    turn: TranscriptTurn,
    sending: Boolean,
    error: String?,
    onCancel: () -> Unit,
    onSave: (text: String, remember: String?) -> Unit,
) {
    var text by remember(turn.time, turn.text) { mutableStateOf(turn.text) }
    var keep by remember(turn.time, turn.text) { mutableStateOf(false) }
    var spelling by remember(turn.time, turn.text) { mutableStateOf("") }
    // The suggestion follows the words until the owner types a spelling of his own.
    var spellingTyped by remember(turn.time, turn.text) { mutableStateOf(false) }
    val suggested = remember(turn.text, text) { VocabularyRules.suggestSpelling(turn.text, text).orEmpty() }
    val shownSpelling = if (spellingTyped) spelling else suggested
    val spellingCheck = if (keep) VocabularyRules.checkSpelling(shownSpelling) else null
    val spellingError = (spellingCheck as? VocabularyRules.Check.Bad)?.why?.takeIf { shownSpelling.isNotEmpty() }
    val ok = !sending && text.isNotBlank() && (spellingCheck == null || spellingCheck is VocabularyRules.Check.Ok) &&
        (text.trim() != turn.text || keep)
    fun save() {
        if (ok) onSave(text, if (keep) shownSpelling else null)
    }
    LinkDialog(
        title = TranscriptRules.EDIT_TITLE,
        centered = false,
        actions = {
            AlertButton(TranscriptRules.CANCEL, onCancel, enabled = !sending)
            AlertButton(if (sending) "Saving…" else TranscriptRules.SAVE, ::save, enabled = ok, emphasized = true)
        },
    ) {
        Text("${turn.name} · ${turn.time}", style = IosType.footnote.tabular(), color = LinkTheme.ios.secondaryLabel)
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text(TranscriptRules.EDIT_FIELD) },
            enabled = !sending,
            minLines = 2,
            maxLines = 6,
            isError = text.isBlank(),
            supportingText = if (text.isBlank()) ({ Text(TranscriptRules.EDIT_EMPTY) }) else null,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        )
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 12.dp)
                .clip(RoundedCornerShape(12.dp))
                .toggleable(value = keep, enabled = !sending, role = Role.Switch, onValueChange = { keep = it })
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(TranscriptRules.REMEMBER, style = IosType.body, color = LinkTheme.ios.label)
                Text(TranscriptRules.REMEMBER_LINE, style = IosType.footnote, color = LinkTheme.ios.secondaryLabel)
            }
            LinkSwitch(keep)
        }
        if (keep) {
            OutlinedTextField(
                value = shownSpelling,
                onValueChange = {
                    spellingTyped = true
                    spelling = it
                },
                label = { Text(TranscriptRules.REMEMBER_FIELD) },
                enabled = !sending,
                singleLine = true,
                isError = spellingError != null,
                supportingText = spellingError?.let { e -> { Text(e) } },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { save() }),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            )
        }
        if (error != null) {
            Text(
                error,
                style = IosType.footnote,
                color = LinkTheme.ios.red,
                modifier = Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
