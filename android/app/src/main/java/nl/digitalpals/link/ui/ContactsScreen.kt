package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import nl.digitalpals.link.domain.Contact
import nl.digitalpals.link.domain.ContactSection
import nl.digitalpals.link.domain.ContactsList
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

@Immutable
data class ContactsUiState(
    /** READ_CONTACTS; without it the tab shows a card that asks once. */
    val contactsAllowed: Boolean = true,
    /** “Not now” was tapped: a one-line hint instead of the card. */
    val cardDismissed: Boolean = false,
    /** The index is being read: a skeleton. */
    val loading: Boolean = false,
    val sections: List<ContactSection> = emptyList(),
    val line: LineStatus = LineStatus.READY,
    /** Unfolded: the contact open on the right. */
    val selectedContactId: Long? = null,
)

/**
 * The Contacts tab (design B): everyone in the address book with a phone number, A–Z, each
 * letter's people in a rounded group with inset hairlines under a small grey letter, and the
 * blue letter index at the edge. The nav row is above it ([LinkSearchBar]); the favourites live
 * on Calls.
 */
@Composable
fun ContactsScreen(
    state: ContactsUiState,
    onOpenContact: (Contact) -> Unit,
    modifier: Modifier = Modifier,
    onAllowContacts: () -> Unit = {},
    onNotNow: () -> Unit = {},
    onLineBanner: () -> Unit = {},
) {
    Column(modifier.fillMaxSize()) {
        LineBanner(state.line, onLineBanner, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 2.dp, bottom = 6.dp))
        val list = rememberLazyListState()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = Seg.Side, end = 28.dp, bottom = 24.dp + LocalTabBarInset.current)) {
                when {
                    !state.contactsAllowed -> item(key = "allow") {
                        if (state.cardDismissed) ContactsOffHint(onAllowContacts) else AllowContactsCard(onAllowContacts, onNotNow)
                    }
                    state.loading -> items(8, key = { "skeleton$it" }) { ContactSkeleton(it, segShape(it, 8)) }
                    state.sections.isEmpty() -> item(key = "empty") {
                        EmptyState(Icons.Filled.Contacts, "No contacts with a phone number")
                    }
                    else -> state.sections.forEach { section ->
                        item(key = "l:" + section.letter) { LetterHeader(section.letter) }
                        val count = section.contacts.size
                        itemsIndexed(section.contacts, key = { _, c -> "c:" + c.id }) { i, c ->
                            ContactRow(
                                c,
                                shape = segShape(i, count),
                                selected = c.id == state.selectedContactId,
                                onClick = { onOpenContact(c) },
                                modifier = Modifier.padding(top = if (i == 0) 0.dp else Seg.Gap),
                            )
                        }
                    }
                }
            }
            if (state.contactsAllowed && !state.loading && state.sections.isNotEmpty()) {
                FastScroller(state.sections, list, 0, Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 4.dp))
            }
        }
    }
}

// ---- contacts ----------------------------------------------------------------------------------

@Composable
private fun LetterHeader(letter: String) {
    Text(
        letter,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Kit.TextSide - Seg.Side, top = 18.dp, bottom = 6.dp)
            .semantics { heading() },
        style = IosType.footnote.copy(fontWeight = FontWeight.SemiBold),
        color = LinkTheme.ios.secondaryLabel,
    )
}

/** Where a contact row's name (and its hairline) starts: past the 40 dp avatar. */
private val CONTACT_TEXT_START = 68.dp

@Composable
private fun ContactRow(contact: Contact, shape: Shape, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else cardColor())
            .rowSeparator(shape, LinkTheme.ios.separator, inset = CONTACT_TEXT_START)
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable(onClickLabel = "Open ${contact.name}'s page", onClick = onClick)
            .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PersonAvatar(contact.avatar, contactId = contact.id)
        Text(contact.name, style = IosType.body, color = LinkTheme.ios.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The A–Z scroller: a tap or a drag jumps to that letter (or the next one with contacts). */
@Composable
private fun FastScroller(sections: List<ContactSection>, list: LazyListState, head: Int, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    // The list index of each letter's header, worked out once per list.
    val index = remember(sections, head) {
        val map = HashMap<String, Int>()
        var i = head
        for (s in sections) {
            map[s.letter] = i
            i += 1 + s.contacts.size
        }
        map
    }
    fun jump(letter: Int) {
        val from = ContactsList.LETTERS.drop(letter.coerceIn(0, ContactsList.LETTERS.lastIndex))
        val target = from.firstNotNullOfOrNull { index[it] } ?: index[sections.last().letter] ?: return
        scope.launch { list.scrollToItem(target) }
    }
    val rowHeight = 15.dp
    Column(
        modifier
            .width(18.dp)
            .pointerInput(sections) {
                detectTapGestures { o -> jump((o.y / rowHeight.toPx()).toInt()) }
            }
            .pointerInput(sections) {
                detectVerticalDragGestures { change, _ -> jump((change.position.y / rowHeight.toPx()).toInt()) }
            }
            .semantics { contentDescription = "Jump to a letter" },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ContactsList.LETTERS.forEach { l ->
            Text(
                l,
                modifier = Modifier.height(rowHeight),
                style = IosType.caption2.copy(fontSize = 10.5.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun AllowContactsCard(onAllow: () -> Unit, onNotNow: () -> Unit) {
    val ios = LinkTheme.ios
    Column {
        Column(
            Modifier
                .padding(top = 8.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(Kit.GroupCorner))
                .background(cardColor())
                .padding(16.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconSquare(Icons.Filled.Contacts, container = MaterialTheme.colorScheme.primary)
                Column {
                    Text("Show your contacts here", style = IosType.headline, color = ios.label)
                    Text(
                        "Link reads names and numbers from this phone's address book, to show who's calling and texting. " +
                            "They stay on this phone: the Link server never gets them.",
                        style = IosType.subheadline,
                        color = ios.secondaryLabel,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                PillButton("Not now", onNotNow)
                PillButton("Allow", onAllow, filled = true)
            }
        }
        Text(
            "Without it Link shows numbers, as it does now. The person button on the keypad still picks a contact; that needs no permission.",
            style = IosType.footnote,
            color = ios.secondaryLabel,
            modifier = Modifier.padding(start = Kit.TextSide - Seg.Side, end = 8.dp, top = 8.dp),
        )
    }
}

@Composable
private fun ContactsOffHint(onAllow: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = Kit.TextSide - Seg.Side, end = 4.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Contacts not allowed: Link shows numbers.",
            style = IosType.subheadline,
            color = LinkTheme.ios.secondaryLabel,
            modifier = Modifier.weight(1f),
        )
        TintLink("Allow", onAllow)
    }
}

@Composable
private fun ContactSkeleton(index: Int, shape: Shape) {
    Row(
        Modifier
            .clip(shape)
            .background(cardColor())
            .rowSeparator(shape, LinkTheme.ios.separator, inset = CONTACT_TEXT_START)
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { if (index == 0) contentDescription = "Loading contacts" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(LinkTheme.ios.fill),
        )
        SkeletonBar(width = if (index % 2 == 0) 140.dp else 110.dp, height = 14.dp)
    }
}
