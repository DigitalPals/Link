package nl.digitalpals.link.domain

import java.util.Base64
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * WhatsApp photos and reply suggestions on Link (contract 4.20): the limits both apps and the
 * server share, the JPEG checks done before anything is drawn, and which replies may show.
 * Pure and unit tested. Nothing here keeps a picture anywhere but in memory.
 */

object WhatsAppPhotoRules {
    /** The most a photo may be either way: 2 MiB of JPEG. */
    const val MAX_BYTES = 2 * 1024 * 1024

    /** A received photo's longest edge, in pixels. */
    const val MAX_EDGE = 4096

    /** A received photo's pixels: 12 megapixels. */
    const val MAX_PIXELS = 12_000_000L

    /** Link scales a photo it sends down to this longest edge. */
    const val SEND_EDGE = 2048

    /** Photos picked at once from the gallery; each goes as its own message. */
    const val MAX_PICK = 10

    /** The JPEG quality Link sends with first; lower only when a photo would pass [MAX_BYTES]. */
    val SEND_QUALITIES = listOf(85, 75, 65, 55)

    /** Width and height of a JPEG from its frame header, or null when [bytes] isn't one. */
    fun jpegSize(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return null
        var i = 2
        while (i < bytes.size) {
            if (bytes[i] != 0xFF.toByte()) return null
            // Fill bytes before a marker.
            while (i < bytes.size && bytes[i] == 0xFF.toByte()) i++
            if (i >= bytes.size) return null
            val marker = bytes[i].toInt() and 0xFF
            i++
            // Markers without a length.
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (marker == 0xD9 || marker == 0xDA) return null
            if (i + 1 >= bytes.size) return null
            val len = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
            if (len < 2) return null
            val sof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (sof) {
                if (i + 6 >= bytes.size) return null
                val h = ((bytes[i + 3].toInt() and 0xFF) shl 8) or (bytes[i + 4].toInt() and 0xFF)
                val w = ((bytes[i + 5].toInt() and 0xFF) shl 8) or (bytes[i + 6].toInt() and 0xFF)
                return if (w > 0 && h > 0) w to h else null
            }
            i += len
        }
        return null
    }

    /**
     * A received photo Link may draw: a JPEG of at most [MAX_BYTES], [MAX_EDGE] on its longest
     * edge and [MAX_PIXELS]; its size, or null (then it shows as a photo Link couldn't show).
     */
    fun checkReceived(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        val (w, h) = jpegSize(bytes) ?: return null
        if (w > MAX_EDGE || h > MAX_EDGE || w.toLong() * h > MAX_PIXELS) return null
        return w to h
    }

    /** The base64 of a JSON answer, or null when it isn't well formed or can't be a photo Link takes. */
    fun decode(base64: String): ByteArray? {
        // 4 characters for every 3 bytes: refuse a long one before decoding it.
        if (base64.isEmpty() || base64.length > (MAX_BYTES + 2) / 3 * 4) return null
        return runCatching { Base64.getDecoder().decode(base64) }.getOrNull()
    }

    fun encode(jpeg: ByteArray): String = Base64.getEncoder().encodeToString(jpeg)

    /**
     * The size Link sends a [width] × [height] picture at: no larger than it is, at most
     * [SEND_EDGE] on its longest edge and [MAX_PIXELS]; [scale] (≤ 1) shrinks it further when a
     * photo would still pass [MAX_BYTES].
     */
    fun sendSize(width: Int, height: Int, scale: Double = 1.0): Pair<Int, Int> {
        require(width > 0 && height > 0)
        var f = minOf(1.0, SEND_EDGE.toDouble() / maxOf(width, height))
        val pixels = width.toLong() * height * f * f
        if (pixels > MAX_PIXELS) f *= sqrt(MAX_PIXELS / pixels)
        f *= scale.coerceIn(0.05, 1.0)
        return (width * f).roundToInt().coerceAtLeast(1) to (height * f).roundToInt().coerceAtLeast(1)
    }

    /** A photo this phone made ready to send: within every limit. */
    fun sendable(jpeg: ByteArray): Boolean {
        if (jpeg.isEmpty() || jpeg.size > MAX_BYTES) return false
        val (w, h) = jpegSize(jpeg) ?: return false
        return maxOf(w, h) <= SEND_EDGE && w.toLong() * h <= MAX_PIXELS
    }

    /**
     * A caption as it goes: "" for none (only white space counts as none), else the text rules
     * of a WhatsApp message.
     */
    fun caption(raw: String, max: Int = WhatsAppRules.MAX_TEXT_CHARS): WhatsAppTextCheck {
        val check = WhatsAppView.checkText(raw, max)
        return if (check.problem == WhatsAppRules.TextProblem.EMPTY) check.copy(text = "", problem = null) else check
    }
}

/** A picture this phone picked or took, made ready to send: in memory only, never on disk. */
class WhatsAppAttachment(
    val id: String,
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val caption: String = "",
) {
    fun withCaption(text: String) = WhatsAppAttachment(id, jpeg, width, height, text)

    override fun equals(other: Any?): Boolean =
        other is WhatsAppAttachment && other.id == id && other.caption == caption && other.jpeg === jpeg

    override fun hashCode(): Int = id.hashCode() * 31 + caption.hashCode()

    /** Never prints the caption or the picture. */
    override fun toString(): String = "WhatsAppAttachment(id=$id, ${width}x$height, bytes=${jpeg.size}, caption=${caption.length})"
}

/** A photo of a bubble: a received or sent message's ([messageId]), or this phone's send without an outcome ([pendingKey]). */
data class WhatsAppPhotoSlot(val messageId: String?, val pendingKey: String?) {
    /** The photo's key in [nl.digitalpals.link.store.WhatsAppUiState.photos]. */
    val key: String get() = messageId ?: "pending:$pendingKey"
}

/** Where a photo is: being read, ready in memory, gone from Link, or not readable now. */
sealed interface WhatsAppPhotoLoad {
    data object Loading : WhatsAppPhotoLoad

    class Ready(val jpeg: ByteArray, val width: Int, val height: Int) : WhatsAppPhotoLoad {
        override fun toString(): String = "Ready(${width}x$height)"
    }

    /** `404`: Link doesn't hold it (any more). The Fold may still have it. */
    data object Gone : WhatsAppPhotoLoad

    /** No answer, or a picture Link won't draw: a tap asks again. */
    data object Failed : WhatsAppPhotoLoad
}

/**
 * The replies OpenAI suggested for one inbound text of one chat, as it was at [version]:
 * an edit keeps the message id but makes them stale.
 */
data class WhatsAppSuggestion(val chatId: String, val messageId: String, val version: Long, val replies: List<String>) {
    override fun toString(): String = "WhatsAppSuggestion(chat=$chatId, message=$messageId, version=$version, replies=${replies.size})"
}

object WhatsAppReplyRules {
    /** At most this many chips. */
    const val MAX = 3

    /** A reply longer than this isn't a quick one: it is left out. */
    const val MAX_CHARS = 100

    /** Debounce: the chat has to stay as it is this long before Link asks. */
    const val PAUSE_MS = 700L

    const val SETTING_TITLE = "Reply suggestions"
    const val SETTING_BODY = "Off unless you turn it on. Link sends up to eight recent texts from the open chat, including yours, to OpenAI to suggest up to three replies. They only fill the draft."
    const val CONFIRM_TITLE = "Suggest replies with OpenAI?"
    const val CONFIRM_BODY = "Link sends up to eight recent texts from the open chat to OpenAI, including yours. It leaves out photos and contact records. Texts can still contain private details. Suggestions only fill the draft: you still tap Send. You can turn this off on this phone at any time."
    /** Under the setting while a Gemini-era opt-in waits to be renewed. */
    const val RENEW_BODY = "Reply suggestions now use OpenAI instead of Google Gemini, so they were turned off. Turn them on again if you want them. $SETTING_BODY"
    const val LABEL = "Suggested by OpenAI"

    /**
     * What the server answered, as chips: trimmed, one line, distinct (ignoring case), no empty or overlong ones,
     * only text WhatsApp takes, at most [MAX].
     */
    fun clean(replies: List<String>, max: Int = WhatsAppRules.MAX_TEXT_CHARS): List<String> =
        replies.asSequence()
            .map { it.replace('\n', ' ').replace('\r', ' ').trim() }
            .filter { it.isNotEmpty() && it.codePointCount(0, it.length) <= MAX_CHARS && WhatsAppView.checkText(it, max).ok }
            .distinctBy { it.lowercase() }
            .take(MAX)
            .toList()
}
