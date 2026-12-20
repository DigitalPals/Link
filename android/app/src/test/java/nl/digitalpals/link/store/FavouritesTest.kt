package nl.digitalpals.link.store

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Favourite
import nl.digitalpals.link.api.FavouritesPutRequest
import nl.digitalpals.link.api.FavouritesResponse
import nl.digitalpals.link.domain.FavouriteChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared favourites (contract 4.8) against a fake server that behaves like
 * the call service: versions, 409 on a stale version, 422 on a bad list.
 * Made-up numbers only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FavouritesTest {
    private val anna = "+31612345678"
    private val bram = "+31612884410"
    private val doctor = "+31201234567"

    /** The call service's favourites, in memory. */
    private class FakeServer(var list: List<String> = emptyList(), var version: Long = 0) : FavouritesBackend {
        val puts = mutableListOf<FavouritesPutRequest>()
        var gets = 0
        var offline = false
        var refuseNext: ApiException? = null

        /** Another phone's change, made between this phone's GET and PUT. */
        var before: (() -> Unit)? = null

        override suspend fun get(): FavouritesResponse {
            if (offline) throw IOException("no route to host")
            gets++
            return FavouritesResponse(list.map(::Favourite), version)
        }

        override suspend fun put(request: FavouritesPutRequest): FavouritesResponse {
            if (offline) throw IOException("no route to host")
            before?.invoke()
            before = null
            puts += request
            refuseNext?.let {
                refuseNext = null
                throw it
            }
            if (request.version != version) throw ApiException(409, "favourites_changed")
            val next = request.favourites.map { it.number }
            if (next != list) {
                list = next
                version++
            }
            return FavouritesResponse(list.map(::Favourite), version)
        }
    }

    private val dir: File = Files.createTempDirectory("favourites").toFile()
    private val cacheFile = File(dir, "favourites.json")

    private fun favourites(scope: TestScope, server: FakeServer?, onUnauthorized: () -> Unit = {}) =
        Favourites(scope, { server }, FavouritesCache(cacheFile), onUnauthorized)

    @Test
    fun loadsTheListAndCachesItSoFavouritesCallOffline() = runTest {
        val server = FakeServer(listOf(anna, doctor), version = 7)
        val f = favourites(this, server)
        assertFalse(f.state.value.loaded)
        assertTrue(f.reload())
        assertEquals(listOf(anna, doctor), f.state.value.numbers)
        assertEquals(7L, f.state.value.version)
        assertTrue(f.state.value.canEdit)

        // A new start without the server: the cached list, editing off.
        server.offline = true
        val again = favourites(this, server)
        assertEquals(listOf(anna, doctor), again.state.value.numbers)
        assertTrue(again.state.value.loaded)
        assertFalse(again.reload())
        assertTrue(again.state.value.offline)
        assertFalse(again.state.value.canEdit)
        assertEquals(listOf(anna, doctor), again.state.value.numbers)
    }

    @Test
    fun signOutErasesTheListAndItsCache() = runTest {
        val f = favourites(this, FakeServer(listOf(anna), version = 3))
        f.reload()
        assertTrue(cacheFile.exists())
        f.clear()
        assertFalse(cacheFile.exists())
        assertEquals(FavouritesState(), f.state.value)
        assertNull(FavouritesCache(cacheFile).load())
    }

    @Test
    fun aChangeSendsTheWholeListWithTheVersionItWasMadeFrom() = runTest {
        val server = FakeServer(listOf(anna), version = 7)
        val f = favourites(this, server)
        f.reload()
        assertEquals(FavouriteResult.Done, f.apply(FavouriteChange.Add("020 123 4567")))
        assertEquals(FavouritesPutRequest(listOf(Favourite(anna), Favourite(doctor)), 7), server.puts.single())
        assertEquals(listOf(anna, doctor), f.state.value.numbers)
        assertEquals(8L, f.state.value.version)
        assertFalse(f.state.value.saving)

        assertEquals(FavouriteResult.Done, f.apply(FavouriteChange.Move(doctor, 0)))
        assertEquals(listOf(doctor, anna), server.list)
        assertEquals(FavouriteResult.Done, f.apply(FavouriteChange.Remove("06 1234 5678")))
        assertEquals(listOf(doctor), f.state.value.numbers)
        assertEquals(10L, f.state.value.version)
    }

    @Test
    fun nothingToChangeSendsNothing() = runTest {
        val server = FakeServer(listOf(anna), version = 2)
        val f = favourites(this, server)
        f.reload()
        assertEquals(FavouriteResult.Done, f.apply(FavouriteChange.Add("0031 6 12345678")))
        assertEquals(FavouriteResult.Done, f.apply(FavouriteChange.Remove(bram)))
        assertTrue(server.puts.isEmpty())
    }

    @Test
    fun aConflictReloadsAndReappliesTheOneChange() = runTest {
        val server = FakeServer(listOf(anna), version = 7)
        val f = favourites(this, server)
        f.reload()
        // The other phone adds Bram after this phone's last GET.
        server.before = {
            server.list = listOf(anna, bram)
            server.version = 8
        }
        assertEquals(FavouriteResult.Done, f.apply(FavouriteChange.Add(doctor)))
        assertEquals(listOf(7L, 8L), server.puts.map { it.version })
        // Both changes survive: the other phone's add, then this phone's.
        assertEquals(listOf(anna, bram, doctor), server.list)
        assertEquals(listOf(anna, bram, doctor), f.state.value.numbers)
        assertEquals(9L, f.state.value.version)
    }

    @Test
    fun aConflictThatAlreadyHasTheChangeEndsThere() = runTest {
        val server = FakeServer(listOf(anna), version = 7)
        val f = favourites(this, server)
        f.reload()
        server.before = {
            server.list = listOf(anna, doctor)
            server.version = 8
        }
        assertEquals(FavouriteResult.Done, f.apply(FavouriteChange.Add(doctor)))
        assertEquals(1, server.puts.size)
        assertEquals(listOf(anna, doctor), f.state.value.numbers)
    }

    @Test
    fun theRulesRefuseBeforeThePut() = runTest {
        val server = FakeServer((0 until 24).map { "+316123456%02d".format(it) }, version = 1)
        val f = favourites(this, server)
        f.reload()
        assertEquals(FavouriteResult.Refused("Favourites hold up to 24 numbers."), f.apply(FavouriteChange.Add(doctor)))
        val g = favourites(this, FakeServer(listOf(anna), version = 1))
        g.reload()
        val premium = g.apply(FavouriteChange.Add("0900 1234567")) as FavouriteResult.Refused
        assertTrue(premium.message, premium.message.contains("Premium"))
        assertTrue(server.puts.isEmpty())
    }

    @Test
    fun aServerRefusalPutsTheListBack() = runTest {
        val server = FakeServer(listOf(anna), version = 4)
        val f = favourites(this, server)
        f.reload()
        server.refuseNext = ApiException(422, "invalid_field", "favourites[1].number")
        assertEquals(FavouriteResult.Refused("That number is already a favourite."), f.apply(FavouriteChange.Add(doctor)))
        assertEquals(listOf(anna), f.state.value.numbers)
        assertFalse(f.state.value.saving)
    }

    @Test
    fun offlineChangesNothingAndTurnsEditingOff() = runTest {
        val server = FakeServer(listOf(anna), version = 4)
        val f = favourites(this, server)
        f.reload()
        server.offline = true
        assertEquals(FavouriteResult.Offline, f.apply(FavouriteChange.Add(doctor)))
        assertEquals(listOf(anna), f.state.value.numbers)
        assertTrue(f.state.value.offline)
        assertFalse(f.state.value.canEdit)
        // Back home: the next reload turns editing on again.
        server.offline = false
        assertTrue(f.reload())
        assertTrue(f.state.value.canEdit)
    }

    @Test
    fun unauthorizedSignsOut() = runTest {
        var signedOut = 0
        val server = FakeServer(listOf(anna), version = 4)
        val f = favourites(this, server) { signedOut++ }
        f.reload()
        server.refuseNext = ApiException(401, "unauthorized")
        assertEquals(FavouriteResult.Refused("The Link server didn't take the change. Try again."), f.apply(FavouriteChange.Remove(anna)))
        assertEquals(1, signedOut)
    }

    @Test
    fun anEventReloadsOnlyANewVersion() = runTest {
        val server = FakeServer(listOf(anna), version = 4)
        val f = favourites(this, server)
        f.reload()
        f.onEvent(4)
        runCurrent()
        assertEquals(1, server.gets)
        server.list = listOf(anna, bram)
        server.version = 5
        f.onEvent(5)
        runCurrent()
        assertEquals(2, server.gets)
        assertEquals(listOf(anna, bram), f.state.value.numbers)
    }

    @Test
    fun aChangeBeforeTheFirstLoadFetchesTheVersionFirst() = runTest {
        val server = FakeServer(listOf(anna), version = 6)
        val f = favourites(this, server)
        assertEquals(FavouriteResult.Done, f.apply(FavouriteChange.Add(bram)))
        assertEquals(6L, server.puts.single().version)
        assertEquals(listOf(anna, bram), f.state.value.numbers)
    }

    @Test
    fun aLateAnswerAfterSignOutIsDropped() = runTest {
        val server = FakeServer(listOf(anna), version = 6)
        val f = favourites(this, server)
        f.reload()
        server.before = { f.clear() }
        f.apply(FavouriteChange.Add(bram))
        assertEquals(FavouritesState(), f.state.value)
        assertFalse(cacheFile.exists())
    }

    @Test
    fun noServerMeansOffline() = runTest {
        val f = favourites(this, null)
        assertEquals(FavouriteResult.Offline, f.apply(FavouriteChange.Add(anna)))
    }
}
