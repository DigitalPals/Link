package nl.digitalpals.link.qr

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.Result
import com.google.zxing.ResultMetadataType
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.GatewayInvitation
import nl.digitalpals.link.api.LinkJson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Add gateway QR code on its own. Link Gateway's `LinkAppCodeTest` reads this same
 * encoder's codes with the Pixel's real scanner; ScreensTest checks that the screen draws
 * exactly these modules.
 */
class InvitationQrTest {
    private val invitation = LinkJson.decodeFromString(
        GatewayInvitation.serializer(),
        RepoFiles.fixture("gateway_invitation_response.json"),
    ).invitation

    /** The longest invitation Link can make: the widest private host, port and deadline. */
    private val longest = invitation
        .replace(Regex("\"host\":\"[0-9.]+\""), "\"host\":\"192.168.255.255\"")
        .replace(Regex("\"port\":[0-9]+"), "\"port\":65535")
        .replace(Regex("\"expires\":[0-9]+"), "\"expires\":9999999999")

    @Test
    fun holdsExactlyTheInvitationsBytesInByteModeWithCorrectionM() {
        for (text in listOf(invitation, longest)) {
            val code = checkNotNull(InvitationQr.encode(text))
            val result = read(code)
            assertEquals(text, result.text)
            // One byte segment holding exactly the bytes: no ECI, prefix or other mode.
            val segments = result.resultMetadata[ResultMetadataType.BYTE_SEGMENTS] as List<*>
            assertEquals(1, segments.size)
            assertArrayEquals(text.encodeToByteArray(), segments.single() as ByteArray)
            assertEquals("M", result.resultMetadata[ResultMetadataType.ERROR_CORRECTION_LEVEL])
            assertEquals(code.size, 17 + 4 * code.version)
        }
    }

    @Test
    fun usesTheSmallestVersionThatFits() {
        // Byte capacity at M: version 9 holds 180 bytes, 10 holds 213. Every invitation
        // Link makes is 179 bytes or fewer, so its code is version 9: 53 modules a side.
        assertTrue(longest.length <= 180 && invitation.length < longest.length)
        assertEquals(9, InvitationQr.encode(invitation)!!.version)
        assertEquals(9, InvitationQr.encode(longest)!!.version)
        assertEquals(10, InvitationQr.encode(longest + "x".repeat(181 - longest.length))!!.version)
    }

    @Test
    fun makesNoCodeFromWhatThePixelWouldRefuse() {
        assertNull(InvitationQr.encode(""))
        assertNull(InvitationQr.encode(invitation.replace("192", "１９２"))) // not ASCII
        assertNull(InvitationQr.encode(invitation + "\n"))
        assertNull(InvitationQr.encode("x".repeat(InvitationQr.MAX_CHARS + 1)))
    }

    @Test
    fun neverPrintsTheInvitation() {
        val text = InvitationQr.encode(invitation).toString()
        assertFalse(text.contains("pin") || text.contains("192.168") || text.contains("{"))
    }

    /** The code drawn as the screen draws it (quiet zone, black on white), read by ZXing. */
    private fun read(code: InvitationQr.Code, scale: Int = 4): Result {
        val span = code.size + 2 * InvitationQr.QUIET
        val side = span * scale
        val pixels = ByteArray(side * side) { i ->
            val x = (i % side) / scale - InvitationQr.QUIET
            val y = (i / side) / scale - InvitationQr.QUIET
            val dark = x in 0 until code.size && y in 0 until code.size && code.dark(x, y)
            if (dark) 0 else 255.toByte()
        }
        val source = PlanarYUVLuminanceSource(pixels, side, side, 0, 0, side, side, false)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }
}
