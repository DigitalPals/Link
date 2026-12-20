package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

/** The four tabs: Calls, Messages, Contacts and Link. */
enum class HomeTab(val label: String) {
    CALLS("Calls"),
    MESSAGES("Messages"),
    CONTACTS("Contacts"),
    LINK("Link"),
}

/** Width at which the home turns into the unfolded two-pane layout (window size class medium). */
val TwoPaneMinWidth = 600.dp

/** How much of a tab's bottom the floating tab bar covers: its height, its margin and a little air. */
val TabBarInset: Dp = Kit.TabBarHeight + Kit.TabBarMargin + 12.dp

/**
 * The adaptive home (design B, docs/design/android-design-b). Cover screen: the tab's nav row
 * ([searchBar]: the signal, search and Settings), its Large Title and its list, which scrolls
 * under the floating glass tab bar and the round keypad orb beside it, with a soft fade at the
 * bottom. Whatever is open ([detail]) covers the tab and its bar. Unfolded: two panes that meet at the fold ([hingeX]), the tab with its bar on the left
 * and on the right, at full height, whatever is open, else the keypad (or Status on the Link tab).
 * Screens come in as slots, so this stays free of app state.
 */
@Composable
fun HomeScreen(
    tab: HomeTab,
    twoPane: Boolean,
    unseenMissed: Int,
    onTab: (HomeTab) -> Unit,
    keypad: @Composable () -> Unit,
    calls: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    contacts: @Composable () -> Unit = {},
    /** The conversation list. */
    messages: @Composable () -> Unit = {},
    /** The Link tab: its own top (title, Settings), the health card, line status and the setup. */
    link: @Composable () -> Unit = {},
    /** Unfolded, the right pane on the Link tab while nothing is open (Status); else the keypad. */
    linkPane: (@Composable () -> Unit)? = null,
    /** The nav row on top of Calls, Messages and Contacts ([LinkSearchBar]); the search field while searching. */
    searchBar: (@Composable () -> Unit)? = null,
    /** While searching: the results, in place of the list (and its Large Title). */
    searchResults: (@Composable () -> Unit)? = null,
    /** What's open: on the cover over the tabs, unfolded in the right pane. */
    detail: (@Composable () -> Unit)? = null,
    /** The keypad orb: the keypad. */
    onDial: () -> Unit = {},
    /** Unfolded, the settings directory replaces the tab and its navigation bar. */
    settingsList: (@Composable () -> Unit)? = null,
    unreadMessages: Int = 0,
    /** “Return to call · 06 1234 5678”, while a call is live. */
    liveCall: String? = null,
    onReturnToCall: () -> Unit = {},
    /**
     * “The assistant is answering · Anna de Vries”, while the assistant has a call (contract 4.16)
     * and this phone has none: a slim black live bar, except over Calls, whose list has the live card.
     */
    assistantCall: String? = null,
    /** The assistant's bar: opens the live view (its transcript and Pick up). */
    onAssistantCall: () -> Unit = {},
    overlay: (@Composable () -> Unit)? = null,
    onDismissOverlay: () -> Unit = {},
    /** A short message over the bottom of the screen. */
    notice: String? = null,
    /** The in-app update bar (nl.digitalpals.link.update), under the call bar. */
    banner: (@Composable () -> Unit)? = null,
    /** The Undo snackbar after a delete; it takes the notice's place. */
    undo: UndoBar? = null,
    /** Unfolded: where the fold is, from the window's left edge; null for half the window. */
    hingeX: Dp? = null,
    /** Beside the tab's Large Title, e.g. the Calls filter unfolded (the board's `.ltrow`). */
    titleTrailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val ios = LinkTheme.ios
    val tabPane: @Composable (Modifier) -> Unit = { m ->
        TabPane(
            tab = tab,
            unseenMissed = unseenMissed,
            unreadMessages = unreadMessages,
            onTab = onTab,
            onDial = onDial,
            searchBar = searchBar,
            searchResults = searchResults,
            titleTrailing = titleTrailing,
            list = { TabList(tab, calls, messages, contacts, link) },
            top = {
                val callsShown = tab == HomeTab.CALLS && searchResults == null
                CallBars(liveCall, onReturnToCall, assistantCall.takeUnless { callsShown }, onAssistantCall)
            },
            banner = banner,
            undo = undo,
            notice = notice,
            modifier = m,
        )
    }
    Surface(modifier.fillMaxSize(), color = ios.background) {
        OverlayHost(overlay, onDismissOverlay) {
            if (twoPane) {
                BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding()) {
                    val total = maxWidth
                    // The panes meet at the fold (where Android says the hinge is, else the middle).
                    val fold = (hingeX ?: (total / 2)).coerceIn(300.dp, maxOf(300.dp, total - 320.dp))
                    Row(Modifier.fillMaxSize()) {
                        val left = Modifier.width(fold).fillMaxHeight()
                        if (settingsList == null) {
                            tabPane(left)
                        } else {
                            Column(left) {
                                CallBars(liveCall, onReturnToCall, assistantCall, onAssistantCall)
                                banner?.invoke()
                                Box(Modifier.weight(1f)) {
                                    settingsList()
                                    BottomMessage(undo, notice, Modifier.align(Alignment.BottomCenter), clearance = 0.dp)
                                }
                            }
                        }
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .background(ios.pane),
                        ) {
                            when {
                                detail != null -> detail()
                                tab == HomeTab.LINK && linkPane != null -> linkPane()
                                else -> keypad()
                            }
                        }
                    }
                }
            } else if (detail != null) {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    CallBars(liveCall, onReturnToCall, assistantCall, onAssistantCall)
                    banner?.invoke()
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        detail()
                        BottomMessage(undo, notice, Modifier.align(Alignment.BottomCenter), clearance = 0.dp)
                    }
                }
            } else {
                tabPane(Modifier.fillMaxSize().systemBarsPadding())
            }
        }
    }
}

/**
 * A tab as it shows on the cover screen and in the unfolded left pane: [top] (the call bars and
 * the update bar), the nav row, the Large Title and the [list], and floating over its bottom the
 * glass tab bar and keypad orb, which blur the list as it scrolls under them.
 */
@Composable
private fun TabPane(
    tab: HomeTab,
    unseenMissed: Int,
    unreadMessages: Int,
    onTab: (HomeTab) -> Unit,
    onDial: () -> Unit,
    searchBar: (@Composable () -> Unit)?,
    searchResults: (@Composable () -> Unit)?,
    titleTrailing: (@Composable RowScope.() -> Unit)?,
    list: @Composable () -> Unit,
    top: @Composable () -> Unit,
    banner: (@Composable () -> Unit)?,
    undo: UndoBar?,
    notice: String?,
    modifier: Modifier,
) {
    val glass = rememberGlass()
    Box(modifier) {
        // What the bar blurs. Glass up here (the nav row's buttons) sits on the plain page: solid.
        CompositionLocalProvider(LocalTabBarInset provides TabBarInset, LocalGlass provides null) {
            Column(Modifier.fillMaxSize().glassBackdrop(glass)) {
                top()
                if (tab != HomeTab.LINK) {
                    searchBar?.invoke()
                    if (searchResults == null) LargeTitle(tab.label, trailing = titleTrailing)
                }
                // The line banner: under the title, as it was under the search bar.
                banner?.invoke()
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (searchResults != null && tab != HomeTab.LINK) searchResults() else list()
                }
            }
        }
        BottomFade(Modifier.align(Alignment.BottomCenter))
        BottomMessage(
            undo,
            notice,
            Modifier.align(Alignment.BottomCenter),
            clearance = TabBarInset - 8.dp,
        )
        CompositionLocalProvider(LocalGlass provides glass) {
            FloatingTabBar(tab, unseenMissed, unreadMessages, onTab, onDial, Modifier.align(Alignment.BottomCenter))
        }
    }
}

/**
 * The floating glass tab bar (the board's `.tabbar`): Calls, Messages, Contacts and Link with
 * their badges, the chosen one blue on a grey pill, and the round glass keypad orb at its right.
 */
@Composable
fun FloatingTabBar(
    tab: HomeTab,
    unseenMissed: Int,
    unreadMessages: Int,
    onTab: (HomeTab) -> Unit,
    onDial: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 10.dp, bottom = Kit.TabBarMargin)
            .height(Kit.TabBarHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GlassSurface(Modifier.weight(1f).fillMaxHeight(), shape = RoundedCornerShape(50)) {
            Row(
                Modifier
                    .fillMaxSize()
                    .padding(4.dp)
                    .selectableGroup(),
            ) {
                HomeTab.entries.forEach { t ->
                    TabItem(
                        tab = t,
                        selected = t == tab,
                        badge = badgeFor(t, tab, unseenMissed, unreadMessages),
                        onClick = { onTab(t) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
        }
        KeypadOrb(onDial)
    }
}

/** The round glass keypad button beside the tab bar (“Dial”): it opens the keypad. */
@Composable
fun KeypadOrb(onClick: () -> Unit, modifier: Modifier = Modifier) {
    GlassIconButton(
        icon = Icons.Rounded.Dialpad,
        contentDescription = "Dial",
        onClick = onClick,
        modifier = modifier,
        onClickLabel = "Open the keypad",
        size = Kit.TabBarHeight,
        iconSize = 28.dp,
    )
}

@Composable
private fun TabItem(tab: HomeTab, selected: Boolean, badge: Int, onClick: () -> Unit, modifier: Modifier) {
    val ios = LinkTheme.ios
    val tint = MaterialTheme.colorScheme.primary
    val fg = if (selected) tint else ios.label
    Column(
        modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) Color(0x24787880) else Color.Transparent)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
    ) {
        Box {
            Icon(tabIcon(tab), contentDescription = null, tint = fg, modifier = Modifier.size(if (tab == HomeTab.LINK) 22.dp else 25.dp))
            if (badge > 0) {
                val what = when (tab) {
                    HomeTab.MESSAGES -> if (badge == 1) "1 unread message" else "$badge unread messages"
                    else -> if (badge == 1) "1 missed call" else "$badge missed calls"
                }
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 11.dp, y = (-5).dp)
                        .heightIn(min = 18.dp)
                        .widthIn(min = 18.dp)
                        .clip(RoundedCornerShape(50))
                        .background(ios.red)
                        .border(1.5.dp, if (ios.dark) Color(0xFF1C1C1E) else Color.White, RoundedCornerShape(50))
                        .padding(horizontal = 4.dp)
                        .clearAndSetSemantics { contentDescription = what },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(badge.toString(), color = Color.White, style = IosType.caption2.copy(fontWeight = FontWeight.Bold, fontSize = 11.sp))
                }
            }
        }
        Text(tab.label, color = fg, style = IosType.caption2.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
    }
}

private fun tabIcon(tab: HomeTab): ImageVector = when (tab) {
    HomeTab.CALLS -> Icons.Rounded.Call
    HomeTab.MESSAGES -> Icons.AutoMirrored.Rounded.Chat
    HomeTab.CONTACTS -> Icons.Rounded.Person
    HomeTab.LINK -> LinkGlyph
}

/** The keypad as a page, from the keypad orb on the cover screen: a glass back button over its top corner. */
@Composable
fun KeypadPage(onBack: () -> Unit, keypad: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        keypad()
        BackButton(onBack, Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 4.dp))
    }
}

@Composable
private fun TabList(
    tab: HomeTab,
    calls: @Composable () -> Unit,
    messages: @Composable () -> Unit,
    contacts: @Composable () -> Unit,
    link: @Composable () -> Unit,
) {
    when (tab) {
        HomeTab.CALLS -> calls()
        HomeTab.MESSAGES -> messages()
        HomeTab.CONTACTS -> contacts()
        HomeTab.LINK -> link()
    }
}

/** Undo (or else the notice) at the bottom, [clearance] above it (the tab bar, New message). */
@Composable
private fun BottomMessage(undo: UndoBar?, notice: String?, modifier: Modifier, clearance: Dp) {
    when {
        undo != null -> UndoSnackbar(undo, modifier.padding(bottom = clearance))
        notice != null -> NoticePill(notice, modifier.padding(bottom = clearance))
    }
}

/**
 * Calls shows unseen missed calls and Messages unread texts, each while its list
 * isn't on screen ([current] is the tab showing).
 */
private fun badgeFor(t: HomeTab, current: HomeTab, unseenMissed: Int, unreadMessages: Int): Int = when {
    t == current -> 0
    t == HomeTab.CALLS -> unseenMissed
    t == HomeTab.MESSAGES -> unreadMessages
    else -> 0
}

/** This phone's own call first; else the assistant's, which opens its live view. */
@Composable
private fun CallBars(liveCall: String?, onReturnToCall: () -> Unit, assistantCall: String?, onAssistantCall: () -> Unit) {
    when {
        liveCall != null -> ReturnToCallBar(liveCall, onReturnToCall)
        assistantCall != null -> AssistantCallBar(assistantCall, onAssistantCall)
    }
}

/** The assistant has a call (contract 4.16): a slim black live bar; a tap follows it live, with Pick up. */
@Composable
private fun AssistantCallBar(text: String, onClick: () -> Unit) {
    Row(
        Modifier
            .padding(start = Seg.Side, end = Seg.Side, top = 6.dp, bottom = 2.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .background(Color(0xFF0C0C0E))
            .clickable(onClickLabel = "Follow the call", onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LiveOrb(size = 34.dp)
        Text(
            text,
            color = Color.White,
            style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = Color.White.copy(alpha = 0.6f))
    }
}

/** This phone is in a call: a blue bar back to it (green only ever answers a call). */
@Composable
private fun ReturnToCallBar(text: String, onClick: () -> Unit) {
    val onTint = LinkTheme.ios.onTint
    Row(
        Modifier
            .padding(start = Seg.Side, end = Seg.Side, top = 6.dp, bottom = 2.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.primary)
            .clickable(onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Rounded.PhoneInTalk, contentDescription = null, tint = onTint)
        Text(
            text,
            color = onTint,
            style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = onTint.copy(alpha = 0.7f))
    }
}
