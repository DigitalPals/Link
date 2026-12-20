package nl.digitalpals.link.gateway.pairing

import java.util.Random
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import nl.digitalpals.link.gateway.contract.Invitation
import nl.digitalpals.link.gateway.contract.decode
import nl.digitalpals.link.gateway.contract.encode
import nl.digitalpals.link.qr.InvitationQr
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The round trip: the code the Link app draws on Add gateway
 * (android/app/src/main/java/nl/digitalpals/link/qr/InvitationQr.kt, compiled into these
 * tests) read by this Pixel's own scanner, [CodeReader] with its strict invitation check.
 * Made-up invitations only.
 */
class LinkAppCodeTest {
    private val fixture = checkNotNull(javaClass.getResource("/invitation.json")).readText().removeSuffix("\n")

    /** Link's live shape (its address and port) and the longest any Link can make. */
    private val invitations = listOf(
        fixture,
        canonical("10.42.0.66", 9443, 2_000_000_300),
        canonical("192.168.255.255", 65535, 9_999_999_999),
    )

    @Test fun readsTheLinkAppsCodeAsExactlyTheInvitation() {
        for (text in invitations) {
            val bytes = text.encodeToByteArray()
            val code = checkNotNull(InvitationQr.encode(text)) { text }
            assertEquals(9, code.version)
            val scan = reader(bytes).read(frame(code, scale = 6), WIDTH, HEIGHT)
            assertTrue(scan.toString(), scan is Scan.Invitation)
            assertArrayEquals(bytes, (scan as Scan.Invitation).bytes)
        }
    }

    @Test fun readsItSmallerTiltedAndNoisy() {
        for (text in invitations) {
            val bytes = text.encodeToByteArray()
            val code = InvitationQr.encode(text)!!
            val scan = reader(bytes).read(frame(code, scale = 4, degrees = 8.0, noise = 30), WIDTH, HEIGHT)
            assertTrue(scan.toString(), scan is Scan.Invitation)
            assertArrayEquals(bytes, (scan as Scan.Invitation).bytes)
        }
    }

    @Test fun tellsTheLinkAppsExpiredCodeApart() {
        val code = InvitationQr.encode(fixture)!!
        val expires = decode<Invitation>(fixture.encodeToByteArray())!!.expires
        assertEquals(Scan.Expired, CodeReader { expires }.read(frame(code, scale = 6), WIDTH, HEIGHT))
    }

    private fun reader(invitation: ByteArray): CodeReader {
        val expires = checkNotNull(decode<Invitation>(invitation)).expires
        return CodeReader { expires - 1 }
    }

    /** A canonical invitation, encoded by this Pixel's own contract code. */
    private fun canonical(host: String, port: Int, expires: Long): String {
        val pin = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 7 + 1).toByte() })
        val invite = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 11 + 3).toByte() })
        return encode(Invitation(1, host, port, pin, invite, expires)).decodeToString()
    }

    /**
     * A grey camera frame with the code drawn as the Link app draws it: black modules on
     * white with a four-module quiet zone, centred, [scale] pixels a module, turned by
     * [degrees], with up to ±[noise] of sensor noise.
     */
    private fun frame(code: InvitationQr.Code, scale: Int, degrees: Double = 0.0, noise: Int = 0): ByteArray {
        val span = code.size + 2 * InvitationQr.QUIET
        val side = span * scale
        val turn = Math.toRadians(degrees)
        val random = Random(9)
        val frame = ByteArray(WIDTH * HEIGHT)
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
            val dx = x - WIDTH / 2.0
            val dy = y - HEIGHT / 2.0
            val u = floor((cos(turn) * dx + sin(turn) * dy + side / 2.0) / scale).toInt() - InvitationQr.QUIET
            val v = floor((-sin(turn) * dx + cos(turn) * dy + side / 2.0) / scale).toInt() - InvitationQr.QUIET
            val inside = u in -InvitationQr.QUIET until code.size + InvitationQr.QUIET && v in -InvitationQr.QUIET until code.size + InvitationQr.QUIET
            val dark = u in 0 until code.size && v in 0 until code.size && code.dark(u, v)
            val level = when {
                !inside -> GREY
                dark -> DARK
                else -> LIGHT
            }
            val jitter = if (noise > 0) random.nextInt(2 * noise + 1) - noise else 0
            frame[y * WIDTH + x] = (level + jitter).coerceIn(0, 255).toByte()
        }
        return frame
    }

    private companion object {
        const val WIDTH = 800
        const val HEIGHT = 600
        const val GREY = 128
        const val DARK = 20
        const val LIGHT = 235
    }
}
