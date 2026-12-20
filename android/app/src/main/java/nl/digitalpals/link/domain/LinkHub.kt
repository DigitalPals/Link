package nl.digitalpals.link.domain

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.api.GatewayHealth
import nl.digitalpals.link.api.GatewayRadio
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.LineHealth
import nl.digitalpals.link.api.PhoneHealth
import nl.digitalpals.link.api.ServerHealth
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.domain.StatusRules.Tone

/**
 * The Link tab's health card (docs/design/android-redesign, “Link”): one answer to “do calls
 * work?” from GET /v1/status (contract 4.11), with the chain Phones · Server · Pixel · Line.
 * Every colour comes from [StatusRules], so the card, the Status details and the iPhone agree.
 */
object LinkHealth {
    enum class Overall { GOOD, CHECK, PROBLEM, UNKNOWN }

    /** The four parts of the chain, in the card's order. */
    enum class Part(val title: String) { PHONES("Phones"), SERVER("Server"), PIXEL("Pixel"), LINE("Line") }

    data class Node(val part: Part, val caption: String, val tone: Tone)

    /** The card: [title] (“All good”), [line] under it, and the chain; no chain while nothing is known. */
    data class Card(val overall: Overall, val title: String, val line: String, val nodes: List<Node>)

    const val ALL_GOOD = "All good"
    const val CHECK = "Check"
    const val PROBLEM = "Problem"
    const val NOT_KNOWN = "Not known"

    /**
     * The card for Link's last answer. [notFound]: an older Link without the endpoint;
     * [unreachable] and [paused] as on Status; [stale]: the answer isn't current.
     */
    fun card(
        status: StatusResponse?,
        notFound: Boolean,
        unreachable: Boolean,
        paused: Boolean,
        stale: Boolean,
        serverNow: Instant,
        zone: ZoneId,
    ): Card {
        if (status == null) {
            return when {
                notFound -> Card(Overall.UNKNOWN, NOT_KNOWN, "Status needs a newer Link server", emptyList())
                paused -> Card(Overall.PROBLEM, PROBLEM, "This phone is paused on the server", emptyList())
                unreachable -> Card(Overall.PROBLEM, PROBLEM, "Can't reach the Link server", emptyList())
                else -> Card(Overall.UNKNOWN, NOT_KNOWN, "Checking…", emptyList())
            }
        }
        val nodes = nodes(status)
        if (stale && (unreachable || paused)) {
            val why = if (paused) "This phone is paused on the server" else "Can't reach the Link server"
            return Card(Overall.PROBLEM, PROBLEM, why, nodes)
        }
        val worst = nodes.map { it.tone }.let { tones ->
            when {
                Tone.BAD in tones -> Tone.BAD
                Tone.WARN in tones -> Tone.WARN
                else -> Tone.GOOD
            }
        }
        val calls = status.gateway.calls
        val texts = status.gateway.sms
        return when {
            worst == Tone.BAD -> Card(Overall.PROBLEM, PROBLEM, why(status, nodes, Tone.BAD, serverNow, zone), nodes)
            worst == Tone.WARN -> Card(Overall.CHECK, CHECK, why(status, nodes, Tone.WARN, serverNow, zone), nodes)
            calls != GatewayStatus.ROUTE_OFF && calls != GatewayStatus.ROUTE_READY ->
                Card(Overall.CHECK, CHECK, "Calls aren't available through the Pixel", nodes)
            texts != GatewayStatus.ROUTE_OFF && (texts != GatewayStatus.ROUTE_READY || status.line.sms != "ready") ->
                Card(Overall.CHECK, CHECK, "Texts aren't available through the Pixel", nodes)
            else -> Card(Overall.GOOD, ALL_GOOD, goodLine(status), nodes)
        }
    }

    /** The chain's four parts with their caption and colour. */
    fun nodes(status: StatusResponse): List<Node> = listOf(
        Node(Part.PHONES, phonesCaption(status.phones), StatusRules.phonesTone(status.phones)),
        Node(Part.SERVER, serverCaption(status.server, status.line), StatusRules.serverTone(status.server, status.line)),
        Node(Part.PIXEL, pixelCaption(status.gateway), StatusRules.pixelTone(status.gateway)),
        lineNode(status),
    )

    /** “2 ready”, “1 of 2 ready”. */
    fun phonesCaption(phones: List<PhoneHealth>): String {
        val ready = phones.count { it.pushReady }
        return when {
            phones.isEmpty() -> "None"
            ready == phones.size -> "$ready ready"
            else -> "$ready of ${phones.size} ready"
        }
    }

    fun serverCaption(server: ServerHealth, line: LineHealth): String = when (StatusRules.serverTone(server, line)) {
        Tone.BAD -> "Problem"
        Tone.WARN -> "Check"
        else -> "Running"
    }

    fun pixelCaption(gateway: GatewayHealth): String = when {
        !StatusRules.paired(gateway.state) -> "None"
        gateway.online -> "Online"
        else -> "Offline"
    }

    /** The mobile line: the Pixel's signal (“4G · good”). Calls and texts go only through the Pixel, so without one it is red. */
    private fun lineNode(status: StatusResponse): Node {
        val gateway = status.gateway
        val radio = gateway.radio
        val caption = when {
            !StatusRules.paired(gateway.state) -> "No Pixel"
            radio == null -> "Not known"
            radio.service != GatewayRadio.SERVICE_IN -> StatusRules.mobile(gateway).value
            else -> listOfNotNull(StatusRules.shortName(radio.rat), StatusRules.strength(radio.level).substringBefore(' ').lowercase()).joinToString(" · ")
        }
        return Node(Part.LINE, caption, StatusRules.mobileTone(gateway))
    }

    /** “Calls and texts work on both phones”. */
    fun goodLine(status: StatusResponse): String {
        val callsOff = status.gateway.calls == GatewayStatus.ROUTE_OFF
        val textsOff = status.gateway.sms == GatewayStatus.ROUTE_OFF
        if (callsOff && textsOff) return "Calls and texts are off"
        if (callsOff) return "Calls are off · Texts work"
        if (textsOff) return "Calls work · Texts are off"
        val what = "Calls and texts work"
        return when (status.phones.size) {
            0, 1 -> what
            2 -> "$what on both phones"
            else -> "$what on all ${status.phones.size} phones"
        }
    }

    /** What needs a look, for the first part of [tone] in the chain: “Pixel offline · last seen 13:56”. */
    private fun why(status: StatusResponse, nodes: List<Node>, tone: Tone, serverNow: Instant, zone: ZoneId): String {
        val part = nodes.first { it.tone == tone }.part
        val gateway = status.gateway
        val line = status.line
        val server = status.server
        return when (part) {
            Part.PHONES -> status.phones.firstOrNull { !it.pushReady }?.let { "${it.name} can't ring: push not set up" } ?: "A phone needs a look"
            Part.SERVER -> when {
                !server.ariConnected -> "Asterisk isn't connected"
                !server.storageWritable -> "The Link server can't save"
                line.registration == LineHealth.UNREGISTERED -> "The line isn't registered"
                line.issues.isNotEmpty() -> StatusRules.issues(line).first()
                line.sms == "unavailable" -> "Texts aren't working"
                else -> "The Link server needs a look"
            }
            Part.PIXEL -> when {
                !StatusRules.paired(gateway.state) -> "No Pixel paired"
                !gateway.online -> "Pixel offline" + (GatewayRules.lastSeenClock(gateway.lastSeenAt, serverNow, zone)?.let { " · last seen $it" } ?: "")
                gateway.calls == GatewayStatus.ROUTE_NOT_READY -> "The Pixel isn't ready for calls"
                gateway.sms == GatewayStatus.ROUTE_NOT_READY -> "The Pixel isn't ready for texts"
                StatusRules.temperature(gateway.battery).tone == Tone.WARN -> "The Pixel is warm · " + StatusRules.temperature(gateway.battery).value
                StatusRules.battery(gateway.battery).tone == Tone.WARN -> "The Pixel's battery is low · " + StatusRules.battery(gateway.battery).value
                else -> "Pixel battery · " + (StatusRules.batteryHealth(gateway.battery)?.value ?: "needs a look")
            }
            Part.LINE -> "Mobile line · " + StatusRules.mobile(gateway).value
        }
    }

    /** “At home · checked 4 s ago”: where this phone reaches Link, and how old the card is. */
    fun headLine(where: String, answeredAtMs: Long?, nowMs: Long): String {
        if (answeredAtMs == null) return where
        val age = Duration.ofMillis((nowMs - answeredAtMs).coerceAtLeast(0))
        val ago = when {
            age.seconds < 60 -> "${age.seconds} s ago"
            age.toMinutes() < 60 -> "${age.toMinutes()} min ago"
            else -> "${age.toHours()} h ago"
        }
        return "$where · checked $ago"
    }
}

/**
 * The Link tab's shared-control tiles: which there are, their order and which are hidden, as this
 * phone keeps them (AppPrefs.linkTiles, “quiet_hours,-assistant,…”: a leading `-` hides one).
 * A tile shows only while the server offers its feature.
 */
object LinkTiles {
    enum class Id(val key: String, val title: String) {
        QUIET_HOURS("quiet_hours", "Quiet hours"),
        ASSISTANT("assistant", "Assistant"),
        TRANSCRIPTS("transcripts", "Transcripts"),
        PIXEL_CALLS("pixel_calls", "Pixel calls"),
        PIXEL_TEXTS("pixel_texts", "Pixel texts"),
    }

    data class Layout(val order: List<Id>, val hidden: Set<Id>) {
        val shown: List<Id> get() = order.filter { it !in hidden }
    }

    val DEFAULT = Layout(Id.entries.toList(), emptySet())

    /** Unknown keys are dropped; tiles the text doesn't name (a newer app) go at the end, shown. */
    fun parse(text: String?): Layout {
        if (text.isNullOrBlank()) return DEFAULT
        val order = ArrayList<Id>()
        val hidden = HashSet<Id>()
        for (part in text.split(',')) {
            val p = part.trim()
            val off = p.startsWith("-")
            val id = Id.entries.firstOrNull { it.key == p.removePrefix("-") } ?: continue
            if (id in order) continue
            order += id
            if (off) hidden += id
        }
        Id.entries.forEach { if (it !in order) order += it }
        return Layout(order, hidden)
    }

    fun encode(layout: Layout): String = layout.order.joinToString(",") { if (it in layout.hidden) "-${it.key}" else it.key }

    /**
     * [id] one place earlier ([by] = -1) or later (+1) among the tiles in [among] (the ones the
     * server offers, which the editor shows); nothing at the ends.
     */
    fun move(layout: Layout, id: Id, by: Int, among: Set<Id> = Id.entries.toSet()): Layout {
        val i = layout.order.indexOf(id)
        if (i < 0 || by == 0) return layout
        val step = if (by < 0) -1 else 1
        var j = i + step
        while (j in layout.order.indices && layout.order[j] !in among) j += step
        if (j !in layout.order.indices) return layout
        val order = layout.order.toMutableList()
        order[i] = order[j]
        order[j] = id
        return layout.copy(order = order)
    }

    fun toggle(layout: Layout, id: Id): Layout =
        layout.copy(hidden = if (id in layout.hidden) layout.hidden - id else layout.hidden + id)
}
