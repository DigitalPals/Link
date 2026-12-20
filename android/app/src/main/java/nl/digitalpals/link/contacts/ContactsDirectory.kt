package nl.digitalpals.link.contacts

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.PhoneLookup
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.digitalpals.link.domain.ContactIndex
import nl.digitalpals.link.domain.ContactLookup
import nl.digitalpals.link.domain.ContactMatch
import nl.digitalpals.link.domain.ContactNumber
import nl.digitalpals.link.domain.ContactPhone

/**
 * The phone's own address book, read-only (READ_CONTACTS, optional). Kept as an
 * in-memory index (contact number key → name and label, and every contact with
 * a phone number for the Contacts list and the person page), read off the main
 * thread, rebuilt when contacts change and when the app comes to the
 * foreground. A cold push for an incoming call looks up just its one number.
 * Nothing about contacts is written to disk, sent anywhere or logged; without
 * the permission everything works as before, with numbers only.
 */
class ContactsDirectory(private val context: Context, private val scope: CoroutineScope) : ContactLookup {
    private val resolver: ContentResolver get() = context.contentResolver
    private val _index = MutableStateFlow(ContactIndex.EMPTY)

    /** The current index; [ContactIndex.EMPTY] without permission or before the first read. */
    val index: StateFlow<ContactIndex> = _index

    /** Called on the main thread after each rebuild, and when a loaded index is dropped (the call screens re-read the name). */
    @Volatile
    var onChanged: () -> Unit = {}

    /**
     * How many times the address book was read or forgotten (written on the main thread).
     * A photo-only edit keeps the index (its rows are the same), so ContactPhotos lists
     * the thumbnails again when this changes, not when the index does.
     */
    @Volatile
    var generation: Long = 0L
        private set

    private var loadJob: Job? = null
    private var observer: ContentObserver? = null

    val allowed: Boolean
        get() = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    override fun find(number: String): ContactMatch? = _index.value.find(number)

    /** App start, foreground, permission granted: read the address book again, or forget it without permission. */
    fun refresh() {
        if (!allowed) {
            clear()
            return
        }
        watch()
        reload(delayMs = 0)
    }

    /** Sign-out (or permission gone): drop the index and stop watching. Names shown from it go too. */
    fun clear() {
        loadJob?.cancel()
        loadJob = null
        observer?.let { runCatching { resolver.unregisterContentObserver(it) } }
        observer = null
        val had = _index.value.loaded
        generation++
        _index.value = ContactIndex.EMPTY
        if (had) onChanged()
    }

    /**
     * For a cold push or notification: the index when it is loaded, otherwise a
     * single lookup of [number]. Blocks on the content provider; call it off the
     * main thread (the FCM handler's own thread is fine).
     */
    fun lookupNow(number: String): ContactMatch? = lookupCold(number)?.match

    /**
     * A caller's contact: the name and label for a number, which contact that is, and
     * (from a cold lookup, [photoRead]) its thumbnail's URI, null when it has no photo.
     * From a loaded index [photoRead] is false: ContactPhotos knows the photos then.
     * Never logged.
     */
    class ColdContact(val match: ContactMatch, val contactId: Long?, val thumbnail: Uri?, val photoRead: Boolean) {
        override fun toString(): String = "ColdContact(…)"
    }

    /**
     * [lookupNow], with the contact and its photo: the index when it is loaded, otherwise
     * ONE PhoneLookup query that reads the name, the label and the thumbnail URI together
     * (a cold push needs both, and no second query). Blocks; call it off the main thread.
     */
    fun lookupCold(number: String): ColdContact? {
        val idx = _index.value
        if (idx.loaded) {
            val match = idx.find(number) ?: return null
            return ColdContact(match, idx.contactFor(number)?.id, null, photoRead = false)
        }
        if (!allowed || ContactNumber.key(number) == null) return null
        return try {
            val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            // CONTACT_ID, as readAll() reads: contacts sharing a number are ordered the same way.
            val projection = arrayOf(
                PhoneLookup.CONTACT_ID, PhoneLookup.DISPLAY_NAME, PhoneLookup.STARRED, PhoneLookup.NUMBER,
                PhoneLookup.TYPE, PhoneLookup.LABEL, PhoneLookup.PHOTO_THUMBNAIL_URI,
            )
            val thumbs = HashMap<Long, String>()
            val phones = resolver.query(uri, projection, null, null, null)?.use { c ->
                readPhones(c, c.getColumnIndex(PhoneLookup.CONTACT_ID), c.getColumnIndex(PhoneLookup.DISPLAY_NAME), c.getColumnIndex(PhoneLookup.STARRED),
                    c.getColumnIndex(PhoneLookup.NUMBER), c.getColumnIndex(PhoneLookup.TYPE), c.getColumnIndex(PhoneLookup.LABEL),
                    c.getColumnIndex(PhoneLookup.PHOTO_THUMBNAIL_URI), thumbs)
            }.orEmpty()
            val best = ContactIndex.bestPhone(number, phones) ?: return null
            ColdContact(
                ContactMatch(best.name, best.label?.takeIf { it.isNotBlank() }),
                best.contactId,
                thumbs[best.contactId]?.let(Uri::parse),
                photoRead = true,
            )
        } catch (e: RuntimeException) {
            // SecurityException (permission just withdrawn) or a provider failure: numbers only.
            Log.w(TAG, "contact lookup failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** [lookupNow] on the IO dispatcher. */
    suspend fun resolve(number: String): ContactMatch? = withContext(Dispatchers.IO) { lookupNow(number) }

    /**
     * The given name of [number]'s contact, for the assistant's greeting (contract 4.16): from
     * the index when it is loaded, otherwise one lookup and one read of its structured name.
     * Null for an unknown number, without permission, or for a contact without a given name.
     * Never logged.
     */
    suspend fun givenName(number: String): String? = withContext(Dispatchers.IO) {
        val idx = _index.value
        if (idx.loaded) return@withContext idx.contactFor(number)?.givenName
        val id = lookupCold(number)?.contactId ?: return@withContext null
        readGivenName(id)
    }

    private fun readGivenName(contactId: Long): String? = try {
        resolver.query(
            Data.CONTENT_URI,
            arrayOf(StructuredName.GIVEN_NAME),
            "${Data.CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?",
            arrayOf(contactId.toString(), StructuredName.CONTENT_ITEM_TYPE),
            Data._ID,
        )?.use { c ->
            var found: String? = null
            while (found == null && c.moveToNext()) found = c.getString(0)?.trim()?.takeIf(String::isNotEmpty)
            found
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "given name lookup failed: ${e.javaClass.simpleName}")
        null
    }

    private fun watch() {
        if (observer != null) return
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                // Syncs change many rows at once: read once they settle.
                reload(delayMs = CHANGE_DELAY_MS)
            }
        }
        try {
            resolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, o)
            observer = o
        } catch (e: RuntimeException) {
            Log.w(TAG, "can't watch contacts: ${e.javaClass.simpleName}")
        }
    }

    private fun reload(delayMs: Long) {
        loadJob?.cancel()
        loadJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            if (!allowed) {
                clear()
                return@launch
            }
            val next = withContext(Dispatchers.IO) {
                val rows = readAll() ?: return@withContext null
                // The same rows as the index has (a foreground with no edits): keep it, so
                // nothing downstream recomputes and the photo cache stays as it is.
                val current = _index.value
                if (current.loaded && rows == current.source) current else ContactIndex.of(rows)
            } ?: return@launch
            generation++
            if (next === _index.value) return@launch
            _index.value = next
            onChanged()
        }
    }

    /**
     * Every phone number of every contact, with the contact's lookup key, its given
     * name and which number is its default, in one read of the Data table (phone and
     * structured-name rows); null when the provider can't be read. The index is built
     * from these rows only when they differ from the current index's.
     */
    private fun readAll(): List<ContactPhone>? = try {
        val projection = arrayOf(
            Data.CONTACT_ID, Data.LOOKUP_KEY, Data.DISPLAY_NAME_PRIMARY, Data.STARRED, Data.MIMETYPE,
            Data.DATA1, Data.DATA2, Data.DATA3, Data.IS_PRIMARY, Data.IS_SUPER_PRIMARY,
        )
        val selection = "${Data.MIMETYPE} IN (?, ?)"
        val args = arrayOf(Phone.CONTENT_ITEM_TYPE, StructuredName.CONTENT_ITEM_TYPE)
        resolver.query(Data.CONTENT_URI, projection, selection, args, "${Data.CONTACT_ID}, ${Data._ID}")?.use(::readRows).orEmpty()
    } catch (e: RuntimeException) {
        Log.w(TAG, "can't read contacts: ${e.javaClass.simpleName}")
        null
    }

    private fun readRows(c: Cursor): List<ContactPhone> {
        val id = c.getColumnIndex(Data.CONTACT_ID)
        val lookup = c.getColumnIndex(Data.LOOKUP_KEY)
        val name = c.getColumnIndex(Data.DISPLAY_NAME_PRIMARY)
        val starred = c.getColumnIndex(Data.STARRED)
        val mime = c.getColumnIndex(Data.MIMETYPE)
        val d1 = c.getColumnIndex(Data.DATA1)
        val d2 = c.getColumnIndex(Data.DATA2)
        val d3 = c.getColumnIndex(Data.DATA3)
        val primary = c.getColumnIndex(Data.IS_PRIMARY)
        val superPrimary = c.getColumnIndex(Data.IS_SUPER_PRIMARY)
        if (id < 0 || name < 0 || mime < 0 || d1 < 0) return emptyList()
        val given = HashMap<Long, String>()
        val phones = ArrayList<ContactPhone>(c.count.coerceAtLeast(0))
        while (c.moveToNext()) {
            val contactId = c.getLong(id)
            when (c.getString(mime)) {
                StructuredName.CONTENT_ITEM_TYPE -> {
                    // DATA2 is GIVEN_NAME for structured names.
                    val g = if (d2 >= 0) c.getString(d2)?.trim() else null
                    if (!g.isNullOrEmpty()) given.putIfAbsent(contactId, g)
                }
                Phone.CONTENT_ITEM_TYPE -> {
                    val n = c.getString(d1) ?: continue
                    val display = c.getString(name)?.takeIf { it.isNotBlank() } ?: continue
                    val t = if (d2 >= 0 && !c.isNull(d2)) c.getInt(d2) else Phone.TYPE_OTHER
                    val custom = if (d3 >= 0) c.getString(d3) else null
                    phones += ContactPhone(
                        contactId = contactId,
                        name = display,
                        starred = starred >= 0 && c.getInt(starred) != 0,
                        number = n,
                        label = runCatching { Phone.getTypeLabel(context.resources, t, custom).toString() }.getOrNull(),
                        lookupKey = if (lookup >= 0) c.getString(lookup) else null,
                        isDefault = (superPrimary >= 0 && c.getInt(superPrimary) != 0) || (primary >= 0 && c.getInt(primary) != 0),
                    )
                }
            }
        }
        return phones.map { p -> given[p.contactId]?.let { p.copy(givenName = it) } ?: p }
    }

    private fun readPhones(
        c: Cursor,
        id: Int,
        name: Int,
        starred: Int,
        number: Int,
        type: Int,
        label: Int,
        thumb: Int,
        thumbs: MutableMap<Long, String>,
    ): List<ContactPhone> {
        if (id < 0 || name < 0 || number < 0) return emptyList()
        val out = ArrayList<ContactPhone>(c.count.coerceAtLeast(0))
        while (c.moveToNext()) {
            if (thumb >= 0) c.getString(thumb)?.let { thumbs.putIfAbsent(c.getLong(id), it) }
            val n = c.getString(number) ?: continue
            val display = c.getString(name)?.takeIf { it.isNotBlank() } ?: continue
            val t = if (type >= 0 && !c.isNull(type)) c.getInt(type) else Phone.TYPE_OTHER
            val custom = if (label >= 0) c.getString(label) else null
            val typeLabel = runCatching { Phone.getTypeLabel(context.resources, t, custom).toString() }.getOrNull()
            out += ContactPhone(
                contactId = c.getLong(id),
                name = display,
                starred = starred >= 0 && c.getInt(starred) != 0,
                number = n,
                label = typeLabel,
            )
        }
        return out
    }

    private companion object {
        const val TAG = "LinkContacts"
        const val CHANGE_DELAY_MS = 1_500L
    }
}
