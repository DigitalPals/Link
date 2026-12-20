package nl.digitalpals.link.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.compose.ui.geometry.Rect
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.math.roundToInt
import nl.digitalpals.link.qr.InvitationQr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * The Add gateway QR code as the window really draws it (Robolectric's native graphics):
 * its pixels, checked module by module against [InvitationQr], then read by ZXing.
 */
internal object DrawnCode {
    /** The window's pixels inside [bounds] (the code's bounds in the window). */
    fun pixels(window: View, bounds: Rect): Bitmap {
        val whole = Bitmap.createBitmap(window.width, window.height, Bitmap.Config.ARGB_8888)
        window.draw(Canvas(whole))
        val left = bounds.left.roundToInt()
        val top = bounds.top.roundToInt()
        return Bitmap.createBitmap(whole, left, top, bounds.right.roundToInt() - left, bounds.bottom.roundToInt() - top)
    }

    /**
     * Asserts [drawn] is [code] exactly: square, a whole number of pixels per module, each
     * module's centre black where the code is dark and white elsewhere, the four-module
     * quiet zone white. Returns what ZXing reads from the pixels.
     */
    fun check(drawn: Bitmap, code: InvitationQr.Code): String {
        val span = code.size + 2 * InvitationQr.QUIET
        assertEquals("square", drawn.width, drawn.height)
        assertEquals("whole pixels per module", 0, drawn.width % span)
        val module = drawn.width / span
        assertTrue("at least 2 px a module", module >= 2)
        for (my in 0 until span) for (mx in 0 until span) {
            val x = mx - InvitationQr.QUIET
            val y = my - InvitationQr.QUIET
            val dark = x in 0 until code.size && y in 0 until code.size && code.dark(x, y)
            val pixel = drawn.getPixel(mx * module + module / 2, my * module + module / 2)
            val grey = (Color.red(pixel) + Color.green(pixel) + Color.blue(pixel)) / 3
            assertTrue("module ($mx, $my) is ${if (dark) "black" else "white"}: $grey", if (dark) grey < 24 else grey > 231)
        }
        val argb = IntArray(drawn.width * drawn.height)
        drawn.getPixels(argb, 0, drawn.width, 0, 0, drawn.width, drawn.height)
        val source = RGBLuminanceSource(drawn.width, drawn.height, argb)
        val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
    }
}
