package nl.digitalpals.link.gateway.pairing

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.Result
import com.google.zxing.ResultMetadataType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.util.Random
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import nl.digitalpals.link.gateway.contract.Invitation
import nl.digitalpals.link.gateway.contract.decode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic camera frames only: the made-up fixture invitation, drawn as the Link app draws it. */
class CodeReaderTest {
    private val invitation = checkNotNull(javaClass.getResource("/invitation.json")).readText().removeSuffix("\n")
    private val expires = checkNotNull(decode<Invitation>(invitation.encodeToByteArray())).expires
    private val reader = CodeReader { expires - 1 }

    @Test fun readsTheInvitationsExactBytes() {
        val scan = reader.read(frame(invitation), WIDTH, HEIGHT)
        assertTrue(scan is Scan.Invitation)
        assertArrayEquals(invitation.encodeToByteArray(), (scan as Scan.Invitation).bytes)
    }

    @Test fun readsRowsWithPadding() {
        val stride = WIDTH + 48
        val padded = ByteArray(stride * HEIGHT) { 7 }
        val plain = frame(invitation)
        for (row in 0 until HEIGHT) plain.copyInto(padded, row * stride, row * WIDTH, (row + 1) * WIDTH)
        assertInvitation(reader.read(padded, WIDTH, HEIGHT, stride))
    }

    @Test fun readsANoisyFrame() {
        val random = Random(4)
        val noisy = frame(invitation).map { (it.toInt() and 255) + random.nextInt(61) - 30 }
            .map { it.coerceIn(0, 255).toByte() }.toByteArray()
        assertInvitation(reader.read(noisy, WIDTH, HEIGHT))
    }

    @Test fun readsATiltedCode() = assertInvitation(reader.read(frame(invitation, degrees = 10.0), WIDTH, HEIGHT))

    @Test fun findsNothingInAnInvertedOrEmptyFrame() {
        val inverted = frame(invitation).map { (255 - (it.toInt() and 255)).toByte() }.toByteArray()
        assertEquals(Scan.Nothing, reader.read(inverted, WIDTH, HEIGHT))
        assertEquals(Scan.Nothing, reader.read(ByteArray(WIDTH * HEIGHT) { GREY }, WIDTH, HEIGHT))
    }

    @Test fun dropsOtherCodes() {
        // The retired supervised trial's invitation is no invitation now.
        val supervised = invitation.removeSuffix("}") + ",\"supervised\":true}"
        assertNull(decode<Invitation>(supervised.encodeToByteArray()))
        for (text in listOf("WIFI:S:Home;T:WPA;P:x;;", "https://example.com/pair", "$invitation ", supervised)) {
            assertEquals(text, Scan.Other, reader.read(frame(text), WIDTH, HEIGHT))
        }
    }

    @Test fun dropsAnInvitationTooFarAhead() =
        assertEquals(Scan.Other, CodeReader { expires - 400 }.read(frame(invitation), WIDTH, HEIGHT))

    @Test fun tellsAnExpiredInvitationApart() {
        assertEquals(Scan.Expired, CodeReader { expires + 1 }.read(frame(invitation), WIDTH, HEIGHT))
        assertEquals(Scan.Expired, CodeReader { expires }.read(frame(invitation), WIDTH, HEIGHT))
    }

    @Test fun takesOnlyByteSegments() {
        val bytes = invitation.encodeToByteArray()
        val half = bytes.size / 2
        val split = result(invitation, bytes.copyOfRange(0, half), bytes.copyOfRange(half, bytes.size))
        assertArrayEquals(bytes, reader.payload(split))
        // Digits or letters encoded in another mode are part of the code but not of its bytes.
        assertNull(reader.payload(result("1234$invitation", bytes.copyOf())))
        assertNull(reader.payload(result(invitation)))
    }

    @Test fun neverPrintsTheInvitation() {
        val text = Scan.Invitation(invitation.encodeToByteArray()).toString()
        assertFalse(text.contains(invitation) || text.contains("\"pin\"") || text.contains("192.168"))
    }

    private fun assertInvitation(scan: Scan) {
        assertTrue(scan.toString(), scan is Scan.Invitation)
        assertArrayEquals(invitation.encodeToByteArray(), (scan as Scan.Invitation).bytes)
    }

    private fun result(text: String, vararg segments: ByteArray) = Result(text, null, null, BarcodeFormat.QR_CODE).apply {
        if (segments.isNotEmpty()) putMetadata(ResultMetadataType.BYTE_SEGMENTS, segments.toList())
    }

    /** A grey frame with the code in byte mode, error correction M and a four-module quiet zone, off centre. */
    private fun frame(text: String, degrees: Double = 0.0): ByteArray {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "ISO-8859-1",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 4,
        )
        val code: BitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
        val side = code.width * SCALE
        val centreX = LEFT + side / 2.0
        val centreY = TOP + side / 2.0
        val turn = Math.toRadians(degrees)
        val frame = ByteArray(WIDTH * HEIGHT) { GREY }
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
            // Nearest neighbour: which module of the upright code lands on this pixel.
            val dx = x - centreX
            val dy = y - centreY
            val u = floor((cos(turn) * dx + sin(turn) * dy + side / 2.0) / SCALE).toInt()
            val v = floor((-sin(turn) * dx + cos(turn) * dy + side / 2.0) / SCALE).toInt()
            if (u in 0 until code.width && v in 0 until code.height) {
                frame[y * WIDTH + x] = if (code[u, v]) DARK else LIGHT
            }
        }
        return frame
    }

    private companion object {
        const val WIDTH = 800
        const val HEIGHT = 600
        const val SCALE = 4
        const val LEFT = 300
        const val TOP = 200
        const val GREY: Byte = 128.toByte()
        const val DARK: Byte = 20
        const val LIGHT: Byte = 235.toByte()
    }
}
