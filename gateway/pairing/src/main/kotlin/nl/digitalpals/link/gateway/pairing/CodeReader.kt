package nl.digitalpals.link.gateway.pairing

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.Result
import com.google.zxing.ResultMetadataType
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import nl.digitalpals.link.gateway.contract.Invitation
import nl.digitalpals.link.gateway.contract.MAX_BYTES
import nl.digitalpals.link.gateway.contract.decode

/** What one camera frame held. Never carries the picture. */
internal sealed interface Scan {
    /** A current Link invitation: exactly its bytes. The caller claims it, then wipes the array. */
    class Invitation(val bytes: ByteArray) : Scan { override fun toString() = "Scan.Invitation" }
    /** A Link invitation whose deadline passed by this Pixel's clock. */
    data object Expired : Scan
    /** A QR code that isn't a Link invitation. Dropped: never opened, followed or saved. */
    data object Other : Scan
    /** No QR code in the frame. */
    data object Nothing : Scan
}

/**
 * Reads the Link app's pairing QR code from camera frames, offline. The code holds
 * exactly the invitation's bytes in byte mode; anything else is [Scan.Other]. One
 * frame at a time, from any thread. It keeps nothing between frames and never logs.
 */
internal class CodeReader(private val wallSeconds: () -> Long = { System.currentTimeMillis() / 1000 }) {
    private val qr = QRCodeReader()
    private val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))

    /** One frame's luminance plane (Y of YUV_420_888); reads a centred square crop. */
    @Synchronized fun read(luminance: ByteArray, width: Int, height: Int, rowStride: Int = width): Scan {
        require(width > 0 && height > 0 && rowStride >= width)
        require(luminance.size.toLong() >= rowStride.toLong() * (height - 1) + width)
        val side = maxOf(1, minOf(width, height) * 4 / 5)
        val source = PlanarYUVLuminanceSource(
            luminance, rowStride, height, (width - side) / 2, (height - side) / 2, side, side, false,
        )
        val result = try {
            qr.decode(BinaryBitmap(HybridBinarizer(source)), hints)
        } catch (_: ReaderException) {
            return Scan.Nothing // not found, checksum or format: nothing readable in this frame
        } catch (_: RuntimeException) {
            return Scan.Nothing // a frame ZXing couldn't handle is still just a frame without a code
        }
        val payload = payload(result) ?: return Scan.Other
        val invitation = decode<Invitation>(payload)
        val now = wallSeconds()
        val scan = when {
            invitation == null -> Scan.Other // not an invitation, or not the exact canonical one
            invitation.current(now) -> Scan.Invitation(payload)
            invitation.expires <= now -> Scan.Expired
            else -> Scan.Other // further ahead than any invitation Link makes
        }
        if (scan !is Scan.Invitation) payload.fill(0)
        return scan
    }

    /**
     * The code's bytes exactly, from its byte segments, or null. A code with any other
     * segment (digits, letters, kanji) or more than an invitation can hold isn't Link's.
     * Wipes ZXing's byte copies; its decoded text is a String, which can't be wiped.
     */
    internal fun payload(result: Result): ByteArray? {
        val segments = (result.resultMetadata?.get(ResultMetadataType.BYTE_SEGMENTS) as? List<*>)
            ?.filterIsInstance<ByteArray>().orEmpty()
        val text = result.text.orEmpty()
        try {
            val size = segments.sumOf { it.size }
            if (segments.isEmpty() || size > MAX_BYTES || text.length != size) return null
            val bytes = ByteArray(size)
            var at = 0
            for (segment in segments) {
                segment.copyInto(bytes, at)
                at += segment.size
            }
            // Byte segments only: the decoded text is these bytes, one character each.
            if (bytes.indices.all { text[it] == (bytes[it].toInt() and 0xff).toChar() }) return bytes
            bytes.fill(0)
            return null
        } finally {
            segments.forEach { it.fill(0) }
            result.rawBytes?.fill(0)
        }
    }
}
