package nl.digitalpals.link.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Subject
import androidx.compose.material.icons.filled.ArrowBackIosNew
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.SupportAgent
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.api.AiStatus
import nl.digitalpals.link.domain.AiRules
import nl.digitalpals.link.domain.ContactSearch
import nl.digitalpals.link.domain.QuietHoursRules
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme

internal const val SETTINGS = "Settings"

private data class Setting(
    val page: Opened,
    val title: String,
    val icon: ImageVector,
    val color: Color,
    val hint: String,
    val value: String? = null,
    val warning: Boolean = false,
    val locked: Boolean = false,
    val keywords: String = "",
)

/** Only index labels and feature names. Never send this search to the history or WhatsApp APIs. */
@Composable
internal fun SettingsDirectory(
    phone: ThisPhoneUiState,
    shared: SettingsState,
    onOpen: (Opened) -> Unit,
    onBack: () -> Unit,
    query: String = "",
    onQuery: (String) -> Unit = {},
    current: Opened? = null,
    aiStatus: AiStatus? = null,
    whatsapp: Boolean = false,
    phones: Boolean = true,
    gateway: Boolean = true,
    pixelState: String? = null,
    serverState: String? = null,
) {
    val ios = LinkTheme.ios
    val focus = LocalFocusManager.current
    val largeText = LocalDensity.current.fontScale >= 1.2f
    var searching by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    LaunchedEffect(query) { if (query.isNotEmpty()) scroll.scrollTo(0) }
    val words = remember(query) { ContactSearch.fold(query).split(' ') }
    val local = buildList {
        val issue = phone.pinMismatch || phone.paused || phone.reachable == false || phone.sipOk == false || phone.pushRegistered == false
        add(Setting(Opened.Local.CONNECTION, Opened.Local.CONNECTION.title, Icons.Filled.Wifi, ios.tint,
            "Server address, connection check", if (issue) "Check" else phone.serverKind, issue,
            keywords = "home network tailscale push SIP key reachable"))
        val permissions = !phone.fullScreenAllowed || !phone.batteryUnrestricted
        add(Setting(Opened.Local.RINGING, Opened.Local.RINGING.title, Icons.Filled.NotificationsActive, ios.red,
            "Full-screen calls, battery, speaker when unfolded or half-folded", if (permissions) "Check" else null, permissions,
            keywords = "fold sound permissions audio"))
        val app = "Contacts, colours, updates, Link tab, sign out"
        add(Setting(Opened.Local.APP, Opened.Local.APP.title, Icons.Filled.Tune, ios.gray,
            if (whatsapp) "$app, WhatsApp notifications and reply suggestions" else app,
            keywords = "about version wallpaper licences licenses permissions"))
    }
    val all = buildList {
        shared.shown?.takeIf { shared.available }?.let {
            add(Setting(Opened.QuietHours, "Quiet hours", Icons.Filled.Bedtime, ios.indigo,
                "Schedule, night calls, favourites", QuietHoursRules.summary(it), keywords = "silent ringing do not disturb sleep"))
        }
        shared.shownReceptionist?.let {
            add(Setting(Opened.Assistant, "Assistant", Icons.Filled.SupportAgent, ios.purple,
                "Missed calls, spam, voice", if (it.enabled) "After ${ReceptionistRules.seconds(it.answerAfterS)}" else "Off",
                keywords = "answer after delay receptionist"))
        }
        shared.shownTranscripts?.let {
            add(Setting(Opened.Transcripts, "Transcripts", Icons.AutoMirrored.Filled.Subject, ios.teal,
                "Record calls, summaries, vocabulary", if (it.enabled) "On" else "Off", keywords = "transcription notes transcribe"))
        }
        if (shared.shownAi != null || aiStatus != null) {
            val warning = AiRules.rowWarnings(aiStatus, shared.shownAi).isNotEmpty()
            add(Setting(Opened.Ai, AiRules.PAGE, Icons.Filled.AutoAwesome, ios.tint,
                "Call rules, known numbers, retention, cost, budget",
                if (warning || aiStatus != null) AiRules.rowLine(aiStatus, shared.shownAi) else null,
                warning = warning, keywords = "favourites costs OpenAI"))
        }
        if (whatsapp) add(Setting(Opened.WaPage, "WhatsApp account", Icons.AutoMirrored.Filled.Chat, ios.teal,
            "Pair, pause, read receipts, recover sending, unlink", locked = true, keywords = "messages QR"))
    }
    val devices = buildList {
        if (phones) add(Setting(Opened.Phones, "Manage phones", Icons.Filled.Devices, ios.tint,
            "Add, rename, disable or remove a phone", locked = true, keywords = "pair PIN code devices enable iPhone Fold"))
        if (gateway) add(Setting(Opened.Gateway, "Pixel Gateway", Icons.Filled.Smartphone, ios.teal,
            "Link Gateway, calls, texts, battery care, charging, logs, remote control, timing", pixelState))
        add(Setting(Opened.Server, "Link server", Icons.Filled.Dns, ios.indigo,
            "Health, app releases, backups, event log, restarts", serverState, keywords = "activity maintenance Asterisk status"))
    }
    val groups = listOf(Triple(THIS_PHONE, phone.deviceName, local), Triple("All phones", "Shared via Link", all),
        Triple("Devices & server", null, devices))
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlassIconButton(Icons.Filled.ArrowBackIosNew, "Back", onBack)
            Text(SETTINGS, style = IosType.title1.copy(fontWeight = FontWeight.Bold), color = ios.label, modifier = Modifier.semantics { heading() })
        }
        SearchPill(
            query, active = searching || query.isNotEmpty(), placeholder = "Search settings",
            onActivate = { searching = true }, onQuery = onQuery, onClose = { onQuery(""); searching = false },
            modifier = Modifier.padding(horizontal = Seg.Side), showBack = false,
        )
        Column(Modifier.weight(1f).verticalScroll(scroll).padding(bottom = 24.dp)) {
            if (shared.paused) {
                GroupFooter("This phone is paused. Shared settings may be out of date.")
            } else if (shared.unreachable) {
                GroupFooter("Can’t reach Link. Shared settings may be out of date.")
            }
            var empty = true
            groups.forEach { (title, aside, entries) ->
                val rows = entries.filter { item ->
                    val text = ContactSearch.fold("${item.title} ${item.hint} ${item.keywords}")
                    words.all(text::contains)
                }
                if (rows.isEmpty()) return@forEach
                empty = false
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 17.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(title, style = IosType.headline, color = ios.label, modifier = Modifier.semantics { heading() })
                    if (aside != null) Text(aside, style = IosType.footnote, color = ios.secondaryLabel,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 6.dp))
                }
                SegGroup {
                    rows.forEach { item ->
                        row { shape ->
                            val active = item.page == current
                            val note = when {
                                query.isNotBlank() -> item.hint
                                largeText || item.page == Opened.Ai -> item.value
                                else -> null
                            }
                            val color = if (item.warning) ios.orange else if (active) ios.tint else ios.secondaryLabel
                            SegItem(
                                item.title, shape, icon = item.icon, iconTint = item.color, selected = active,
                                minHeight = 48.dp, modifier = Modifier.semantics { selected = active },
                                subtitle = note, subtitleColor = color,
                                onClick = { focus.clearFocus(); onOpen(item.page) },
                                onClickLabel = "Open ${item.title}",
                                trailing = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (item.locked) {
                                            Icon(
                                                Icons.Filled.Lock,
                                                if (item.page == Opened.Phones) "Asks for your screen lock" else "Screen lock required for changes",
                                                tint = ios.secondaryLabel, modifier = Modifier.size(16.dp),
                                            )
                                        }
                                        if (note == null && item.value != null) {
                                            Text(item.value, style = IosType.footnote, color = color)
                                        }
                                        Chevron()
                                    }
                                },
                            )
                        }
                    }
                }
            }
            if (empty) GroupFooter("No settings found")
        }
    }
}
