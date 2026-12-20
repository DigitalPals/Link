package nl.digitalpals.link.store

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.FileNotFoundException
import nl.digitalpals.link.domain.WhatsAppPhotoRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class WhatsAppPhotoFilesTest {
    @Test
    fun aPickedPngBecomesASmallerDecodableJpegAndTheTemporaryFileGoes() {
        val ctx = RuntimeEnvironment.getApplication()
        val uri = requireNotNull(PhotoProvider.cameraUri(ctx))
        val file = requireNotNull(PhotoProvider.cameraFile(ctx, uri))
        try {
            val bitmap = Bitmap.createBitmap(3072, 1536, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(0xff3b8094.toInt())
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
            // Supply real bytes directly. Robolectric's simulated file descriptor isn't
            // an Android native descriptor that the ImageDecoder codec can read.
            val source = ImageDecoder.createSource(file.readBytes())
            val photo = requireNotNull(PhotoProvider.prepare(source, "test"))
            assertTrue(WhatsAppPhotoRules.sendable(photo.jpeg))
            val decoded = requireNotNull(BitmapFactory.decodeByteArray(photo.jpeg, 0, photo.jpeg.size))
            assertEquals(2048, decoded.width)
            assertEquals(1024, decoded.height)
            decoded.recycle()
            assertNull(PhotoProvider.cameraFile(ctx, uri.buildUpon().authority("other.app").build()))
            assertNull(PhotoProvider.cameraFile(ctx, Uri.withAppendedPath(uri, "extra")))
        } finally {
            PhotoProvider.dropCamera(ctx, uri)
        }
        assertFalse(file.exists())
    }

    @Test
    fun aShareIsReadOnlyAndCannotBeOpenedAfterSignOut() {
        val ctx = RuntimeEnvironment.getApplication()
        val provider = Robolectric.setupContentProvider(PhotoProvider::class.java, ctx.packageName + ".photos")
        val uri = PhotoProvider.share(ctx, byteArrayOf(1, 2, 3))
        assertNull(PhotoProvider.cameraFile(ctx, uri))
        assertThrows(SecurityException::class.java) { provider.openFile(uri, "w") }
        PhotoProvider.forgetShared()
        assertThrows(FileNotFoundException::class.java) { provider.openFile(uri, "r") }
    }
}
