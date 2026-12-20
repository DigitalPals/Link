package io.github.sparkcyf.voicesipagent.privileged

import android.os.Bundle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsbTetherStatusTest {
    private fun ip(vararg part: Int) = ByteArray(part.size) { part[it].toByte() }

    @Test fun crossesTheBinderUnchanged() {
        for (status in listOf(
            UsbTetherStatus(true, true, "ncm0", "192.168.42.129/24", UsbTetherStatus.UPSTREAM_WIFI),
            UsbTetherStatus(true, false, upstream = UsbTetherStatus.UPSTREAM_NONE),
            UsbTetherStatus(true, true, "rndis0", null, UsbTetherStatus.UPSTREAM_UNKNOWN),
            UsbTetherStatus(read = false),
        )) assertEquals(status, UsbTetherStatus.fromBundle(status.toBundle()))
        assertEquals(UsbTetherStatus(read = false), UsbTetherStatus.fromBundle(null))
    }

    @Test fun onlyWhatItWouldHaveWrittenIsRead() {
        val odd = Bundle().apply {
            putBoolean("read", true)
            putBoolean("tethered", true)
            putString("iface", "ncm0; reboot")
            putString("address", "2001:db8::1/64")
            putInt("upstream", 9)
        }
        assertEquals(UsbTetherStatus(read = true, upstream = UsbTetherStatus.UPSTREAM_UNKNOWN), UsbTetherStatus.fromBundle(odd))
        odd.putString("iface", "ncm0")
        assertEquals(UsbTetherStatus(true, true, "ncm0", null, UsbTetherStatus.UPSTREAM_UNKNOWN), UsbTetherStatus.fromBundle(odd))
    }

    @Test fun picksOnlyUsbAmongTetheredInterfaces() {
        assertEquals("ncm0", UsbTetherStatus.usbIface(listOf(0 to "wlan1", UsbTetherStatus.TETHERING_USB to "ncm0")))
        assertNull(UsbTetherStatus.usbIface(listOf(0 to "wlan1", 2 to "bt-pan", 4 to "ncm1")))
        assertNull(UsbTetherStatus.usbIface(listOf(UsbTetherStatus.TETHERING_USB to null)))
        assertNull(UsbTetherStatus.usbIface(listOf(UsbTetherStatus.TETHERING_USB to "a-name-far-too-long")))
    }

    @Test fun upstreamIsTheNetworksOwnTransport() {
        assertEquals(UsbTetherStatus.UPSTREAM_CELLULAR, UsbTetherStatus.upstream(cellular = true, wifi = false))
        assertEquals(UsbTetherStatus.UPSTREAM_WIFI, UsbTetherStatus.upstream(cellular = false, wifi = true))
        // Both, neither (Ethernet, a VPN) or unreadable: unknown.
        assertEquals(UsbTetherStatus.UPSTREAM_UNKNOWN, UsbTetherStatus.upstream(cellular = true, wifi = true))
        assertEquals(UsbTetherStatus.UPSTREAM_UNKNOWN, UsbTetherStatus.upstream(cellular = false, wifi = false))
        assertEquals(UsbTetherStatus.UPSTREAM_UNKNOWN, UsbTetherStatus.upstream(cellular = null, wifi = true))
    }

    @Test fun onlyPrivateIpv4Addresses() {
        assertEquals("192.168.42.129/24", UsbTetherStatus.privateIpv4(ip(192, 168, 42, 129), 24))
        assertEquals("10.1.2.3/8", UsbTetherStatus.privateIpv4(ip(10, 1, 2, 3), 8))
        assertEquals("172.16.0.1/12", UsbTetherStatus.privateIpv4(ip(172, 16, 0, 1), 12))
        assertNull(UsbTetherStatus.privateIpv4(ip(172, 32, 0, 1), 24))
        assertNull(UsbTetherStatus.privateIpv4(ip(169, 254, 1, 1), 16))
        assertNull(UsbTetherStatus.privateIpv4(ip(127, 0, 0, 1), 8))
        assertNull(UsbTetherStatus.privateIpv4(ip(8, 8, 8, 8), 24))
        assertNull(UsbTetherStatus.privateIpv4(ip(192, 168, 42, 129), 32))
        assertNull(UsbTetherStatus.privateIpv4(ByteArray(16), 64))
        assertNull(UsbTetherStatus.privateIpv4(null, 24))
    }
}
