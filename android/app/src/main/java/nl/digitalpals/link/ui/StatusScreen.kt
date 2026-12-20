package nl.digitalpals.link.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhoneIphone
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.ZoneId
import nl.digitalpals.link.api.GatewayHealth
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.domain.GatewayRules
import nl.digitalpals.link.domain.StatusRules
import nl.digitalpals.link.domain.StatusRules.Tone
import nl.digitalpals.link.store.StatusController
import nl.digitalpals.link.store.StatusState
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.ui.theme.tabular

// ---- the signal bars ----------------------------------------------------------------------------

/**
 * The Pixel's reception: four rising bars with [StatusRules.Bars.bars] filled, its network
 * (“4G”) before them, a slash for no service, dimmed when not current.
 */
@Composable
fun SignalBars(
    bars: StatusRules.Bars,
    modifier: Modifier = Modifier,
    height: Dp = 16.dp,
    label: Boolean = true,
    /** The lit bars' colour (the label's too); grey by default. */
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    /** What's behind the bars, for the no-service slash's gap. */
    behind: Color = MaterialTheme.colorScheme.surface,
) {
    val on = color
    val off = if (color == MaterialTheme.colorScheme.onSurfaceVariant) on.copy(alpha = 0.28f) else LinkTheme.ios.switchOff
    val surface = behind
    Row(
        modifier.alpha(if (bars.dim) DIM else 1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(height / 5),
    ) {
        if (label && bars.label != null) {
            Text(
                bars.label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold, fontSize = (height.value * 0.75f).sp),
                color = on,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        Canvas(Modifier.size(width = height * 1.15f, height = height)) {
            val count = 4
            val gap = size.width * 0.1f
            val w = (size.width - gap * (count - 1)) / count
            for (i in 0 until count) {
                val h = size.height * (i + 1) / count
                drawRoundRect(
                    color = if (i < bars.bars) on else off,
                    topLeft = Offset(i * (w + gap), size.height - h),
                    size = Size(w, h),
                    cornerRadius = CornerRadius(w * 0.3f),
                )
            }
            if (bars.noService) {
                val stroke = size.height * 0.13f
                drawLine(surface, Offset(0f, 0f), Offset(size.width, size.height), strokeWidth = stroke * 2.2f, cap = StrokeCap.Round)
                drawLine(on, Offset(0f, 0f), Offset(size.width, size.height), strokeWidth = stroke, cap = StrokeCap.Round)
            }
        }
    }
}

// ---- the Status screen -------------------------------------------------------------------------

/** Status with the controller and a clock. */
@Composable
fun StatusRoute(controller: StatusController, zone: ZoneId, onBack: (() -> Unit)?, modifier: Modifier = Modifier) {
    val state by controller.state.collectAsStateWithLifecycle()
    val now = rememberClock(ticking = true)
    StatusScreen(state, now, zone, onBack, modifier)
}

/**
 * Link's health on one page (contract 4.11): the mobile line through the Pixel, the Pixel
 * itself, the Link server and every phone. Each part is green, amber or red, in words too.
 */
@Composable
fun StatusScreen(state: StatusState, nowMs: Long, zone: ZoneId, onBack: (() -> Unit)?, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize()) {
        TopBar("Status", onBack = onBack, large = true)
        val status = state.status
        when {
            status == null && state.notFound -> EmptyState(
                Icons.Filled.Info,
                "Status needs a newer Link server",
                Modifier.weight(1f),
                body = "Update the call service on the server to see it here.",
            )
            status == null && (state.unreachable || state.paused) -> EmptyState(
                Icons.Filled.CloudOff,
                if (state.paused) "This phone is paused" else "Can't reach Link",
                Modifier.weight(1f),
                body = if (state.paused) "Status shows again when the server turns this phone back on." else "Status shows when Link answers. This phone may be away from home without Tailscale.",
            )
            status == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading" })
            }
            else -> ScrollFill(Modifier.weight(1f), maxContentWidth = 640.dp, contentPadding = PaddingValues(bottom = 20.dp)) {
                Loaded(state, status, nowMs, zone)
            }
        }
    }
}

@Composable
private fun Loaded(state: StatusState, status: StatusResponse, nowMs: Long, zone: ZoneId) {
    val serverNow = state.serverNow(nowMs)
    val stale = state.stale(nowMs)
    if (stale) {
        val at = state.answeredAtMs?.let { GatewayRules.lastSeenClock(java.time.Instant.ofEpochMilli(it + state.offsetMs).toString(), serverNow, zone) }
        ToneCard(CardTone.WARN, Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp)) {
            BannerText(
                Icons.Filled.Warning,
                "Not current",
                when {
                    state.paused -> "This phone is paused on the server."
                    at != null -> "Link hasn't answered since $at. This is what it said then."
                    else -> "Link hasn't answered lately."
                },
            )
        }
    }
    val dim = Modifier.alpha(if (stale) DIM else 1f)
    Column(dim) {
        MobileSection(status.gateway, serverNow)
        PixelSection(status.gateway, serverNow, zone)
        ServerSection(status, serverNow, zone)
        Header("Phones", StatusRules.phonesTone(status.phones))
        SectionCard(
            MaterialTheme.colorScheme.primary,
            status.phones.map { p -> StatusRules.phone(p) to if (p.platform == "ios") Icons.Filled.PhoneIphone else Icons.Filled.PhoneAndroid },
        )
    }
}

@Composable
private fun MobileSection(gateway: GatewayHealth, serverNow: java.time.Instant) {
    val head = StatusRules.mobile(gateway)
    Header("Mobile line", head.tone)
    val bars = StatusRules.bars(gateway, stale = false)
    Row(
        Modifier
            .padding(horizontal = Seg.Side)
            .fillMaxWidth()
            .clip(RoundedCornerShape(Kit.GroupCorner))
            .background(cardColor())
            .padding(16.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (bars != null) SignalBars(bars, height = 26.dp, color = MaterialTheme.colorScheme.primary, behind = cardColor())
        Column(Modifier.weight(1f)) {
            Text(head.value, style = IosType.body.copy(fontWeight = FontWeight.Medium), color = LinkTheme.ios.label)
            StatusRules.details(gateway.radio)?.let {
                Text(it, style = IosType.footnote, color = LinkTheme.ios.secondaryLabel)
            }
        }
    }
}

/** Which part of [PixelHealthCards] to draw: the three widgets, the 24-hour chart, or both. */
enum class PixelPart { ALL, WIDGETS, CHART }

/**
 * The Pixel on its Gateway page (the board's `.wg3` and `.chart`): Signal, Battery and Heat as
 * three widgets, then the mobile line's last 24 hours as bars, blue in service, orange when weak
 * and red without service. Nothing without a paired Pixel.
 */
@Composable
fun PixelHealthCards(
    state: StatusState,
    nowMs: Long,
    modifier: Modifier = Modifier,
    part: PixelPart = PixelPart.ALL,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val status = state.status ?: return
    val gateway = status.gateway
    if (!StatusRules.paired(gateway.state)) return
    val serverNow = state.serverNow(nowMs)
    val stale = state.stale(nowMs)
    Column(modifier.alpha(if (stale) DIM else 1f)) {
        if (part != PixelPart.CHART) PixelWidgets(gateway)
        if (part != PixelPart.WIDGETS) PixelChart(gateway, serverNow, zone)
    }
}

@Composable
private fun PixelWidgets(gateway: GatewayHealth) {
    val ios = LinkTheme.ios
    val tint = MaterialTheme.colorScheme.primary
    Row(
        Modifier
            .padding(start = Seg.Side, end = Seg.Side, top = 4.dp)
            .fillMaxWidth()
            .height(IntrinsicSize.Max),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        val radio = gateway.radio
        val inService = radio != null && radio.service == nl.digitalpals.link.api.GatewayRadio.SERVICE_IN
        val bars = StatusRules.bars(gateway, stale = false)
        WidgetCard(
            label = "Signal",
            value = radio?.takeIf { inService }?.rat?.let(StatusRules::shortName) ?: "–",
            note = if (inService) {
                listOfNotNull(StatusRules.strength(radio!!.level).removeSuffix(" signal"), radio.rsrp?.let { "${minus(it)} dBm" }).joinToString(" · ")
            } else {
                StatusRules.mobile(gateway).value
            },
            modifier = Modifier.weight(1f).fillMaxHeight(),
            valueAccessory = bars?.let { { SignalBars(it, height = 15.dp, label = false, color = tint, behind = cardColor()) } },
        )
        val battery = gateway.battery
        val charge = StatusRules.battery(battery).value.substringAfter(" · ", "")
        WidgetCard(
            label = "Battery",
            value = battery?.let { "${it.percent} %" } ?: "–",
            note = listOfNotNull(charge.ifBlank { null }, battery?.careLimitPercent?.let { "stops at $it %" })
                .joinToString(" · ")
                .replaceFirstChar { it.uppercase() }
                .ifBlank { StatusRules.battery(battery).value },
            modifier = Modifier.weight(1f).fillMaxHeight(),
            accessory = { BatteryRing(battery?.percent, low = StatusRules.battery(battery).tone == Tone.WARN) },
        )
        val temp = StatusRules.temperature(battery)
        WidgetCard(
            label = "Heat",
            value = if (battery == null) "–" else temp.value,
            note = when (temp.tone) {
                Tone.WARN -> "Warm"
                Tone.BAD -> "Hot"
                Tone.GOOD -> "Normal"
                Tone.NONE -> "Not reported"
            },
            valueColor = if (temp.tone == Tone.WARN || temp.tone == Tone.BAD) toneTint(temp.tone) else ios.label,
            modifier = Modifier.weight(1f).fillMaxHeight(),
        )
    }
}

/** A real minus sign before a negative figure. */
private fun minus(n: Int): String = if (n < 0) "\u2212${-n}" else "$n"

/** One bar of the chart: half an hour, its worst state, and how strong the signal stayed. */
private data class ChartBar(val tone: Tone?, val level: Int)

/** The last 24 hours in 48 half-hour bars, from the strip's 288 five-minute slots. */
private fun chartBars(history: List<nl.digitalpals.link.api.GatewayRadioBucket>, serverNow: java.time.Instant): List<ChartBar> {
    val slots = StatusRules.strip(history, serverNow)
    val per = slots.size / 48
    val bucket = 5 * 60_000L
    val end = serverNow.toEpochMilli() - serverNow.toEpochMilli().mod(bucket)
    val start = end - (slots.size - 1) * bucket
    val lows = arrayOfNulls<Int>(slots.size)
    for (b in history) {
        val at = runCatching { java.time.Instant.parse(b.at).toEpochMilli() }.getOrNull() ?: continue
        val i = ((at - start) / bucket).toInt()
        if (at >= start && i in lows.indices) lows[i] = b.low
    }
    return (0 until 48).map { bar ->
        val range = bar * per until (bar + 1) * per
        val tones = range.mapNotNull { slots[it] }
        val tone = when {
            Tone.BAD in tones -> Tone.BAD
            Tone.WARN in tones -> Tone.WARN
            tones.isNotEmpty() -> Tone.GOOD
            else -> null
        }
        ChartBar(tone, range.mapNotNull { lows[it] }.minOrNull() ?: 0)
    }
}

/** The mobile line's last 24 hours (the board's `.chart`), read out as the strip's summary. */
@Composable
private fun PixelChart(gateway: GatewayHealth, serverNow: java.time.Instant, zone: ZoneId) {
    val ios = LinkTheme.ios
    val tint = MaterialTheme.colorScheme.primary
    val bars = remember(gateway.radioHistory, serverNow.epochSecond / 300) { chartBars(gateway.radioHistory, serverNow) }
    val summary = StatusRules.stripSummary(gateway.radioHistory, serverNow, zone)
    GroupLabel("Today")
    GroupCard(padding = 14.dp) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text("Mobile line", style = IosType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = ios.label, modifier = Modifier.weight(1f))
            Text("Last 24 hours", style = IosType.caption, color = ios.secondaryLabel)
        }
        val track = ios.switchOff
        val red = ios.red
        val orange = ios.orange
        Canvas(
            Modifier
                .padding(top = 10.dp)
                .fillMaxWidth()
                .height(44.dp)
                .semantics { contentDescription = summary },
        ) {
            val gap = 2.dp.toPx()
            val w = (size.width - gap * (bars.size - 1)) / bars.size
            val r = CornerRadius(1.5.dp.toPx())
            bars.forEachIndexed { i, b ->
                val x = i * (w + gap)
                when (b.tone) {
                    null -> drawRoundRect(track, Offset(x, size.height * 0.82f), Size(w, size.height * 0.18f), r)
                    Tone.BAD -> {
                        // No service: the whole height, striped red.
                        var y = 0f
                        val stripe = 3.dp.toPx()
                        while (y < size.height) {
                            drawRect(red.copy(alpha = 0.75f), Offset(x, y), Size(w, minOf(stripe, size.height - y)))
                            y += stripe + 2.dp.toPx()
                        }
                    }
                    Tone.WARN -> {
                        val h = size.height * (0.22f + 0.08f * b.level.coerceIn(0, 2))
                        drawRoundRect(orange, Offset(x, size.height - h), Size(w, h), r)
                    }
                    else -> {
                        val h = size.height * (0.55f + 0.15f * (b.level.coerceIn(2, 4) - 2) + 0.15f)
                        drawRoundRect(tint.copy(alpha = 0.85f), Offset(x, size.height - h.coerceAtMost(size.height)), Size(w, h.coerceAtMost(size.height)), r)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 5.dp).clearAndSetSemantics {}) {
            Text("24 h ago", style = IosType.caption2.tabular(), color = ios.secondaryLabel, modifier = Modifier.weight(1f))
            Text("Now", style = IosType.caption2, color = ios.secondaryLabel)
        }
        Row(
            Modifier.padding(top = 7.dp).clearAndSetSemantics {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            val gaps = bars.any { it.tone == Tone.BAD }
            Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(if (gaps) red else tint))
            Text(summary, style = IosType.caption, color = ios.secondaryLabel, modifier = Modifier.weight(1f, fill = false))
            if (bars.any { it.tone == Tone.WARN }) {
                Box(Modifier.padding(start = 6.dp).size(8.dp).clip(RoundedCornerShape(2.dp)).background(orange))
                Text("Weak", style = IosType.caption, color = ios.secondaryLabel)
            }
        }
    }
}

/** [PixelHealthCards] kept current by the controller (it reads every 5 s while the Gateway page shows). */
@Composable
fun PixelHealthEntry(controller: StatusController, part: PixelPart = PixelPart.ALL) {
    val state by controller.state.collectAsStateWithLifecycle()
    PixelHealthCards(state, System.currentTimeMillis(), part = part)
}

/** The battery as a ring filled to its level: blue, orange when low. */
@Composable
private fun BatteryRing(percent: Int?, low: Boolean = false) {
    val track = LinkTheme.ios.switchOff
    val fill = if (low) LinkTheme.ios.orange else MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(18.dp)) {
        val stroke = size.minDimension * 0.2f
        val inset = stroke / 2
        val arcSize = Size(size.width - stroke, size.height - stroke)
        drawArc(track, 0f, 360f, useCenter = false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(stroke))
        if (percent != null) {
            drawArc(fill, -90f, 360f * percent.coerceIn(0, 100) / 100f, useCenter = false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
        }
    }
}

@Composable
private fun PixelSection(gateway: GatewayHealth, serverNow: java.time.Instant, zone: ZoneId) {
    Header("Pixel", StatusRules.pixelTone(gateway))
    if (!StatusRules.paired(gateway.state)) {
        Note("Calls and texts need a Pixel. Pair one in Settings › Pixel Gateway.")
        return
    }
    SectionCard(
        LinkTheme.ios.teal,
        buildList {
            add(StatusRules.pixel(gateway, serverNow, zone) to Icons.Filled.Smartphone)
            add(StatusRules.route("Calls", gateway.calls) to Icons.Filled.Call)
            add(StatusRules.route("Texts", gateway.sms) to Icons.Filled.Sms)
            if (gateway.online) {
                add(StatusRules.battery(gateway.battery) to Icons.Filled.BatteryStd)
                StatusRules.batteryHealth(gateway.battery)?.let { add(it to Icons.Filled.HealthAndSafety) }
                add(StatusRules.temperature(gateway.battery) to Icons.Filled.Thermostat)
            }
            add(StatusRules.Row("Version", GatewayRules.version(gateway.appVersion)) to Icons.Filled.Info)
        },
    )
}

@Composable
private fun ServerSection(status: StatusResponse, serverNow: java.time.Instant, zone: ZoneId) {
    val server = status.server
    val line = status.line
    Header("Link server", StatusRules.serverTone(server, line))
    SectionCard(
        LinkTheme.ios.indigo,
        listOf(
            StatusRules.Row("Version", "Link ${server.version} · ${StatusRules.upSince(server, serverNow, zone).replaceFirstChar { it.lowercase() }}") to Icons.Filled.Dns,
            StatusRules.asterisk(server) to Icons.Filled.Link,
            StatusRules.storage(server) to Icons.Filled.Save,
            StatusRules.line(line) to Icons.Filled.Call,
            StatusRules.texts(line) to Icons.Filled.Sms,
            StatusRules.Row("Calls now", server.activeCalls.toString()) to Icons.Filled.History,
        ),
    )
    StatusRules.issues(line).forEach { text ->
        ToneCard(CardTone.WARN, Modifier.padding(start = Seg.Side, end = Seg.Side, top = 8.dp)) {
            BannerText(Icons.Filled.Warning, null, text)
        }
    }
}

/** A section's title and, at its end, its colour in words with a dot. */
@Composable
private fun Header(title: String, tone: Tone) {
    val word = toneWord(tone)
    GroupLabel(title, aside = word, asideColor = toneTint(tone))
}

/** A section's rows as one grouped list: a square in [square]'s colour, the row, and its mark. */
@Composable
private fun SectionCard(square: Color, rows: List<Pair<StatusRules.Row, ImageVector>>) {
    SegGroup {
        rows.forEach { (r, icon) ->
            row { shape ->
                SegItem(
                    title = r.title,
                    shape = shape,
                    subtitle = r.value,
                    modifier = Modifier.semantics(mergeDescendants = true) {},
                    leading = { IconSquare(icon, container = square) },
                    trailing = if (r.tone == Tone.NONE) null else ({ ToneMark(r.tone) }),
                )
            }
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        style = IosType.footnote,
        color = LinkTheme.ios.secondaryLabel,
        modifier = Modifier.padding(horizontal = Seg.Side + 16.dp, vertical = 4.dp),
    )
}

/** A row's state at its end: a blue check, an orange or a red mark, said in words too. */
@Composable
private fun ToneMark(tone: Tone) {
    val icon = when (tone) {
        Tone.GOOD -> Icons.Filled.CheckCircle
        Tone.WARN -> Icons.Filled.Warning
        else -> Icons.Filled.Error
    }
    Icon(icon, contentDescription = toneWord(tone), tint = toneTint(tone), modifier = Modifier.size(22.dp))
}

private fun toneWord(tone: Tone): String? = when (tone) {
    Tone.GOOD -> "OK"
    Tone.WARN -> "Check"
    Tone.BAD -> "Problem"
    Tone.NONE -> null
}

/** Not current: the last answer, faded. */
private const val DIM = 0.45f
