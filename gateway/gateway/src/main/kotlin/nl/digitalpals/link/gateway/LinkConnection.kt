package nl.digitalpals.link.gateway

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import nl.digitalpals.link.gateway.contract.*

/** [accepts] holds the extra report fields Link's answer listed in [ACCEPTS_HEADER]; empty for none. */
internal class Reply(
    val status: Int,
    val body: ByteArray = byteArrayOf(),
    val leaf: X509Certificate? = null,
    val accepts: Set<String> = emptySet(),
)

internal fun interface Transport {
    fun post(pair: Pairing, path: String, bearer: String, body: ByteArray): Reply

    /**
     * POSTs [body] to the release APK path and streams the APK into [sink], reporting the bytes
     * written so far. Returns Link's status: 200 only after exactly [size] bytes.
     */
    fun download(pair: Pairing, bearer: String, body: ByteArray, size: Long, sink: OutputStream, progress: (Long) -> Unit): Int =
        throw UnsupportedOperationException()
}

/** The local SPKI pin is the only trust anchor. No platform or alternate CA path. */
internal class LinkTrust(private val pair: Pairing) : X509TrustManager {
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String): Unit =
        throw CertificateException()

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException()
        leaf.checkValidity()
        val actual = MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded)
        if (!MessageDigest.isEqual(actual, Base64.getUrlDecoder().decode(pair.pin)) ||
            leaf.subjectAlternativeNames?.any { it[0] == 7 && it[1] == pair.host } != true
        ) throw CertificateException()
    }
}

/**
 * Exactly one exchange per direct socket. HTTP stacks can transparently replay a
 * POST, follow redirects or consult process-wide cookies and authenticators.
 * Link always sends a bounded, fixed-length HTTP/1.1 response.
 */
internal class LinkConnection(
    bound: (Socket) -> Unit = {},
    /** The optional [READS_HEADER] tokens beside charge-limit, asked for each poll ([Evidence.reads]). */
    private val optional: () -> Set<String> = { emptySet() },
    private val dial: (InetSocketAddress) -> Socket = { address ->
        Socket(Proxy.NO_PROXY).apply {
            try {
                bound(this)
                connect(address, TIMEOUT)
            } catch (e: Exception) {
                close()
                throw e
            }
        }
    },
) : Transport {
    override fun post(pair: Pairing, path: String, bearer: String, body: ByteArray): Reply {
        require(path in setOf(CLAIM_PATH, POLL_PATH, REPORT_PATH, MEDIA_PATH, VOICE_PATH, SMS_NEXT_PATH, SMS_INCOMING_PATH, SMS_RESULT_PATH,
            RELEASE_PATH, LOGS_PATH))
        require(token(bearer) && body.size <= when (path) {
            SMS_INCOMING_PATH -> MAX_SMS_BYTES
            LOGS_PATH -> MAX_LOGS_BYTES
            else -> MAX_BYTES
        })
        return exchange(pair, path, bearer, body) { tls ->
            val reply = response(tls.inputStream.buffered(), path == SMS_NEXT_PATH)
            Reply(reply.status, reply.body, tls.session.peerCertificates.first() as X509Certificate, reply.accepts)
        }
    }

    /** The release APK, on its own socket like every request. Reads may wait [DOWNLOAD_TIMEOUT] each. */
    override fun download(pair: Pairing, bearer: String, body: ByteArray, size: Long, sink: OutputStream, progress: (Long) -> Unit): Int {
        require(token(bearer) && body.size <= MAX_BYTES && size in 1..MAX_APK_BYTES)
        return exchange(pair, RELEASE_APK_PATH, bearer, body) { tls ->
            tls.soTimeout = DOWNLOAD_TIMEOUT
            apk(tls.inputStream.buffered(64 * 1024), size, sink, progress)
        }
    }

    private fun <T> exchange(pair: Pairing, path: String, bearer: String, body: ByteArray, read: (SSLSocket) -> T): T {
        val address = InetAddress.getByAddress(pair.host.split('.').map { it.toInt().toByte() }.toByteArray())
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(LinkTrust(pair)), null)
        dial(InetSocketAddress(address, pair.port)).use { socket ->
            socket.soTimeout = TIMEOUT
            val tls = context.socketFactory.createSocket(socket, pair.host, pair.port, true) as SSLSocket
            tls.use {
                it.enabledProtocols = it.supportedProtocols.filter { p -> p == "TLSv1.3" || p == "TLSv1.2" }.toTypedArray()
                it.startHandshake()
                it.outputStream.write(request(pair, path, bearer, body.size).encodeToByteArray() + body)
                it.outputStream.flush()
                return read(it)
            }
        }
    }

    /** The request's head. Polls also list the optional challenge fields this Gateway decodes: an older Link ignores it. */
    internal fun request(pair: Pairing, path: String, bearer: String, size: Int): String =
        "POST $path HTTP/1.1\r\nHost: ${pair.host}:${pair.port}\r\n" +
            "Authorization: Bearer $bearer\r\nCache-Control: no-store\r\n" +
            (if (path == POLL_PATH) "$READS_HEADER: ${reads()}\r\n" else "") +
            "Content-Type: application/json\r\nContent-Length: $size\r\nConnection: close\r\n\r\n"

    /**
     * What a poll lists in [READS_HEADER]: always [READS], then [COMMAND_READ], and [RECONNECT_READ]
     * only beside it, then [MANAGEMENT] independently. A failing source lists only [READS].
     */
    internal fun reads(): String {
        val extra = try { optional() } catch (_: Exception) { emptySet() }
        val command = COMMAND_READ in extra
        return listOfNotNull(READS, COMMAND_READ.takeIf { command }, RECONNECT_READ.takeIf { command && RECONNECT_READ in extra },
            MANAGEMENT.takeIf { it in extra })
            .joinToString(",")
    }

    /**
     * The APK answer: exactly [size] bytes of the APK type into [sink], or another status with an
     * empty body. Another length or type, or a body that ends early, is an error and nothing counts.
     */
    internal fun apk(input: InputStream, size: Long, sink: OutputStream, progress: (Long) -> Unit = {}): Int {
        val (code, headers) = head(input)
        val length = headers["content-length"]?.takeIf { it.matches(Regex("[0-9]{1,12}")) }?.toLong()
        check(length != null)
        if (code != 200) {
            check(length == 0L)
            return code
        }
        check(headers["content-type"] == APK_CONTENT_TYPE && length == size)
        val buffer = ByteArray(64 * 1024)
        var done = 0L
        while (done < size) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), size - done).toInt())
            if (n < 0) throw EOFException("the APK ended early")
            sink.write(buffer, 0, n)
            done += n
            progress(done)
        }
        return code
    }

    internal fun response(input: InputStream, command: Boolean = false): Reply {
        val (code, headers) = head(input)
        val size = headers["content-length"]?.toIntOrNull()
        val limit = if (command) MAX_SMS_BYTES else MAX_BYTES
        check(size != null && size in 0..limit)
        if (code != 200) check(size == 0) else check(headers["content-type"] == "application/json")
        val body = ByteArray(size)
        java.io.DataInputStream(input).readFully(body)
        return Reply(code, body, accepts = accepts(headers[ACCEPTS_HEADER.lowercase()]))
    }

    /** Lowercase tokens separated by commas, spaces around them ignored. Anything else lists nothing. */
    internal fun accepts(value: String?): Set<String> {
        val tokens = value?.split(',')?.map { it.trim() } ?: return emptySet()
        return if (tokens.all { it.matches(Regex("[a-z0-9-]{1,32}")) }) tokens.toSet() else emptySet()
    }

    /** The status and headers of Link's fixed-length HTTP/1.1 answer, at most 4096 bytes of them. */
    private fun head(input: InputStream): Pair<Int, Map<String, String>> {
        var remaining = 4096
        fun line(): String = buildString {
            while (true) {
                check(--remaining > 0)
                val b = input.read()
                if (b == 13) {
                    check(input.read() == 10)
                    break
                }
                check(b in 32..126)
                append(b.toChar())
            }
        }
        val status = line()
        check(status.matches(Regex("HTTP/1[.]1 [1-5][0-9]{2} .*")))
        val code = status.substring(9, 12).toInt()
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            val key = header.substringBefore(':').lowercase()
            check(key.matches(Regex("[a-z0-9-]+")) && ':' in header)
            check(headers.put(key, header.substringAfter(':').trim()) == null)
        }
        check(headers["cache-control"] == "no-store" && "transfer-encoding" !in headers && "content-encoding" !in headers)
        return code to headers
    }

    internal companion object {
        /** What every poll lists first in [READS_HEADER]. */
        const val READS = "$CHARGE_LIMIT_READ,$MEDIA_FEATURE"
        private const val TIMEOUT = 5_000
        /** Link allows each 256 KB of the APK 30 seconds. */
        private const val DOWNLOAD_TIMEOUT = 30_000
    }
}
