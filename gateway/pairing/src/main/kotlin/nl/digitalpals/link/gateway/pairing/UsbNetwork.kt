package nl.digitalpals.link.gateway.pairing

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

// Which USB network Whombat over USB may listen on (Whombat's docs/link-gateway-protocol.md, 2.1):
// this Pixel's own private IPv4 address on its tethered USB interface, and only peers in that
// interface's subnet. Logic only, no Android: WhombatListener reads the interfaces through
// UsbInterfaces. Nothing here logs, and nothing prints an address or an interface name.

/**
 * Where the listener may listen: this Pixel's own [address] on the USB interface [iface] (kernel
 * index [index]), in the subnet of [prefix] bits. [toString] names nothing.
 */
data class UsbBinding(val iface: String, val index: Int, val address: Inet4Address, val prefix: Int) {
    private val net = Ipv4.bits(address) and Ipv4.mask(prefix)

    /**
     * Whether [peer] may connect: an IPv4 address in this subnet that is neither this Pixel's own
     * address nor the subnet's network or broadcast address. Anything else (Wi-Fi, mobile data,
     * loopback, IPv6) is refused.
     */
    fun accepts(peer: InetAddress?): Boolean {
        if (peer !is Inet4Address) return false
        val bits = Ipv4.bits(peer)
        val mask = Ipv4.mask(prefix)
        if (bits and mask != net) return false
        if (bits == Ipv4.bits(address)) return false
        return bits != net && bits != net or mask.inv()
    }

    override fun toString() = "UsbBinding"
}

/** One network interface as the kernel shows it now: its IPv4 addresses with their prefix lengths. */
data class UsbIface(
    val name: String,
    val index: Int,
    val up: Boolean,
    val loopback: Boolean,
    /** Point-to-point (a VPN or a mobile data link) or a virtual sub-interface: never a USB network. */
    val pointToPoint: Boolean,
    val ipv4: List<Pair<Inet4Address, Int>>,
) {
    override fun toString() = "UsbIface"
}

/** The interfaces now, read live. */
fun interface UsbInterfaces {
    /** Every interface with its IPv4 addresses, or null when they couldn't be read. */
    fun snapshot(): List<UsbIface>?
}

/** The kernel's interfaces through [NetworkInterface] (getifaddrs): names, flags and addresses only. */
object SystemUsbInterfaces : UsbInterfaces {
    override fun snapshot(): List<UsbIface>? = try {
        val all = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        all.map { ni ->
            UsbIface(
                name = ni.name,
                index = ni.index,
                up = ni.isUp,
                loopback = ni.isLoopback,
                pointToPoint = ni.isPointToPoint || ni.isVirtual,
                ipv4 = ni.interfaceAddresses.orEmpty().mapNotNull { a ->
                    (a?.address as? Inet4Address)?.let { it to a.networkPrefixLength.toInt() }
                },
            )
        }
    } catch (_: Exception) {
        null
    }
}

/** Why the listener doesn't listen. Fixed words only. */
enum class UsbRefusal {
    /** No tethered USB network with an address in the report: unplugged, a charger only, or tethering off. */
    noUsb,
    /** The live interfaces don't show the report's interface up with that address (yet). */
    notPresent,
    /** The interfaces couldn't be read. */
    unreadable,
    /** The report's interface isn't a USB tethering interface (Wi-Fi, mobile data, a VPN, loopback). */
    notUsb,
    /** The report's address isn't a usable private IPv4 host address with its prefix. */
    badAddress,
    /** Another interface has an address in the USB subnet, or the USB address itself: never listen where Wi-Fi could reach. */
    overlap,
}

/** Whether the report and the live interfaces give a network the listener may use. */
sealed interface UsbResolution {
    data class Usable(val binding: UsbBinding) : UsbResolution
    data class Unusable(val why: UsbRefusal) : UsbResolution {
        /** It may come right by itself soon (the interface is coming up): look again before the next report. */
        val transient get() = why == UsbRefusal.notPresent || why == UsbRefusal.unreadable
    }
}

object UsbNetwork {
    /**
     * USB tethering interface names: NCM (what the Pixel uses, `ncm0`), RNDIS and the generic `usb`,
     * as Android's tethering configuration names them. Anything else (`wlan0`, `rmnet_data0`,
     * `tun0`, `lo`) is never a USB network, whatever the report says.
     */
    private val USB_NAME = Regex("(ncm|rndis|usb)[0-9]{1,3}")

    /**
     * The binding for [report], checked against the live [interfaces]: the report must show a
     * tethered USB interface and this Pixel's own address on it, and the kernel must show that
     * interface up, with exactly that address and prefix, and no other interface in that subnet.
     */
    fun resolve(report: UsbReport, interfaces: List<UsbIface>?): UsbResolution {
        val iface = report.iface
        val text = report.address
        if (!report.tethered || report.host == false || iface == null || text == null) return no(UsbRefusal.noUsb)
        if (!USB_NAME.matches(iface)) return no(UsbRefusal.notUsb)
        val (address, prefix) = parse(text) ?: return no(UsbRefusal.badAddress)
        val all = interfaces ?: return no(UsbRefusal.unreadable)
        val live = all.firstOrNull { it.name == iface } ?: return no(UsbRefusal.notPresent)
        if (live.loopback || live.pointToPoint) return no(UsbRefusal.notUsb)
        if (!live.up || live.index <= 0 || (address to prefix) !in live.ipv4) return no(UsbRefusal.notPresent)
        val ours = Ipv4.bits(address)
        for (other in all) {
            if (other.name == iface) continue
            for ((a, p) in other.ipv4) {
                if (Ipv4.overlap(Ipv4.bits(a), p, ours, prefix)) return no(UsbRefusal.overlap)
            }
        }
        return UsbResolution.Usable(UsbBinding(iface, live.index, address, prefix))
    }

    private fun no(why: UsbRefusal) = UsbResolution.Unusable(why)

    /**
     * `a.b.c.d/n` as the root service writes it: a private (RFC 1918) IPv4 host address, in plain
     * decimal, with a prefix of 8 to 30 bits, never the subnet's network or broadcast address.
     * Null for anything else, including `0.0.0.0`, loopback, link-local, public and IPv6 addresses.
     */
    fun parse(text: String): Pair<Inet4Address, Int>? {
        val match = CIDR.matchEntire(text) ?: return null
        val parts = match.groupValues.drop(1)
        if (parts.any { it.length > 1 && it.startsWith('0') }) return null
        val octets = parts.take(4).map { it.toInt() }
        val prefix = parts[4].toInt()
        if (octets.any { it > 255 } || prefix !in 8..30) return null
        val (a, b) = octets
        val private = a == 10 || a == 172 && b in 16..31 || a == 192 && b == 168
        if (!private) return null
        val bits = octets.fold(0) { acc, o -> acc shl 8 or o }
        val mask = Ipv4.mask(prefix)
        // The subnet must lie inside the private range too (a /8 around 172.16 would not).
        val range = when (a) { 10 -> 8; 172 -> 12; else -> 16 }
        if (prefix < range) return null
        if (bits and mask.inv() == 0 || bits and mask.inv() == mask.inv()) return null
        val address = InetAddress.getByAddress(octets.map { it.toByte() }.toByteArray()) as Inet4Address
        return address to prefix
    }

    private val CIDR = Regex("""([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})/([0-9]{1,2})""")
}

internal object Ipv4 {
    fun bits(address: Inet4Address): Int = address.address.fold(0) { acc, b -> acc shl 8 or (b.toInt() and 0xff) }

    fun mask(prefix: Int): Int = if (prefix <= 0) 0 else -1 shl (32 - prefix.coerceAtMost(32))

    /** Whether two subnets share an address: compared under the shorter prefix. Prefixes outside 0..32 count as /32. */
    fun overlap(a: Int, aPrefix: Int, b: Int, bPrefix: Int): Boolean {
        val p = minOf(aPrefix.takeIf { it in 0..32 } ?: 32, bPrefix.takeIf { it in 0..32 } ?: 32)
        val m = mask(p)
        return a and m == b and m
    }
}
