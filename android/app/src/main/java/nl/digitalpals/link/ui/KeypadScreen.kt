package nl.digitalpals.link.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Voicemail
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.domain.DialingProfile
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.domain.NumberCheck
import nl.digitalpals.link.domain.NumberRefusal
import nl.digitalpals.link.domain.NumberRules
import nl.digitalpals.link.domain.PersonRow
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

@Immutable
data class KeypadState(
    /** What was typed or pasted: digits, `+`, `*`, `#`. */
    val input: String = "",
    val status: LineStatus = LineStatus.READY,
    /** The refusal from the last press of the call button, until the number changes. */
    val refusal: String? = null,
    /** “Later” on the permissions step: remind until the three needed permissions are in place. */
    val permissionsMissing: Boolean = false,
    /** The contact for the typed number, from this phone's address book. */
    val contactName: String? = null,
    /** The number's label in the address book (“Mobile”). */
    val contactLabel: String? = null,
    /** From 2 digits, up to 3 matches: favourites, contacts, then numbers from Recents and Messages. */
    val suggestions: List<PersonRow> = emptyList(),
    /** The typed number is a favourite: the Favourite chip's star is filled. */
    val favourite: Boolean = false,
    /** Favourites can be changed now (the Link server is reachable). */
    val canStar: Boolean = true,
    /** Quiet hours apply now (Link's word): their mark shows next to the line chip. */
    val quietHours: Boolean = false,
    /**
     * Transcribe the next call (contract 4.14): starts from the setting, null hides
     * the chip (the server has no transcripts, or the settings say nothing yet).
     */
    val transcribe: Boolean? = null,
)

/**
 * Text shown under a number the pilot allows: “Landline · calls out on your
 * mobile number”, “Voicemail” for 1233, or for a contact's number its name and
 * label instead (“Anna de Vries · Mobile”). The contact only for a number the
 * rules allow (a saved 084 number doesn't “call out”), as on the iPhone.
 */
fun keypadKindLine(input: String, contactName: String? = null, contactLabel: String? = null): String? {
    if (input.isEmpty()) return null
    val check = NumberRules.normalizeOutbound(input)
    if (check == NumberCheck.Allowed(NumberRules.VOICEMAIL)) return "${PhoneFormat.VOICEMAIL_NAME} · calls out on your mobile number"
    if (contactName != null && check is NumberCheck.Allowed) return listOfNotNull(contactName, contactLabel?.takeIf { it.isNotBlank() }).joinToString(" · ")
    val kind = PhoneFormat.kindLabel(input)
    return when {
        kind != null -> "$kind · calls out on your mobile number"
        check is NumberCheck.Allowed -> "Calls out on your mobile number"
        else -> null
    }
}

/** The number the chips act on: a complete number Link may call (not voicemail), else null. */
fun keypadChipsNumber(input: String): String? =
    (NumberRules.normalizeOutbound(input) as? NumberCheck.Allowed)?.e164?.takeIf { it != NumberRules.VOICEMAIL }

/**
 * The keypad (board 4): the status chip, suggestions while typing, the number as
 * typed with the live number check, and for a complete number the Message, Add
 * contact and Favourite chips. A long press above the keys offers Paste
 * ([onPaste] reads the clipboard; see PasteNumber).
 */
@Composable
fun KeypadScreen(
    state: KeypadState,
    onKey: (Char) -> Unit,
    onBackspace: () -> Unit,
    onClear: () -> Unit,
    onCall: () -> Unit,
    onUsePhoneApp: () -> Unit,
    modifier: Modifier = Modifier,
    onPaste: () -> Unit = {},
    onFixPermissions: () -> Unit = {},
    topGap: Dp = 92.dp,
    /** Opens the contact picker (the slot left of the call button); null hides the button. */
    onContacts: (() -> Unit)? = null,
    /** A long press on 1. */
    onVoicemail: (() -> Unit)? = null,
    /** A suggestion's row: fills its number in. */
    onSuggestion: (PersonRow) -> Unit = {},
    /** A suggestion's phone button. */
    onCallSuggestion: (PersonRow) -> Unit = {},
    /** The chips under a complete number; null hides them. */
    onMessage: (() -> Unit)? = null,
    onAddContact: (() -> Unit)? = null,
    onFavourite: (() -> Unit)? = null,
    /** The quiet hours mark: opens their screen. */
    onQuietHours: (() -> Unit)? = null,
    /** The Transcribe chip: this call only, the setting stays. */
    onTranscribe: (Boolean) -> Unit = {},
) {
    val voicemail = onVoicemail?.takeIf { DialingProfile.current.hasVoicemailShortcut }
    val live = NumberRules.liveRefusal(state.input)
    val formatted = PhoneFormat.format(state.input)
    val suggesting = state.suggestions.isNotEmpty() && live == null && state.refusal == null
    var pasteMenu by remember { mutableStateOf(false) }
    val showPaste = { pasteMenu = true }
    val card = live != null || state.refusal != null
    val bannerShown = state.status == LineStatus.PAUSED || state.status == LineStatus.PIN_MISMATCH || state.permissionsMissing
    // The keys follow the window's height (PadLayout): on the Fold's short cover screen they
    // shrink so the call row stays above the tabs. Only very large text scrolls the keypad.
    BoxWithConstraints(modifier.fillMaxSize()) {
        val viewport = maxHeight
        val short = viewport < SHORT_KEYPAD
        val side = Modifier.padding(horizontal = 24.dp)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            PadLayout(
                viewport = viewport,
                modifier = Modifier.fillMaxWidth(),
                topGap = if (card || bannerShown) topGap * 0.55f else topGap,
                minTopGap = if (short) 4.dp else 8.dp,
                minPadGap = if (short) 8.dp else 16.dp,
                flexibleGap = if (short) 8.dp else 18.dp,
                // A long press anywhere above the keys (the number, the space around it) offers Paste.
                background = {
                    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onLongPress = { showPaste() }) })
                },
                header = {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        // Transcribe's 32 dp pill sits in a 48 dp touch box: 8 dp less above keeps the chips where they were.
                        Spacer(Modifier.height((if (short) 8.dp else 14.dp) - if (state.transcribe != null) 8.dp else 0.dp))
                        if (state.quietHours || state.transcribe != null) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                                modifier = side,
                            ) {
                                StatusChip(state.status)
                                if (state.quietHours) QuietHoursChip(onQuietHours)
                                state.transcribe?.let { on -> TranscribeChip(on, onTranscribe) }
                            }
                        } else {
                            StatusChip(state.status)
                        }
                        if (state.status == LineStatus.PIN_MISMATCH) {
                            ToneCard(CardTone.ERROR, side.padding(top = 16.dp).widthIn(max = 480.dp)) {
                                BannerText(Icons.Filled.ErrorOutline, "Server key changed.", "Open Settings to check the connection, or sign out and enroll again.")
                            }
                        }
                        if (state.status == LineStatus.PAUSED) {
                            ToneCard(CardTone.WARN, side.padding(top = 16.dp).widthIn(max = 480.dp)) {
                                BannerText(Icons.Filled.PauseCircle, null, "This phone is paused on the server and won't ring.")
                            }
                        }
                        if (state.permissionsMissing) {
                            ToneCard(CardTone.HIGH, side.padding(top = 12.dp).widthIn(max = 480.dp), padding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.weight(1f)) {
                                        BannerText(Icons.Filled.NotificationsOff, null, "Link can't ring properly until it has the permissions it needs.")
                                    }
                                    TextButton(onClick = onFixPermissions) { Text("Allow") }
                                }
                            }
                        }
                    }
                },
                flexible = if (suggesting) {
                    {
                        // As many suggestions as fit above the keys; the rest scroll.
                        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState())) {
                            state.suggestions.forEachIndexed { i, row ->
                                Box(Modifier.groupRow(segShape(i, state.suggestions.size))) {
                                    PersonRowItem(
                                        row = row,
                                        onClick = { onSuggestion(row) },
                                        onCall = { onCallSuggestion(row) },
                                        onClickLabel = "Use this number",
                                    )
                                }
                            }
                        }
                    }
                } else {
                    null
                },
                body = {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(side) {
                            NumberDisplay(formatted, showPaste)
                            DropdownMenu(expanded = pasteMenu, onDismissRequest = { pasteMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Paste") },
                                    leadingIcon = { Icon(Icons.Filled.ContentPaste, contentDescription = null) },
                                    onClick = {
                                        pasteMenu = false
                                        onPaste()
                                    },
                                )
                            }
                        }
                        KeypadBelowNumber(state, live, formatted, suggesting, side, onUsePhoneApp, voicemail, onMessage, onAddContact, onFavourite)
                    }
                },
                pad = { FittedRoundPad(onKey = onKey, onVoicemail = voicemail, modifier = Modifier.widthIn(max = PAD_WIDTH).fillMaxWidth()) },
                footer = {
                    val tight = short || suggesting
                    // The call row lines up with the key columns: contacts, Call under 0, Delete.
                    Row(
                        Modifier
                            .widthIn(max = PAD_WIDTH)
                            .fillMaxWidth()
                            .padding(top = if (tight) 10.dp else 16.dp, bottom = if (tight) 10.dp else 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            if (onContacts != null) {
                                IconButton(onClick = onContacts, modifier = Modifier.size(56.dp)) {
                                    Icon(Icons.Rounded.AccountCircle, contentDescription = "Pick a contact", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
                                }
                            }
                        }
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            RoundDialButton(
                                onClick = onCall,
                                contentDescription = if (formatted.isEmpty()) "Call" else "Call $formatted",
                                enabled = state.input.isNotEmpty() && live == null,
                            )
                        }
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            if (state.input.isNotEmpty()) BackspaceButton(onBackspace, onClear)
                        }
                    }
                },
            )
        }
    }
}

/** The keypad's width (iOS's): three round keys a row, the call row under them. */
private val PAD_WIDTH = 320.dp

private val PAD_KEYS = listOf(
    '1' to "", '2' to "ABC", '3' to "DEF",
    '4' to "GHI", '5' to "JKL", '6' to "MNO",
    '7' to "PQRS", '8' to "TUV", '9' to "WXYZ",
    '*' to "", '0' to "+", '#' to "",
)

/** The round keypad as tall as its slot allows (see [PadLayout] and [DialPadMetrics]). */
@Composable
private fun FittedRoundPad(onKey: (Char) -> Unit, onVoicemail: (() -> Unit)?, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val key = if (constraints.hasBoundedHeight) DialPadMetrics.keyFor(maxHeight) else DialPadMetrics.MAX_KEY
        RoundDialPad(onKey, onVoicemail, key)
    }
}

/**
 * The iOS keypad (design B): round keys in a light fill, the digit with its letters under it. A
 * long press on 0 types “+”; with [onVoicemail], a long press on 1 calls voicemail.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoundDialPad(onKey: (Char) -> Unit, onVoicemail: (() -> Unit)?, key: Dp) {
    val view = LocalView.current
    val ios = LinkTheme.ios
    // Smaller digits on short keys; the letters go only when even those don't fit (large text).
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val small = key < 64.dp * fontScale
    val letters = key >= 46.dp * fontScale
    Column(verticalArrangement = Arrangement.spacedBy(DialPadMetrics.gap(key))) {
        PAD_KEYS.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.forEach { (digit, sub) ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier
                                .size(key)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .combinedClickable(
                                    onClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                        onKey(digit)
                                    },
                                    onLongClick = when {
                                        digit == '0' -> {
                                            {
                                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                                onKey('+')
                                            }
                                        }
                                        digit == '1' && onVoicemail != null -> {
                                            {
                                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                                onVoicemail()
                                            }
                                        }
                                        else -> null
                                    },
                                    onLongClickLabel = when {
                                        digit == '0' -> "Type +"
                                        digit == '1' && onVoicemail != null -> "Call voicemail"
                                        else -> null
                                    },
                                )
                                .semantics { contentDescription = digit.toString() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clearAndSetSemantics { }) {
                                Text(
                                    digit.toString(),
                                    style = IosType.title1.copy(
                                        fontSize = if (small) 28.sp else 34.sp,
                                        lineHeight = if (small) 30.sp else 36.sp,
                                        fontWeight = FontWeight.Normal,
                                    ),
                                    color = ios.label,
                                )
                                when {
                                    !letters -> Unit
                                    digit == '1' && onVoicemail != null -> Icon(
                                        Icons.Filled.Voicemail,
                                        contentDescription = null,
                                        tint = ios.secondaryLabel,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    else -> Text(
                                        sub.ifEmpty { " " },
                                        style = IosType.caption2.copy(fontSize = 10.sp, lineHeight = 12.sp, letterSpacing = 0.16.em, fontWeight = FontWeight.SemiBold),
                                        color = ios.secondaryLabel,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The keypad's Call (iOS's round button, in blue: placing a call isn't answering one). */
@Composable
private fun RoundDialButton(onClick: () -> Unit, contentDescription: String, enabled: Boolean) {
    val tint = LinkTheme.colors.dial
    Box(
        Modifier
            .size(72.dp)
            .clip(CircleShape)
            .background(if (enabled) tint else tint.copy(alpha = 0.35f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Rounded.Call, contentDescription = null, tint = LinkTheme.colors.onDial, modifier = Modifier.size(32.dp))
    }
}

/** Under the number: the refusal, “Hold 1 for voicemail”, or the number's kind and the chips. */
@Composable
private fun KeypadBelowNumber(
    state: KeypadState,
    live: NumberRefusal?,
    formatted: String,
    suggesting: Boolean,
    side: Modifier,
    onUsePhoneApp: () -> Unit,
    onVoicemail: (() -> Unit)?,
    onMessage: (() -> Unit)?,
    onAddContact: (() -> Unit)?,
    onFavourite: (() -> Unit)?,
) {
    val chips = keypadChipsNumber(state.input)
    when {
        live != null -> Box(side) { RefusalCard(live, formatted, onUsePhoneApp) }
        state.refusal != null -> ToneCard(CardTone.ERROR, side.padding(top = 20.dp).widthIn(max = 480.dp)) {
            BannerText(Icons.Filled.Block, state.refusal, null)
        }
        state.input.isEmpty() && onVoicemail != null -> Row(
            side.padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Filled.Voicemail, contentDescription = null, tint = LinkTheme.ios.secondaryLabel, modifier = Modifier.size(18.dp))
            Text("Hold 1 for voicemail", style = IosType.subheadline, color = LinkTheme.ios.secondaryLabel)
        }
        else -> {
            keypadKindLine(state.input, state.contactName, state.contactLabel)?.let {
                Text(
                    it,
                    style = IosType.subheadline,
                    color = LinkTheme.ios.secondaryLabel,
                    textAlign = TextAlign.Center,
                    modifier = side.padding(top = 6.dp),
                )
            }
            if (chips != null && !suggesting && (onMessage != null || onAddContact != null || onFavourite != null)) {
                // 5 dp: the chips' 34 dp capsules sit 7 dp inside their 48 dp touch boxes.
                FlowRow(
                    side.padding(top = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    onMessage?.let { KeypadChip("Message", Icons.Rounded.ChatBubble, it) }
                    if (state.contactName == null) onAddContact?.let { KeypadChip("Add contact", Icons.Rounded.PersonAdd, it) }
                    onFavourite?.let {
                        KeypadChip(
                            "Favourite",
                            if (state.favourite) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                            it,
                            enabled = state.canStar,
                            description = if (state.favourite) "Remove from favourites" else "Add to favourites",
                        )
                    }
                }
            }
        }
    }
}

/** Transcribe this call (contract 4.14): a toggle pill, blue with its tick while on. */
@Composable
private fun TranscribeChip(on: Boolean, onChange: (Boolean) -> Unit) {
    val tint = MaterialTheme.colorScheme.primary
    val ios = LinkTheme.ios
    // The pill is 32 dp; it is touched anywhere 48 dp tall.
    TouchTarget(
        interactive = {
            Modifier
                .clickable(interactionSource = it, indication = null, onClick = { onChange(!on) })
                .semantics {
                    contentDescription = "Transcribe this call"
                    stateDescription = if (on) "On" else "Off"
                    role = Role.Switch
                }
        },
    ) { ripple ->
        Row(
            Modifier
                .heightIn(min = 32.dp)
                .clip(RoundedCornerShape(50))
                .background(if (on) tint.copy(alpha = if (ios.dark) 0.22f else 0.12f) else cardColor())
                .then(ripple)
                .padding(start = 10.dp, end = 13.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                if (on) Icons.Rounded.Check else Icons.AutoMirrored.Outlined.Notes,
                contentDescription = null,
                tint = if (on) tint else ios.secondaryLabel,
                modifier = Modifier.size(16.dp),
            )
            Text(TranscriptRules.CALL_SWITCH, style = IosType.footnote.copy(fontWeight = FontWeight.Medium), color = if (on) tint else ios.label)
        }
    }
}

/** Below this the keypad tightens its paddings (the Fold's cover screen, split screen). */
private val SHORT_KEYPAD = 600.dp

@Composable
private fun KeypadChip(label: String, icon: ImageVector, onClick: () -> Unit, enabled: Boolean = true, description: String = label) {
    PillButton(label, onClick, Modifier.semantics { contentDescription = description }, icon = icon, enabled = enabled, small = true)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NumberDisplay(formatted: String, onLongPress: () -> Unit) {
    BasicText(
        formatted,
        style = IosType.largeTitle.copy(
            fontSize = 40.sp,
            lineHeight = 48.sp,
            fontWeight = FontWeight.Normal,
            letterSpacing = 0.01.em,
            textAlign = TextAlign.Center,
            color = LinkTheme.ios.label,
        ),
        maxLines = 1,
        autoSize = TextAutoSize.StepBased(minFontSize = 22.sp, maxFontSize = 40.sp, stepSize = 2.sp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .combinedClickable(
                interactionSource = null,
                indication = null,
                onClick = {},
                onLongClick = onLongPress,
                onLongClickLabel = "Paste a number",
            )
            .semantics {
                liveRegion = LiveRegionMode.Polite
                if (formatted.isEmpty()) contentDescription = "No number typed"
            },
    )
}

@Composable
private fun RefusalCard(refusal: NumberRefusal, formatted: String, onUsePhoneApp: () -> Unit) {
    ToneCard(CardTone.ERROR, Modifier.padding(top = 20.dp).widthIn(max = 480.dp)) {
        if (refusal == NumberRefusal.EMERGENCY) {
            BannerText(
                Icons.Filled.Block,
                refusal.message,
                "Use the phone's own dialer for $formatted; it calls over the mobile network directly.",
            )
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.End) {
                PillButton("Use phone app", onUsePhoneApp, icon = Icons.AutoMirrored.Rounded.OpenInNew, filled = true)
            }
        } else {
            BannerText(Icons.Filled.Block, refusal.message, null)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BackspaceButton(onBackspace: () -> Unit, onClear: () -> Unit) {
    Box(
        Modifier
            .size(56.dp)
            .clip(CircleShape)
            .combinedClickable(
                onClick = onBackspace,
                onLongClick = onClear,
                onClickLabel = "Delete",
                onLongClickLabel = "Clear the number",
            )
            .semantics { contentDescription = "Delete" },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.AutoMirrored.Rounded.Backspace, contentDescription = null, tint = LinkTheme.ios.secondaryLabel, modifier = Modifier.size(26.dp))
    }
}
