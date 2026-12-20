package nl.digitalpals.link.gateway.pairing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which network Whombat over USB may listen on, and which peers it takes. */
class UsbNetworkTest {
    private val all = listOf(LOOPBACK, WIFI, MOBILE, USB_IFACE)

    private fun refusal(report: UsbReport, interfaces: List<UsbIface>? = all) =
        (UsbNetwork.resolve(report, interfaces) as? UsbResolution.Unusable)?.why

    @Test fun thePixelsOwnUsbAddressOnItsTetheredInterface() {
        val found = UsbNetwork.resolve(usbReport(), all) as UsbResolution.Usable
        assertEquals(UsbBinding("ncm0", 7, v4("192.168.42.129"), 24), found.binding)
        // RNDIS and the generic name are USB tethering too.
        val rndis = iface("rndis0", "10.200.5.1/24", index = 11)
        assertTrue(UsbNetwork.resolve(usbReport(iface = "rndis0", address = "10.200.5.1/24"), all + rndis) is UsbResolution.Usable)
    }

    @Test fun nothingWithoutATetheredUsbNetworkInTheReport() {
        assertEquals(UsbRefusal.noUsb, refusal(usbReport(tethered = false)))
        assertEquals(UsbRefusal.noUsb, refusal(usbReport(host = false)))
        assertEquals(UsbRefusal.noUsb, refusal(usbReport(iface = null)))
        assertEquals(UsbRefusal.noUsb, refusal(usbReport(address = null)))
        assertEquals(UsbRefusal.noUsb, refusal(UsbReport(enabled = false, phase = UsbPhase.off)))
        // A report whose USB state wasn't read still counts when tethering was.
        assertTrue(UsbNetwork.resolve(usbReport(host = null), all) is UsbResolution.Usable)
    }

    @Test fun neverWiFiMobileDataVpnOrLoopback() {
        for ((name, cidr) in listOf("wlan0" to "10.100.0.42/16", "rmnet_data0" to "10.64.0.2/24", "tun0" to "10.8.0.2/24",
            "lo" to "127.0.0.1/8", "p2p0" to "192.168.49.1/24", "swlan0" to "192.168.43.1/24", "ncm" to PIXEL_USB,
            "eth0" to "192.168.42.129/24", "ncm0:1" to PIXEL_USB)) {
            assertEquals(name, UsbRefusal.notUsb, refusal(usbReport(iface = name, address = cidr), all + iface(name, cidr, index = 20)))
        }
        // A USB name the kernel shows as loopback or point-to-point is refused too.
        assertEquals(UsbRefusal.notUsb, refusal(usbReport(), listOf(WIFI, iface("ncm0", PIXEL_USB, loopback = true))))
        assertEquals(UsbRefusal.notUsb, refusal(usbReport(), listOf(WIFI, iface("ncm0", PIXEL_USB, pointToPoint = true))))
    }

    @Test fun onlyAPrivateIpv4HostAddress() {
        for (bad in listOf("0.0.0.0/24", "0.0.0.0/0", "127.0.0.1/8", "169.254.1.2/16", "203.0.113.7/24", "100.64.1.2/24",
            "192.168.42.0/24", "192.168.42.255/24", "192.168.42.129/31", "192.168.42.129/32", "192.168.42.129/7",
            "10.0.0.1/7", "172.32.0.1/16", "172.16.0.1/11", "192.168.1.1/15", "192.168.042.129/24", "192.168.42.256/24",
            "192.168.42.129", "192.168.42.129/024", "::1/128", "fe80::1/64", " 192.168.42.129/24", "192.168.42.129/24 ")) {
            assertEquals(bad, UsbRefusal.badAddress, refusal(usbReport(address = bad)))
            assertNull(bad, UsbNetwork.parse(bad))
        }
        assertEquals(v4("172.20.1.1") to 12, UsbNetwork.parse("172.20.1.1/12"))
        assertEquals(v4("10.1.2.3") to 8, UsbNetwork.parse("10.1.2.3/8"))
    }

    @Test fun theLiveInterfaceMustShowExactlyThatAddress() {
        assertEquals(UsbRefusal.unreadable, refusal(usbReport(), null))
        assertEquals(UsbRefusal.notPresent, refusal(usbReport(), listOf(LOOPBACK, WIFI)))
        assertEquals(UsbRefusal.notPresent, refusal(usbReport(), listOf(WIFI, iface("ncm0", PIXEL_USB, up = false))))
        assertEquals(UsbRefusal.notPresent, refusal(usbReport(), listOf(WIFI, iface("ncm0", "192.168.42.129/25"))))
        assertEquals(UsbRefusal.notPresent, refusal(usbReport(), listOf(WIFI, iface("ncm0", "192.168.42.130/24"))))
        assertEquals(UsbRefusal.notPresent, refusal(usbReport(), listOf(WIFI, iface("ncm0", PIXEL_USB, index = 0))))
        assertEquals(UsbRefusal.notPresent, refusal(usbReport(), listOf(WIFI, UsbIface("ncm0", 7, true, false, false, emptyList()))))
        // The address on another interface, not the reported one.
        assertEquals(UsbRefusal.notPresent, refusal(usbReport(), listOf(WIFI, iface("ncm1", PIXEL_USB))))
    }

    @Test fun neverWhereAnotherNetworkReachesTheSameSubnet() {
        // Home Wi-Fi in the same /24, around it, or inside it: a Wi-Fi peer could look like the box.
        for (cidr in listOf("192.168.42.7/24", "192.168.0.10/16", "192.168.42.200/28", "192.168.42.129/24")) {
            assertEquals(cidr, UsbRefusal.overlap, refusal(usbReport(), listOf(LOOPBACK, iface("wlan0", cidr, index = 3), USB_IFACE)))
        }
        // A second address of the same subnet on another USB interface counts too.
        assertEquals(UsbRefusal.overlap, refusal(usbReport(), all + iface("rndis0", "192.168.42.1/24", index = 12)))
        // Next door is fine.
        assertTrue(UsbNetwork.resolve(usbReport(), all + iface("wlan1", "192.168.43.1/24", index = 13)) is UsbResolution.Usable)
    }

    @Test fun peersOnlyFromTheUsbSubnet() {
        val binding = (UsbNetwork.resolve(usbReport(), all) as UsbResolution.Usable).binding
        assertTrue(binding.accepts(v4(BOX)))
        assertTrue(binding.accepts(v4("192.168.42.1")))
        assertTrue(binding.accepts(v4("192.168.42.254")))
        for (other in listOf("192.168.42.129", "192.168.42.0", "192.168.42.255", "192.168.43.10", "10.100.0.5",
            "127.0.0.1", "0.0.0.0", "203.0.113.7", "198.51.100.5")) {
            assertFalse(other, binding.accepts(v4(other)))
        }
        assertFalse(binding.accepts(null))
        // IPv6 literals: the USB network is IPv4 only.
        assertFalse(binding.accepts(java.net.InetAddress.getByName("fe80::1")))
        assertFalse(binding.accepts(java.net.InetAddress.getByName("2001:db8::10")))
    }

    @Test fun nothingItShowsNamesAnAddress() {
        val binding = (UsbNetwork.resolve(usbReport(), all) as UsbResolution.Usable).binding
        for (text in listOf(binding.toString(), USB_IFACE.toString(), UsbResolution.Usable(binding).toString())) {
            assertFalse(text, text.contains("192") || text.contains("ncm") || text.contains("42"))
        }
    }
}
