package nl.digitalpals.link.store

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import nl.digitalpals.link.domain.ServerAddress

/**
 * The phone's networks, as the server address choice sees them (contract 3.1): whether it is on
 * the home network, and when its default network changes (Wi-Fi, mobile data, a VPN such as
 * Tailscale coming or going).
 */
class Networks(context: Context) {
    private val cm: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** The IPv4 addresses of the phone's Wi-Fi and Ethernet networks that aren't a VPN. */
    fun lanIpv4(): List<ServerAddress.LocalAddress> {
        val cm = cm ?: return emptyList()
        return runCatching {
            @Suppress("DEPRECATION") // One look at every network; a callback per network isn't needed for this.
            cm.allNetworks.flatMap { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@flatMap emptyList()
                val lan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (!lan || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@flatMap emptyList()
                cm.getLinkProperties(n)?.linkAddresses.orEmpty().mapNotNull { link ->
                    (link.address as? Inet4Address)?.hostAddress?.let { ServerAddress.LocalAddress(it, link.prefixLength) }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun onHomeNetwork(known: List<String>): Boolean = ServerAddress.onHomeNetwork(lanIpv4(), known)

    /**
     * Calls [onChange] (on the system's network thread) whenever another network becomes the
     * default one, or the default one is lost. Once per app run.
     */
    fun watch(onChange: () -> Unit) {
        val cm = cm ?: return
        if (callback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null

            override fun onAvailable(network: Network) {
                val changed = synchronized(this) { (current != network).also { current = network } }
                if (changed) onChange()
            }

            override fun onLost(network: Network) {
                val changed = synchronized(this) { (current == network).also { if (it) current = null } }
                if (changed) onChange()
            }
        }
        if (runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess) callback = cb
    }
}
