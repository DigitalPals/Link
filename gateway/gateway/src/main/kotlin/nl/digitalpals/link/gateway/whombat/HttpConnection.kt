package nl.digitalpals.link.gateway.whombat

import java.io.IOException
import java.net.Socket

/** The connection's deadlines and header limit; tests shorten them. */
internal class HttpLimits(
    val idleMs: Long = WhombatUsb.IDLE_MS,
    val requestMs: Long = WhombatUsb.READ_REQUEST_MS,
    val maxHeader: Int = WhombatUsb.MAX_HEADER_BYTES,
    /** How long a close waits for the peer's last bytes, so it doesn't reset the reply. */
    val lingerMs: Int = 250,
)

/**
 * The small part of HTTP/1.1 the box speaks, on one connection: `POST` to the allowed paths with a
 * Content-Length body of JSON, kept alive between requests. Anything else (chunked bodies, Expect,
 * header folding, another version, a body over its path's limit) ends the connection after a 400.
 * Each read waits only as long as the request's own deadline leaves.
 */
internal class HttpConnection(private val socket: Socket, private val limits: HttpLimits) {
    sealed interface Incoming {
        class Request(val method: String, val path: String, val body: ByteArray, val close: Boolean) : Incoming
        /** Not a request this Pixel reads: answer 400 and close. */
        data object Bad : Incoming
    }

    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private val buffer = ByteArray(limits.maxHeader + WhombatUsb.MAX_EXCHANGE_REQUEST + 1024)
    private var start = 0
    private var end = 0

    init {
        try { socket.tcpNoDelay = true } catch (_: IOException) {}
    }

    /** The next request, [Incoming.Bad], or null when the peer closed or went quiet. Throws on a broken connection. */
    fun next(): Incoming? {
        compact()
        // Wait for the first byte as long as a connection may idle, then the whole request has its deadline.
        if (start == end && !fill(limits.idleMs)) return null
        val deadline = System.nanoTime() + limits.requestMs * 1_000_000
        var headerEnd: Int
        while (true) {
            headerEnd = find()
            if (headerEnd >= 0) break
            if (end - start >= limits.maxHeader) return Incoming.Bad
            if (!fill(left(deadline) ?: return null)) return null
        }
        if (headerEnd - start > limits.maxHeader) return Incoming.Bad
        val head = parseHead(String(buffer, start, headerEnd - start - 4, Charsets.ISO_8859_1)) ?: return Incoming.Bad
        start = headerEnd
        while (end - start < head.length) {
            if (!fill(left(deadline) ?: return null)) return null
        }
        val body = buffer.copyOfRange(start, start + head.length)
        start += head.length
        return Incoming.Request("POST", head.path, body, head.close)
    }

    /** Writes one JSON reply. */
    fun write(status: Int, body: ByteArray, close: Boolean) {
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            if (close) append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1) + body)
        output.flush()
    }

    /** Closes gently: no more writing, then a short wait for the peer's last bytes so the reply isn't reset. */
    fun close() {
        try {
            socket.shutdownOutput()
            val deadline = System.nanoTime() + limits.lingerMs * 1_000_000L
            val sink = ByteArray(1024)
            var drained = 0
            while (drained < 64 * 1024) {
                socket.soTimeout = (left(deadline) ?: break).toInt()
                val n = input.read(sink)
                if (n < 0) break
                drained += n
            }
        } catch (_: IOException) {
        } finally {
            try { socket.close() } catch (_: IOException) {}
        }
    }

    private class Head(val path: String, val length: Int, val close: Boolean)

    private fun parseHead(text: String): Head? {
        for (c in text) if (c != '\r' && c != '\n' && c != '\t' && (c < ' ' || c > '~')) return null
        val lines = text.split("\r\n")
        if (lines.any { '\r' in it || '\n' in it }) return null
        val parts = lines[0].split(' ')
        if (parts.size != 3 || parts[0] != "POST" || parts[2] != "HTTP/1.1") return null
        val path = parts[1]
        val limit = when (path) {
            WhombatUsb.PATH_PAIR -> WhombatUsb.MAX_PAIR_REQUEST
            WhombatUsb.PATH_CHALLENGE -> WhombatUsb.MAX_CHALLENGE_REQUEST
            WhombatUsb.PATH_EXCHANGE -> WhombatUsb.MAX_EXCHANGE_REQUEST
            else -> return null
        }
        var length: Int? = null
        var type: String? = null
        var close = false
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val name = line.substring(0, colon)
            if (!name.all { it.isLetterOrDigit() || it in "!#$%&'*+-.^_`|~" }) return null
            val value = line.substring(colon + 1).trim(' ', '\t')
            when (name.lowercase()) {
                "content-length" -> {
                    if (length != null || value.isEmpty() || value.length > 5 || !value.all { it in '0'..'9' }) return null
                    length = value.toInt()
                }
                "content-type" -> {
                    if (type != null) return null
                    type = value
                }
                "connection" -> if (value.split(',').any { it.trim(' ', '\t').equals("close", ignoreCase = true) }) close = true
                // A body this Pixel doesn't read whole, or a wait it doesn't do.
                "transfer-encoding", "expect", "content-encoding", "upgrade" -> return null
            }
        }
        if (length == null || length > limit || type == null || !json(type)) return null
        return Head(path, length, close)
    }

    private fun json(type: String): Boolean {
        val parts = type.split(';').map { it.trim(' ', '\t').lowercase() }
        if (parts[0] != "application/json") return false
        return parts.drop(1).all { it == "charset=utf-8" }
    }

    /** Where the header block ends (after its blank line), or -1. */
    private fun find(): Int {
        var i = start
        while (i + 3 < end) {
            if (buffer[i] == '\r'.code.toByte() && buffer[i + 1] == '\n'.code.toByte() &&
                buffer[i + 2] == '\r'.code.toByte() && buffer[i + 3] == '\n'.code.toByte()
            ) return i + 4
            i++
        }
        return -1
    }

    private fun left(deadline: Long): Long? {
        val ms = (deadline - System.nanoTime()) / 1_000_000
        return if (ms <= 0) null else ms
    }

    /** Reads what has arrived within [waitMs]. False at the end of the stream or when nothing came in time. */
    private fun fill(waitMs: Long): Boolean {
        if (end == buffer.size) return false
        socket.soTimeout = waitMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        val n = try {
            input.read(buffer, end, buffer.size - end)
        } catch (_: java.net.SocketTimeoutException) {
            return false
        }
        if (n < 0) return false
        end += n
        return true
    }

    private fun compact() {
        if (start == 0) return
        System.arraycopy(buffer, start, buffer, 0, end - start)
        end -= start
        start = 0
    }

    private fun reason(status: Int) = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        409 -> "Conflict"
        429 -> "Too Many Requests"
        else -> "Error"
    }
}
