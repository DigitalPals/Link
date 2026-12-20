package nl.digitalpals.link.domain

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.LinkJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The limits of WhatsApp photos on Link and which suggested replies may show (contract 4.20). */
class WhatsAppPhotosTest {
    /** The shared fixture's picture: a real 16 × 16 JPEG. */
    private val fixture: ByteArray =
        WhatsAppPhotoRules.decode(LinkJson.parseToJsonElement(RepoFiles.fixture("whatsapp_photo.json")).jsonObject.getValue("jpeg").jsonPrimitive.content)!!

    /** A JPEG's start with a frame header of [w] × [h], padded to [size] bytes. */
    private fun jpeg(w: Int, h: Int, size: Int = 64): ByteArray {
        val head = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            // An APP0 segment first, then fill bytes before the frame.
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x04, 0x00, 0x00,
            0xFF.toByte(), 0xFF.toByte(), 0xC2.toByte(), 0x00, 0x11, 0x08,
            (h shr 8).toByte(), h.toByte(), (w shr 8).toByte(), w.toByte(),
        )
        return head + ByteArray((size - head.size).coerceAtLeast(0))
    }

    @Test
    fun aJpegsSizeComesFromItsFrameHeader() {
        assertEquals(16 to 16, WhatsAppPhotoRules.jpegSize(fixture))
        assertEquals(4032 to 3024, WhatsAppPhotoRules.jpegSize(jpeg(4032, 3024)))
        assertNull("PNG", WhatsAppPhotoRules.jpegSize(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 0)))
        assertNull("cut short", WhatsAppPhotoRules.jpegSize(jpeg(100, 100).copyOf(12)))
        assertNull("no frame before the scan", WhatsAppPhotoRules.jpegSize(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte(), 0, 2)))
        assertNull(WhatsAppPhotoRules.jpegSize(ByteArray(0)))
    }

    @Test
    fun aReceivedPhotoIsDrawnOnlyWithinTheLimits() {
        assertEquals(4096 to 2048, WhatsAppPhotoRules.checkReceived(jpeg(4096, 2048)))
        assertNull("edge", WhatsAppPhotoRules.checkReceived(jpeg(4097, 100)))
        // 4000 × 3500 is 14 MP.
        assertNull("pixels", WhatsAppPhotoRules.checkReceived(jpeg(4000, 3500)))
        assertEquals(4000 to 3000, WhatsAppPhotoRules.checkReceived(jpeg(4000, 3000)))
        assertNull("bytes", WhatsAppPhotoRules.checkReceived(jpeg(100, 100, WhatsAppPhotoRules.MAX_BYTES + 1)))
        assertEquals(100 to 100, WhatsAppPhotoRules.checkReceived(jpeg(100, 100, WhatsAppPhotoRules.MAX_BYTES)))
        assertNull("not a JPEG", WhatsAppPhotoRules.checkReceived("hello".encodeToByteArray()))
    }

    @Test
    fun base64IsCheckedBeforeItIsDecoded() {
        assertTrue(WhatsAppPhotoRules.decode(WhatsAppPhotoRules.encode(fixture))!!.contentEquals(fixture))
        assertNull(WhatsAppPhotoRules.decode("not base64!"))
        assertNull(WhatsAppPhotoRules.decode(""))
        // Longer than 2 MiB could ever be: refused without decoding.
        assertNull(WhatsAppPhotoRules.decode("A".repeat((WhatsAppPhotoRules.MAX_BYTES + 3) / 3 * 4 + 4)))
    }

    @Test
    fun aSentPhotoIsScaledToTheSendEdge() {
        assertEquals(2048 to 1536, WhatsAppPhotoRules.sendSize(4032, 3024))
        assertEquals(1536 to 2048, WhatsAppPhotoRules.sendSize(3024, 4032))
        assertEquals(800 to 600, WhatsAppPhotoRules.sendSize(800, 600))
        // A panorama keeps its shape.
        assertEquals(2048 to 512, WhatsAppPhotoRules.sendSize(8192, 2048))
        assertEquals(1024 to 768, WhatsAppPhotoRules.sendSize(4032, 3024, scale = 0.5))
        assertTrue(WhatsAppPhotoRules.sendable(jpeg(2048, 1536)))
        assertFalse("edge", WhatsAppPhotoRules.sendable(jpeg(2049, 100)))
        assertFalse("bytes", WhatsAppPhotoRules.sendable(jpeg(100, 100, WhatsAppPhotoRules.MAX_BYTES + 1)))
    }

    @Test
    fun aCaptionMayBeEmptyButOtherwiseFollowsTheTextRules() {
        assertEquals("", WhatsAppPhotoRules.caption("").text)
        assertEquals("", WhatsAppPhotoRules.caption("  \n ").text)
        assertTrue(WhatsAppPhotoRules.caption("  ").ok)
        assertEquals("By the canal", WhatsAppPhotoRules.caption("By the canal").text)
        assertEquals(WhatsAppRules.TextProblem.TOO_LONG, WhatsAppPhotoRules.caption("x".repeat(1001)).problem)
        assertEquals(WhatsAppRules.TextProblem.UNSUPPORTED, WhatsAppPhotoRules.caption("a\u0000").problem)
    }

    @Test
    fun suggestedRepliesAreCleanedToAtMostThreeShortOnes() {
        assertEquals(
            listOf("On my way", "Which side?", "Give me 5 min"),
            WhatsAppReplyRules.clean(listOf(" On my way ", "", "Which side?", "On my way", "Give me 5 min", "Fourth")),
        )
        assertTrue("overlong or unsendable", WhatsAppReplyRules.clean(listOf("x".repeat(101), "bad\u0007")).isEmpty())
        assertEquals(listOf("Two lines here"), WhatsAppReplyRules.clean(listOf("Two\nlines here")))
        assertTrue(WhatsAppReplyRules.clean(emptyList()).isEmpty())
        assertEquals(listOf("x".repeat(100)), WhatsAppReplyRules.clean(listOf("x".repeat(100))))
        assertEquals("case-insensitive duplicates", listOf("On my way", "Which side?"), WhatsAppReplyRules.clean(listOf("On my way", "ON MY WAY", "Which side?")))
    }

    @Test
    fun nothingPrivateInLogs() {
        val a = WhatsAppAttachment("id1", fixture, 16, 16, "By the canal")
        assertFalse(a.toString().contains("canal"))
        val s = WhatsAppSuggestion("wc_1", "wm_1", 1, listOf("On my way"))
        assertFalse(s.toString().contains("way"))
        assertFalse(WhatsAppPhotoLoad.Ready(fixture, 16, 16).toString().contains("/9j/"))
    }
}
