package nl.digitalpals.link.qr

import com.google.zxing.WriterException
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.decoder.Mode
import com.google.zxing.qrcode.encoder.Encoder

/**
 * The Add gateway QR code (gateway/contract/README.md): exactly the invitation's bytes in
 * plain byte mode, error correction M, the smallest version that fits, with no ECI or
 * other segment, no URL and no prefix. Made on this phone only: nothing is sent, saved or
 * logged, and the screen that draws it is `FLAG_SECURE`.
 *
 * Link Gateway's tests read this file's codes with the Pixel's own scanner
 * (gateway/pairing `LinkAppCodeTest`), so this folder holds this file only and it uses
 * Kotlin and ZXing core only: no Android or other Link app code.
 */
object InvitationQr {
    /** White modules around the code that a scanner needs; the drawing adds them. */
    const val QUIET = 4

    /** The most the Pixel's scanner reads (its `MAX_BYTES`); an invitation is about 180. */
    const val MAX_CHARS = 1024

    /** One code: [size]×[size] modules without the quiet zone. Never prints what it holds. */
    class Code internal constructor(val size: Int, val version: Int, private val modules: BooleanArray) {
        fun dark(x: Int, y: Int): Boolean = modules[y * size + x]

        override fun toString() = "InvitationQr.Code(version=$version)"
    }

    /**
     * The code for [invitation], or null when it can't be one the Pixel reads: empty, too
     * long, or anything but printable ASCII (a canonical invitation is ASCII, so its
     * characters are its bytes). The caller then shows the text alone.
     */
    fun encode(invitation: String): Code? {
        if (invitation.isEmpty() || invitation.length > MAX_CHARS || invitation.any { it !in ' '..'~' }) return null
        // No hints: ZXing's plain byte mode, without QR_COMPACT's mixed segments or an ECI.
        val qr = try {
            Encoder.encode(invitation, ErrorCorrectionLevel.M)
        } catch (_: WriterException) {
            return null
        }
        if (qr.mode != Mode.BYTE || qr.ecLevel != ErrorCorrectionLevel.M) return null
        val matrix = qr.matrix
        val size = matrix.width
        return Code(size, qr.version.versionNumber, BooleanArray(size * size) { matrix.get(it % size, it / size) == ONE })
    }

    private const val ONE: Byte = 1
}
