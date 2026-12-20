package nl.digitalpals.link.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ArrowBackIosNew
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.domain.PersonRow
import nl.digitalpals.link.ui.theme.Inter
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/**
 * A person's round avatar: the contact's photo from the address book when there is
 * one ([contactId], see [LocalPhotos]), else white initials on their soft gradient (design B;
 * never green), or a person glyph on grey for a number that isn't a contact.
 */
@Composable
fun PersonAvatar(
    spec: AvatarSpec,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    fontSize: TextUnit = 16.sp,
    fontWeight: FontWeight = FontWeight.Medium,
    dashed: Boolean = false,
    contactId: Long? = null,
    /** Circles in lists; the favourites' squircle on Calls. */
    shape: Shape = CircleShape,
) {
    val photo = rememberContactPhoto(contactId)
    if (photo != null) {
        Image(
            photo,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier.size(size).clip(shape),
        )
        return
    }
    val (top, bottom) = avatarGradient(spec)
    Box(
        modifier
            .size(size)
            .clip(shape)
            .then(
                if (dashed) {
                    Modifier
                } else {
                    Modifier.drawBehind {
                        // The board's 160° gradient: top a little left to bottom a little right.
                        drawRect(Brush.linearGradient(listOf(top, bottom), start = Offset(this.size.width * 0.32f, 0f), end = Offset(this.size.width * 0.68f, this.size.height)))
                    }
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        val fg = if (dashed) MaterialTheme.colorScheme.onSurfaceVariant else Color.White
        if (spec.initials != null) {
            Text(
                spec.initials,
                color = fg,
                style = TextStyle(
                    fontFamily = Inter,
                    fontSize = fontSize,
                    fontWeight = if (fontWeight == FontWeight.Medium) FontWeight.SemiBold else fontWeight,
                    shadow = if (dashed) null else Shadow(Color.Black.copy(alpha = 0.12f), Offset(0f, 1f), 2f),
                ),
                maxLines = 1,
            )
        } else {
            Icon(Icons.Rounded.Person, contentDescription = null, tint = fg, modifier = Modifier.size(size * 0.62f))
        }
    }
}

/** [text] with [match] in bold primary: the part a search matched. */
fun highlighted(text: String, match: IntRange?, color: Color): AnnotatedString = buildAnnotatedString {
    append(text)
    if (match != null && match.first >= 0 && match.last < text.length && !match.isEmpty()) {
        addStyle(SpanStyle(color = color, fontWeight = FontWeight.Bold), match.first, match.last + 1)
    }
}

// ---- line banner -------------------------------------------------------------------------------

/** What the banner over Contacts, Recents and Messages says when the line isn't ready; null when it is. */
fun lineBannerText(status: LineStatus): String? = when (status) {
    LineStatus.OFFLINE -> "Can't reach the Link server. At home on Wi-Fi, or Tailscale on?"
    LineStatus.PIN_MISMATCH -> "Server key changed. Open Settings to check the connection, or sign out and enroll again."
    LineStatus.PAUSED -> "This phone is paused on the server and won't ring."
    LineStatus.PUSH_NOT_SET_UP -> "Push not set up: this phone won't ring for calls."
    LineStatus.READY, LineStatus.CHECKING -> null
}

/** The line banner (board 1): offline, server key changed, paused or push not set up; tapping it opens This phone. */
@Composable
fun LineBanner(status: LineStatus, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val text = lineBannerText(status) ?: return
    val icon = when (status) {
        LineStatus.PIN_MISMATCH -> Icons.Filled.ErrorOutline
        LineStatus.PAUSED -> Icons.Filled.PauseCircle
        LineStatus.PUSH_NOT_SET_UP -> Icons.Filled.NotificationsOff
        else -> Icons.Filled.CloudOff
    }
    ToneCard(
        when (status) {
            LineStatus.OFFLINE -> CardTone.HIGH
            LineStatus.PIN_MISMATCH -> CardTone.ERROR
            else -> CardTone.WARN
        },
        modifier
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClickLabel = "Open Connection", role = Role.Button, onClick = onClick)
            .semantics { liveRegion = LiveRegionMode.Polite },
        padding = PaddingValues(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// ---- search ------------------------------------------------------------------------------------

/**
 * The iOS search field (design B): a grey capsule with the magnifier. Closed: the placeholder and
 * an optional trailing action. Open: a back chevron (“Close search”), the query field (focused)
 * and clear.
 */
@Composable
fun SearchPill(
    query: String,
    active: Boolean,
    placeholder: String,
    onActivate: () -> Unit,
    onQuery: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    trailing: (@Composable () -> Unit)? = null,
    /** Without a back arrow when open (Add favourite: the screen's own back closes it). */
    showBack: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val ios = LinkTheme.ios
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(ios.fill)
            .then(if (!active) Modifier.clickable(onClickLabel = placeholder, onClick = onActivate) else Modifier)
            .padding(start = if (active && showBack) 0.dp else 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (active) 2.dp else 8.dp),
    ) {
        if (!active) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = ios.secondaryLabel, modifier = Modifier.size(22.dp))
            Text(
                placeholder,
                style = MaterialTheme.typography.bodyLarge,
                color = ios.secondaryLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(vertical = 11.dp),
            )
            if (trailing != null) trailing() else Spacer(Modifier.size(12.dp))
        } else {
            if (showBack) {
                IconButton(onClick = onClose) { Icon(Icons.Filled.ArrowBackIosNew, contentDescription = "Close search", tint = colors.primary, modifier = Modifier.size(20.dp)) }
            } else {
                Icon(Icons.Rounded.Search, contentDescription = null, tint = ios.secondaryLabel, modifier = Modifier.padding(end = 4.dp).size(22.dp))
            }
            val focus = remember { FocusRequester() }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(placeholder, style = MaterialTheme.typography.bodyLarge, color = ios.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQuery,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {}),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focus)
                        .semantics { contentDescription = placeholder },
                )
            }
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQuery("") }) { Icon(Icons.Rounded.Cancel, contentDescription = "Clear", tint = ios.tertiaryLabel, modifier = Modifier.size(20.dp)) }
            } else {
                Spacer(Modifier.size(12.dp))
            }
            LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        }
    }
}

// ---- rows --------------------------------------------------------------------------------------

/**
 * A search result, keypad suggestion or “To” suggestion: avatar, name (or number)
 * with the match in bold, the number line, and a call button when [onCall] is set.
 */
@Composable
fun PersonRowItem(
    row: PersonRow,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onCall: (() -> Unit)? = null,
    onClickLabel: String? = null,
    minHeight: Dp = 60.dp,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .clickable(onClickLabel = onClickLabel, onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PersonAvatar(row.avatar, contactId = row.contactId)
        Column(Modifier.weight(1f)) {
            Text(
                highlighted(row.title, row.titleMatch, colors.primary),
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (row.subtitle != null) {
                Text(
                    highlighted(row.subtitle, row.subtitleMatch, colors.primary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onCall != null && row.callable) {
            IconButton(onClick = onCall) { Icon(Icons.Rounded.Call, contentDescription = "Call ${row.title}", tint = colors.primary) }
        }
    }
}

// ---- action sheet ------------------------------------------------------------------------------

data class SheetAction(val label: String, val icon: ImageVector, val onClick: () -> Unit, val enabled: Boolean = true)

/**
 * The long-press sheet (board 2): a person header (avatar, name, number line),
 * a divider, then one row per action. Drawn in the layout, inside an [OverlayHost].
 */
@Composable
fun ActionSheet(
    title: String,
    subtitle: String?,
    avatar: AvatarSpec,
    actions: List<SheetAction>,
    modifier: Modifier = Modifier,
    note: String? = null,
    contactId: Long? = null,
) {
    val ios = LinkTheme.ios
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 38.dp, topEnd = 38.dp))
                .background(ios.background)
                // As Surface: a tap anywhere on the sheet, the navigation bar's strip too, stays on
                // it instead of reaching the backdrop, which closes it.
                .pointerInput(Unit) {}
                .semantics { paneTitle = title },
        ) {
            Column(
                Modifier
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 18.dp),
            ) {
                SheetGrabber(Modifier.align(Alignment.CenterHorizontally))
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.padding(start = 20.dp, end = 16.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    PersonAvatar(avatar, size = 52.dp, fontSize = 19.sp, contactId = contactId)
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            style = IosType.headline,
                            color = ios.label,
                            modifier = Modifier.semantics { heading() },
                        )
                        if (subtitle != null) Text(subtitle, style = IosType.subheadline, color = ios.secondaryLabel)
                    }
                }
                if (note != null) {
                    Text(
                        note,
                        style = IosType.footnote,
                        color = ios.secondaryLabel,
                        modifier = Modifier.padding(start = 32.dp, end = 32.dp, bottom = 8.dp),
                    )
                }
                SegGroup {
                    actions.forEach { a ->
                        row { shape ->
                            SegItem(
                                title = a.label,
                                shape = shape,
                                icon = a.icon,
                                iconTint = if (a.enabled) MaterialTheme.colorScheme.primary else ios.gray,
                                titleColor = if (a.enabled) ios.label else ios.tertiaryLabel,
                                modifier = Modifier.clickable(enabled = a.enabled, role = Role.Button, onClick = a.onClick),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A short message over the bottom of the screen (a change that didn't save, a copied number). */
@Composable
fun NoticePill(text: String, modifier: Modifier = Modifier) {
    // Design B: a dark capsule, as iOS's toasts.
    Box(modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = if (LinkTheme.ios.dark) Color(0xFF3A3A3C) else Color(0xFF1C1C1E),
            shadowElevation = 6.dp,
            modifier = Modifier.widthIn(max = 560.dp).semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            Text(
                text,
                color = Color.White,
                style = IosType.subheadline,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 13.dp),
            )
        }
    }
}

/** A row that also answers a long press (Recents, Messages, favourites). */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.pressable(onClick: () -> Unit, onLongClick: (() -> Unit)?, onClickLabel: String? = null, onLongClickLabel: String? = null): Modifier =
    combinedClickable(onClick = onClick, onLongClick = onLongClick, onClickLabel = onClickLabel, onLongClickLabel = onLongClickLabel)

/** Content colour for disabled controls. */
@Composable
fun disabledColor(): Color = LocalContentColor.current.copy(alpha = 0.38f)
