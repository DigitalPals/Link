package nl.digitalpals.link.store

import android.util.Log
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.HttpClients
import nl.digitalpals.link.api.LinkApi
import nl.digitalpals.link.api.isPinMismatch
import nl.digitalpals.link.domain.ServerAddress
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** What `GET /v1/health` at one address said. */
enum class AddressProbe { ANSWERED, PIN_MISMATCH, UNREACHABLE }

/** The outcome of one choice ([AddressSelector.choose]). */
sealed interface AddressChoice {
    /** The address in use answered first, or the phone knows no other: nothing changed. */
    data object Kept : AddressChoice

    /** Link uses [apiBase] from now on. */
    data class Switched(val apiBase: String) : AddressChoice

    /** An address showed another key: reported, and no other address was tried after it. */
    data object PinMismatch : AddressChoice

    /** No address answered: the one in use stays. */
    data object NoneAnswered : AddressChoice

    /** A call is live: nothing changed, and Link chooses again when it ends. */
    data object CallLive : AddressChoice

    data object SignedOut : AddressChoice
}

/**
 * Link picks the server's home network or Tailscale address by itself (contract 3.1, “The app
 * rule”): it checks the addresses it knows in [ServerAddress.order] with `GET /v1/health`, trusting
 * only the enrolled pin, and uses the first that answers. Another key stops the search (reported as
 * a pin mismatch, as before); when none answers, the address in use stays. Never while a call is
 * [callLive]: it chooses again when the call ends ([callEnded]). One choice at a time: a trigger
 * that comes while one runs waits for its outcome, and a network change makes it run once more.
 */
class AddressSelector(
    private val scope: CoroutineScope,
    private val account: Account,
    /** The phone has a non-VPN Wi-Fi or Ethernet address in the home LAN ([ServerAddress.onHomeNetwork]). */
    private val onHomeNetwork: (List<String>) -> Boolean,
    /** A call is being answered, placed or connected: its SIP leg stays where it is. */
    private val callLive: () -> Boolean,
    probe: (suspend (apiBase: String, pin: String) -> AddressProbe)? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Network changes come in bursts (Wi-Fi and the VPN settle): one choice after they stop. */
    private val debounceMs: Long = 1000,
    /** A request that can't reach the address in use chooses again at most this often. */
    private val cooldownMs: Long = 15_000,
) {
    private val probe: suspend (String, String) -> AddressProbe = probe ?: ::pinnedHealth
    private val lock = Any()
    private var running: Deferred<AddressChoice>? = null
    private var again = false
    private var waitingForCall = false
    private var finishedAt: Long? = null
    private var networkJob: Job? = null
    private var probeClient: Pair<String, OkHttpClient>? = null

    /** At start and when the app comes to the foreground. */
    fun request() {
        scope.launch { choose() }
    }

    /** The default network changed (Wi-Fi, mobile data, a VPN such as Tailscale): one choice once it settles. */
    fun networkChanged() {
        synchronized(lock) {
            networkJob?.cancel()
            networkJob = scope.launch {
                delay(debounceMs)
                choose(fresh = true)
            }
        }
    }

    /** A request or the event stream couldn't reach the address in use. */
    fun unreachable() {
        synchronized(lock) {
            if (running != null) return
            val last = finishedAt
            if (last != null && clock() - last < cooldownMs) return
        }
        request()
    }

    /** The live call ended: the choice it held back runs now. */
    fun callEnded() {
        val waited = synchronized(lock) { waitingForCall.also { waitingForCall = false } }
        if (waited) request()
    }

    /**
     * Chooses, or waits for the choice under way, and returns the outcome. [fresh]: the network
     * changed, so a choice under way runs once more afterwards.
     */
    suspend fun choose(fresh: Boolean = false): AddressChoice {
        val (choice, start) = synchronized(lock) {
            val cur = running
            if (cur != null) {
                if (fresh) again = true
                cur to false
            } else {
                scope.async(start = CoroutineStart.LAZY) { loop() }.also { running = it } to true
            }
        }
        if (start) choice.start()
        return choice.await()
    }

    private suspend fun loop(): AddressChoice {
        while (true) {
            val result = try {
                synchronized(lock) { again = false }
                once()
            } catch (e: Throwable) {
                synchronized(lock) {
                    running = null
                    finishedAt = clock()
                }
                throw e
            }
            synchronized(lock) {
                if (!again) {
                    running = null
                    finishedAt = clock()
                    return result
                }
            }
        }
    }

    private suspend fun once(): AddressChoice {
        val c = account.credentials.value ?: return AddressChoice.SignedOut
        if (heldByCall()) return AddressChoice.CallLive
        val known = listOfNotNull(c.apiBase, c.previousApiBase) + c.serverAddresses + c.chosenAddresses
        val order = ServerAddress.order(c.apiBase, c.serverAddresses, c.previousApiBase, c.chosenAddresses, onHomeNetwork(known))
        if (order.size < 2) return AddressChoice.Kept
        for (address in order) {
            when (probe(address, c.pin)) {
                AddressProbe.ANSWERED -> {
                    if (address == c.apiBase) return AddressChoice.Kept
                    if (heldByCall()) return AddressChoice.CallLive
                    return if (account.useAddress(c.apiBase, address)) AddressChoice.Switched(address) else AddressChoice.Kept
                }
                AddressProbe.PIN_MISMATCH -> {
                    Log.w(TAG, "another key at a ${ServerAddress.kindOf(address).label.lowercase()} address: not trying others")
                    account.onPinMismatch()
                    return AddressChoice.PinMismatch
                }
                AddressProbe.UNREACHABLE -> Unit
            }
        }
        return AddressChoice.NoneAnswered
    }

    private fun heldByCall(): Boolean {
        if (!callLive()) return false
        synchronized(lock) { waitingForCall = true }
        return true
    }

    /** `GET /v1/health` without the token, over TLS that trusts nothing but [pin], with a short connect timeout. */
    private suspend fun pinnedHealth(apiBase: String, pin: String): AddressProbe {
        return try {
            LinkApi(apiBase.toHttpUrl(), client(pin)) { null }.health()
            AddressProbe.ANSWERED
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            // It showed the enrolled key and answered: it's the server, whatever it said.
            AddressProbe.ANSWERED
        } catch (e: Exception) {
            if (e.isPinMismatch()) AddressProbe.PIN_MISMATCH else AddressProbe.UNREACHABLE
        }
    }

    private fun client(pin: String): OkHttpClient = synchronized(lock) {
        probeClient?.takeIf { it.first == pin }?.second ?: HttpClients.pinned(pin).newBuilder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
            .also { probeClient = pin to it }
    }

    private companion object {
        const val TAG = "LinkAddress"
        const val CONNECT_TIMEOUT_MS = 2_000L
        const val READ_TIMEOUT_MS = 3_000L
        const val CALL_TIMEOUT_MS = 5_000L
    }
}
