package nl.digitalpals.link.api

import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** One server-sent event (contract section 6). */
data class SseEvent(val id: String?, val event: String, val data: String)

/**
 * Line parser for text/event-stream: `id:`, `event:` and `data:` fields, `:`
 * comments (the 15 s pings), and a blank line ending each event.
 */
class SseParser {
    private var id: String? = null
    private var event: String? = null
    private val data = StringBuilder()

    /** Feeds one line (without its line ending); returns an event when [line] completes one. */
    fun feed(line: String): SseEvent? {
        if (line.isEmpty()) {
            if (data.isEmpty() && event == null) return null
            val out = SseEvent(id, event ?: "message", data.toString())
            id = null; event = null; data.setLength(0)
            return out
        }
        if (line.startsWith(":")) return null
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        var value = if (colon < 0) "" else line.substring(colon + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "id" -> id = value
            "event" -> event = value
            "data" -> { if (data.isNotEmpty()) data.append('\n'); data.append(value) }
        }
        return null
    }
}

/** Decoded events Link acts on. */
sealed interface LinkEvent {
    data class Hello(val hello: HelloEvent) : LinkEvent
    data class Call(val call: CallView) : LinkEvent
    data class Device(val device: DeviceView) : LinkEvent

    /** A new or changed SMS in the shared inbox (contract 4.7). */
    data class Sms(val message: SmsMessage) : LinkEvent

    /** The shared favourites changed (contract 4.8): reload them. */
    data class Favourites(val version: Long) : LinkEvent

    /** A phone deleted call history entries or messages (contract section 6): drop them. */
    data class Deleted(val event: DeletedEvent) : LinkEvent

    /** The shared settings changed (docs/server-settings.md): reload them unless this is the version shown. */
    data class Settings(val version: Long) : LinkEvent

    /** A call's transcript changed state (contract 4.14): its Recents mark and an open detail reload. */
    data class Transcript(val event: TranscriptEvent) : LinkEvent

    /** New or changed segments of the live transcript of a call the assistant has (contract 4.16). */
    data class LiveTranscript(val event: LiveTranscriptEvent) : LinkEvent

    /**
     * WhatsApp (contract 4.20, section 6): a status, typing, or the opaque id of what changed. Made
     * by [EventStream] from [decodeWhatsAppEvent], never by [decodeLinkEvent].
     */
    data class WhatsApp(val event: WhatsAppEvent) : LinkEvent
}

fun decodeLinkEvent(e: SseEvent): LinkEvent? = runCatching {
    when (e.event) {
        "hello" -> LinkEvent.Hello(LinkJson.decodeFromString(HelloEvent.serializer(), e.data))
        "call" -> LinkEvent.Call(LinkJson.decodeFromString(CallView.serializer(), e.data))
        "device" -> LinkEvent.Device(LinkJson.decodeFromString(DeviceView.serializer(), e.data))
        "sms" -> LinkEvent.Sms(LinkJson.decodeFromString(SmsMessage.serializer(), e.data))
        "favourites" -> LinkEvent.Favourites(LinkJson.decodeFromString(FavouritesEvent.serializer(), e.data).version)
        "deleted" -> LinkEvent.Deleted(LinkJson.decodeFromString(DeletedEvent.serializer(), e.data))
        "settings" -> LinkEvent.Settings(LinkJson.decodeFromString(SettingsEvent.serializer(), e.data).version)
        "transcript" -> LinkEvent.Transcript(LinkJson.decodeFromString(TranscriptEvent.serializer(), e.data))
        "live_transcript" -> LinkEvent.LiveTranscript(LinkJson.decodeFromString(LiveTranscriptEvent.serializer(), e.data))
        else -> null
    }
}.getOrNull()

/**
 * Reads GET /v1/events until the server closes it, the read times out (no
 * ping within the client's read timeout) or the coroutine is cancelled. The
 * caller reconnects with backoff; the hello event resynchronises.
 */
class EventStream(private val api: LinkApi, private val client: OkHttpClient) {
    suspend fun run(onConnected: () -> Unit, onEvent: suspend (LinkEvent) -> Unit) = withContext(Dispatchers.IO) {
        val call = client.newCall(api.eventsRequest())
        coroutineScope {
            val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw LinkApi.toApiException(response)
                    onConnected()
                    val source = response.body.source()
                    val parser = SseParser()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val line = source.readUtf8Line() ?: throw IOException("event stream closed")
                        val event = parser.feed(line) ?: continue
                        // WhatsApp's event has its own decoder (decodeLinkEvent leaves it alone).
                        (decodeLinkEvent(event) ?: decodeWhatsAppEvent(event)?.let(LinkEvent::WhatsApp))?.let { onEvent(it) }
                    }
                }
            } finally {
                cancelWatcher.cancel()
            }
        }
    }
}
