package nl.digitalpals.link.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap

/**
 * Contact photos for the avatars (ContactsDirectory's ContactPhotos in the app). Loads
 * happen off the main thread; [cached] is what is already in memory, so a row
 * scrolled back into view draws its photo at once.
 */
interface PhotoSource {
    /** The thumbnail of [contactId] already in memory; null when not loaded yet or there is none. */
    fun cached(contactId: Long): ImageBitmap?

    /** The thumbnail of [contactId]; null when the contact has none or contacts aren't allowed. */
    suspend fun load(contactId: Long): ImageBitmap?

    /** The contact whose number [number] is, for the call screens (which know only the number). */
    suspend fun contactFor(number: String): Long?

    companion object {
        /** No photos: tests, screenshots, and before the graph exists. */
        val NONE = object : PhotoSource {
            override fun cached(contactId: Long): ImageBitmap? = null
            override suspend fun load(contactId: Long): ImageBitmap? = null
            override suspend fun contactFor(number: String): Long? = null
        }
    }
}

val LocalPhotos = staticCompositionLocalOf { PhotoSource.NONE }

/** The photo of [contactId], once loaded; null while loading, without one, or for no contact. */
@Composable
fun rememberContactPhoto(contactId: Long?): ImageBitmap? {
    val photos = LocalPhotos.current
    val photo by produceState(contactId?.let(photos::cached), photos, contactId) {
        if (value == null && contactId != null) value = photos.load(contactId)
    }
    return photo
}

/** The photo of the contact whose number is [number] (the call screens); null when there is none. */
@Composable
fun rememberNumberPhoto(number: String?): ImageBitmap? {
    val photos = LocalPhotos.current
    val photo by produceState<ImageBitmap?>(null, photos, number) {
        val id = number?.let { photos.contactFor(it) } ?: return@produceState
        value = photos.cached(id) ?: photos.load(id)
    }
    return photo
}
