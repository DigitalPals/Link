package nl.digitalpals.link.store

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.Inet4Address
import java.util.concurrent.Executor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import nl.digitalpals.link.domain.LanPairing

/** Finds the call service on the home LAN; a fake in tests. */
fun interface ServerFinder {
    /**
     * Addresses of Link servers announced on this network, `https://ip:8443/`, as they are
     * found, until the collector stops. Only on-link RFC 1918 literals on port 8443
     * ([LanPairing.candidate]); names and TXT records are never used.
     */
    fun find(): Flow<String>
}

/**
 * [ServerFinder] over Android's network service discovery (`NsdManager`, which runs mDNS in the
 * system: no multicast lock or extra permission). Each service of type `_link-phone._tcp` is
 * resolved with a service info callback for its addresses and port; nothing else from the
 * announcement is read. Stops discovery and every callback when the flow ends.
 */
class NsdServerFinder(context: Context) : ServerFinder {
    private val networks = Networks(context)
    private val nsd: NsdManager? = context.getSystemService(NsdManager::class.java)
    private val main: Executor = context.mainExecutor

    override fun find(): Flow<String> = callbackFlow {
        val nsd = nsd ?: run {
            close()
            return@callbackFlow
        }
        var stopped = false
        val resolving = HashMap<String, NsdManager.ServiceInfoCallback>()

        fun stopResolving(name: String) {
            resolving.remove(name)?.let { cb -> runCatching { nsd.unregisterServiceInfoCallback(cb) } }
        }

        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "discovery didn't start: $errorCode")
                close()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                val name = info.serviceName ?: return
                if (stopped || resolving.size >= 8 || name in resolving) return
                val cb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        resolving.remove(name)
                    }

                    override fun onServiceUpdated(resolved: NsdServiceInfo) {
                        val links = networks.lanIpv4()
                        resolved.hostAddresses
                            .filterIsInstance<Inet4Address>()
                            .mapNotNull { it.hostAddress }
                            .filter { host -> links.any { it.contains(host) } }
                            .mapNotNull { LanPairing.candidate(it, resolved.port) }
                            .forEach { trySend(it) }
                    }

                    override fun onServiceLost() = Unit

                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
                resolving[name] = cb
                runCatching { nsd.registerServiceInfoCallback(info, main, cb) }.onFailure { resolving.remove(name) }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                info.serviceName?.let(::stopResolving)
            }
        }
        val started = runCatching {
            nsd.discoverServices(LanPairing.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, null, main, discovery)
        }
        if (started.isFailure) {
            Log.w(TAG, "discovery didn't start: ${started.exceptionOrNull()?.javaClass?.simpleName}")
            close()
        }
        awaitClose {
            stopped = true
            resolving.keys.toList().forEach(::stopResolving)
            if (started.isSuccess) runCatching { nsd.stopServiceDiscovery(discovery) }
        }
    }

    private companion object {
        const val TAG = "LinkLanFinder"
    }
}
