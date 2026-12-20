package nl.digitalpals.link.store

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import nl.digitalpals.link.domain.WhatsAppAttachment
import nl.digitalpals.link.domain.WhatsAppPhotoRules

/**
 * Photos in and out of Link without a picture cache on disk (docs/android-app.md, section 9n).
 *
 * - `share/<token>.jpg`: a photo handed to another app by Share, served from memory through a
 *   pipe for ten minutes at most; never written to a file.
 * - `camera/<token>.jpg`: the one file the camera app writes a new photo to, in the app's own cache
 *   folder. Link reads it into memory and deletes it at once; anything left behind (the app
 *   stopped meanwhile) goes when Link starts.
 *
 * Not exported: other apps get a single URI only through a grant.
 */
class PhotoProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.let { sweepCamera(it) }
        return true
    }

    override fun getType(uri: Uri): String = JPEG

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val size: Long? = when (kind(uri)) {
            SHARE -> token(uri)?.let(shared::get)?.bytes?.size?.toLong()
            CAMERA -> context?.let { cameraFile(it, uri) }?.length()
            else -> null
        }
        val row = cols.map { c ->
            when (c) {
                OpenableColumns.DISPLAY_NAME -> "Link photo.jpg"
                OpenableColumns.SIZE -> size
                else -> null
            }
        }
        return MatrixCursor(cols, 1).apply { addRow(row) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        return when (kind(uri)) {
            SHARE -> {
                if (mode != "r") throw SecurityException("read only")
                val entry = token(uri)?.let(shared::get)?.takeIf { it.expiresAt > System.currentTimeMillis() } ?: throw java.io.FileNotFoundException()
                openPipeHelper(uri, JPEG, null, entry.bytes) { out, _, _, _, bytes ->
                    runCatching { FileOutputStream(out.fileDescriptor).use { it.write(bytes) } }
                }
            }
            CAMERA -> {
                val f = cameraFile(ctx, uri) ?: throw java.io.FileNotFoundException()
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
            }
            else -> throw java.io.FileNotFoundException()
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private class Shared(val bytes: ByteArray, val expiresAt: Long)

    companion object {
        private const val TAG = "LinkPhotos"
        private const val JPEG = "image/jpeg"
        private const val SHARE = "share"
        private const val CAMERA = "camera"
        private const val SHARE_FOR_MS = 10 * 60_000L
        private val TOKEN = Regex("^[0-9a-f]{32}\\.jpg$")
        private val shared = ConcurrentHashMap<String, Shared>()

        private fun authority(ctx: Context) = ctx.packageName + ".photos"

        private fun kind(uri: Uri): String? = uri.pathSegments.takeIf { it.size == 2 }?.first()

        private fun token(uri: Uri): String? = uri.pathSegments.getOrNull(1)?.takeIf(TOKEN::matches)

        private fun newToken() = UUID.randomUUID().toString().replace("-", "") + ".jpg"

        private fun cameraDir(ctx: Context) = File(ctx.cacheDir, "wa-camera")

        /** The camera's file behind [uri], only inside Link's own camera folder. */
        fun cameraFile(ctx: Context, uri: Uri): File? {
            if (uri.authority != authority(ctx) || kind(uri) != CAMERA) return null
            val t = token(uri) ?: return null
            return File(cameraDir(ctx), t)
        }

        /** A file for the camera app to write one new photo to (read it, then [dropCamera]); null when storage refuses. */
        fun cameraUri(ctx: Context): Uri? = try {
            val dir = cameraDir(ctx).apply { mkdirs() }
            val t = newToken()
            if (!File(dir, t).createNewFile()) error("not created")
            Uri.Builder().scheme("content").authority(authority(ctx)).appendPath(CAMERA).appendPath(t).build()
        } catch (e: Exception) {
            Log.i(TAG, "no camera file: ${e.javaClass.simpleName}")
            null
        }

        /** Deletes the camera's file behind [uri] (after it was read, or when the camera was cancelled). */
        fun dropCamera(ctx: Context, uri: Uri) {
            cameraFile(ctx, uri)?.delete()
        }

        /** Whatever a camera run left behind: at start, sign-out and another account. */
        fun sweepCamera(ctx: Context) {
            cameraDir(ctx).listFiles()?.forEach { it.delete() }
        }

        /** A content URI another app can read [jpeg] from, for a while, from memory. */
        fun share(ctx: Context, jpeg: ByteArray): Uri {
            val now = System.currentTimeMillis()
            shared.entries.removeIf { it.value.expiresAt <= now }
            val t = newToken()
            shared[t] = Shared(jpeg, now + SHARE_FOR_MS)
            return Uri.Builder().scheme("content").authority(authority(ctx)).appendPath(SHARE).appendPath(t).build()
        }

        /** Sign-out or another account: shared photos stop being served. */
        fun forgetShared() = shared.clear()

        /**
         * A picked or taken picture, made ready to send: upright (its orientation applied), at most
         * [WhatsAppPhotoRules.SEND_EDGE] on its longest edge, a fresh JPEG without the original's
         * metadata (location, camera), and no more than [WhatsAppPhotoRules.MAX_BYTES]. Null when it
         * can't be read as a picture. Off the main thread.
         */
        fun prepare(ctx: Context, uri: Uri, id: String = UUID.randomUUID().toString()): WhatsAppAttachment? = try {
            prepare(ImageDecoder.createSource(ctx.contentResolver, uri), id)
        } catch (e: Exception) {
            Log.i(TAG, "photo not readable: ${e.javaClass.simpleName}")
            null
        }

        internal fun prepare(source: ImageDecoder.Source, id: String): WhatsAppAttachment? {
            for (scale in listOf(1.0, 0.75, 0.5)) {
                val bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val (w, h) = WhatsAppPhotoRules.sendSize(info.size.width, info.size.height, scale)
                    decoder.setTargetSize(w, h)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                }
                try {
                    for (q in WhatsAppPhotoRules.SEND_QUALITIES) {
                        val buf = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, q, buf)
                        val jpeg = buf.toByteArray()
                        if (WhatsAppPhotoRules.sendable(jpeg)) {
                            return WhatsAppAttachment(id, jpeg, bmp.width, bmp.height)
                        }
                    }
                } finally {
                    bmp.recycle()
                }
            }
            return null
        }

        /**
         * Save in the phone's Pictures › Link, on the person's tap only: the one copy that stays,
         * where they chose. True when it was written.
         */
        fun saveToPictures(ctx: Context, jpeg: ByteArray): Boolean {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "Link-${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, JPEG)
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Link")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            // Storage full, unmounted or refused: say so, never crash.
            val item = try {
                resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            } catch (e: Exception) {
                Log.i(TAG, "photo not saved: ${e.javaClass.simpleName}")
                null
            } ?: return false
            return try {
                resolver.openOutputStream(item)?.use { it.write(jpeg) } ?: error("no stream")
                resolver.update(item, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                true
            } catch (e: Exception) {
                Log.i(TAG, "photo not saved: ${e.javaClass.simpleName}")
                runCatching { resolver.delete(item, null, null) }
                false
            }
        }
    }
}
