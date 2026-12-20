package nl.digitalpals.link.contacts

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nl.digitalpals.link.domain.ContactNumber
import nl.digitalpals.link.ui.PhotoSource

/**
 * The address book's contact photos (thumbnails, about 96 px), for the avatars in
 * Contacts, favourites, search, the person page and the call screens, and for the
 * incoming-call notification. Only with READ_CONTACTS (no prompt of its own).
 *
 * Which contacts have a photo is read in one query per read of the address book
 * ([ContactsDirectory.generation]), by one thread while the others wait for it, so
 * rows without one never touch the provider; the thumbnails themselves are decoded
 * on the IO dispatcher and kept in a small in-memory LRU cache, which keeps every
 * photo that didn't change across reads. Nothing is written to disk or logged.
 */
class ContactPhotos(private val context: Context, private val directory: ContactsDirectory) : PhotoSource {
    private val cache = object : LruCache<Long, Bitmap>(MAX_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.allocationByteCount
    }

    /** The contacts with a photo, and whether contacts may be read, for one read of the address book. */
    private class Listing(val generation: Long, val allowed: Boolean, val thumbs: Map<Long, Thumb>)

    @Volatile
    private var listing: Listing? = null
    private val listLock = Any()

    /** Contact number key → contact id, from cold pushes before the index has loaded. */
    private val coldIds = ConcurrentHashMap<String, Long>()

    /** Ids whose thumbnail didn't decode: not tried again until their photo changes. */
    private val broken = ConcurrentHashMap.newKeySet<Long>()

    override fun cached(contactId: Long): ImageBitmap? = cache.get(contactId)?.asImageBitmap()

    override suspend fun load(contactId: Long): ImageBitmap? = withContext(Dispatchers.IO) { loadNow(contactId)?.asImageBitmap() }

    override suspend fun contactFor(number: String): Long? = withContext(Dispatchers.IO) { contactNow(number) }

    /**
     * For a notification being built: the caller's photo only if it is in memory already
     * (from the index, or from a cold push's [prefetch] before the index has loaded).
     */
    fun cachedFor(number: String): Bitmap? {
        val idx = directory.index.value
        val id = if (idx.loaded) idx.contactFor(number)?.id else ContactNumber.key(number)?.let(coldIds::get)
        return id?.let { cache.get(it) }
    }

    /**
     * For a cold push on the FCM thread (blocks): loads the caller's photo into the
     * cache, so the incoming-call notification and the call screen have it at once.
     * A cold lookup read the thumbnail's URI already: no further query.
     */
    fun prefetch(number: String, caller: ContactsDirectory.ColdContact) {
        runCatching {
            val id = caller.contactId ?: return
            ContactNumber.key(number)?.let { coldIds[it] = id }
            if (!caller.photoRead) {
                loadNow(id)
                return
            }
            val thumb = caller.thumbnail ?: return
            if (cache.get(id) == null && id !in broken) decode(id, thumb)
        }
    }

    /** Drops cached photos and cold-push lookup ids (sign-out). */
    fun clear() {
        synchronized(listLock) {
            listing = null
        }
        cache.evictAll()
        broken.clear()
        coldIds.clear()
    }

    /** The thumbnail of [contactId], from the cache or the provider; blocks. */
    fun loadNow(contactId: Long): Bitmap? {
        val list = listing()
        if (!list.allowed) {
            cache.evictAll()
            return null
        }
        val thumb = list.thumbs[contactId]
        if (thumb == null) {
            cache.remove(contactId)
            broken.remove(contactId)
            return null
        }
        cache.get(contactId)?.let { return it }
        if (contactId in broken) return null
        return decode(contactId, Uri.parse(thumb.uri))
    }

    private fun decode(contactId: Long, uri: Uri): Bitmap? {
        val bitmap = try {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } catch (e: Exception) {
            // SecurityException (permission just withdrawn), a missing file, a bad image.
            Log.w(TAG, "contact photo not read: ${e.javaClass.simpleName}")
            null
        }
        if (bitmap == null) broken += contactId else cache.put(contactId, bitmap)
        return bitmap
    }

    /**
     * The contact whose number [number] is: the index when loaded, else a cold push's
     * answer, else the same single lookup a cold push makes; blocks.
     */
    private fun contactNow(number: String): Long? {
        val key = ContactNumber.key(number)
        if (!directory.allowed || key == null) return null
        val idx = directory.index.value
        if (idx.loaded) return idx.contactFor(number)?.id
        coldIds[key]?.let { return it }
        val id = directory.lookupCold(number)?.contactId ?: return null
        coldIds[key] = id
        return id
    }

    /**
     * Which contacts have a photo, listed once per read of the address book: the first
     * caller lists, the others wait for it. Photos that changed or went are dropped from
     * the cache; the rest stay.
     */
    private fun listing(): Listing {
        val generation = directory.generation
        listing?.let { if (it.generation == generation) return it }
        synchronized(listLock) {
            listing?.let { if (it.generation == generation) return it }
            // Withdrawing a permission ends the process, so one check per read is enough.
            val allowed = directory.allowed
            val thumbs = if (allowed) readThumbs() else emptyMap()
            // A failed listing is tried again next time.
            if (thumbs == null) return Listing(generation, allowed = true, emptyMap())
            val prev = listing
            if (prev != null) {
                for (id in changed(prev.thumbs, thumbs)) {
                    cache.remove(id)
                    broken.remove(id)
                }
            } else if (coldIds.isNotEmpty()) {
                // Evict cold-push prefetched photos once we have a real listing, so a
                // photo edited or removed before the first full listing is never stale.
                for (id in coldIds.values) {
                    cache.remove(id)
                    broken.remove(id)
                }
            }
            return Listing(generation, allowed, thumbs).also { listing = it }
        }
    }

    /** Every contact with a photo, its thumbnail URI and when it last changed; null when unreadable. */
    private fun readThumbs(): Map<Long, Thumb>? {
        val map = HashMap<Long, Thumb>()
        try {
            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(
                    ContactsContract.Contacts._ID,
                    ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
                    ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP,
                ),
                "${ContactsContract.Contacts.PHOTO_THUMBNAIL_URI} IS NOT NULL",
                null,
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val thumb = c.getString(1) ?: continue
                    map[c.getLong(0)] = Thumb(thumb, if (c.isNull(2)) 0L else c.getLong(2))
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "contact photos not listed: ${e.javaClass.simpleName}")
            return null
        }
        return map
    }

    /**
     * A contact's thumbnail URI and when the contact last changed. The URI names the
     * contact, not the picture, so a new photo shows only in [updated].
     */
    internal data class Thumb(val uri: String, val updated: Long)

    internal companion object {
        const val TAG = "LinkContacts"
        const val MAX_BYTES = 6 * 1024 * 1024

        /** The ids of [old] whose photo is different or gone in [new]: those leave the cache. */
        fun changed(old: Map<Long, Thumb>, new: Map<Long, Thumb>): List<Long> =
            old.entries.filter { (id, thumb) -> new[id] != thumb }.map { it.key }
    }
}
