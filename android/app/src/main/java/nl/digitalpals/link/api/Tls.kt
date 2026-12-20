package nl.digitalpals.link.api

import android.annotation.SuppressLint
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient

/**
 * TLS to the call service trusts exactly one key: the server's SPKI pin from
 * enrollment (base64url SHA-256 of the SubjectPublicKeyInfo, no padding, as
 * server/callsvc/internal/tlsutil.SPKIPin). No system CAs are consulted, and
 * the hostname check is replaced by the pin because the self-signed
 * certificate names the container's address (design README section 7).
 */
object Pins {
    fun spkiPin(cert: X509Certificate): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded),
        )

    /** A pin is 43 base64url characters (32 bytes, unpadded). */
    fun isWellFormed(pin: String): Boolean =
        pin.length == 43 && pin.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

    /** "q3VxTz8LKa2M…" -> "q3Vx Tz8L Ka2M": the first 12 characters in groups of four, for people to compare. */
    fun displayPrefix(pin: String): String = pin.take(12).chunked(4).joinToString(" ")
}

/** Accepts only a leaf certificate whose SPKI pin equals [pin]. */
@SuppressLint("CustomX509TrustManager") // Pinning is the point: no CA chain, only the enrolled key.
class PinnedTrustManager(private val pin: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("no server certificate")
        if (Pins.spkiPin(leaf) != pin) throw CertificateException("server key does not match the enrolled pin")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("client certificates are not used")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * Records the server's pin. Automatic discovery cancels the handshake immediately,
 * before a server chosen by an announcement can send an HTTP response.
 * The manual enrollment probe sends only GET /v1/health.
 */
@SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager") // Captures the key for the person to compare; sends only GET /v1/health.
class PinCapturingTrustManager(private val stopAfterCapture: Boolean = false) : X509TrustManager {
    @Volatile var capturedPin: String? = null
        private set

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("no server certificate")
        capturedPin = Pins.spkiPin(leaf)
        if (stopAfterCapture) throw CertificateException("server key captured")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("client certificates are not used")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

object HttpClients {
    fun withTrust(trust: X509TrustManager, readTimeoutSeconds: Long = 15): OkHttpClient {
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, trust)
            // The pin is the identity check; the certificate's names are not consulted.
            .hostnameVerifier { _, _ -> true }
            // Link never redirects. A probe must stay at the discovered address, and a
            // credential or pairing PIN must only reach the verified HTTPS endpoint.
            .followRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun pinned(pin: String): OkHttpClient = withTrust(PinnedTrustManager(pin))
}
