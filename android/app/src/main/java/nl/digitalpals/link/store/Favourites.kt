package nl.digitalpals.link.store

import android.util.Log
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Favourite
import nl.digitalpals.link.api.FavouritesPutRequest
import nl.digitalpals.link.api.FavouritesResponse
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.FavouriteChange
import nl.digitalpals.link.domain.FavouritesCheck
import nl.digitalpals.link.domain.FavouritesRules
import nl.digitalpals.link.domain.NumberRefusal

/** `/v1/favourites` (contract 4.8), behind an interface for tests. */
interface FavouritesBackend {
    suspend fun get(): FavouritesResponse
    suspend fun put(request: FavouritesPutRequest): FavouritesResponse
}

class ApiFavouritesBackend(private val api: LinkApi) : FavouritesBackend {
    override suspend fun get() = api.favourites()
    override suspend fun put(request: FavouritesPutRequest) = api.putFavourites(request)
}

/**
 * The last list from the server, in app-private no-backup storage: favourites call offline.
 * Erased at sign-out. Written through [writer] (off the main thread in the app).
 */
class FavouritesCache(private val file: File, private val writer: DiskWriter = DiskWriter.IMMEDIATE) {
    fun load(): FavouritesResponse? = runCatching {
        if (!file.exists()) null else LinkJson.decodeFromString(FavouritesResponse.serializer(), file.readText())
    }.getOrNull()

    fun save(list: FavouritesResponse) = writer.write {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(LinkJson.encodeToString(FavouritesResponse.serializer(), list))
        if (!tmp.renameTo(file)) {
            file.delete(); tmp.renameTo(file)
        }
    }

    fun clear() = writer.write { file.delete() }
}

data class FavouritesState(
    /** E.164 (or 1233), in the shared order. */
    val numbers: List<String> = emptyList(),
    /** The server's version of [numbers]; null before the first answer (and no cache). */
    val version: Long? = null,
    /** A list is known: from the server, or from the cache. */
    val loaded: Boolean = false,
    /** The last request found no Link server: favourites still call, editing is off. */
    val offline: Boolean = false,
    /** A change is on its way to the server. */
    val saving: Boolean = false,
) {
    /** Edit, the stars and Add favourite need the server. */
    val canEdit: Boolean get() = !offline && version != null

    fun contains(number: String): Boolean = FavouritesRules.contains(numbers, number)
}

sealed interface FavouriteResult {
    /** Saved, or there was nothing to change. */
    data object Done : FavouriteResult

    /** Not saved; [message] says why (shown briefly). */
    data class Refused(val message: String) : FavouriteResult

    /** No Link server: nothing changed. */
    data object Offline : FavouriteResult
}

/**
 * The shared favourites on this phone (contract 4.8): the cached list (so they
 * call offline), reloads on the `favourites` event, a foreground, opening
 * Contacts and a stream reconnect, and one change at a time: checked with
 * [FavouritesRules] first, then the whole list PUT with the version it was made
 * from. A 409 means another phone changed the list meanwhile: reload, re-apply
 * the one change, send again. Numbers are never logged.
 */
class Favourites(
    private val scope: CoroutineScope,
    private val backend: () -> FavouritesBackend?,
    private val cache: FavouritesCache,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(initial())
    val state: StateFlow<FavouritesState> = _state

    /** One reload or change at a time, so each PUT carries the newest version. */
    private val lock = Mutex()

    /** Bumped at sign-out: a late answer for the old account is dropped. */
    private var epoch = 0

    private fun initial(): FavouritesState {
        val cached = cache.load() ?: return FavouritesState()
        return FavouritesState(numbers = cached.favourites.map { it.number }, version = cached.version, loaded = true)
    }

    /** Foreground, opening Contacts, a stream reconnect: GET the list. */
    fun refresh() {
        scope.launch { reload() }
    }

    /** A `favourites` event: reload unless this phone already has that version. */
    fun onEvent(version: Long) {
        if (version != _state.value.version) refresh()
    }

    /** Returns true when the server answered. */
    suspend fun reload(): Boolean = lock.withLock { load() }

    /** Applies [change] in the background and reports how it went. */
    fun change(change: FavouriteChange, onResult: (FavouriteResult) -> Unit = {}) {
        scope.launch { onResult(apply(change)) }
    }

    suspend fun apply(change: FavouriteChange): FavouriteResult = lock.withLock {
        val mine = epoch
        val b = backend() ?: return@withLock FavouriteResult.Offline
        if (_state.value.version == null && !load()) {
            return@withLock if (_state.value.offline) FavouriteResult.Offline else FavouriteResult.Refused(SERVER_REFUSED)
        }
        repeat(MAX_TRIES) {
            val base = _state.value
            val version = base.version ?: return@withLock FavouriteResult.Offline
            val next = FavouritesRules.apply(base.numbers, change) ?: return@withLock FavouriteResult.Done
            val numbers = when (val c = FavouritesRules.check(next)) {
                is FavouritesCheck.Refused -> return@withLock FavouriteResult.Refused(refusal(c.code, c.index == null))
                is FavouritesCheck.Ok -> c.numbers
            }
            // Shown at once; put back if the server says no.
            _state.update { it.copy(numbers = numbers, saving = true) }
            try {
                val r = b.put(FavouritesPutRequest(numbers.map(::Favourite), version))
                if (mine == epoch) accept(r)
                return@withLock FavouriteResult.Done
            } catch (e: CancellationException) {
                restore(base, mine)
                throw e
            } catch (e: ApiException) {
                if (mine != epoch) return@withLock FavouriteResult.Done
                if (e.httpStatus == 409) {
                    // Another phone was first: its list, then this phone's one change again.
                    Log.i(TAG, "favourites changed on the server; re-applying")
                    restore(base, mine)
                    if (!load()) return@withLock if (_state.value.offline) FavouriteResult.Offline else FavouriteResult.Refused(SERVER_REFUSED)
                    return@repeat
                }
                restore(base, mine)
                Log.w(TAG, "favourites refused: ${e.httpStatus} ${e.code}")
                if (e.httpStatus == 401) onUnauthorized()
                return@withLock FavouriteResult.Refused(if (e.httpStatus == 422) refusal(e.code, false) else SERVER_REFUSED)
            } catch (e: Exception) {
                restore(base, mine)
                if (mine == epoch) _state.update { it.copy(offline = true) }
                return@withLock FavouriteResult.Offline
            }
        }
        FavouriteResult.Refused(BUSY)
    }

    /** Sign-out: the list and its cache go. */
    fun clear() {
        epoch++
        cache.clear()
        _state.value = FavouritesState()
    }

    /** GET under [lock]; true when the server answered with a list. */
    private suspend fun load(): Boolean {
        val mine = epoch
        val b = backend() ?: return false
        return try {
            val r = b.get()
            if (mine == epoch) accept(r)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (mine == epoch) {
                _state.update { it.copy(offline = false) }
                if (e.httpStatus == 401) onUnauthorized()
            }
            false
        } catch (e: Exception) {
            if (mine == epoch) _state.update { it.copy(offline = true) }
            false
        }
    }

    private fun accept(r: FavouritesResponse) {
        cache.save(r)
        _state.value = FavouritesState(numbers = r.favourites.map { it.number }, version = r.version, loaded = true)
    }

    private fun restore(base: FavouritesState, mine: Int) {
        if (mine == epoch) _state.value = base.copy(saving = false)
    }

    private companion object {
        const val TAG = "LinkFavourites"
        const val MAX_TRIES = 3
        const val SERVER_REFUSED = "The Link server didn't take the change. Try again."
        const val BUSY = "Favourites keep changing on your other phone. Try again."

        fun refusal(code: String, tooMany: Boolean): String = when {
            tooMany -> "Favourites hold up to ${FavouritesRules.MAX} numbers."
            code == "invalid_field" -> "That number is already a favourite."
            else -> NumberRefusal.fromCode(code)?.message ?: SERVER_REFUSED
        }
    }
}
