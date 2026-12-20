package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Subject
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.SupportAgent
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.QuestionMark
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.digitalpals.link.domain.LinkHealth
import nl.digitalpals.link.domain.LinkTiles
import nl.digitalpals.link.domain.StatusRules
import nl.digitalpals.link.domain.StatusRules.Tone
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

/** One read-only line status tile, in the order chosen on this phone. */
@Immutable
data class TileUi(
    val id: LinkTiles.Id,
    val state: String,
    val on: Boolean,
    val pending: Boolean = false,
    val note: String? = null,
)

/** A row of “Your setup”: its line and the small facts under it (“4G”, “78 %”). */
@Immutable
data class SetupUi(val line: String, val facts: List<Pair<String, Tone>> = emptyList(), val bars: StatusRules.Bars? = null)

/**
 * The Link tab (docs/design/android-design-b, “Link”): the health widget, the status rows the
 * server offers (in this phone's order) and the setup: the Link server, the Gateway, Phones and
 * the latest Activity.
 */
@Immutable
data class LinkTabUiState(
    /** “At home · checked 4 s ago”. */
    val headLine: String,
    val card: LinkHealth.Card,
    /** The tiles to show, in order (hidden and unoffered ones left out). */
    val tiles: List<TileUi> = emptyList(),
    /** Null hides a row: an older Link without its endpoint. */
    val server: SetupUi? = null,
    val gateway: SetupUi? = null,
    val phones: SetupUi? = null,
)

@Composable
fun LinkTabScreen(
    state: LinkTabUiState,
    onHealth: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    /** Unfolded, the Event log is open alongside Activity. */
    activitySelected: Boolean = false,
    /** “Activity”: the newest event, a row that opens the Event log; null hides it. */
    activity: SetupUi? = null,
    onActivity: () -> Unit = {},
    setupFirst: Boolean = false,
) {
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp + LocalTabBarInset.current),
    ) {
        NavRow { SettingsButton(onSettings) }
        LargeTitle("Link", subtitle = state.headLine)
        HealthCard(state.card, onHealth)
        val tiles: @Composable () -> Unit = {
            if (state.tiles.isNotEmpty()) {
                GroupLabel("On your line", big = true)
                SegGroup {
                    state.tiles.forEach { tile ->
                        row { shape ->
                            val ios = LinkTheme.ios
                            SegItem(
                                tile.id.title, shape, subtitle = tile.note, minHeight = 48.dp,
                                leading = { LineStatusIcon(tileIcon(tile.id), tile.on) },
                                trailing = {
                                    if (tile.pending) {
                                        androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    } else {
                                        Text(tile.state, style = IosType.subheadline.tabular(), color = ios.secondaryLabel)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        val setup: @Composable () -> Unit = {
            GroupLabel("Your setup", big = true)
            SegGroup {
                state.server?.let { s ->
                    row { shape -> SetupRow(Icons.Filled.Dns, LinkTheme.ios.indigo, "Link server", s, shape) }
                }
                state.gateway?.let { g ->
                    row { shape -> SetupRow(Icons.Filled.Smartphone, LinkTheme.ios.teal, "Link Gateway", g, shape) }
                }
                state.phones?.let { p ->
                    row { shape ->
                        SetupRow(Icons.Filled.Devices, MaterialTheme.colorScheme.primary, "Phones", p, shape)
                    }
                }
                activity?.let { a ->
                    row { shape ->
                        SetupRow(Icons.Filled.History, LinkTheme.ios.orange, "Activity", a, shape, onActivity, selected = activitySelected)
                    }
                }
            }
        }
        if (setupFirst) {
            setup()
            tiles()
        } else {
            tiles()
            setup()
        }
    }
}

/** A tone's colour on the Link tab: the tint when fine (never green), orange to check, red for a problem. */
@Composable
internal fun toneTint(tone: Tone): Color = when (tone) {
    Tone.GOOD -> MaterialTheme.colorScheme.primary
    Tone.WARN -> LinkTheme.ios.orange
    Tone.BAD -> LinkTheme.ios.red
    Tone.NONE -> LinkTheme.ios.gray
}

/**
 * The widget that answers “do calls work?” (the board's `.hero`): a soft gradient of the health's
 * colour, its round mark, the title and line, and the chain Phones · Server · Pixel · Line as white
 * circles on a line. A part with a problem turns orange or red.
 */
@Composable
private fun HealthCard(card: LinkHealth.Card, onOpen: () -> Unit) {
    val ios = LinkTheme.ios
    val (accent, glyph) = when (card.overall) {
        LinkHealth.Overall.GOOD -> ios.tint to Icons.Rounded.Check
        LinkHealth.Overall.CHECK -> ios.orange to Icons.Rounded.PriorityHigh
        LinkHealth.Overall.PROBLEM -> ios.red to Icons.Rounded.PriorityHigh
        LinkHealth.Overall.UNKNOWN -> ios.gray to Icons.Rounded.QuestionMark
    }
    val base = cardColor()
    val strength = if (ios.dark) 0.26f else 0.14f
    val top = lerp(base, accent, strength)
    val middle = lerp(base, accent, strength * 0.35f)
    val shape = RoundedCornerShape(Kit.GroupCorner)
    Column(
        Modifier
            .padding(start = Seg.Side, end = Seg.Side, top = 6.dp)
            .fillMaxWidth()
            .clip(shape)
            .drawBehind {
                // The board's 155° gradient: down and a little to the right.
                val dir = Offset(0.4226f, 0.9063f)
                val half = (size.width * dir.x + size.height * dir.y) / 2f
                val c = Offset(size.width / 2f, size.height / 2f)
                drawRect(Brush.linearGradient(0f to top, 0.45f to middle, 0.75f to base, start = c - dir * half, end = c + dir * half))
            }
            .border(0.5.dp, accent.copy(alpha = 0.2f), shape)
            .clickable(onClickLabel = "Open Status", role = Role.Button, onClick = onOpen)
            .padding(start = 16.dp, end = 14.dp, top = 16.dp, bottom = 14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.semantics(mergeDescendants = true) {},
        ) {
            Box(
                Modifier
                    .shadow(8.dp, CircleShape, ambientColor = Color.Transparent, spotColor = accent)
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(accent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(glyph, contentDescription = null, tint = if (accent == ios.tint) ios.onTint else Color.White, modifier = Modifier.size(24.dp))
            }
            Column {
                Text(card.title, style = IosType.title3.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp), color = ios.label)
                Text(card.line, style = IosType.footnote, color = ios.secondaryLabel, modifier = Modifier.padding(top = 1.dp))
            }
        }
        if (card.nodes.isNotEmpty()) Chain(card.nodes)
    }
}

/** The chain: a node per part, evenly spread, on a line from the first to the last. */
@Composable
private fun Chain(nodes: List<LinkHealth.Node>) {
    val segments = nodes.zipWithNext { a, b -> lineTint(worse(a.tone, b.tone)) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 16.dp)
            .drawBehind {
                val step = size.width / nodes.size
                val y = NODE.toPx() / 2f
                segments.forEachIndexed { i, color ->
                    drawLine(color, Offset(step * (i + 0.5f), y), Offset(step * (i + 1.5f), y), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                }
            },
        verticalAlignment = Alignment.Top,
    ) {
        nodes.forEach { node -> ChainNode(node, Modifier.weight(1f)) }
    }
}

private val NODE = 40.dp

/** The worse of two tones (a line between a good part and a bad one is bad). */
private fun worse(a: Tone, b: Tone): Tone {
    fun rank(t: Tone) = when (t) {
        Tone.GOOD -> 0
        Tone.NONE -> 1
        Tone.WARN -> 2
        Tone.BAD -> 3
    }
    return if (rank(a) >= rank(b)) a else b
}

@Composable
private fun lineTint(tone: Tone): Color = toneTint(tone).copy(alpha = if (tone == Tone.NONE) 0.3f else 0.42f)

@Composable
private fun ChainNode(node: LinkHealth.Node, modifier: Modifier) {
    val ios = LinkTheme.ios
    val color = toneTint(node.tone)
    val bad = node.tone == Tone.BAD
    val icon: ImageVector = when (node.part) {
        LinkHealth.Part.PHONES -> Icons.Filled.Devices
        LinkHealth.Part.SERVER -> Icons.Filled.Dns
        LinkHealth.Part.PIXEL -> Icons.Filled.Smartphone
        LinkHealth.Part.LINE -> Icons.Filled.CellTower
    }
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .padding(bottom = 2.dp)
            .semantics(mergeDescendants = true) { contentDescription = "${node.part.title}: ${node.caption}" },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(NODE)
                .clip(CircleShape)
                .background(if (bad) color else if (ios.dark) ios.raised else Color.White)
                .border(1.5.dp, color.copy(alpha = if (bad) 1f else 0.4f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = if (bad) Color.White else color, modifier = Modifier.size(21.dp))
        }
        Text(
            node.part.title,
            style = IosType.caption.copy(fontWeight = FontWeight.SemiBold),
            color = ios.label,
            modifier = Modifier.padding(top = 5.dp),
            maxLines = 1,
        )
        Text(
            node.caption,
            style = IosType.caption2,
            color = if (node.tone == Tone.WARN || bad) color else ios.secondaryLabel,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}

@Composable
internal fun LineStatusIcon(icon: ImageVector, on: Boolean) {
    val ios = LinkTheme.ios
    IconSquare(icon, container = if (on) ios.tint else ios.gray)
}

fun tileIcon(id: LinkTiles.Id): ImageVector = when (id) {
    LinkTiles.Id.QUIET_HOURS -> Icons.Filled.Bedtime
    LinkTiles.Id.ASSISTANT -> Icons.Filled.SupportAgent
    LinkTiles.Id.TRANSCRIPTS -> Icons.AutoMirrored.Filled.Subject
    LinkTiles.Id.PIXEL_CALLS -> Icons.Filled.Call
    LinkTiles.Id.PIXEL_TEXTS -> Icons.Filled.Sms
}

/**
 * A row of Your setup: its coloured square, the title, its line, and the facts after the line
 * (the Gateway's bars, “78 %”); a fact that needs a look is orange or red.
 */
@Composable
private fun SetupRow(
    icon: ImageVector,
    square: Color,
    title: String,
    setup: SetupUi,
    shape: androidx.compose.ui.graphics.Shape,
    onClick: (() -> Unit)? = null,
    selected: Boolean = false,
) {
    val ios = LinkTheme.ios
    SegItem(
        title = title,
        subtitle = setup.line,
        shape = shape,
        onClick = onClick,
        onClickLabel = "Open $title",
        selected = selected,
        minHeight = 60.dp,
        leading = { IconSquare(icon, container = square) },
        below = if (setup.facts.isEmpty() && setup.bars == null) {
            null
        } else {
            {
                Row(
                    Modifier.padding(top = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    setup.bars?.let { SignalBars(it, height = 11.dp, color = MaterialTheme.colorScheme.primary) }
                    setup.facts.forEachIndexed { i, (text, tone) ->
                        if (i > 0 || setup.bars != null) Text("·", style = IosType.footnote, color = ios.tertiaryLabel)
                        Text(
                            text,
                            style = IosType.footnote.tabular(),
                            color = if (tone == Tone.WARN || tone == Tone.BAD) toneTint(tone) else ios.secondaryLabel,
                            maxLines = 1,
                        )
                    }
                }
            }
        },
        trailing = if (onClick != null) ({ Chevron() }) else null,
    )
}

/**
 * Edit Link tab: each row the server offers, shown or hidden, one place up or down.
 * The order and the hidden ones are this phone's (AppPrefs.linkTiles).
 */
@Composable
fun TileEditorSheet(
    layout: LinkTiles.Layout,
    offered: Set<LinkTiles.Id>,
    onMove: (LinkTiles.Id, Int) -> Unit,
    onToggle: (LinkTiles.Id) -> Unit,
) {
    LinkSheet("Link tab") {
        Text(
            "Choose which rows appear on the Link tab and in what order. Only this phone changes.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
        )
        val ids = layout.order.filter { it in offered }
        SegGroup(side = 16.dp) {
            ids.forEachIndexed { i, id ->
                row { shape ->
                    val shown = id !in layout.hidden
                    SegItem(
                        title = id.title,
                        subtitle = if (shown) "Shown" else "Hidden",
                        shape = shape,
                        minHeight = 60.dp,
                        leading = {
                            Box(Modifier.width(40.dp).alpha(if (shown) 1f else 0.38f), contentAlignment = Alignment.Center) {
                                Icon(tileIcon(id), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        },
                        trailing = {
                            Row {
                                IconButton(onClick = { onMove(id, -1) }, enabled = i > 0) {
                                    Icon(Icons.Filled.ArrowUpward, contentDescription = "Move ${id.title} up")
                                }
                                IconButton(onClick = { onMove(id, 1) }, enabled = i < ids.lastIndex) {
                                    Icon(Icons.Filled.ArrowDownward, contentDescription = "Move ${id.title} down")
                                }
                                IconButton(onClick = { onToggle(id) }) {
                                    Icon(
                                        if (shown) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                        contentDescription = if (shown) "Hide ${id.title}" else "Show ${id.title}",
                                    )
                                }
                            }
                        },
                    )
                }
            }
        }
        Spacer(Modifier.heightIn(min = 8.dp).widthIn(min = 1.dp))
    }
}

/** The facts under the Link server's row: only the checks that need a look (the calls, the line, the texts, storage). */
fun serverFacts(status: nl.digitalpals.link.api.StatusResponse): List<Pair<String, Tone>> = listOf(
    "Calls" to StatusRules.asterisk(status.server).tone,
    "Line" to StatusRules.line(status.line).tone,
    "Texts" to StatusRules.texts(status.line).tone,
    "Storage" to StatusRules.storage(status.server).tone,
).filter { (_, tone) -> tone == Tone.WARN || tone == Tone.BAD }
