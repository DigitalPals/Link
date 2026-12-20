package nl.digitalpals.link.store

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

/** The phone's networks as the server address choice sees them (contract 3.1, “Order” and “When”). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NetworksTest {
    private val known = listOf("https://10.42.0.66:8443/", "https://10.42.1.30:8443/")
    private val app = RuntimeEnvironment.getApplication()
    private val cm = app.getSystemService(ConnectivityManager::class.java)

    @Before
    fun setUp() {
        shadowOf(cm).clearAllNetworks()
    }

    private fun add(id: Int, transport: Int, vararg ipv4: String, vpn: Boolean = false): Network {
        val n = ShadowNetwork.newInstance(id)
        val type = if (transport == NetworkCapabilities.TRANSPORT_WIFI) ConnectivityManager.TYPE_WIFI else ConnectivityManager.TYPE_MOBILE
        shadowOf(cm).addNetwork(n, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, NetworkInfo.State.CONNECTED))
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(transport)
        if (vpn) shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(n, caps)
        val props = LinkProperties()
        // LinkAddress(InetAddress, int) isn't in the public SDK: the platform's own constructor.
        val make = LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
        props.setLinkAddresses(ipv4.map { make.newInstance(InetAddress.getByName(it), 24) })
        shadowOf(cm).setLinkProperties(n, props)
        return n
    }

    @Test
    fun homeIsAWifiOrEthernetAddressInTheHomeLan() {
        val networks = Networks(app)
        assertFalse(networks.onHomeNetwork(known))
        add(100, NetworkCapabilities.TRANSPORT_CELLULAR, "10.42.0.30")
        // Mobile data never counts, whatever its address.
        assertFalse(networks.onHomeNetwork(known))
        add(101, NetworkCapabilities.TRANSPORT_WIFI, "192.168.178.20")
        assertFalse(networks.onHomeNetwork(known))
        add(102, NetworkCapabilities.TRANSPORT_WIFI, "10.42.0.23")
        assertTrue(networks.onHomeNetwork(known))
        assertEquals(setOf("192.168.178.20", "10.42.0.23"), networks.lanIpv4().map { it.ip }.toSet())
    }

    @Test
    fun aVpnIsNeverTheHomeNetwork() {
        val networks = Networks(app)
        add(103, NetworkCapabilities.TRANSPORT_WIFI, "10.42.0.23", vpn = true)
        assertFalse(networks.onHomeNetwork(known))
        add(104, NetworkCapabilities.TRANSPORT_ETHERNET, "10.42.1.5")
        assertTrue(networks.onHomeNetwork(known))
    }

    @Test
    fun eachNewDefaultNetworkIsAChange() {
        val networks = Networks(app)
        var changes = 0
        networks.watch { changes++ }
        val callback = shadowOf(cm).networkCallbacks.single()
        val wifi = ShadowNetwork.newInstance(200)
        val vpn = ShadowNetwork.newInstance(201)
        callback.onAvailable(wifi)
        assertEquals(1, changes)
        // The same network again (its capabilities changed): no change.
        callback.onAvailable(wifi)
        assertEquals(1, changes)
        // Tailscale comes on: the VPN is the default network.
        callback.onAvailable(vpn)
        assertEquals(2, changes)
        // And goes: back to Wi-Fi.
        callback.onLost(vpn)
        assertEquals(3, changes)
        callback.onAvailable(wifi)
        assertEquals(4, changes)
        // Losing a network that isn't the default one says nothing.
        callback.onLost(vpn)
        assertEquals(4, changes)
    }
}
