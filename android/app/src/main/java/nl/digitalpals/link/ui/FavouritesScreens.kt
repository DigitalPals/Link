package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.RemoveCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.rounded.AddCircle
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.FavouriteTile
import nl.digitalpals.link.domain.FavouritesRules
import nl.digitalpals.link.domain.NumberRules
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

// ---- Edit favourites (board 2) -----------------------------------------------------------------

/**
 * Edit favourites: drag a row's handle to reorder, the red button removes. Each
 * change goes to the server at once (one change per PUT, so a 409 can re-apply
 * it); Done closes.
 */
@Composable
fun EditFavouritesScreen(
    favourites: List<FavouriteTile>,
    onClose: () -> Unit,
    onMove: (number: String, to: Int) -> Unit,
    onRemove: (number: String) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
    canEdit: Boolean = true,
) {
    var order by remember(favourites) { mutableStateOf(favourites) }
    var dragging by remember { mutableStateOf<String?>(null) }
    var offset by remember { mutableFloatStateOf(0f) }
    val heights = remember { mutableStateMapOf<String, Int>() }

    fun finish(number: String) {
        val to = order.indexOfFirst { it.number == number }
        val from = favourites.indexOfFirst { it.number == number }
        dragging = null
        offset = 0f
        if (to >= 0 && to != from) onMove(number, to)
    }

    Column(modifier.fillMaxSize()) {
        NavRow(
            onBack = onClose,
            close = true,
            title = "Edit favourites",
            actions = {
                Text(
                    "Done",
                    style = IosType.headline,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable(role = Role.Button, onClick = onClose)
                        .padding(horizontal = 12.dp, vertical = 13.dp),
                )
            },
        )
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
        ) {
            Text(
                if (canEdit) {
                    "Drag to change the order. Your other phone shows the same favourites, in the same order."
                } else {
                    "Can't reach the Link server. Favourites still call; changes wait until it's back."
                },
                style = IosType.footnote,
                color = LinkTheme.ios.secondaryLabel,
                modifier = Modifier.padding(start = Kit.TextSide, end = Kit.TextSide, top = 4.dp, bottom = 10.dp),
            )
            Column(
                Modifier
                    .padding(horizontal = Seg.Side)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Kit.GroupCorner))
                    .background(cardColor()),
            ) {
                order.forEachIndexed { index, tile ->
                    key(tile.number) {
                        val lifted = dragging == tile.number
                        Row(
                            Modifier
                                .zIndex(if (lifted) 1f else 0f)
                                .graphicsLayer { translationY = if (lifted) offset else 0f }
                                .onSizeChanged { heights[tile.number] = it.height }
                                .then(if (lifted) Modifier.shadow(6.dp, RoundedCornerShape(14.dp)) else Modifier)
                                .clip(RoundedCornerShape(if (lifted) 14.dp else 0.dp))
                                .background(if (lifted) LinkTheme.ios.raised else Color.Transparent)
                                .rowSeparator(index > 0 && !lifted && dragging == null, LinkTheme.ios.separator, inset = EDIT_TEXT_START)
                                .fillMaxWidth()
                                .heightIn(min = 60.dp)
                                .padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
                                .semantics(mergeDescendants = true) {
                                    customActions = listOfNotNull(
                                        if (index > 0 && canEdit) CustomAccessibilityAction("Move up") { onMove(tile.number, index - 1); true } else null,
                                        if (index < order.lastIndex && canEdit) CustomAccessibilityAction("Move down") { onMove(tile.number, index + 1); true } else null,
                                    )
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(40.dp)
                                    .then(
                                        if (!canEdit) {
                                            Modifier
                                        } else {
                                            Modifier.pointerInput(tile.number) {
                                                detectDragGestures(
                                                    onDragStart = {
                                                        dragging = tile.number
                                                        offset = 0f
                                                    },
                                                    onDragEnd = { finish(tile.number) },
                                                    onDragCancel = { finish(tile.number) },
                                                    onDrag = { change, amount ->
                                                        change.consume()
                                                        offset += amount.y
                                                        val i = order.indexOfFirst { it.number == tile.number }
                                                        if (offset > 0 && i in 0 until order.lastIndex) {
                                                            val h = heights[order[i + 1].number] ?: 0
                                                            if (h > 0 && offset > h / 2f) {
                                                                order = order.toMutableList().apply { add(i + 1, removeAt(i)) }
                                                                offset -= h
                                                            }
                                                        } else if (offset < 0 && i > 0) {
                                                            val h = heights[order[i - 1].number] ?: 0
                                                            if (h > 0 && -offset > h / 2f) {
                                                                order = order.toMutableList().apply { add(i - 1, removeAt(i)) }
                                                                offset += h
                                                            }
                                                        }
                                                    },
                                                )
                                            }
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Filled.DragHandle, contentDescription = null, tint = LinkTheme.ios.tertiaryLabel)
                            }
                            PersonAvatar(tile.avatar, contactId = tile.contactId)
                            Column(Modifier.weight(1f)) {
                                Text(tile.label, style = IosType.body, color = LinkTheme.ios.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    if (tile.name != null) tile.numberLine else "Not in this phone's contacts",
                                    style = IosType.subheadline,
                                    color = LinkTheme.ios.secondaryLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { onRemove(tile.number) }, enabled = canEdit) {
                                Icon(
                                    Icons.Filled.RemoveCircle,
                                    contentDescription = "Remove ${tile.label} from favourites",
                                    tint = if (canEdit) LinkTheme.ios.red else LinkTheme.ios.tertiaryLabel,
                                )
                            }
                        }
                    }
                }
            }
            if (favourites.size < FavouritesRules.MAX) {
                Row(
                    Modifier
                        .padding(start = Seg.Side, end = Seg.Side, top = 18.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Kit.GroupCorner))
                        .background(cardColor())
                        .clickable(enabled = canEdit, role = Role.Button, onClick = onAdd)
                        .alpha(if (canEdit) 1f else 0.4f)
                        .heightIn(min = 52.dp)
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.AddCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
                    Text("Add favourite", style = IosType.body, color = MaterialTheme.colorScheme.primary)
                }
            } else {
                Text(
                    "Favourites hold up to ${FavouritesRules.MAX} numbers.",
                    style = IosType.footnote,
                    color = LinkTheme.ios.secondaryLabel,
                    modifier = Modifier.padding(start = Kit.TextSide, end = Kit.TextSide, top = 12.dp),
                )
            }
        }
    }
}

/** Where an edited favourite's text (and its hairline) starts: past the handle and the avatar. */
private val EDIT_TEXT_START = 108.dp

// ---- Add favourite (board 2) -------------------------------------------------------------------

/** A number that can be starred: a suggestion, a contact's number, or a typed number. */
@Immutable
data class StarRow(
    /** What the star stars: E.164 (or 1233); the number as saved when Link can't call it. */
    val number: String,
    val title: String,
    val subtitle: String?,
    /** Null for a contact's second number, listed under the contact. */
    val avatar: AvatarSpec?,
    val starred: Boolean,
    /** Only numbers Link may call can be starred: no star otherwise. */
    val callable: Boolean = true,
)

/** A contact in Add favourite: one row, or a header with a row per number. */
@Immutable
data class StarGroup(val title: String, val avatar: AvatarSpec, val rows: List<StarRow>)

@Immutable
data class AddFavouriteUiState(
    val query: String = "",
    /** “Suggested, from your calls and texts”. */
    val suggested: List<StarRow> = emptyList(),
    val contacts: List<StarGroup> = emptyList(),
    /** A complete number typed in the search field, to star as it is. */
    val typed: StarRow? = null,
    val canEdit: Boolean = true,
    /** 24 favourites: only removing works. */
    val full: Boolean = false,
)

@Composable
fun AddFavouriteScreen(
    state: AddFavouriteUiState,
    onBack: () -> Unit,
    onQuery: (String) -> Unit,
    onStar: (StarRow) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ios = LinkTheme.ios
    Column(modifier.fillMaxSize()) {
        NavRow(onBack = onBack, title = "Add favourite")
        SearchPill(
            query = state.query,
            active = true,
            placeholder = "Name or number",
            onActivate = {},
            onQuery = onQuery,
            onClose = onBack,
            showBack = false,
            keyboardType = KeyboardType.Text,
            modifier = Modifier.padding(horizontal = Seg.Side),
        )
        if (!state.canEdit) {
            Text(
                "Can't reach the Link server",
                style = IosType.footnote,
                color = ios.red,
                modifier = Modifier.padding(start = Kit.TextSide, end = Kit.TextSide, top = 8.dp),
            )
        } else if (state.full) {
            Text(
                "Favourites hold up to ${FavouritesRules.MAX} numbers.",
                style = IosType.footnote,
                color = ios.secondaryLabel,
                modifier = Modifier.padding(start = Kit.TextSide, end = Kit.TextSide, top = 8.dp),
            )
        }
        val enabled = { r: StarRow -> state.canEdit && (r.starred || !state.full) }
        // Contacts as one group: a contact with one number is a row, one with more a header and a row per number.
        val contactRows = remember(state.contacts) {
            buildList {
                state.contacts.forEachIndexed { gi, g ->
                    if (g.rows.size == 1) {
                        val r = g.rows.single()
                        add(StarEntry("g:$gi:${r.number}", row = r.copy(title = g.title, avatar = g.avatar)))
                    } else {
                        add(StarEntry("g:$gi", group = g))
                        g.rows.forEach { add(StarEntry("g:$gi:" + it.number, row = it, nested = true)) }
                    }
                }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp)) {
            state.typed?.let { t ->
                item(key = "typed") { Box(Modifier.groupRow(segShape(0, 1))) { StarRowItem(t, enabled(t), onStar) } }
            }
            if (state.suggested.isNotEmpty()) {
                item(key = "h:suggested") { GroupLabel("Suggested, from your calls and texts") }
                itemsIndexed(state.suggested, key = { _, it -> "s:" + it.number }) { i, r ->
                    Box(Modifier.groupRow(segShape(i, state.suggested.size))) { StarRowItem(r, enabled(r), onStar) }
                }
            }
            if (contactRows.isNotEmpty()) {
                item(key = "h:contacts") { GroupLabel("Contacts") }
                itemsIndexed(contactRows, key = { _, e -> e.key }) { i, e ->
                    val shape = segShape(i, contactRows.size)
                    // A contact's numbers sit under its name, without a line between them.
                    Box(Modifier.groupRow(shape, inset = if (e.nested) 400.dp else 68.dp)) {
                        val g = e.group
                        val r = e.row
                        if (g != null) {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                PersonAvatar(g.avatar)
                                Column {
                                    Text(g.title, style = IosType.body, color = ios.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${g.rows.size} numbers", style = IosType.subheadline, color = ios.secondaryLabel)
                                }
                            }
                        } else if (r != null) {
                            StarRowItem(r, enabled(r), onStar, nested = e.nested)
                        }
                    }
                }
            }
            if (state.typed == null && state.suggested.isEmpty() && state.contacts.isEmpty()) {
                item(key = "none") {
                    Text(
                        if (state.query.isBlank()) "Type a name or a number." else "No matches. Type the whole number to star it.",
                        style = IosType.subheadline,
                        color = ios.secondaryLabel,
                        modifier = Modifier.padding(horizontal = Kit.TextSide, vertical = 16.dp),
                    )
                }
            }
        }
    }
}

/** One row of Add favourite's contacts group: a contact's single number, its header, or one of its numbers. */
private data class StarEntry(val key: String, val row: StarRow? = null, val group: StarGroup? = null, val nested: Boolean = false)

@Composable
private fun StarRowItem(row: StarRow, enabled: Boolean, onStar: (StarRow) -> Unit, nested: Boolean = false) {
    val ios = LinkTheme.ios
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = if (nested) 48.dp else 60.dp)
            .padding(start = if (nested) 68.dp else 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!nested && row.avatar != null) PersonAvatar(row.avatar)
        Column(Modifier.weight(1f)) {
            Text(
                row.title,
                style = if (nested) IosType.subheadline else IosType.body,
                color = ios.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (row.subtitle != null) {
                Text(
                    row.subtitle,
                    style = if (nested) IosType.footnote else IosType.subheadline,
                    color = ios.secondaryLabel,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (row.callable) {
            IconButton(onClick = { onStar(row) }, enabled = enabled) {
                Icon(
                    if (row.starred) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                    contentDescription = if (row.starred) "Remove ${row.title} from favourites" else "Add ${row.title} to favourites",
                    tint = if (!enabled) ios.tertiaryLabel else MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

// ---- the long-press sheets ---------------------------------------------------------------------

/**
 * A favourite's long-press sheet (board 2): Call, Send message, the person's page,
 * Edit favourites and Remove from favourites. [who] is the contact's given name
 * (“Open Anna's page”); null for a number. The last two need the Link server.
 */
@Composable
fun FavouriteSheet(
    tile: FavouriteTile,
    who: String?,
    canEdit: Boolean,
    onCall: () -> Unit,
    onMessage: () -> Unit,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    ActionSheet(
        title = tile.name ?: tile.label,
        subtitle = if (tile.name != null) tile.numberLine else PhoneFormat.kindLabel(tile.number),
        avatar = tile.avatar,
        contactId = tile.contactId,
        note = if (!canEdit) "Can't reach the Link server: favourites can't change now." else null,
        actions = listOfNotNull(
            SheetAction("Call", Icons.Filled.Call, onCall),
            SheetAction("Send message", Icons.AutoMirrored.Filled.Chat, onMessage).takeIf { tile.number != NumberRules.VOICEMAIL },
            SheetAction(who?.let { "Open $it's page" } ?: "Open page", Icons.Filled.Person, onOpen),
            SheetAction("Edit favourites", Icons.Filled.Edit, onEdit, enabled = canEdit),
            SheetAction("Remove from favourites", Icons.Outlined.StarOutline, onRemove, enabled = canEdit),
        ),
    )
}

/**
 * A number's long-press sheet in Recents and Messages (board 5): Add to (or Remove
 * from) favourites, for a number Link may call, and Copy number.
 */
@Composable
fun NumberSheet(
    title: String,
    subtitle: String?,
    avatar: AvatarSpec,
    starrable: Boolean,
    starred: Boolean,
    canEdit: Boolean,
    onStar: () -> Unit,
    onCopy: () -> Unit,
) {
    ActionSheet(
        title = title,
        subtitle = subtitle,
        avatar = avatar,
        actions = listOfNotNull(
            SheetAction(
                if (starred) "Remove from favourites" else "Add to favourites",
                if (starred) Icons.Outlined.StarOutline else Icons.Filled.Star,
                onStar,
                enabled = canEdit,
            ).takeIf { starrable },
            SheetAction("Copy number", Icons.Filled.ContentCopy, onCopy),
        ),
    )
}
