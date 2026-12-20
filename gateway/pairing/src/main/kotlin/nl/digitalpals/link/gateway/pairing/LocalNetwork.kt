package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.Inet4Address

/**
 * One live revalidation of trusted home Wi-Fi connectivity: a non-VPN Wi-Fi
 * network carrying a private RFC 1918 IPv4 address. Never trusts a mobile
 * default route or a VPN, and never requires WAN internet validation.
 */
internal data class LocalWifi(
    val wifi: Wifi,
    val network: Network? = null,
    val addresses: Set<Inet4Address> = emptySet(),
) {
    val connected get() = wifi == Wifi.connected && network != null
}

/**
 * Tracks default and Wi-Fi networks and revalidates trusted local connectivity
 * live against [ConnectivityManager], including during WAN-only loss or when
 * mobile data is Android's default route.
 */
internal class LocalNetworkMonitor(context: Context) {
    private val app = context.applicationContext
    private val connectivity get() = app.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var defaultNetwork: Network? = null
    private val wifiNetworks = LinkedHashSet<Network>()

    fun seedDefault() {
        val active = runCatching { connectivity?.activeNetwork }.getOrNull()
        synchronized(lock) { defaultNetwork = active }
    }

    fun noteDefaultAvailable(network: Network) {
        synchronized(lock) { defaultNetwork = network }
    }

    fun noteDefaultLost(network: Network) {
        synchronized(lock) { if (defaultNetwork == network) defaultNetwork = null }
    }

    fun noteWifiAvailable(network: Network) {
        synchronized(lock) {
            // Move the most recently available or updated Wi-Fi network to the end.
            wifiNetworks.remove(network)
            wifiNetworks.add(network)
        }
    }

    fun noteWifiLost(network: Network) {
        synchronized(lock) { wifiNetworks.remove(network) }
    }

    fun clear() {
        synchronized(lock) {
            defaultNetwork = null
            wifiNetworks.clear()
        }
    }

    /** Revalidates live capabilities and private IPv4 addresses without trusting cached state. */
    @Suppress("DEPRECATION")
    fun revalidate(): LocalWifi = try {
        val cm = connectivity ?: return LocalWifi(Wifi.off)
        val trackedDefault: Network?
        val trackedWifi: List<Network>
        synchronized(lock) {
            trackedDefault = defaultNetwork
            trackedWifi = wifiNetworks.toList().asReversed()
        }
        val active = cm.activeNetwork
        // Check both the tracked system default network (unaffected by bindProcessToNetwork)
        // and activeNetwork (for standalone callers): never bypass an active VPN.
        val defaultCaps = trackedDefault?.let { cm.getNetworkCapabilities(it) }
        if (defaultCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            return LocalWifi(Wifi.notHome)
        }
        val activeCaps = when {
            active == null -> null
            active == trackedDefault -> defaultCaps
            else -> cm.getNetworkCapabilities(active)
        }
        if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            return LocalWifi(Wifi.notHome)
        }

        val checked = LinkedHashSet<Network>()
        var sawNonHomeWifi = false
        fun inspect(candidate: Network, prefetched: NetworkCapabilities? = null): LocalWifi? {
            if (!checked.add(candidate)) return null
            val caps = prefetched ?: cm.getNetworkCapabilities(candidate) ?: return null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
            val localV4 = cm.getLinkProperties(candidate)?.linkAddresses.orEmpty()
                .mapNotNull { it.address as? Inet4Address }
                .filter { it.isSiteLocalAddress }
                .toSet()
            if (localV4.isNotEmpty()) {
                return LocalWifi(Wifi.connected, candidate, localV4)
            }
            sawNonHomeWifi = true
            return null
        }

        // Fast path: check tracked default, tracked Wi-Fi (newest first), and activeNetwork.
        // Only fall back to deprecated cm.allNetworks when none of them validates home Wi-Fi.
        if (trackedDefault != null) inspect(trackedDefault, defaultCaps)?.let { return it }
        for (wifi in trackedWifi) inspect(wifi)?.let { return it }
        if (active != null) inspect(active, activeCaps)?.let { return it }
        runCatching { cm.allNetworks }.getOrNull()?.forEach { net ->
            inspect(net)?.let { return it }
        }
        LocalWifi(if (sawNonHomeWifi) Wifi.notHome else Wifi.off)
    } catch (_: RuntimeException) {
        LocalWifi(Wifi.off)
    }

    /**
     * Pins native sockets (including pjsua2 SIP/SRTP) to the verified local Wi-Fi
     * network so calling stays on the home LAN even when mobile is the default route.
     */
    fun bindProcess(network: Network?): Boolean {
        val cm = connectivity ?: return network == null
        return try {
            if (cm.boundNetworkForProcess == network) true else cm.bindProcessToNetwork(network)
        } catch (_: RuntimeException) {
            false
        }
    }

    companion object {
        /** Matches local Wi-Fi networks without requiring WAN internet validation. */
        fun wifiRequest(): NetworkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
    }
}
